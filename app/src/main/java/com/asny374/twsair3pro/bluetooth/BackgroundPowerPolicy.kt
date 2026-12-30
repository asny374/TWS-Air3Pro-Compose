package com.asny374.twsair3pro.bluetooth

/**
 * 后台自动省电与桌面小部件实时同步决策引擎（纯函数，可单测）。
 * 目标：
 * 1. 亮屏看桌面且已放小部件时，及时主动拉取最新电量/降噪状态（默认 30s），解屏瞬间立即同步；
 * 2. 息屏、耳机进入待机（盒内充电/离耳）或系统开启省电模式时，自动暂停小部件定时刷新与电量轮询、拉长心跳探活；
 * 3. 未连接时彻底零轮询，仅靠系统蓝牙 ACL/音频通道事件按需唤醒。
 */
internal object BackgroundPowerPolicy {

    enum class PowerMode {
        ACTIVE_FOREGROUND,
        WIDGET_RESPONSIVE,
        POWER_SAVE_SCREEN_OFF,
        POWER_SAVE_DEEP,
        IDLE_DISCONNECTED
    }

    data class Input(
        val connected: Boolean,
        val usable: Boolean,
        val appForeground: Boolean,
        val screenOn: Boolean,
        val hasWidgets: Boolean,
        val autoPowerSave: Boolean,
        val systemPowerSave: Boolean,
        val earbudStandby: Boolean,
        val devCustomWidgetMs: Long = 0L // <=0 表示使用内置自适应周期
    )

    data class Decision(
        val mode: PowerMode,
        /** 后台小部件主动同步周期（ms）；0 表示暂停定时刷新（零唤醒）。 */
        val widgetSyncIntervalMs: Long,
        /** 心跳是否进入深度省电退避档位（后台 120s 检查 / 360s 探活）。 */
        val heartbeatDeepSleep: Boolean,
        /** 是否允许开发者模式自定义电量轮询继续运行。 */
        val allowBatPoll: Boolean
    ) {
        fun label(): String = when (mode) {
            PowerMode.ACTIVE_FOREGROUND -> "前台实时同步"
            PowerMode.WIDGET_RESPONSIVE -> "事件驱动同步（保底每 ${widgetSyncIntervalMs / 1000} 秒）"
            PowerMode.POWER_SAVE_SCREEN_OFF -> "息屏省电（已暂停小部件轮询与高频心跳）"
            PowerMode.POWER_SAVE_DEEP -> if (widgetSyncIntervalMs == 0L) {
                "深度省电（已暂停小部件轮询，极低频保活）"
            } else {
                "轻度省电（耳机待机/系统省电，保底每 ${widgetSyncIntervalMs / 1000} 秒）"
            }
            PowerMode.IDLE_DISCONNECTED -> "未连接静默（零后台轮询）"
        }
    }

    const val WIDGET_SYNC_NORMAL_MS = 120_000L
    const val WIDGET_SYNC_FAST_NO_SAVER_MS = 60_000L
    const val WIDGET_SYNC_DEEP_BRIGHT_MS = 180_000L
    const val WIDGET_SYNC_SCREEN_OFF_NO_SAVER_MS = 180_000L
    const val WAKE_SYNC_MIN_STALE_MS = 5_000L
    /** 事件驱动优先（3.2）：近期 60s 内已有实时收包时免发冗余蓝牙轮询包。 */
    const val PERIODIC_SYNC_MIN_STALE_MS = 60_000L

    fun evaluate(input: Input): Decision {
        if (!input.connected) {
            return Decision(
                mode = PowerMode.IDLE_DISCONNECTED,
                widgetSyncIntervalMs = 0L,
                heartbeatDeepSleep = false,
                allowBatPoll = false
            )
        }

        if (input.appForeground && input.screenOn) {
            val widgetMs = when {
                !input.hasWidgets -> 0L
                input.devCustomWidgetMs > 0L -> input.devCustomWidgetMs
                else -> WIDGET_SYNC_NORMAL_MS
            }
            return Decision(
                mode = PowerMode.ACTIVE_FOREGROUND,
                widgetSyncIntervalMs = widgetMs,
                heartbeatDeepSleep = false,
                allowBatPoll = true
            )
        }

        // 后台态（或息屏态）
        if (!input.autoPowerSave) {
            val widgetMs = when {
                !input.hasWidgets -> 0L
                !input.screenOn -> maxOf(input.devCustomWidgetMs, WIDGET_SYNC_SCREEN_OFF_NO_SAVER_MS)
                input.devCustomWidgetMs > 0L -> input.devCustomWidgetMs
                else -> WIDGET_SYNC_FAST_NO_SAVER_MS
            }
            return Decision(
                mode = if (input.screenOn) PowerMode.WIDGET_RESPONSIVE else PowerMode.POWER_SAVE_SCREEN_OFF,
                widgetSyncIntervalMs = widgetMs,
                heartbeatDeepSleep = false,
                allowBatPoll = true
            )
        }

        // 自动省电开启：息屏彻底挂起小部件定时刷新与额外轮询，心跳切入深度省电
        if (!input.screenOn) {
            val mode = if (input.systemPowerSave || input.earbudStandby) {
                PowerMode.POWER_SAVE_DEEP
            } else {
                PowerMode.POWER_SAVE_SCREEN_OFF
            }
            return Decision(
                mode = mode,
                widgetSyncIntervalMs = 0L,
                heartbeatDeepSleep = true,
                allowBatPoll = false
            )
        }

        // 后台亮屏：系统省电模式或耳机待机（盒内充电/离耳）时降低小部件刷新频率并暂停额外轮询
        if (input.systemPowerSave || input.earbudStandby) {
            val widgetMs = when {
                !input.hasWidgets -> 0L
                input.devCustomWidgetMs > 0L -> maxOf(input.devCustomWidgetMs, WIDGET_SYNC_DEEP_BRIGHT_MS)
                else -> WIDGET_SYNC_DEEP_BRIGHT_MS
            }
            return Decision(
                mode = PowerMode.POWER_SAVE_DEEP,
                widgetSyncIntervalMs = widgetMs,
                heartbeatDeepSleep = true,
                allowBatPoll = false
            )
        }

        // 后台亮屏且耳机正常使用中：优先保证小部件及时显示最新状态
        val widgetMs = when {
            !input.hasWidgets -> 0L
            input.devCustomWidgetMs > 0L -> input.devCustomWidgetMs
            else -> WIDGET_SYNC_NORMAL_MS
        }
        return Decision(
            mode = PowerMode.WIDGET_RESPONSIVE,
            widgetSyncIntervalMs = widgetMs,
            heartbeatDeepSleep = false,
            allowBatPoll = true
        )
    }

    /** 亮屏/解锁瞬间判断是否应立刻向耳机发 519/560 拉取最新状态。 */
    fun shouldImmediateSyncOnWake(
        now: Long,
        usable: Boolean,
        lastRxAt: Long,
        ancConfirmedAt: Long
    ): Boolean {
        if (!usable) return false
        if (ancConfirmedAt <= 0L) return true
        return lastRxAt <= 0L || now - lastRxAt >= WAKE_SYNC_MIN_STALE_MS
    }

    /** 后台亮屏周期刷新触发时，若刚收到过实时帧（<10s）则免发冗余蓝牙包，仅刷新视图。 */
    fun shouldPollHardwareOnTick(now: Long, usable: Boolean, lastRxAt: Long): Boolean {
        if (!usable) return false
        return lastRxAt <= 0L || now - lastRxAt >= PERIODIC_SYNC_MIN_STALE_MS
    }
}
