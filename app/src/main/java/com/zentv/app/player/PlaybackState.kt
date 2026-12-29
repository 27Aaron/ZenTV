package com.zentv.app.player

import com.zentv.app.data.YspClient
import java.util.Locale
import kotlin.math.min

/**
 * 播放状态机的纯逻辑核心：不依赖 Android 框架，可直接做属性测试与不变量验证。
 */

/**
 * 自动重连退避状态机。
 *
 * 不变量：
 * 1. 前 [MAX_IMMEDIATE] 次失败立刻重试（返回 0ms），之后按 15s → 30s → 60s → 60s… 递增；
 * 2. 只有真正稳定播放（`playingSinceAt >= 0`）满 [STABLE_PLAYBACK_MS] 之后再出错，连败计数才归零；
 *    一直没播出来的退避等待绝不会把连败计数重置回 0。
 */
internal class RetryBackoff(
    private val maxImmediate: Int = MAX_IMMEDIATE,
    private val baseDelayMs: Long = BASE_DELAY_MS,
    private val maxDelayMs: Long = MAX_DELAY_MS,
    private val maxSteps: Int = MAX_STEPS,
    private val stablePlaybackMs: Long = STABLE_PLAYBACK_MS,
    private val networkMinGapMs: Long = NETWORK_MIN_GAP_MS,
) {
    var failureStreak: Int = 0
        private set

    private var playingSinceAt: Long = -1L
    private var lastFailureAt: Long = -1L

    fun onPlaying(nowMs: Long) {
        if (playingSinceAt < 0L) playingSinceAt = nowMs
    }

    /** 换台或手动重新选台：重新从第一次数起 */
    fun reset() {
        failureStreak = 0
        playingSinceAt = -1L
        lastFailureAt = -1L
    }

    /** 记录一次失败，返回本次重试前应等待的毫秒数（0 表示立刻重载） */
    fun onFailure(nowMs: Long): Long {
        if (playingSinceAt >= 0L && nowMs - playingSinceAt >= stablePlaybackMs) {
            failureStreak = 0
        }
        playingSinceAt = -1L
        lastFailureAt = nowMs
        failureStreak++
        if (failureStreak <= maxImmediate) return 0L
        val step = (failureStreak - maxImmediate - 1).coerceIn(0, maxSteps)
        return min(baseDelayMs shl step, maxDelayMs)
    }

    /** 网络恢复回调是否允许立刻重连（防抖） */
    fun canNetworkRetry(nowMs: Long): Boolean =
        lastFailureAt < 0L || nowMs - lastFailureAt >= networkMinGapMs

    companion object {
        const val MAX_IMMEDIATE = 2
        const val MAX_STEPS = 2
        const val BASE_DELAY_MS = 15_000L
        const val MAX_DELAY_MS = 60_000L
        const val STABLE_PLAYBACK_MS = 30_000L
        const val NETWORK_MIN_GAP_MS = 3_000L
    }
}

/**
 * 可暂停的看门狗计时器（用于首帧看门狗）。
 *
 * 不变量：任意次暂停/恢复后，活跃（未暂停）时长恰好等于 [arm] 指定的 timeoutMs，
 * 暂停期间的时间绝不计入超时。
 */
internal class PausableTimer {
    var armed: Boolean = false
        private set
    private var running: Boolean = false
    private var deadlineMs: Long = 0L
    private var remainingMs: Long = 0L

    /** 武装计时器；返回应当 postDelayed 的时长，若当前暂停中则返回 null */
    fun arm(nowMs: Long, timeoutMs: Long, isRunning: Boolean): Long? {
        val clamped = timeoutMs.coerceAtLeast(1L)
        armed = true
        remainingMs = clamped
        running = isRunning
        return if (isRunning) {
            deadlineMs = nowMs + clamped
            clamped
        } else {
            null
        }
    }

    /** 暂停计时：把剩余时长冻结下来 */
    fun pause(nowMs: Long) {
        if (!armed || !running) return
        remainingMs = (deadlineMs - nowMs).coerceAtLeast(1L)
        running = false
    }

