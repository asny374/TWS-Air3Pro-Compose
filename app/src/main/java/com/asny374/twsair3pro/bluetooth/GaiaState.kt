package com.asny374.twsair3pro.bluetooth

data class DualDevice(
    val mac: String,
    val name: String,
    val state: Int, // 0未连 1已连 2活动
    val macBytes: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DualDevice) return false
        return mac == other.mac && name == other.name && state == other.state &&
            macBytes.contentEquals(other.macBytes)
    }

    override fun hashCode(): Int {
        var result = mac.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + state
        result = 31 * result + macBytes.contentHashCode()
        return result
    }
}

data class GaiaResponse(
    val cmd: Int,
    val isResp: Boolean,
    val status: Int,
    val gen: Int,
    val receivedAt: Long = System.currentTimeMillis(),
    val subCmd: Int = -1
)

data class GaiaSendFailure(
    val cmd: Int,
    val gen: Int,
    val reason: String,
    val at: Long = System.currentTimeMillis()
)

/**
 * 不可变全局状态快照，由 GaiaClient 通过 StateFlow 推送给 Compose UI 与小部件。
 * -1 / 空字符串表示未知。
 */
data class GaiaState(
    val connecting: Boolean = false,
    val connected: Boolean = false,
    val handshakeOk: Boolean = false,
    val reconnecting: Boolean = false,
    val deviceName: String = "",
    val deviceMac: String = "",
    val statusText: String = "未连接",
    val batL: Int = -1,
    val batR: Int = -1,
    val batCase: Int = -1,
    val chargeBits: Int = 0,
    val wearRaw: Int = -1,
    val gaiaVer: Int = -1,
    val model: Int = -1,
    val swL: Int = -1,
    val swR: Int = -1,
    val hwL: Int = -1,
    val hwR: Int = -1,
    val swCase: Int = -1,
    val hwCase: Int = -1,
    val primary: Int = -1,
    val project: String = "",
    val platform: String = "",
    val sn: String = "",
    val caps: String = "",
    val noiseMode: Int = -1,
    val ancLevel: Int = -1,
    val transSub: Int = -1,
    val ancConfirmedAt: Long = 0L,
    val handshakeAt: Long = 0L,
    val fgFailed: Boolean = false,
    val doubleL: Int = -1,
    val doubleR: Int = -1,
    val longL: Int = -1,
    val longR: Int = -1,
    val tripleL: Int = -1,
    val tripleR: Int = -1,
    val wearMonitor: Int = -1,
    val wearMonitorConfirmedAt: Long = 0L,
    val autoPlay: Int = -1,
    val lowLatency: Int = -1,
    val lowLatencyConfirmedAt: Long = 0L,
    val hearing: Int = -1,
    val hearingTone: Int = -1,
    val quickVoice: Int = -1,
    val micMode: Int = -1,
    val aov: Int = -1,
    val findState: Int = -1,
    val dualSwitch: Int = -1,
    val localMac: String = "",
    val dualDevices: List<DualDevice> = emptyList(),
    val lastEvent: String = "",
    val fwVerStr: String = "",
    val fw521: String = "",
    val earEvent629: Int = -1,
    val qvNoResp: Boolean = false,
    val verNoResp: Boolean = false,
    val cachedBat: Boolean = false,
    val batCaseLive: Boolean = false,
    val batCaseAt: Long = 0L,
    val reconnectAttempt: Int = 0,
    val disconnectReason: String = "",
    val lastRxAt: Long = 0L,
    val lastProbeAt: Long = 0L,
    val linkAlive: Boolean = false,
    val widgetAncHint: String = ""
) {
    /** 链路真正可用：已连接、握手通过且心跳判定链路仍存活（条目 8：不看 linkAlive 会装活）。 */
    val usable: Boolean get() = connected && handshakeOk && linkAlive

    fun isRxFresh(
        now: Long = System.currentTimeMillis(),
        background: Boolean = false,
        deepPowerSave: Boolean = false
    ): Boolean = rxFreshForMs(now, background, deepPowerSave) > 0L

    /** 返回距离收包状态过期的毫秒数，方便界面只在到期时重算。 */
    internal fun rxFreshForMs(
        now: Long,
        background: Boolean = false,
        deepPowerSave: Boolean = false
    ): Long {
        if (!usable || lastRxAt <= 0L || now < lastRxAt) return 0L
        // 从后台返回时允许立即探活完成，但探活本身不能让超过后台有效期的旧数据重新生效。
        val probing = lastProbeAt > lastRxAt && lastProbeAt <= now
        val remaining = HeartbeatBackoffPolicy.rxFreshWindowMs(
            background = background || probing,
            deepPowerSave = deepPowerSave && !probing
        ) - (now - lastRxAt) + 1L
        val limit = if (probing) {
            minOf(remaining, HeartbeatBackoffPolicy.PROBE_ACK_WINDOW_MS - (now - lastProbeAt))
        } else remaining
        return limit.coerceAtLeast(0L)
    }

    val fwDisplayText: String
        get() = when {
            fw521.isNotEmpty() -> fw521 + if (fwVerStr.isEmpty()) "" else "（v$fwVerStr）"
            fwVerStr.isNotEmpty() -> "v$fwVerStr"
            swL >= 0 -> "左 ${verStr(swL)} / 右 ${verStr(swR)} / 盒 ${verStr(swCase)}"
            verNoResp -> "耳机未响应（版本查询无回包）"
            else -> "读取中…"
        }

    private fun verStr(v: Int): String = if (v < 0) "未知" else v.toString()
}
