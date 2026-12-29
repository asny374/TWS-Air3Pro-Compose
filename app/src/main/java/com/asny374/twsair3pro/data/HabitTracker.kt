package com.asny374.twsair3pro.data

import android.content.Context
import android.content.SharedPreferences
import java.util.Calendar

/**
 * 使用习惯预测（本地学习，只存本机统计，不上传）。
 * 全部读写加锁保证线程安全（跨主线程/蓝牙读线程不丢计数）。
 */
object HabitTracker {
    private fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences("tws", Context.MODE_PRIVATE)

    fun enabled(ctx: Context): Boolean = prefs(ctx).getBoolean("habitEnabled", false)
    fun setEnabled(ctx: Context, b: Boolean) {
        prefs(ctx).edit().putBoolean("habitEnabled", b).apply()
    }

    fun learnConn(ctx: Context): Boolean = prefs(ctx).getBoolean("habitLearnConn", true)
    fun learnCase(ctx: Context): Boolean = prefs(ctx).getBoolean("habitLearnCase", true)
    fun learnAnc(ctx: Context): Boolean = prefs(ctx).getBoolean("habitLearnAnc", true)
    fun setLearn(ctx: Context, key: String, b: Boolean) {
        prefs(ctx).edit().putBoolean(key, b).apply()
    }

    fun minSamples(ctx: Context): Int = prefs(ctx).getInt("habitMinSamples", 6).coerceIn(3, 30)
    fun ancMin(ctx: Context): Int = prefs(ctx).getInt("habitAncMin", 3).coerceIn(1, 10)
    fun decayCap(ctx: Context): Int = prefs(ctx).getInt("habitDecayCap", 600).coerceIn(100, 2000)
    fun peakMulPct(ctx: Context): Int = prefs(ctx).getInt("habitPeakMul", 38).coerceIn(10, 100)
    fun offpeakMulPct(ctx: Context): Int = prefs(ctx).getInt("habitOffpeakMul", 250).coerceIn(100, 500)

    fun setOpt(ctx: Context, key: String, v: Int) {
        prefs(ctx).edit().putInt(key, v).apply()
    }

    fun rawOpt(ctx: Context, key: String, def: Int): Int = prefs(ctx).getInt(key, def)

