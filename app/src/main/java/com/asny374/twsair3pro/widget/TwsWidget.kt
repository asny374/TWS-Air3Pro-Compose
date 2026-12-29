package com.asny374.twsair3pro.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.SizeF
import android.util.TypedValue
import android.widget.RemoteViews
import com.asny374.twsair3pro.R
import com.asny374.twsair3pro.bluetooth.GaiaClient
import com.asny374.twsair3pro.data.HabitTracker
import com.asny374.twsair3pro.data.RefreshCfg
import com.asny374.twsair3pro.ui.MainActivity
import java.util.Locale
import kotlin.math.roundToLong

/**
 * 自适应桌面小部件（2x1 / 4x1 / 2x2 / 4x2，API 31+ SizeF 尺寸映射 + 莫奈动态色）。
 * 修复：
 * 1. 乐观切换降噪后 900ms 校验与 3000ms 回滚绑定连接代次 gen()，杜绝重连竞态；
 * 2. ancLevel 仅允许 1（轻度）或 4（均衡），避免将异常值 0/2/3 发回耳机。
 */
class TwsWidget : AppWidgetProvider() {

    companion object {
        const val ACTION_SET_ANC = "com.asny374.twsair3pro.WIDGET_SET_ANC"
        private val UI = Handler(Looper.getMainLooper())
        @Volatile private var lastRefreshAt = 0L
        @Volatile private var refreshPending = false
        @Volatile private var scheduled = false
        private var scheduledRun: Runnable? = null
        private var pendingRun: Runnable? = null

        @Synchronized
        fun onCfgChanged(ctx: Context) {
            scheduledRun?.let { UI.removeCallbacks(it) }
            pendingRun?.let { UI.removeCallbacks(it) }
            scheduled = false
            refreshPending = false
            refreshNow(ctx)
            scheduleNext(ctx)
        }

        @Synchronized
        private fun scheduleNext(ctx: Context) {
            if (scheduled) return
            scheduled = true
            val app = ctx.applicationContext
            val run = Runnable {
                scheduled = false
                try {
                    val mgr = AppWidgetManager.getInstance(app)
                    if (mgr.getAppWidgetIds(ComponentName(app, TwsWidget::class.java)).isEmpty()) return@Runnable
                } catch (_: Exception) {
                    return@Runnable
                }
                GaiaClient.peek()?.preconnectIfPeak()
                refreshNow(app)
                scheduleNext(app)
            }
            scheduledRun = run
            val periodSec = if (HabitTracker.enabled(ctx)) {
                if (HabitTracker.isPeak(ctx)) RefreshCfg.peakSec(ctx).toLong()
                else RefreshCfg.offpeakMin(ctx) * 60L
            } else {
                RefreshCfg.widgetSec(ctx).toLong()
            }
            UI.postDelayed(run, periodSec * 1000L)
        }

        @Synchronized
        fun refreshThrottled(ctx: Context) {
            val base = RefreshCfg.throttleMs(ctx).toLong()
            val throttle = if (!HabitTracker.enabled(ctx) || base == 0L) base
            else (base * (if (HabitTracker.isPeak(ctx)) HabitTracker.peakMulPct(ctx)
            else HabitTracker.offpeakMulPct(ctx)) / 100.0).roundToLong()
            val now = System.currentTimeMillis()
            if (now - lastRefreshAt >= throttle) {
                refreshNow(ctx)
                return
            }
            if (refreshPending) return
            refreshPending = true
            val app = ctx.applicationContext
            val run = Runnable {
                refreshPending = false
                refreshNow(app)
            }
            pendingRun = run
            UI.postDelayed(run, (throttle - (now - lastRefreshAt)).coerceAtLeast(16L))
        }

        fun refreshNow(ctx: Context) {
            lastRefreshAt = System.currentTimeMillis()
            try {
                val mgr = AppWidgetManager.getInstance(ctx)
                val ids = mgr.getAppWidgetIds(ComponentName(ctx, TwsWidget::class.java))
                if (ids.isEmpty()) return
                val v = buildViews(ctx)
                for (id in ids) mgr.updateAppWidget(id, v)
            } catch (_: Exception) {
            }
        }

        private fun buildViews(ctx: Context): RemoteViews {
            val g = GaiaClient.peek()
            val p = ctx.getSharedPreferences("tws", Context.MODE_PRIVATE)
            val connected: Boolean
            val status: String
            val batL: Int
            val batR: Int
            val batCase: Int
            val noiseMode: Int
            val ancLevel: Int
            val cached: Boolean
            val caseLive: Boolean
            val liveAnc: Boolean

            if (g != null) {
                val st = g.st
                connected = st.usable
                status = st.statusText
                batL = st.batL
                batR = st.batR
                batCase = st.batCase
                noiseMode = st.noiseMode
                ancLevel = st.ancLevel
                cached = st.cachedBat || !connected
                caseLive = st.batCaseLive && connected
                liveAnc = connected && st.ancConfirmedAt > 0L && st.ancConfirmedAt >= st.handshakeAt
            } else {
                connected = false
                status = "未连接"
                batL = p.getInt("cacheBatL", -1)
                batR = p.getInt("cacheBatR", -1)
                batCase = p.getInt("cacheBatCase", -1)
                noiseMode = p.getInt("cacheNoiseMode", -1)
                ancLevel = p.getInt("cacheAncLevel", -1)
                cached = true
                caseLive = false
                liveAnc = false
            }

            val ancKnown = noiseMode == 1 || noiseMode == 2 ||
                (noiseMode == 0 && (ancLevel == 1 || ancLevel == 4))
            val anc = when {
                noiseMode == 0 && ancLevel == 1 -> "轻度降噪"
                noiseMode == 0 && ancLevel == 4 -> "均衡降噪"
                noiseMode == 1 -> "降噪关闭"
                noiseMode == 2 -> "通透"
                noiseMode == 0 -> "降噪未知档位"
                else -> "降噪未知"
            }
            val conn = if (connected) "已连接" else humanStatus(status)
            val hasCache = batL >= 0 || batR >= 0 || batCase >= 0 || ancKnown
            val suffix = if (cached && !connected && hasCache) "（上次）" else ""
            val fullStatus = "$conn · $anc$suffix"
            val compactStatus = "$conn$suffix"
            val casePct = pct(batCase)
            val lineBat = batteryLine(batL, batR, caseLive, batCase, casePct)
            val multiBat = "左 ${pct(batL)}\n右 ${pct(batR)}\n盒" +
                "${if (caseLive) " " else if (batCase >= 0) "（上次）" else "（未知）"}$casePct"

            val map = linkedMapOf(
                SizeF(110f, 64f) to layout(ctx, R.layout.widget_tws_2x1, compactStatus, lineBat, noiseMode, liveAnc),
                SizeF(180f, 64f) to layout(ctx, R.layout.widget_tws_4x1, fullStatus, lineBat, noiseMode, liveAnc),
                SizeF(250f, 64f) to layout(ctx, R.layout.widget_tws_4x1, fullStatus, lineBat, noiseMode, liveAnc),
                SizeF(110f, 110f) to layout(ctx, R.layout.widget_tws_2x2, fullStatus, multiBat, noiseMode, liveAnc),
                SizeF(180f, 110f) to layout(ctx, R.layout.widget_tws_4x2, fullStatus, lineBat, noiseMode, liveAnc),
                SizeF(250f, 110f) to layout(ctx, R.layout.widget_tws_4x2, fullStatus, lineBat, noiseMode, liveAnc),
                SizeF(110f, 180f) to layout(ctx, R.layout.widget_tws_2x2, fullStatus, multiBat, noiseMode, liveAnc),
                SizeF(250f, 180f) to layout(ctx, R.layout.widget_tws_4x2, fullStatus, lineBat, noiseMode, liveAnc)
            )
            return RemoteViews(map)
        }

        private fun batteryLine(batL: Int, batR: Int, caseLive: Boolean, batCase: Int, casePct: String): String =
            "左 ${pct(batL)}  右 ${pct(batR)}  盒${if (caseLive) " " else if (batCase >= 0) "（上次）" else "（未知）"}$casePct"

        private fun humanStatus(raw: String?): String {
            if (raw.isNullOrEmpty()) return "未连接"
            if (raw.startsWith("连接失败")) {
                val m = raw.lowercase(Locale.US)
                return when {
                    m.contains("permission") || m.contains("security") -> "连接失败：没蓝牙权限"
                    m.contains("timeout") || m.contains("timed out") -> "连接超时"
                    m.contains("refused") || m.contains("rejected") -> "连接失败：耳机拒绝"
                    else -> "连接失败"
                }
            }
            if (raw.startsWith("握手状态异常")) return "耳机没正常回应"
            return raw
        }

        private fun layout(
            ctx: Context,
            layoutId: Int,
            status: String,
            battery: String,
            noiseMode: Int,
            liveAnc: Boolean
        ): RemoteViews {
            val v = RemoteViews(ctx.packageName, layoutId)
            v.setTextViewText(R.id.widget_status, status)
            v.setTextViewText(R.id.widget_battery, battery)
            val pred = HabitTracker.predictedAnc(ctx)
            val btnIds = intArrayOf(R.id.widget_anc_on, R.id.widget_anc_off, R.id.widget_anc_trans)
            val labels = arrayOf("降噪", "关闭", "通透")
            val btnTextColor = ctx.getColor(
                if (liveAnc) android.R.color.system_neutral1_50
                else android.R.color.system_neutral1_400
            )
            for (mode in btnIds.indices) {
                v.setTextViewText(btnIds[mode], if (pred == mode) "★${labels[mode]}" else labels[mode])
                v.setTextViewTextSize(btnIds[mode], TypedValue.COMPLEX_UNIT_SP, if (pred == mode) 10f else 12f)
                v.setInt(
                    btnIds[mode],
                    "setBackgroundResource",
                    if (liveAnc && noiseMode == mode) R.drawable.widget_btn_selected else R.drawable.widget_btn
                )
                v.setTextColor(btnIds[mode], btnTextColor)
                val desc = labels[mode] + when {
                    liveAnc && noiseMode == mode -> "，当前降噪模式"
                    !liveAnc && noiseMode == mode -> "，上次降噪模式，非当前，未连接，点击打开应用"
                    liveAnc -> "，点击切换"
                    else -> "，未连接，点击打开应用"
                } + if (pred == mode) "，常用预测" else ""
                v.setContentDescription(btnIds[mode], desc)
            }
            val open = PendingIntent.getActivity(
                ctx, 0,
                Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            v.setOnClickPendingIntent(R.id.widget_root, open)
            v.setOnClickPendingIntent(R.id.widget_anc_on, ancIntent(ctx, 0))
            v.setOnClickPendingIntent(R.id.widget_anc_off, ancIntent(ctx, 1))
            v.setOnClickPendingIntent(R.id.widget_anc_trans, ancIntent(ctx, 2))
            return v
        }

        private fun ancIntent(ctx: Context, mode: Int): PendingIntent {
            val i = Intent(ctx, TwsWidget::class.java)
                .setAction(ACTION_SET_ANC)
                .putExtra("mode", mode)
            return PendingIntent.getBroadcast(
                ctx, 10 + mode, i,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }

        private fun pct(v: Int): String = if (v in 0..100) "$v%" else "--%"
    }

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        val views = buildViews(ctx)
        for (id in ids) mgr.updateAppWidget(id, views)
        scheduleNext(ctx)
    }

    override fun onDisabled(ctx: Context) {
        super.onDisabled(ctx)
        synchronized(Companion) {
            scheduledRun?.let { UI.removeCallbacks(it) }
            pendingRun?.let { UI.removeCallbacks(it) }
            scheduled = false
            refreshPending = false
        }
    }

    override fun onAppWidgetOptionsChanged(
        ctx: Context,
        mgr: AppWidgetManager,
        id: Int,
        options: Bundle
    ) {
        mgr.updateAppWidget(id, buildViews(ctx))
    }

    override fun onReceive(ctx: Context, intent: Intent) {
        super.onReceive(ctx, intent)
        if (ACTION_SET_ANC != intent.action) return
        val mode = intent.getIntExtra("mode", -1)
        if (mode !in 0..2) return
        val g = GaiaClient.peek()
        if (g != null && g.usable()) {
            val st = g.st
            val level = if (st.ancLevel == 1 || st.ancLevel == 4) st.ancLevel else 4
            val prevMode = st.noiseMode
            val prevLevel = st.ancLevel
            val prevConfirmedAt = st.ancConfirmedAt
            val gen = g.gen()
            if (g.send(304, mode, level, 0)) {
                g.setOptimisticNoise(mode, level)
                refreshNow(ctx)
                val app = ctx.applicationContext
                UI.postDelayed({
                    if (g.gen() == gen && g.usable()) g.sendForce(560)
                }, 900L)
                UI.postDelayed({
                    if (g.gen() == gen &&
                        g.st.ancConfirmedAt == prevConfirmedAt &&
                        g.st.noiseMode == mode && g.st.ancLevel == level
                    ) {
                        g.restoreNoise(prevMode, prevLevel)
                        refreshNow(app)
                    }
                }, 3000L)
            }
        } else {
            ctx.startActivity(
                Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}
