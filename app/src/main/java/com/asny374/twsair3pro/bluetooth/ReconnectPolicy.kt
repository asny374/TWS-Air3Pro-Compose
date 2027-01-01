package com.asny374.twsair3pro.bluetooth

import java.util.ArrayDeque

/**
 * 纯函数 / 可单测的重连预算与退避状态机（条目 1、3）。
 * - ACL 频繁通断、冷启动/回前台自动连接与断连排期共享同一套次数上限、1小时频控与递增退避；
 * - 一次连接失败 + 快速 ACL 断开仅扣 1 次预算（不双重扣费），同时保留抖动退避；
 * - 1 小时频控历史支持导出/恢复持久化，杀进程不绕过频控；
 * - 预算耗尽后直接停下；长冷却期满后（前台或 ACL 唤醒）仅放行一次试探，不会永久锁死也不无限循环。
 */
internal class ReconnectBudgetEngine(
    initialAttempt: Int = 0,
    initialExhaustedAt: Long = 0L,
    initialHistory: List<Long> = emptyList()
) {
    companion object {
        const val MAX_ATTEMPTS = 5
        const val MAX_PER_HOUR = 20
        const val COOLDOWN_MS = 10 * 60_000L
        const val RESET_MIN_GAP_MS = 10 * 60_000L
        const val FLAP_WINDOW_MS = 30_000L
        const val BG_MIN_DELAY_MS = 60_000L
        /** 稳定满 15s 衰减 1 次失败计数；短连后 60s 内再次连断视作抖动循环并回收该次短衰减。 */
        const val SHORT_STABLE_DECAY_MS = 15_000L
        /** 连续稳定满 5 分钟才完全清零失败计数（足以确认非 15s 短连抖动循环）。 */
        const val FULL_STABLE_RESET_MS = 5 * 60_000L
        const val SHORT_LOOP_WINDOW_MS = 60_000L
        val BACKOFF_MS = longArrayOf(5_000L, 15_000L, 30_000L, 60_000L, 120_000L)
    }

    sealed class Decision {
        data class Proceed(val attempt: Int, val delayMs: Long) : Decision()
        data class Stop(val reason: String, val uiStatus: String) : Decision()
    }

    var attempt: Int = initialAttempt.coerceIn(0, MAX_ATTEMPTS)
        private set
    var exhaustedAt: Long = initialExhaustedAt
        private set
    var lastBudgetResetAt: Long = 0L
        private set
    var lastAttemptAt: Long = 0L
        private set
    var lastAclDisconnectAt: Long = 0L
        private set
    private var flapDetected: Boolean = false
    private var settlingMac: String? = null
    private var lastShortDecayAt: Long = 0L

    private fun reclaimShortDecayIfLooping(now: Long) {
        if (lastShortDecayAt <= 0L) return
        if (now - lastShortDecayAt < SHORT_LOOP_WINDOW_MS) {
            attempt = (attempt + 1).coerceAtMost(MAX_ATTEMPTS)
            if (attempt >= MAX_ATTEMPTS && exhaustedAt == 0L) exhaustedAt = now
            flapDetected = true
        } else if (lastAclDisconnectAt <= 0L || now - lastAclDisconnectAt >= SHORT_LOOP_WINDOW_MS) {
            // 稳定 15s 后正常收盒并间隔 >=60s 再开盖：清除上次短连收盒留下的抖动标记，避免误入 60s 退避
            flapDetected = false
        }
        lastShortDecayAt = 0L
    }

    fun cancelAclSettle() {
        settlingMac = null
    }

    private val history = ArrayDeque<Long>()

    init {
        initialHistory.sorted().forEach { ts ->
            if (ts > 0L) history.addLast(ts)
        }
        while (history.size > MAX_PER_HOUR * 2) {
            history.pollFirst()
        }
    }

    private fun pruneHistory(now: Long) {
        while (history.isNotEmpty() && now - history.peekFirst()!! > 3_600_000L) {
            history.pollFirst()
        }
    }

    fun exportHistory(now: Long): List<Long> {
        pruneHistory(now)
        return history.toList()
    }

    fun isRateLimitReached(now: Long): Boolean {
        pruneHistory(now)
        return history.size >= MAX_PER_HOUR
    }

    fun isBudgetExhausted(): Boolean = attempt >= MAX_ATTEMPTS

    /**
     * 记录 ACL 断开抖动信号（用于触发下一次 ACL 重连的递增退避），
     * 不在原重连尝试之外重复扣减 attempt（杜绝单次抖动双重扣费导致 5 次预算变 3 次）。
     */
    fun onAclDisconnect(now: Long, wasConnectingOrShortLive: Boolean): Boolean {
        cancelAclSettle()
        val rapidFlap = wasConnectingOrShortLive ||
            (lastAclDisconnectAt > 0L && now - lastAclDisconnectAt < FLAP_WINDOW_MS) ||
            (lastAttemptAt > 0L && now - lastAttemptAt < FLAP_WINDOW_MS)
        lastAclDisconnectAt = now
        if (rapidFlap) {
            flapDetected = true
            return true
        }
        return false
    }

    /**
     * 申请一次 ACL 触发的自动重连：
     * - 预算耗尽时若冷却期已满，仅放行 1 次试探（隔天耳机回来不会永久 Stop）；否则直接 Stop；
     * - 1 小时频控超限时直接 Stop；
     * - 首次干净连接可立即发起（0ms），存在历史失败或 ACL 抖动时按 5s->15s->30s->60s->120s 递增退避。
     */
    fun requestAclConnect(now: Long, background: Boolean, mac: String? = null): Decision {
        cancelAclSettle()
        reclaimShortDecayIfLooping(now)
        if (attempt >= MAX_ATTEMPTS) {
            if (!tryReleaseOneAfterCooldown(now)) {
                if (exhaustedAt == 0L) exhaustedAt = now
                return Decision.Stop(
                    reason = "ACL 重连预算耗尽（$attempt/$MAX_ATTEMPTS），停止自动重连",
                    uiStatus = "重连次数用完，请点连接重试"
                )
            }
        }
        if (isRateLimitReached(now)) {
            if (exhaustedAt == 0L) exhaustedAt = now
            return Decision.Stop(
                reason = "1小时重连次数达上限（$MAX_PER_HOUR 次），暂停自动重连",
                uiStatus = "重连太频繁，已暂停自动重连"
            )
        }
        val hadRecentFlap = flapDetected || attempt > 0 ||
            (lastAclDisconnectAt > 0L && now - lastAclDisconnectAt < FLAP_WINDOW_MS) ||
            (lastAttemptAt > 0L && now - lastAttemptAt < FLAP_WINDOW_MS)
        attempt++
        if (attempt >= MAX_ATTEMPTS) exhaustedAt = now
        history.addLast(now)
        lastAttemptAt = now
        flapDetected = false
        val baseDelay = if (!hadRecentFlap && attempt == 1) 0L else BACKOFF_MS[(attempt - 1).coerceIn(0, BACKOFF_MS.lastIndex)]
        val delayMs = if (background && baseDelay > 0L) maxOf(baseDelay, BG_MIN_DELAY_MS) else baseDelay
        // 只有首次开盖的短缓冲可以被同一设备接管，长退避不在此列。
        if (delayMs == 0L) settlingMac = mac
        return Decision.Proceed(attempt = attempt, delayMs = delayMs)
    }

    /**
     * 申请一次非手动自动连接（冷启动 / onResume / 进程恢复）：
     * 与 ACL/定时重连共享同一套预算与小时频控，杜绝 autoConnectLast 绕过预算。
     * 注意（1.1）：系统显示蓝牙在线（deviceOnlineInOs = true）只能复用「冷却后放行 1 次试探」语义，
     * 严禁清零 attempt 或 flapDetected；预算清零仅允许「用户手动连接」或「稳定连接满 15s」。
     */
    fun requestAutoConnect(
        now: Long,
        allowCooldownRelease: Boolean,
        deviceOnlineInOs: Boolean = false,
        mac: String? = null
    ): Decision {
        val reuse = !mac.isNullOrBlank() && mac.equals(settlingMac, ignoreCase = true)
        cancelAclSettle()
        // 这次 ACL 首连已计入历史，即使恰好是小时内第 20 次也应允许它完成。
        if (reuse) return Decision.Proceed(attempt, 0L)
        reclaimShortDecayIfLooping(now)
        if (isRateLimitReached(now)) {
            if (exhaustedAt == 0L) exhaustedAt = now
            return Decision.Stop(
                reason = "1小时重连次数达上限（$MAX_PER_HOUR 次），暂停自动连接",
                uiStatus = "重连太频繁，已暂停自动重连"
            )
        }
        if (attempt >= MAX_ATTEMPTS) {
            val canTryCooldownProbe = allowCooldownRelease || deviceOnlineInOs
            if (!canTryCooldownProbe || !tryReleaseOneAfterCooldown(now)) {
                if (exhaustedAt == 0L) exhaustedAt = now
                return Decision.Stop(
                    reason = "自动连接预算已耗尽（$attempt/$MAX_ATTEMPTS），需点连接重试",
                    uiStatus = "重连次数用完，请点连接重试"
                )
            }
        }
        attempt++
        if (attempt >= MAX_ATTEMPTS) exhaustedAt = now
        history.addLast(now)
        lastAttemptAt = now
        return Decision.Proceed(attempt = attempt, delayMs = 0L)
    }

    /**
     * 申请一次断连后的定时自动重连（递增退避，预算耗尽直接 Stop）。
     * 当刚开盖触发首连因耳机 GAIA 服务未就绪失败（fastFirstRetry = true 且尚未达多次失败）时，
     * 允许一次 2 秒快速补连，避免在后台直接陷入 60 秒长等待。
     */
    fun requestScheduledReconnect(
        now: Long,
        background: Boolean,
        fastFirstRetry: Boolean = false
    ): Decision {
        cancelAclSettle()
        reclaimShortDecayIfLooping(now)
        if (attempt >= MAX_ATTEMPTS) {
            if (exhaustedAt == 0L) exhaustedAt = now
            return Decision.Stop(
                reason = "重连预算耗尽（$attempt/$MAX_ATTEMPTS），停止自动重连并退出保活服务",
                uiStatus = "重连次数用完，请点连接重试"
            )
        }
        if (isRateLimitReached(now)) {
            if (exhaustedAt == 0L) exhaustedAt = now
            return Decision.Stop(
                reason = "1小时重连次数达上限（$MAX_PER_HOUR 次），停止自动重连并退出保活服务",
                uiStatus = "重连太频繁，已暂停自动重连"
            )
        }
        val wasFirst = attempt <= 1
        attempt++
        if (attempt >= MAX_ATTEMPTS) exhaustedAt = now
        history.addLast(now)
        lastAttemptAt = now
        if (fastFirstRetry && wasFirst) {
            return Decision.Proceed(attempt = attempt, delayMs = 2_000L)
        }
        val baseDelay = BACKOFF_MS[(attempt - 1).coerceIn(0, BACKOFF_MS.lastIndex)]
        val delayMs = if (background) maxOf(baseDelay, BG_MIN_DELAY_MS) else baseDelay
        return Decision.Proceed(attempt = attempt, delayMs = delayMs)
    }

    /**
     * 稳定连接后的失败计数衰减与清零（保留 1 小时 20 次频控历史）：
     * - 稳定时长不足 15s：不衰减；
     * - 稳定满 15s 但不足 5 分钟：attempt 仅减 1（不低于 0），既确保间隔 >=2 分钟的正常短时开合盖不触发 60s 退避，
     *   又在短时连断抖动循环（60s 内再次断连/重连）时回收该次短衰减，让 attempt 正常累积并触发递增退避；
     * - 稳定满 5 分钟（FULL_STABLE_RESET_MS）：确认链路长期健康，完全清零 attempt 与抖动状态。
     */
    fun onStableConnected(now: Long, stableDurationMs: Long) {
        cancelAclSettle()
        if (stableDurationMs >= FULL_STABLE_RESET_MS) {
            attempt = 0
            exhaustedAt = 0L
            lastBudgetResetAt = now
            lastAclDisconnectAt = 0L
            flapDetected = false
            lastShortDecayAt = 0L
            return
        }
        if (stableDurationMs >= SHORT_STABLE_DECAY_MS) {
            if (attempt > 0) {
                attempt--
                lastShortDecayAt = now
            }
            if (attempt < MAX_ATTEMPTS) exhaustedAt = 0L
            lastBudgetResetAt = now
            lastAclDisconnectAt = 0L
            flapDetected = false
        }
    }

    /** 冷却期满时仅放行一次试探（不会无限重置）。 */
    fun tryReleaseOneAfterCooldown(now: Long): Boolean {
        if (attempt < MAX_ATTEMPTS) return true
        if (exhaustedAt > 0L && now - exhaustedAt < COOLDOWN_MS) return false
        attempt = MAX_ATTEMPTS - 1
        return true
    }

    fun reset(now: Long, byUser: Boolean): Boolean {
        cancelAclSettle()
        if (!byUser && attempt > 0 && lastBudgetResetAt > 0L && now - lastBudgetResetAt < RESET_MIN_GAP_MS) {
            return false
        }
        attempt = 0
        exhaustedAt = 0L
        lastBudgetResetAt = now
        lastAclDisconnectAt = 0L
        flapDetected = false
        lastShortDecayAt = 0L
        return true
    }
}

