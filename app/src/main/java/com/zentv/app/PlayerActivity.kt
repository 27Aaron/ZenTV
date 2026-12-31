package com.zentv.app

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.PictureInPictureParams
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.util.Rational
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.SoundEffectConstants
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import com.zentv.app.ckey.CKey
import com.zentv.app.data.AspectMode
import com.zentv.app.data.AutoStartMode
import com.zentv.app.data.CatchupGuides
import com.zentv.app.data.CatchupPolicy
import com.zentv.app.data.CatchupProgram
import com.zentv.app.data.Channel
import com.zentv.app.data.Channels
import com.zentv.app.data.ClockMode
import com.zentv.app.data.DecoderMode
import com.zentv.app.data.NetSpeedMode
import com.zentv.app.data.PlaybackSettings
import com.zentv.app.data.ProgramGuide
import com.zentv.app.data.SnapshotLoader
import com.zentv.app.data.ThemeMode
import com.zentv.app.data.YspClient
import com.zentv.app.player.AudioCapability
import com.zentv.app.player.CardKind
import com.zentv.app.player.IntentSanitizer
import com.zentv.app.player.SeekSteps
import com.zentv.app.player.NativePlayer
import com.zentv.app.player.QualityState
import com.zentv.app.player.RetryBackoff
import com.zentv.app.update.UpdateManager
import kotlin.math.roundToInt

/**
 * 播放页：全屏窗口、加载遮罩、底部居中的频道提示、遥控器换台按键。
 * 底层播放交给 [NativePlayer]。
 */
class PlayerActivity : Activity(), NativePlayer.Listener {

    private lateinit var channels: List<Channel>
    private lateinit var channelPids: List<String>
    private lateinit var player: NativePlayer
    /** 首帧出来之后在空闲时先建好，第一次打开不用现场造这份视图；缩略图仍然等到打开时才绑 */
    private var channelDrawer: ChannelDrawer? = null
    private var drawerPrewarmScheduled = false
    private lateinit var drawerHost: FrameLayout
    /** 右侧节目单面板，和左侧选台栏互斥；第一次要打开时才建 */
    private var guidePanel: GuidePanel? = null
    private lateinit var guideHost: FrameLayout
    /** 屏幕边缘挖孔的安全区（px）；横屏时由窗口的 displayCutout 报上来，交给侧边栏避让 */
    private var cutoutLeft = 0
    private var cutoutTop = 0
    private var cutoutBottom = 0
    private var cutoutRight = 0
    private val drawerOpen: Boolean get() = channelDrawer?.isOpen == true
    private val guideOpen: Boolean get() = guidePanel?.isOpen == true
    private lateinit var programOverlay: ProgramOverlay
    private var clockMode = ClockMode.OVERLAY
    private var netSpeedMode = NetSpeedMode.OFF
    private var autoStartMode = AutoStartMode.OFF
    private var themeMode = ThemeMode.AUTO
    private lateinit var rootView: FrameLayout
    private lateinit var cover: FrameLayout
    private lateinit var coverContent: LinearLayout
    private lateinit var pauseScrim: View
    private lateinit var statusTitle: TextView
    private lateinit var statusSubtitle: TextView
    private lateinit var statusAccent: View
    private lateinit var channelCard: LinearLayout
    private lateinit var channelCardIcon: KubaiIconView
    private lateinit var channelCardText: TextView
    private var channelCardIconBrandTint = false
    private var touchGuide: TextView? = null
    /** 首次操作提示显示过就不再显示；只在手机上有，按需懒创建并在淡出后移出视图树 */
    private var touchGuideShown = false
    private val hideTouchGuideRunnable = Runnable { hideTouchGuide() }
    private lateinit var levelIndicator: LevelIndicator
    private lateinit var previewBounds: PreviewBoundsController
    private lateinit var touchController: FullscreenTouchController
    private var accentPulse: ObjectAnimator? = null

    private val handler = Handler(Looper.getMainLooper())
    private val hideCardRunnable = Runnable { hideChannelCard() }
    private val singleTapFullscreenRunnable = Runnable {
        if (!isFinishing && !isDestroyed && !drawerOpen && !guideOpen) {
            onSingleTapFullscreen()
        }
    }

    /** 连续失败之后不立刻重连了，隔一会儿再试 */
    private val delayedRetryRunnable = Runnable {
        retryScheduled = false
        val channel = channels.getOrNull(channelIndex) ?: return@Runnable
        Log.d(TAG, "delayed auto-retry (#${retryBackoff.failureStreak}) ${channel.name}")
        loadChannel(channel, title = loadingTitle(channel.name), subtitle = "正在重新连接…")
    }

    /** 换台/换画质超时未出画：频道名旁挂加载胶囊，且不自动收起，免得以为按键没反应 */
    private val slowSwitchRunnable = Runnable {
        if (!switching) return@Runnable
        slowSwitchShown = true
        // 用实际在打开的那个台：滚轮可能已经预览到下一个，channelIndex 不再是这一路
        val channel = player.channel ?: channels.getOrNull(channelIndex) ?: return@Runnable
        programOverlay.showLoading(channel, switchHintLabel)
    }

    /** 上下键连切频道时去抖 140ms 再取流，免得连按几下发出一串请求 */
    private var pendingDrawerSwitchChannel: Channel? = null
    private val drawerSwitchRunnable = Runnable {
        val channel = pendingDrawerSwitchChannel ?: return@Runnable
        pendingDrawerSwitchChannel = null
        commitChannelSwitch(channel)
    }

    /**
     * 根容器尺寸变化后的重排推迟到当前 layout 结束后执行，
     * 避免在 OnLayoutChangeListener 里改 LayoutParams 被吞
     */
    private val rootReflowRunnable = Runnable { onRootSizeChanged() }

    /** 遥控器左右键停手后自动生效的延迟提交（按确定键也可不等延迟立刻生效） */
    private val seekCommitRunnable = Runnable { commitSeekMode() }

    /** 节目单到了刷新侧边栏和播放页浮层。存成变量，销毁时只清掉自己挂的那个 */
    private val guideListener: () -> Unit = {
        channelDrawer?.refreshPrograms()
        guidePanel?.refresh()
        programOverlay.refresh()
        resolveCatchupTitle()
        if (isPlaying && !drawerOpen) scheduleSnapshotWarmup()
    }

