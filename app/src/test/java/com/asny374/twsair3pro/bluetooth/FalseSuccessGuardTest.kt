package com.asny374.twsair3pro.bluetooth

import com.asny374.twsair3pro.data.ExportValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 失败路径、操作身份竞态与多指令刷新验收测试（条目 5-8）：
 * - usable 必须校验 linkAlive，isRxFresh 防止后台长探活窗口装活；
 * - OpIdentityRegistry 防止旧 op 迟到的失败回调误杀同 key 新重试；
 * - RefreshTracker 拒绝自发通知冒充确认，且必须全部必需子项响应才算成功；
 * - ExportValidator 拒绝空/null/超限输入。
 */
class FalseSuccessGuardTest {

    @Test
    fun rxFreshnessRequiresLiveLinkAndValidTimestamp() {
        val now = 1_000_000L
        val aliveFresh = GaiaState(connected = true, handshakeOk = true, linkAlive = true, lastRxAt = now - 10_000L)
        assertTrue(aliveFresh.usable)
        assertTrue(aliveFresh.isRxFresh(now))

        assertFalse(aliveFresh.copy(lastRxAt = 0L).isRxFresh(now))
        assertFalse(aliveFresh.copy(lastRxAt = now + 1L).isRxFresh(now))

        val zombie = GaiaState(connected = true, handshakeOk = true, linkAlive = false, lastRxAt = now - 1_000L)
        assertFalse(zombie.usable)
        assertFalse(zombie.isRxFresh(now))
        assertFalse(zombie.isRxFresh(now, background = true))

        val preHandshake = GaiaState(connected = true, handshakeOk = false, linkAlive = true, lastRxAt = now)
        assertFalse(preHandshake.usable)
        assertFalse(preHandshake.isRxFresh(now))
    }

    @Test
    fun rxFreshnessTracksTheHeartbeatScheduleAndExpiresWithoutMoreFrames() {
        val rx = 1_000_000L
        val st = GaiaState(connected = true, handshakeOk = true, linkAlive = true, lastRxAt = rx)
        assertEquals(1L, st.rxFreshForMs(rx + 65_000L))
        assertFalse(st.isRxFresh(rx + 65_001L))
        assertTrue(st.isRxFresh(rx + 120_000L, background = true))
        assertTrue(st.isRxFresh(rx + 180_000L, background = true))
        assertEquals(1L, st.rxFreshForMs(rx + 245_000L, background = true))
        assertFalse(st.isRxFresh(rx + 245_001L, background = true))
    }

    @Test
    fun foregroundProbePreservesBackgroundDataOnlyUntilItsReplyDeadline() {
        val now = 1_000_000L
        val st = GaiaState(connected = true, handshakeOk = true, linkAlive = true,
            lastRxAt = now - 120_000L, lastProbeAt = now)
        val ack = HeartbeatBackoffPolicy.PROBE_ACK_WINDOW_MS
        assertEquals(ack, st.rxFreshForMs(now))
        assertFalse(st.isRxFresh(now + ack))
        assertFalse(st.isRxFresh(now + ack, background = true))
        assertTrue(st.copy(lastRxAt = now + 200L).isRxFresh(now + ack))
        assertFalse(st.copy(lastRxAt = now - 300_000L).isRxFresh(now))
        assertFalse(st.copy(linkAlive = false).isRxFresh(now))
    }

    @Test
    fun opIdentityRegistryPreventsStaleFailOpFromKillingNewRetry() {
        val reg = OpIdentityRegistry<String>()
        val id1 = reg.register("noise", "op1-anc-balanced")
        // Op 1 gets replaced/retried by Op 2 on the same key
        assertNotNull(reg.removeIfMatches("noise", id1))
        val id2 = reg.register("noise", "op2-anc-trans")

        // Late failure callback from Op 1 tries to fail "noise" -> MUST be ignored!
        assertNull(reg.removeIfMatches("noise", id1))
        assertTrue(reg.contains("noise"))
        assertEquals("op2-anc-trans", reg.get("noise")?.second)

        // Matching id2 succeeds cleanly
        assertEquals("op2-anc-trans", reg.removeIfMatches("noise", id2))
        assertFalse(reg.contains("noise"))
    }

    @Test
    fun refreshTrackerRequiresAllCommandsAndRejectsSpontaneousNotifications() {
        val t0 = 500_000L
        val tracker = RefreshTracker(requiredTokens = setOf(514, 5615, 5616), startedAt = t0)

        // Spontaneous notification (isResp = false) MUST NOT count as refresh confirmation
        assertFalse(tracker.onResponse(cmd = 514, subCmd = -1, isResp = false, status = 0, receivedAt = t0 + 50))
        // Pre-request stale response MUST NOT count
        assertFalse(tracker.onResponse(cmd = 514, subCmd = -1, isResp = true, status = 0, receivedAt = t0 - 10))
        // Error response (status != 0) MUST NOT count
        assertFalse(tracker.onResponse(cmd = 514, subCmd = -1, isResp = true, status = 5, receivedAt = t0 + 60))

        // Only 1 of 3 responds -> still incomplete (must NOT declare full success!)
        assertFalse(tracker.onResponse(cmd = 514, subCmd = -1, isResp = true, status = 0, receivedAt = t0 + 100))
        assertFalse(tracker.isComplete())
        val mid = tracker.evaluateTimeout()
        assertTrue(mid is RefreshTracker.Outcome.Incomplete)
        assertEquals(setOf(5615, 5616), (mid as RefreshTracker.Outcome.Incomplete).missing)

        // 561 subCmd=5 responds -> still waiting for subCmd=6
        assertFalse(tracker.onResponse(cmd = 561, subCmd = 5, isResp = true, status = 0, receivedAt = t0 + 150))
        assertFalse(tracker.isComplete())

        // 561 subCmd=6 responds -> all 3 confirmed -> Complete!
        assertTrue(tracker.onResponse(cmd = 561, subCmd = 6, isResp = true, status = 0, receivedAt = t0 + 200))
        assertTrue(tracker.evaluateTimeout() is RefreshTracker.Outcome.Complete)
    }

    @Test
    fun exportValidatorFailsOnEmptyNullAndBinderOverflow() {
        assertTrue(ExportValidator.validateForClipboard(null) is ExportValidator.CheckResult.Fail)
        assertTrue(ExportValidator.validateForClipboard("   ") is ExportValidator.CheckResult.Fail)
        assertTrue(ExportValidator.validateForShare("") is ExportValidator.CheckResult.Fail)
        assertTrue(ExportValidator.validateForFile("") is ExportValidator.CheckResult.Fail)

        val hugeClip = "A".repeat(ExportValidator.MAX_CLIPBOARD_BYTES + 10)
        val clipRes = ExportValidator.validateForClipboard(hugeClip)
        assertTrue(clipRes is ExportValidator.CheckResult.Fail)
        assertTrue((clipRes as ExportValidator.CheckResult.Fail).message.contains("复制失败"))

        val hugeShare = "B".repeat(ExportValidator.MAX_SHARE_CHARS + 1)
        val shareRes = ExportValidator.validateForShare(hugeShare)
        assertTrue(shareRes is ExportValidator.CheckResult.Fail)
        assertTrue((shareRes as ExportValidator.CheckResult.Fail).message.contains("分享失败"))

        assertTrue(ExportValidator.validateForClipboard("ok-log") is ExportValidator.CheckResult.Ok)
        assertTrue(ExportValidator.validateForShare("ok-share") is ExportValidator.CheckResult.Ok)
        assertTrue(ExportValidator.validateForFile("ok-file") is ExportValidator.CheckResult.Ok)
    }
}
