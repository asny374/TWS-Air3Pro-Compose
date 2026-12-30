package com.asny374.twsair3pro.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundPowerPolicyTest {

    @Test
    fun brightScreenWithWidgetUsesFastResponsiveSync() {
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
        assertEquals(BackgroundPowerPolicy.WIDGET_SYNC_NORMAL_MS, dec.widgetSyncIntervalMs)
        assertFalse(dec.heartbeatDeepSleep)
        assertTrue(dec.allowBatPoll)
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
    fun disablingAutoPowerSaveKeepsFastBrightScreenWidgetPolling() {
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
    fun deepPowerSaveHeartbeatDoublesCheckAndIdleIntervalsAndPreservesRxFreshness() {
        val policy = HeartbeatBackoffPolicy()
        val rx = 10_000_000L
        assertEquals(120_000L, HeartbeatBackoffPolicy.checkIntervalMs(background = true, deepPowerSave = true))
        assertEquals(360_000L, HeartbeatBackoffPolicy.probeIdleThresholdMs(background = true, deepPowerSave = true))

        // At +200s (past normal 180s bg threshold), deep power save still sleeps instead of waking BT
        val sleep = policy.evaluate(rx + 200_000L, rx, background = true, deepPowerSave = true)
        assertTrue(sleep is HeartbeatBackoffPolicy.Action.Sleep)
        assertEquals(120_000L, (sleep as HeartbeatBackoffPolicy.Action.Sleep).delayMs)

        // At +360s, triggers deep probe with 120s backoff
        val probe = policy.evaluate(rx + 360_000L, rx, background = true, deepPowerSave = true)
        assertTrue(probe is HeartbeatBackoffPolicy.Action.SendProbe)
        assertEquals(120_000L, (probe as HeartbeatBackoffPolicy.Action.SendProbe).nextBackoffMs)

        // State rxFresh window aligns with deep power save window
        val st = GaiaState(connected = true, handshakeOk = true, linkAlive = true, lastRxAt = rx)
        assertTrue(st.isRxFresh(rx + 400_000L, background = true, deepPowerSave = true))
        assertFalse(st.isRxFresh(rx + 400_000L, background = true, deepPowerSave = false))
    }
}
