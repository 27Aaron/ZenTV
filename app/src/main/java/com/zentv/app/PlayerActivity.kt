package com.zentv.app

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.PictureInPictureParams
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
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
import android.view.MotionEvent
import android.view.SoundEffectConstants
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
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
import com.zentv.app.data.PlaybackSettings
import com.zentv.app.data.ProgramGuide
import com.zentv.app.data.SnapshotLoader
import com.zentv.app.data.YspClient
import com.zentv.app.player.AudioCapability
import com.zentv.app.player.CardKind
import com.zentv.app.player.IntentSanitizer
import com.zentv.app.player.SeekSteps
import com.zentv.app.player.NativePlayer
import com.zentv.app.player.QualityState
import com.zentv.app.player.RetryBackoff
import com.zentv.app.update.UpdateManager
import kotlin.math.abs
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
    private var clockMode = ClockMode.HIDDEN
    private var autoStartMode = AutoStartMode.OFF
    private lateinit var rootView: FrameLayout
    private lateinit var cover: FrameLayout
    private lateinit var coverContent: LinearLayout
    private lateinit var pauseScrim: View
    private lateinit var statusTitle: TextView
    private lateinit var statusSubtitle: TextView
    private lateinit var statusAccent: View
    private lateinit var channelCard: TextView
    private lateinit var touchGuide: TextView
    /** 首次操作提示显示过就不再显示；只在手机上有 */
    private var touchGuideShown = false
    private val hideTouchGuideRunnable = Runnable { hideTouchGuide() }
    private lateinit var levelIndicator: LevelIndicator
    private val audioManager: AudioManager by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    /** 窗口亮度（0.05~1）；小于 0 表示这次还没调过，跟随系统 */
    private var windowBrightness = -1f
    private var pullTracker: VelocityTracker? = null
    private val systemBrightnessMax: Int by lazy { resolveSystemBrightnessMax() }
    private var lastBrightnessPercent = -1
    private var lastVolumeLevel = -1
    private lateinit var shrunkCoverBackground: GradientDrawable
    private var accentPulse: ObjectAnimator? = null

    /** 画面在预览位和全屏之间过渡时的动画与两端矩形；lastVideo* 记最近一帧实际用上的整型位置（零逐帧对象分配） */
    private var previewAnimator: ValueAnimator? = null
    private var previewTargetRect: VideoRect? = null
    private var previewTargetShrunk: Boolean? = null
    private var hasLastVideoRect = false
    private var lastVideoLeft = 0
    private var lastVideoTop = 0
    private var lastVideoWidth = 0
    private var lastVideoHeight = 0
    private var previewCornerRadiusPx = 0f
    private var coverContentScale = 1f
    private var dragShrunkRect: VideoRect? = null
    private var dragFullRect: VideoRect? = null
    private var dragOnRightPanel: Boolean = false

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
        loadChannel(channel, title = "正在重新连接 ${channel.name}", subtitle = "请稍候…")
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

        // 主线程只登记身份上下文，随即在后台并行预热 .so 与引擎初始化，与 UI/ExoPlayer 构建重叠
        CKey.prepare(applicationContext)
        CKey.prewarmAsync()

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
        clockMode = PlaybackSettings.clockMode(this)
        autoStartMode = PlaybackSettings.autoStartMode(this)
        // 旧版本升级上来时若已开过开机自启，把默认禁用的 BootReceiver 同步启用
        if (autoStartMode == AutoStartMode.ON) {
            PlaybackSettings.syncBootReceiver(this, autoStartMode)
        }

        programOverlay = ProgramOverlay(this).apply {
            // 手机拖动进度条松手：从圆球位置起播（seekCatchupTo 自己处理「推到直播边=回直播」）
            onSeekCommitted = { target -> seekCatchupTo(target) }
            // 进度模式被 60 秒看门狗或浮层收起取消：同步清掉页面按键态，免得后续按确定误跳旧位置
            onSeekCanceled = {
                handler.removeCallbacks(seekCommitRunnable)
                seekActive = false
            }
            // 进度条上轻点（没拖动）：和轻点屏幕一样，收起/显示浮层
            onBarTapped = { onSingleTapFullscreen() }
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
        (levelIndicator.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            val targetTop = dp(LEVEL_INDICATOR_TOP_DP) + top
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
            onQualitySelected = { selectQualityFromDrawer(it) },
            onDecoderModeSelected = { selectDecoderMode(it) },
            onAspectModeSelected = { selectAspectMode(it) },
            onClockModeSelected = { selectClockMode(it) },
            onAutoStartModeSelected = { selectAutoStartMode(it) },
            onUpdateSelected = { UpdateManager.activate() },
            onVisibilityChanged = { onDrawerVisibilityChanged(it) },
            onFavoriteToggled = { channel, added ->
                if (isTelevision) {
                    val action = if (added) "已收藏" else "已取消收藏"
                    showChannelCard("$action ${channel.name}", CardKind.TRANSIENT, FAVORITE_HINT_DURATION_MS)
                }
            },
            onDragProgress = { applyPanelDragProgress(it) },
            onDragCanceled = {
                drawerDragging = false
                programOverlay.cancelDockDrag()
                updatePreviewBounds(shrunk = true, animate = true, durationMs = Motion.DRAWER_SNAP_BACK_MS)
            },
        )
        created.setDefinitions(lastDefinitions, lastActualFn)
        created.setDecoderMode(decoderMode)
        created.setAspectMode(aspectMode)
        created.setClockMode(clockMode)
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
            onVisibilityChanged = { onGuideVisibilityChanged(it) },
            onDragProgress = { applyPanelDragProgress(it) },
            onDragCanceled = {
                guideDragging = false
                programOverlay.cancelDockDrag()
                updatePreviewBounds(shrunk = true, animate = true, durationMs = Motion.DRAWER_SNAP_BACK_MS)
            },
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
            // 带了回看起点：进回看。目标台优先，没带 pid 就回看当前台
            if (target >= 0 && target != channelIndex) channelIndex = target
            val channel = channels.getOrNull(channelIndex) ?: return
            if (!CatchupPolicy.canCatchup(channel.pid)) {
                // DRM / 暂停信号的频道：忽略 playbacktime，继续走下面的直播分支（带 pid 就切过去直播）
                Log.d(TAG, "intent catchup ignored (${CatchupPolicy.status(channel.pid)}): ${channel.name}")
                showChannelCard(CatchupPolicy.blockedMessage(channel.pid), CardKind.TRANSIENT, 4000)
            } else {
                if (channelDrawer?.isOpen == true) channelDrawer?.close()
                if (guidePanel?.isOpen == true) guidePanel?.close()
                cancelPendingDrawerSwitch()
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
                beginSwitchHint("正在打开…")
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
        // 同一个台已经在起播途中且画质没变：不用再发一次取流
        val alreadyLoading = !isPlaying && target == channelIndex && loadingChannelPid == pid
        if (target != channelIndex || (!isPlaying && !alreadyLoading) || defnChanged) {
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

        shrunkCoverBackground = GradientDrawable().apply {
            setColor(SHRUNK_COVER_COLOR)
            cornerRadius = dp(SHRUNK_VIDEO_RADIUS_DP).toFloat()
        }

        statusAccent = View(this).apply {
            background = GradientDrawable().apply {
                setColor(BRAND_RED)
                cornerRadius = dp(2).toFloat()
            }
        }

        statusTitle = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, COVER_TITLE_FULL_SP)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            text = loadingTitle(initialName)
        }

        statusSubtitle = TextView(this).apply {
            setTextColor(GRAY_SUB)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, COVER_SUB_FULL_SP)
            gravity = Gravity.CENTER
            text = LOADING_SUBTITLE
        }

        coverContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(28), dp(24), dp(28), dp(24))
            addView(
                statusAccent,
                LinearLayout.LayoutParams(dp(24), dp(3).coerceAtLeast(3)),
            )
            addView(
                statusTitle,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(14) },
            )
            addView(
                statusSubtitle,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(8) },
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

        channelCard = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isTelevision) 18f else 16f)
            gravity = Gravity.CENTER
            setPadding(dp(22), dp(10), dp(22), dp(10))
            background = GradientDrawable().apply {
                setColor(0xE6000000.toInt())
                setStroke(dp(1).coerceAtLeast(1), 0xFF262626.toInt())
                cornerRadius = dp(20).toFloat()
            }
            visibility = View.GONE
        }

        pauseScrim = View(this).apply {
            setBackgroundColor(PAUSE_SCRIM_COLOR)
            isClickable = false
            isFocusable = false
            alpha = 0f
            visibility = View.GONE
        }

        root.addView(player.view, fullScreenParams())
        root.addView(pauseScrim, fullScreenParams())
        root.addView(cover, fullScreenParams())
        root.addView(createTouchOverlay(), fullScreenParams())
        levelIndicator = LevelIndicator(this)
        root.addView(
            levelIndicator,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            ).apply {
                topMargin = dp(LEVEL_INDICATOR_TOP_DP) + cutoutTop
            },
        )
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
        root.addView(
            channelCard,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM,
            ).apply {
                bottomMargin = dp(40)
            },
        )
        touchGuide = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(9), dp(20), dp(9))
            background = GradientDrawable().apply {
                setColor(0xE6000000.toInt())
                setStroke(dp(1).coerceAtLeast(1), 0xFF262626.toInt())
                cornerRadius = dp(20).toFloat()
            }
            text = TOUCH_GUIDE_TEXT
            visibility = View.GONE
        }
        root.addView(
            touchGuide,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )
        return root
    }

    private fun fullScreenParams() = FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT,
    )

    /**
     * 手机触屏手势（电视没有触屏，走不到这条路径）：
     * - 左半屏上下滑调亮度、右半屏上下滑调音量，居中显示指示条；
     * - 向右横滑跟手拉出选台侧栏，与侧栏内左滑收起形成镜像闭环；
     * - 右半屏向左横滑跟手拉出右侧节目单，与节目单内右滑收起形成镜像闭环；
     * - 单击打开侧边栏，双击循环切换画面比例（适应 / 裁剪 / 拉伸）。
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun createTouchOverlay(): View {
        val viewConfig = ViewConfiguration.get(this)
        val slop = viewConfig.scaledTouchSlop.toFloat()
        val doubleTapSlop = viewConfig.scaledDoubleTapSlop.toFloat()
        val verticalEdgeGuard = dp(EDGE_GESTURE_GUARD_DP).toFloat()
        var downX = 0f
        var downY = 0f
        var dragStartX = 0f
        var dragStartY = 0f
        var lastTapAt = 0L
        var lastTapX = 0f
        var lastTapY = 0f
        var mode = TOUCH_IDLE
        var onLeftHalf = true
        var startBrightness = 1f
        var startVolume = 0
        var gestureMaxVolume = 1
        var resumedOnDown = false
        var pullOpenFraction = 0f
        var pullCrossedThreshold = false

        fun finishPullGesture(commit: Boolean) {
            drawerDragging = false
            channelDrawer?.finishPullOpen(commit)
            if (commit) {
                programOverlay.finishDockDrag()
            } else {
                programOverlay.cancelPullDock()
                updatePreviewBounds(shrunk = false, animate = true, durationMs = Motion.DRAWER_SNAP_BACK_MS)
            }
            pullOpenFraction = 0f
            pullCrossedThreshold = false
            recyclePullTracker()
        }

        fun finishGuidePull(commit: Boolean) {
            guideDragging = false
            guidePanel?.finishPullOpen(commit)
            if (commit) {
                programOverlay.finishDockDrag()
            } else {
                programOverlay.cancelPullDock()
                updatePreviewBounds(shrunk = false, animate = true, durationMs = Motion.DRAWER_SNAP_BACK_MS)
            }
            pullOpenFraction = 0f
            pullCrossedThreshold = false
            recyclePullTracker()
        }

        return View(this).apply {
            isFocusable = false
            isClickable = true
            setOnClickListener { onSingleTapFullscreen() }
            setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        hideTouchGuide()
                        // 画面被别的应用暂停时，这一下只用来继续播放
                        resumedOnDown = resumeIfPaused()
                        if (!resumedOnDown) {
                            downX = event.x
                            downY = event.y
                            dragStartX = event.x
                            dragStartY = event.y
                            mode = TOUCH_IDLE
                            pullOpenFraction = 0f
                            pullCrossedThreshold = false
                            onLeftHalf = event.x < v.width / 2f
                            recyclePullTracker()
                            pullTracker = VelocityTracker.obtain().apply { addMovement(event) }
                        }
                    }

                    MotionEvent.ACTION_POINTER_DOWN -> {
                        if (mode == TOUCH_LEVEL) levelIndicator.scheduleHide()
                        if (mode == TOUCH_DRAWER) finishPullGesture(commit = false)
                        if (mode == TOUCH_GUIDE) finishGuidePull(commit = false)
                        mode = TOUCH_IGNORED
                        recyclePullTracker()
                    }

                    MotionEvent.ACTION_MOVE -> {
                        if (resumedOnDown) return@setOnTouchListener true
                        pullTracker?.addMovement(event)
                        val dx = event.x - downX
                        val dy = event.y - downY
                        if (mode == TOUCH_IDLE && (abs(dx) > slop || abs(dy) > slop)) {
                            handler.removeCallbacks(singleTapFullscreenRunnable)
                            lastTapAt = 0L
                            val inVerticalDeadZone = downY < verticalEdgeGuard || downY > v.height - verticalEdgeGuard
                            mode = when {
                                abs(dy) > abs(dx) * VERTICAL_DOMINANCE -> {
                                    if (inVerticalDeadZone) {
                                        // 顶/底边缘留给系统通知栏和返回桌面手势，避免顺手把亮度或音量拉歪
                                        TOUCH_IGNORED
                                    } else {
                                        if (onLeftHalf) {
                                            startBrightness = currentBrightness()
                                            lastBrightnessPercent = (startBrightness * 100).roundToInt()
                                            showBrightness(startBrightness)
                                        } else {
                                            gestureMaxVolume = volumeMax()
                                            startVolume = currentVolume()
                                            lastVolumeLevel = startVolume
                                            showVolume(startVolume, gestureMaxVolume)
                                        }
                                        // 越过 slop 锁定手势时重锚起点，消除首帧突跳
                                        dragStartX = event.x
                                        dragStartY = event.y
                                        TOUCH_LEVEL
                                    }
                                }

                                // 贴着左边缘的一小条留给系统侧滑返回手势，避免误拉出选台栏
                                dx > 0f && abs(dx) > abs(dy) * VERTICAL_DOMINANCE &&
                                    downX >= verticalEdgeGuard -> {
                                    val drawer = ensureChannelDrawer()
                                    val channel = channels.getOrNull(channelIndex)
                                    levelIndicator.hide()
                                    hideCardIf(CardKind.TRANSIENT)
                                    drawerDragging = true
                                    dragStartX = event.x
                                    dragStartY = event.y
                                    drawer.beginPullOpen(channel)
                                    programOverlay.beginPullDock(
                                        drawer.panelWidth,
                                        channel,
                                        ProgramOverlay.DockEdge.LEFT,
                                    )
                                    TOUCH_DRAWER
                                }

                                // 右半屏往中间滑出节目单；贴着屏幕右边缘那一小条留给系统返回手势
                                dx < 0f && abs(dx) > abs(dy) * VERTICAL_DOMINANCE &&
                                    downX >= v.width / 2f && downX <= v.width - verticalEdgeGuard -> {
                                    val guide = ensureGuidePanel()
                                    val channel = channels.getOrNull(channelIndex)
                                    levelIndicator.hide()
                                    hideCardIf(CardKind.TRANSIENT)
                                    guideDragging = true
                                    dragStartX = event.x
                                    dragStartY = event.y
                                    guide.beginPullOpen(channel, currentCatchupTimeSec())
                                    programOverlay.beginPullDock(
                                        guide.panelWidth,
                                        channel,
                                        ProgramOverlay.DockEdge.RIGHT,
                                    )
                                    TOUCH_GUIDE
                                }

                                else -> TOUCH_IGNORED
                            }
                        }
                        val activeDx = event.x - dragStartX
                        val activeDy = event.y - dragStartY
                        when (mode) {
                            TOUCH_LEVEL -> {
                                if (onLeftHalf) {
                                    val value = LevelGesture.brightness(startBrightness, activeDy, v.height)
                                    val percent = (value * 100).roundToInt()
                                    if (percent != lastBrightnessPercent) {
                                        val prev = lastBrightnessPercent
                                        lastBrightnessPercent = percent
                                        applyBrightness(value)
                                        showBrightness(value)
                                        if ((percent <= 5 && prev > 5) || (percent >= 100 && prev < 100)) {
                                            v.hapticTick()
                                        }
                                    }
                                } else {
                                    val maxVol = gestureMaxVolume
                                    val level = LevelGesture.volume(startVolume, activeDy, v.height, maxVol)
                                    if (level != lastVolumeLevel) {
                                        val prev = lastVolumeLevel
                                        lastVolumeLevel = level
                                        applyVolume(level)
                                        showVolume(level, maxVol)
                                        if ((level == 0 && prev > 0) || (level == maxVol && prev < maxVol)) {
                                            v.hapticTick()
                                        }
                                    }
                                }
                            }

                            TOUCH_DRAWER -> {
                                val drawer = channelDrawer
                                val panelW = drawer?.panelWidth?.coerceAtLeast(1) ?: 1
                                pullOpenFraction = (activeDx / panelW).coerceIn(0f, 1f)
                                val crossed = pullOpenFraction >= PULL_OPEN_FRACTION
                                if (crossed != pullCrossedThreshold) {
                                    pullCrossedThreshold = crossed
                                    if (crossed) v.hapticTick()
                                }
                                drawer?.updatePullOpen(pullOpenFraction)
                                applyPanelDragProgress(1f - pullOpenFraction)
                            }

                            TOUCH_GUIDE -> {
                                val guide = guidePanel
                                val panelW = guide?.panelWidth?.coerceAtLeast(1) ?: 1
                                pullOpenFraction = (-activeDx / panelW).coerceIn(0f, 1f)
                                val crossed = pullOpenFraction >= PULL_OPEN_FRACTION
                                if (crossed != pullCrossedThreshold) {
                                    pullCrossedThreshold = crossed
                                    if (crossed) v.hapticTick()
                                }
                                guide?.updatePullOpen(pullOpenFraction)
                                applyPanelDragProgress(1f - pullOpenFraction)
                            }
                        }
                    }

                    MotionEvent.ACTION_UP -> {
                        if (!resumedOnDown && mode == TOUCH_IDLE) {
                            val now = SystemClock.elapsedRealtime()
                            val isDoubleTap = now - lastTapAt <= DOUBLE_TAP_WINDOW_MS &&
                                abs(event.x - lastTapX) <= doubleTapSlop &&
                                abs(event.y - lastTapY) <= doubleTapSlop
                            if (isDoubleTap) {
                                handler.removeCallbacks(singleTapFullscreenRunnable)
                                lastTapAt = 0L
                                v.hapticConfirm()
                                cycleAspectMode()
                            } else {
                                lastTapAt = now
                                lastTapX = event.x
                                lastTapY = event.y
                                handler.removeCallbacks(singleTapFullscreenRunnable)
                                handler.postDelayed(singleTapFullscreenRunnable, DOUBLE_TAP_WINDOW_MS)
                            }
                        }
                        if (mode == TOUCH_LEVEL) levelIndicator.scheduleHide()
                        when (mode) {
                            TOUCH_DRAWER -> {
                                pullTracker?.addMovement(event)
                                pullTracker?.computeCurrentVelocity(1000)
                                val vx = pullTracker?.xVelocity ?: 0f
                                val commit = pullOpenFraction >= PULL_OPEN_FRACTION || vx >= PULL_OPEN_VELOCITY
                                finishPullGesture(commit)
                            }

                            TOUCH_GUIDE -> {
                                pullTracker?.addMovement(event)
                                pullTracker?.computeCurrentVelocity(1000)
                                val vx = pullTracker?.xVelocity ?: 0f
                                val commit = pullOpenFraction >= PULL_OPEN_FRACTION || vx <= -PULL_OPEN_VELOCITY
                                finishGuidePull(commit)
                            }

                            else -> recyclePullTracker()
                        }
                        resumedOnDown = false
                        mode = TOUCH_IDLE
                    }

                    MotionEvent.ACTION_CANCEL -> {
                        if (mode == TOUCH_LEVEL) levelIndicator.scheduleHide()
                        if (mode == TOUCH_DRAWER) finishPullGesture(commit = false)
                        if (mode == TOUCH_GUIDE) finishGuidePull(commit = false)
                        recyclePullTracker()
                        resumedOnDown = false
                        mode = TOUCH_IDLE
                    }
                }
                true
            }
        }
    }

    private fun recyclePullTracker() {
        pullTracker?.recycle()
        pullTracker = null
    }

    private fun resolveSystemBrightnessMax(): Int {
        val id = resources.getIdentifier("config_screenBrightnessSettingMaximum", "integer", "android")
        val value = if (id != 0) runCatching { resources.getInteger(id) }.getOrDefault(0) else 0
        return if (value > 0) value else LevelGesture.DEFAULT_SYSTEM_MAX
    }

    private fun currentBrightness(): Float {
        if (windowBrightness < 0f) {
            val system = Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
            windowBrightness = LevelGesture.brightnessFromSystem(system, systemBrightnessMax)
        }
        return windowBrightness
    }

    private fun applyBrightness(value: Float) {
        windowBrightness = value
        val attrs = window.attributes
        if (attrs.screenBrightness != value) {
            attrs.screenBrightness = value
            window.attributes = attrs
        }
    }

    private fun currentVolume(): Int = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)

    private fun volumeMax(): Int =
        audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)

    private fun applyVolume(level: Int) {
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, level, 0)
    }

    private fun showBrightness(value: Float) {
        levelIndicator.show(
            LevelIndicator.Kind.BRIGHTNESS,
            "${(value * 100).roundToInt()}%",
            value,
        )
    }

    private fun showVolume(level: Int, maxVol: Int = volumeMax()) {
        levelIndicator.show(
            if (level == 0) LevelIndicator.Kind.MUTED else LevelIndicator.Kind.VOLUME,
            if (level == 0) "静音" else level.toString(),
            level.toFloat() / maxVol,
        )
    }

    /** 手机第一次出画时教一遍手势，只显示一次；电视有遥控器，不打扰 */
    private fun maybeShowTouchGuide() {
        if (isTelevision || touchGuideShown) return
        touchGuideShown = true
        Channels.markTouchGuideShown(this)
        handler.removeCallbacks(hideTouchGuideRunnable)
        touchGuide.animate().cancel()
        touchGuide.alpha = 0f
        touchGuide.scaleX = CARD_ENTRY_SCALE
        touchGuide.scaleY = CARD_ENTRY_SCALE
        touchGuide.visibility = View.VISIBLE
        touchGuide.animate()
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
        touchGuide.animate().cancel()
        if (touchGuide.visibility != View.VISIBLE) return
        if (immediate) {
            touchGuide.alpha = 0f
            touchGuide.scaleX = 1f
            touchGuide.scaleY = 1f
            touchGuide.visibility = View.GONE
            return
        }
        touchGuide.animate()
            .alpha(0f)
            .scaleX(CARD_ENTRY_SCALE)
            .scaleY(CARD_ENTRY_SCALE)
            .setDuration(TOUCH_GUIDE_FADE_MS)
            .setInterpolator(Motion.FLUID_IN_OUT)
            .withEndAction {
                if (touchGuide.alpha == 0f) {
                    touchGuide.visibility = View.GONE
                    touchGuide.scaleX = 1f
                    touchGuide.scaleY = 1f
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
                        // 进度模式里左右键持续回退/快进，长按自动加大步长，松手停顿后自动生效
                        if (event.repeatCount == 0) rootView.playTvSound(navSound)
                        moveSeek(direction, event.repeatCount)
                        return true
                    }
                    // 按左直接进入回看并往回退；回看中按右直接快进（快进到直播边自动回正常直播）；
                    // 直播态按右打开右侧节目单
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
                        if (enterSeekMode(direction, event.repeatCount)) {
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
        } else if (targetIdx != channelIndex || !isPlaying) {
            // 手机上点选后侧边栏不收起，顶部信息立刻跟过去，不用等出画
            if (drawerOpen) {
                programOverlay.setDocked(true, channelDrawer!!.panelWidth, channel)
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
            programOverlay.setDocked(true, channelDrawer!!.panelWidth, channel)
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

    /**
     * 设置页的「时间显示」：开着时浮层右上角那个时钟在浮层收起后继续留着。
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

    /** 电视端设置页「开机自启」：默认关闭，开启后开机完成自动直达上次观看频道 */
    private fun selectAutoStartMode(mode: AutoStartMode) {
        if (mode == autoStartMode) return
        autoStartMode = mode
        PlaybackSettings.saveAutoStartMode(this, mode)
        channelDrawer?.setAutoStartMode(mode)
        Log.d(TAG, "auto-start mode -> $mode")
    }

    private fun applyClockMode() {
        programOverlay.setClockPersistent(clockMode == ClockMode.ALWAYS)
    }

    /** 手机全屏双击循环切换画面比例，并弹出轻提示胶囊 */
    private fun cycleAspectMode() {
        val next = when (aspectMode) {
            AspectMode.FIT -> AspectMode.CROP
            AspectMode.CROP -> AspectMode.STRETCH
            AspectMode.STRETCH -> AspectMode.FIT
        }
        selectAspectMode(next)
        val label = when (next) {
            AspectMode.FIT -> "适应"
            AspectMode.CROP -> "铺满"
            AspectMode.STRETCH -> "拉伸"
        }
        showChannelCard("画面比例：$label", CardKind.TRANSIENT, ASPECT_HINT_DURATION_MS)
    }

    /** 画面比例即时生效，不用重新取流 */
    private fun selectAspectMode(mode: AspectMode) {
        if (mode == aspectMode) return
        aspectMode = mode
        PlaybackSettings.saveAspectMode(this, mode)
        player.setVideoScalingMode(mode.scalingMode())
        channelDrawer?.setAspectMode(mode)
        Log.d(TAG, "aspect mode -> $mode")
        // 画面容器按新的比例重排，和面板开合同一条 200 ms，别一帧跳过去
        updatePreviewBounds(shrunk = drawerOpen || guideOpen, animate = true)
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
        beginSwitchHint("正在打开…")
        player.switch(channel)
    }

    private fun switchChannel(delta: Int) {
        if (channelIndex < 0 || channels.size < 2) return
        switchToIndex((channelIndex + delta + channels.size) % channels.size)
    }

    private fun switchToIndex(targetIndex: Int) {
        val channel = channels.getOrNull(targetIndex) ?: return
        cancelPendingDrawerSwitch()
        handler.removeCallbacks(seekCommitRunnable)
        seekActive = false
        handler.removeCallbacks(singleTapFullscreenRunnable)
        handler.removeCallbacks(drawerPrewarmRunnable)
        drawerPrewarmScheduled = false
        handler.removeCallbacks(startUpdateCheckRunnable)
        drawerDragging = false
        guideDragging = false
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
        beginSwitchHint("正在打开…")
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
        if (hasLastVideoRect) {
            applyRawBounds(cover, lastVideoLeft, lastVideoTop, lastVideoWidth, lastVideoHeight)
        }
        if (coverContent.scaleX != coverContentScale || coverContent.scaleY != coverContentScale) {
            coverContent.scaleX = coverContentScale
            coverContent.scaleY = coverContentScale
        }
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

    private fun loadChannel(
        channel: Channel,
        title: String = loadingTitle(channel.name),
        subtitle: String = LOADING_SUBTITLE,
    ) {
        cancelDelayedRetry()
        cancelSwitchHint()
        setPauseScrimVisible(false, immediate = true)
        clearStickyCard()
        isPlaying = false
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
        cancelDelayedRetry()
        cancelSwitchHint()
        setPauseScrimVisible(false, immediate = true)
        clearStickyCard()
        isPlaying = false
        loadingChannelPid = null
        currentQualityName = ""
        programOverlay.updateQuality("")
        player.stop()
        setCoverMessage("播放器没准备好", "请退出应用后重新打开")
        stopLoadingPulse()
        showCover()
        syncPreviewLayout(channels.getOrNull(channelIndex))
    }

    private fun onDrawerVisibilityChanged(open: Boolean) {
        if (!open) {
            drawerDragging = false
            flushPendingDrawerSwitch()
        }
        val channel = channels.getOrNull(channelIndex)
        updateChannelCardInset()
        if (open && channel != null) {
            levelIndicator.hide()
            hideCardIf(CardKind.TRANSIENT)
            updatePreviewBounds(shrunk = true, animate = true, durationMs = Motion.DRAWER_OPEN_MS)
            programOverlay.setDocked(true, channelDrawer!!.panelWidth, channel)
        } else {
            updatePreviewBounds(shrunk = false, animate = true, durationMs = Motion.DRAWER_CLOSE_MS)
            programOverlay.setDocked(false, 0, null)
        }
    }

    /** 右侧节目单开合：画面缩到面板左侧，浮层镜像停靠到面板左边 */
    private fun onGuideVisibilityChanged(open: Boolean) {
        if (!open) guideDragging = false
        val channel = channels.getOrNull(channelIndex)
        updateChannelCardInset()
        if (open && channel != null) {
            levelIndicator.hide()
            hideCardIf(CardKind.TRANSIENT)
            updatePreviewBounds(shrunk = true, animate = true, durationMs = Motion.DRAWER_OPEN_MS)
            programOverlay.setDocked(
                true,
                guidePanel?.panelWidth ?: 0,
                channel,
                ProgramOverlay.DockEdge.RIGHT,
            )
        } else {
            updatePreviewBounds(shrunk = false, animate = true, durationMs = Motion.DRAWER_CLOSE_MS)
            programOverlay.setDocked(false, 0, null)
        }
    }

    /** 根据左右面板是否展开，同步视频/状态遮罩的区域以及浮层停靠状态 */
    private fun syncPreviewLayout(channel: Channel?) {
        when {
            drawerOpen && channel != null -> {
                updatePreviewBounds(shrunk = true)
                programOverlay.setDocked(true, channelDrawer!!.panelWidth, channel)
            }

            guideOpen && channel != null -> {
                updatePreviewBounds(shrunk = true)
                programOverlay.setDocked(
                    true,
                    guidePanel?.panelWidth ?: 0,
                    channel,
                    ProgramOverlay.DockEdge.RIGHT,
                )
            }

            else -> {
                updatePreviewBounds(shrunk = false)
                if (!isPlaying) programOverlay.hide(immediate = true)
            }
        }
    }

    /** 根布局尺寸变化（分屏、投屏分辨率切换、折叠屏展开）：重排侧边栏、节目单、预览和停靠浮层 */
    private fun onRootSizeChanged() {
        channelDrawer?.updateLayoutForScreenWidth(rootView.width)
        guidePanel?.updateLayoutForScreenWidth(rootView.width)
        updateChannelCardInset()
        val channel = channels.getOrNull(channelIndex)
        when {
            drawerOpen -> {
                updatePreviewBounds(shrunk = true)
                programOverlay.setDocked(true, channelDrawer!!.panelWidth, channel)
            }

            guideOpen -> {
                updatePreviewBounds(shrunk = true)
                programOverlay.setDocked(
                    true,
                    guidePanel?.panelWidth ?: 0,
                    channel,
                    ProgramOverlay.DockEdge.RIGHT,
                )
            }

            else -> updatePreviewBounds(shrunk = false)
        }
    }

    /**
     * 面板打开时把视频和不可播/加载遮罩一起等比缩到另一侧中央，关掉时按画面比例复原全屏。
     *
     * 异步回调（首帧才发现比例、转向、换分辨率）在过渡途中改目标时，从当前位置接着走到新目标，
     * 不 cancel 之后一步跳过去；过渡途中被要求同一个目标则完全不打断。
     *
     * [animate] 为真时在预览位和全屏之间过渡：每帧改画面容器和遮罩的布局，SurfaceView 的 Surface
     * 对象不变，ExoPlayer 不会因此重配解码器。Android 7 以前 SurfaceView 的窗口位置跟着 View 渲染
     * 异步更新，逐帧改尺寸会看到画面边缘跟不上，所以那些设备上仍然一步到位，只让面板自己滑。
     */
    private fun updatePreviewBounds(
        shrunk: Boolean,
        animate: Boolean = false,
        durationMs: Long = if (shrunk) Motion.DRAWER_OPEN_MS else Motion.DRAWER_CLOSE_MS,
    ) {
        clearDragRectCache()
        val rect = computePreviewRect(shrunk) ?: return
        val inFlight = previewAnimator?.isRunning == true
        // 过渡途中同一目标又被要求一次（首帧回调常落在这段时间里）：不打断，免得画面一顿
        if (inFlight && previewTargetShrunk == shrunk && previewTargetRect == rect) return
        cancelPreviewAnimation()
        val from = if (hasLastVideoRect) {
            VideoRect(lastVideoLeft, lastVideoTop, lastVideoWidth, lastVideoHeight)
        } else {
            null
        }
        // 过渡途中目标变了（转向、首帧才发现比例、换分辨率）：从当前位置接着走。
        // 这些回调都传 animate = false，正跑到一半时不能 cancel 之后一步跳过去
        if (from != null &&
            shouldMorphPreview(animate, inFlight, from, rect) &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
        ) {
            startPreviewMorph(from, rect, shrunk, durationMs)
            return
        }
        applyPreviewRect(rect)
        applyPreviewStyle(shrunk)
    }

    /**
     * 面板跟手开合：画面按拖动进度从预览位连续放大到全屏，面板走到哪画面长到哪；
     * 顶部频道名和底部节目块也按同一个进度从停靠位滑回全屏位（「归位」）。
     * 松手后收起就从当前位置接着长到全屏，没到收起线就退回预览位（见 [updatePreviewBounds]）。
     */
    private fun applyPanelDragProgress(progress: Float) {
        val onRight = previewOnRightPanel
        if (dragShrunkRect == null || dragFullRect == null || dragOnRightPanel != onRight) {
            dragShrunkRect = computePreviewRect(shrunk = true)
            dragFullRect = computePreviewRect(shrunk = false)
            dragOnRightPanel = onRight
        }
        val shrunkRect = dragShrunkRect ?: return
        val fullRect = dragFullRect ?: return
        if (guideOpen || guideDragging) {
            guideDragging = true
        } else {
            drawerDragging = true
        }
        cancelPreviewAnimation()
        val fraction = progress.coerceIn(0f, 1f)
        applyInterpolatedPreviewRect(shrunkRect, fullRect, fraction)
        setPreviewCornerRadius(dp(SHRUNK_VIDEO_RADIUS_DP).toFloat() * (1f - fraction))
        setCoverContentScale(COVER_SHRUNK_SCALE + (1f - COVER_SHRUNK_SCALE) * fraction)
        programOverlay.setDockDragProgress(fraction)
    }

    private fun clearDragRectCache() {
        dragShrunkRect = null
        dragFullRect = null
    }

    /** 从 [from] 过渡到 [rect]：圆角和遮罩文案缩放跟着矩形一起插值，零跳变 */
    private fun startPreviewMorph(
        from: VideoRect,
        rect: VideoRect,
        shrunk: Boolean,
        durationMs: Long,
    ) {
        val toRadius = if (shrunk) dp(SHRUNK_VIDEO_RADIUS_DP).toFloat() else 0f
        val fromRadius = previewCornerRadiusPx
        val fromScale = coverContentScale
        val toScale = if (shrunk) COVER_SHRUNK_SCALE else 1f
        // 遮罩可见且往全屏展开时保留圆角背景插值到 0，动画结束后再切纯黑，避免第 0 帧圆角硬切
        if (shrunk || cover.visibility == View.VISIBLE) {
            shrunkCoverBackground.cornerRadius = fromRadius
            cover.background = shrunkCoverBackground
        } else {
            applyCoverBackground(false)
        }
        previewTargetRect = rect
        previewTargetShrunk = shrunk
        previewAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = Motion.FLUID_OUT
            addUpdateListener {
                val fraction = it.animatedFraction
                applyInterpolatedPreviewRect(from, rect, fraction)
                val radius = fromRadius + (toRadius - fromRadius) * fraction
                setPreviewCornerRadius(radius)
                if (cover.visibility == View.VISIBLE && cover.background === shrunkCoverBackground) {
                    shrunkCoverBackground.cornerRadius = radius
                }
                setCoverContentScale(fromScale + (toScale - fromScale) * fraction)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (previewAnimator === animation) {
                        applyCoverBackground(shrunk)
                        previewTargetRect = null
                        previewTargetShrunk = null
                        previewAnimator = null
                    }
                }
            })
            start()
        }
    }

    /** 按当前状态算出画面和遮罩要占的矩形；侧边栏展开时可用区域太小就返回 null，保持原样 */
    /** 缩小预览靠哪一边：右侧节目单（含跟手拉出过程）开着就靠左，否则靠右让出左侧选台栏 */
    private val previewOnRightPanel: Boolean get() = guideOpen || guideDragging

    private fun computePreviewRect(shrunk: Boolean): VideoRect? {
        val totalW = rootView.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val totalH = rootView.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        return if (shrunk) {
            if (previewOnRightPanel) {
                computeShrunkVideoRect(
                    totalWidth = totalW,
                    totalHeight = totalH,
                    leftInset = 0,
                    leftPadding = dp(SHRUNK_VIDEO_LEFT_PAD_DP),
                    rightPadding = (guidePanel?.panelWidth ?: 0) + dp(SHRUNK_VIDEO_RIGHT_PAD_DP),
                    topReserved = dp(SHRUNK_VIDEO_TOP_RESERVE_DP),
                    bottomReserved = dp(SHRUNK_VIDEO_BOTTOM_RESERVE_DP),
                    aspectRatio = player.videoAspectRatio,
                )
            } else {
                computeShrunkVideoRect(
                    totalWidth = totalW,
                    totalHeight = totalH,
                    leftInset = channelDrawer?.panelWidth ?: 0,
                    leftPadding = dp(SHRUNK_VIDEO_LEFT_PAD_DP),
                    rightPadding = dp(SHRUNK_VIDEO_RIGHT_PAD_DP),
                    topReserved = dp(SHRUNK_VIDEO_TOP_RESERVE_DP),
                    bottomReserved = dp(SHRUNK_VIDEO_BOTTOM_RESERVE_DP),
                    aspectRatio = player.videoAspectRatio,
                )
            }
        } else {
            computeVideoRect(
                screenWidth = totalW,
                screenHeight = totalH,
                aspectRatio = player.videoAspectRatio,
                mode = aspectMode,
            )
        }
    }

    /** 圆角和遮罩样式一步到位；过渡途中圆角和文案缩放跟着矩形一起连续插值 */
    private fun applyPreviewStyle(shrunk: Boolean) {
        setPreviewCornerRadius(if (shrunk) dp(SHRUNK_VIDEO_RADIUS_DP).toFloat() else 0f)
        applyCoverBackground(shrunk)
        setCoverContentScale(if (shrunk) COVER_SHRUNK_SCALE else 1f)
    }

    private fun applyCoverBackground(shrunk: Boolean) {
        if (shrunk) {
            shrunkCoverBackground.cornerRadius = dp(SHRUNK_VIDEO_RADIUS_DP).toFloat()
            cover.background = shrunkCoverBackground
        } else {
            cover.setBackgroundColor(Color.BLACK)
        }
    }

    private fun setCoverContentScale(scale: Float) {
        coverContentScale = scale
        if (cover.visibility == View.VISIBLE) {
            coverContent.scaleX = scale
            coverContent.scaleY = scale
        }
    }

    private fun setPreviewCornerRadius(radiusPx: Float) {
        previewCornerRadiusPx = radiusPx
        player.setVideoCornerRadius(radiusPx)
    }

    private fun applyPreviewRect(rect: VideoRect) {
        hasLastVideoRect = true
        lastVideoLeft = rect.left
        lastVideoTop = rect.top
        lastVideoWidth = rect.width
        lastVideoHeight = rect.height
        applyRawBounds(player.view, rect.left, rect.top, rect.width, rect.height)
        if (cover.visibility == View.VISIBLE) {
            applyRawBounds(cover, rect.left, rect.top, rect.width, rect.height)
        }
    }

    /** 插值帧直接按整型写 LayoutParams（零对象分配），并在 cover 隐藏时跳过对它的布局修改 */
    private fun applyInterpolatedPreviewRect(from: VideoRect, to: VideoRect, fraction: Float) {
        val f = fraction.coerceIn(0f, 1f)
        val left = (from.left + (to.left - from.left) * f).roundToInt()
        val top = (from.top + (to.top - from.top) * f).roundToInt()
        val width = (from.width + (to.width - from.width) * f).roundToInt()
        val height = (from.height + (to.height - from.height) * f).roundToInt()
        hasLastVideoRect = true
        lastVideoLeft = left
        lastVideoTop = top
        lastVideoWidth = width
        lastVideoHeight = height
        applyRawBounds(player.view, left, top, width, height)
        if (cover.visibility == View.VISIBLE) {
            applyRawBounds(cover, left, top, width, height)
        }
    }

    private fun cancelPreviewAnimation() {
        previewAnimator?.cancel()
        previewAnimator = null
        previewTargetRect = null
        previewTargetShrunk = null
    }

    private fun applyRawBounds(target: View, left: Int, top: Int, width: Int, height: Int) {
        val lp = target.layoutParams as? FrameLayout.LayoutParams ?: return
        if (lp.width != width ||
            lp.height != height ||
            lp.leftMargin != left ||
            lp.topMargin != top
        ) {
            lp.width = width
            lp.height = height
            lp.leftMargin = left
            lp.topMargin = top
            target.layoutParams = lp
        }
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

    private fun enterSeekMode(direction: Int, repeatCount: Int): Boolean {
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
        val step = SeekSteps.stepSec(repeatCount)
        val initial = if (catchupStreamStartAtSec != null) {
            val currentPos = (player.catchupStartAtSec ?: catchupStreamStartAtSec!!) + player.currentPositionSec
            currentPos + direction * step
        } else {
            // 直播态按左直接落入有效回看区间（跳过距直播不足 60 秒的缓冲带），按一下就生效
            val maxCatchupSec = now - IntentSanitizer.CATCHUP_MIN_LAG_SEC
            if (maxCatchupSec <= seekStartSec) return false
            maxCatchupSec - step
        }
        val clamped = initial.coerceIn(seekStartSec, seekEndSec)
        seekTargetSec = if (ProgramOverlay.isNearLiveEdge(clamped, now)) seekEndSec else clamped
        seekActive = true
        programOverlay.beginSeek(seekTargetSec)
        scheduleSeekAutoCommit()
        return true
    }

    private fun moveSeek(direction: Int, repeatCount: Int) {
        if (!seekActive) return
        val now = YspClient.serverNowSec()
        val prog = programOverlay.displayedProgram()
        if (prog != null) {
            seekEndSec = minOf(prog.startAt + prog.durationSec, now)
        }
        val step = SeekSteps.stepSec(repeatCount)
        val next = if (direction < 0 && ProgramOverlay.isNearLiveEdge(seekTargetSec, now)) {
            // 从直播边缘往回退：直接跨过 60 秒缓冲带进入回看，不必连按 6 下
            (now - IntentSanitizer.CATCHUP_MIN_LAG_SEC - step).coerceIn(seekStartSec, seekEndSec)
        } else {
            (seekTargetSec + direction * step).coerceIn(seekStartSec, seekEndSec)
        }
        seekTargetSec = if (direction > 0 && ProgramOverlay.isNearLiveEdge(next, now)) seekEndSec else next
        programOverlay.previewSeek(seekTargetSec)
        scheduleSeekAutoCommit()
    }

    private fun scheduleSeekAutoCommit() {
        handler.removeCallbacks(seekCommitRunnable)
        handler.postDelayed(seekCommitRunnable, SEEK_AUTO_COMMIT_MS)
    }

    /** 确定键/松手自动生效：从圆球位置起播 */
    private fun commitSeekMode() {
        handler.removeCallbacks(seekCommitRunnable)
        if (!seekActive) return
        val target = seekTargetSec
        seekActive = false
        programOverlay.endSeek(committed = true)
        seekCatchupTo(target)
    }

    /** 返回键/上下键/菜单键退出进度模式：圆球弹回实际位置，什么也不起播 */
    private fun cancelSeekMode() {
        handler.removeCallbacks(seekCommitRunnable)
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
        if (isPlaying && player.channel?.pid == channel.pid && player.seekCatchup(targetSec)) {
            // 目标落在当前回看 VOD 播放列表内：直接 seekTo，不重新取流也不重建 16384 片列表；
            // 流基址仍保持 player.catchupStartAtSec，进度条靠 base + player.currentPositionSec 自然对齐
            catchupStreamStartAtSec = player.catchupStartAtSec
            catchupTitle = prog?.title.orEmpty()
            catchupProgramStartAtSec = prog?.startAt ?: targetSec
            catchupProgramDurationSec = prog?.durationSec ?: 0
            bindCatchupOverlay()
            guidePanel?.setWatchingCatchup(targetSec)
            ensureCatchupGuide()
            programOverlay.dropSeekPreview()
            showProgramOverlay(channel)
            return
        }
        if (catchupStreamStartAtSec != null) {
            Log.d(TAG, "catchup seek -> from $catchupStreamStartAtSec to $targetSec")
        } else {
            Log.d(TAG, "catchup seek -> ${channel.name} from $targetSec")
        }
        catchupStreamStartAtSec = targetSec
        catchupTitle = prog?.title.orEmpty()
        catchupProgramStartAtSec = prog?.startAt ?: targetSec
        catchupProgramDurationSec = prog?.durationSec ?: 0
        bindCatchupOverlay()
        guidePanel?.setWatchingCatchup(targetSec)
        ensureCatchupGuide()
        if (!isPlaying) {
            loadChannel(channel)
            return
        }
        showProgramOverlay(channel)
        beginSwitchHint("正在跳转…", delayMs = SEEK_SWITCH_HINT_MS)
        player.switch(channel, targetSec)
    }

    /** 底部居中的轻量状态提示。[durationMs] 不大于 0 就一直留着，直到下次调用或状态恢复 */
    private fun showChannelCard(text: String, kind: CardKind, durationMs: Long) {
        // 提示卡片和节目浮层都在底部：浮层淡出，别让它和卡片一帧同时消失
        if (!drawerOpen && !guideOpen) programOverlay.hide(immediate = false)
        updateChannelCardInset()
        handler.removeCallbacks(hideCardRunnable)
        cardKind = kind
        channelCard.text = Typography.format(text)
        if (channelCard.visibility != View.VISIBLE) {
            channelCard.alpha = 0f
            channelCard.translationY = dp(CARD_FADE_RISE_DP).toFloat()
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

    /** 打开/收起左右面板时卡片也要跟着换基准位置：让出面板宽度的一半，收起时回到整屏居中 */
    private fun updateChannelCardInset() {
        val targetLeft = if (drawerOpen) (channelDrawer?.panelWidth ?: 0) / 2 else 0
        val targetRight = if (guideOpen) (guidePanel?.panelWidth ?: 0) / 2 else 0
        (channelCard.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            if (lp.leftMargin != targetLeft || lp.rightMargin != targetRight) {
                lp.leftMargin = targetLeft
                lp.rightMargin = targetRight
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
            channelCard.visibility = View.GONE
            channelCard.alpha = 1f
            channelCard.translationY = 0f
            channelCard.scaleX = 1f
            channelCard.scaleY = 1f
            return
        }
        channelCard.animate()
            .alpha(0f)
            .translationY(dp(CARD_FADE_RISE_DP).toFloat())
            .scaleX(CARD_ENTRY_SCALE)
            .scaleY(CARD_ENTRY_SCALE)
            .setDuration(Motion.CARD_FADE_OUT_MS)
            .setInterpolator(Motion.FLUID_IN_OUT)
            .withEndAction {
                if (cardKind == CardKind.NONE) {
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
            UpdateManager.State.Checking -> "正在检查更新…"
            UpdateManager.State.UpToDate -> "已是最新版本 (v$installed)"
            is UpdateManager.State.Available -> "发现 v${state.version}，${actionVerb}更新"
            is UpdateManager.State.Downloading -> "正在下载 ${state.percent}%…"
            is UpdateManager.State.ReadyToInstall -> "正在打开安装程序…"
            UpdateManager.State.PermissionRequired -> "请先允许安装应用"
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

        val applied = definitions.firstOrNull { it.fn == currentFn }
        if (applied == null || AudioCapability.isPlayable(applied)) return
        val fallback = definitions.firstOrNull {
            it.fn == YspClient.DEFAULT_DEFN && AudioCapability.isPlayable(it)
        } ?: definitions.firstOrNull { AudioCapability.isPlayable(it) }
        val channel = channels.getOrNull(channelIndex)
        if (fallback != null && channel != null && fallback.fn != player.defn) {
            Log.w(TAG, "quality $currentFn can't be played on this device, fall back to ${fallback.fn}")
            player.setDefn(fallback.fn)
            loadChannel(channel)
        }
    }

    override fun onVideoAspectChanged(aspectRatio: Float) {
        if (isFinishing || isDestroyed || drawerDragging || guideDragging) return
        if (rootView.width <= 0 || rootView.height <= 0) return
        updatePreviewBounds(shrunk = drawerOpen || guideOpen)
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
                if (drawerOpen) {
                    programOverlay.setDocked(true, channelDrawer!!.panelWidth, channel)
                } else {
                    programOverlay.setDocked(
                        true,
                        guidePanel?.panelWidth ?: 0,
                        channel,
                        ProgramOverlay.DockEdge.RIGHT,
                    )
                }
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
        scheduleStartUpdateCheck()
        maybeShowTouchGuide()
        updatePipParams()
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
        if (isFinishing || isDestroyed || !isPlaying || switching) return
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
        failCurrent(channel, reason, "正在重新连接 ${channel.name}")
    }

    override fun onStreamLost() {
        if (isFinishing || isDestroyed) return
        val channel = channels.getOrNull(channelIndex) ?: return
        failCurrent(channel, "", "信号不太好，正在重新连接 ${channel.name}")
    }

    /** 回看的 VOD 播完了 = 追上了直播头：重新取流转普通直播 */
    override fun onCatchupWindowEnded() {
        if (isFinishing || isDestroyed) return
        val channel = channels.getOrNull(channelIndex) ?: return
        Log.d(TAG, "catchup caught up to live, back to ${channel.name}")
        showChannelCard("已追上直播，正在切换", CardKind.TRANSIENT, 4000)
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
        showChannelCard("这个节目暂时看不了，已回到直播", CardKind.TRANSIENT, 4000)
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

    /**
     * 记下回看起点（外部 intent 只带 playbacktime 时还没有节目名）：
     * 浮层先只挂「回看」徽标，节目单到了由 [resolveCatchupTitle] 补上节目块。
     */
    private fun beginCatchupState(playbacktime: Long) {
        catchupStreamStartAtSec = playbacktime
        catchupTitle = ""
        catchupProgramStartAtSec = playbacktime
        catchupProgramDurationSec = 0
        bindCatchupOverlay()
        guidePanel?.setWatchingCatchup(playbacktime)
        ensureCatchupGuide()
    }

    /** 从一档节目的片头开始回看（节目单页选中、外部 intent 带回看起点） */
    private fun startCatchup(channel: Channel, program: CatchupProgram) {
        if (!CatchupPolicy.canCatchup(channel.pid)) {
            Log.d(TAG, "catchup ignored (${CatchupPolicy.status(channel.pid)}): ${channel.name}")
            showChannelCard(CatchupPolicy.blockedMessage(channel.pid), CardKind.TRANSIENT, 4000)
            return
        }
        cancelPendingDrawerSwitch()
        handler.removeCallbacks(seekCommitRunnable)
        seekActive = false
        handler.removeCallbacks(singleTapFullscreenRunnable)
        handler.removeCallbacks(drawerPrewarmRunnable)
        drawerPrewarmScheduled = false
        handler.removeCallbacks(startUpdateCheckRunnable)
        drawerDragging = false
        guideDragging = false
        cancelDelayedRetry()
        retryBackoff.reset()
        if (isPlaying && player.channel?.pid == channel.pid && player.seekCatchup(program.startAt)) {
            catchupStreamStartAtSec = player.catchupStartAtSec
            catchupTitle = program.title
            catchupProgramStartAtSec = program.startAt
            catchupProgramDurationSec = program.durationSec
            bindCatchupOverlay()
            guidePanel?.setWatchingCatchup(program.startAt)
            ensureCatchupGuide()
            programOverlay.dropSeekPreview()
            showProgramOverlay(channel)
            Log.d(TAG, "catchup in-window -> ${channel.name} 「${program.title}」from ${program.startAt}")
            return
        }
        catchupStreamStartAtSec = program.startAt
        catchupTitle = program.title
        catchupProgramStartAtSec = program.startAt
        catchupProgramDurationSec = program.durationSec
        bindCatchupOverlay()
        guidePanel?.setWatchingCatchup(program.startAt)
        ensureCatchupGuide()
        Log.d(TAG, "catchup -> ${channel.name} 「${program.title}」from ${program.startAt}")
        if (!isPlaying) {
            loadChannel(channel, title = "回看 ${program.title}", subtitle = LOADING_SUBTITLE)
            return
        }
        showProgramOverlay(channel)
        beginSwitchHint("正在打开…")
        player.switch(channel, program.startAt)
    }

    /** 回到直播：清掉回看状态重新取流；本来就在直播就什么都不做 */
    private fun exitCatchupToLive() {
        if (catchupStreamStartAtSec == null) return
        val channel = channels.getOrNull(channelIndex) ?: return
        Log.d(TAG, "catchup -> back to live ${channel.name}")
        clearCatchupState()
        if (!isPlaying) {
            loadChannel(channel)
            return
        }
        showProgramOverlay(channel)
        beginSwitchHint("正在打开…")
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
            ((player.catchupStartAtSec ?: streamStart) - catchupProgramStartAtSec) + player.currentPositionSec
        }
    }

    /** 当前回看实际播到的时刻（服务器时间，秒）；普通直播为 null */
    private fun currentCatchupTimeSec(): Long? = catchupStreamStartAtSec?.let { start ->
        (player.catchupStartAtSec ?: start) + player.currentPositionSec.coerceAtLeast(0L)
    }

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

    private fun failCurrent(channel: Channel, reason: String, retryTitle: String) {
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
            showChannelCard("这个画质暂时看不了，已切回原来的画质", CardKind.TRANSIENT, 4000)
            return
        }
        if (catchupStreamStartAtSec != null) {
            // 回看失败：先把已播到的位置折进回看起点（重连后接着刚才的地方看，不回到片头）。
            // 连着几轮都放不出来就不在这档节目上耗着，回到直播——不播版权文案，
            // 回看失败更可能是这一档取不到或已过回看窗口
            if (isPlaying) foldCatchupPosition()
            if (retryBackoff.failureStreak >= CATCHUP_FAILURE_FALLBACK) {
                Log.w(TAG, "catchup keeps failing (#${retryBackoff.failureStreak}), fall back to live")
                showChannelCard("这个节目暂时看不了，已回到直播", CardKind.TRANSIENT, 4000)
                clearCatchupState()
            }
            recover(channel, retryTitle)
            return
        }
        if (isCopyrightRestricted(reason)) {
            showCopyrightRestricted(channel)
            return
        }
        recover(channel, retryTitle)
    }

    /** 服务端因版权/停播拒绝下发直播信号：直接展示官方停播文案，隔 60 秒后台静默重查一次 */
    private fun showCopyrightRestricted(channel: Channel) {
        cancelDelayedRetry()
        cancelSwitchHint()
        setPauseScrimVisible(false, immediate = true)
        clearStickyCard()
        player.stop()
        isPlaying = false
        loadingChannelPid = null
        currentQualityName = ""
        programOverlay.updateQuality("")
        setCoverMessage(COPYRIGHT_TITLE, COPYRIGHT_SUBTITLE)
        stopLoadingPulse()
        showCover()
        syncPreviewLayout(channel)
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

    private fun recover(channel: Channel, retryTitle: String) {
        cancelDelayedRetry()
        cancelSwitchHint()
        setPauseScrimVisible(false, immediate = true)
        clearStickyCard()
        // 这一次起播已经结束（下面要么立刻重来，要么进入退避等待）；用户再点同一个台应该重新取流
        loadingChannelPid = null
        val delayMs = retryBackoff.onFailure(SystemClock.elapsedRealtime())
        if (delayMs == 0L) {
            Log.d(TAG, "recover (#${retryBackoff.failureStreak}) ${channel.name}")
            loadChannel(channel, title = retryTitle, subtitle = "请稍候…")
            return
        }
        Log.d(TAG, "recover (#${retryBackoff.failureStreak}) ${channel.name} in $delayMs ms")
        player.stop()
        isPlaying = false
        currentQualityName = ""
        programOverlay.updateQuality("")
        setCoverMessage(GIVE_UP_TITLE, giveUpSubtitle())
        stopLoadingPulse()
        showCover()
        syncPreviewLayout(channel)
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
            if (!drawerOpen) channelDrawer?.clearSnapshots()
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        SnapshotLoader.trim()
        CatchupGuides.trim()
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
        resumeIfPaused()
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
        cancelPendingDrawerSwitch()
        handler.removeCallbacks(seekCommitRunnable)
        seekActive = false
        handler.removeCallbacks(singleTapFullscreenRunnable)
        handler.removeCallbacks(drawerPrewarmRunnable)
        drawerPrewarmScheduled = false
        handler.removeCallbacks(startUpdateCheckRunnable)
        drawerDragging = false
        guideDragging = false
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
        recyclePullTracker()
        cancelPreviewAnimation()
        stopLoadingPulse()
        cover.animate().cancel()
        pauseScrim.animate().cancel()
        channelCard.animate().cancel()
        touchGuide.animate().cancel()
        programOverlay.destroy()
        levelIndicator.destroy()
        channelDrawer?.destroy()
        guidePanel?.destroy()
        player.release()
        super.onDestroy()
    }

    private fun loadingTitle(name: String): String = name.ifEmpty { "正在打开" }

    private fun giveUpSubtitle(): String {
        val howToSwitch = if (isTelevision) "按上下键或确定键" else "轻点屏幕"
        return "稍后会自动重连，也可以${howToSwitch}观看其他精彩节目"
    }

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
        private const val SEEK_AUTO_COMMIT_MS = 700L
        private const val PAUSE_SCRIM_COLOR = 0x4D000000
        private const val CARD_FADE_RISE_DP = 8
        private const val CARD_ENTRY_SCALE = 0.94f
        private const val DRAWER_PREWARM_DELAY_MS = 1500L
        private const val UPDATE_CHECK_DELAY_MS = 8000L
        /** 主方向判定：纵向位移要是横向的 1.5 倍以上才算调亮度/音量 */
        private const val VERTICAL_DOMINANCE = 1.5f
        private const val TOUCH_IDLE = 0
        private const val TOUCH_LEVEL = 1
        private const val TOUCH_IGNORED = 2
        private const val TOUCH_DRAWER = 3
        private const val TOUCH_GUIDE = 4
        private const val PULL_OPEN_FRACTION = 0.25f
        private const val PULL_OPEN_VELOCITY = 700f
        /** 顶/底 32dp 留给系统状态栏与导航手势，不触发亮度/音量调节 */
        private const val EDGE_GESTURE_GUARD_DP = 32
        private const val DOUBLE_TAP_WINDOW_MS = 220L
        private const val ASPECT_HINT_DURATION_MS = 1600L
        private const val FAVORITE_HINT_DURATION_MS = 1500L
        /** Android 画中画比例限制为 1/2.39 .. 2.39，稍微收紧防浮点越界 */
        private const val PIP_MIN_ASPECT = 0.42f
        private const val PIP_MAX_ASPECT = 2.38f
        /** 落在顶部节目名下方，即使长频道名也不重叠，同时远离画面中央主体 */
        private const val LEVEL_INDICATOR_TOP_DP = 58
        private const val TOUCH_GUIDE_DURATION_MS = 5000L
        private const val TOUCH_GUIDE_FADE_MS = 300L
        private const val TOUCH_GUIDE_TEXT = "轻点显隐控制栏 · 右滑选台 · 左滑节目单 · 上下滑调亮度/音量"
        private const val PULSE_DURATION_MS = 1200L
        private const val DRAWER_SWITCH_DEBOUNCE_MS = 140L
        /** 回看这档连着放不出来就回到直播，不在死节目上耗着（2 次立刻重试 + 1 轮退避之后） */
        private const val CATCHUP_FAILURE_FALLBACK = 3
        /** 折算回看位置的最小已播时长：更短的零头不值得折，直接从上次的起点重连 */
        private const val CATCHUP_FOLD_MIN_POS_SEC = 5L
        private const val SHRUNK_VIDEO_LEFT_PAD_DP = 18
        private const val SHRUNK_VIDEO_RIGHT_PAD_DP = 22
        private const val SHRUNK_VIDEO_TOP_RESERVE_DP = 52
        private const val SHRUNK_VIDEO_BOTTOM_RESERVE_DP = 94
        private const val SHRUNK_VIDEO_RADIUS_DP = 10

        private const val BRAND_RED = 0xFFFF4D4F.toInt()
        private const val GRAY_SUB = 0xFFB5B5B5.toInt()
        private const val SHRUNK_COVER_COLOR = 0xFF121212.toInt()
        private const val COVER_TITLE_FULL_SP = 22f
        private const val COVER_SUB_FULL_SP = 15f
        private const val COVER_SHRUNK_SCALE = 0.80f

        private const val LOADING_SUBTITLE = "正在打开…"
        private const val COPYRIGHT_TITLE = "应版权方要求，暂停提供直播信号"
        private const val COPYRIGHT_SUBTITLE = "请点击观看其他精彩节目"
        private const val GIVE_UP_TITLE = "直播信号暂时中断"
        private const val STALLED_TEXT = "网络有点慢，正在加载…"
        private const val PAUSED_TEXT_TV = "画面已暂停，按任意键继续"
        private const val PAUSED_TEXT_TOUCH = "画面已暂停，轻点屏幕继续"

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
            val safeRatio = if (aspectRatio.isFinite() && aspectRatio > 0.2f && aspectRatio < 5f) {
                aspectRatio
            } else {
                16f / 9f
            }
            return if (screenWidth.toFloat() / screenHeight.toFloat() > safeRatio) {
                // 屏幕比视频宽（长屏手机）：左右留黑边
                val width = (screenHeight * safeRatio).toInt().coerceIn(1, screenWidth)
                VideoRect((screenWidth - width) / 2, 0, width, screenHeight)
            } else {
                // 屏幕比视频窄（4:3 电视）：上下留黑边
                val height = (screenWidth / safeRatio).toInt().coerceIn(1, screenHeight)
                VideoRect(0, (screenHeight - height) / 2, screenWidth, height)
            }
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