    /** 恢复计时：返回应重新 postDelayed 的剩余时长；未武装或已在运行返回 null */
    fun resume(nowMs: Long): Long? {
        if (!armed || running) return null
        running = true
        deadlineMs = nowMs + remainingMs
        return remainingMs
    }

    /** 查询当前正在运行的计时器剩余等待时长；未武装或暂停中返回 null */
    fun currentDelayMs(nowMs: Long): Long? =
        if (armed && running) (deadlineMs - nowMs).coerceAtLeast(1L) else null

    fun disarm() {
        armed = false
        running = false
        remainingMs = 0L
        deadlineMs = 0L
    }
}

/**
 * 分离「取流代数」和「播放器挂流代数」，并跟踪当前已挂流的首帧出画与单次上报状态。
 *
 * 不变量：
 * 1. 新换台/起播/取消都会推进 [resolveGeneration]，任何在途的旧取流回调必然被丢弃；
 * 2. 取消尚未生效的无缝切换（[cancelPendingSwitch]）只作废在途取流，
 *    保持当前正在播的 [appliedGeneration] 不变且 [isAppliedCurrent] 恢复为 true，
 *    看门狗、解码器标签匹配和断流监听不会失灵；
 * 3. 每挂一路新流（[onApplied]），`onPlaying` 至多只允许对外上报一次（[playingReported] 守卫），
 *    即使在无缝切换窗口内出首帧，取消切换后也恰好补发一次、已上报过的稳态流绝不重复上报。
 */
internal class StreamGeneration {
    @Volatile
    var resolveGeneration: Int = 0
        private set

    var appliedGeneration: Int = 0
        private set

    var itemApplied: Boolean = false
        private set

    private var appliedCurrent: Boolean = false

    /** 挂着的这路流出过画面没有；用来区分「起播时的缓冲」和「看着看着卡住」 */
    var renderedSinceApply: Boolean = false
        private set

    /** 挂着的这路流是否已向外部上报过 onPlaying；防止在途切换取消/续期失败时重复触发 */
    var playingReported: Boolean = false
        private set

    /** 起播（黑屏覆盖）：旧流立刻停掉 */
    fun beginLoad(): Int {
        itemApplied = false
        appliedCurrent = false
        renderedSinceApply = false
        playingReported = false
        return ++resolveGeneration
    }

    /** 停播：挂着的流和在途取流一并作废 */
    fun stop() {
        itemApplied = false
        appliedCurrent = false
        renderedSinceApply = false
        playingReported = false
        ++resolveGeneration
    }

    /** 无缝换台/换画质：只推进取流代数，旧流继续放直到新流 apply */
    fun beginSwitch(): Int {
        appliedCurrent = false
        return ++resolveGeneration
    }

    /** 取消在途的无缝切换：作废在途取流，同时让当前仍在播的旧流继续作为活跃流 */
    fun cancelPendingSwitch() {
        ++resolveGeneration
        appliedCurrent = itemApplied
    }

    /** 新流正式交给 ExoPlayer */
    fun onApplied(generation: Int) {
        appliedCurrent = generation == resolveGeneration || (appliedCurrent && generation == appliedGeneration)
        appliedGeneration = generation
        itemApplied = true
        renderedSinceApply = false
        playingReported = false
    }

    /**
     * 当前已挂流渲染出首帧：即使正处于无缝切换窗口内（[isAppliedCurrent] 为 false）
     * 也必须先记下 [renderedSinceApply]，免得取消切换后首帧看门狗误杀正常硬解。
     * 返回 true 表示当前流就是活跃流且尚未上报过，应立刻回调 `listener.onPlaying()`。
     */
    fun onFirstFrameRendered(): Boolean {
        if (!itemApplied) return false
        renderedSinceApply = true
        return consumePendingPlayingReport()
    }

    /**
     * 若当前活跃流已出过首帧且尚未对外上报过 `onPlaying`，标记已上报并返回 true（单次守卫）。
     * 用于切换取消/续期失败回退旧流后补发在窗口内被吞掉的首帧通知。
     */
    fun consumePendingPlayingReport(): Boolean {
        if (!isAppliedCurrent() || !renderedSinceApply || playingReported) return false
        playingReported = true
        return true
    }

