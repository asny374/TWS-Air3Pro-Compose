package com.asny374.twsair3pro.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundPowerPolicyTest {

    @Test
    fun brightScreenWithWidgetUsesEventDriven120sFloor() {
        val dec = BackgroundPowerPolicy.evaluate(
            BackgroundPowerPolicy.Input(
                connected = true,
                usable = true,
                appForeground = false,
                screenOn = true,
                hasWidgets = true,
                autoPowerSave = true,
                systemPowerSave = false,
                earbudStandby = false
            )
        )
        assertEquals(BackgroundPowerPolicy.PowerMode.WIDGET_RESPONSIVE, dec.mode)
        assertTrue(dec.widgetSyncIntervalMs >= 120_000L)
        assertEquals(BackgroundPowerPolicy.WIDGET_SYNC_NORMAL_MS, dec.widgetSyncIntervalMs)
        assertFalse(dec.heartbeatDeepSleep)
        assertTrue(dec.allowBatPoll)

        // 3.2：事件驱动优先，60s 内已有实时收包时免发冗余蓝牙包
        val now = 5_000_000L
        assertFalse(BackgroundPowerPolicy.shouldPollHardwareOnTick(now, usable = true, lastRxAt = now - 30_000L))
        assertTrue(BackgroundPowerPolicy.shouldPollHardwareOnTick(now, usable = true, lastRxAt = now - 60_000L))
    }

    @Test
    fun screenOffWithAutoPowerSaveSuspendsWidgetTimerAndDeepSleepsHeartbeat() {
        val dec = BackgroundPowerPolicy.evaluate(
            BackgroundPowerPolicy.Input(
                connected = true,
                usable = true,
                appForeground = false,
                screenOn = false,
                hasWidgets = true,
                autoPowerSave = true,
                systemPowerSave = false,
                earbudStandby = false
            )
        )
        assertEquals(BackgroundPowerPolicy.PowerMode.POWER_SAVE_SCREEN_OFF, dec.mode)
        assertEquals(0L, dec.widgetSyncIntervalMs)
        assertTrue(dec.heartbeatDeepSleep)
        assertFalse(dec.allowBatPoll)
    }

    @Test
    fun earbudStandbyOrSystemPowerSaveThrottlesBackgroundSync() {
        val brightStandby = BackgroundPowerPolicy.evaluate(
            BackgroundPowerPolicy.Input(
                connected = true,
                usable = true,
                appForeground = false,
                screenOn = true,
                hasWidgets = true,
                autoPowerSave = true,
                systemPowerSave = false,
                earbudStandby = true
            )
        )
        assertEquals(BackgroundPowerPolicy.PowerMode.POWER_SAVE_DEEP, brightStandby.mode)
        assertEquals(BackgroundPowerPolicy.WIDGET_SYNC_DEEP_BRIGHT_MS, brightStandby.widgetSyncIntervalMs)
        assertTrue(brightStandby.heartbeatDeepSleep)
        assertFalse(brightStandby.allowBatPoll)

        val screenOffSysSaver = BackgroundPowerPolicy.evaluate(
            BackgroundPowerPolicy.Input(
                connected = true,
                usable = true,
                appForeground = false,
                screenOn = false,
                hasWidgets = true,
                autoPowerSave = true,
                systemPowerSave = true,
                earbudStandby = false
            )
        )
        assertEquals(BackgroundPowerPolicy.PowerMode.POWER_SAVE_DEEP, screenOffSysSaver.mode)
        assertEquals(0L, screenOffSysSaver.widgetSyncIntervalMs)
        assertTrue(screenOffSysSaver.heartbeatDeepSleep)
        assertFalse(screenOffSysSaver.allowBatPoll)
    }

    @Test
    fun disablingAutoPowerSaveRespects60sFloor() {
        val bright = BackgroundPowerPolicy.evaluate(
            BackgroundPowerPolicy.Input(
                connected = true,
                usable = true,
                appForeground = false,
                screenOn = true,
                hasWidgets = true,
                autoPowerSave = false,
                systemPowerSave = true,
                earbudStandby = true
            )
        )
        assertTrue(bright.widgetSyncIntervalMs >= 60_000L)
        assertEquals(BackgroundPowerPolicy.WIDGET_SYNC_FAST_NO_SAVER_MS, bright.widgetSyncIntervalMs)
        assertFalse(bright.heartbeatDeepSleep)
        assertTrue(bright.allowBatPoll)
    }

    @Test
    fun disconnectedStateStopsAllPeriodicTimers() {
        val dec = BackgroundPowerPolicy.evaluate(
            BackgroundPowerPolicy.Input(
                connected = false,
                usable = false,
                appForeground = false,
                screenOn = true,
                hasWidgets = true,
                autoPowerSave = true,
                systemPowerSave = false,
                earbudStandby = false
            )
        )
        assertEquals(BackgroundPowerPolicy.PowerMode.IDLE_DISCONNECTED, dec.mode)
        assertEquals(0L, dec.widgetSyncIntervalMs)
        assertFalse(dec.allowBatPoll)
    }

    @Test
    fun wakeSyncTriggersImmediatelyWhenDataIsStaleOrAncUnconfirmed() {
        val now = 2_000_000L
        assertFalse(BackgroundPowerPolicy.shouldImmediateSyncOnWake(now, usable = false, lastRxAt = 0L, ancConfirmedAt = 0L))
        assertTrue(BackgroundPowerPolicy.shouldImmediateSyncOnWake(now, usable = true, lastRxAt = now - 1_000L, ancConfirmedAt = 0L))
        assertFalse(BackgroundPowerPolicy.shouldImmediateSyncOnWake(now, usable = true, lastRxAt = now - 2_000L, ancConfirmedAt = now - 2_000L))
        assertTrue(BackgroundPowerPolicy.shouldImmediateSyncOnWake(now, usable = true, lastRxAt = now - 5_000L, ancConfirmedAt = now - 5_000L))
    }

    @Test
    fun deepPowerSaveHeartbeatDeclaresDeadWithin6MinutesAndDegradesStale() {
        val policy = HeartbeatBackoffPolicy()
        val rx = 10_000_000L
        assertEquals(180_000L, HeartbeatBackoffPolicy.probeIdleThresholdMs(background = true, deepPowerSave = true))
        assertTrue(HeartbeatBackoffPolicy.rxFreshWindowMs(background = true, deepPowerSave = true) <= 300_000L)

        // 模拟深度省电档从 lastRx 开始无任何收包，全程推进至 DeclareDead（无额外整段检查延迟）
        var now = rx
        var deadAt = -1L
        var steps = 0
        while (steps < 30 && deadAt < 0L) {
            steps++
            when (val act = policy.evaluate(now, rx, background = true, deepPowerSave = true)) {
                is HeartbeatBackoffPolicy.Action.Sleep -> now += act.delayMs
                is HeartbeatBackoffPolicy.Action.SendProbe -> now += HeartbeatBackoffPolicy.PROBE_ACK_WINDOW_MS
                is HeartbeatBackoffPolicy.Action.MarkUnresponsive -> now += act.nextBackoffMs
                is HeartbeatBackoffPolicy.Action.DeclareDead -> deadAt = now
            }
        }
        assertTrue("深度省电判死总时长应 ≤ 360s，实际 ${(deadAt - rx) / 1000}s", deadAt in (rx + 1)..(rx + 360_000L))

        // 1.2：正常收包时不误判 stale，超过深度新鲜度窗口（≤300s）必降级为 stale
        val st = GaiaState(connected = true, handshakeOk = true, linkAlive = true, lastRxAt = rx)
        assertTrue(st.isRxFresh(rx + 170_000L, background = true, deepPowerSave = true))
        assertFalse(st.isRxFresh(rx + 300_001L, background = true, deepPowerSave = true))

        // 恢复收包后立即回正
        policy.onValidRx()
        assertEquals(0, policy.consecutiveProbeFails)
        assertTrue(st.copy(lastRxAt = rx + 305_000L).isRxFresh(rx + 306_000L, background = true, deepPowerSave = true))
    }

    @Test
    fun sixtySecondTierReschedulesRemainingDeadlineInsteadOfSlippingTo120s() {
        val interval = BackgroundPowerPolicy.WIDGET_SYNC_FAST_NO_SAVER_MS // 60_000L
        val t0 = 10_000_000L
        val replyAt = t0 + 200L // t=0.2s 收到耳机回包

        // t=60s 触发：距上次收包仅 59.8s -> 跳过发包，但按到期时间仅等待剩余 ~250ms 补查，绝不拖到 t=120s
        val tick60 = t0 + 60_000L
        assertFalse(BackgroundPowerPolicy.shouldPollHardwareOnTick(tick60, usable = true, lastRxAt = replyAt, intervalMs = interval))
        val makeupDelay = BackgroundPowerPolicy.nextWidgetSyncDelayMs(now = tick60, lastAnchorAt = replyAt, intervalMs = interval)
        assertTrue("补查延迟应远小于 60s，实际 ${makeupDelay}ms", makeupDelay in 200L..1_000L)

        // 补查触发时刻（约 t=60.25s）：必须执行查询
        val makeupAt = tick60 + makeupDelay
        assertTrue(BackgroundPowerPolicy.shouldPollHardwareOnTick(makeupAt, usable = true, lastRxAt = replyAt, intervalMs = interval))
        assertTrue(makeupAt < t0 + 62_000L)
    }

    @Test
    fun sixtySecondTierSkipsFreshRealtimeFrameAndPollsAt110s() {
        val interval = BackgroundPowerPolicy.WIDGET_SYNC_FAST_NO_SAVER_MS // 60_000L
        val t0 = 10_000_000L
        val realtimeFrameAt = t0 + 50_000L // t=50s 刚收到实时帧

        // t=60s 触发：10s 前刚收过帧 -> 不发冗余包，下一次按到期时间排在 t=110s
        val tick60 = t0 + 60_000L
        assertFalse(BackgroundPowerPolicy.shouldPollHardwareOnTick(tick60, usable = true, lastRxAt = realtimeFrameAt, intervalMs = interval))
        val nextDelay = BackgroundPowerPolicy.nextWidgetSyncDelayMs(now = tick60, lastAnchorAt = realtimeFrameAt, intervalMs = interval)
        assertEquals(50_000L, nextDelay)

        val nextAt = tick60 + nextDelay // t=110s
        assertEquals(t0 + 110_000L, nextAt)
        assertTrue(BackgroundPowerPolicy.shouldPollHardwareOnTick(nextAt, usable = true, lastRxAt = realtimeFrameAt, intervalMs = interval))
    }

    @Test
    fun standard120sAnd180sTiersDoNotPollEarlyOrDuplicateAndIdleStaysZero() {
        val t0 = 20_000_000L
        val replyAt = t0 + 200L

        // 120s 档：t=60s 不提前查，t=120.2s 精确到期才查
        val tier120 = BackgroundPowerPolicy.WIDGET_SYNC_NORMAL_MS
        assertFalse(BackgroundPowerPolicy.shouldPollHardwareOnTick(t0 + 60_000L, true, replyAt, tier120))
        assertEquals(120_000L, BackgroundPowerPolicy.nextWidgetSyncDelayMs(replyAt, replyAt, tier120))
        assertTrue(BackgroundPowerPolicy.shouldPollHardwareOnTick(replyAt + tier120, true, replyAt, tier120))

        // 180s 档：t=120s 不提前查，t=180.2s 精确到期才查
        val tier180 = BackgroundPowerPolicy.WIDGET_SYNC_DEEP_BRIGHT_MS
        assertFalse(BackgroundPowerPolicy.shouldPollHardwareOnTick(t0 + 120_000L, true, replyAt, tier180))
        assertEquals(180_000L, BackgroundPowerPolicy.nextWidgetSyncDelayMs(replyAt, replyAt, tier180))
        assertTrue(BackgroundPowerPolicy.shouldPollHardwareOnTick(replyAt + tier180, true, replyAt, tier180))

        // 未连接 / 息屏省电 / 无小部件：interval=0 -> 不查询、不调度
        assertFalse(BackgroundPowerPolicy.shouldPollHardwareOnTick(t0 + 999_000L, usable = true, lastRxAt = replyAt, intervalMs = 0L))
        assertEquals(0L, BackgroundPowerPolicy.nextWidgetSyncDelayMs(t0 + 999_000L, lastAnchorAt = replyAt, intervalMs = 0L))

        val noWidget = BackgroundPowerPolicy.evaluate(
            BackgroundPowerPolicy.Input(
                connected = true, usable = true, appForeground = false, screenOn = true,
                hasWidgets = false, autoPowerSave = false, systemPowerSave = false, earbudStandby = false
            )
        )
        assertEquals(0L, noWidget.widgetSyncIntervalMs)
    }
}
