package com.asny374.twsair3pro.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UsageTrackerTest {

    @Test
    fun perModeRateUsesDischargingDenominatorNotTotalAncTime() {
        val s = UsageTracker.Session(
            start = 1000L,
            end = 1000L + 3_600_000L,
            activeMs = 3_600_000L,
            // 降噪开启了 60 分钟（其中 30 分钟在充电），真实放电只有 30 分钟且掉电 5% => 真实耗电率应为 10%/h
            ancMs = longArrayOf(3_600_000L, 0L, 0L),
            disAncMsL = longArrayOf(1_800_000L, 0L, 0L),
            dropAncL = intArrayOf(5, 0, 0),
            disMsL = 1_800_000L,
            dropL = 5
        )
        val rate = UsageTracker.computeRatePerHour(listOf(s), left = true, mode = 0)
        assertEquals(10.0, rate, 0.01)
    }

    @Test
    fun sessionRateDoesNotMixLeftDurationWithRightDrop() {
        val s = UsageTracker.Session(
            disMsL = 7_200_000L,
            dropL = 10,
            disMsR = 1_800_000L,
            dropR = 10
        )
        assertEquals(20.0, UsageTracker.sessionRate(s), 0.01)
    }

    @Test
    fun staleCaseBatteryBaselineIsRejectedForInferredCharge() {
        val end = 10_000_000L
        // 断连前 10 分钟刚读到实时盒电量 -> 允许作为基线
        assertTrue(UsageTracker.shouldUseCaseBaseline(40, end - 10 * 60_000L, end))
        // 断连前 45 分钟的陈旧盒电量 -> 拒绝，防止误算充电记录
        assertFalse(UsageTracker.shouldUseCaseBaseline(40, end - 45 * 60_000L, end))
        // 无时间戳或无效电量 -> 拒绝
        assertFalse(UsageTracker.shouldUseCaseBaseline(40, 0L, end))
        assertFalse(UsageTracker.shouldUseCaseBaseline(-1, end - 1000L, end))
    }

    @Test
    fun encodeDecodePreservesDischargingTimesAndCaseTimestampAndSupportsLegacy() {
        val s = UsageTracker.Session(
            start = 100L,
            end = 200L,
            activeMs = 100L,
            sL = 90, sR = 88, sCase = 70,
            eL = 80, eR = 78, eCase = 65,
            ancMs = longArrayOf(1000L, 2000L, 3000L),
            dropAncL = intArrayOf(3, 2, 1),
            dropAncR = intArrayOf(4, 1, 1),
            disMsL = 5000L, disMsR = 6000L,
            dropL = 6, dropR = 6,
            reason = "手动断开",
            disAncMsL = longArrayOf(1100L, 1200L, 1300L),
            disAncMsR = longArrayOf(2100L, 2200L, 2300L),
            eCaseAt = 180L
        )
        val decoded = UsageTracker.dec(UsageTracker.enc(s))
        assertNotNull(decoded)
        assertEquals(1100L, decoded!!.disAncMsL[0])
        assertEquals(2300L, decoded.disAncMsR[2])
        assertEquals(180L, decoded.eCaseAt)

        // 兼容旧版 23 列格式与 29 列格式
        val legacy23 = "100,200,100,90,88,70,80,78,65,1000,2000,3000,3,2,1,4,1,1,5000,6000,6,6,手动断开"
        val d23 = UsageTracker.dec(legacy23)
        assertNotNull(d23)
        assertEquals(5000L, d23!!.disMsL)
        assertEquals(0L, d23.eCaseAt)

        val legacy29 = "$legacy23,10,20,30,40,50,60"
        val d29 = UsageTracker.dec(legacy29)
        assertNotNull(d29)
        assertEquals(60L, d29!!.disAncMsR[2])
        assertEquals(0L, d29.eCaseAt)
    }
}