    fun isResolveCurrent(generation: Int): Boolean = generation == resolveGeneration

    fun isAppliedCurrent(): Boolean = itemApplied && appliedCurrent
}

/**
 * 画质切换与回退状态机。
 *
 * 不变量：
 * 1. `goodFn` 始终是最近一次真正出过画面的合法档位（初始为启动档位）；
 * 2. 换画质中途连点多个档位，回退目标始终保持最初稳定播放的 `revertFn`；
 * 3. 任意一次切换已把旧流从播放器顶掉（`switchApplied == true`）后，
 *    后续切换失败或反悔都要重新起播；
 * 4. 只有新画质真正出画面、且服务端给的档位与请求一致时，才返回需要持久化的档位。
 */
internal class QualityState(initialFn: String) {
    data class RevertDecision(val targetFn: String, val needsReload: Boolean)

    var appliedFn: String = initialFn
        private set
    var goodFn: String = initialFn
        private set
    var revertFn: String? = null
        private set
    var switchApplied: Boolean = false
        private set

    /** 服务端下发了新档位清单 */
    fun onDefinitions(currentFn: String) {
        appliedFn = currentFn
        if (revertFn != null) switchApplied = true
    }

    /**
     * 准备切换到 [targetFn]。
     * 若正在看的就是目标档位，返回 false（反悔由 [cancelToStable] 判断）。
     */
    fun isStableTarget(targetFn: String): Boolean = targetFn == (revertFn ?: goodFn)

    fun beginSwitch(fallbackStableFn: String) {
        if (revertFn == null) {
            revertFn = goodFn.ifEmpty { fallbackStableFn }
            switchApplied = false
        }
        // 多跳切换时保留已为 true 的 switchApplied：旧流已经被顶掉，绝不能重置回 false
    }

    /** 反悔点回稳定档位 */
    fun cancelToStable(isPlaying: Boolean): RevertDecision? = revertToStable(isPlaying)

    /** 当前换画质失败，若处于换画质过程则返回回退决策，否则返回 null 走常规故障恢复 */
    fun onFailure(isPlaying: Boolean): RevertDecision? = revertToStable(isPlaying)

    private fun revertToStable(isPlaying: Boolean): RevertDecision? {
        val target = revertFn ?: return null
        val reload = switchApplied || !isPlaying
        clearPendingSwitch()
        return RevertDecision(target, reload)
    }

    /** 画面真正出来：更新稳定档位，若应持久化本次用户选择的画质则返回该档位名 */
    fun onPlaying(requestedDefn: String): String? {
        if (appliedFn.isNotEmpty()) goodFn = appliedFn
        val wasSwitching = revertFn != null
        revertFn = null
        switchApplied = false
        return if (wasSwitching && requestedDefn == appliedFn && appliedFn.isNotEmpty()) {
            appliedFn
        } else {
            null
        }
    }

    /** 启动或切回默认档重新起播 */
    fun clearPendingSwitch() {
        revertFn = null
        switchApplied = false
    }
}

/** 外部 Intent extras 校验：Activity 是 exported 的，三个字段都按不可信输入处理。 */
internal object IntentSanitizer {
    const val MAX_NAME_LENGTH = 20

    fun sanitizeName(raw: String?, fallback: String): String =
        raw?.trim()?.take(MAX_NAME_LENGTH)?.ifEmpty { null } ?: fallback

    fun sanitizeDefn(raw: String?, fallback: String): String {
        val trimmed = raw?.trim()?.lowercase(Locale.US).orEmpty()
        if (trimmed.isEmpty()) return YspClient.normalizeDefn(fallback)
        val normalized = YspClient.normalizeDefn(trimmed)
        // 若传入的是非法字符串（被 normalizeDefn 回退），不强行覆盖用户保存的画质，改回 fallback
        return if (normalized == trimmed) normalized else YspClient.normalizeDefn(fallback)
    }

