package com.asny374.twsair3pro.bluetooth

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GaiaFrameParserTest {

    private class MemoryStore : GaiaVersionNegotiator.Store {
        private val map = mutableMapOf<String, Int>()
        override fun getInt(key: String, def: Int): Int = map[key] ?: def
        override fun putInt(key: String, value: Int) { map[key] = value }
    }

    private fun buildFrame(ver: Int, flags: Int, vendor: Int, cmd: Int, payload: ByteArray): ByteArray {
        val ext = (flags and 2) != 0
        val chk = (flags and 1) != 0
        val hdr = if (ext) 9 else 8
        val out = ByteArray(hdr + payload.size + if (chk) 1 else 0)
        out[0] = 0xFF.toByte()
        out[1] = ver.toByte()
        out[2] = flags.toByte()
        if (ext) {
            out[3] = ((payload.size shr 8) and 0xFF).toByte()
            out[4] = (payload.size and 0xFF).toByte()
        } else {
            out[3] = (payload.size and 0xFF).toByte()
        }
        val off = hdr - 4
        out[off] = ((vendor shr 8) and 0xFF).toByte()
        out[off + 1] = (vendor and 0xFF).toByte()
        out[off + 2] = ((cmd shr 8) and 0xFF).toByte()
        out[off + 3] = (cmd and 0xFF).toByte()
        System.arraycopy(payload, 0, out, hdr, payload.size)
        if (chk) {
            out[out.lastIndex] = GaiaClient.xorChecksum(out, 0, out.size - 1).toByte()
        }
        return out
    }

    @Test
    fun recoversAfterBadChecksumFakeVendorAndValidVendorStallHeader() {
        // 1. 非法 vendor 假帧头
        val fakeBadVendor = byteArrayOf(0xFF.toByte(), 0x03, 0x00, 0xFF.toByte(), 0x99.toByte(), 0x99.toByte(), 0x00, 0x01)
        // 2. 合法 vendor=27 但声明长度=255 的假帧头（不应堵死后续合法帧）
        val fakeStallHeader = byteArrayOf(0xFF.toByte(), 0x03, 0x00, 0xFF.toByte(), 0x00, 0x1B, 0x02, 0x07)
        // 3. 坏校验和帧（应被丢弃且不阻断后续帧）
        val badChecksum = buildFrame(3, 1, 27, 560, byteArrayOf(0, 0, 4, 0)).also {
            it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x55).toByte()
        }
        // 4. 坏版本帧 v2
        val badVersion = buildFrame(2, 0, 27, 519, byteArrayOf(0, 80, 75, 90, 0))
        // 5. 末尾合法帧
        val valid = buildFrame(4, 1, 27, 519 or 0x8000, byteArrayOf(0, 80, 75, 90, 0))

        val stream = fakeBadVendor + fakeStallHeader + badChecksum + badVersion + valid
        val res = GaiaClient.extractFramesDetailed(stream)

        assertEquals(1, res.frames.size)
        assertTrue(res.droppedBadVendor >= 2)
        assertTrue(res.droppedBadChecksum >= 1)
        assertTrue(res.droppedBadVersion >= 1)
        assertEquals(27, res.frames[0].vendor)
        assertEquals(519 or 0x8000, res.frames[0].cmd)
        assertArrayEquals(byteArrayOf(0, 80, 75, 90, 0), res.frames[0].payload)
        assertEquals(stream.size, res.consumed)
    }

    @Test
    fun truncatedFrameAtEndDoesNotEmitOrCorruptStream() {
        val full = buildFrame(4, 0, 27, 519 or 0x8000, byteArrayOf(0, 80, 75, 90, 0))
        val truncated = full.copyOf(full.size - 2)
        val res = GaiaClient.extractFramesDetailed(truncated)
        assertEquals(0, res.frames.size)
        assertEquals(0, res.consumed)
    }

    @Test
    fun inboundGateBlocksPreHandshakeAndTruncatedPayloads() {
        // 握手前：519 / 560 / 548 一律拒绝，防止刷新心跳与落盘
        assertTrue(GaiaInboundGate.validate(4, 27, 519 or 0x8000, byteArrayOf(0, 80, 75, 90, 0), handshakeOk = false) is GaiaInboundGate.Verdict.Reject)
        assertTrue(GaiaInboundGate.validate(3, 27, 560 or 0x8000, byteArrayOf(0, 0, 4, 0), handshakeOk = false) is GaiaInboundGate.Verdict.Reject)
        assertTrue(GaiaInboundGate.validate(3, 27, 548, byteArrayOf(0, 0, 2, 123, 125), handshakeOk = false) is GaiaInboundGate.Verdict.Reject)
        // 握手前：截断的 768 拒绝；合法 768 通过
        assertTrue(GaiaInboundGate.validate(4, 10, 768 or 0x8000, byteArrayOf(0), handshakeOk = false) is GaiaInboundGate.Verdict.Reject)
        assertTrue(GaiaInboundGate.validate(4, 10, 768 or 0x8000, byteArrayOf(0, 4), handshakeOk = false) is GaiaInboundGate.Verdict.Accept)

        // 握手后：截断的 519 / 560 与未知指令一律拒绝
        assertTrue(GaiaInboundGate.validate(4, 27, 519 or 0x8000, byteArrayOf(0, 80), handshakeOk = true) is GaiaInboundGate.Verdict.Reject)
        assertTrue(GaiaInboundGate.validate(3, 27, 560 or 0x8000, byteArrayOf(0, 1), handshakeOk = true) is GaiaInboundGate.Verdict.Reject)
        assertTrue(GaiaInboundGate.validate(3, 27, 9999, byteArrayOf(0, 1, 2), handshakeOk = true) is GaiaInboundGate.Verdict.Reject)
        assertTrue(GaiaInboundGate.validate(5, 27, 519 or 0x8000, byteArrayOf(0, 80, 75, 90, 0), handshakeOk = true) is GaiaInboundGate.Verdict.Reject)

        // 握手后：合法 519 通过
        assertTrue(GaiaInboundGate.validate(4, 27, 519 or 0x8000, byteArrayOf(0, 80, 75, 90, 0), handshakeOk = true) is GaiaInboundGate.Verdict.Accept)
    }

    @Test
    fun versionNegotiatorPersistsPerMacAndDowngradesOnFailure() {
        val store = MemoryStore()
        val neg = GaiaVersionNegotiator(store)
        val macA = "AA:BB:CC:00:00:01"
        val macB = "AA:BB:CC:00:00:02"

        // MAC A: 首次尝试 v4 失败 -> 降级 v3 -> 握手成功并按 MAC 保存
        assertEquals(4, neg.beginSession(macA, manualPolicy = 0))
        val down = neg.onHandshakeFailure("timeout")
        assertTrue(down is GaiaVersionNegotiator.DowngradeResult.TryVersion)
        assertEquals(3, (down as GaiaVersionNegotiator.DowngradeResult.TryVersion).ver)
        assertEquals(3, neg.versionFor(768, manualPolicy = 0))
        neg.onHandshakeSuccess(macA, responseFrameVer = 3, manualPolicy = 0)

        // MAC A 下次连接直接沿用保存的 v3，且不再混发 v4
        assertEquals(3, neg.beginSession(macA, manualPolicy = 0))
        assertEquals(3, neg.versionFor(519, manualPolicy = 0))

        // MAC B 独立协商，不受 MAC A 影响，v4 握手成功保存 v4 分层
        assertEquals(4, neg.beginSession(macB, manualPolicy = 0))
        neg.onHandshakeSuccess(macB, responseFrameVer = 4, manualPolicy = 0)
        assertEquals(4, neg.versionFor(519, manualPolicy = 0))
        assertEquals(3, neg.versionFor(560, manualPolicy = 0))

        // MAC B 运行期若 v4 查询被拒 -> 自动降级该 MAC 到统一 v3 并持久化
        assertTrue(neg.onVendor27V4Rejected(macB))
        assertEquals(3, neg.versionFor(519, manualPolicy = 0))

        // 两版本均失败 -> 明确返回 Failed
        assertEquals(4, neg.beginSession("FF:EE:DD:CC:BB:AA", manualPolicy = 0))
        assertTrue(neg.onHandshakeFailure("t1") is GaiaVersionNegotiator.DowngradeResult.TryVersion)
        assertTrue(neg.onHandshakeFailure("t2") is GaiaVersionNegotiator.DowngradeResult.Failed)
    }

    @Test
    fun parsesMacBytesRoundTrip() {
        val b = GaiaClient.macBytes("AA:BB:CC:01:02:FF")!!
        assertEquals("AA:BB:CC:01:02:FF", GaiaClient.macStr(b, 0))
        assertNull(GaiaClient.macBytes("invalid-mac"))
    }
}
