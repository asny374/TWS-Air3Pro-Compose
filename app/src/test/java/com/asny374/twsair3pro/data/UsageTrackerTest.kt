package com.asny374.twsair3pro.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UsageTrackerTest {

    @Test
    fun historyAndEstimatesAreIsolatedByNormalizedDeviceAddress() {
        val a = "aa:bb:cc:dd:ee:ff"
        val b = "bb:bb:cc:dd:ee:ff"
        val storage = mutableMapOf<String, String>()
        for (field in listOf("usageSessions", "usageCharges", "usageCaseSamples")) {
            storage[UsageTracker.historyKey(field, a)] = field
            assertEquals(field, storage[UsageTracker.historyKey(field, " " + a.uppercase())])
            assertFalse(storage.containsKey(UsageTracker.historyKey(field, b)))
            assertEquals(field, UsageTracker.historyKey(field, "")) // legacy unscoped history
        }
        assertEquals(3, storage.size)

        val history = UsageTracker.Session(disMsL = 3_600_000L, dropL = 10)
        storage[UsageTracker.historyKey("usageSessions", a)] = UsageTracker.enc(history)
        fun rate(mac: String): Double {
            val saved = storage[UsageTracker.historyKey("usageSessions", mac)]
            val sessions = listOfNotNull(saved?.let(UsageTracker::dec))
            return UsageTracker.computeRatePerHour(sessions, left = true, mode = -1)
        }
        assertEquals(10.0, rate(a), 0.01)
        assertEquals(-1.0, rate(b), 0.01)
    }

    @Test
    fun resetRemovesEveryChargeSourceAndPreventsReusingRetainedHistory() {
        val last = UsageTracker.Session(end = 10_000L, eL = 20, eR = 25)
        val persisted = mutableMapOf(
            "usageBaselineEnd" to last.end, "usagePendingChargeFrom" to last.end,
            "usagePendingCaseFrom" to last.end, "usagePendingChargeL" to 20L,
            "usagePendingChargeR" to 25L, "usagePendingChargeCase" to 40L
        )
        for (k in 0..2) {
            persisted["usageChgStart$k"] = 5_000L
            persisted["usageChgFrom$k"] = 10L
        }
        assertTrue(UsageTracker.eligibleBaseline(last, persisted.getValue("usageBaselineEnd")))
        assertFalse(UsageTracker.eligibleBaseline(last, last.end - 1L))
        UsageTracker.removeBaselines { persisted.remove(it) }
        assertTrue(persisted.isEmpty())
        assertFalse(UsageTracker.eligibleBaseline(last, persisted["usageBaselineEnd"] ?: 0L))
        assertFalse(UsageTracker.eligibleBaseline(null, last.end))
    }

    @Test
    fun perModeRateUsesDischargingDenominatorNotTotalAncTime() {
        val s = UsageTracker.Session(
            start = 1000L,
            end = 1000L + 3_600_000L,
            activeMs = 3_600_000L,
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
    fun dischargeIntervalSkipsBatteryRiseAndAbnormalDropWithoutInflatingDenominator() {
        val s = UsageTracker.Session(
            ancSegMode = 0,
            lastL = 80,
            lastR = 80,
            lastChargeBits = 0
        )
        // 1. Battery went UP (80 -> 85, e.g. charged in between): MUST NOT add dt to disMs!
        UsageTracker.recordDischargeInterval(s, l = 85, r = 80, chargeBits = 0, dt = 300_000L, pureAncMode = true)
        assertEquals(0L, s.disMsL)
        assertEquals(0L, s.disAncMsL[0])
        assertEquals(0, s.dropL)
        // Right ear stayed flat (d=0): counts dt cleanly
        assertEquals(300_000L, s.disMsR)

        // 2. Abnormal >20% jump (80 -> 50): MUST NOT add dt OR drop!
        UsageTracker.recordDischargeInterval(s, l = 50, r = 50, chargeBits = 0, dt = 300_000L, pureAncMode = true)
        assertEquals(0L, s.disMsL)
        assertEquals(0, s.dropL)
        assertEquals(300_000L, s.disMsR)
        assertEquals(0, s.dropR)

        // 3. Normal 5% discharge (80 -> 75): counts both dt and drop
        UsageTracker.recordDischargeInterval(s, l = 75, r = 75, chargeBits = 0, dt = 300_000L, pureAncMode = true)
        assertEquals(300_000L, s.disMsL)
        assertEquals(300_000L, s.disAncMsL[0])
        assertEquals(5, s.dropL)
        assertEquals(5, s.dropAncL[0])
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
        assertTrue(UsageTracker.shouldUseCaseBaseline(40, end - 10 * 60_000L, end))
        assertFalse(UsageTracker.shouldUseCaseBaseline(40, end - 45 * 60_000L, end))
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
