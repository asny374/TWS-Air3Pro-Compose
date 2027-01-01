package com.asny374.twsair3pro.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReconnectPolicyTest {

    @Test
    fun profileTakesOverTheLastHourlySlotAlreadyReservedByAcl() {
        val now = 5_000_000L
        val mac = "AA:BB:CC:DD:EE:FF"
        val history = (1 until ReconnectBudgetEngine.MAX_PER_HOUR).map { now - it * 1_000L }
        val engine = ReconnectBudgetEngine(initialHistory = history)
        val first = engine.requestAclConnect(now, background = true, mac = mac)
        assertEquals(ReconnectBudgetEngine.Decision.Proceed(1, 0L), first)
        val profile = engine.requestAutoConnect(now + 500L, true, deviceOnlineInOs = true, mac = mac.lowercase())
        assertEquals(first, profile)
        assertEquals(1, engine.attempt)
        assertEquals(history.sorted() + now, engine.exportHistory(now + 500L))
        assertTrue(engine.requestAutoConnect(now + 950L, true, true, mac) is ReconnectBudgetEngine.Decision.Stop)
    }

    @Test
    fun aclReservationDoesNotSurviveTimeoutDisconnectOrDeviceChange() {
        val now = 5_000_000L
        val mac = "AA:BB:CC:DD:EE:FF"
        for (reason in listOf("timeout", "disconnect", "switch")) {
            val engine = ReconnectBudgetEngine()
            engine.requestAclConnect(now, false, mac)
            when (reason) {
                "timeout" -> engine.cancelAclSettle()
                "disconnect" -> engine.onAclDisconnect(now + 250L, false)
            }
            val target = if (reason == "switch") "11:22:33:44:55:66" else mac
            val fresh = engine.requestAutoConnect(now + 900L, true, true, target)
            assertEquals(ReconnectBudgetEngine.Decision.Proceed(2, 0L), fresh)
            assertEquals(listOf(now, now + 900L), engine.exportHistory(now + 900L))
        }
        val retry = ReconnectBudgetEngine(initialAttempt = 1)
        val delayed = retry.requestAclConnect(now, false, mac) as ReconnectBudgetEngine.Decision.Proceed
        assertTrue(delayed.delayMs > 0L)
        assertEquals(ReconnectBudgetEngine.Decision.Proceed(3, 0L), retry.requestAutoConnect(now + 500L, true, true, mac))
    }

    @Test
    fun foregroundProbeAndHeartbeatShareOneAckWindow() {
        val policy = HeartbeatBackoffPolicy()
        val now = 5_000_000L
        val lastRx = now - 120_000L
        assertTrue(policy.requestImmediateProbe(now))
        assertFalse(policy.requestImmediateProbe(now + 50L))
        assertEquals(HeartbeatBackoffPolicy.Action.Sleep(4_900L), policy.evaluate(now + 100L, lastRx, false))
        assertTrue(policy.evaluate(now + 5_000L, lastRx, false) is HeartbeatBackoffPolicy.Action.MarkUnresponsive)
        policy.onValidRx()
        assertTrue(policy.requestImmediateProbe(now + 30_000L))
    }

    @Test
    fun aclFlappingDoesNotDoubleChargeAndHitsExactlyFiveRealAttempts() {
        val engine = ReconnectBudgetEngine()
        var now = 1_000_000L

        // 1st clean ACL connect: immediate (0ms), attempt=1
        val d1 = engine.requestAclConnect(now, background = false)
        assertTrue(d1 is ReconnectBudgetEngine.Decision.Proceed)
        assertEquals(1, (d1 as ReconnectBudgetEngine.Decision.Proceed).attempt)
        assertEquals(0L, d1.delayMs)

        // Rapid ACL disconnect marks flap for backoff WITHOUT double-charging attempt
        now += 5_000L
        assertTrue(engine.onAclDisconnect(now, wasConnectingOrShortLive = true))
        assertEquals(1, engine.attempt)

        // Remaining 4 real ACL connects (attempts 2, 3, 4, 5) strictly back off: 15s -> 30s -> 60s -> 120s
        val delays = mutableListOf<Long>()
        var stops = 0
        for (k in 0 until 7) {
            now += 4_000L
            when (val dec = engine.requestAclConnect(now, background = false)) {
                is ReconnectBudgetEngine.Decision.Proceed -> delays.add(dec.delayMs)
                is ReconnectBudgetEngine.Decision.Stop -> {
                    stops++
                    assertTrue(dec.uiStatus.contains("重连次数用完"))
                }
            }
        }
        assertEquals(listOf(15_000L, 30_000L, 60_000L, 120_000L), delays)
        assertEquals(3, stops)
        assertTrue(engine.isBudgetExhausted())

        // After 10-minute cooldown, ACL path releases ONE probe attempt (no permanent Stop next day)
        now += ReconnectBudgetEngine.COOLDOWN_MS + 1_000L
        val afterCooldown = engine.requestAclConnect(now, background = false)
        assertTrue(afterCooldown is ReconnectBudgetEngine.Decision.Proceed)
        assertEquals(ReconnectBudgetEngine.MAX_ATTEMPTS, (afterCooldown as ReconnectBudgetEngine.Decision.Proceed).attempt)

        // Immediately afterwards it is exhausted again until next cooldown
        now += 2_000L
        assertTrue(engine.requestAclConnect(now, background = false) is ReconnectBudgetEngine.Decision.Stop)
    }

    @Test
    fun autoConnectLastRespectsBudgetAndPersistedHourlyRateLimit() {
        val now = 5_000_000L
        // Restore 20 timestamps from the last hour (simulating process kill + restart)
        val persistedHistory = (0 until ReconnectBudgetEngine.MAX_PER_HOUR).map { now - 10_000L - it * 1_000L }
        val engine = ReconnectBudgetEngine(initialAttempt = 0, initialExhaustedAt = 0L, initialHistory = persistedHistory)

        // Hourly rate limit survives process restart and blocks autoConnectLast
        val blocked = engine.requestAutoConnect(now, allowCooldownRelease = true)
        assertTrue(blocked is ReconnectBudgetEngine.Decision.Stop)
        assertTrue((blocked as ReconnectBudgetEngine.Decision.Stop).uiStatus.contains("频繁"))

        // Exhausted budget also blocks autoConnectLast within cooldown
        val exhausted = ReconnectBudgetEngine(
            initialAttempt = ReconnectBudgetEngine.MAX_ATTEMPTS,
            initialExhaustedAt = now - 60_000L
        )
        assertTrue(exhausted.requestAutoConnect(now, allowCooldownRelease = true) is ReconnectBudgetEngine.Decision.Stop)

        // Exported history prunes entries older than 1 hour
        val exported = engine.exportHistory(now + 3_700_000L)
        assertTrue(exported.isEmpty())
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

        val bgEngine = ReconnectBudgetEngine()
        val bg1 = bgEngine.requestScheduledReconnect(now, background = true) as ReconnectBudgetEngine.Decision.Proceed
        assertEquals(60_000L, bg1.delayMs)
    }

    @Test
    fun heartbeatBackoffStretchesOvernightAndHandlesProbeSendFailure() {
        val policy = HeartbeatBackoffPolicy()
        var now = 10_000_000L
        val lastRx = now

        val idleAction = policy.evaluate(now + 10_000L, lastRx, background = true)
        assertTrue(idleAction is HeartbeatBackoffPolicy.Action.Sleep)
        assertTrue((idleAction as HeartbeatBackoffPolicy.Action.Sleep).delayMs >= 60_000L)

        // Probe 1 at +180s -> no reply after 5s -> fail #1, backoff 60s
        now = lastRx + 180_000L
        assertTrue(policy.evaluate(now, lastRx, background = true) is HeartbeatBackoffPolicy.Action.SendProbe)
        now += HeartbeatBackoffPolicy.PROBE_ACK_WINDOW_MS
        val f1 = policy.evaluate(now, lastRx, background = true)
        assertTrue(f1 is HeartbeatBackoffPolicy.Action.MarkUnresponsive)
        assertEquals(60_000L, (f1 as HeartbeatBackoffPolicy.Action.MarkUnresponsive).nextBackoffMs)

        // Probe 2 send fails immediately -> fail #2, backoff 120s
        now += 60_000L
        assertTrue(policy.evaluate(now, lastRx, background = true) is HeartbeatBackoffPolicy.Action.SendProbe)
        val f2 = policy.onProbeSendFailed(now, background = true)
        assertTrue(f2 is HeartbeatBackoffPolicy.Action.MarkUnresponsive)
        assertEquals(120_000L, (f2 as HeartbeatBackoffPolicy.Action.MarkUnresponsive).nextBackoffMs)

        // Probe 3 send fails -> fail #3 -> DeclareDead
        now += 120_000L
        assertTrue(policy.evaluate(now, lastRx, background = true) is HeartbeatBackoffPolicy.Action.SendProbe)
        val dead = policy.onProbeSendFailed(now, background = true)
        assertTrue(dead is HeartbeatBackoffPolicy.Action.DeclareDead)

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
        // Switching to new targetMac takes precedence over old lastMac
        assertTrue(GaiaClient.shouldHandleAclDevice("11:22:33:44:55:66", "AA:BB:CC:DD:EE:FF", "11:22:33:44:55:66"))
        assertFalse(GaiaClient.shouldHandleAclDevice("11:22:33:44:55:66", "AA:BB:CC:DD:EE:FF", "AA:BB:CC:DD:EE:FF"))
    }

    @Test
    fun repeatedShortSuccessfulSessionsResetAttemptWithoutTriggering60sDelay() {
        val engine = ReconnectBudgetEngine()
        var now = 3_000_000L
        // 模拟日常 6 次短时听歌（每次连接成功稳定 15s 后收盒，间隔 2 分钟再开盖）
        for (i in 1..6) {
            val dec = engine.requestAclConnect(now, background = true)
            assertTrue(dec is ReconnectBudgetEngine.Decision.Proceed)
            assertEquals("第 $i 次正常开盖不应陷入 60s 退避", 0L, (dec as ReconnectBudgetEngine.Decision.Proceed).delayMs)
            // 稳定连接 15s 后衰减 1 次计数，随后 20s 正常收盒断开，间隔 2 分钟再开盖也不应误入 60s 退避
            now += 15_000L
            engine.onStableConnected(now, stableDurationMs = 15_000L)
            now += 5_000L
            engine.onAclDisconnect(now, wasConnectingOrShortLive = true)
            now += 120_000L
        }
        assertFalse(engine.isBudgetExhausted())
    }

    @Test
    fun rapid15sConnectDisconnectLoopAccumulatesAttemptAndTriggersBackoff() {
        val engine = ReconnectBudgetEngine()
        var now = 6_000_000L
        val delays = mutableListOf<Long>()
        var stopped = false

        // 模拟“连上 15 秒就断、立刻重连”的抖动循环：attempt 应逐步累积并触发递增退避，直至耗尽 Stop
        for (i in 1..6) {
            when (val dec = engine.requestAclConnect(now, background = false)) {
                is ReconnectBudgetEngine.Decision.Proceed -> {
                    delays.add(dec.delayMs)
                    now += 15_000L
                    engine.onStableConnected(now, stableDurationMs = 15_000L)
                    now += 1_000L
                    engine.onAclDisconnect(now, wasConnectingOrShortLive = true)
                    now += 1_000L
                }
                is ReconnectBudgetEngine.Decision.Stop -> {
                    stopped = true
                }
            }
        }
        assertEquals(listOf(0L, 15_000L, 30_000L, 60_000L, 120_000L), delays)
        assertTrue(stopped)
        assertTrue(engine.isBudgetExhausted())
    }

    @Test
    fun shortStabilityDecaysByOneWhileFiveMinutesResetsCompletelyAndManualResetIgnoresHourlyCap() {
        val now = 8_000_000L
        val engine = ReconnectBudgetEngine(initialAttempt = 4)

        // 稳定 15s 只把 attempt 减 1（4 -> 3），不直接清零
        engine.onStableConnected(now, stableDurationMs = 15_000L)
        assertEquals(3, engine.attempt)

        // 稳定满 5 分钟后完全清零（3 -> 0），即使马上断开也不回收
        engine.onStableConnected(now + 300_000L, stableDurationMs = ReconnectBudgetEngine.FULL_STABLE_RESET_MS)
        assertEquals(0, engine.attempt)
        engine.onAclDisconnect(now + 301_000L, wasConnectingOrShortLive = false)
        assertEquals(0, engine.attempt)

        // 1 小时 20 次频控仍拦截自动连接，手动 reset(byUser = true) 不受影响
        val fullHistory = (0 until ReconnectBudgetEngine.MAX_PER_HOUR).map { now - 5_000L - it * 1_000L }
        val capped = ReconnectBudgetEngine(initialAttempt = 5, initialExhaustedAt = now - 60_000L, initialHistory = fullHistory)
        assertTrue(capped.requestAutoConnect(now, allowCooldownRelease = true) is ReconnectBudgetEngine.Decision.Stop)
        assertTrue(capped.reset(now, byUser = true))
        assertEquals(0, capped.attempt)
    }

    @Test
    fun fastFirstRetryAndOnlineCooldownProbeRespectBudgetAndHourlyCap() {
        val engine = ReconnectBudgetEngine()
        val now = 4_000_000L
        // 刚开盖 ACL 在线且首连失败 -> 2s 快速补连而非 60s
        val fast = engine.requestScheduledReconnect(now, background = true, fastFirstRetry = true)
        assertTrue(fast is ReconnectBudgetEngine.Decision.Proceed)
        assertEquals(2_000L, (fast as ReconnectBudgetEngine.Decision.Proceed).delayMs)

        // 1.1 验收 A：attempt=5、在线、冷却未满 -> Stop，不得清零 attempt
        val exhaustedNotCooled = ReconnectBudgetEngine(
            initialAttempt = ReconnectBudgetEngine.MAX_ATTEMPTS,
            initialExhaustedAt = now - 30_000L
        )
        assertTrue(
            exhaustedNotCooled.requestAutoConnect(now, allowCooldownRelease = true, deviceOnlineInOs = true)
                is ReconnectBudgetEngine.Decision.Stop
        )
        assertEquals(ReconnectBudgetEngine.MAX_ATTEMPTS, exhaustedNotCooled.attempt)

        // 1.1 验收 B：attempt=5、在线、冷却满后连续申请 10 次 -> 最多放行 1 次试探，其余全部 Stop，attempt 不回落清零
        val afterCooldown = now + ReconnectBudgetEngine.COOLDOWN_MS + 1_000L
        var proceeds = 0
        var stops = 0
        for (k in 0 until 10) {
            val dec = exhaustedNotCooled.requestAutoConnect(
                afterCooldown + k * 1_000L,
                allowCooldownRelease = true,
                deviceOnlineInOs = true
            )
            when (dec) {
                is ReconnectBudgetEngine.Decision.Proceed -> proceeds++
                is ReconnectBudgetEngine.Decision.Stop -> stops++
            }
            assertEquals(ReconnectBudgetEngine.MAX_ATTEMPTS, exhaustedNotCooled.attempt)
        }
        assertEquals(1, proceeds)
        assertEquals(9, stops)

        // 1.1 验收 C：1 小时 20 次上限已满时，即使系统在线且冷却已满也必须拦截
        val rateLimited = ReconnectBudgetEngine(
            initialAttempt = ReconnectBudgetEngine.MAX_ATTEMPTS,
            initialExhaustedAt = now - ReconnectBudgetEngine.COOLDOWN_MS - 1_000L,
            initialHistory = (0 until ReconnectBudgetEngine.MAX_PER_HOUR).map { now - 5_000L - it * 1_000L }
        )
        assertTrue(
            rateLimited.requestAutoConnect(now, allowCooldownRelease = true, deviceOnlineInOs = true)
                is ReconnectBudgetEngine.Decision.Stop
        )
    }
}
