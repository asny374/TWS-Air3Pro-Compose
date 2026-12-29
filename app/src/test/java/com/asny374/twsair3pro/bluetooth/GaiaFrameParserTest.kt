package com.asny374.twsair3pro.bluetooth

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GaiaFrameParserTest {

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
    fun parsesValidFrameAndRecoversAfterFakeSofHeader() {
        // 假帧头：FF 03 00 FF 99 99 ...（非法 vendor=0x9999，长度声明 255，不应堵死后续有效帧）
        val fakeHeader = byteArrayOf(0xFF.toByte(), 0x03, 0x00, 0xFF.toByte(), 0x99.toByte(), 0x99.toByte(), 0x00, 0x01)
        val valid = buildFrame(4, 0, 27, 519 or 0x8000, byteArrayOf(0, 80, 75, 90, 0))
        val stream = fakeHeader + valid

        val (frames, consumed) = GaiaClient.extractFrames(stream)
        assertEquals(1, frames.size)
        assertEquals(27, frames[0].vendor)
        assertEquals(519 or 0x8000, frames[0].cmd)
        assertArrayEquals(byteArrayOf(0, 80, 75, 90, 0), frames[0].payload)
        assertEquals(stream.size, consumed)
    }

    @Test
    fun validatesChecksumWhenFlagBit0Set() {
        val good = buildFrame(3, 1, 27, 560, byteArrayOf(0, 0, 4, 0))
        val bad = good.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x55).toByte() }

        val (goodFrames, _) = GaiaClient.extractFrames(good)
        assertEquals(1, goodFrames.size)

        val (badFrames, _) = GaiaClient.extractFrames(bad)
        assertEquals(0, badFrames.size)
    }

    @Test
    fun parsesMacBytesRoundTrip() {
        val b = GaiaClient.macBytes("AA:BB:CC:01:02:FF")!!
        assertEquals("AA:BB:CC:01:02:FF", GaiaClient.macStr(b, 0))
        assertNull(GaiaClient.macBytes("invalid-mac"))
    }
}
