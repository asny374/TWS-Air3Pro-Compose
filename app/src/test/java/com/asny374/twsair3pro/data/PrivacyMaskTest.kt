package com.asny374.twsair3pro.data

import com.asny374.twsair3pro.bluetooth.DualDevice
import com.asny374.twsair3pro.bluetooth.GaiaClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivacyMaskTest {

    @Test
    fun masksMacAndSnForDisplaySurfaces() {
        assertEquals("AA:BB:**:**:EE:FF", PrivacyMask.maskMac("aa:bb:cc:dd:ee:ff"))
        assertEquals("**:**:**:**:**:**", PrivacyMask.maskMac("bad"))
        assertEquals("123****890", PrivacyMask.maskSn("1234567890"))
        assertEquals("***", PrivacyMask.maskSn("123456"))
    }

    @Test
    fun redactsAllSensitiveFormatsInLogs() {
        val sn = "IQOO20250102030456"
        val snHex = GaiaClient.hex(sn.toByteArray(Charsets.US_ASCII))
        val raw = buildString {
            appendLine("RFCOMM 已连上 AA:BB:CC:DD:EE:FF")
            appendLine("← v3 vendor=27 cmd=33301 响应 (SN) FF 03 00 13 00 1B 82 15 00 $snHex")
            appendLine("← v3 vendor=27 cmd=33376 响应 (本机MAC) FF 03 00 07 00 1B 82 60 00 11 22 33 44 55 66")
            appendLine("双连设备 MyPhone 11-22-33-44-55-66 112233445566 $sn")
        }
        val redacted = PrivacyMask.redactLogText(
            raw = raw,
            deviceName = "iQOO TWS Air3 Pro",
            deviceMac = "AA:BB:CC:DD:EE:FF",
            localMac = "11:22:33:44:55:66",
            sn = sn,
            dualDevices = listOf(DualDevice("11:22:33:44:55:66", "MyPhone", 2, byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66)))
        )

        assertFalse(redacted.contains("AA:BB:CC:DD:EE:FF", ignoreCase = true))
        assertFalse(redacted.contains("11-22-33-44-55-66", ignoreCase = true))
        assertFalse(redacted.contains("112233445566", ignoreCase = true))
        assertFalse(redacted.contains("11 22 33 44 55 66", ignoreCase = true))
        assertFalse(redacted.contains(sn))
        assertFalse(redacted.contains(snHex, ignoreCase = true))
        assertFalse(redacted.contains("MyPhone"))
        assertTrue(redacted.contains("***REDACTED_FRAME***"))
    }

    @Test
    fun permanentDenialLogicDistinguishesFirstLaunchDeniedAndRevoked() {
        // 首次未申请：绝不能误判永久拒绝
        assertFalse(PrivacyMask.isPermanentlyDenied(granted = false, askedBefore = false, shouldShowRationale = false))
        // 首次拒绝（系统允许展示 rationale）：可再次弹窗，不是永久拒绝
        assertFalse(PrivacyMask.isPermanentlyDenied(granted = false, askedBefore = true, shouldShowRationale = true))
        // 勾选不再询问 / 二次拒绝：永久拒绝
        assertTrue(PrivacyMask.isPermanentlyDenied(granted = false, askedBefore = true, shouldShowRationale = false))
        // 已授予：不是拒绝
        assertFalse(PrivacyMask.isPermanentlyDenied(granted = true, askedBefore = true, shouldShowRationale = false))
    }
}
