package com.asny374.twsair3pro.data

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 耳机使用记录（本地存储，每台最多 200 次会话 / 500 盒电量采样 / 100 次充电，保留 90 天）。
 * 审计加固：
 * 1. 分档耗电率使用真实「未充电放电时长」disAncMsL/disAncMsR 作分母，杜绝充电/单耳缺失拉低预测耗电率；
 * 2. 内存缓存 sessions/charges/caseSamples 并在读取时自动过滤 90 天过期记录，避免每帧重解析 SharedPreferences；
 * 3. 低电量提醒先校验通知权限与 NotificationManager 再消耗 2 小时冷却；
 * 4. saveCur 节流落盘（值变更或 >=30s 才写），减少后台磁盘写入。
 */
object UsageTracker {
    private const val MAX_SESSIONS = 200
    private const val MAX_SAMPLES = 500
    private const val MAX_CHARGES = 100
    private const val KEEP_MS = 90L * 24 * 3600 * 1000
    private const val MERGE_GAP_MS = 3 * 60 * 1000L
    private const val LOW_REMIND_COOLDOWN = 2 * 3600 * 1000L
    private const val LOW_REMIND_AT = "usageLowRemindAt"
    private const val DEVICE_KEY = "usageDevice"
    private const val BASELINE_END = "usageBaselineEnd"
    private const val HISTORY_PREFIX = "usageByDevice/"
    private val historyFields = listOf("usageSessions", "usageCharges", "usageCaseSamples")

    private fun prefs(c: Context): SharedPreferences =
        c.getSharedPreferences("tws", Context.MODE_PRIVATE)

    fun enabled(c: Context): Boolean = prefs(c).getBoolean("usageEnabled", true)

    internal fun historyKey(field: String, mac: String): String =
        if (mac.isBlank()) field else "$HISTORY_PREFIX${mac.trim().uppercase(Locale.US)}/$field"

    private fun historyKey(c: Context, field: String): String =
        historyKey(field, prefs(c).getString(DEVICE_KEY, null).orEmpty())

    // 连接开始时界面已经显示新设备，统计归属却要等握手成功才切换。
    // 冷启动还没有界面地址时，仍可离线查看上次设备的记录。
    internal fun statsOwner(p: SharedPreferences, displayedMac: String): String? {
        val owner = p.getString(DEVICE_KEY, null).orEmpty()
            .ifBlank { p.getString("lastMac", null).orEmpty() }
            .ifBlank { p.getString("cacheMac", null).orEmpty() }
            .trim().uppercase(Locale.US)
        return owner.takeIf { displayedMac.isBlank() || it.equals(displayedMac.trim(), ignoreCase = true) }
    }

    private val baselineKeys = buildList {
        add(BASELINE_END)
        add("usagePendingChargeFrom")
        add("usagePendingCaseFrom")
        add("usagePendingChargeL")
        add("usagePendingChargeR")
        add("usagePendingChargeCase")
        for (k in 0..2) {
            add("usageChgStart$k")
            add("usageChgFrom$k")
        }
    }

    internal fun removeBaselines(remove: (String) -> Unit) = baselineKeys.forEach(remove)

    private fun SharedPreferences.Editor.resetBaselines() = also { editor ->
        removeBaselines { editor.remove(it) }
    }

    private fun SharedPreferences.Editor.clearCurrentSession() =
        remove("usageCur").remove("usageCurSeen").remove("usageCurSegStart")
            .remove("usageCurAncMode").remove("usageCurAncStart")
            .remove("usageCurStandby").remove("usageCurStandbyReason")

    internal fun migrateLegacyHistory(p: SharedPreferences, ed: SharedPreferences.Editor) {
        // 删除配对后可能已无旧设备地址。保留无归属的原始记录，不能将其算到新耳机名下。
        val owner = p.getString("lastMac", null).orEmpty().ifBlank { p.getString("cacheMac", null).orEmpty() }
        if (owner.isBlank()) return
        for (field in historyFields) {
            p.getString(field, null)?.let { ed.putString(historyKey(field, owner), it).remove(field) }
        }
        val lastReminder = p.getLong(LOW_REMIND_AT, 0L)
        if (lastReminder > 0L) ed.putLong(historyKey(LOW_REMIND_AT, owner), lastReminder).remove(LOW_REMIND_AT)
    }

    /** 在新连接的首帧之前切换。先用原设备的键收尾和落盘，再一次性更换统计归属。 */
    @Synchronized
    fun selectDevice(c: Context, deviceMac: String) {
        val mac = deviceMac.trim().uppercase(Locale.US)
        val p = prefs(c)
        val previous = p.getString(DEVICE_KEY, null)
        if (mac.isEmpty() || mac == previous) return
        ensureLoaded(c)
        onDisconnect(c, "切换设备")
        val ed = p.edit()
        if (previous == null) migrateLegacyHistory(p, ed)
        ed.resetBaselines().putString(DEVICE_KEY, mac).apply()
        resetCaches()
    }

    @Synchronized
    fun setEnabled(c: Context, b: Boolean) {
        val ed = prefs(c).edit().putBoolean("usageEnabled", b)
        if (!b) {
            cur = null
            flushCaseSamples(c, System.currentTimeMillis())
            ed.clearCurrentSession().resetBaselines()
        }
        ed.apply()
    }