    /**
     * 回看起点（服务器时间，unix 秒）：落在回看窗口（7 天）内、又至少比直播头落后
     * [CATCHUP_MIN_LAG_SEC] 才收下，其余一律丢弃回落到直播。
     */
    fun sanitizePlaybacktime(raw: String?, nowSec: Long): Long? {
        val value = raw?.trim()?.toLongOrNull() ?: return null
        if (value > nowSec - CATCHUP_MIN_LAG_SEC) return null
        if (value < nowSec - CATCHUP_WINDOW_SEC + CATCHUP_MIN_LAG_SEC) return null
        return value
    }

    /** 服务端回看窗口：7 天 */
    const val CATCHUP_WINDOW_SEC = 7 * 24 * 3600L

    /** 回看起点至少要比直播头落后这么多，免得铸出「现在」 */
    const val CATCHUP_MIN_LAG_SEC = 60L
}

/** 右下角频道卡片类型：取代 boolean + 文本比对，避免慢换台提示误伤其他卡片。 */
internal enum class CardKind {
    NONE,
    TRANSIENT,
    STALLED,
    PAUSED,
}

/**
 * 回看进度模式的遥控器步长：
 * - 单次点按固定 ±10 秒（微调精准）；
 * - 长按按固定节拍（100ms / 次，10 步/秒）依按住时长平缓提速（1 / 3 / 6 / 10 分钟/秒），
 *   摆脱不同遥控器 30~80ms 连发频率差异；
 * - 同时按当前节目总时长做上限约束（再快也不超过 ~10 秒扫完全档），短节目不会半秒撞墙。
 */
internal object SeekSteps {
    const val TAP_STEP_SEC = 10L
    const val REPEAT_INTERVAL_MS = 100L
    private const val MIN_HOLD_STEP_SEC = 5L
    private const val FULL_SWEEP_STEPS = 100L

    fun holdStepSec(holdDurationMs: Long, programDurationSec: Long): Long {
        val base = when {
            holdDurationMs >= 4_000L -> 60L
            holdDurationMs >= 2_500L -> 36L
            holdDurationMs >= 1_000L -> 18L
            else -> 6L
        }
        if (programDurationSec <= 0L) return base
        val cap = (programDurationSec / FULL_SWEEP_STEPS).coerceAtLeast(MIN_HOLD_STEP_SEC)
        return minOf(base, cap)
    }
}

/**
 * vkey 静默续期的时机。
 *
 * 播放地址里带着会过期的票据（`vkey`），到期后 CDN 对播放列表刷新回 403。
 * 换台链路本来就是「先取好新地址、旧流放到新流首帧」，所以像换台一样提前重取一次，
 * 用户看不到中断。
 *
 * 续期点和官方 TVK 播放器一致：在间隔的 80% 处（`logic.d` 把秒数乘 800 当作毫秒），
 * 留 20% 的余量给取流、起播和失败重试。间隔 <= 0 时返回 -1，表示不续期。
 */
internal object VkeyRenewal {
    /** 间隔秒数 → 续期毫秒数的系数：80% */
    private const val RENEW_AT_MILLIS_PER_SECOND = 800L

    /** 返回下次续期前应等待的毫秒数；间隔 <= 0 返回 -1，表示不续期 */
    fun delayMs(intervalSec: Long): Long {
        if (intervalSec <= 0L) return -1L
        return intervalSec * RENEW_AT_MILLIS_PER_SECOND
    }

    /** 取消在途切换 / 回退旧流时，按原续期截止点计算剩余等待时长；没有安排过续期返回 -1 */
    fun remainingDelayMs(renewAtUptimeMs: Long, nowUptimeMs: Long): Long {
        if (renewAtUptimeMs <= 0L) return -1L
        return (renewAtUptimeMs - nowUptimeMs).coerceAtLeast(PrefetchPolicy.MIN_RENEW_DELAY_MS)
    }
}

/** 回看窗口内跳转判定：目标时刻落在当前已加载的 VOD 时长内时直接 seekTo，免去重新取流与改写列表 */
internal object CatchupSeekWindow {
    /** 距离 VOD 末尾至少留这么多余量，免得一跳就触到 EXT-X-ENDLIST 立刻结束 */
    const val TAIL_MARGIN_MS = 5_000L