    fun hourNow(): Int = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)

    private fun load(ctx: Context, key: String, n: Int): IntArray {
        val a = IntArray(n)
        val s = prefs(ctx).getString(key, "").orEmpty()
        if (s.isEmpty()) return a
        val parts = s.split(",")
        for (i in 0 until minOf(n, parts.size)) {
            a[i] = parts[i].trim().toIntOrNull()?.coerceAtLeast(0) ?: 0
        }
        return a
    }

    private fun save(ctx: Context, key: String, a: IntArray) {
        prefs(ctx).edit().putString(key, a.joinToString(",")).apply()
    }

    @Synchronized
    fun connCounts(ctx: Context): IntArray = load(ctx, "habitConn", 24)

    @Synchronized
    fun caseCounts(ctx: Context): IntArray = load(ctx, "habitCase", 24)

    /** [24][3] 降噪/关闭/通透 */
    @Synchronized
    fun ancCounts(ctx: Context): Array<IntArray> {
        val flat = load(ctx, "habitAnc", 72)
        return Array(24) { h -> IntArray(3) { m -> flat[h * 3 + m] } }
    }

    /** 手动时段：-1 自动 / 0 手动非常用 / 1 手动常用 */
    @Synchronized
    fun manual(ctx: Context): IntArray {
        val a = IntArray(24) { -1 }
        val s = prefs(ctx).getString("habitManual", "").orEmpty()
        if (s.isEmpty()) return a
        val parts = s.split(",")
        for (i in 0 until minOf(24, parts.size)) {
            val v = parts[i].trim().toIntOrNull()
            a[i] = if (v == 0 || v == 1) v else -1
        }
        return a
    }

    @Synchronized
    fun totalSamples(ctx: Context): Int = connCounts(ctx).sum() + caseCounts(ctx).sum()

    @Synchronized
    fun recordConn(ctx: Context) {
        if (learnConn(ctx)) bump(ctx, "habitConn", hourNow())
    }

    @Synchronized
    fun recordCase(ctx: Context) {
        if (learnCase(ctx)) bump(ctx, "habitCase", hourNow())
    }

    @Synchronized
    fun recordAnc(ctx: Context, mode: Int) {
        if (!enabled(ctx) || !learnAnc(ctx) || mode !in 0..2) return
        val flat = load(ctx, "habitAnc", 72)
        flat[hourNow() * 3 + mode]++
        save(ctx, "habitAnc", flat)
        decayIfNeeded(ctx)
    }

    private fun bump(ctx: Context, key: String, hour: Int) {
        if (!enabled(ctx)) return
        val a = load(ctx, key, 24)
        a[hour]++
        save(ctx, key, a)
        decayIfNeeded(ctx)
    }

    private fun decayIfNeeded(ctx: Context) {
        val conn = load(ctx, "habitConn", 24)
        val cs = load(ctx, "habitCase", 24)
        val anc = load(ctx, "habitAnc", 72)
        val total = conn.sum() + cs.sum() + anc.sum()
        if (total <= decayCap(ctx)) return
        for (i in 0 until 24) {
            conn[i] /= 2
            cs[i] /= 2
        }
        for (i in 0 until 72) anc[i] /= 2
        save(ctx, "habitConn", conn)
        save(ctx, "habitCase", cs)
        save(ctx, "habitAnc", anc)
    }

    @Synchronized
    fun isPeakHour(ctx: Context, hour: Int): Boolean {
        if (!enabled(ctx)) return false
        val m = manual(ctx)[hour]
        if (m == 1) return true
        if (m == 0) return false
        val conn = load(ctx, "habitConn", 24)
        val cs = load(ctx, "habitCase", 24)
        val total = conn.sum() + cs.sum()
        if (total < minSamples(ctx)) return false
        val score = conn[hour] + cs[hour]
        val avg = total / 24.0
        return score >= 2 && score >= avg * 1.5
    }

    fun isPeak(ctx: Context): Boolean = isPeakHour(ctx, hourNow())

    fun isPeakOrNext(ctx: Context): Boolean {
        val h = hourNow()
        return isPeakHour(ctx, h) || isPeakHour(ctx, (h + 1) % 24)
    }

    @Synchronized
    fun peakSource(ctx: Context): String {
        val h = hourNow()
        val m = manual(ctx)[h]
        if (m == 1) return "手动常用"
        if (m == 0) return "手动非常用"
        if (totalSamples(ctx) < minSamples(ctx)) return "样本不足"
        return if (isPeakHour(ctx, h)) "学习常用" else "非常用"
    }

    @Synchronized
    fun predictedAnc(ctx: Context): Int {
        if (!enabled(ctx)) return -1
        val a = ancCounts(ctx)[hourNow()]
        val total = a[0] + a[1] + a[2]
        if (total < ancMin(ctx)) return -1
        var best = 0
        for (i in 1..2) if (a[i] > a[best]) best = i
        return best
    }

    fun ancName(mode: Int): String = when (mode) {
        0 -> "降噪"
        1 -> "关闭"
        2 -> "通透"
        else -> "未知"
    }

    @Synchronized
    fun cycleManual(ctx: Context, hour: Int): Int {
        val a = manual(ctx)
        a[hour] = when (a[hour]) {
            -1 -> 1
            1 -> 0
            else -> -1
        }
        prefs(ctx).edit().putString("habitManual", a.joinToString(",")).apply()
        return a[hour]
    }

    @Synchronized
    fun resetManual(ctx: Context) {
        prefs(ctx).edit().remove("habitManual").apply()
    }

    @Synchronized
    fun clearLearning(ctx: Context) {
        prefs(ctx).edit()
            .remove("habitConn")
            .remove("habitCase")
            .remove("habitAnc")
            .apply()
    }

    @Synchronized
    fun exportText(ctx: Context): String {
        val conn = connCounts(ctx)
        val cs = caseCounts(ctx)
        val man = manual(ctx)
        val anc = ancCounts(ctx)
        return buildString {
            appendLine("TWS 轻控习惯预测统计")
            append("开关：").append(if (enabled(ctx)) "开" else "关")
                .append("，当前 ").append(hourNow()).append(" 时，")
                .append(if (isPeak(ctx)) "常用时段" else "非常用时段")
                .append("（").append(peakSource(ctx)).append("），预测降噪档：")
                .append(ancName(predictedAnc(ctx)))
                .append("，样本总数：").append(totalSamples(ctx)).append('\n')
            appendLine("时 连 盒 降噪/关闭/通透 手动")
            for (h in 0 until 24) {
                append(h).append(' ').append(conn[h]).append(' ').append(cs[h])
                    .append(' ').append(anc[h][0]).append('/').append(anc[h][1])
                    .append('/').append(anc[h][2]).append(' ')
                    .append(when (man[h]) { 1 -> "常用"; 0 -> "非常用"; else -> "自动" })
                    .append('\n')
            }
        }
    }
}