    data class Session(
        var start: Long = 0L,
        var end: Long = 0L,
        var activeMs: Long = 0L,
        var sL: Int = -1,
        var sR: Int = -1,
        var sCase: Int = -1,
        var eL: Int = -1,
        var eR: Int = -1,
        var eCase: Int = -1,
        val ancMs: LongArray = LongArray(3),
        val dropAncL: IntArray = IntArray(3),
        val dropAncR: IntArray = IntArray(3),
        var disMsL: Long = 0L,
        var disMsR: Long = 0L,
        var dropL: Int = 0,
        var dropR: Int = 0,
        var reason: String = "",
        val disAncMsL: LongArray = LongArray(3), // 各降噪档真实放电时长（排除充电/缺耳/未知/跨档）
        val disAncMsR: LongArray = LongArray(3),
        var eCaseAt: Long = 0L, // 最后一次有效实时盒电量时间戳（防陈旧盒电量误算充电）
        var segStart: Long = 0L,
        var ancSegStart: Long = 0L,
        var ancSegMode: Int = -1,
        var lastL: Int = -1,
        var lastR: Int = -1,
        var lastBatAt: Long = 0L,
        var lastChargeBits: Int = 0,
        var inStandby: Boolean = false,
        var standbyReason: String = ""
    ) {
        fun durationMs(now: Long): Long =
            activeMs + if (end == 0L && !inStandby) (now - segStart).coerceAtLeast(0L) else 0L

        fun totalAncMs(mode: Int, now: Long): Long =
            ancMs[mode] + if (end == 0L && !inStandby && ancSegMode == mode && ancSegStart > 0L) {
                (now - ancSegStart).coerceAtLeast(0L)
            } else 0L
    }

    data class Charge(
        val start: Long,
        val end: Long,
        val from: Int,
        val to: Int,
        val what: String,
        val inferred: Boolean
    )

    data class Summary(
        val count: Int = 0,
        val totalMs: Long = 0L,
        val longestMs: Long = 0L,
        val weekMs: Long = 0L,
        val weekCount: Int = 0,
        val ancMs: LongArray = LongArray(3),
        val rateL: Double = -1.0,
        val rateR: Double = -1.0,
        val health: String = "还在学习",
        val anomalies: Int = 0,
        val caseTrend: String = "还没有盒电量记录"
    )

    private var cur: Session? = null
    private var curLoaded = false
    private var lastSaveCurAt = 0L
    private var lastSaveCaseSamplesAt = 0L
    private var caseSamplesDirty = false
    private var cachedSessions: MutableList<Session>? = null
    private var cachedCharges: MutableList<Charge>? = null
    private var cachedCaseSamples: MutableList<LongArray>? = null

    /**
     * 耗电率近期加权半衰期：21 天（在 14~30 天推荐区间取中位值，既能随 3 周内的电池衰减/气温变化快速收敛，
     * 又能为非每日佩戴用户保留足够样本稳定性）。
     */
    internal const val RATE_HALF_LIFE_MS = 21L * 24 * 3600 * 1000L
    private const val ANOMALY_MIN_SESSIONS = 4
    private const val ANOMALY_UPPER_FACTOR = 1.8
    private const val ANOMALY_FALLBACK_WEIGHT = 0.1
    internal const val CASE_BASELINE_FRESH_MS = 30 * 60 * 1000L

    /**
     * 纯函数待机判定：
     * - 链路不可用 -> 链路待机；
     * - 所有在线耳机都在盒内充电 -> 盒内充电待机；
     * - 佩戴检测开启（或未关闭）且双耳均未佩戴（wearRaw == 0） -> 离耳待机。
     */
    internal fun evaluateStandby(
        usable: Boolean,
        batL: Int,
        batR: Int,
        chargeBits: Int,
        wearRaw: Int,
        wearMonitor: Int
    ): Pair<Boolean, String> {
        if (!usable) return true to "链路待机"
        val hasEar = batL >= 0 || batR >= 0
        val leftChgOrAbsent = batL < 0 || (chargeBits and 1) != 0
        val rightChgOrAbsent = batR < 0 || (chargeBits and 2) != 0
        if (hasEar && leftChgOrAbsent && rightChgOrAbsent) {
            return true to "盒内充电"
        }
        if (wearRaw == 0 && wearMonitor != 0) {
            return true to "离耳待机"
        }
        return false to ""
    }

    /** 耳机进入或退出待机时暂停/恢复有效计时与降噪时长累计，杜绝待机期显示“工作中”并污染时长。 */
    @Synchronized
    fun onStandbyChanged(c: Context, standby: Boolean, reason: String) {
        if (!enabled(c)) return
        val s = cur ?: return
        val now = System.currentTimeMillis()
        if (standby) {
            if (!s.inStandby) {
                s.activeMs += (now - s.segStart).coerceAtLeast(0L)
                closeAncSeg(now)
                s.inStandby = true
                s.standbyReason = reason.ifBlank { "待机中" }
                s.segStart = now
                s.ancSegStart = 0L
                s.lastBatAt = 0L
                saveCur(c, force = true)
            } else if (reason.isNotBlank() && s.standbyReason != reason) {
                s.standbyReason = reason
            }
        } else {
            if (s.inStandby) {
                s.inStandby = false
                s.standbyReason = ""
                s.segStart = now
                s.ancSegStart = now
                s.lastBatAt = now
                saveCur(c, force = true)
            }
        }
    }

    /**
     * 纯函数放电区间记账（条目 11）：
     * - 仅两端均未充电、电量有效且单间隔掉电在 0..20% 范围内时才累加时长 dt 与掉电 d；
     * - 若电量不降反升（d < 0，说明间隔内曾充过电或回弹）或异常跳变（d > 20），dt 与 d 一并丢弃，避免拉低耗电率。
     */
    internal fun recordDischargeInterval(
        s: Session,
        l: Int,
        r: Int,
        chargeBits: Int,
        dt: Long,
        pureAncMode: Boolean
    ) {
        if (dt <= 0L) return
        if (l >= 0 && s.lastL >= 0 && (chargeBits and 1) == 0 && (s.lastChargeBits and 1) == 0) {
            val d = s.lastL - l
            if (d in 0..20) {
                s.disMsL += dt
                if (pureAncMode) s.disAncMsL[s.ancSegMode] += dt
                if (d > 0) {
                    s.dropL += d
                    if (pureAncMode) s.dropAncL[s.ancSegMode] += d
                }
            }
        }
        if (r >= 0 && s.lastR >= 0 && (chargeBits and 2) == 0 && (s.lastChargeBits and 2) == 0) {
            val d = s.lastR - r
            if (d in 0..20) {
                s.disMsR += dt
                if (pureAncMode) s.disAncMsR[s.ancSegMode] += dt
                if (d > 0) {
                    s.dropR += d
                    if (pureAncMode) s.dropAncR[s.ancSegMode] += d
                }
            }
        }
    }