    /** 返回在当前流里的毫秒偏移；不在窗口内返回 null */
    fun inWindowOffsetMs(streamStartSec: Long, targetSec: Long, durationMs: Long): Long? {
        if (durationMs <= TAIL_MARGIN_MS) return null
        val offsetMs = (targetSec - streamStartSec) * 1000L
        if (offsetMs < 0L || offsetMs > durationMs - TAIL_MARGIN_MS) return null
        return offsetMs
    }
}

/**
 * 换台预取的可用窗口和续期顺延。
 *
 * 预取到的地址是在过去某一刻铸出来的，vkey 的 80% 续期点也从那一刻算。
 * 真正用上时年龄不能太大；起播后的续期要减去已经过去的时间，
 * 否则会按「刚取的」再等一个完整的 80%，票据可能先到期。
 */
internal object PrefetchPolicy {
    /** 预取结果最多留这么久；再久就重新取，免得地址过期或服务端换了流 */
    const val MAX_AGE_MS = 60_000L

    /** 目标频道的预取已经在跑时，换台最多等它这么久；没开始就直接自己取 */
    const val JOIN_TIMEOUT_MS = 800L

    /** 离续期点太近时，至少隔这么久再续，避免刚用上就重取 */
    const val MIN_RENEW_DELAY_MS = 5_000L

    /** 预取年龄上限：最多 [MAX_AGE_MS]，且不超过 vkey 续期点的一半 */
    fun maxAgeMs(intervalSec: Long): Long {
        if (intervalSec <= 0L) return 0L
        return minOf(MAX_AGE_MS, intervalSec * 1000L / 2)
    }

    // 不知道续期间隔就等于不知道票据什么时候到期，这种地址不拿来预取
    fun isFresh(ageMs: Long, intervalSec: Long): Boolean =
        intervalSec > 0L && ageMs in 0..maxAgeMs(intervalSec)

    /** 用预取地址起播后，下一次续期还要等多久；interval <= 0 时返回 -1 */
    fun renewDelayMs(intervalSec: Long, ageMs: Long): Long {
        val base = VkeyRenewal.delayMs(intervalSec)
        if (base < 0L) return -1L
        return (base - ageMs).coerceAtLeast(MIN_RENEW_DELAY_MS)
    }
}

/**
 * 轻量多槽直播地址缓存（默认 3 槽 LRU）：
 * 保留最近解析或预取的直播 [YspClient.PlayInfo] 及其解析时刻，
 * 让「双台来回切」「全屏方向预测预取」与「点按抢跑」直接 0 ms 命中地址；
 * 有效期严格服从 [PrefetchPolicy.isFresh]，播放出错或停播时立即剔除。
 */
internal class PlayInfoCache(
    private val maxEntries: Int = MAX_ENTRIES,
) {
    private class Entry(
        val info: YspClient.PlayInfo,
        val readyAtMs: Long,
    )

    private val lock = Any()
    private val entries = object : LinkedHashMap<String, Entry>(maxEntries + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean =
            size > maxEntries
    }

    fun put(pid: String, defn: String, info: YspClient.PlayInfo, readyAtMs: Long) {
        if (pid.isEmpty() || info.renewIntervalSec <= 0L || info.drmProtected) return
        synchronized(lock) {
            entries[key(pid, defn)] = Entry(info, readyAtMs)
        }
    }

    /** 命中且仍在保鲜期内时返回 (PlayInfo, ageMs)，不消耗以便双台来回切复用；过期自动剔除 */
    fun getFresh(pid: String, defn: String, nowMs: Long): Pair<YspClient.PlayInfo, Long>? {
        val k = key(pid, defn)
        synchronized(lock) {
            val entry = entries[k] ?: return null
            val ageMs = (nowMs - entry.readyAtMs).coerceAtLeast(0L)
            if (!PrefetchPolicy.isFresh(ageMs, entry.info.renewIntervalSec)) {
                entries.remove(k)
                return null
            }
            return entry.info to ageMs
        }
    }

    fun evict(pid: String, defn: String) {
        synchronized(lock) {
            entries.remove(key(pid, defn))
        }
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
        }
    }

    private fun key(pid: String, defn: String): String = "$pid|$defn"

    companion object {
        const val MAX_ENTRIES = 3
    }
}