/**
 * 纯函数 / 可单测的心跳退避策略（条目 2）。
 * - 杜绝 5 秒高频唤醒；
 * - 探活失败（含发送失败）逐次拉长退避间隔（前台 30s -> 60s -> 120s，后台 60s -> 120s -> 240s），连续失败 3 次判死。
 */
internal class HeartbeatBackoffPolicy {
    companion object {
        const val MAX_PROBE_FAILS = 3
        const val PROBE_ACK_WINDOW_MS = 5_000L
        val FG_PROBE_BACKOFF_MS = longArrayOf(30_000L, 60_000L, 120_000L)
        val BG_PROBE_BACKOFF_MS = longArrayOf(60_000L, 120_000L, 240_000L)
        // 深度省电档（1.2）：180s 空闲探活 + 5s 窗口 + 60s 退避 + 5s + 90s 退避 + 5s = 345s（≤6 分钟判死）
        val DEEP_PROBE_BACKOFF_MS = longArrayOf(60_000L, 90_000L, 120_000L)

        fun checkIntervalMs(background: Boolean, deepPowerSave: Boolean = false): Long = when {
            background && deepPowerSave -> 90_000L
            background -> 60_000L
            else -> 15_000L
        }

        fun probeIdleThresholdMs(background: Boolean, deepPowerSave: Boolean = false): Long = when {
            background && deepPowerSave -> 180_000L
            background -> 180_000L
            else -> 45_000L
        }

        // 空闲阈值可能刚好落在两次检查之间，再为探活回包保留一个窗口；深度省电档上限不超过 300s。
        fun rxFreshWindowMs(background: Boolean, deepPowerSave: Boolean = false): Long {
            val raw = probeIdleThresholdMs(background, deepPowerSave) +
                checkIntervalMs(background, deepPowerSave) +
                PROBE_ACK_WINDOW_MS
            return if (background && deepPowerSave) minOf(raw, 275_000L) else raw
        }
    }

