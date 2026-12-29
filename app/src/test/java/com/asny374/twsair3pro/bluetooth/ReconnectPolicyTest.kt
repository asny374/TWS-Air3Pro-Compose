package com.asny374.twsair3pro.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReconnectPolicyTest {

    @Test
    fun aclFlappingHitsBudgetCapWithIncreasingBackoffAndStops() {
        val engine = ReconnectBudgetEngine()
        var now = 1_000_000L

        // 1st clean ACL connect: immediate (0ms)
        val d1 = engine.requestAclConnect(now, background = false)
        assertTrue(d1 is ReconnectBudgetEngine.Decision.Proceed)
        assertEquals(1, (d1 as ReconnectBudgetEngine.Decision.Proceed).attempt)
        assertEquals(0L, d1.delayMs)

        // Rapid ACL disconnect after 5s consumes flap budget -> attempt becomes 2
        now += 5_000L
        assertTrue(engine.onAclDisconnect(now, wasConnectingOrShortLive = true))
        assertEquals(2, engine.attempt)

        // Subsequent ACL connects must strictly back off and stop at MAX_ATTEMPTS
        val delays = mutableListOf<Long>()
        for (k in 0 until 8) {
            now += 4_000L
            when (val dec = engine.requestAclConnect(now, background = false)) {
                is ReconnectBudgetEngine.Decision.Proceed -> delays.add(dec.delayMs)
                is ReconnectBudgetEngine.Decision.Stop -> {
                    assertTrue(dec.uiStatus.contains("重连次数用完"))
                }
            }
        }
        // Only 3 more proceeds (attempts 3, 4, 5), then hard stop
        assertEquals(listOf(30_000L, 60_000L, 120_000L), delays)
        assertTrue(engine.isBudgetExhausted())

        // Additional ACL flapping after exhaustion MUST stay stopped
        now += 3_000L
        val after = engine.requestAclConnect(now, background = false)
        assertTrue(after is ReconnectBudgetEngine.Decision.Stop)
    }

    @Test
    fun scheduledReconnectRespectsBackgroundFloorAndStopsAtCap() {
        val engine = ReconnectBudgetEngine()
        var now = 2_000_000L
        val fgDelays = mutableListOf<Long>()
        for (i in 0 until 7) {
            now += 10_000L
            when (val dec = engine.requestScheduledReconnect(now, background = false)) {
                is ReconnectBudgetEngine.Decision.Proceed -> fgDelays.add(dec.delayMs)
                is ReconnectBudgetEngine.Decision.Stop -> assertTrue(dec.reason.contains("预算耗尽"))
            }
        }
        assertEquals(listOf(5_000L, 15_000L, 30_000L, 60_000L, 120_000L), fgDelays)

        // Background floor enforces >= 60s
        val bgEngine = ReconnectBudgetEngine()
        val bg1 = bgEngine.requestScheduledReconnect(now, background = true) as ReconnectBudgetEngine.Decision.Proceed
        assertEquals(60_000L, bg1.delayMs)
    }

    @Test
    fun heartbeatBackoffStretchesOvernightAndDeclaresDeadAfterThreeFails() {
        val policy = HeartbeatBackoffPolicy()
        var now = 10_000_000L
        val lastRx = now

        // Background sleep interval must never be 5s
        val idleAction = policy.evaluate(now + 10_000L, lastRx, background = true)
        assertTrue(idleAction is HeartbeatBackoffPolicy.Action.Sleep)
        assertTrue((idleAction as HeartbeatBackoffPolicy.Action.Sleep).delayMs >= 60_000L)

        // Probe 1 at +180s
        now = lastRx + 180_000L
        val p1 = policy.evaluate(now, lastRx, background = true)
        assertTrue(p1 is HeartbeatBackoffPolicy.Action.SendProbe)
        // No reply after 5s -> fail #1, backoff 60s
        now += HeartbeatBackoffPolicy.PROBE_ACK_WINDOW_MS
        val f1 = policy.evaluate(now, lastRx, background = true)
        assertTrue(f1 is HeartbeatBackoffPolicy.Action.MarkUnresponsive)
        assertEquals(60_000L, (f1 as HeartbeatBackoffPolicy.Action.MarkUnresponsive).nextBackoffMs)

        // Probe 2 after 60s backoff
        now += 60_000L
        val p2 = policy.evaluate(now, lastRx, background = true)
        assertTrue(p2 is HeartbeatBackoffPolicy.Action.SendProbe)
        // No reply after 5s -> fail #2, backoff stretches to 120s
        now += HeartbeatBackoffPolicy.PROBE_ACK_WINDOW_MS
        val f2 = policy.evaluate(now, lastRx, background = true)
        assertTrue(f2 is HeartbeatBackoffPolicy.Action.MarkUnresponsive)
        assertEquals(120_000L, (f2 as HeartbeatBackoffPolicy.Action.MarkUnresponsive).nextBackoffMs)

        // Probe 3 after 120s backoff -> fail #3 -> DeclareDead
        now += 120_000L
        val p3 = policy.evaluate(now, lastRx, background = true)
        assertTrue(p3 is HeartbeatBackoffPolicy.Action.SendProbe)
        now += HeartbeatBackoffPolicy.PROBE_ACK_WINDOW_MS
        val dead = policy.evaluate(now, lastRx, background = true)
        assertTrue(dead is HeartbeatBackoffPolicy.Action.DeclareDead)

        // Valid RX resets consecutive fails
        policy.onValidRx()
        assertEquals(0, policy.consecutiveProbeFails)
    }

    @Test
    fun aclDeviceFilterRejectsUnrelatedBluetoothDevices() {
        assertFalse(GaiaClient.shouldHandleAclDevice("AA:BB:CC:DD:EE:FF", "", "11:22:33:44:55:66"))
        assertFalse(GaiaClient.shouldHandleAclDevice("", "AA:BB:CC:DD:EE:FF", "11:22:33:44:55:66"))
        assertFalse(GaiaClient.shouldHandleAclDevice("", "", "AA:BB:CC:DD:EE:FF"))
        assertFalse(GaiaClient.shouldHandleAclDevice("AA:BB:CC:DD:EE:FF", "", null))
        assertTrue(GaiaClient.shouldHandleAclDevice("", "AA:BB:CC:DD:EE:FF", "aa:bb:cc:dd:ee:ff"))
    }
}
