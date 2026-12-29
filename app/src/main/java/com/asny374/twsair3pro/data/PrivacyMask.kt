package com.asny374.twsair3pro.data

import com.asny374.twsair3pro.bluetooth.DualDevice
import com.asny374.twsair3pro.bluetooth.GaiaClient

/**
 * 隐私脱敏与权限永久拒绝判定纯工具（条目 12）：
 * - 展示面 MAC 仅保留末 2 段（**:**:**:**:EE:FF），SN 仅保留末 3 位（****890）；
 * - 日志脱敏覆盖冒号/横线/紧凑/空格 hex MAC、SN、敏感命令（含 548 JSON）整帧打码、以及历史切换过的设备名与地址。
 */
internal object PrivacyMask {

    private val COLON_MAC_REGEX = Regex("(?i)([0-9A-F]{2}:){5}[0-9A-F]{2}")
    private val DASH_MAC_REGEX = Regex("(?i)([0-9A-F]{2}-){5}[0-9A-F]{2}")
    private val COMPACT_MAC_REGEX = Regex("(?i)\\b[0-9A-F]{12}\\b")
    private val FRAME_HEX_REGEX = Regex("(?i)FF 0[34]( [0-9A-F]{2}){6,}")
    private val SHORT_HEX_NAME = Regex("(?i)[0-9a-f]{1,8}")
    private val DEVICE_NAME_FIELD = Regex(
        """(?i)((?:(?:\b(?:device_?name|name|device)\b["']?|设备名称?|蓝牙名称|设备)[ \t]*[:：=][ \t]*|""" +
            """(?:双连设备|设备名称?|已连上)[ \t]+(?:[0-9a-f*:-]{17}[ \t]+)?|已切换到|已断开)["'「]?)""" +
            """([^\s"'」,，。:：;；}\])]+)"""
    )
    private val JSON_548_SENSITIVE_KV = Regex(
        "(?i)\"(sn|mac|bt|addr|address|device|name|uid|imei|meid)\"\\s*:\\s*\"[^\"]*\""
    )

    private val SENSITIVE_CMD_MARKERS = arrayOf(
        "cmd=533", "cmd=33301",
        "cmd=548", "cmd=33316",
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
            "**:**:**:**:${parts[4].uppercase()}:${parts[5].uppercase()}"
        } else {
            "**:**:**:**:**:**"
        }
    }

    fun maskSn(sn: String?): String {
        val raw = sn?.trim().orEmpty()
        if (raw.isEmpty()) return ""
        if (raw.length <= 6) return "***"
        return "****" + raw.takeLast(3)
    }

    fun redactLogText(
        raw: String,
        deviceName: String = "",
        deviceMac: String = "",
        localMac: String = "",
        sn: String = "",
        dualDevices: List<DualDevice> = emptyList(),
        extraNames: List<String> = emptyList(),
        extraMacs: List<String> = emptyList(),
        extraSns: List<String> = emptyList()
    ): String {
        if (raw.isEmpty()) return raw
        // 先屏蔽敏感帧，防止设备名恰好包含 cmd 或帧头时破坏匹配。
        var t = raw.lines().joinToString("\n") { line ->
            var cur = line
            if (SENSITIVE_CMD_MARKERS.any { cur.contains(it) }) {
                cur = cur.replace(FRAME_HEX_REGEX, "***REDACTED_FRAME***")
            }
            if (cur.contains("548 JSON")) {
                cur = cur.replace(JSON_548_SENSITIVE_KV, "\"$1\":\"***\"")
            }
            cur
        }
        t = t.replace(COLON_MAC_REGEX, "**:**:**:**:**:**")
        t = t.replace(DASH_MAC_REGEX, "**-**-**-**-**-**")
        t = t.replace(COMPACT_MAC_REGEX, "***MAC***")

        val allMacs = buildSet {
            if (deviceMac.isNotBlank()) add(deviceMac)
            if (localMac.isNotBlank()) add(localMac)
            dualDevices.forEach { if (it.mac.isNotBlank()) add(it.mac) }
            extraMacs.forEach { if (it.isNotBlank()) add(it) }
        }
        for (m in allMacs) {
            val hm = m.replace(":", " ").replace("-", " ")
            if (hm.isNotBlank()) t = t.replace(hm, "** ** ** ** ** **", ignoreCase = true)
            t = t.replace(m, "***MAC***", ignoreCase = true)
        }

        val allNames = buildSet {
            if (deviceName.isNotBlank()) add(deviceName)
            dualDevices.forEach { if (it.name.isNotBlank()) add(it.name) }
            extraNames.forEach { if (it.isNotBlank()) add(it) }
        }.sortedByDescending { it.length }
        // 短名称只在明确的设备名字段中脱敏，保留指令号、时间戳和普通十六进制数据。
        val (ambiguous, distinctive) = allNames.partition {
            it.length < 3 || it.all(Char::isDigit) || SHORT_HEX_NAME.matches(it)
        }
        for (name in distinctive) {
            t = t.replace(name, "***DEV***")
        }
        if (ambiguous.isNotEmpty()) {
            t = DEVICE_NAME_FIELD.replace(t) { match ->
                if (match.groupValues[2] in ambiguous) match.groupValues[1] + "***DEV***" else match.value
            }
        }

        val allSns = buildSet {
            if (sn.isNotBlank()) add(sn)
            extraSns.forEach { if (it.isNotBlank()) add(it) }
        }
        for (s in allSns) {
            t = t.replace(s, "***SN***")
            val snHex = GaiaClient.hex(s.toByteArray(Charsets.US_ASCII))
            if (snHex.isNotEmpty()) t = t.replace(snHex, "***SN_HEX***", ignoreCase = true)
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
