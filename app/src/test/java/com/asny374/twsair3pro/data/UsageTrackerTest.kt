package com.asny374.twsair3pro.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
        // 左耳用 2 小时掉 10% (5%/h)，右耳用 30 分钟掉 10% (20%/h) => sessionRate 应取 20%/h 而非 10%/2h=5%/h
        val s = UsageTracker.Session(
            disMsL = 7_200_000L,
            dropL = 10,
            disMsR = 1_800_000L,
            dropR = 10
        )
        assertEquals(20.0, UsageTracker.sessionRate(s), 0.01)
    }

    @Test
    fun encodeDecodePreservesPerModeDischargingTimesAndSupportsLegacyLines() {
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
            disAncMsR = longArrayOf(2100L, 2200L, 2300L)
        )
        val decoded = UsageTracker.dec(UsageTracker.enc(s))
        assertNotNull(decoded)
        assertEquals(1100L, decoded!!.disAncMsL[0])
        assertEquals(2300L, decoded.disAncMsR[2])

        // 兼容旧版 23 列格式
        val legacyLine = "100,200,100,90,88,70,80,78,65,1000,2000,3000,3,2,1,4,1,1,5000,6000,6,6,手动断开"
        val legacy = UsageTracker.dec(legacyLine)
        assertNotNull(legacy)
        assertEquals(5000L, legacy!!.disMsL)
        assertEquals(0L, legacy.disAncMsL[0])
    }
}
