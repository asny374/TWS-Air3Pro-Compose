package com.asny374.twsair3pro.data

import com.asny374.twsair3pro.bluetooth.DualDevice
import com.asny374.twsair3pro.bluetooth.GaiaClient

/**
 * 隐私脱敏与权限永久拒绝判定纯工具（条目 12）：
 * 统一覆盖首页、控制页（双连设备/本机地址/SN）、日志展示与日志导出。
 */
internal object PrivacyMask {

    private val COLON_MAC_REGEX = Regex("(?i)([0-9A-F]{2}:){5}[0-9A-F]{2}")
    private val DASH_MAC_REGEX = Regex("(?i)([0-9A-F]{2}-){5}[0-9A-F]{2}")
    private val COMPACT_MAC_REGEX = Regex("(?i)\\b[0-9A-F]{12}\\b")
    private val FRAME_HEX_REGEX = Regex("(?i)FF 0[34]( [0-9A-F]{2}){6,}")

    private val SENSITIVE_CMD_MARKERS = arrayOf(
        "cmd=533", "cmd=33301",
        "cmd=608", "cmd=33376",
        "cmd=585", "cmd=33353",
        "cmd=587", "cmd=33355",
        "cmd=330", "cmd=33098",
        "cmd=332", "cmd=33100",
        "cmd=333", "cmd=33101"
    )

    fun maskMac(mac: String?): String {
        val raw = mac?.trim().orEmpty()
        if (raw.isEmpty()) return ""
        val parts = raw.split(":", "-")
        return if (parts.size == 6 && parts.all { it.length == 2 }) {
            "${parts[0].uppercase()}:${parts[1].uppercase()}:**:**:${parts[4].uppercase()}:${parts[5].uppercase()}"
        } else {
            "**:**:**:**:**:**"
        }
    }

    fun maskSn(sn: String?): String {
        val raw = sn?.trim().orEmpty()
        if (raw.isEmpty()) return ""
        if (raw.length <= 6) return "***"
        return raw.take(3) + "****" + raw.takeLast(3)
    }

    fun redactLogText(
        raw: String,
        deviceName: String = "",
        deviceMac: String = "",
        localMac: String = "",
        sn: String = "",
        dualDevices: List<DualDevice> = emptyList()
    ): String {
        if (raw.isEmpty()) return raw
        var t = raw
        t = t.replace(COLON_MAC_REGEX, "**:**:**:**:**:**")
        t = t.replace(DASH_MAC_REGEX, "**-**-**-**-**-**")
        t = t.replace(COMPACT_MAC_REGEX, "***MAC***")

        val hexMacs = buildList {
            if (deviceMac.isNotEmpty()) add(deviceMac.replace(":", " "))
            if (localMac.isNotEmpty()) add(localMac.replace(":", " "))
            dualDevices.forEach { if (it.mac.isNotEmpty()) add(it.mac.replace(":", " ")) }
        }
        for (hm in hexMacs) {
            t = t.replace(hm, "** ** ** ** ** **", ignoreCase = true)
        }
        if (deviceName.isNotEmpty()) t = t.replace(deviceName, "***DEV***")
        for (d in dualDevices) {
            if (d.name.isNotEmpty()) t = t.replace(d.name, "***DEV***")
        }
        if (sn.isNotEmpty()) {
            t = t.replace(sn, "***SN***")
            val snHex = GaiaClient.hex(sn.toByteArray(Charsets.US_ASCII))
            if (snHex.isNotEmpty()) t = t.replace(snHex, "***SN_HEX***", ignoreCase = true)
        }
        t = t.lines().joinToString("\n") { line ->
            if (SENSITIVE_CMD_MARKERS.any { line.contains(it) }) {
                line.replace(FRAME_HEX_REGEX, "***REDACTED_FRAME***")
            } else {
                line
            }
        }
        if (deviceMac.isNotEmpty()) t = t.replace(deviceMac, "***MAC***", ignoreCase = true)
        if (localMac.isNotEmpty()) t = t.replace(localMac, "***MAC***", ignoreCase = true)
        for (d in dualDevices) {
            if (d.mac.isNotEmpty()) t = t.replace(d.mac, "***MAC***", ignoreCase = true)
        }
        return t
    }

    /**
     * 精确判定权限是否“永久拒绝”（条目 12）：
     * 仅在未授予 + 确实已向系统申请过 + 系统不再展示 rationale 时为 true；
     * 一旦授予成功应清除 asked 标记，避免用户在系统设置撤销后立刻误判永久拒绝。
     */
    fun isPermanentlyDenied(
        granted: Boolean,
        askedBefore: Boolean,
        shouldShowRationale: Boolean
    ): Boolean = !granted && askedBefore && !shouldShowRationale
}