    /** 仅当断连前 30 分钟内读到过实时盒电量时，才允许将其作为下次盒充电推断基线（条目 11）。 */
    internal fun shouldUseCaseBaseline(eCase: Int, eCaseAt: Long, sessionEnd: Long): Boolean =
        eCase in 0..100 && eCaseAt > 0L && sessionEnd >= eCaseAt && (sessionEnd - eCaseAt) <= CASE_BASELINE_FRESH_MS

    internal fun enc(s: Session): String = buildString {
        append(s.start).append(',').append(s.end).append(',').append(s.activeMs)
            .append(',').append(s.sL).append(',').append(s.sR).append(',').append(s.sCase)
            .append(',').append(s.eL).append(',').append(s.eR).append(',').append(s.eCase)
        for (i in 0..2) append(',').append(s.ancMs[i])
        for (i in 0..2) append(',').append(s.dropAncL[i])
        for (i in 0..2) append(',').append(s.dropAncR[i])
        append(',').append(s.disMsL).append(',').append(s.disMsR)
            .append(',').append(s.dropL).append(',').append(s.dropR)
            .append(',').append(s.reason.replace(',', ' ').replace('\n', ' '))
        for (i in 0..2) append(',').append(s.disAncMsL[i])
        for (i in 0..2) append(',').append(s.disAncMsR[i])
        append(',').append(s.eCaseAt)
        append(',').append(if (s.inStandby) 1 else 0)
            .append(',').append(s.segStart)
            .append(',').append(s.ancSegStart)
            .append(',').append(s.ancSegMode)
    }

    internal fun dec(line: String): Session? = try {
        val p = line.split(",")
        if (p.size < 22) null else Session(
            start = p[0].toLong(),
            end = p[1].toLong(),
            activeMs = p[2].toLong(),
            sL = p[3].trim().toIntOrNull() ?: -1,
            sR = p[4].trim().toIntOrNull() ?: -1,
            sCase = p[5].trim().toIntOrNull() ?: -1,
            eL = p[6].trim().toIntOrNull() ?: -1,
            eR = p[7].trim().toIntOrNull() ?: -1,
            eCase = p[8].trim().toIntOrNull() ?: -1,
            ancMs = longArrayOf(p[9].toLong(), p[10].toLong(), p[11].toLong()),
            dropAncL = intArrayOf(p[12].toInt(), p[13].toInt(), p[14].toInt()),
            dropAncR = intArrayOf(p[15].toInt(), p[16].toInt(), p[17].toInt()),
            disMsL = p[18].toLong(),
            disMsR = p[19].toLong(),
            dropL = p[20].toInt(),
            dropR = p[21].toInt(),
            reason = if (p.size > 22) p[22] else "",
            disAncMsL = if (p.size >= 29) longArrayOf(p[23].toLong(), p[24].toLong(), p[25].toLong()) else LongArray(3),
            disAncMsR = if (p.size >= 29) longArrayOf(p[26].toLong(), p[27].toLong(), p[28].toLong()) else LongArray(3),
            eCaseAt = if (p.size >= 30) p[29].trim().toLongOrNull() ?: 0L else 0L,
            inStandby = if (p.size >= 31) p[30].trim() == "1" else false,
            segStart = if (p.size >= 32) p[31].trim().toLongOrNull() ?: 0L else 0L,
            ancSegStart = if (p.size >= 33) p[32].trim().toLongOrNull() ?: 0L else 0L,
            ancSegMode = if (p.size >= 34) p[33].trim().toIntOrNull() ?: -1 else -1
        )
    } catch (_: Exception) {
        null
    }