    /** 网络一恢复就重连，不用干等退避计时。回调在系统线程上，转回主线程再动界面 */
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            handler.post { retryIfWaiting() }
        }
    }

    private var watchingNetwork = false
    private var retryScheduled = false
    private val isTelevision: Boolean by lazy { isTv() }

    private var channelIndex = -1
    private var isPlaying = false
    /** 正在起播/重连的频道：确认键和外部 intent 不用对同一个台再发一次取流 */
    private var loadingChannelPid: String? = null
    /** 侧边栏正在跟手左滑：这期间的首帧回调别把画面和浮层拽回停靠位 */
    private var drawerDragging = false
    /** 右侧节目单正在跟手开合：同理，别让首帧回调把画面拽回停靠位 */
    private var guideDragging = false
    private var switching = false
    private var switchHintLabel: String = ""
    private var slowSwitchShown = false
    private var showedInitialOverlay = false
    private var lastDefinitions: List<YspClient.Definition> = emptyList()
    private var lastActualFn: String = ""
    private var currentQualityName: String = ""
    private var decoderMode: DecoderMode = DecoderMode.AUTO
    private var aspectMode: AspectMode = AspectMode.FIT
    private var cardKind: CardKind = CardKind.NONE

    /**
     * 应用内更新只在设置页显示状态，画面上不弹东西：
     * 后台静默检查，用户翻开设置才看到当前版本 / 新版本 / 下载进度。
     */
    private var updateDetail = ""
    private var updateHighlight = false
    private var updateAttached = false
    private var updateStartCheckDone = false
    private val updateStateListener: (UpdateManager.State) -> Unit = { onUpdateState(it) }
    private val drawerPrewarmRunnable = Runnable {
        drawerPrewarmScheduled = false
        if (!isFinishing && !isDestroyed) ensureChannelDrawer()
    }
    private val startUpdateCheckRunnable = Runnable {
        if (!isFinishing && !isDestroyed) {
            updateStartCheckDone = true
            UpdateManager.checkOnStart()
        }
    }
    /** 电视全屏单按上下键扫台后的方向预测：出画稳态 1.2 秒后静默预取下一台纯地址 */
    private var lastSwitchDirection = 1
    private val neighborPrefetchRunnable = Runnable { prefetchNextNeighbor() }
    /** 直播稳定且节目单就绪后后台低优预热缩略图（不与首帧/换台抢网） */
    private val snapshotWarmupRunnable = Runnable { warmInitialSnapshots() }

    /**
     * 回看会话：非空 = 正在放（或正在打开）的一路是回看，流的起点（服务器时间，秒）。
     * 从节目片头出发；重连、退后台时把已播到的位置折进来，接着刚才的地方看，不回到片头。
     */
    private var catchupStreamStartAtSec: Long? = null

    /** 回看那档节目的名字、开始时刻与时长：浮层的「回看」徽标和节目块用它（外部只带 playbacktime 时先空着） */
    private var catchupTitle: String = ""
    private var catchupProgramStartAtSec: Long = 0
    private var catchupProgramDurationSec: Long = 0

    /**
     * 回看进度模式（电视遥控器左右键、手机拖动进度条圆球共用）：
     * 圆球停在 [seekTargetSec]，可拖范围是浮层显示的那档节目的 [seekStartSec, seekEndSec]。
     * 确定键/拖动松手从圆球位置起播，返回键/上/下键退出（换台顺带清回看状态）。
     */
    private var seekActive: Boolean = false
    private var seekTargetSec: Long = 0
    private var seekStartSec: Long = 0
    private var seekEndSec: Long = 0
    private var seekOriginSec: Long = 0
    private var seekHoldDirection: Int = 0
    private var seekHoldStartMs: Long = 0L
    private var seekLastRepeatStepMs: Long = 0L
    /** 空闲回看态首次单按右键进进度模式的时刻；350ms 内再按一次右则取消微调并展开右侧节目单 */
    private var seekEnteredByRightAtMs: Long = 0L

    private val retryBackoff = RetryBackoff()
    private lateinit var qualityState: QualityState

    private var lastBackPressAt = -BACK_EXIT_WINDOW_MS
    private var backInvokedCallback: OnBackInvokedCallback? = null

    /** 冷启动时节目单等首帧出来再取，不跟第一路流抢网络 */
    private var epgRequested = false
    private var reloadOnStart = false

    /** 页面在前台。只有这时候才去管「别的应用把声音抢走了」 */
    private var resumed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        registerBackCallback()

        // 主线程只登记身份上下文，随即在后台并行预热 .so 引擎与服务器对时，与 UI/ExoPlayer 构建重叠
        CKey.prepare(applicationContext)
        CKey.prewarmAsync()
        YspClient.prewarmServerTimeAsync()
        SnapshotLoader.init(applicationContext)

        channels = Channels.all(this)
        channelPids = channels.map { it.pid }
        touchGuideShown = Channels.touchGuideShown(this)

        val requestedPid = intent.getStringExtra(EXTRA_PID).orEmpty()
        val startChannel = if (requestedPid.isEmpty()) {
            Channels.findLastOrDefault(this)
        } else {
            channels.firstOrNull { it.pid == requestedPid } ?: Channels.findLastOrDefault(this)
        }
        val initialName = IntentSanitizer.sanitizeName(intent.getStringExtra(EXTRA_NAME), startChannel.name)
        val initialDefn = IntentSanitizer.sanitizeDefn(intent.getStringExtra(EXTRA_DEFN), Channels.lastDefn(this))
        val requestedPlaybacktime = IntentSanitizer.sanitizePlaybacktime(
            intent.getStringExtra(EXTRA_PLAYBACKTIME),
            YspClient.serverNowSec(),
        )
        channelIndex = Channels.indexOfPid(channels, startChannel.pid)
        qualityState = QualityState(initialDefn)

        player = NativePlayer(this, this)
        player.setDefn(initialDefn)
        decoderMode = PlaybackSettings.decoderMode(this)
        player.setDecoderMode(decoderMode)
        aspectMode = PlaybackSettings.aspectMode(this)
        player.setVideoScalingMode(aspectMode.scalingMode())
        themeMode = PlaybackSettings.themeMode(this)
        OklchTheme.sync(this, themeMode)
        clockMode = PlaybackSettings.clockMode(this)
        netSpeedMode = PlaybackSettings.netSpeedMode(this)
        autoStartMode = PlaybackSettings.autoStartMode(this)
        // 旧版本升级上来时若已开过开机自启，把默认禁用的 BootReceiver 延后到主线程空闲时启用，不拖慢冷启动
        if (autoStartMode == AutoStartMode.ON) {
            Looper.myQueue().addIdleHandler {
                if (!isFinishing && !isDestroyed) {
                    PlaybackSettings.syncBootReceiver(this, autoStartMode)
                }
                false
            }
        }

        programOverlay = ProgramOverlay(this).apply {
            // 手机拖动进度条松手：从圆球位置起播（seekCatchupTo 自己处理「推到直播边=回直播」）
            onSeekCommitted = { target -> seekCatchupTo(target) }
            // 进度模式被 60 秒看门狗或浮层收起取消：同步清掉页面按键态，免得后续按确定误跳旧位置
            onSeekCanceled = {
                handler.removeCallbacks(seekCommitRunnable)
                seekActive = false
                seekHoldDirection = 0
                seekEnteredByRightAtMs = 0L
            }
            // 手机端左上角「☰ 频道名」/ 画质标签 / 回看标签：直接展开对应页
            onOpenDrawerTapped = { openDrawerFromTap(ChannelDrawer.OpenTab.CHANNEL) }
            onOpenSettingsTapped = { openDrawerFromTap(ChannelDrawer.OpenTab.SETTINGS) }
            onOpenCatchupTapped = { openGuidePanel() }
            // 右下角「回到直播」（手机可点）
            onLivePillTapped = { exitCatchupToLive() }
        }
        ProgramGuide.onUpdated = guideListener
        CatchupGuides.onUpdated = guideListener
        setContentView(buildContentView(initialName))
        applyClockMode()
        applyNetSpeedMode()
        hideSystemBars()
        // 更新状态放在进程里：页面重建、退后台回来都能接上正在下载/等待安装的那一步；
        // 冷启动检查推迟到首帧出来后，不和首路流抢网络和 CPU
        UpdateManager.attach(this, updateStateListener)
        updateAttached = true

        channels.getOrNull(channelIndex)?.let {
            if (requestedPlaybacktime != null) {
                if (CatchupPolicy.canCatchup(it.pid)) {
                    beginCatchupState(requestedPlaybacktime)
                } else {
                    Log.d(TAG, "intent catchup ignored (${CatchupPolicy.status(it.pid)}): ${it.name}")
                    showChannelCard(CatchupPolicy.blockedMessage(it.pid), CardKind.TRANSIENT, 4000)
                }
            }
            loadChannel(it, title = loadingTitle(initialName), subtitle = LOADING_SUBTITLE)
        }
    }

    /** 记下窗口报上来的挖孔安全区；侧边栏/节目单可能还没建（侧栏首帧后 1.5 秒才预建），建好时补一次 */
    private fun updateCutoutInsets(left: Int, top: Int, bottom: Int, right: Int) {
        if (left == cutoutLeft && top == cutoutTop && bottom == cutoutBottom && right == cutoutRight) return
        cutoutLeft = left
        cutoutTop = top
        cutoutBottom = bottom
        cutoutRight = right
        channelDrawer?.setCutoutInsets(left, top, bottom)
        guidePanel?.setCutoutInsets(right, top, bottom)
        programOverlay.setCutoutInsets(left, top, right, bottom)
        if (previewBounds.setCutoutInsets(left, top, right, bottom) &&
            (drawerOpen || guideOpen) &&
            !drawerDragging &&
            !guideDragging
        ) {
            syncActiveDockedOverlayBounds()
            updatePreviewBounds(shrunk = true)
        }
        updateChannelCardInset()
        (levelIndicator.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            val targetTop = dp(Spacing.HUD_TOP_MARGIN) + top
            if (lp.topMargin != targetTop) {
                lp.topMargin = targetTop
                levelIndicator.layoutParams = lp
            }
        }
    }

    /** 侧边栏需要时才创建；缩略图绑定推迟到用户按确定键 */
    private fun ensureChannelDrawer(): ChannelDrawer {
        channelDrawer?.let { return it }
        val created = ChannelDrawer(
            this,
            channels,
            channelPids,
            onChannelSelected = { selectChannelFromDrawer(it) },
            onChannelPreview = { previewChannelInDrawer(it) },
            onChannelBrowsed = { player.prefetch(it) },
            onChannelTouched = { player.prefetch(it, immediate = true) },
            onQualitySelected = { selectQualityFromDrawer(it) },
            onDecoderModeSelected = { selectDecoderMode(it) },
            onAspectModeSelected = { selectAspectMode(it) },
            onThemeModeSelected = { selectThemeMode(it) },
            onClockModeSelected = { selectClockMode(it) },
            onNetSpeedModeSelected = { selectNetSpeedMode(it) },
            onAutoStartModeSelected = { selectAutoStartMode(it) },
            onUpdateSelected = { UpdateManager.activate() },
            onVisibilityChanged = { onPanelVisibilityChanged(fromRight = false, open = it) },
            onFavoriteToggled = { channel, added ->
                if (isTelevision) {
                    val action = if (added) "已收藏" else "已取消收藏"
                    showChannelCard(
                        "$action ${channel.name}",
                        CardKind.TRANSIENT,
                        FAVORITE_HINT_DURATION_MS,
                        icon = KubaiIcons.STAR,
                        iconFilled = added,
                        iconTintBrand = added,
                    )
                }
            },
            onDragProgress = { applyPanelDragProgress(it) },
            onDragCanceled = { onPanelDragCanceled(fromRight = false) },
        )
        created.setDefinitions(lastDefinitions, lastActualFn)
        created.setDecoderMode(decoderMode)
        created.setAspectMode(aspectMode)
        created.setThemeMode(themeMode)
        created.setClockMode(clockMode)
        created.setNetSpeedMode(netSpeedMode)
        created.setAutoStartMode(autoStartMode)
        created.setUpdateState(updateDetail, updateHighlight)
        created.setCutoutInsets(cutoutLeft, cutoutTop, cutoutBottom)
        drawerHost.addView(created.view, fullScreenParams())
        created.updateLayoutForScreenWidth(rootView.width)
        channelDrawer = created
        return created
    }

    /**
     * 右侧节目单面板需要时才建：列表视图本身不重，第一次打开时再建也够快。
     * 它和左侧选台栏互斥，打开时会先把侧栏收起来。
     */
    private fun ensureGuidePanel(): GuidePanel {
        guidePanel?.let { return it }
        val created = GuidePanel(
            this,
            onProgramSelected = { pid, program -> selectCatchupProgram(pid, program) },
            onLiveSelected = { exitCatchupToLive() },
            onVisibilityChanged = { onPanelVisibilityChanged(fromRight = true, open = it) },
            onDragProgress = { applyPanelDragProgress(it) },
            onDragCanceled = { onPanelDragCanceled(fromRight = true) },
        )
        created.setWatchingCatchup(currentCatchupTimeSec())
        created.setCutoutInsets(cutoutRight, cutoutTop, cutoutBottom)
        guideHost.addView(created.view, fullScreenParams())
        created.updateLayoutForScreenWidth(rootView.width)
        guidePanel = created
        return created
    }

    /**
     * 首次出画后把侧边栏的视图树先建好（只建视图，不绑缩略图、不发请求）：
     * 第一次按菜单键不用再花时间造视图，滑动从按键当帧就能开始。老盒子上这一步能到上百毫秒。
     */
    private fun scheduleDrawerPrewarm() {
        if (channelDrawer != null || drawerPrewarmScheduled) return
        drawerPrewarmScheduled = true
        handler.postDelayed(drawerPrewarmRunnable, DRAWER_PREWARM_DELAY_MS)
    }

    /** 首帧出来 8 秒后再静默查一次更新，避免冷启动时与首路流争抢网络和 APK 扫描 CPU */
    private fun scheduleStartUpdateCheck() {
        if (updateStartCheckDone) return
        handler.removeCallbacks(startUpdateCheckRunnable)
        handler.postDelayed(startUpdateCheckRunnable, UPDATE_CHECK_DELAY_MS)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val pid = intent.getStringExtra(EXTRA_PID).orEmpty()
        val target = if (pid.isEmpty()) -1 else Channels.indexOfPid(channels, pid)
        // 带了 pid 却不在清单里：整条 intent 作废，不能让它绕过校验顺手改掉画质
        if (pid.isNotEmpty() && target < 0) return

        val extraDefn = intent.getStringExtra(EXTRA_DEFN)
        var defnChanged = false
        if (!extraDefn.isNullOrBlank()) {
            val sanitized = IntentSanitizer.sanitizeDefn(extraDefn, player.defn)
            if (sanitized != player.defn) {
                qualityState.clearPendingSwitch()
                player.setDefn(sanitized)
                defnChanged = true
            }
        }
        val playbacktime = IntentSanitizer.sanitizePlaybacktime(
            intent.getStringExtra(EXTRA_PLAYBACKTIME),
            YspClient.serverNowSec(),
        )
        // 页面还在后台（即将走 onStart）：只记下目标，交由 onStart 统一起播，避免双发取流
        if (reloadOnStart) {
            if (target >= 0) {
                channelIndex = target
                retryBackoff.reset()
            }
            if (playbacktime != null) {
                val channel = channels.getOrNull(if (target >= 0) target else channelIndex)
                if (channel != null && CatchupPolicy.canCatchup(channel.pid)) {
                    beginCatchupState(playbacktime)
                } else {
                    // 后台态无法回看或无频道：清掉旧回看会话，不弹后台卡片
                    clearCatchupState()
                    if (channel != null) {
                        Log.d(TAG, "intent catchup ignored (${CatchupPolicy.status(channel.pid)}): ${channel.name}")
                    }
                }
            } else if (target >= 0) {
                // 外部 intent 切到新台直播：清掉退后台前上一个台的回看状态
                clearCatchupState()
            }
            return
        }
        if (playbacktime != null) {
            // 带了回看起点：进回看。目标台优先，没带 pid 就回看当前台；先不改 channelIndex，
            // 避免不可回看频道回落到下方直播分支时误以为已经是目标台而跳过切换
            val effectiveIdx = if (target >= 0) target else channelIndex
            val channel = channels.getOrNull(effectiveIdx) ?: return
            if (!CatchupPolicy.canCatchup(channel.pid)) {
                // DRM / 暂停信号的频道：忽略 playbacktime，继续走下面的直播分支（带 pid 就切过去直播）
                Log.d(TAG, "intent catchup ignored (${CatchupPolicy.status(channel.pid)}): ${channel.name}")
                showChannelCard(CatchupPolicy.blockedMessage(channel.pid), CardKind.TRANSIENT, 4000)
            } else {
                channelIndex = effectiveIdx
                if (channelDrawer?.isOpen == true) channelDrawer?.close()
                if (guidePanel?.isOpen == true) guidePanel?.close()
                cancelPendingDrawerSwitch()
                cancelSeekMode()
                handler.removeCallbacks(singleTapFullscreenRunnable)
                drawerDragging = false
                guideDragging = false
                cancelDelayedRetry()
                retryBackoff.reset()
                beginCatchupState(playbacktime)
                Log.d(TAG, "intent catchup -> ${channel.name} from $playbacktime")
                if (!isPlaying) {
                    loadChannel(channel)
                    return
                }
                showProgramOverlay(channel)
                beginSwitchHint("加载中…")
                player.switch(channel, playbacktime)
                return
            }
        }
        if (target < 0) {
            // 只带了画质：让当前频道按新档位重新起播，而不是只改 player.defn 影响下一次换台
            if (defnChanged) switchToIndex(channelIndex)
            return
        }
        if (channelDrawer?.isOpen == true) channelDrawer?.close()
        if (guidePanel?.isOpen == true) guidePanel?.close()
        drawerDragging = false
        guideDragging = false
        // 同一个台已经在起播途中且画质没变、也不在回看态：不用再发一次取流
        val alreadyLoading = !isPlaying && target == channelIndex && loadingChannelPid == pid
        if (target != channelIndex ||
            (!isPlaying && !alreadyLoading) ||
            defnChanged ||
            catchupStreamStartAtSec != null
        ) {
            switchToIndex(target)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun buildContentView(initialName: String): View {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        rootView = root
        // configChanges 让页面不重建，尺寸变了只能自己重算：侧边栏宽度、右侧缩小预览、停靠浮层
        root.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val width = right - left
            val height = bottom - top
            val sizeChanged = width != oldRight - oldLeft || height != oldBottom - oldTop
            if (sizeChanged && width > 0 && height > 0) {
                handler.removeCallbacks(rootReflowRunnable)
                handler.post(rootReflowRunnable)
            }
        }

        statusAccent = View(this).apply {
            background = GradientDrawable().apply {
                setColor(OklchTheme.palette.onDarkMediaBrand)
                cornerRadius = dp(2).toFloat()
            }
        }

        statusTitle = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, COVER_TITLE_FULL_SP)
            setTypeface(typeface, Typeface.BOLD)
            includeFontPadding = false
            gravity = Gravity.CENTER
            lockCjkSingleLineMinHeight()
            text = loadingTitle(initialName)
        }

        statusSubtitle = TextView(this).apply {
            setTextColor(COVER_SUBTITLE_COLOR)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, COVER_SUB_FULL_SP)
            includeFontPadding = false
            gravity = Gravity.CENTER
            lockCjkSingleLineMinHeight()
            text = LOADING_SUBTITLE
        }

        coverContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(Spacing.COVER_H_PAD), dp(Spacing.COVER_V_PAD), dp(Spacing.COVER_H_PAD), dp(Spacing.COVER_V_PAD))
            addView(
                statusAccent,
                LinearLayout.LayoutParams(dp(24), dp(3).coerceAtLeast(3)),
            )
            addView(
                statusTitle,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(Spacing.COVER_ACCENT_TO_TITLE_GAP) },
            )
            addView(
                statusSubtitle,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(Spacing.COVER_TITLE_TO_SUBTITLE_GAP) },
            )
        }

        cover = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            isClickable = false
            addView(
                coverContent,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER,
                ),
            )
        }

        channelCardIcon = KubaiIconView(this, KubaiIcons.PAUSE, strokeUnits = 2f).apply {
            setColor(OklchTheme.palette.hudText)
            visibility = View.GONE
        }
        channelCardText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isTelevision) 18f else 16f)
            includeFontPadding = false
            gravity = Gravity.CENTER
            setTextColor(OklchTheme.palette.hudText)
            setShadowLayer(PILL_TEXT_SHADOW_RADIUS, 0f, PILL_TEXT_SHADOW_DY, OklchTheme.palette.hudTextShadow)
        }
        val cardIconPx = dp(if (isTelevision) TV_CARD_ICON_DP else PHONE_CARD_ICON_DP)
        channelCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            clipChildren = false
            setPadding(
                dp(if (isTelevision) Spacing.PILL_H_PAD_TV else Spacing.PILL_H_PAD_PHONE),
                dp(if (isTelevision) Spacing.PILL_V_PAD_TV else Spacing.PILL_V_PAD_PHONE),
                dp(if (isTelevision) Spacing.PILL_H_PAD_TV else Spacing.PILL_H_PAD_PHONE),
                dp(if (isTelevision) Spacing.PILL_V_PAD_TV else Spacing.PILL_V_PAD_PHONE),
            )
            background = hudPillDrawable(dp(Spacing.PILL_RADIUS).toFloat(), OklchTheme.palette)
            addView(
                channelCardIcon,
                LinearLayout.LayoutParams(cardIconPx, cardIconPx).apply {
                    marginEnd = dp(Spacing.PILL_ICON_GAP)
                },
            )
            addView(
                channelCardText,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
            visibility = View.GONE
        }

        pauseScrim = View(this).apply {
            setBackgroundColor(PAUSE_SCRIM_COLOR)
            isClickable = false
            isFocusable = false
            alpha = 0f
            visibility = View.GONE
        }

        previewBounds = PreviewBoundsController(
            context = this,
            rootView = root,
            player = player,
            cover = cover,
            coverContent = coverContent,
            aspectMode = { aspectMode },
            panelInset = { activePanelInset() },
        )

        levelIndicator = LevelIndicator(this)
        touchController = FullscreenTouchController(
            activity = this,
            handler = handler,
            levelIndicator = levelIndicator,
            singleTapRunnable = singleTapFullscreenRunnable,
            callbacks = object : FullscreenTouchController.Callbacks {
                override fun hideTouchGuide() = this@PlayerActivity.hideTouchGuide()
                override fun resumeIfPaused(): Boolean = this@PlayerActivity.resumeIfPaused()
                override fun onDoubleTap() = cycleAspectMode()

                override fun onPanelPullBegin(fromRight: Boolean): Int {
                    val channel = channels.getOrNull(channelIndex)
                    hideCardIf(CardKind.TRANSIENT)
                    val width = if (fromRight) {
                        val guide = ensureGuidePanel()
                        guideDragging = true
                        guide.beginPullOpen(channel, currentCatchupTimeSec())
                        guide.panelWidth
                    } else {
                        val drawer = ensureChannelDrawer()
                        drawerDragging = true
                        drawer.beginPullOpen(channel)
                        drawer.panelWidth
                    }
                    val edge = if (fromRight) ProgramOverlay.DockEdge.RIGHT else ProgramOverlay.DockEdge.LEFT
                    syncOverlayDockedBounds(width, edge)
                    programOverlay.beginPullDock(width, channel, edge)
                    return width
                }

                override fun onPanelPullUpdate(fromRight: Boolean, openFraction: Float) {
                    if (fromRight) guidePanel?.updatePullOpen(openFraction) else channelDrawer?.updatePullOpen(openFraction)
                    applyPanelDragProgress(1f - openFraction)
                }

                override fun onPanelPullFinish(fromRight: Boolean, commit: Boolean) {
                    if (fromRight) {
                        guideDragging = false
                        guidePanel?.finishPullOpen(commit)
                    } else {
                        drawerDragging = false
                        channelDrawer?.finishPullOpen(commit)
                    }
                    if (commit) {
                        programOverlay.finishDockDrag()
                    } else {
                        programOverlay.cancelPullDock()
                        updatePreviewBounds(shrunk = false, animate = true, durationMs = Motion.DRAWER_SNAP_BACK_MS)
                    }
                }
            },
        )

        root.addView(player.view, fullScreenParams())
        root.addView(pauseScrim, fullScreenParams())
        root.addView(cover, fullScreenParams())
        root.addView(touchController.createOverlayView(), fullScreenParams())
        drawerHost = FrameLayout(this).apply {
            // 横屏时屏幕边缘的挖孔（刘海、前摄开孔）可能正压在侧边栏/节目单上，把安全区交出去避让。
            // 画面本身仍然铺满整屏，不避让。
            setOnApplyWindowInsetsListener { _, insets ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val cutout = insets.displayCutout
                    updateCutoutInsets(
                        cutout?.safeInsetLeft ?: 0,
                        cutout?.safeInsetTop ?: 0,
                        cutout?.safeInsetBottom ?: 0,
                        cutout?.safeInsetRight ?: 0,
                    )
                }
                insets
            }
        }
        root.addView(drawerHost, fullScreenParams())
        guideHost = FrameLayout(this)
        root.addView(guideHost, fullScreenParams())
        root.addView(programOverlay.view, fullScreenParams())
        // 放在 programOverlay 之上，避免全屏浮层显示时亮度/音量药丸被顶栏羽化黑遮罩压暗
        root.addView(
            levelIndicator,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            ).apply {
                topMargin = dp(Spacing.HUD_TOP_MARGIN) + cutoutTop
            },
        )
        root.addView(
            channelCard,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM,
            ).apply {
                bottomMargin = dp(Spacing.CARD_BOTTOM_FULL) + cutoutBottom
            },
        )
        return root
    }

    private fun applyPillStyle(view: TextView, palette: ThemePalette) {
        view.setTextColor(palette.hudText)
        view.setShadowLayer(PILL_TEXT_SHADOW_RADIUS, 0f, PILL_TEXT_SHADOW_DY, palette.hudTextShadow)
        view.background = hudPillDrawable(dp(Spacing.PILL_RADIUS).toFloat(), palette)
    }

    private fun createPillTextView(textSizeSp: Float, hPadDp: Int, vPadDp: Int): TextView =
        TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
            includeFontPadding = false
            gravity = Gravity.CENTER
            setPadding(dp(hPadDp), dp(vPadDp), dp(hPadDp), dp(vPadDp))
            applyPillStyle(this, OklchTheme.palette)
            visibility = View.GONE
        }

    private fun fullScreenParams() = FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT,
    )

    /** 手机第一次出画时教一遍手势，只显示一次；电视有遥控器，不打扰 */
    private fun maybeShowTouchGuide() {
        if (isTelevision || touchGuideShown) return
        touchGuideShown = true
        Channels.markTouchGuideShown(this)
        handler.removeCallbacks(hideTouchGuideRunnable)
        val guide = touchGuide ?: createPillTextView(
            textSizeSp = 15f,
            hPadDp = Spacing.PILL_H_PAD_PHONE,
            vPadDp = Spacing.PILL_V_PAD_PHONE,
        ).also {
            it.text = TOUCH_GUIDE_TEXT
            val safeH = dp(Spacing.TOUCH_GUIDE_SAFE_H_MARGIN)
            val rootW = rootView.width.takeIf { w -> w > 0 } ?: resources.displayMetrics.widthPixels
            it.maxWidth = (rootW - cutoutLeft - cutoutRight - safeH * 2).coerceAtLeast(dp(200))
            rootView.addView(
                it,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER,
                ).apply {
                    leftMargin = safeH + cutoutLeft / 2
                    rightMargin = safeH + cutoutRight / 2
                },
            )
            touchGuide = it
        }
        guide.animate().cancel()
        guide.alpha = 0f
        guide.scaleX = CARD_ENTRY_SCALE
        guide.scaleY = CARD_ENTRY_SCALE
        guide.visibility = View.VISIBLE
        guide.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(Motion.CARD_FADE_IN_MS)
            .setInterpolator(Motion.FLUID_SPRING)
            .start()
        handler.postDelayed(hideTouchGuideRunnable, TOUCH_GUIDE_DURATION_MS)
    }

    private fun hideTouchGuide(immediate: Boolean = false) {
        handler.removeCallbacks(hideTouchGuideRunnable)
        val guide = touchGuide ?: return
        guide.animate().cancel()
        if (immediate || guide.visibility != View.VISIBLE) {
            rootView.removeView(guide)
            touchGuide = null
            return
        }
        guide.animate()
            .alpha(0f)
            .scaleX(CARD_ENTRY_SCALE)
            .scaleY(CARD_ENTRY_SCALE)
            .setDuration(TOUCH_GUIDE_FADE_MS)
            .setInterpolator(Motion.FLUID_IN_OUT)
            .withEndAction {
                if (touchGuide === guide && guide.alpha == 0f) {
                    rootView.removeView(guide)
                    touchGuide = null
                }
            }
            .start()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // 画面被别的应用暂停时，按任意键只用来继续播放，不顺手把按键当成换台或开面板
        if (event.action == KeyEvent.ACTION_DOWN && resumeIfPaused()) return true
        if (drawerOpen) {
            return channelDrawer!!.handleKeyEvent(event) || super.dispatchKeyEvent(event)
        }
        if (guideOpen) {
            return guidePanel!!.handleKeyEvent(event) || super.dispatchKeyEvent(event)
        }

        if (event.action == KeyEvent.ACTION_UP) {
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                val direction = if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1
                if (seekHoldDirection == direction) seekHoldDirection = 0
                if (seekActive) {
                    scheduleSeekAutoCommit()
                    return true
                }
            }
        }

        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                    rootView.playTvSound(SoundEffectConstants.NAVIGATION_UP)
                    cancelSeekMode()
                    return consumeChannelKey(event, -1)
                }

                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                    rootView.playTvSound(SoundEffectConstants.NAVIGATION_DOWN)
                    cancelSeekMode()
                    return consumeChannelKey(event, 1)
                }

                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    val direction = if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1
                    val navSound = if (direction < 0) {
                        SoundEffectConstants.NAVIGATION_LEFT
                    } else {
                        SoundEffectConstants.NAVIGATION_RIGHT
                    }
                    if (seekActive) {
                        val nowMs = SystemClock.uptimeMillis()
                        if (event.repeatCount == 0) {
                            // 空闲回看态快速连按两下右键（≤480ms）：取消刚触发的 +10s 预览，直接展开右侧节目单
                            if (direction > 0 &&
                                seekEnteredByRightAtMs > 0L &&
                                nowMs - seekEnteredByRightAtMs <= DOUBLE_TAP_KEY_MS
                            ) {
                                seekEnteredByRightAtMs = 0L
                                rootView.playTvSound(SoundEffectConstants.CLICK)
                                cancelSeekMode()
                                openGuidePanel()
                                return true
                            }
                            seekEnteredByRightAtMs = 0L
                            rootView.playTvSound(navSound)
                            seekHoldDirection = direction
                            seekHoldStartMs = nowMs
                            seekLastRepeatStepMs = nowMs
                            moveSeek(direction, SeekSteps.TAP_STEP_SEC)
                        } else {
                            seekEnteredByRightAtMs = 0L
                            if (seekHoldDirection != direction) {
                                seekHoldDirection = direction
                                seekHoldStartMs = nowMs
                                seekLastRepeatStepMs = nowMs - SeekSteps.REPEAT_INTERVAL_MS
                            }
                            if (nowMs - seekLastRepeatStepMs >= SeekSteps.REPEAT_INTERVAL_MS) {
                                seekLastRepeatStepMs = nowMs
                                val progDurationSec = programOverlay.displayedProgram()?.durationSec ?: 0L
                                val step = SeekSteps.holdStepSec(nowMs - seekHoldStartMs, progDurationSec)
                                moveSeek(direction, step)
                            } else {
                                scheduleSeekAutoCommit()
                            }
                        }
                        return true
                    }
                    // 按左直接进入回看并落到最近可回看点（落后 1 分钟）；回看中单按右快进、连按两下右开右侧节目单；
                    // 直播态按右直接打开右侧节目单
                    val wasOverlayShown = programOverlay.isShown
                    val canStartSeek = isPlaying && !drawerOpen &&
                        (direction < 0 || catchupStreamStartAtSec != null)
                    if (canStartSeek) {
                        if (!wasOverlayShown) {
                            val channel = channels.getOrNull(channelIndex)
                            if (channel != null) {
                                showProgramOverlay(channel, ProgramOverlay.MANUAL_DURATION_MS)
                            }
                        }
                        if (enterSeekMode(direction)) {
                            val nowMs = SystemClock.uptimeMillis()
                            seekHoldDirection = direction
                            seekHoldStartMs = nowMs
                            seekLastRepeatStepMs = nowMs
                            seekEnteredByRightAtMs = if (
                                seekActive &&
                                direction > 0 &&
                                event.repeatCount == 0 &&
                                catchupStreamStartAtSec != null
                            ) {
                                nowMs
                            } else {
                                0L
                            }
                            if (event.repeatCount == 0) rootView.playTvSound(navSound)
                            return true
                        }
                    }
                    if (event.repeatCount == 0) {
                        rootView.playTvSound(navSound)
                        if (direction > 0) {
                            openGuidePanel()
                        } else if (wasOverlayShown || !canStartSeek) {
                            // 刚为尝试进回看才把浮层打开时，回看进不去就保留刚打开的浮层，别立刻又关掉
                            toggleProgramOverlay()
                        }
                    }
                    return true
                }

                KeyEvent.KEYCODE_INFO -> {
                    if (event.repeatCount == 0) {
                        rootView.playTvSound(SoundEffectConstants.CLICK)
                        toggleProgramOverlay()
                    }
                    return true
                }

                KeyEvent.KEYCODE_GUIDE -> {
                    if (event.repeatCount == 0) {
                        rootView.playTvSound(SoundEffectConstants.CLICK)
                        openGuidePanel()
                    }
                    return true
                }

                KeyEvent.KEYCODE_MENU -> {
                    if (event.repeatCount == 0) {
                        cancelSeekMode()
                        rootView.playTvSound(SoundEffectConstants.CLICK)
                        ensureChannelDrawer().open(channels.getOrNull(channelIndex))
                    }
                    return true
                }

                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER,
                -> {
                    // 进度模式里确定键 = 从圆球位置起播，不再顺手开侧边栏
                    if (seekActive) {
                        rootView.playTvSound(SoundEffectConstants.CLICK)
                        commitSeekMode()
                        return true
                    }
                    if (event.repeatCount == 0) {
                        rootView.playTvSound(SoundEffectConstants.CLICK)
                        ensureChannelDrawer().open(channels.getOrNull(channelIndex))
                    }
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun consumeChannelKey(event: KeyEvent, delta: Int): Boolean {
        if (event.repeatCount == 0) {
            switchChannel(delta)
        } else {
            previewChannelInFullscreen(delta)
        }
        return true
    }

    /** 全屏长按上下键连续换台：先即时更新信息浮层，松手/停顿 140ms 后再去抖取流 */
    private fun previewChannelInFullscreen(delta: Int) {
        if (channelIndex < 0 || channels.size < 2) return
        if (delta != 0) lastSwitchDirection = if (delta < 0) -1 else 1
        handler.removeCallbacks(neighborPrefetchRunnable)
        val targetIndex = (channelIndex + delta + channels.size) % channels.size
        val channel = channels.getOrNull(targetIndex) ?: return
        cancelDelayedRetry()
        retryBackoff.reset()
        clearCatchupState()
        // 先去后台把这一路的地址取好，140ms 后真换过去时能省掉取流这一段
        player.prefetch(channel)
        channelIndex = targetIndex
        showProgramOverlay(channel)
        pendingDrawerSwitchChannel = channel
        handler.removeCallbacks(drawerSwitchRunnable)
        handler.postDelayed(drawerSwitchRunnable, DRAWER_SWITCH_DEBOUNCE_MS)
    }

    private fun registerBackCallback() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // API 33+ 的返回键走 OnBackInvokedCallback，不经过 dispatchKeyEvent：
            // 「暂停时按任意键继续」要在这里也生效，和低版本行为一致
            val callback = OnBackInvokedCallback {
                if (!resumeIfPaused()) handleBackNavigation()
            }
            backInvokedCallback = callback
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                callback,
            )
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("GestureBackNavigation")
    @Deprecated("Fallback for API < 33; API 33+ uses OnBackInvokedCallback")
    override fun onBackPressed() {
        handleBackNavigation()
    }

    private fun handleBackNavigation() {
        if (guideOpen) {
            guidePanel?.close()
            lastBackPressAt = -BACK_EXIT_WINDOW_MS
            return
        }
        if (drawerOpen) {
            channelDrawer?.close()
            lastBackPressAt = -BACK_EXIT_WINDOW_MS
            return
        }
        // 进度模式先退出来，这一下不算退出流程
        if (seekActive) {
            cancelSeekMode()
            return
        }
        // 回看中按返回 = 快速回到直播；之后照旧按两次返回退出应用
        if (catchupStreamStartAtSec != null) {
            exitCatchupToLive()
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastBackPressAt <= BACK_EXIT_WINDOW_MS) {
            finish()
        } else {
            lastBackPressAt = now
            showChannelCard("再按一次返回退出", CardKind.TRANSIENT, BACK_EXIT_WINDOW_MS)
        }
    }

    private fun selectChannelFromDrawer(channel: Channel) {
        val pending = pendingDrawerSwitchChannel
        cancelPendingDrawerSwitch()
        val targetIdx = Channels.indexOfPid(channels, channel.pid)
        if (targetIdx < 0) return
        // 这个台已经在起播/重连途中（预览提交或 close 时的 flush 刚发过），确认键不用再取一次流
        if (!isPlaying && loadingChannelPid == channel.pid) return
        if (pending?.pid == channel.pid) {
            channelIndex = targetIdx
            commitChannelSwitch(channel)
            showProgramOverlay(channel)
        } else if (targetIdx != channelIndex || !isPlaying || catchupStreamStartAtSec != null) {
            // 先清掉旧台回看态再更新停靠浮层，避免手机点选新台时首帧短暂错显旧回看节目与时间
            clearCatchupState()
            if (drawerOpen) {
                dockOverlayToActivePanel(channel)
            }
            switchToIndex(targetIdx)
        }
    }

    /** 侧边栏内上下键实时换台：右侧信息和进度立刻切过去，取流做轻微去抖 */
    private fun previewChannelInDrawer(channel: Channel) {
        val targetIdx = Channels.indexOfPid(channels, channel.pid)
        if (targetIdx < 0) return
        cancelDelayedRetry()
        retryBackoff.reset()
        clearCatchupState()
        player.prefetch(channel)
        channelIndex = targetIdx
        Log.d(TAG, "drawer preview -> ${channel.name}")
        if (drawerOpen) {
            dockOverlayToActivePanel(channel)
        }
        pendingDrawerSwitchChannel = channel
        handler.removeCallbacks(drawerSwitchRunnable)
        handler.postDelayed(drawerSwitchRunnable, DRAWER_SWITCH_DEBOUNCE_MS)
    }

    private fun selectQualityFromDrawer(definition: YspClient.Definition) {
        if (definition.fn != player.defn || !isPlaying) {
            applyQualityInternal(definition)
        }
    }

    /**
     * 换解码方式：按设备记住，重新起播当前频道让新清单生效。
     * 严格档位只在该类解码器里选；AUTO 保留硬解 → 软解兜底。
     */
    private fun selectDecoderMode(mode: DecoderMode) {
        if (mode == decoderMode) return
        decoderMode = mode
        PlaybackSettings.saveDecoderMode(this, mode)
        player.setDecoderMode(mode)
        channelDrawer?.setDecoderMode(mode)
        val channel = channels.getOrNull(channelIndex) ?: return
        Log.d(TAG, "decoder mode -> $mode")
        loadChannel(channel, title = "正在切换解码方式", subtitle = "请稍候…")
    }

    /** 设置页「主题配色」：深色 / 浅色 / 自动，即时热切换全应用配色，不断流不重建页面 */
    private fun selectThemeMode(mode: ThemeMode) {
        if (mode == themeMode) return
        themeMode = mode
        PlaybackSettings.saveThemeMode(this, mode)
        channelDrawer?.setThemeMode(mode)
        Log.d(TAG, "theme mode -> $mode")
        refreshThemeIfNeeded()
    }

    private fun refreshThemeIfNeeded() {
        if (!OklchTheme.sync(this, themeMode)) return
        val palette = OklchTheme.palette
        previewBounds.applyTheme(palette)
        programOverlay.applyTheme(palette)
        levelIndicator.applyTheme(palette)
        applyChannelCardTheme(palette)
        touchGuide?.let { applyPillStyle(it, palette) }
        channelDrawer?.applyTheme(palette)
        guidePanel?.applyTheme(palette)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (themeMode == ThemeMode.AUTO) refreshThemeIfNeeded()
    }

    /**
     * 设置页的「时间显示」：关闭 / 显示（仅浮层）/ 常显（浮层收起后右上角时钟继续留着）。
     * 和画质/解码方式一样按设备记住，切换即时生效，不用重播。
     */
    private fun selectClockMode(mode: ClockMode) {
        if (mode == clockMode) return
        clockMode = mode
        PlaybackSettings.saveClockMode(this, mode)
        channelDrawer?.setClockMode(mode)
        Log.d(TAG, "clock mode -> $mode")
        applyClockMode()
    }

    /** 设置页「网速显示」：关闭（不显示不采样）/ 显示（仅浮层）/ 常显（浮层收起后继续保留实时上下行网速） */
    private fun selectNetSpeedMode(mode: NetSpeedMode) {
        if (mode == netSpeedMode) return
        netSpeedMode = mode
        PlaybackSettings.saveNetSpeedMode(this, mode)
        channelDrawer?.setNetSpeedMode(mode)
        Log.d(TAG, "net speed mode -> $mode")
        applyNetSpeedMode()
    }

    /** 电视端设置页「开机自启」：默认关闭，开启后开机完成自动直达上次观看频道 */
    private fun selectAutoStartMode(mode: AutoStartMode) {
        if (mode == autoStartMode) return
        autoStartMode = mode
        PlaybackSettings.saveAutoStartMode(this, mode)
        channelDrawer?.setAutoStartMode(mode)
        Log.d(TAG, "auto-start mode -> $mode")
    }

    private fun applyClockMode() {
        programOverlay.setClockMode(clockMode)
    }

    private fun applyNetSpeedMode() {
        programOverlay.setNetSpeedMode(netSpeedMode)
    }

    /** 手机全屏双击在「适应 / 铺满」两种等比无变形模式间切换（拉伸留在设置页），并弹出轻提示胶囊 */
    private fun cycleAspectMode() {
        val next = if (aspectMode == AspectMode.CROP) AspectMode.FIT else AspectMode.CROP
        selectAspectMode(next)
        val label = if (next == AspectMode.FIT) "适应" else "铺满"
        showChannelCard(
            "画面比例：$label",
            CardKind.TRANSIENT,
            ASPECT_HINT_DURATION_MS,
            icon = KubaiIcons.ASPECT_RATIO,
        )
    }

    /** 画面比例即时生效，不用重新取流 */
    private fun selectAspectMode(mode: AspectMode) {
        if (mode == aspectMode) return
        val prevMode = aspectMode
        aspectMode = mode
        PlaybackSettings.saveAspectMode(this, mode)
        channelDrawer?.setAspectMode(mode)
        Log.d(TAG, "aspect mode -> $mode")
        val shrunk = drawerOpen || guideOpen
        // 「铺满 → 适应」若立刻切 SCALE_TO_FIT，第 0 帧容器仍为铺满宽会短暂横向拉伸；
        // 过渡期先保裁剪比例让容器平滑缩回原宽高比，落位后再切回 SCALE_TO_FIT，全程零变形
        val deferScaling = prevMode == AspectMode.CROP && mode == AspectMode.FIT && !shrunk
        if (!deferScaling) {
            player.setVideoScalingMode(mode.scalingMode())
        }
        updatePreviewBounds(
            shrunk = shrunk,
            animate = true,
            onComplete = if (deferScaling) {
                { if (!isDestroyed) player.setVideoScalingMode(aspectMode.scalingMode()) }
            } else {
                null
            },
        )
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun AspectMode.scalingMode(): Int =
        if (this == AspectMode.CROP) {
            C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
        } else {
            // 适应屏幕和拉伸铺满都由解码器拉满 Surface；适应屏幕的 Surface 本身已经是视频比例
            C.VIDEO_SCALING_MODE_SCALE_TO_FIT
        }

    private fun flushPendingDrawerSwitch() {
        val channel = pendingDrawerSwitchChannel
        if (channel != null) {
            pendingDrawerSwitchChannel = null
            handler.removeCallbacks(drawerSwitchRunnable)
            commitChannelSwitch(channel)
        }
    }

    private fun cancelPendingDrawerSwitch() {
        pendingDrawerSwitchChannel = null
        handler.removeCallbacks(drawerSwitchRunnable)
    }

    private fun commitChannelSwitch(channel: Channel) {
        // 换台就是换直播：回看那档到头了（预览滚动也会路过这里）
        // 用播放器里的回看状态判断：页面那份在 previewChannelInDrawer 里已经提前清掉了
        val wasCatchup = player.catchupStartAtSec != null
        clearCatchupState()
        if (!isPlaying) {
            // 同一个台正在起播/重连：去抖提交和恢复重试撞在一起时别再发一次取流
            if (loadingChannelPid == channel.pid) return
            loadChannel(channel)
            return
        }
        // 滚出去又滚回正在看的台：这一路还在放，别再取一次流。
        // 回看里滚回来不算，要走下面的换台才能真正回到直播
        if (!wasCatchup && channel.pid == player.channel?.pid) {
            Log.d(TAG, "same channel, keep playing: ${channel.name}")
            return
        }
        beginSwitchHint("加载中…")
        player.switch(channel)
    }

    private fun switchChannel(delta: Int) {
        if (channelIndex < 0 || channels.size < 2) return
        if (delta != 0) lastSwitchDirection = if (delta < 0) -1 else 1
        switchToIndex((channelIndex + delta + channels.size) % channels.size)
    }

    private fun switchToIndex(targetIndex: Int) {
        val channel = channels.getOrNull(targetIndex) ?: return
        clearPendingInteractionCallbacks()
        cancelDelayedRetry()
        retryBackoff.reset()
        // 换台就是换直播：回看状态（浮层「回看」徽标、节目块）一起摘掉
        clearCatchupState()
        channelIndex = targetIndex
        Log.d(TAG, "switch -> ${channel.name}")

        if (!isPlaying) {
            loadChannel(channel)
            return
        }
        showProgramOverlay(channel)
        beginSwitchHint("加载中…")
        player.switch(channel)
    }

    private fun applyQualityInternal(definition: YspClient.Definition) {
        val fn = definition.fn
        val channel = channels.getOrNull(channelIndex) ?: return
        if (qualityState.isStableTarget(fn)) {
            val decision = qualityState.cancelToStable(isPlaying)
            if (decision != null) {
                Log.d(TAG, "quality switch cancelled, back to ${decision.targetFn}")
                revertQuality(channel, decision)
                if (isPlaying) showProgramOverlay(channel)
            } else if (!isPlaying) {
                loadChannel(channel)
            }
            return
        }
        cancelDelayedRetry()
        qualityState.beginSwitch(player.defn)
        Log.d(TAG, "quality -> $fn")
        currentQualityName = definition.name
        programOverlay.updateQuality(currentQualityName)
        if (!isPlaying) {
            player.setDefn(fn)
            loadChannel(channel)
            return
        }
        showProgramOverlay(channel)
        beginSwitchHint("切换画质…")
        // NativePlayer.switchQuality 内部会按播放位置折算新起点，并在新流挂上后通过 onCatchupStreamApplied 回传；
        // 这里不再提前修改 catchupStreamStartAtSec，免得换画质失败回退或中途退后台时被重复累加一次位置
        player.switchQuality(fn)
    }

    private fun setCoverMessage(title: String, subtitle: String) {
        statusTitle.text = Typography.format(title)
        statusSubtitle.text = Typography.format(subtitle)
        statusSubtitle.visibility = View.VISIBLE
    }

    /** 加载/重连时让顶部红杠呼吸；停播或报错时保持静止，两种状态一眼分得出来 */
    private fun startLoadingPulse() {
        statusAccent.alpha = 1f
        val animator = accentPulse ?: ObjectAnimator.ofFloat(statusAccent, View.ALPHA, 1f, 0.35f).apply {
            duration = PULSE_DURATION_MS
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
        }.also { accentPulse = it }
        if (!animator.isRunning) animator.start()
    }

    private fun stopLoadingPulse() {
        accentPulse?.cancel()
        statusAccent.alpha = 1f
    }

    /** 加载/出错遮罩：出现时直接亮起（马上要给人看），并补齐隐藏期间跳过的尺寸与文案缩放 */
    private fun showCover() {
        previewBounds.syncCoverOnShow()
        cover.animate().cancel()
        cover.alpha = 1f
        cover.visibility = View.VISIBLE
    }

    /** 出画后把黑场淡出：遮罩是整块纯黑，一帧切开就是一次硬切 */
    private fun fadeOutCover() {
        if (cover.visibility != View.VISIBLE) return
        cover.animate().cancel()
        cover.animate()
            .alpha(0f)
            .setDuration(Motion.COVER_FADE_MS)
            .setInterpolator(Motion.FLUID_IN_OUT)
            .withEndAction {
                if (isPlaying) cover.visibility = View.GONE
            }
            .start()
    }

    private fun resetPlaybackAttempt(stopPlayer: Boolean = false) {
        cancelDelayedRetry()
        cancelSwitchHint()
        setPauseScrimVisible(false, immediate = true)
        clearStickyCard()
        if (stopPlayer) player.stop()
        isPlaying = false
        loadingChannelPid = null
    }

    private fun showStaticErrorCover(channel: Channel?, title: String, subtitle: String) {
        resetPlaybackAttempt(stopPlayer = true)
        currentQualityName = ""
        programOverlay.updateQuality("")
        setCoverMessage(title, subtitle)
        stopLoadingPulse()
        showCover()
        syncPreviewLayout(channel)
    }

    private fun loadChannel(
        channel: Channel,
        title: String = loadingTitle(channel.name),
        subtitle: String = LOADING_SUBTITLE,
    ) {
        resetPlaybackAttempt()
        loadingChannelPid = channel.pid
        showedInitialOverlay = false
        setCoverMessage(title, subtitle)
        showCover()
        startLoadingPulse()
        syncPreviewLayout(channel)
        val reason = CKey.unavailableReason()
        if (reason != null) {
            showEngineUnavailable(reason)
            return
        }
        // 回看中的一切重载（重连、换画质、换解码方式、回前台）都接着回看，不悄悄回到直播
        val catchupAt = catchupStreamStartAtSec
        if (catchupAt != null) player.load(channel, catchupAt) else player.load(channel)
    }

    private fun showEngineUnavailable(reason: String) {
        Log.e(TAG, "can't play, cKey engine unavailable: $reason")
        showStaticErrorCover(channels.getOrNull(channelIndex), "播放组件加载失败", "请退出并重新打开应用")
    }

    private fun onPanelDragCanceled(fromRight: Boolean) {
        if (fromRight) guideDragging = false else drawerDragging = false
        programOverlay.cancelDockDrag()
        updatePreviewBounds(shrunk = true, animate = true, durationMs = Motion.DRAWER_SNAP_BACK_MS)
    }

    /** 左右面板开合共用编排：左侧选台栏靠左、右侧节目单靠右，画面与浮层镜像同步过渡 */
    private fun onPanelVisibilityChanged(fromRight: Boolean, open: Boolean) {
        if (!open) {
            if (fromRight) {
                guideDragging = false
            } else {
                drawerDragging = false
                flushPendingDrawerSwitch()
            }
        }
        val channel = channels.getOrNull(channelIndex)
        updateChannelCardInset()
        if (open && channel != null) {
            handler.removeCallbacks(neighborPrefetchRunnable)
            levelIndicator.hide()
            hideCardIf(CardKind.TRANSIENT)
            updatePreviewBounds(shrunk = true, animate = true, durationMs = Motion.DRAWER_OPEN_MS)
            dockOverlayToActivePanel(channel)
        } else {
            updatePreviewBounds(shrunk = false, animate = true, durationMs = Motion.DRAWER_CLOSE_MS)
            programOverlay.setDocked(false, 0, null)
        }
    }

    private fun syncOverlayDockedBounds(panelWidthPx: Int, edge: ProgramOverlay.DockEdge) {
        val totalW = rootView.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val rect = previewBounds.computeDockedRect(
            panelWidthPx = panelWidthPx,
            onRight = edge == ProgramOverlay.DockEdge.RIGHT,
        )
        programOverlay.setDockedVideoBounds(rect, totalW, panelWidthPx, edge)
    }

    private fun syncActiveDockedOverlayBounds() {
        when {
            drawerOpen -> syncOverlayDockedBounds(channelDrawer!!.panelWidth, ProgramOverlay.DockEdge.LEFT)
            guideOpen -> syncOverlayDockedBounds(guidePanel?.panelWidth ?: 0, ProgramOverlay.DockEdge.RIGHT)
        }
    }

    private fun dockOverlayToActivePanel(channel: Channel?): Boolean = when {
        drawerOpen -> {
            val width = channelDrawer!!.panelWidth
            syncOverlayDockedBounds(width, ProgramOverlay.DockEdge.LEFT)
            programOverlay.setDocked(true, width, channel)
            true
        }

        guideOpen -> {
            val width = guidePanel?.panelWidth ?: 0
            syncOverlayDockedBounds(width, ProgramOverlay.DockEdge.RIGHT)
            programOverlay.setDocked(true, width, channel, ProgramOverlay.DockEdge.RIGHT)
            true
        }

        else -> false
    }

    /** 根据左右面板是否展开，同步视频/状态遮罩的区域以及浮层停靠状态 */
    private fun syncPreviewLayout(channel: Channel?) {
        if (channel != null && dockOverlayToActivePanel(channel)) {
            updatePreviewBounds(shrunk = true)
        } else {
            updatePreviewBounds(shrunk = false)
            if (!isPlaying) programOverlay.hide(immediate = true)
        }
    }

    /** 根布局尺寸变化（分屏、投屏分辨率切换、折叠屏展开）：重排侧边栏、节目单、预览和停靠浮层 */
    private fun onRootSizeChanged() {
        channelDrawer?.updateLayoutForScreenWidth(rootView.width)
        guidePanel?.updateLayoutForScreenWidth(rootView.width)
        updateChannelCardInset()
        val channel = channels.getOrNull(channelIndex)
        if (dockOverlayToActivePanel(channel)) {
            updatePreviewBounds(shrunk = true)
        } else {
            updatePreviewBounds(shrunk = false)
        }
    }

    /** 带符号面板宽度：正数 = 左侧选台栏宽，负数 = 右侧节目单宽（含跟手拉出过程） */
    private fun activePanelInset(): Int = when {
        guideOpen || guideDragging -> -(guidePanel?.panelWidth ?: 0)
        else -> channelDrawer?.panelWidth ?: 0
    }

    private fun updatePreviewBounds(
        shrunk: Boolean,
        animate: Boolean = false,
        durationMs: Long = if (shrunk) Motion.DRAWER_OPEN_MS else Motion.DRAWER_CLOSE_MS,
        onComplete: (() -> Unit)? = null,
    ) {
        previewBounds.updateBounds(shrunk, animate, durationMs, onComplete)
    }

    /**
     * 面板跟手开合：画面按拖动进度从预览位连续放大到全屏，面板走到哪画面长到哪；
     * 顶部频道名和底部节目块也按同一个进度从停靠位滑回全屏位（「归位」）。
     */
    private fun applyPanelDragProgress(progress: Float) {
        if (!previewBounds.applyPanelDragProgress(progress)) return
        if (guideOpen || guideDragging) {
            guideDragging = true
        } else {
            drawerDragging = true
        }
        programOverlay.setDockDragProgress(progress.coerceIn(0f, 1f))
    }

    private fun cancelPreviewAnimation() {
        previewBounds.cancelAnimation()
    }

    private fun showProgramOverlay(
        channel: Channel,
        durationMs: Long = ProgramOverlay.DEFAULT_DURATION_MS,
    ) {
        if (drawerOpen || guideOpen || drawerDragging || guideDragging) return
        hideCardIf(CardKind.TRANSIENT)
        programOverlay.show(
            channel = channel,
            qualityLabel = currentQualityName,
            durationMs = durationMs,
        )
    }

    private fun toggleProgramOverlay() {
        if (!isPlaying || drawerOpen || guideOpen) return
        if (programOverlay.isShown) {
            programOverlay.hide()
        } else {
            val channel = channels.getOrNull(channelIndex) ?: return
            ProgramGuide.refresh(this, channelPids)
            showProgramOverlay(channel, ProgramOverlay.MANUAL_DURATION_MS)
        }
    }

    /**
     * 手机全屏轻点：暂停态先恢复播放；正常播放时显隐信息与进度浮层（附左侧「选台」拉手）；
     * 未出画/断流遮罩态直接开选台侧边栏方便换台。
     */
    private fun onSingleTapFullscreen() {
        if (resumeIfPaused()) return
        if (!isPlaying) {
            ensureChannelDrawer().open(channels.getOrNull(channelIndex))
            return
        }
        toggleProgramOverlay()
    }

    /** 顶栏「☰ 频道名」/ 画质等显式打开侧边栏入口；节目单在右边，先把它收起来 */
    private fun openDrawerFromTap(tab: ChannelDrawer.OpenTab = ChannelDrawer.OpenTab.CHANNEL) {
        if (resumeIfPaused()) return
        handler.removeCallbacks(singleTapFullscreenRunnable)
        if (guideOpen) guidePanel?.close(immediate = true)
        ensureChannelDrawer().open(channels.getOrNull(channelIndex), initialTab = tab)
    }

    /**
     * 打开右侧节目单：电视直播态按右键、手机点「● 回看中」徽标或从右半屏往中间滑都能到。
     * 左侧选台栏和它互斥，开着的话先收起来，避免画面被两边同时挤成一条。
     */
    private fun openGuidePanel() {
        if (guideOpen || isFinishing || isDestroyed) return
        handler.removeCallbacks(singleTapFullscreenRunnable)
        cancelSeekMode()
        if (drawerOpen) {
            // 先收侧栏：收起时会提交待切换的台，节目单要跟着最新的那个台走
            channelDrawer?.close(immediate = true)
            drawerDragging = false
        }
        val channel = channels.getOrNull(channelIndex) ?: return
        ensureGuidePanel().open(channel, currentCatchupTimeSec())
    }

    // ---------- 回看进度模式（遥控器左右键、手机拖进度条圆球） ----------

    private fun enterSeekMode(direction: Int): Boolean {
        val channel = channels.getOrNull(channelIndex) ?: return false
        if (!CatchupPolicy.canSeek(channel.pid)) {
            Log.d(TAG, "seek ignored (${CatchupPolicy.status(channel.pid)}): ${channel.name}")
            showChannelCard(CatchupPolicy.blockedMessage(channel.pid), CardKind.TRANSIENT, 4000)
            return true
        }
        if (!programOverlay.isSeekable) return false
        val prog = programOverlay.displayedProgram() ?: return false
        val now = YspClient.serverNowSec()
        seekStartSec = prog.startAt
        seekEndSec = minOf(prog.startAt + prog.durationSec, now)
        if (seekEndSec <= seekStartSec) return false
        val initial = if (catchupStreamStartAtSec != null) {
            val currentPos = (player.catchupStartAtSec ?: catchupStreamStartAtSec!!) + player.currentPositionSec
            seekOriginSec = currentPos.coerceIn(seekStartSec, seekEndSec)
            val next = currentPos + direction * SeekSteps.TAP_STEP_SEC
            if (direction < 0 && ProgramOverlay.isNearLiveEdge(next, now)) {
                now - IntentSanitizer.CATCHUP_MIN_LAG_SEC
            } else {
                next
            }
        } else {
            // 直播态按左直接落到服务端允许的最近回看点（落后 1 分钟），不再额外多减 10 秒
            val maxCatchupSec = now - IntentSanitizer.CATCHUP_MIN_LAG_SEC
            if (maxCatchupSec <= seekStartSec) return false
            seekOriginSec = now
            maxCatchupSec
        }
        val clamped = initial.coerceIn(seekStartSec, seekEndSec)
        seekTargetSec = if (ProgramOverlay.isNearLiveEdge(clamped, now)) seekEndSec else clamped
        seekActive = true
        programOverlay.beginSeek(seekTargetSec, originSec = seekOriginSec, animate = true)
        scheduleSeekAutoCommit()
        return true
    }

    private fun moveSeek(direction: Int, stepSec: Long) {
        if (!seekActive) return
        val now = YspClient.serverNowSec()
        val prog = programOverlay.displayedProgram()
        if (prog != null) {
            seekStartSec = prog.startAt
            seekEndSec = minOf(prog.startAt + prog.durationSec, now).coerceAtLeast(seekStartSec)
        } else if (seekEndSec < seekStartSec) {
            seekEndSec = seekStartSec
        }
        val next = if (direction < 0 && ProgramOverlay.isNearLiveEdge(seekTargetSec, now)) {
            // 从直播边缘往回退：先落到「落后直播 1 分钟」的最近可回看点
            (now - IntentSanitizer.CATCHUP_MIN_LAG_SEC).coerceIn(seekStartSec, seekEndSec)
        } else {
            (seekTargetSec + direction * stepSec).coerceIn(seekStartSec, seekEndSec)
        }
        seekTargetSec = if (direction > 0 && ProgramOverlay.isNearLiveEdge(next, now)) seekEndSec else next
        programOverlay.previewSeek(seekTargetSec, animate = true)
        scheduleSeekAutoCommit()
    }

    private fun scheduleSeekAutoCommit() {
        handler.removeCallbacks(seekCommitRunnable)
        handler.postDelayed(seekCommitRunnable, SEEK_AUTO_COMMIT_MS)
    }

    /** 确定键/停顿自动生效：从圆球位置起播 */
    private fun commitSeekMode() {
        handler.removeCallbacks(seekCommitRunnable)
        seekHoldDirection = 0
        seekEnteredByRightAtMs = 0L
        if (!seekActive) return
        val target = seekTargetSec
        seekActive = false
        programOverlay.endSeek(committed = true)
        seekCatchupTo(target)
    }

    /** 返回键/上下键/菜单键退出进度模式：圆球平滑弹回实际位置，什么也不起播 */
    private fun cancelSeekMode() {
        handler.removeCallbacks(seekCommitRunnable)
        seekHoldDirection = 0
        seekEnteredByRightAtMs = 0L
        if (!seekActive) return
        seekActive = false
        programOverlay.endSeek(committed = false)
    }

    /**
     * 从任意时刻起播：直播 → 进入回看；回看 → 换回看起点（同一个换台无缝机制，上一路放到新流首帧）。
     * 目标推到直播边（距直播不足 60 秒）时直接回到正常直播。节目名用浮层显示的那档，节目块不闪。
     */
    private fun seekCatchupTo(targetSec: Long) {
        val channel = channels.getOrNull(channelIndex) ?: return
        if (!CatchupPolicy.canSeek(channel.pid)) {
            Log.d(TAG, "seek ignored (${CatchupPolicy.status(channel.pid)}): ${channel.name}")
            showChannelCard(CatchupPolicy.blockedMessage(channel.pid), CardKind.TRANSIENT, 4000)
            return
        }
        if (ProgramOverlay.isNearLiveEdge(targetSec, YspClient.serverNowSec())) {
            if (catchupStreamStartAtSec != null) {
                exitCatchupToLive()
            } else {
                programOverlay.dropSeekPreview()
            }
            return
        }
        val prog = programOverlay.displayedProgram()
        openOrSeekCatchup(
            channel = channel,
            targetSec = targetSec,
            title = prog?.title.orEmpty(),
            progStartSec = prog?.startAt ?: targetSec,
            progDurationSec = prog?.durationSec ?: 0L,
            loadingTitle = loadingTitle(channel.name),
            switchHint = "跳转中…",
            switchHintDelayMs = SEEK_SWITCH_HINT_MS,
        )
    }

    private fun applyChannelCardTheme(palette: ThemePalette) {
        channelCard.background = hudPillDrawable(dp(Spacing.PILL_RADIUS).toFloat(), palette)
        channelCardText.setTextColor(palette.hudText)
        channelCardText.setShadowLayer(PILL_TEXT_SHADOW_RADIUS, 0f, PILL_TEXT_SHADOW_DY, palette.hudTextShadow)
        channelCardIcon.setColor(if (channelCardIconBrandTint) palette.brand else palette.hudText)
    }

    /** 底部居中的轻量状态提示。[durationMs] 不大于 0 就一直留着，直到下次调用或状态恢复 */
    private fun showChannelCard(
        text: String,
        kind: CardKind,
        durationMs: Long,
        icon: KubaiIconSpec? = defaultCardIcon(kind),
        iconFilled: Boolean = kind == CardKind.PAUSED,
        iconTintBrand: Boolean = false,
    ) {
        // 提示卡片和节目浮层都在底部：浮层淡出，别让它和卡片一帧同时消失
        if (!drawerOpen && !guideOpen) programOverlay.hide(immediate = false)
        handler.removeCallbacks(hideCardRunnable)
        cardKind = kind
        channelCardIconBrandTint = iconTintBrand
        if (icon != null) {
            channelCardIcon.setIcon(icon)
            channelCardIcon.setFilled(iconFilled)
            channelCardIcon.setColor(if (iconTintBrand) OklchTheme.palette.brand else OklchTheme.palette.hudText)
            channelCardIcon.visibility = View.VISIBLE
            channelCardIcon.play()
        } else {
            channelCardIcon.stopAnimation()
            channelCardIcon.visibility = View.GONE
        }
        channelCardText.text = Typography.format(text)
        updateChannelCardInset()
        if (channelCard.visibility != View.VISIBLE) {
            channelCard.alpha = 0f
            channelCard.translationY = dp(Spacing.MOTION_FLOAT_SHIFT).toFloat()
            channelCard.scaleX = CARD_ENTRY_SCALE
            channelCard.scaleY = CARD_ENTRY_SCALE
            channelCard.visibility = View.VISIBLE
        }
        channelCard.animate()
            .alpha(1f)
            .translationY(0f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(Motion.CARD_FADE_IN_MS)
            .setInterpolator(Motion.FLUID_SPRING)
            .start()
        if (durationMs > 0) handler.postDelayed(hideCardRunnable, durationMs)
    }

    private fun defaultCardIcon(kind: CardKind): KubaiIconSpec? = when (kind) {
        CardKind.PAUSED -> KubaiIcons.PAUSE
        CardKind.STALLED -> KubaiIcons.LOADER
        CardKind.NONE, CardKind.TRANSIENT -> null
    }

    /**
     * 打开/收起左右面板或安全区变化时同步卡片定位：
     * - 面板展开时抬高到停靠底栏上方，避免压住节目标题与进度条，并在另一侧画幅内严格居中；
     * - 限制最大宽度并留出安全边距，防止长文案贴边或溢出到侧栏上。
     */
    private fun updateChannelCardInset() {
        val safeH = dp(Spacing.CARD_SAFE_H_MARGIN)
        val drawerW = if (drawerOpen) channelDrawer?.panelWidth ?: 0 else 0
        val guideW = if (guideOpen) guidePanel?.panelWidth ?: 0 else 0
        val leftBound = if (drawerW > 0) drawerW else cutoutLeft
        val rightBound = if (guideW > 0) guideW else cutoutRight
        // FrameLayout.CENTER_HORIZONTAL 的水平偏移为 leftMargin - rightMargin，取边界一半即可在 [leftBound, W - rightBound] 严格居中
        val targetLeft = leftBound / 2 + safeH
        val targetRight = rightBound / 2 + safeH
        val baseBottomDp = when {
            drawerW > 0 || guideW > 0 -> {
                if (isTelevision) Spacing.CARD_BOTTOM_DOCKED_TV else Spacing.CARD_BOTTOM_DOCKED_PHONE
            }
            else -> Spacing.CARD_BOTTOM_FULL
        }
        val targetBottom = dp(baseBottomDp) + cutoutBottom
        val rootW = rootView.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val iconReserve = if (channelCardIcon.visibility == View.VISIBLE) {
            dp((if (isTelevision) TV_CARD_ICON_DP else PHONE_CARD_ICON_DP) + Spacing.PILL_ICON_GAP)
        } else {
            0
        }
        val maxTextW = (
            rootW - leftBound - rightBound - safeH * 2 - channelCard.paddingLeft - channelCard.paddingRight - iconReserve
            ).coerceAtLeast(dp(120))
        if (channelCardText.maxWidth != maxTextW) {
            channelCardText.maxWidth = maxTextW
        }
        (channelCard.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            if (lp.leftMargin != targetLeft || lp.rightMargin != targetRight || lp.bottomMargin != targetBottom) {
                lp.leftMargin = targetLeft
                lp.rightMargin = targetRight
                lp.bottomMargin = targetBottom
                channelCard.layoutParams = lp
            }
        }
    }

    /** 收起提示卡片：淡出后再置为 GONE */
    private fun hideChannelCard() {
        handler.removeCallbacks(hideCardRunnable)
        cardKind = CardKind.NONE
        channelCard.animate().cancel()
        if (channelCard.visibility != View.VISIBLE) {
            channelCardIcon.stopAnimation()
            channelCard.visibility = View.GONE
            channelCard.alpha = 1f
            channelCard.translationY = 0f
            channelCard.scaleX = 1f
            channelCard.scaleY = 1f
            return
        }
        channelCard.animate()
            .alpha(0f)
            .translationY(dp(Spacing.MOTION_FLOAT_SHIFT).toFloat())
            .scaleX(CARD_ENTRY_SCALE)
            .scaleY(CARD_ENTRY_SCALE)
            .setDuration(Motion.CARD_FADE_OUT_MS)
            .setInterpolator(Motion.FLUID_IN_OUT)
            .withEndAction {
                if (cardKind == CardKind.NONE) {
                    channelCardIcon.stopAnimation()
                    channelCard.visibility = View.GONE
                    channelCard.scaleX = 1f
                    channelCard.scaleY = 1f
                }
            }
            .start()
    }

    // ---------- 应用内更新 ----------

    /** 更新只改设置页里那格的状态文字，画面上不弹任何提示 */
    private fun onUpdateState(state: UpdateManager.State) {
        val installed = BuildConfig.VERSION_NAME
        val actionVerb = if (isTelevision) "按确定" else "点击"
        updateDetail = when (state) {
            UpdateManager.State.Idle -> "当前 v$installed"
            UpdateManager.State.Checking -> "正在检查…"
            UpdateManager.State.UpToDate -> "已是最新版本"
            is UpdateManager.State.Available -> "发现 v${state.version}，${actionVerb}更新"
            is UpdateManager.State.Downloading -> "正在下载 ${state.percent}%…"
            is UpdateManager.State.ReadyToInstall -> "正在启动安装…"
            UpdateManager.State.PermissionRequired -> "请先开启安装权限"
            is UpdateManager.State.Failed -> "${state.message}，${actionVerb}重试"
        }
        updateHighlight = state is UpdateManager.State.Available ||
            state is UpdateManager.State.Downloading ||
            state is UpdateManager.State.PermissionRequired ||
            state is UpdateManager.State.Failed
        channelDrawer?.setUpdateState(updateDetail, updateHighlight)
        // 没有「安装未知应用」权限时把用户带到系统设置页，回来会自动接着装；
        // 页面重建 attach() 回放旧状态时不自动跳，等用户手动再按确定时才跳
        if (updateAttached && state == UpdateManager.State.PermissionRequired) {
            openInstallPermissionSettings()
        }
    }

    /** 打开本应用的「安装未知应用」权限页；电视上没有这个页面时退到应用详情 */
    private fun openInstallPermissionSettings(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        val packageUri = Uri.parse("package:$packageName")
        val direct = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, packageUri)
        if (runCatching { startActivity(direct) }.isSuccess) return true
        val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
        return runCatching { startActivity(fallback) }.isSuccess
    }

    private fun beginSwitchHint(label: String, delayMs: Long = SLOW_SWITCH_HINT_MS) {
        switching = true
        switchHintLabel = label
        slowSwitchShown = false
        handler.removeCallbacks(slowSwitchRunnable)
        handler.postDelayed(slowSwitchRunnable, delayMs)
    }

    private fun cancelSwitchHint() {
        switching = false
        slowSwitchShown = false
        handler.removeCallbacks(slowSwitchRunnable)
        programOverlay.clearLoading()
    }

    private fun requestPrograms() {
        if (epgRequested) return
        epgRequested = true
        ProgramGuide.refresh(this, channelPids)
    }

    override fun onDefinitions(definitions: List<YspClient.Definition>, currentFn: String) {
        if (isFinishing || isDestroyed) return
        // 换画质过程中的 appliedFn/switchApplied 记账不能省，续期重报同一份清单时也要走
        qualityState.onDefinitions(currentFn)
        // 静默续期每次都重报同一份清单（官方 TVK 也走 onNetVideoInfo）：不变就不重刷侧边栏和设置页
        if (definitions == lastDefinitions && currentFn == lastActualFn) return
        lastDefinitions = definitions
        lastActualFn = currentFn
        currentQualityName = definitions.firstOrNull { it.fn == currentFn }?.name.orEmpty()
        channelDrawer?.setDefinitions(definitions, currentFn)
        programOverlay.updateQuality(currentQualityName)

        val fallbackFn = AudioCapability.pickPlayableFallback(definitions, currentFn) ?: return
        val channel = channels.getOrNull(channelIndex)
        if (channel != null && fallbackFn != player.defn) {
            Log.w(TAG, "quality $currentFn can't be played on this device, fall back to $fallbackFn")
            player.setDefn(fallbackFn)
            loadChannel(channel)
        }
    }

    override fun onVideoAspectChanged(aspectRatio: Float) {
        if (isFinishing || isDestroyed || drawerDragging || guideDragging) return
        if (rootView.width <= 0 || rootView.height <= 0) return
        val shrunk = drawerOpen || guideOpen
        if (shrunk) syncActiveDockedOverlayBounds()
        updatePreviewBounds(shrunk = shrunk)
        updatePipParams()
    }

    override fun onPlaying() {
        if (isFinishing || isDestroyed) return
        val channel = channels.getOrNull(channelIndex)
        cancelDelayedRetry()
        retryBackoff.onPlaying(SystemClock.elapsedRealtime())

        qualityState.onPlaying(player.defn)?.let { Channels.saveLastDefn(this, it) }

        val wasSlowSwitch = slowSwitchShown
        // 新流真正出画了：seek 提交后钉在提交处的圆球让位给实际进度（没提交过时空操作）
        programOverlay.dropSeekPreview()
        isPlaying = true
        loadingChannelPid = null
        stopLoadingPulse()
        clearStickyCard()
        fadeOutCover()
        cancelSwitchHint()

        if (channel != null) {
            // 真正出画的是播放器挂着的那个台；channelIndex 可能已经被侧边栏预览滚到下一个了。
            // 「记住上次观看」只能记确实出过画面的台，否则下次冷启动会恢复到一个从没播出来的台。
            val played = player.channel ?: channel
            Channels.saveLastPid(this, played.pid)
            channelDrawer?.setPlayingChannel(played)
            guidePanel?.setPlayingChannel(played)
            if (drawerOpen || guideOpen) {
                showedInitialOverlay = true
                if (!drawerDragging && !guideDragging) updatePreviewBounds(shrunk = true)
                dockOverlayToActivePanel(channel)
            } else if (drawerDragging || guideDragging) {
                showedInitialOverlay = true
            } else if (!showedInitialOverlay || wasSlowSwitch) {
                showedInitialOverlay = true
                showProgramOverlay(channel)
            } else if (programOverlay.isShown) {
                programOverlay.refresh()
            }
        }
        requestPrograms()
        // 出画后静默预取当前频道回看节目单（按频道缓存 30 分钟、不轮询），便于立刻判断当前节目能否回看并决定是否显示进度球
        ensureCatchupGuide()
        scheduleDrawerPrewarm()
        scheduleSnapshotWarmup()
        scheduleStartUpdateCheck()
        scheduleNeighborPrefetch()
        maybeShowTouchGuide()
        updatePipParams()
    }

    /** 直播出画后延后 400 ms 低优预热选台缩略图（退后台返回时也能从本地磁盘秒热回内存） */
    private fun scheduleSnapshotWarmup() {
        if (isFinishing || isDestroyed || !isPlaying || drawerOpen) return
        handler.removeCallbacks(snapshotWarmupRunnable)
        handler.postDelayed(snapshotWarmupRunnable, SNAPSHOT_WARMUP_DELAY_MS)
    }

    private fun warmInitialSnapshots() {
        if (isFinishing || isDestroyed || !isPlaying || drawerOpen) return
        val currentPid = (player.channel ?: channels.getOrNull(channelIndex))?.pid.orEmpty()
        val orderedPids = buildWarmupPids(
            channels = channels,
            currentPid = currentPid,
            favoritePids = Channels.favoritePids(this),
            includeAll = !SnapshotLoader.isLowRamDevice,
        )
        if (orderedPids.isEmpty()) return
        val now = ProgramGuide.nowSec()
        val urls = LinkedHashSet<String>(orderedPids.size)
        for (pid in orderedPids) {
            val url = ProgramGuide.snapshotUrl(pid, now)
            if (url.isNotEmpty()) urls.add(url)
        }
        if (urls.isNotEmpty()) SnapshotLoader.prefetch(urls)
    }

    /** 电视全屏直播稳态后，按最近一次切台方向静默预取下一台纯地址（零分片流量，扫台秒切） */
    private fun scheduleNeighborPrefetch() {
        handler.removeCallbacks(neighborPrefetchRunnable)
        if (!isTelevision || catchupStreamStartAtSec != null || drawerOpen || guideOpen || channels.size < 2) return
        handler.postDelayed(neighborPrefetchRunnable, NEIGHBOR_PREFETCH_DELAY_MS)
    }

    private fun prefetchNextNeighbor() {
        if (isFinishing || isDestroyed || !isPlaying || catchupStreamStartAtSec != null) return
        if (drawerOpen || guideOpen || channels.size < 2) return
        val current = player.channel ?: channels.getOrNull(channelIndex) ?: return
        val idx = Channels.indexOfPid(channels, current.pid)
        if (idx < 0) return
        val step = if (lastSwitchDirection < 0) -1 else 1
        val next = channels[(idx + step + channels.size) % channels.size]
        if (next.pid != current.pid) {
            player.prefetch(next, immediate = true, warmMedia = false)
        }
    }

    override fun onPausedByOtherApp() {
        if (!resumed || isFinishing || isDestroyed) return
        setPauseScrimVisible(true)
        showChannelCard(pausedText(), CardKind.PAUSED, 0)
    }

    /** 若处于暂停态则恢复播放并返回 true（调用方据此吞掉本次按键/点击） */
    private fun resumeIfPaused(): Boolean {
        if (player.playWhenReady) return false
        player.resume()
        // 系统没把音频焦点还回来时 playWhenReady 仍是 false（ExoPlayer 同步更新）：
        // 别把暂停卡片藏了，也别吞掉这次按键，否则用户按返回都退不出去
        if (!player.playWhenReady) return false
        setPauseScrimVisible(false)
        hideCardIf(CardKind.PAUSED)
        return true
    }

    /** 音频焦点暂停时叠一层 30% 柔和暗幕，一眼区分“主动暂停”与“画面卡住” */
    private fun setPauseScrimVisible(visible: Boolean, immediate: Boolean = false) {
        pauseScrim.animate().cancel()
        if (visible) {
            if (pauseScrim.visibility != View.VISIBLE) {
                pauseScrim.alpha = 0f
                pauseScrim.visibility = View.VISIBLE
            }
            if (immediate) {
                pauseScrim.alpha = 1f
            } else {
                pauseScrim.animate()
                    .alpha(1f)
                    .setDuration(Motion.SCRIM_FADE_MS)
                    .setInterpolator(Motion.FLUID_IN_OUT)
                    .start()
            }
        } else {
            if (pauseScrim.visibility != View.VISIBLE) return
            if (immediate) {
                pauseScrim.alpha = 0f
                pauseScrim.visibility = View.GONE
            } else {
                pauseScrim.animate()
                    .alpha(0f)
                    .setDuration(Motion.SCRIM_FADE_MS)
                    .setInterpolator(Motion.FLUID_IN_OUT)
                    .withEndAction {
                        if (pauseScrim.alpha == 0f) pauseScrim.visibility = View.GONE
                    }
                    .start()
            }
        }
    }

    override fun onStalled() {
        if (isFinishing || isDestroyed || !isPlaying || switching || seekActive) return
        showChannelCard(STALLED_TEXT, CardKind.STALLED, 0)
    }

    override fun onBufferingRecovered() {
        if (isFinishing || isDestroyed) return
        hideCardIf(CardKind.STALLED)
    }

    private fun clearStickyCard() {
        setPauseScrimVisible(false)
        hideCardIf(CardKind.STALLED)
        hideCardIf(CardKind.PAUSED)
    }

    private fun hideCardIf(kind: CardKind) {
        if (cardKind != kind) return
        hideChannelCard()
    }

    override fun onError(reason: String) {
        if (isFinishing || isDestroyed) return
        val channel = channels.getOrNull(channelIndex) ?: return
        Log.d(TAG, "error on ${channel.name}: $reason")
        if (reason.contains("iretcode=12")) {
            // 服务端暂停了直播信号：回看入口和拖动也一起关掉，别让用户反复点
            CatchupPolicy.markUnavailable(channel.pid)
            programOverlay.refresh()
            guidePanel?.refresh()
        }
        failCurrent(channel, reason, "正在重新连接…")
    }

    override fun onStreamLost() {
        if (isFinishing || isDestroyed) return
        val channel = channels.getOrNull(channelIndex) ?: return
        failCurrent(channel, "", "信号波动，正在重连…")
    }

    /** 回看的 VOD 播完了 = 追上了直播头：重新取流转普通直播 */
    override fun onCatchupWindowEnded() {
        if (isFinishing || isDestroyed) return
        val channel = channels.getOrNull(channelIndex) ?: return
        Log.d(TAG, "catchup caught up to live, back to ${channel.name}")
        showChannelCard("已追上实时进度，正在切回直播", CardKind.TRANSIENT, 4000)
        clearCatchupState()
        loadChannel(channel)
    }

    /**
     * 回看流被服务端标成了 DRM 加密（liveinfo `encrypt != 0`，CCTV15、CCTV16 这类频道），
     * 需要官方 KMS 许可解出内容密钥才能放。我们没有许可，密文直接交给解码器会花屏、
     * 画面停在上一路直播的残帧上。清掉回看状态退回直播，把话说明白。
     */
    override fun onCatchupDrmProtected() {
        if (isFinishing || isDestroyed) return
        val channel = channels.getOrNull(channelIndex) ?: return
        Log.w(TAG, "catchup unavailable (DRM protected), back to live: ${channel.name}")
        // 这份名单是实测快照；运行中发现 DRM 就把它补进去，之后这个频道的回看入口和拖动都关掉
        CatchupPolicy.markDrm(channel.pid)
        programOverlay.refresh()
        guidePanel?.refresh()
        val liveAlready = isPlaying && player.channel?.pid == channel.pid && player.catchupStartAtSec == null
        clearCatchupState()
        showChannelCard("该频道暂不支持回看，已回到直播", CardKind.TRANSIENT, 4000)
        if (!liveAlready) loadChannel(channel)
    }

    /** 回看流挂上播放器：静默续期会把起点往后折，页面跟着播放器走，重连/退后台才不会跳回更早的位置 */
    override fun onCatchupStreamApplied(startAtSec: Long) {
        if (isFinishing || isDestroyed) return
        if (catchupStreamStartAtSec == startAtSec) return
        Log.d(TAG, "catchup stream start -> $startAtSec")
        catchupStreamStartAtSec = startAtSec
        guidePanel?.setWatchingCatchup(startAtSec)
        bindCatchupOverlay()
    }

    // ---------- 回看 ----------

    private fun applyCatchupSession(
        streamStartSec: Long?,
        watchingSec: Long,
        title: String,
        progStartSec: Long,
        progDurationSec: Long,
    ) {
        catchupStreamStartAtSec = streamStartSec
        catchupTitle = title
        catchupProgramStartAtSec = progStartSec
        catchupProgramDurationSec = progDurationSec
        bindCatchupOverlay()
        guidePanel?.setWatchingCatchup(watchingSec)
        ensureCatchupGuide()
    }

    /** 窗口内直接 seekTo，否则无缝切流/冷载入回看，共用一套会话绑定逻辑 */
    private fun openOrSeekCatchup(
        channel: Channel,
        targetSec: Long,
        title: String,
        progStartSec: Long,
        progDurationSec: Long,
        loadingTitle: String,
        loadingSubtitle: String = LOADING_SUBTITLE,
        switchHint: String,
        switchHintDelayMs: Long = SLOW_SWITCH_HINT_MS,
    ) {
        if (isPlaying && player.channel?.pid == channel.pid && player.seekCatchup(targetSec)) {
            applyCatchupSession(player.catchupStartAtSec, targetSec, title, progStartSec, progDurationSec)
            programOverlay.dropSeekPreview()
            showProgramOverlay(channel)
            Log.d(TAG, "catchup in-window -> ${channel.name} 「$title」from $targetSec")
            return
        }
        applyCatchupSession(targetSec, targetSec, title, progStartSec, progDurationSec)
        Log.d(TAG, "catchup -> ${channel.name} 「$title」from $targetSec")
        if (!isPlaying) {
            loadChannel(channel, title = loadingTitle, subtitle = loadingSubtitle)
            return
        }
        showProgramOverlay(channel)
        beginSwitchHint(switchHint, delayMs = switchHintDelayMs)
        player.switch(channel, targetSec)
    }

    /**
     * 记下回看起点（外部 intent 只带 playbacktime 时还没有节目名）：
     * 浮层先只挂「回看」徽标，节目单到了由 [resolveCatchupTitle] 补上节目块。
     */
    private fun beginCatchupState(playbacktime: Long) {
        applyCatchupSession(playbacktime, playbacktime, "", playbacktime, 0L)
    }

    /** 从一档节目的片头开始回看（节目单页选中、外部 intent 带回看起点） */
    private fun startCatchup(channel: Channel, program: CatchupProgram) {
        if (!CatchupPolicy.canCatchup(channel.pid)) {
            Log.d(TAG, "catchup ignored (${CatchupPolicy.status(channel.pid)}): ${channel.name}")
            showChannelCard(CatchupPolicy.blockedMessage(channel.pid), CardKind.TRANSIENT, 4000)
            return
        }
        clearPendingInteractionCallbacks()
        cancelDelayedRetry()
        retryBackoff.reset()
        openOrSeekCatchup(
            channel = channel,
            targetSec = program.startAt,
            title = program.title,
            progStartSec = program.startAt,
            progDurationSec = program.durationSec,
            loadingTitle = program.title,
            loadingSubtitle = "正在加载回看…",
            switchHint = "加载中…",
        )
    }

    /** 回到直播：清掉回看状态重新取流；本来就在直播就什么都不做 */
    private fun exitCatchupToLive() {
        if (catchupStreamStartAtSec == null) return
        val channel = channels.getOrNull(channelIndex) ?: return
        Log.d(TAG, "catchup -> back to live ${channel.name}")
        clearCatchupState()
        showChannelCard("已回到直播", CardKind.TRANSIENT, LIVE_BACK_HINT_DURATION_MS)
        if (!isPlaying) {
            loadChannel(channel)
            return
        }
        beginSwitchHint("加载中…")
        player.switch(channel)
    }

    /** 节目单页选中一档节目：目标台不是当前台就先挪 channelIndex，再从片头开始回看 */
    private fun selectCatchupProgram(pid: String, program: CatchupProgram) {
        val channel = channels.firstOrNull { it.pid == pid } ?: return
        val currentPid = player.channel?.pid ?: channels.getOrNull(channelIndex)?.pid
        if (pid != currentPid) {
            val targetIdx = Channels.indexOfPid(channels, pid)
            if (targetIdx < 0) return
            channelIndex = targetIdx
        }
        startCatchup(channel, program)
    }

    /** 清掉回看状态：浮层回直播的样子，侧边栏「回看中」标记也摘掉 */
    private fun clearCatchupState() {
        // 没在回看就什么都不做：徽标、节目块、「回看中」标记都是和起点一起挂上去的
        if (catchupStreamStartAtSec == null) return
        catchupStreamStartAtSec = null
        catchupTitle = ""
        catchupProgramStartAtSec = 0
        catchupProgramDurationSec = 0
        programOverlay.clearCatchupSession()
        guidePanel?.setWatchingCatchup(null)
    }

    /** 把回看会话绑到浮层：节目块用节目自己的时间轴，进度按播放位置推算 */
    private fun bindCatchupOverlay() {
        val streamStart = catchupStreamStartAtSec ?: return
        programOverlay.setCatchupSession(
            title = catchupTitle.ifEmpty { "回看" },
            startAt = catchupProgramStartAtSec,
            durationSec = catchupProgramDurationSec,
        ) {
            val activeStart = player.catchupStartAtSec
            if (activeStart != null && activeStart == streamStart) {
                (activeStart - catchupProgramStartAtSec) + player.currentPositionSec
            } else {
                // 新回看流尚未首帧出画时，不拿旧流的 currentPositionSec 乱加，直接对齐目标起点
                streamStart - catchupProgramStartAtSec
            }
        }
    }

    /** 当前回看实际播到的时刻（服务器时间，秒）；普通直播为 null，切流在途时不叠加旧流播放时长 */
    private fun currentCatchupTimeSec(): Long? = resolveCatchupTimeSec(
        sessionStartSec = catchupStreamStartAtSec,
        playerStartSec = player.catchupStartAtSec,
        playerPositionSec = player.currentPositionSec,
    )

    /** 重连、退后台之前把已播到的位置折进回看起点：以播放器真实流基址为准，保证多次调用幂等不重复累加 */
    private fun foldCatchupPosition() {
        if (catchupStreamStartAtSec == null) return
        val base = player.catchupStartAtSec ?: return
        val pos = player.currentPositionSec
        // 更短的零头不值得折，直接从上次的起点重连
        if (pos < CATCHUP_FOLD_MIN_POS_SEC) return
        Log.d(TAG, "catchup fold position: +${pos}s")
        catchupStreamStartAtSec = base + pos
        bindCatchupOverlay()
        guidePanel?.setWatchingCatchup(catchupStreamStartAtSec)
    }

    /** 回看那档的节目单到了（或还没到）：到了就把节目名补进浮层 */
    private fun resolveCatchupTitle() {
        val startAt = catchupStreamStartAtSec ?: return
        if (catchupProgramDurationSec > 0) return
        val pid = player.channel?.pid ?: channels.getOrNull(channelIndex)?.pid ?: return
        val guide = CatchupGuides.guide(pid) ?: return
        val program = guide.programs.lastOrNull { it.covers(startAt) } ?: return
        if (!guide.channelPlayable || !program.playable) return
        catchupTitle = program.title
        catchupProgramStartAtSec = program.startAt
        catchupProgramDurationSec = program.durationSec
        bindCatchupOverlay()
    }

    /** 回看要用节目名（浮层、节目单页标「回看中」）：后台去取一份，取到经 guideListener 回来 */
    private fun ensureCatchupGuide() {
        val pid = player.channel?.pid ?: channels.getOrNull(channelIndex)?.pid ?: return
        CatchupGuides.ensure(this, pid)
    }

    private fun failCurrent(channel: Channel, reason: String, retrySubtitle: String) {
        // 后台初始化 cKey 引擎彻底失败时，不进入重试退避，直接提示原因
        CKey.unavailableReason()?.let {
            qualityState.clearPendingSwitch()
            showEngineUnavailable(it)
            return
        }
        val decision = qualityState.onFailure(isPlaying)
        if (decision != null) {
            Log.w(TAG, "quality ${player.defn} doesn't work ($reason), back to ${decision.targetFn}")
            revertQuality(channel, decision)
            // 必须在 revertQuality（内部调用 cancelSwitchHint）之后弹提示，避免被慢换台卡片清理顺手抹掉
            showChannelCard("当前画质暂不可用，已切回原画质", CardKind.TRANSIENT, 4000)
            return
        }
        if (catchupStreamStartAtSec != null) {
            // 回看失败：先把已播到的位置折进回看起点（重连后接着刚才的地方看，不回到片头）。
            // 连着几轮都放不出来就不在这档节目上耗着，回到直播——不播版权文案，
            // 回看失败更可能是这一档取不到或已过回看窗口
            if (isPlaying) foldCatchupPosition()
            if (retryBackoff.failureStreak >= CATCHUP_FAILURE_FALLBACK) {
                Log.w(TAG, "catchup keeps failing (#${retryBackoff.failureStreak}), fall back to live")
                showChannelCard("该节目暂无法回看，已回到直播", CardKind.TRANSIENT, 4000)
                clearCatchupState()
            }
            recover(channel, retrySubtitle)
            return
        }
        if (isCopyrightRestricted(reason)) {
            showCopyrightRestricted(channel)
            return
        }
        recover(channel, retrySubtitle)
    }

    /** 服务端因版权/停播拒绝下发直播信号：直接展示官方停播文案，隔 60 秒后台静默重查一次 */
    private fun showCopyrightRestricted(channel: Channel) {
        showStaticErrorCover(channel, COPYRIGHT_TITLE, copyrightSubtitle())
        retryScheduled = true
        handler.postDelayed(delayedRetryRunnable, RetryBackoff.MAX_DELAY_MS)
    }

    private fun revertQuality(channel: Channel, decision: QualityState.RevertDecision) {
        cancelSwitchHint()
        player.setDefn(decision.targetFn)
        currentQualityName = lastDefinitions.firstOrNull { it.fn == decision.targetFn }?.name.orEmpty()
        programOverlay.updateQuality(currentQualityName)
        // 设置页还开着时撤回到原来那一档，把选中状态改回去，免得红色停在放不出来的档位上
        channelDrawer?.setDefinitions(lastDefinitions, decision.targetFn)
        if (decision.needsReload) {
            loadChannel(channel)
        } else {
            // 上一路仍在播：取消在途取流，同时让当前流继续受看门狗和断流监听保护
            player.cancelPendingSwitch()
        }
    }

    private fun recover(channel: Channel, retrySubtitle: String) {
        val delayMs = retryBackoff.onFailure(SystemClock.elapsedRealtime())
        if (delayMs == 0L) {
            Log.d(TAG, "recover (#${retryBackoff.failureStreak}) ${channel.name}")
            loadChannel(channel, title = loadingTitle(channel.name), subtitle = retrySubtitle)
            return
        }
        Log.d(TAG, "recover (#${retryBackoff.failureStreak}) ${channel.name} in $delayMs ms")
        showStaticErrorCover(channel, GIVE_UP_TITLE, giveUpSubtitle())
        updatePipParams()
        retryScheduled = true
        handler.postDelayed(delayedRetryRunnable, delayMs)
    }

    private fun cancelDelayedRetry() {
        retryScheduled = false
        handler.removeCallbacks(delayedRetryRunnable)
    }

    private fun retryIfWaiting() {
        if (!retryScheduled) return
        if (!retryBackoff.canNetworkRetry(SystemClock.elapsedRealtime())) return
        Log.d(TAG, "network is back, retry now")
        delayedRetryRunnable.run()
    }

    private fun watchNetwork(enable: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || enable == watchingNetwork) return
        val manager = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        try {
            if (enable) {
                manager.registerDefaultNetworkCallback(networkCallback)
            } else {
                manager.unregisterNetworkCallback(networkCallback)
            }
            watchingNetwork = enable
        } catch (t: Throwable) {
            Log.w(TAG, "network callback: $enable failed", t)
        }
    }

    override fun onStart() {
        super.onStart()
        watchNetwork(true)
        if (!reloadOnStart) return
        reloadOnStart = false
        channels.getOrNull(channelIndex)?.let { loadChannel(it) }
        ProgramGuide.refresh(this, channelPids)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // RUNNING_LOW 这一档从 API 35 起废弃，但 Android 14 及以前还会发，老盒子靠它放掉快照
        @Suppress("DEPRECATION")
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            SnapshotLoader.trim()
            CatchupGuides.trim()
            player.trimCaches()
            if (!drawerOpen) channelDrawer?.clearSnapshots()
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        SnapshotLoader.trim()
        CatchupGuides.trim()
        player.trimCaches()
        if (!drawerOpen) channelDrawer?.clearSnapshots()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // 手机端正在播放时按 Home 切走自动进入画中画（Android 12+ 同时支持无缝手势自动入画）
        if (!supportsPip() || !isPlaying || isFinishing || isDestroyed) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !isInPictureInPictureMode) {
            try {
                enterPictureInPictureMode(buildPipParams())
            } catch (t: Throwable) {
                Log.w(TAG, "enter PiP failed: ${t.message}")
            }
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            // 小窗只留纯净视频：取消延迟单击与进回看定时、清理拖动标记，并收起侧边栏、节目单、浮层和所有悬浮提示
            handler.removeCallbacks(singleTapFullscreenRunnable)
            cancelSeekMode()
            drawerDragging = false
            guideDragging = false
            channelDrawer?.close(immediate = true)
            guidePanel?.close(immediate = true)
            programOverlay.hide(immediate = true)
            levelIndicator.hide(immediate = true)
            hideTouchGuide(immediate = true)
            hideCardIf(CardKind.TRANSIENT)
            // 先停掉 close() 触发的形变补间，再直接对齐小窗全屏
            cancelPreviewAnimation()
            updatePreviewBounds(shrunk = false)
            if (isPlaying && !player.playWhenReady) {
                resumeIfPaused()
            }
        } else {
            hideSystemBars()
            updatePreviewBounds(shrunk = false)
            programOverlay.restorePersistentHeaderIfNeeded()
            updatePipParams()
        }
    }

    private fun supportsPip(): Boolean =
        !isTelevision &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    @TargetApi(Build.VERSION_CODES.O)
    private fun buildPipParams(): PictureInPictureParams {
        val ratio = player.videoAspectRatio
            .takeIf { it.isFinite() && it > 0f }
            ?.coerceIn(PIP_MIN_ASPECT, PIP_MAX_ASPECT)
            ?: (16f / 9f)
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(Rational((ratio * 1000f).roundToInt(), 1000))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(isPlaying && !isFinishing)
            builder.setSeamlessResizeEnabled(true)
        }
        return builder.build()
    }

    private fun updatePipParams() {
        if (!supportsPip() || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            setPictureInPictureParams(buildPipParams())
        } catch (t: Throwable) {
            Log.w(TAG, "update PiP params failed: ${t.message}")
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (themeMode == ThemeMode.AUTO) refreshThemeIfNeeded()
        if (!resumeIfPaused() && isPlaying && !player.playWhenReady) {
            setPauseScrimVisible(true)
            showChannelCard(pausedText(), CardKind.PAUSED, 0)
        }
        updatePipParams()
        // 从系统「安装未知应用」设置页回来：权限给了就接着装
        UpdateManager.retryInstallIfPossible()
        // 应用可能一直挂着不重启，回前台顺手看一眼（6 小时内查过就跳过）
        if (isPlaying) UpdateManager.checkIfDue()
    }

    override fun onPause() {
        resumed = false
        // Android 7.0+ 支持分屏和画中画：进入画中画时系统往往先回调 onPause 再把
        // isInPictureInPictureMode 置为 true，在 onPause 里暂停会把画中画直接冻住；
        // 按官方规范，API 24+ 统一推迟到真正不可见的 onStop 再停流。
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            player.pause()
        }
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        watchNetwork(false)
        clearPendingInteractionCallbacks()
        cancelDelayedRetry()
        cancelSwitchHint()
        setPauseScrimVisible(false, immediate = true)
        clearStickyCard()
        hideTouchGuide(immediate = true)
        channelDrawer?.let {
            it.close(immediate = true)
            it.clearSnapshots()
        }
        guidePanel?.close(immediate = true)
        SnapshotLoader.trim()
        stopLoadingPulse()
        loadingChannelPid = null
        // 停页面不需要看到过渡：把可能在跑的形变收掉，直接对齐
        cancelPreviewAnimation()
        updatePreviewBounds(shrunk = false)
        programOverlay.hide(immediate = true)
        // 回看：把已播到的位置折进回看起点，回前台接着刚才的地方看，而不是回到片头
        foldCatchupPosition()
        reloadOnStart = true
        player.stop()
    }

    override fun onDestroy() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            backInvokedCallback?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
            backInvokedCallback = null
        }
        if (ProgramGuide.onUpdated === guideListener) ProgramGuide.onUpdated = null
        if (CatchupGuides.onUpdated === guideListener) CatchupGuides.onUpdated = null
        UpdateManager.detach(updateStateListener)
        handler.removeCallbacksAndMessages(null)
        touchController.destroy()
        cancelPreviewAnimation()
        stopLoadingPulse()
        cover.animate().cancel()
        pauseScrim.animate().cancel()
        channelCard.animate().cancel()
        channelCardIcon.stopAnimation()
        touchGuide?.animate()?.cancel()
        programOverlay.destroy()
        levelIndicator.destroy()
        channelDrawer?.destroy()
        guidePanel?.destroy()
        player.release()
        super.onDestroy()
    }

    /** 统一清掉在途换台、seek 自动提交、延迟单击、预建和拖动标记 */
    private fun clearPendingInteractionCallbacks() {
        cancelPendingDrawerSwitch()
        cancelSeekMode()
        handler.removeCallbacks(singleTapFullscreenRunnable)
        handler.removeCallbacks(drawerPrewarmRunnable)
        drawerPrewarmScheduled = false
        handler.removeCallbacks(startUpdateCheckRunnable)
        handler.removeCallbacks(neighborPrefetchRunnable)
        handler.removeCallbacks(snapshotWarmupRunnable)
        drawerDragging = false
        guideDragging = false
    }

    private fun loadingTitle(name: String): String = name.ifEmpty { "正在连接" }

    private fun giveUpSubtitle(): String {
        val howToSwitch = if (isTelevision) "按上下键或确定键" else "轻点屏幕"
        return "稍后将自动重连，也可${howToSwitch}切换其他频道"
    }

    private fun copyrightSubtitle(): String =
        if (isTelevision) COPYRIGHT_SUBTITLE_TV else COPYRIGHT_SUBTITLE_TOUCH

    private fun pausedText(): String =
        if (isTelevision) PAUSED_TEXT_TV else PAUSED_TEXT_TOUCH

    internal data class VideoRect(val left: Int, val top: Int, val width: Int, val height: Int)

    companion object {
        const val EXTRA_PID = "pid"
        const val EXTRA_NAME = "name"
        const val EXTRA_DEFN = "defn"
        const val EXTRA_PLAYBACKTIME = "playbacktime"

        private const val TAG = "YspPlayer"
        private const val BACK_EXIT_WINDOW_MS = 2000L
        private const val SLOW_SWITCH_HINT_MS = 1200L
        private const val SEEK_SWITCH_HINT_MS = 450L
        /** 遥控器左右键停手后多久自动起播（按确定键可不等延迟立刻起播） */
        private const val SEEK_AUTO_COMMIT_MS = 1_400L
        /** 空闲回看态连按两下右键展开右侧节目单的判定窗口（毫秒） */
        private const val DOUBLE_TAP_KEY_MS = 480L
        private const val PAUSE_SCRIM_COLOR = 0x4D000000
        private const val PILL_TEXT_SHADOW_RADIUS = 2.5f
        private const val PILL_TEXT_SHADOW_DY = 1f
        private const val CARD_ENTRY_SCALE = 0.94f
        private const val TV_CARD_ICON_DP = 18
        private const val PHONE_CARD_ICON_DP = 15
        private const val DRAWER_PREWARM_DELAY_MS = 1500L
        private const val SNAPSHOT_WARMUP_DELAY_MS = 400L
        private const val UPDATE_CHECK_DELAY_MS = 8000L
        private const val NEIGHBOR_PREFETCH_DELAY_MS = 1200L
        private const val WARMUP_GROUP_FIRST_SCREEN = 8
        private const val WARMUP_LOW_RAM_LIMIT = 20
        private val WARMUP_CENTER_OFFSETS = intArrayOf(0, 1, -1, 2, -2, 3, -3, 4, -4)
        private const val ASPECT_HINT_DURATION_MS = 2200L
        private const val FAVORITE_HINT_DURATION_MS = 1500L
        private const val LIVE_BACK_HINT_DURATION_MS = 1800L
        /** Android 画中画比例限制为 1/2.39 .. 2.39，稍微收紧防浮点越界 */
        private const val PIP_MIN_ASPECT = 0.42f
        private const val PIP_MAX_ASPECT = 2.38f
        private const val TOUCH_GUIDE_DURATION_MS = 5000L
        private const val TOUCH_GUIDE_FADE_MS = 300L
        private const val TOUCH_GUIDE_TEXT = "轻点开关控制栏 · 右滑选台 · 左滑节目单 · 上下滑调亮度/音量"
        private const val PULSE_DURATION_MS = 1200L
        private const val DRAWER_SWITCH_DEBOUNCE_MS = 140L
        /** 回看这档连着放不出来就回到直播，不在死节目上耗着（2 次立刻重试 + 1 轮退避之后） */
        private const val CATCHUP_FAILURE_FALLBACK = 3
        /** 折算回看位置的最小已播时长：更短的零头不值得折，直接从上次的起点重连 */
        private const val CATCHUP_FOLD_MIN_POS_SEC = 5L

        private const val COVER_SUBTITLE_COLOR = 0xFFB5B5B5.toInt()
        private const val COVER_TITLE_FULL_SP = 22f
        private const val COVER_SUB_FULL_SP = 15f

        private const val LOADING_SUBTITLE = "正在加载…"
        private const val COPYRIGHT_TITLE = "应版权方要求，暂停提供直播信号"
        private const val COPYRIGHT_SUBTITLE_TV = "按上下键或确定键切换其他频道"
        private const val COPYRIGHT_SUBTITLE_TOUCH = "轻点屏幕切换其他频道"
        private const val GIVE_UP_TITLE = "直播信号暂时中断"
        private const val STALLED_TEXT = "当前网络较慢，正在缓冲…"
        private const val PAUSED_TEXT_TV = "播放已暂停，按任意键继续"
        private const val PAUSED_TEXT_TOUCH = "播放已暂停，轻点屏幕继续"

        /**
         * 生成首帧出画后的缩略图预热顺序（去重）：
         * 1. 当前台所在分组以当前台为中心的 9 槽（一开侧边栏即 0 ms 满图）；
         * 2. 收藏与其余分组首屏前 8 台（切到「卫视」/「收藏」直接满图）；
         * 3. 非低内存设备补齐剩余频道，低内存设备封顶 [WARMUP_LOW_RAM_LIMIT] 防挤爆 3 MB LRU。
         */
        internal fun buildWarmupPids(
            channels: List<Channel>,
            currentPid: String,
            favoritePids: List<String>,
            includeAll: Boolean,
        ): List<String> {
            if (channels.isEmpty()) return emptyList()
            val maxCount = if (includeAll) channels.size else minOf(channels.size, WARMUP_LOW_RAM_LIMIT)
            val ordered = LinkedHashSet<String>(maxCount)
            fun addPid(pid: String): Boolean {
                if (ordered.size >= maxCount) return false
                ordered.add(pid)
                return ordered.size < maxCount
            }

            val byGroup = channels.groupBy { it.group }
            val currentChannel = channels.firstOrNull { it.pid == currentPid } ?: channels.first()
            val currentGroupList = byGroup[currentChannel.group].orEmpty()
            if (currentGroupList.isNotEmpty()) {
                val centerIdx = currentGroupList.indexOfFirst { it.pid == currentChannel.pid }.coerceAtLeast(0)
                val size = currentGroupList.size
                for (offset in WARMUP_CENTER_OFFSETS) {
                    val idx = if (size >= 5) {
                        ChannelDrawer.circularIndex(centerIdx, offset, size)
                    } else {
                        centerIdx + offset
                    }
                    val ch = currentGroupList.getOrNull(idx) ?: continue
                    if (!addPid(ch.pid)) return ordered.toList()
                }
            }

            val validPids = channels.mapTo(HashSet(channels.size)) { it.pid }
            var favAdded = 0
            for (pid in favoritePids) {
                if (favAdded >= WARMUP_GROUP_FIRST_SCREEN) break
                if (pid !in validPids) continue
                favAdded++
                if (!addPid(pid)) return ordered.toList()
            }

            for ((group, list) in byGroup) {
                if (group == currentChannel.group) continue
                val limit = minOf(list.size, WARMUP_GROUP_FIRST_SCREEN)
                for (i in 0 until limit) {
                    if (!addPid(list[i].pid)) return ordered.toList()
                }
            }

            if (includeAll) {
                for (ch in currentGroupList) {
                    if (!addPid(ch.pid)) return ordered.toList()
                }
                for (ch in channels) {
                    if (!addPid(ch.pid)) return ordered.toList()
                }
            }
            return ordered.toList()
        }

        /** 换算当前回看播放时刻：仅当播放器已挂上同一回看流时才叠加播放进度，避免切流在途把旧流时长加歪 */
        internal fun resolveCatchupTimeSec(
            sessionStartSec: Long?,
            playerStartSec: Long?,
            playerPositionSec: Long,
        ): Long? {
            val start = sessionStartSec ?: return null
            return if (playerStartSec != null && playerStartSec == start) {
                start + playerPositionSec.coerceAtLeast(0L)
            } else {
                start
            }
        }

        /** 判断取流错误是否属于服务端因版权/停播拒绝下发直播信号（网络本身正常） */
        internal fun isCopyrightRestricted(reason: String): Boolean {
            if (reason.isBlank()) return false
            if (reason.contains("版权") || reason.contains("受限") || reason.contains("停播")) return true
            return reason.startsWith("iretcode=") || reason.contains("liveinfo 无播放地址")
        }

        /**
         * 全屏画面的位置和尺寸。
         *
         * 适应屏幕（[AspectMode.FIT]）按视频比例居中，比例对不上时留黑边；
         * 拉伸铺满（[AspectMode.STRETCH]）和裁剪铺满（[AspectMode.CROP]）都占满整屏，
         * 区别交给解码器的缩放方式：前者拉变形，后者保持比例裁掉溢出部分。
         */
        internal fun computeVideoRect(
            screenWidth: Int,
            screenHeight: Int,
            aspectRatio: Float,
            mode: AspectMode,
        ): VideoRect {
            if (screenWidth <= 0 || screenHeight <= 0) return VideoRect(0, 0, 0, 0)
            if (mode != AspectMode.FIT) return VideoRect(0, 0, screenWidth, screenHeight)
            return computeShrunkVideoRect(
                totalWidth = screenWidth,
                totalHeight = screenHeight,
                leftInset = 0,
                leftPadding = 0,
                rightPadding = 0,
                topReserved = 0,
                bottomReserved = 0,
                aspectRatio = aspectRatio,
            )!!
        }

        /**
         * 画面要在预览位和全屏之间走一段过渡吗：调用方要求（[animate]），
         * 或者已经有一段在跑、目标又变了（[inFlight]）——这种情况从当前位置接着走，不能一步跳过去。
         */
        internal fun shouldMorphPreview(
            animate: Boolean,
            inFlight: Boolean,
            from: VideoRect?,
            to: VideoRect,
        ): Boolean = (animate || inFlight) && from != null && from != to

        /** 两个矩形之间按比例取中间值；两端宽高比相同时中间值也保持同一比例 */
        internal fun lerpVideoRect(from: VideoRect, to: VideoRect, fraction: Float): VideoRect {
            fun lerp(a: Int, b: Int): Int = (a + (b - a) * fraction).roundToInt()
            return VideoRect(
                left = lerp(from.left, to.left),
                top = lerp(from.top, to.top),
                width = lerp(from.width, to.width),
                height = lerp(from.height, to.height),
            )
        }

        /** 计算右侧缩小预览画面的居中位置和尺寸，保持视频原始比例不裁切、不与上下信息条重叠 */
        internal fun computeShrunkVideoRect(
            totalWidth: Int,
            totalHeight: Int,
            leftInset: Int,
            leftPadding: Int,
            rightPadding: Int = leftPadding,
            topReserved: Int,
            bottomReserved: Int,
            aspectRatio: Float,
        ): VideoRect? {
            val availW = totalWidth - leftInset - leftPadding - rightPadding
            val availH = totalHeight - topReserved - bottomReserved
            if (availW <= 0 || availH <= 0) return null
            val safeRatio = if (aspectRatio.isFinite() && aspectRatio > 0.2f && aspectRatio < 5f) {
                aspectRatio
            } else {
                16f / 9f
            }
            val fitW: Int
            val fitH: Int
            if (availW.toFloat() / availH.toFloat() > safeRatio) {
                fitH = availH
                fitW = (availH * safeRatio).toInt().coerceIn(1, availW)
            } else {
                fitW = availW
                fitH = (availW / safeRatio).toInt().coerceIn(1, availH)
            }
            val left = leftInset + leftPadding + (availW - fitW) / 2
            val top = topReserved + (availH - fitH) / 2
            return VideoRect(left, top, fitW, fitH)
        }
    }
}
