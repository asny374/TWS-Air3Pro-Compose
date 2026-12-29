package com.asny374.twsair3pro.data

import com.asny374.twsair3pro.bluetooth.DualDevice
import com.asny374.twsair3pro.bluetooth.GaiaClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivacyMaskTest {

    @Test
    fun ambiguousNamesOnlyMaskExplicitDeviceFields() {
        val frame = "12:51:19.519 BT A2DP cmd=519 FF 03 00 1A AB CD ABCD"
        val result = PrivacyMask.redactLogText(
            raw = listOf(
                frame,
                "deviceName=519 设备名：A 双连设备 BT name=\"ABCD\" 已断开「1」",
                "RFCOMM 已连上 AA:BB:CC:DD:EE:FF A，耗时 519ms",
                "设备名称：A Earbuds",
                "548 JSON: {\"device\":\"BT\",\"V\":\"1.2.3\"}"
            ).joinToString("\n"),
            deviceName = "519",
            dualDevices = listOf(DualDevice("", "BT", 2, ByteArray(6))),
            extraNames = listOf("A", "1", "ABCD", "A Earbuds")
        ).lines()
        assertEquals(frame, result[0])
        assertEquals("deviceName=***DEV*** 设备名：***DEV*** 双连设备 ***DEV*** name=\"***DEV***\" 已断开「***DEV***」", result[1])
        assertEquals("RFCOMM 已连上 **:**:**:**:**:** ***DEV***，耗时 519ms", result[2])
        assertEquals("设备名称：***DEV***", result[3])
        assertEquals("548 JSON: {\"device\":\"***\",\"V\":\"1.2.3\"}", result[4])
    }

    @Test
    fun nameMatchingLogSyntaxCannotExposeSensitiveFrame() {
        val text = PrivacyMask.redactLogText("cmd=533 FF 03 00 13 00 1B 82 15 00 42 43", deviceName = "cmd")
        assertTrue(text.contains("***REDACTED_FRAME***"))
        assertFalse(text.contains("42 43"))
    }

    @Test
    fun masksMacAndSnStrictlyForDisplaySurfaces() {
        // MAC hides OUI and middle octets, leaving only last 2 octets
        assertEquals("**:**:**:**:EE:FF", PrivacyMask.maskMac("aa:bb:cc:dd:ee:ff"))
        assertEquals("**:**:**:**:**:**", PrivacyMask.maskMac("bad"))
        // SN hides prefix/batch, leaving only last 3 chars
        assertEquals("****890", PrivacyMask.maskSn("1234567890"))
        assertEquals("***", PrivacyMask.maskSn("123456"))
    }

    @Test
    fun redactsAllSensitiveFormatsIncluding548JsonAndPreviousDeviceNames() {
        val sn = "IQOO20250102030456"
        val snHex = GaiaClient.hex(sn.toByteArray(Charsets.US_ASCII))
        val raw = buildString {
            appendLine("RFCOMM 已连上 AA:BB:CC:DD:EE:FF 旧耳机OldBuds")
            appendLine("← v3 vendor=27 cmd=33301 响应 (SN) FF 03 00 13 00 1B 82 15 00 $snHex")
            appendLine("← v3 vendor=27 cmd=33376 响应 (本机MAC) FF 03 00 07 00 1B 82 60 00 11 22 33 44 55 66")
            appendLine("← v3 vendor=27 cmd=548 通知 (使用数据) FF 03 00 10 00 1B 02 24 00 00 0D 7B 22 56 22 7D")
            appendLine("  548 JSON: {\"V\":\"1.2.3\",\"SN\":\"XYZ999888777\",\"device\":\"OldBuds\"}")
            appendLine("双连设备 MyPhone 11-22-33-44-55-66 112233445566 $sn")
        }
        val redacted = PrivacyMask.redactLogText(
            raw = raw,
            deviceName = "iQOO TWS Air3 Pro",
            deviceMac = "AA:BB:CC:DD:EE:FF",
            localMac = "11:22:33:44:55:66",
            sn = sn,
            dualDevices = listOf(DualDevice("11:22:33:44:55:66", "MyPhone", 2, byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66))),
            extraNames = listOf("OldBuds")
        )

        assertFalse(redacted.contains("AA:BB:CC:DD:EE:FF", ignoreCase = true))
        assertFalse(redacted.contains("11-22-33-44-55-66", ignoreCase = true))
        assertFalse(redacted.contains("112233445566", ignoreCase = true))
        assertFalse(redacted.contains("11 22 33 44 55 66", ignoreCase = true))
        assertFalse(redacted.contains(sn))
        assertFalse(redacted.contains(snHex, ignoreCase = true))
        assertFalse(redacted.contains("MyPhone"))
        assertFalse(redacted.contains("OldBuds"))
        assertFalse(redacted.contains("XYZ999888777"))
        assertTrue(redacted.contains("***REDACTED_FRAME***"))
    }

    @Test
    fun permanentDenialLogicDistinguishesFirstLaunchDeniedAndRevoked() {
        assertFalse(PrivacyMask.isPermanentlyDenied(granted = false, askedBefore = false, shouldShowRationale = false))
        assertFalse(PrivacyMask.isPermanentlyDenied(granted = false, askedBefore = true, shouldShowRationale = true))
        assertTrue(PrivacyMask.isPermanentlyDenied(granted = false, askedBefore = true, shouldShowRationale = false))
        assertFalse(PrivacyMask.isPermanentlyDenied(granted = true, askedBefore = true, shouldShowRationale = false))
    }
}