    @Synchronized
    fun sessions(c: Context): MutableList<Session> {
        val cutoff = System.currentTimeMillis() - KEEP_MS
        val existing = cachedSessions
        if (existing != null) {
            return existing.filter { it.end == 0L || it.end >= cutoff }.toMutableList()
        }
        val out = mutableListOf<Session>()
        val raw = prefs(c).getString(historyKey(c, "usageSessions"), "").orEmpty()
        for (line in raw.split("\n")) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val s = dec(trimmed)
            if (s != null && (s.end == 0L || s.end >= cutoff)) out.add(s)
        }
        cachedSessions = out
        return out.toMutableList()
    }

    private fun saveSessions(c: Context, list: List<Session>, completed: Session? = null) {
        val cutoff = System.currentTimeMillis() - KEEP_MS
        val keep = list.filter { it.end == 0L || it.end >= cutoff }.takeLast(MAX_SESSIONS)
        cachedSessions = keep.toMutableList()
        prefs(c).edit()
            .putString(historyKey(c, "usageSessions"), keep.joinToString("\n") { enc(it) })
            .putLong(BASELINE_END, completed?.end ?: 0L)
            .apply()
    }

    @Synchronized
    fun charges(c: Context): MutableList<Charge> {
        val cutoff = System.currentTimeMillis() - KEEP_MS
        val existing = cachedCharges
        if (existing != null) {
            return existing.filter { it.end >= cutoff }.toMutableList()
        }
        val out = mutableListOf<Charge>()
        val raw = prefs(c).getString(historyKey(c, "usageCharges"), "").orEmpty()
        for (line in raw.split("\n")) {
            val p = line.split(",")
            if (p.size < 6) continue
            try {
                val ch = Charge(
                    start = p[0].toLong(),
                    end = p[1].toLong(),
                    from = p[2].trim().toIntOrNull() ?: -1,
                    to = p[3].trim().toIntOrNull() ?: -1,
                    inferred = p[4] == "1",
                    what = p[5]
                )
                if (ch.end >= cutoff) out.add(ch)
            } catch (_: Exception) {
            }
        }
        cachedCharges = out
        return out.toMutableList()
    }

    private fun addCharge(c: Context, ch: Charge) {
        val list = charges(c)
        list.add(ch)
        val cutoff = System.currentTimeMillis() - KEEP_MS
        val keep = list.filter { it.end >= cutoff }.takeLast(MAX_CHARGES)
        cachedCharges = keep.toMutableList()
        val encoded = keep.joinToString("\n") { x ->
            "${x.start},${x.end},${x.from},${x.to},${if (x.inferred) 1 else 0},${x.what.replace(',', ' ')}"
        }
        prefs(c).edit().putString(historyKey(c, "usageCharges"), encoded).apply()
    }

    @Synchronized
    fun caseSamples(c: Context): MutableList<LongArray> {
        val cutoff = System.currentTimeMillis() - KEEP_MS
        val existing = cachedCaseSamples
        if (existing != null) {
            return existing.filter { it[0] >= cutoff }.toMutableList()
        }
        val out = mutableListOf<LongArray>()
        val raw = prefs(c).getString(historyKey(c, "usageCaseSamples"), "").orEmpty()
        for (line in raw.split("\n")) {
            val p = line.split(",")
            if (p.size == 2) {
                val t = p[0].toLongOrNull()
                val v = p[1].toLongOrNull()
                if (t != null && v != null && t >= cutoff) out.add(longArrayOf(t, v))
            }
        }
        cachedCaseSamples = out
        return out.toMutableList()
    }

    private fun addCaseSample(c: Context, now: Long, v: Int) {
        val list = caseSamples(c)
        val last = list.lastOrNull()
        val valueChanged = last == null || last[1].toInt() != v
        if (!valueChanged && now - last!![0] < 10 * 60 * 1000L) return
        list.add(longArrayOf(now, v.toLong()))
        val cutoff = now - KEEP_MS
        val keep = list.filter { it[0] >= cutoff }.takeLast(MAX_SAMPLES)
        cachedCaseSamples = keep.toMutableList()
        caseSamplesDirty = true
        // 值变化时 15s 节流落盘（首次立即落盘），避免杀进程丢失最近 60s 采样
        if (last == null || (valueChanged && now - lastSaveCaseSamplesAt >= 15_000L) || now - lastSaveCaseSamplesAt >= 30_000L) {
            flushCaseSamples(c, now)
        }
    }

    private fun flushCaseSamples(c: Context, now: Long) {
        if (!caseSamplesDirty) return
        val keep = cachedCaseSamples ?: return
        caseSamplesDirty = false
        lastSaveCaseSamplesAt = now
        prefs(c).edit().putString(historyKey(c, "usageCaseSamples"), keep.joinToString("\n") { "${it[0]},${it[1]}" }).apply()
    }

    private fun saveCur(c: Context, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastSaveCurAt < 30_000L) return
        lastSaveCurAt = now
        if (caseSamplesDirty) flushCaseSamples(c, now)
        val s = cur
        val ed = prefs(c).edit()
        if (s == null) {
            ed.clearCurrentSession().apply()
            return
        }
        ed.putString("usageCur", enc(s))
            .putLong("usageCurSegStart", s.segStart)
            .putInt("usageCurAncMode", s.ancSegMode)
            .putLong("usageCurAncStart", s.ancSegStart)
            .putBoolean("usageCurStandby", s.inStandby)
            .putString("usageCurStandbyReason", s.standbyReason)
            .putLong("usageCurSeen", now)
            .apply()
    }

    /**
     * 进程被杀后恢复未收尾会话（纯函数可单测，严格幂等）：
     * - 若被杀前处于待机态（盒内充电/离耳），待机前有效段已在 onStandbyChanged 结清，绝不把待机时长再计入 activeMs/ancMs；
     * - 若非待机态，只结算到 usageCurSeen；
     * - 恢复后立即清掉 usageCur 系列键，重复调用不会二次累加。
     */
    internal fun recoverPersistedSession(p: SharedPreferences, ed: SharedPreferences.Editor): Session? {
        val raw = p.getString("usageCur", "").orEmpty()
        if (raw.isEmpty()) return null
        val s = dec(raw)
        ed.clearCurrentSession()
        if (s == null) return null
        val seen = p.getLong("usageCurSeen", s.start)
        val segStart = p.getLong("usageCurSegStart", if (s.segStart > 0L) s.segStart else s.start)
        val ancMode = p.getInt("usageCurAncMode", s.ancSegMode)
        val ancStart = p.getLong("usageCurAncStart", s.ancSegStart)
        val wasStandby = p.getBoolean("usageCurStandby", s.inStandby)
        s.end = maxOf(s.start, seen)
        if (!wasStandby) {
            s.activeMs += (s.end - maxOf(s.start, segStart)).coerceAtLeast(0L)
            if (ancMode in 0..2 && ancStart > 0L) {
                s.ancMs[ancMode] += (s.end - maxOf(s.start, ancStart)).coerceAtLeast(0L)
            }
        }
        s.inStandby = false
        s.standbyReason = ""
        s.reason = "进程重启收尾"
        return s
    }

    @Synchronized
    private fun ensureLoaded(c: Context) {
        if (curLoaded) return
        curLoaded = true
        val p = prefs(c)
        val ed = p.edit()
        val s = recoverPersistedSession(p, ed)
        ed.apply()
        if (s == null) return
        val list = sessions(c)
        list.add(s)
        saveSessions(c, list, completed = s)
    }

    // 关闭记录或切换设备后，旧历史仍可查看，但不允许再次合并或据此推断充电。
    internal fun eligibleBaseline(last: Session?, baselineEnd: Long): Boolean =
        baselineEnd > 0L && last?.end == baselineEnd

    @Synchronized
    fun onConnect(c: Context) {
        if (!enabled(c)) return
        ensureLoaded(c)
        val now = System.currentTimeMillis()
        if (cur != null) return
        val list = sessions(c)
        if (eligibleBaseline(list.lastOrNull(), prefs(c).getLong(BASELINE_END, 0L))) {
            val last = list.last()
            if (last.end > 0L && now - last.end <= MERGE_GAP_MS) {
                list.removeAt(list.lastIndex)
                saveSessions(c, list)
                last.end = 0L
                last.reason = ""
                last.segStart = now
                last.ancSegStart = now
                last.ancSegMode = -1
                last.lastBatAt = 0L
                cur = last
                saveCur(c, force = true)
                return
            }
            inferCharge(prefs(c).edit(), last)
        }
        cur = Session(start = now, segStart = now, ancSegStart = now)
        saveCur(c, force = true)
    }

    internal fun inferCharge(ed: SharedPreferences.Editor, last: Session) {
        // 将基线一次性转为待结算记录，避免短会话未保存时重连再次推断同一次充电。
        ed.remove(BASELINE_END)
            .putLong("usagePendingChargeFrom", last.end)
            .putInt("usagePendingChargeL", last.eL)
            .putInt("usagePendingChargeR", last.eR)
        if (shouldUseCaseBaseline(last.eCase, last.eCaseAt, last.end)) {
            ed.putLong("usagePendingCaseFrom", last.eCaseAt)
                .putInt("usagePendingChargeCase", last.eCase)
        } else {
            // 拒绝陈旧盒电量作为下次充电记录基线（条目 11）
            ed.remove("usagePendingCaseFrom")
                .remove("usagePendingChargeCase")
        }
        ed.apply()
    }

    @Synchronized
    fun onAnc(c: Context, mode: Int) {
        val s = cur ?: return
        if (!enabled(c) || mode !in 0..2) return
        applyAncMode(s, mode, System.currentTimeMillis())
        saveCur(c, force = true)
    }

    /** 纯函数更新会话降噪档位（R1-1）：待机态只更新模式记录、绝不重启或结算 ancSegStart，避免待机时间混入 ancMs。 */
    internal fun applyAncMode(s: Session, mode: Int, now: Long) {
        if (mode !in 0..2) return
        if (s.inStandby) {
            s.ancSegMode = mode
            s.ancSegStart = 0L
            return
        }
        if (s.ancSegMode in 0..2 && s.ancSegStart > 0L) {
            s.ancMs[s.ancSegMode] += (now - s.ancSegStart).coerceAtLeast(0L)
        }
        s.ancSegMode = mode
        s.ancSegStart = now
    }

    /** 返回在线且「未在充电」耳机中的最低电量；若无符合条件的耳机返回 -1（R2-3：避免单耳充电吞掉另一只低电量提醒）。 */
    fun lowestUnchargedBattery(l: Int, r: Int, chargeBits: Int): Int {
        val lUncharged = if (l in 0..100 && (chargeBits and 1) == 0) l else Int.MAX_VALUE
        val rUncharged = if (r in 0..100 && (chargeBits and 2) == 0) r else Int.MAX_VALUE
        val best = minOf(lUncharged, rUncharged)
        return if (best == Int.MAX_VALUE) -1 else best
    }

    private fun closeAncSeg(now: Long) {
        val s = cur ?: return
        if (s.ancSegMode in 0..2 && s.ancSegStart > 0L) {
            s.ancMs[s.ancSegMode] += (now - s.ancSegStart).coerceAtLeast(0L)
        }
        s.ancSegStart = now
    }

    @Synchronized
    fun onBattery(
        c: Context,
        l: Int,
        r: Int,
        caseBat: Int,
        caseLive: Boolean,
        chargeBits: Int,
        noiseMode: Int
    ) {
        if (!enabled(c)) return
        ensureLoaded(c)
        val now = System.currentTimeMillis()
        if (caseLive && caseBat >= 0) addCaseSample(c, now, caseBat)
        val s = cur ?: return
        if (s.sL < 0 && l >= 0) s.sL = l
        if (s.sR < 0 && r >= 0) s.sR = r
        if (s.sCase < 0 && caseLive && caseBat >= 0) s.sCase = caseBat
        if (l >= 0) s.eL = l
        if (r >= 0) s.eR = r
        if (caseLive && caseBat >= 0) {
            s.eCase = caseBat
            s.eCaseAt = now
        }
        if (s.ancSegMode < 0 && noiseMode in 0..2) {
            s.ancSegMode = noiseMode
            s.ancSegStart = if (s.inStandby) 0L else now
        }
        settlePendingCharge(c, l, r, caseBat, caseLive, now)
        if (!s.inStandby && s.lastBatAt > 0L && now > s.lastBatAt && now - s.lastBatAt <= 10 * 60 * 1000L) {
            val dt = now - s.lastBatAt
            // 仅当整段间隔处于单一已知降噪档位（无跨档切换且非未知档）才计入分档分母，杜绝未知/跨档污染
            val pureAncMode = s.ancSegMode in 0..2 && s.ancSegStart <= s.lastBatAt
            recordDischargeInterval(s, l, r, chargeBits, dt, pureAncMode)
        }
        trackChargeBits(c, chargeBits, l, r, if (caseLive) caseBat else -1, caseLive, now)
        s.lastL = l
        s.lastR = r
        if (!s.inStandby) s.lastBatAt = now
        s.lastChargeBits = chargeBits
        // 正常电量帧严格节流落盘（>=30s 一次），不在每帧写 SharedPreferences
        saveCur(c, force = false)
        maybeLowRemind(c, l, r, chargeBits, noiseMode, now)
    }

    private fun settlePendingCharge(
        c: Context,
        l: Int,
        r: Int,
        caseBat: Int,
        caseLive: Boolean,
        now: Long
    ) {
        val p = prefs(c)
        val fromEar = p.getLong("usagePendingChargeFrom", 0L)
        val fromCase = p.getLong("usagePendingCaseFrom", 0L)
        val clearEar = fromEar > 0L && (l >= 0 || r >= 0)
        val clearCase = fromCase > 0L && caseLive && caseBat >= 0
        if (!clearEar && !clearCase) return

        val ed = p.edit()
        if (clearEar) {
            val pL = p.getInt("usagePendingChargeL", -1)
            val pR = p.getInt("usagePendingChargeR", -1)
            ed.remove("usagePendingChargeFrom")
            val gainL = if (l >= 0 && pL >= 0) l - pL else 0
            val gainR = if (r >= 0 && pR >= 0) r - pR else 0
            if (gainL >= 3 || gainR >= 3) {
                val minFrom = minOf(if (pL < 0) 101 else pL, if (pR < 0) 101 else pR)
                val minTo = minOf(if (l < 0) 101 else l, if (r < 0) 101 else r)
                addCharge(
                    c,
                    Charge(
                        start = fromEar,
                        end = now,
                        from = if (minFrom > 100) -1 else minFrom,
                        to = if (minTo > 100) -1 else minTo,
                        what = "耳机（盒内）",
                        inferred = true
                    )
                )
            }
        }
        if (clearCase) {
            val pCase = p.getInt("usagePendingChargeCase", -1)
            ed.remove("usagePendingCaseFrom").remove("usagePendingChargeCase")
            if (pCase >= 0 && caseBat - pCase >= 5) {
                addCharge(
                    c,
                    Charge(
                        start = fromCase,
                        end = now,
                        from = pCase,
                        to = caseBat,
                        what = "充电盒",
                        inferred = true
                    )
                )
            }
        }
        ed.apply()
    }

    private fun trackChargeBits(c: Context, bits: Int, l: Int, r: Int, caseBat: Int, caseLive: Boolean, now: Long) {
        val prev = cur?.lastChargeBits ?: 0
        val names = arrayOf("左耳", "右耳", "充电盒")
        val bats = intArrayOf(l, r, caseBat)
        val p = prefs(c)
        var ed: SharedPreferences.Editor? = null
        for (k in 0..2) {
            if (k == 2 && !caseLive) continue // 盒电量非实时（耳机离盒）时不结算或新建盒充电记录
            val was = (prev and (1 shl k)) != 0
            val isChg = (bits and (1 shl k)) != 0
            val key = "usageChgStart$k"
            val keyFrom = "usageChgFrom$k"
            if (isChg && !was && bats[k] >= 0) {
                if (ed == null) ed = p.edit()
                ed.putLong(key, now).putInt(keyFrom, bats[k])
            } else if (!isChg && was) {
                val st = p.getLong(key, 0L)
                val from = p.getInt(keyFrom, -1)
                if (ed == null) ed = p.edit()
                ed.remove(key).remove(keyFrom)
                if (st > 0L && bats[k] >= 0 && from >= 0 && bats[k] > from) {
                    addCharge(c, Charge(st, now, from, bats[k], names[k], inferred = false))
                }
            }
        }
        ed?.apply()
    }

    @Synchronized
    fun onDisconnect(c: Context, reason: String?) {
        val now = System.currentTimeMillis()
        flushCaseSamples(c, now)
        val s = cur ?: return
        if (!s.inStandby) {
            closeAncSeg(now)
            s.activeMs += (now - s.segStart).coerceAtLeast(0L)
        }
        s.inStandby = false
        s.standbyReason = ""
        s.end = now
        s.reason = reason.orEmpty()
        val keep = enabled(c) && (s.activeMs >= 60 * 1000L || s.dropL + s.dropR > 0)
        if (keep) {
            val list = sessions(c)
            list.add(s)
            saveSessions(c, list, completed = s)
        }
        cur = null
        saveCur(c, force = true)
    }

    @Synchronized
    fun current(c: Context): Session? {
        ensureLoaded(c)
        return cur
    }

    /**
     * 纯函数计算耗电率（近期指数衰减加权 + 抗异常剔除，时间参数显式传入不偷读系统时钟）：
     * - 近期加权：按会话结束时间距 [now] 的间隔做 21 天半衰期指数衰减，进行中会话（end == 0）权重恒为 1.0；
     * - 抗异常：有效会话（单次放电 >=5 分钟且掉电 >=1%）不少于 4 次时，单次耗电率超过中位数 1.8 倍（与 anomalyCount 同口径）
     *   默认剔除；若剔除后剩余样本不满足最低门槛，则退化为降权 0.1x；
     * - 严格保留既有门槛：分档 >=3% 且 >=20 分钟；整体 >=2% 且 >=15 分钟；合理区间 0.5~60%/h。
     */
    internal fun computeRatePerHour(all: List<Session>, left: Boolean, mode: Int, now: Long = 0L): Double {
        if (all.isEmpty()) return -1.0
        val minDrop = if (mode in 0..2) 3 else 2
        val minMs = if (mode in 0..2) 20 * 60 * 1000L else 15 * 60 * 1000L

        var totalMs = 0L
        var totalDrop = 0
        val msList = LongArray(all.size)
        val dropList = IntArray(all.size)
        val validRates = ArrayList<Double>(all.size)

        for (i in all.indices) {
            val s = all[i]
            val ms = if (mode in 0..2) {
                if (left) s.disAncMsL[mode] else s.disAncMsR[mode]
            } else {
                if (left) s.disMsL else s.disMsR
            }
            val drop = if (mode in 0..2) {
                if (left) s.dropAncL[mode] else s.dropAncR[mode]
            } else {
                if (left) s.dropL else s.dropR
            }
            msList[i] = ms
            dropList[i] = drop
            totalMs += ms
            totalDrop += drop
            if (ms >= 5 * 60 * 1000L && drop >= 1) {
                validRates.add(drop * 3_600_000.0 / ms)
            }
        }
        if (totalDrop < minDrop || totalMs < minMs) return -1.0

        val refNow = if (now > 0L) now else all.maxOfOrNull { if (it.end > 0L) it.end else it.start } ?: 0L
        val median = if (validRates.size >= ANOMALY_MIN_SESSIONS) {
            validRates.sort()
            val mid = validRates.size / 2
            if (validRates.size % 2 == 1) validRates[mid] else (validRates[mid - 1] + validRates[mid]) / 2.0
        } else -1.0

        val isAnomaly = BooleanArray(all.size)
        var nonAnomMs = 0L
        var nonAnomDrop = 0
        for (i in all.indices) {
            val ms = msList[i]
            val drop = dropList[i]
            val anom = median > 0.0 && ms >= 5 * 60 * 1000L && drop >= 1 &&
                (drop * 3_600_000.0 / ms) > median * ANOMALY_UPPER_FACTOR
            isAnomaly[i] = anom
            if (!anom) {
                nonAnomMs += ms
                nonAnomDrop += drop
            }
        }
        val excludeAnomalies = nonAnomDrop >= minDrop && nonAnomMs >= minMs

        var weightedDrop = 0.0
        var weightedMs = 0.0
        for (i in all.indices) {
            val ms = msList[i]
            if (ms <= 0L) continue
            val s = all[i]
            val ageMs = if (s.end == 0L || refNow <= 0L) 0L else (refNow - s.end).coerceAtLeast(0L)
            val timeWeight = if (ageMs == 0L) 1.0 else 0.5.pow(ageMs.toDouble() / RATE_HALF_LIFE_MS.toDouble())
            val anomFactor = when {
                !isAnomaly[i] -> 1.0
                excludeAnomalies -> 0.0
                else -> ANOMALY_FALLBACK_WEIGHT
            }
            val w = timeWeight * anomFactor
            if (w > 0.0) {
                weightedDrop += dropList[i] * w
                weightedMs += ms * w
            }
        }
        if (weightedMs <= 0.0) return -1.0
        val rate = weightedDrop * 3_600_000.0 / weightedMs
        return if (rate > 0.5 && rate < 60.0) rate else -1.0
    }

    @Synchronized
    fun ratePerHour(c: Context, left: Boolean, mode: Int): Double {
        ensureLoaded(c)
        val withCur = sessions(c).toMutableList()
        cur?.let { withCur.add(it) }
        return computeRatePerHour(withCur, left, mode, now = System.currentTimeMillis())
    }

    internal fun predictMinutesFrom(all: List<Session>, l: Int, r: Int, mode: Int, now: Long): Int {
        var best = -1
        val bats = intArrayOf(l, r)
        for (k in 0..1) {
            if (bats[k] < 0) continue
            var rate = if (mode in 0..2) computeRatePerHour(all, k == 0, mode, now) else -1.0
            if (rate < 0) rate = computeRatePerHour(all, k == 0, -1, now)
            if (rate < 0) rate = computeRatePerHour(all, k != 0, -1, now)
            if (rate < 0) continue
            val mins = (bats[k] / rate * 60.0).roundToInt()
            if (best < 0 || mins < best) best = mins
        }
        return best
    }

    @Synchronized
    fun predictMinutes(c: Context, l: Int, r: Int, mode: Int): Int {
        ensureLoaded(c)
        val withCur = sessions(c).toMutableList()
        cur?.let { withCur.add(it) }
        return predictMinutesFrom(withCur, l, r, mode, now = System.currentTimeMillis())
    }

    private fun maybeLowRemind(c: Context, l: Int, r: Int, bits: Int, mode: Int, now: Long) {
        val minBat = lowestUnchargedBattery(l, r, bits)
        if (minBat < 0) return
        val unchargedL = if ((bits and 1) == 0) l else -1
        val unchargedR = if ((bits and 2) == 0) r else -1
        val mins = predictMinutes(c, unchargedL, unchargedR, mode)
        val low = minBat <= 20 || (mins in 0..30)
        if (!low) return
        val reminderKey = historyKey(c, LOW_REMIND_AT)
        val last = prefs(c).getLong(reminderKey, 0L)
        if (now - last < LOW_REMIND_COOLDOWN) return
        try {
            // 先校验通知权限与服务可用性，再写入冷却时间戳，避免无权限时白白消耗冷却
            if (Build.VERSION.SDK_INT >= 33 &&
                c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return
            val nm = c.getSystemService(NotificationManager::class.java) ?: return
            nm.createNotificationChannel(
                NotificationChannel("usage_low", "耳机低电量", NotificationManager.IMPORTANCE_DEFAULT)
            )
            val text = "耳机电量 $minBat%" +
                (if (mins >= 0) "，预计还能用 ${fmtDur(mins * 60000L)}" else "") +
                "，记得充电"
            val n = Notification.Builder(c, "usage_low")
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle("耳机快没电了")
                .setContentText(text)
                .setAutoCancel(true)
                .build()
            nm.notify(7301, n)
            prefs(c).edit().putLong(reminderKey, now).apply()
        } catch (_: Exception) {
        }
    }

    internal data class StatsSnapshot(
        val owner: String,
        val summary: Summary,
        val current: Session?,
        val sessions: List<Session>,
        val charges: List<Charge>,
        val caseSamples: List<LongArray>,
        val predictedMinutes: Int
    )

    /** 在与 selectDevice 相同的锁内校验归属并读取各项数据，避免一页混入两台设备。 */
    @Synchronized
    internal fun statsForDevice(c: Context, mac: String, left: Int, right: Int, mode: Int): StatsSnapshot? {
        val owner = statsOwner(prefs(c), mac) ?: return null
        return StatsSnapshot(
            owner, summary(c), current(c), sessions(c), charges(c), caseSamples(c),
            predictMinutes(c, left, right, mode)
        )
    }

    @Synchronized
    fun summary(c: Context): Summary {
        ensureLoaded(c)
        val all = sessions(c)
        val now = System.currentTimeMillis()
        val weekFrom = now - 7L * 24 * 3600 * 1000
        val withCur = all.toMutableList()
        cur?.let { withCur.add(it) }

        var totalMs = 0L
        var longestMs = 0L
        var weekMs = 0L
        var weekCount = 0
        val ancMs = LongArray(3)
        for (x in withCur) {
            val dur = x.durationMs(now)
            for (k in 0..2) ancMs[k] += x.totalAncMs(k, now)
            totalMs += dur
            if (dur > longestMs) longestMs = dur
            val end = if (x.end == 0L) now else x.end
            val overlap = minOf(end, now) - maxOf(x.start, weekFrom)
            if (overlap > 0L) {
                weekMs += minOf(overlap, dur)
                weekCount++
            }
        }
        return Summary(
            count = withCur.size,
            totalMs = totalMs,
            longestMs = longestMs,
            weekMs = weekMs,
            weekCount = weekCount,
            ancMs = ancMs,
            rateL = computeRatePerHour(withCur, true, -1, now),
            rateR = computeRatePerHour(withCur, false, -1, now),
            health = healthText(all),
            anomalies = anomalyCount(all),
            caseTrend = caseTrendText(c)
        )
    }

    fun sessionRate(x: Session): Double {
        val rL = if (x.disMsL >= 15 * 60 * 1000L && x.dropL >= 2) x.dropL * 3600000.0 / x.disMsL else -1.0
        val rR = if (x.disMsR >= 15 * 60 * 1000L && x.dropR >= 2) x.dropR * 3600000.0 / x.disMsR else -1.0
        return maxOf(rL, rR)
    }

    private fun anomalyCount(all: List<Session>): Int {
        val rates = all.mapNotNull { sessionRate(it).takeIf { r -> r > 0 } }.sorted()
        if (rates.size < 4) return 0
        val median = rates[rates.size / 2]
        return all.count { x ->
            val r = sessionRate(x)
            r > median * 1.8 && x.dropL + x.dropR >= 5
        }
    }

    private fun healthText(all: List<Session>): String {
        val rates = all.mapNotNull { sessionRate(it).takeIf { r -> r > 0 } }
        if (rates.size < 6) return "还在学习（有效记录 ${rates.size}/6 次）"
        val oldR = (rates[0] + rates[1] + rates[2]) / 3.0
        val n = rates.size
        val newR = (rates[n - 1] + rates[n - 2] + rates[n - 3]) / 3.0
        val pct = (oldR / newR * 100.0).roundToInt().coerceIn(40, 110)
        return "续航约为刚记录时的 $pct%"
    }

    private fun caseTrendText(c: Context): String {
        val pts = caseSamples(c)
        if (pts.isEmpty()) return "还没有盒电量记录（耳机在盒里时才能读到）"
        val from = System.currentTimeMillis() - 7L * 24 * 3600 * 1000
        var min = 101
        var max = -1
        var last = -1
        var cnt = 0
        for (p in pts) {
            last = p[1].toInt()
            if (p[0] >= from) {
                cnt++
                min = minOf(min, last)
                max = maxOf(max, last)
            }
        }
        return if (cnt == 0) "最近记录 $last%（7 天内无新记录）"
        else "最近 $last%，7 天内 $min%–$max%（$cnt 个采样）"
    }

    private fun resetCaches() {
        cur = null
        cachedSessions = null
        cachedCharges = null
        cachedCaseSamples = null
        lastSaveCurAt = 0L
        lastSaveCaseSamplesAt = 0L
        caseSamplesDirty = false
    }

    @Synchronized
    fun clearAll(c: Context) {
        resetCaches()
        val p = prefs(c)
        val ed = p.edit()
        p.all.keys.filter { it.startsWith(HISTORY_PREFIX) || it in historyFields }.forEach { ed.remove(it) }
        ed.clearCurrentSession().resetBaselines().remove(LOW_REMIND_AT).apply()
    }

    fun fmtDur(ms: Long): String {
        val m = ms / 60000
        if (m < 60) return "$m 分钟"
        val h = m / 60
        val rem = m % 60
        return if (rem > 0) "$h 小时 $rem 分" else "$h 小时"
    }

    fun fmtTime(t: Long): String =
        SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(t))

    fun ancName(mode: Int): String = when (mode) {
        0 -> "降噪"
        1 -> "关闭"
        2 -> "通透"
        else -> "未知"
    }

    private fun bat(v: Int): String = if (v < 0) "" else v.toString()

    private fun csvCell(s: String): String =
        if (s.contains(',') || s.contains('"') || s.contains('\n')) {
            "\"${s.replace("\"", "\"\"")}\""
        } else s

    @Synchronized
    fun exportCsv(c: Context, expectedOwner: String): String? {
        // 用户点击时可能已切换设备，不能用新设备的内容替换当前页面的导出。
        if (statsOwner(prefs(c), expectedOwner) != expectedOwner) return null
        ensureLoaded(c)
        val all = sessions(c)
        cur?.let { all.add(it) }
        val chargeList = charges(c)
        return formatCsv(all, chargeList, System.currentTimeMillis())
    }

    internal fun formatCsv(all: List<Session>, chargeList: List<Charge>, now: Long): String {
        // R1-6：无任何使用或充电记录时返回空串，避免仅导出空表头绕过 ExportValidator 判空
        if (all.isEmpty() && chargeList.isEmpty()) return ""
        val f = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
        return buildString {
            appendLine("开始时间,结束时间,时长分钟,左起%,右起%,盒起%,左止%,右止%,盒止%,降噪分钟,关闭分钟,通透分钟,左掉电%,右掉电%,耗电率%/时,结束原因")
            for (s in all) {
                val rate = sessionRate(s)
                append(f.format(Date(s.start))).append(',')
                    .append(if (s.end == 0L) "进行中" else f.format(Date(s.end))).append(',')
                    .append(s.durationMs(now) / 60000).append(',')
                    .append(bat(s.sL)).append(',').append(bat(s.sR)).append(',').append(bat(s.sCase)).append(',')
                    .append(bat(s.eL)).append(',').append(bat(s.eR)).append(',').append(bat(s.eCase)).append(',')
                    .append(s.totalAncMs(0, now) / 60000).append(',')
                    .append(s.totalAncMs(1, now) / 60000).append(',')
                    .append(s.totalAncMs(2, now) / 60000).append(',')
                    .append(s.dropL).append(',').append(s.dropR).append(',')
                    .append(if (rate < 0) "" else String.format(Locale.US, "%.1f", rate)).append(',')
                    .append(csvCell(s.reason)).append('\n')
            }
            appendLine("\n充电记录\n开始,结束,对象,从%,到%,推断")
            for (ch in chargeList) {
                append(f.format(Date(ch.start))).append(',')
                    .append(f.format(Date(ch.end))).append(',')
                    .append(csvCell(ch.what)).append(',')
                    .append(bat(ch.from)).append(',').append(bat(ch.to)).append(',')
                    .append(if (ch.inferred) "是" else "否").append('\n')
            }
        }
    }
}
