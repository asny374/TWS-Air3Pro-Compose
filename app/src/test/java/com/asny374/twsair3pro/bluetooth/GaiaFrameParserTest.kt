package com.asny374.twsair3pro.bluetooth

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GaiaFrameParserTest {

    private class MemoryStore : GaiaVersionNegotiator.Store {
        private val ints = mutableMapOf<String, Int>()
        private val longs = mutableMapOf<String, Long>()
        override fun getInt(key: String, def: Int): Int = ints[key] ?: def
        override fun putInt(key: String, value: Int) { ints[key] = value }
        override fun getLong(key: String, def: Long): Long = longs[key] ?: def
        override fun putLong(key: String, value: Long) { longs[key] = value }
        override fun remove(key: String) {
            ints.remove(key)
            longs.remove(key)
        }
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
    fun repeatedForcedQueriesKeepTheirOwnVersionAndCancellationIdentity() {
        val queries = PendingQueries()
        val key = "3:519:"
        val first = queries.enqueue(key, 100L, 4, force = false)!!
        assertNull(queries.enqueue(key, 200L, 4, force = false))
        val cancelled = queries.enqueue(key, 250L, 4, force = true)!!
        queries.enqueue(key, 300L, 4, force = true)
        queries.enqueue(key, 350L, 3, force = true)
        queries.drop(cancelled)
        assertNull(queries.takeVersion("2:519:"))
        assertEquals(first.version, queries.takeVersion(key))
        assertEquals(4, queries.takeVersion(key))
        assertEquals(3, queries.takeVersion(key))
        assertNull(queries.takeVersion(key))
        queries.enqueue(key, 400L, 4, force = false)
        queries.enqueue(key, 2_400L, 3, force = false)
        assertEquals(3, queries.takeVersion(key))
        queries.clear()
        assertNull(queries.takeVersion(key))
    }

    @Test
    fun v3RepliesToV4QueriesResetOrTriggerRuntimeDowngrade() {
        val neg = GaiaVersionNegotiator(MemoryStore())
        val mac = "AA:BB:CC:DD:EE:FF"
        neg.beginSession(mac, manualPolicy = 0)
        assertTrue(neg.onHandshakeSuccess(mac, responseFrameVer = 3))

        fun query(cmd: Int, status: Int): Boolean {
            val sent = neg.versionFor(cmd)
            val data = if (status == 0) byteArrayOf(0, 81, 75, 90) else byteArrayOf(status.toByte())
            val raw = buildFrame(3, 0, 27, cmd or 0x8000, data)
            val frame = GaiaClient.extractFramesDetailed(raw).frames.single()
            assertTrue(GaiaInboundGate.validate(
                frame.ver, frame.vendor, frame.cmd, frame.payload, true, neg.allowedInboundVersions(true)
            ) is GaiaInboundGate.Verdict.Accept)
            return neg.onQueryResponse(frame.cmd and 0x7FFF, sent, frame.payload[0].toInt() != 0)
        }

        assertEquals(4, neg.versionFor(519))
        assertFalse(query(514, 5))
        assertFalse(query(519, 0)) // v3 成功响应清零
        assertFalse(query(515, 5))
        assertFalse(neg.onQueryResponse(519, null, failed = false)) // 未配对的通知不能清零
        assertFalse(neg.onQueryResponse(514, 3, failed = true))
        val queuedVersion = neg.versionFor(516)
        assertTrue(query(519, 5))
        assertEquals(3, neg.versionFor(519))
        assertTrue(neg.onQueryResponse(516, queuedVersion, failed = true))
        assertFalse(query(519, 5)) // v3 重查失败不再循环补查
        assertFalse(neg.loadProfile(mac).layeredV4Queries)
    }

    @Test
    fun recoversAfterBadChecksumFakeVendorAndImplausibleLenHeader() {
        val fakeBadVendor = byteArrayOf(0xFF.toByte(), 0x03, 0x00, 0xFF.toByte(), 0x99.toByte(), 0x99.toByte(), 0x00, 0x01)
        // cmd=519 battery claiming len=255 exceeds maxPlausiblePayloadLen(32) -> immediately rejected as fake header
        val fakeStallHeader = byteArrayOf(0xFF.toByte(), 0x03, 0x00, 0xFF.toByte(), 0x00, 0x1B, 0x02, 0x07)
        val badChecksum = buildFrame(3, 1, 27, 560, byteArrayOf(0, 0, 4, 0)).also {
            it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x55).toByte()
        }
        val badVersion = buildFrame(2, 0, 27, 519, byteArrayOf(0, 80, 75, 90, 0))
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
    fun fragmentedLongFrameWithEmbeddedFrameLikeBytesIsNotFalselyKilled() {
        // Real cmd=548 payload that happens to contain an embedded frame-like byte sequence
        val embeddedFake = buildFrame(3, 0, 27, 519 or 0x8000, byteArrayOf(0, 1, 1, 1, 0))
        val payload = byteArrayOf(0, 0, 40) + "{\"V\":\"1.2.3\"}".toByteArray() + embeddedFake + "tail-bytes".toByteArray()
        val full548 = buildFrame(3, 0, 27, 548, payload)
        // First RFCOMM chunk cuts off the last 5 bytes of the real 548 frame
        val part1 = full548.copyOf(full548.size - 5)

        val res1 = GaiaClient.extractFramesDetailed(part1)
        // Must wait for remaining bytes instead of skipping real header and emitting the embedded fake 519!
        assertEquals(0, res1.frames.size)
        assertEquals(0, res1.consumed)

        // Once remaining bytes arrive, full 548 frame parses cleanly
        val res2 = GaiaClient.extractFramesDetailed(full548)
        assertEquals(1, res2.frames.size)
        assertEquals(548, res2.frames[0].cmd)
        assertEquals(full548.size, res2.consumed)
    }

    @Test
    fun inboundGateEnforcesHandshakeNegotiatedVersionAndNonEmptyPayloads() {
        // Pre-handshake blocks everything except valid 768
        assertTrue(GaiaInboundGate.validate(4, 27, 519 or 0x8000, byteArrayOf(0, 80, 75, 90, 0), handshakeOk = false) is GaiaInboundGate.Verdict.Reject)
        assertTrue(GaiaInboundGate.validate(4, 10, 768 or 0x8000, byteArrayOf(0), handshakeOk = false) is GaiaInboundGate.Verdict.Reject)
        assertTrue(GaiaInboundGate.validate(4, 10, 768 or 0x8000, byteArrayOf(0, 4), handshakeOk = false) is GaiaInboundGate.Verdict.Accept)

        // Post-handshake enforces negotiated allowedVersions (e.g., unified v3 rejects v4)
        assertTrue(
            GaiaInboundGate.validate(4, 27, 519 or 0x8000, byteArrayOf(0, 80, 75, 90, 0), handshakeOk = true, allowedVersions = setOf(3))
                is GaiaInboundGate.Verdict.Reject
        )
        assertTrue(
            GaiaInboundGate.validate(3, 27, 519 or 0x8000, byteArrayOf(0, 80, 75, 90, 0), handshakeOk = true, allowedVersions = setOf(3))
                is GaiaInboundGate.Verdict.Accept
        )

        // Empty payload responses must be rejected (cannot refresh heartbeat)
        assertTrue(GaiaInboundGate.validate(3, 27, 539 or 0x8000, ByteArray(0), handshakeOk = true) is GaiaInboundGate.Verdict.Reject)
        assertTrue(GaiaInboundGate.validate(3, 27, 585 or 0x8000, ByteArray(0), handshakeOk = true) is GaiaInboundGate.Verdict.Reject)
        assertTrue(GaiaInboundGate.validate(3, 27, 304 or 0x8000, ByteArray(0), handshakeOk = true) is GaiaInboundGate.Verdict.Reject)
        assertTrue(GaiaInboundGate.validate(3, 27, 304 or 0x8000, byteArrayOf(0), handshakeOk = true) is GaiaInboundGate.Verdict.Accept)
    }

    @Test
    fun versionNegotiatorRequiresThresholdSupportsTtlResetAndSnapshotsManualPolicy() {
        val store = MemoryStore()
        val neg = GaiaVersionNegotiator(store)
        val macA = "AA:BB:CC:00:00:01"
        val macB = "AA:BB:CC:00:00:02"
        val t0 = 10_000_000L

        // MAC A: v4 handshake timeout -> v3 -> saved per MAC
        assertEquals(4, neg.beginSession(macA, manualPolicy = 0, now = t0))
        val down = neg.onHandshakeFailure("timeout")
        assertTrue(down is GaiaVersionNegotiator.DowngradeResult.TryVersion)
        assertEquals(3, (down as GaiaVersionNegotiator.DowngradeResult.TryVersion).ver)
        assertTrue(neg.onHandshakeSuccess(macA, responseFrameVer = 3))

        assertEquals(3, neg.beginSession(macA, manualPolicy = 0, now = t0))
        assertEquals(3, neg.versionFor(519))
        assertEquals(setOf(3), neg.allowedInboundVersions(handshakeOk = true))

        // MAC B: v4 handshake succeeds; a SINGLE transient 519 error does NOT permanently downgrade!
        assertEquals(4, neg.beginSession(macB, manualPolicy = 0, now = t0))
        assertTrue(neg.onHandshakeSuccess(macB, responseFrameVer = 4))
        assertEquals(4, neg.versionFor(519))
        assertFalse(neg.onVendor27V4Rejected(macB, now = t0 + 1000L))
        assertEquals(4, neg.versionFor(519))

        // A valid v4 response resets consecutive reject count
        neg.onVendor27V4Success()
        assertFalse(neg.onVendor27V4Rejected(macB, now = t0 + 2000L))
        // Second consecutive v4 reject triggers downgrade with 7-day TTL
        assertTrue(neg.onVendor27V4Rejected(macB, now = t0 + 3000L))
        assertEquals(3, neg.versionFor(519))

        // Within 7 days, reconnect keeps v3; after 7 days TTL, auto re-probes v4 layered!
        assertEquals(4, neg.beginSession(macB, manualPolicy = 0, now = t0 + 100_000L))
        assertEquals(3, neg.versionFor(519))
        assertEquals(4, neg.beginSession(macB, manualPolicy = 0, now = t0 + GaiaVersionNegotiator.DOWNGRADE_TTL_MS + 5_000L))
        assertEquals(4, neg.versionFor(519))

        // Manual policy is snapshotted per session (mid-session policy edits don't mutate in-flight queries)
        assertEquals(4, neg.beginSession(macB, manualPolicy = 1, now = t0))
        assertEquals(3, neg.versionFor(519))

        // Explicit profile clear resets saved v3 back to v4 probe
        neg.clearProfile(macA)
        assertEquals(4, neg.beginSession(macA, manualPolicy = 0, now = t0))

        // Both versions failing returns Failed
        assertEquals(4, neg.beginSession("FF:EE:DD:CC:BB:AA", manualPolicy = 0, now = t0))
        assertTrue(neg.onHandshakeFailure("t1") is GaiaVersionNegotiator.DowngradeResult.TryVersion)
        assertTrue(neg.onHandshakeFailure("t2") is GaiaVersionNegotiator.DowngradeResult.Failed)
    }

    @Test
    fun parsesRealIqooAir3ProV4HandshakeWithV3ReplyAndZeroPayloadTimeSync() {
        // 真机抓包：手机发 v4 768，耳机正常回 v3 768（FF 03 00 04 00 0A 83 00 00 03 03 01）
        val realReply = byteArrayOf(
            0xFF.toByte(), 0x03, 0x00, 0x04,
            0x00, 0x0A, 0x83.toByte(), 0x00,
            0x00, 0x03, 0x03, 0x01
        )
        val res = GaiaClient.extractFramesDetailed(realReply)
        assertEquals(1, res.frames.size)
        val frame = res.frames[0]
        assertEquals(3, frame.ver)
        assertEquals(10, frame.vendor)
        assertEquals(768 or 0x8000, frame.cmd)

        val store = MemoryStore()
        val neg = GaiaVersionNegotiator(store)
        val mac = "AA:BB:CC:DD:F2:18"
        assertEquals(4, neg.beginSession(mac, manualPolicy = 0))
        // 入站门禁放行握手前 v3 768 回包
        assertTrue(
            GaiaInboundGate.validate(frame.ver, frame.vendor, frame.cmd, frame.payload, handshakeOk = false, neg.allowedInboundVersions(false))
                is GaiaInboundGate.Verdict.Accept
        )
        // 协商器接受 v4 握手收到的 v3 回包，保留出站 v4 并放行入站 v3/v4
        assertTrue(neg.onHandshakeSuccess(mac, responseFrameVer = frame.ver))
        assertEquals(4, neg.versionFor(768))
        assertEquals(4, neg.versionFor(519))
        assertEquals(setOf(3, 4), neg.allowedInboundVersions(handshakeOk = true))

        // 耳机主动时间同步请求 0x8509 (cmd=1289) 的 0 字节载荷在握手后必须放行
        assertTrue(
            GaiaInboundGate.validate(3, 27, 0x8509, ByteArray(0), handshakeOk = true, neg.allowedInboundVersions(true))
                is GaiaInboundGate.Verdict.Accept
        )
    }

    @Test
    fun handshakeV3DowngradeExpiresAfterTtlAndHandlesLegacyRecords() {
        val store = MemoryStore()
        val neg = GaiaVersionNegotiator(store)
        val mac = "AA:BB:CC:DD:00:99"
        val t0 = 50_000_000L

        // 1. v4 握手失败降级到 v3 并成功 -> 记录降级时间，7 天内直接 v3
        assertEquals(4, neg.beginSession(mac, manualPolicy = 0, now = t0))
        assertTrue(neg.onHandshakeFailure("timeout") is GaiaVersionNegotiator.DowngradeResult.TryVersion)
        assertTrue(neg.onHandshakeSuccess(mac, responseFrameVer = 3, now = t0))
        assertEquals(3, neg.beginSession(mac, manualPolicy = 0, now = t0 + 3 * 24 * 3600_000L))

        // 手动策略（强制 v3）即使超过 TTL 也不触发重探
        val afterTtl = t0 + GaiaVersionNegotiator.HANDSHAKE_DOWNGRADE_TTL_MS + 1_000L
        assertEquals(3, neg.beginSession(mac, manualPolicy = 1, now = afterTtl))

        // 2. 过期后自动先试 v4；若仍失败降回 v3 则刷新时间戳，7 天内不再重探（且同次连接不反复横跳）
        assertEquals(4, neg.beginSession(mac, manualPolicy = 0, now = afterTtl))
        val retryDown = neg.onHandshakeFailure("still v3 only")
        assertTrue(retryDown is GaiaVersionNegotiator.DowngradeResult.TryVersion)
        assertEquals(3, (retryDown as GaiaVersionNegotiator.DowngradeResult.TryVersion).ver)
        assertTrue(neg.onHandshakeSuccess(mac, responseFrameVer = 3, now = afterTtl))
        assertEquals(3, neg.beginSession(mac, manualPolicy = 0, now = afterTtl + 2 * 24 * 3600_000L))

        // 3. 再次过期后重探 v4 成功 -> 清除降级记录，档案恢复 v4
        val afterTtl2 = afterTtl + GaiaVersionNegotiator.HANDSHAKE_DOWNGRADE_TTL_MS + 1_000L
        assertEquals(4, neg.beginSession(mac, manualPolicy = 0, now = afterTtl2))
        assertTrue(neg.onHandshakeSuccess(mac, responseFrameVer = 4, now = afterTtl2))
        assertEquals(4, neg.beginSession(mac, manualPolicy = 0, now = afterTtl2 + 1_000L))
        assertEquals(4, neg.versionFor(519))

        // 4. 旧档案（仅存 hs=3 无时间戳）-> 视为已过期，重探 v4 一次不崩
        val legacyMac = "11:22:33:44:55:66"
        store.putInt("protoHsVer_$legacyMac", 3)
        assertEquals(4, neg.beginSession(legacyMac, manualPolicy = 0, now = t0))
    }

    @Test
    fun handshakeV3TtlCountsFromTheDowngradeNotFromTheLastConnection() {
        val day = 24 * 3600_000L
        val t0 = 1_000_000_000L
        val mac = "AA:BB:CC:DD:EE:01"
        val neg = GaiaVersionNegotiator(MemoryStore())
        assertEquals(4, neg.beginSession(mac, manualPolicy = 0, now = t0))
        neg.onHandshakeFailure("timeout")
        assertTrue(neg.onHandshakeSuccess(mac, responseFrameVer = 3, now = t0))

        // 每天都连一次：7 天内沿用 v3，这些连接不能把到期时间往后推
        for (d in 1..6) {
            assertEquals(3, neg.beginSession(mac, manualPolicy = 0, now = t0 + d * day))
            assertTrue(neg.onHandshakeSuccess(mac, responseFrameVer = 3, now = t0 + d * day))
        }
        // 手动统一 v3 的连接同样没有试过 v4
        assertEquals(3, neg.beginSession(mac, manualPolicy = 1, now = t0 + 7 * day))
        assertTrue(neg.onHandshakeSuccess(mac, responseFrameVer = 3, now = t0 + 7 * day))

        assertEquals(4, neg.beginSession(mac, manualPolicy = 0, now = t0 + 7 * day))
    }

    @Test
    fun downgradeRecordsFromTheFutureAreTreatedAsExpired() {
        val t0 = 1_000_000_000_000L
        val earlier = t0 - 365 * 24 * 3600_000L

        val hsMac = "AA:BB:CC:DD:EE:02"
        val hs = GaiaVersionNegotiator(MemoryStore())
        hs.beginSession(hsMac, manualPolicy = 0, now = t0)
        hs.onHandshakeFailure("timeout")
        assertTrue(hs.onHandshakeSuccess(hsMac, responseFrameVer = 3, now = t0))
        // 系统时间被回拨后重探 v4，而不是等到时间重新追上记录
        assertEquals(4, hs.beginSession(hsMac, manualPolicy = 0, now = earlier))

        val layeredMac = "AA:BB:CC:DD:EE:03"
        val layered = GaiaVersionNegotiator(MemoryStore())
        layered.beginSession(layeredMac, manualPolicy = 0, now = t0)
        assertTrue(layered.onHandshakeSuccess(layeredMac, responseFrameVer = 3, now = t0))
        repeat(GaiaVersionNegotiator.V4_REJECT_THRESHOLD) { layered.onVendor27V4Rejected(layeredMac, now = t0) }
        assertEquals(3, layered.versionFor(519))
        layered.beginSession(layeredMac, manualPolicy = 0, now = earlier)
        assertEquals(4, layered.versionFor(519))
    }

    @Test
    fun parsesMacBytesRoundTrip() {
        val b = GaiaClient.macBytes("AA:BB:CC:01:02:FF")!!
        assertEquals("AA:BB:CC:01:02:FF", GaiaClient.macStr(b, 0))
        assertNull(GaiaClient.macBytes("invalid-mac"))
    }
}
