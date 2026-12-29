package com.asny374.twsair3pro.bluetooth

import java.util.ArrayDeque

/**
 * 纯函数 / 可单测的重连预算与退避状态机（条目 1、3）。
 * - ACL 频繁通断与自动重连共享同一套次数上限、1小时频控与递增退避；
 * - 预算耗尽后直接停下，不再无限排期 RFCOMM 重连，等待用户手动操作或长冷却后显式恢复。
 */
internal class ReconnectBudgetEngine(
    initialAttempt: Int = 0,
    initialExhaustedAt: Long = 0L
) {
    companion object {
        const val MAX_ATTEMPTS = 5
        const val MAX_PER_HOUR = 20
        const val COOLDOWN_MS = 10 * 60_000L
        const val RESET_MIN_GAP_MS = 10 * 60_000L
        const val FLAP_WINDOW_MS = 30_000L
        const val BG_MIN_DELAY_MS = 60_000L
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

    private val history = ArrayDeque<Long>()

    private fun pruneHistory(now: Long) {
        while (history.isNotEmpty() && now - history.peekFirst()!! > 3_600_000L) {
            history.pollFirst()
        }
    }

    fun isRateLimitReached(now: Long): Boolean {
        pruneHistory(now)
        return history.size >= MAX_PER_HOUR
    }

    fun isBudgetExhausted(): Boolean = attempt >= MAX_ATTEMPTS

    /**
     * ACL 断开事件也要计入抖动预算：若在短时间内反复断开（如盒盖松动或信号边缘），
     * 消耗一次预算并记录断开时间戳，防止 ACL 抖动绕过退避机制。
     */
    fun onAclDisconnect(now: Long, wasConnectingOrShortLive: Boolean): Boolean {
        val rapidFlap = wasConnectingOrShortLive ||
            (lastAclDisconnectAt > 0L && now - lastAclDisconnectAt < FLAP_WINDOW_MS) ||
            (lastAttemptAt > 0L && now - lastAttemptAt < FLAP_WINDOW_MS)
        lastAclDisconnectAt = now
        if (rapidFlap && attempt < MAX_ATTEMPTS) {
            attempt++
            if (attempt >= MAX_ATTEMPTS && exhaustedAt == 0L) {
                exhaustedAt = now
            }
            return true
        }
        return false
    }

    /**
     * 申请一次 ACL 触发的自动重连：
     * - 预算耗尽或 1 小时频控超限时直接 Stop，绝不无限循环排期；
     * - 首次干净连接可立即发起（0ms），存在历史失败或 ACL 抖动时按 5s->15s->30s->60s->120s 递增退避。
     */
    fun requestAclConnect(now: Long, background: Boolean): Decision {
        if (attempt >= MAX_ATTEMPTS) {
            if (exhaustedAt == 0L) exhaustedAt = now
            return Decision.Stop(
                reason = "ACL 重连预算耗尽（$attempt/$MAX_ATTEMPTS），停止自动重连",
                uiStatus = "重连次数用完，请点连接重试"
            )
        }
        if (isRateLimitReached(now)) {
            if (exhaustedAt == 0L) exhaustedAt = now
            return Decision.Stop(
                reason = "1小时重连次数达上限（$MAX_PER_HOUR 次），暂停自动重连",
                uiStatus = "重连太频繁，已暂停自动重连"
            )
        }
        val hadRecentFlap = attempt > 0 ||
            (lastAclDisconnectAt > 0L && now - lastAclDisconnectAt < FLAP_WINDOW_MS) ||
            (lastAttemptAt > 0L && now - lastAttemptAt < FLAP_WINDOW_MS)
        attempt++
        if (attempt >= MAX_ATTEMPTS) exhaustedAt = now
        history.addLast(now)
        lastAttemptAt = now
        val baseDelay = if (!hadRecentFlap && attempt == 1) 0L else BACKOFF_MS[(attempt - 1).coerceIn(0, BACKOFF_MS.lastIndex)]
        val delayMs = if (background && baseDelay > 0L) maxOf(baseDelay, BG_MIN_DELAY_MS) else baseDelay
        return Decision.Proceed(attempt = attempt, delayMs = delayMs)
    }

    /**
     * 申请一次断连后的定时自动重连（递增退避，预算耗尽直接 Stop）。
     */
    fun requestScheduledReconnect(now: Long, background: Boolean): Decision {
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
        attempt++
        if (attempt >= MAX_ATTEMPTS) exhaustedAt = now
        history.addLast(now)
        lastAttemptAt = now
        val baseDelay = BACKOFF_MS[(attempt - 1).coerceIn(0, BACKOFF_MS.lastIndex)]
        val delayMs = if (background) maxOf(baseDelay, BG_MIN_DELAY_MS) else baseDelay
        return Decision.Proceed(attempt = attempt, delayMs = delayMs)
    }

    /** 回到前台且超过长冷却期时，仅放行一次试探（不会无限重置）。 */
    fun tryReleaseOneAfterCooldown(now: Long): Boolean {
        if (attempt < MAX_ATTEMPTS) return true
        if (exhaustedAt > 0L && now - exhaustedAt < COOLDOWN_MS) return false
        attempt = MAX_ATTEMPTS - 1
        return true
    }

    fun reset(now: Long, byUser: Boolean): Boolean {
        if (!byUser && attempt > 0 && lastBudgetResetAt > 0L && now - lastBudgetResetAt < RESET_MIN_GAP_MS) {
            return false
        }
        attempt = 0
        exhaustedAt = 0L
        lastBudgetResetAt = now
        lastAclDisconnectAt = 0L
        return true
    }
}

/**
 * 纯函数 / 可单测的心跳退避策略（条目 2）。
 * - 杜绝 5 秒高频唤醒；
 * - 探活失败逐次拉长退避间隔（前台 30s -> 60s -> 120s，后台 60s -> 120s -> 240s），连续失败 3 次判死。
 */
internal class HeartbeatBackoffPolicy {
    companion object {
        const val MAX_PROBE_FAILS = 3
        const val PROBE_ACK_WINDOW_MS = 5_000L
        val FG_PROBE_BACKOFF_MS = longArrayOf(30_000L, 60_000L, 120_000L)
        val BG_PROBE_BACKOFF_MS = longArrayOf(60_000L, 120_000L, 240_000L)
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

    fun checkIntervalMs(background: Boolean): Long =
        if (background) 60_000L else 15_000L

    fun probeIdleThresholdMs(background: Boolean): Long =
        if (background) 180_000L else 45_000L

    fun currentBackoffMs(background: Boolean, failCount: Int = consecutiveProbeFails): Long {
        val table = if (background) BG_PROBE_BACKOFF_MS else FG_PROBE_BACKOFF_MS
        val idx = failCount.coerceIn(0, table.lastIndex)
        return table[idx]
    }

    fun evaluate(now: Long, lastRxAt: Long, background: Boolean): Action {
        // 1. 刚发过探活且已超过 5s 回包窗口仍未收到任何有效帧 -> 探活失败并进入递增退避
        if (probeSentAt > 0L && lastRxAt < probeSentAt && now - probeSentAt >= PROBE_ACK_WINDOW_MS) {
            consecutiveProbeFails++
            probeSentAt = 0L
            if (consecutiveProbeFails >= MAX_PROBE_FAILS) {
                return Action.DeclareDead("心跳探活连续 $consecutiveProbeFails 次无响应")
            }
            val backoff = currentBackoffMs(background, consecutiveProbeFails - 1)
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
        val threshold = probeIdleThresholdMs(background)
        if (idle >= threshold && now >= nextAllowedProbeAt) {
            probeSentAt = now
            val nextBackoff = currentBackoffMs(background, consecutiveProbeFails)
            return Action.SendProbe(consecutiveProbeFails + 1, nextBackoff)
        }
        // 4. 计算下一次唤醒时间（不低于基础检查间隔，且至少 15s，杜绝 5s 硬唤醒）
        val waitForNext = if (nextAllowedProbeAt > now) {
            maxOf(checkIntervalMs(background), nextAllowedProbeAt - now)
        } else {
            checkIntervalMs(background)
        }
        return Action.Sleep(waitForNext)
    }
}
