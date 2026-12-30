package com.asny374.twsair3pro.widget

import org.junit.Assert.assertEquals
import org.junit.Test

class TwsWidgetTest {
    @Test
    fun handshakeAloneDoesNotMakeCachedBatteryCurrent() {
        assertEquals("已连接(待同步)", widgetConnectionText(connected = true, cached = true, status = "已连接"))
        assertEquals("已连接", widgetConnectionText(connected = true, cached = false, status = "已连接"))
        assertEquals("链路无响应", widgetConnectionText(connected = false, cached = true, status = "链路无响应"))
    }

    @Test
    fun unconfirmedAncStillSwitchesWhenConnected() {
        fun description(connected: Boolean, liveAnc: Boolean) =
            widgetAncDescription("降噪", connected, liveAnc, selected = true)
        assertEquals("降噪，上次降噪模式，状态待同步，点击切换", description(connected = true, liveAnc = false))
        assertEquals("降噪，当前降噪模式", description(connected = true, liveAnc = true))
        assertEquals("降噪，上次降噪模式，未连接，点击打开应用", description(connected = false, liveAnc = false))
        assertEquals(
            "降噪，上次降噪模式，链路无响应，点击唤醒切换",
            widgetAncDescription("降噪", connected = false, liveAnc = false, selected = true, staleLink = true)
        )
    }
}