    sealed class Action {
        data class Sleep(val delayMs: Long) : Action()
        data class SendProbe(val failCount: Int, val nextBackoffMs: Long) : Action()
        data class MarkUnresponsive(val failCount: Int, val nextBackoffMs: Long) : Action()
        data class DeclareDead(val reason: String) : Action()
    }

    var consecutiveProbeFails: Int = 0
        private set
    var probeSentAt: Long = 0L
        private set
    var nextAllowedProbeAt: Long = 0L
        private set

    fun onValidRx() {
        consecutiveProbeFails = 0
        probeSentAt = 0L
        nextAllowedProbeAt = 0L
    }

    /** 发送探活帧本身失败（如队列满/套接字失效）时，立即按一次探活失败处理。 */
    fun onProbeSendFailed(now: Long, background: Boolean, deepPowerSave: Boolean = false): Action {
        consecutiveProbeFails++
        probeSentAt = 0L
        if (consecutiveProbeFails >= MAX_PROBE_FAILS) {
            return Action.DeclareDead("心跳探活发送连续 $consecutiveProbeFails 次失败")
        }
        val backoff = currentBackoffMs(background, consecutiveProbeFails - 1, deepPowerSave)
        nextAllowedProbeAt = now + backoff
        return Action.MarkUnresponsive(consecutiveProbeFails, backoff)
    }

