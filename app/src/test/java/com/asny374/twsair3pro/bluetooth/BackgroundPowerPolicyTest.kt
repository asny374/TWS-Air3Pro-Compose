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
}
