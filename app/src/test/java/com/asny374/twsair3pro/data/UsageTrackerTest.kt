package com.asny374.twsair3pro.data

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UsageTrackerTest {

    // JVM 测试只模拟迁移和充电推断用到的接口，apply 时才提交这批编辑。
    private fun preferences(values: MutableMap<String, Any>): SharedPreferences {
        val edits = mutableMapOf<String, Any?>()
        return Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(SharedPreferences::class.java, SharedPreferences.Editor::class.java)
        ) { proxy, method, args ->
            when (method.name) {
                "getString", "getLong", "getInt", "getBoolean" -> values[args[0]] ?: args[1]
                "edit" -> proxy
                "putString", "putLong", "putInt", "putBoolean" -> proxy.also { edits[args[0] as String] = args[1] }
                "remove" -> proxy.also { edits[args[0] as String] = null }
                "apply" -> {
                    edits.forEach { (k, v) -> if (v == null) values.remove(k) else values[k] = v }
                    edits.clear()
                }
                else -> error("Unexpected call: ${method.name}")
            }
        } as SharedPreferences
    }

    @Test
    fun legacyHistoryAndReminderCooldownFollowKnownOwnerOnly() {
        val a = "AA:BB:CC:DD:EE:FF"
        val b = "BB:BB:CC:DD:EE:FF"
        for (ownerKey in listOf(null, "lastMac", "cacheMac")) {
            val values = mutableMapOf<String, Any>(
                "targetMac" to b, "usageSessions" to "legacy", "usageLowRemindAt" to 123L
            )
            if (ownerKey != null) values[ownerKey] = a
            val prefs = preferences(values)
            val ed = prefs.edit()
            UsageTracker.migrateLegacyHistory(prefs, ed)
            ed.apply()

            val owner = if (ownerKey == null) "" else a
            assertEquals("legacy", values[UsageTracker.historyKey("usageSessions", owner)])
            assertEquals(123L, values[UsageTracker.historyKey("usageLowRemindAt", owner)])
            assertFalse(UsageTracker.historyKey("usageSessions", b) in values)
            assertFalse(UsageTracker.historyKey("usageLowRemindAt", b) in values)
            assertEquals(ownerKey == null, "usageSessions" in values)
        }
    }

    @Test
    fun failedSwitchDoesNotExposePreviousHistoryAsTheTargetDevice() {
        val a = "AA:BB:CC:DD:EE:01"
        val b = "AA:BB:CC:DD:EE:02"
        val values = mutableMapOf<String, Any>("usageDevice" to a, "targetMac" to b, "lastMac" to a)
        val p = preferences(values)
        val pageOwner = UsageTracker.statsOwner(p, a.lowercase())
        assertEquals(a, pageOwner)
        assertNull(UsageTracker.statsOwner(p, b))
        assertEquals(a, UsageTracker.statsOwner(p, ""))

        // 握手完成后再切换归属，已打开的 A 页面也不能导出 B 的数据。
        values["usageDevice"] = b
        assertEquals(b, UsageTracker.statsOwner(p, b))
        assertNull(UsageTracker.statsOwner(p, pageOwner!!))
    }

    @Test
    fun legacyStatsOnlyFollowKnownOwnerAndNeverThePendingTarget() {
        val values = mutableMapOf<String, Any>("targetMac" to "BB")
        val p = preferences(values)
        assertNull(UsageTracker.statsOwner(p, "BB"))
        assertEquals("", UsageTracker.statsOwner(p, ""))
        values["cacheMac"] = "aa"
        assertEquals("AA", UsageTracker.statsOwner(p, "AA"))
        assertNull(UsageTracker.statsOwner(p, "BB"))
        values["lastMac"] = "CC"
        assertEquals("CC", UsageTracker.statsOwner(p, "CC"))
        assertNull(UsageTracker.statsOwner(p, "AA"))
    }

    @Test
    fun shortSessionCannotInferTheSameChargeTwice() {
        val last = UsageTracker.Session(end = 10_000L, eL = 20, eR = 25, eCase = 30, eCaseAt = 9_000L)
        val prefs = preferences(mutableMapOf("usageBaselineEnd" to last.end))
        fun eligible() = UsageTracker.eligibleBaseline(last, prefs.getLong("usageBaselineEnd", 0L))
        assertTrue(eligible())
        UsageTracker.inferCharge(prefs.edit(), last)
        assertEquals(last.end, prefs.getLong("usagePendingChargeFrom", 0L))
        assertEquals(last.eL, prefs.getInt("usagePendingChargeL", -1))
        assertEquals(last.eCaseAt, prefs.getLong("usagePendingCaseFrom", 0L))
        // 耳机首帧已结算，但盒电量尚未到达。本次连接不足一分钟，重连时仍是同一条历史。
        prefs.edit().remove("usagePendingChargeFrom").apply()
        assertFalse(eligible())
        assertEquals(last.eCase, prefs.getInt("usagePendingChargeCase", -1))
    }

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

    @Test
    fun standbyDetectionPausesTimerOnInCaseChargingOffEarAndDeadLink() {
        // 1. 链路不可用 -> 链路待机
        val dead = UsageTracker.evaluateStandby(
            usable = false, batL = 80, batR = 80, chargeBits = 0, wearRaw = 3, wearMonitor = 1
        )
        assertTrue(dead.first)
        assertEquals("链路待机", dead.second)

        // 2. 在线双耳均充电 -> 盒内充电
        val bothChg = UsageTracker.evaluateStandby(
            usable = true, batL = 80, batR = 85, chargeBits = 0x03, wearRaw = -1, wearMonitor = -1
        )
        assertTrue(bothChg.first)
        assertEquals("盒内充电", bothChg.second)

        // 3. 单耳在线且正在充电（另一耳未连接 -1）-> 盒内充电
        val singleChg = UsageTracker.evaluateStandby(
            usable = true, batL = 80, batR = -1, chargeBits = 0x01, wearRaw = -1, wearMonitor = -1
        )
        assertTrue(singleChg.first)
        assertEquals("盒内充电", singleChg.second)

        // 4. 左耳充电但右耳在用 -> 非待机
        val oneUsed = UsageTracker.evaluateStandby(
            usable = true, batL = 80, batR = 80, chargeBits = 0x01, wearRaw = 2, wearMonitor = 1
        )
        assertFalse(oneUsed.first)

        // 5. 入耳检测未关闭且 wearRaw == 0 -> 离耳待机
        val offEar = UsageTracker.evaluateStandby(
            usable = true, batL = 80, batR = 80, chargeBits = 0, wearRaw = 0, wearMonitor = 1
        )
        assertTrue(offEar.first)
        assertEquals("离耳待机", offEar.second)

        // 6. 入耳检测关闭（wearMonitor == 0）时 wearRaw == 0 不应误判待机
        val wearOff = UsageTracker.evaluateStandby(
            usable = true, batL = 80, batR = 80, chargeBits = 0, wearRaw = 0, wearMonitor = 0
        )
        assertFalse(wearOff.first)

        // 7. 进入待机后 durationMs 与 totalAncMs 均冻结，不再随墙钟增长
        val s = UsageTracker.Session(
            start = 10_000L,
            end = 0L,
            activeMs = 60_000L,
            segStart = 100_000L,
            ancMs = longArrayOf(30_000L, 0L, 0L),
            ancSegStart = 100_000L,
            ancSegMode = 0,
            inStandby = true,
            standbyReason = "离耳待机"
        )
        assertEquals(60_000L, s.durationMs(now = 500_000L))
        assertEquals(30_000L, s.totalAncMs(mode = 0, now = 500_000L))
    }

    @Test
    fun crashRecoveryDoesNotDoubleCountStandbyAndIsIdempotent() {
        val t0 = 1_000_000L
        val tenMin = 10 * 60_000L
        val twoHours = 2 * 3_600_000L

        // 2.1 验收 A：使用 10 分钟 -> 待机 2 小时 -> 进程被杀恢复：activeMs 和 ancMs 仅计入 10 分钟使用段
        val standbySession = UsageTracker.Session(
            start = t0,
            end = 0L,
            activeMs = tenMin,
            ancMs = longArrayOf(tenMin, 0L, 0L),
            segStart = t0 + tenMin,
            ancSegStart = 0L,
            ancSegMode = 0,
            inStandby = true,
            standbyReason = "盒内充电"
        )
        val standbyValues = mutableMapOf<String, Any>(
            "usageCur" to UsageTracker.enc(standbySession),
            "usageCurSegStart" to (t0 + tenMin),
            "usageCurAncMode" to 0,
            "usageCurAncStart" to 0L,
            "usageCurStandby" to true,
            "usageCurSeen" to (t0 + tenMin + twoHours)
        )
        val standbyPrefs = preferences(standbyValues)
        val ed1 = standbyPrefs.edit()
        val recoveredStandby = UsageTracker.recoverPersistedSession(standbyPrefs, ed1)
        ed1.apply()
        assertNotNull(recoveredStandby)
        assertEquals(tenMin, recoveredStandby!!.activeMs)
        assertEquals(tenMin, recoveredStandby.ancMs[0])
        assertFalse(recoveredStandby.inStandby)
        // 幂等验证：再次恢复不会二次累加
        val ed1b = standbyPrefs.edit()
        assertEquals(null, UsageTracker.recoverPersistedSession(standbyPrefs, ed1b))

        // 2.1 验收 B：非待机被杀恢复：只结算到 usageCurSeen，不多不少
        val activeSession = UsageTracker.Session(
            start = t0,
            end = 0L,
            activeMs = 0L,
            ancMs = longArrayOf(0L, 0L, 0L),
            segStart = t0,
            ancSegStart = t0,
            ancSegMode = 2,
            inStandby = false
        )
        val activeValues = mutableMapOf<String, Any>(
            "usageCur" to UsageTracker.enc(activeSession),
            "usageCurSegStart" to t0,
            "usageCurAncMode" to 2,
            "usageCurAncStart" to t0,
            "usageCurStandby" to false,
            "usageCurSeen" to (t0 + tenMin)
        )
        val activePrefs = preferences(activeValues)
        val ed2 = activePrefs.edit()
        val recoveredActive = UsageTracker.recoverPersistedSession(activePrefs, ed2)
        ed2.apply()
        assertNotNull(recoveredActive)
        assertEquals(tenMin, recoveredActive!!.activeMs)
        assertEquals(tenMin, recoveredActive.ancMs[2])

        // 2.1 验收 C：旧格式数据（30 列无待机字段、无 usageCurStandby 键）能正常解码不崩、结算至 seen 不虚增
        val legacyEncoded = "$t0,0,0,90,90,80,85,85,80,0,0,0,0,0,0,0,0,0,0,0,0,0,,0,0,0,0,0,0,0"
        val legacyValues = mutableMapOf<String, Any>(
            "usageCur" to legacyEncoded,
            "usageCurSegStart" to t0,
            "usageCurAncMode" to 1,
            "usageCurAncStart" to t0,
            "usageCurSeen" to (t0 + tenMin)
        )
        val legacyPrefs = preferences(legacyValues)
        val ed3 = legacyPrefs.edit()
        val recoveredLegacy = UsageTracker.recoverPersistedSession(legacyPrefs, ed3)
        ed3.apply()
        assertNotNull(recoveredLegacy)
        assertEquals(tenMin, recoveredLegacy!!.activeMs)
        assertEquals(tenMin, recoveredLegacy.ancMs[1])
    }

    @Test
    fun standbyAncUpdatesDoNotRestartAncTimerOrInflateDuration() {
        val t0 = 2_000_000L
        val s = UsageTracker.Session(
            start = t0,
            activeMs = 60_000L,
            ancMs = longArrayOf(60_000L, 0L, 0L),
            ancSegMode = 0,
            ancSegStart = 0L,
            inStandby = true,
            standbyReason = "盒内充电"
        )
        // 待机中收到 560 降噪切换回包：只更新模式记录，绝不开启 ancSegStart 计时
        UsageTracker.applyAncMode(s, mode = 2, now = t0 + 300_000L)
        assertEquals(2, s.ancSegMode)
        assertEquals(0L, s.ancSegStart)
        assertEquals(60_000L, s.ancMs[0])
        assertEquals(0L, s.ancMs[2])
        assertEquals(0L, s.totalAncMs(2, now = t0 + 900_000L))
    }

    @Test
    fun lowestUnchargedBatteryHandlesSingleEarChargingAndEmptyCsvReturnsBlank() {
        // 左耳在盒充电（bit0=1），右耳佩戴剩 12% 未充 -> 必须返回 12%，不吞低电量告警
        assertEquals(12, UsageTracker.lowestUnchargedBattery(l = 90, r = 12, chargeBits = 0x01))
        // 左右均 15%，仅右耳在充 -> 必须返回左耳 15%
        assertEquals(15, UsageTracker.lowestUnchargedBattery(l = 15, r = 15, chargeBits = 0x02))
        // 双耳都在充 -> 返回 -1（不报低电量）
        assertEquals(-1, UsageTracker.lowestUnchargedBattery(l = 10, r = 10, chargeBits = 0x03))
        // 无任何会话与充电记录 -> CSV 导出返回空串，避免导出空表头
        assertEquals("", UsageTracker.formatCsv(emptyList(), emptyList(), now = 1_000_000L))
        val nonEmpty = UsageTracker.formatCsv(listOf(UsageTracker.Session(start = 1000L, end = 61_000L, activeMs = 60_000L)), emptyList(), now = 61_000L)
        assertTrue(nonEmpty.contains("开始时间"))
    }
}