    /** 回前台发出的 519 与定时心跳共用一个应答窗口。 */
    fun requestImmediateProbe(now: Long): Boolean {
        if (probeSentAt != 0L) return false
        nextAllowedProbeAt = 0L
        probeSentAt = now
        return true
    }

    fun currentBackoffMs(
        background: Boolean,
        failCount: Int = consecutiveProbeFails,
        deepPowerSave: Boolean = false
    ): Long {
        val table = when {
            background && deepPowerSave -> DEEP_PROBE_BACKOFF_MS
            background -> BG_PROBE_BACKOFF_MS
            else -> FG_PROBE_BACKOFF_MS
        }
        val idx = failCount.coerceIn(0, table.lastIndex)
        return table[idx]
    }

    fun evaluate(now: Long, lastRxAt: Long, background: Boolean, deepPowerSave: Boolean = false): Action {
        // 1. 刚发过探活且已超过 5s 回包窗口仍未收到任何有效帧 -> 探活失败并进入递增退避
        if (probeSentAt > 0L && lastRxAt < probeSentAt && now - probeSentAt >= PROBE_ACK_WINDOW_MS) {
            consecutiveProbeFails++
            probeSentAt = 0L
            if (consecutiveProbeFails >= MAX_PROBE_FAILS) {
                return Action.DeclareDead("心跳探活连续 $consecutiveProbeFails 次无响应")
            }
            val backoff = currentBackoffMs(background, consecutiveProbeFails - 1, deepPowerSave)
            nextAllowedProbeAt = now + backoff
            return Action.MarkUnresponsive(consecutiveProbeFails, backoff)
        }
        // 2. 探活尚未超回包窗口，等待短暂时间检查结果
        if (probeSentAt > 0L && lastRxAt < probeSentAt) {
            val remain = (PROBE_ACK_WINDOW_MS - (now - probeSentAt)).coerceAtLeast(1_000L)
            return Action.Sleep(remain)
        }
        // 3. 超过空闲阈值且退避期已过 -> 发起探活
        val idle = now - lastRxAt
        val threshold = probeIdleThresholdMs(background, deepPowerSave)
        if (idle >= threshold && now >= nextAllowedProbeAt) {
            probeSentAt = now
            val nextBackoff = currentBackoffMs(background, consecutiveProbeFails, deepPowerSave)
            return Action.SendProbe(consecutiveProbeFails + 1, nextBackoff)
        }
        // 4. 睡眠时长与空闲阈值/退避截止时间严格联动（1.2），避免阈值已到却还要再多睡一整段检查间隔
        val checkInterval = checkIntervalMs(background, deepPowerSave)
        val waitForNext = if (nextAllowedProbeAt > now) {
            (nextAllowedProbeAt - now).coerceAtLeast(1_000L)
        } else if (lastRxAt > 0L && now >= lastRxAt) {
            val untilThreshold = (lastRxAt + threshold - now).coerceAtLeast(1_000L)
            minOf(checkInterval, untilThreshold)
        } else {
            checkInterval
        }
        return Action.Sleep(waitForNext)
    }
}
