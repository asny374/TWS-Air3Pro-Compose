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
import android.widget.RemoteViews
import com.asny374.twsair3pro.R
import com.asny374.twsair3pro.bluetooth.GaiaClient
import com.asny374.twsair3pro.data.RefreshCfg
import com.asny374.twsair3pro.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

internal fun widgetConnectionText(connected: Boolean, cached: Boolean, status: String): String = when {
    !connected -> status
    cached -> "已连接(待同步)"
    else -> "已连接"
}

internal fun widgetAncDescription(
    label: String,
    connected: Boolean,
    liveAnc: Boolean,
    selected: Boolean,
    staleLink: Boolean = false
): String {
    if (liveAnc && selected) return "$label，当前降噪模式"
    val previous = if (selected) "，上次降噪模式" else ""
    val action = when {
        staleLink -> "链路无响应，点击唤醒切换"
        !connected -> "未连接，点击打开应用"
        !liveAnc -> "状态待同步，点击切换"
        else -> "点击切换"
    }
    return "$label$previous，$action"
}

/**
 * 自适应桌面小部件（2x1 / 4x1 / 2x2 / 4x2，API 31+ 4 组规范尺寸映射 + 莫奈动态色）。
 * - 条目 6：小部件降噪切换不乐观伪造当前模式，走 GaiaClient.requestWidgetAncSwitch 等待 560 读回确认并展示切换中/失败提示；
 * - 条目 8：结合 lastRxAt 新鲜度标注，防止后台长探活窗口内把陈旧缓存装成实时。
 */
class TwsWidget : AppWidgetProvider() {

    companion object {
        const val ACTION_SET_ANC = "com.asny374.twsair3pro.WIDGET_SET_ANC"
        private val UI = Handler(Looper.getMainLooper())
        private val WORK = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        @Volatile private var lastRefreshAt = 0L
        @Volatile private var refreshPending = false
        @Volatile private var scheduled = false
        @Volatile private var scheduledPeriodMs = 0L
        @Volatile private var scheduledDueAtMs = 0L
        private var scheduledRun: Runnable? = null
        private var pendingRun: Runnable? = null

        fun hasActiveWidgets(ctx: Context): Boolean = try {
            val mgr = AppWidgetManager.getInstance(ctx)
            mgr.getAppWidgetIds(ComponentName(ctx, TwsWidget::class.java)).isNotEmpty()
        } catch (_: Exception) {
            false
        }

        @Synchronized
        fun pausePeriodicRefresh() {
            scheduledRun?.let { UI.removeCallbacks(it) }
            scheduledRun = null
            scheduled = false
            scheduledPeriodMs = 0L
            scheduledDueAtMs = 0L
        }

        @Synchronized
        fun onCfgChanged(ctx: Context) {
            scheduledRun?.let { UI.removeCallbacks(it) }
            pendingRun?.let { UI.removeCallbacks(it) }
            scheduled = false
            scheduledPeriodMs = 0L
            scheduledDueAtMs = 0L
            refreshPending = false
            refreshNow(ctx)
        }

        @Synchronized
        private fun scheduleNext(ctx: Context) {
            val g = GaiaClient.peek()
            val now = System.currentTimeMillis()
            val periodMs = g?.widgetSyncIntervalMs(hasWidgets = true) ?: 0L
            val delayMs = g?.widgetNextSyncDelayMs(now = now, hasWidgets = true) ?: 0L
            if (periodMs <= 0L || delayMs <= 0L) {
                // 未连接、息屏省电或无小部件时彻底挂起定时刷新（零后台唤醒）
                pausePeriodicRefresh()
                return
            }
            val targetDueAt = now + delayMs
            if (scheduled && scheduledPeriodMs == periodMs && kotlin.math.abs(scheduledDueAtMs - targetDueAt) < 1_000L) {
                return
            }
            scheduledRun?.let { UI.removeCallbacks(it) }
            scheduled = true
            scheduledPeriodMs = periodMs
            scheduledDueAtMs = targetDueAt
            val app = ctx.applicationContext
            val run = Runnable {
                synchronized(this@Companion) {
                    scheduled = false
                    scheduledPeriodMs = 0L
                    scheduledDueAtMs = 0L
                }
                GaiaClient.peek()?.onWidgetPeriodicSync()
                refreshNow(app)
            }
            scheduledRun = run
            UI.postDelayed(run, delayMs)
        }

        /** 关键状态变化（连接/电量/降噪/亮屏/按钮反馈）零延迟立即刷新，不被节流窗口拖慢。 */
        @Synchronized
        fun refreshImmediate(ctx: Context) {
            pendingRun?.let { UI.removeCallbacks(it) }
            pendingRun = null
            refreshPending = false
            refreshNow(ctx)
        }

        @Synchronized
        fun refreshThrottled(ctx: Context) {
            val throttle = RefreshCfg.throttleMs(ctx).toLong()
            val now = System.currentTimeMillis()
            if (throttle <= 0L || now - lastRefreshAt >= throttle) {
                refreshNow(ctx)
                return
            }
            if (refreshPending) return
            refreshPending = true
            val app = ctx.applicationContext
            val run = Runnable {
                synchronized(this@Companion) { refreshPending = false }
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
                if (ids.isEmpty()) {
                    pausePeriodicRefresh()
                    return
                }
                // 按后台省电策略决定是否安排下一次亮屏主动同步（息屏/断连自动停表）
                scheduleNext(ctx)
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
            val chargeBits: Int
            val noiseMode: Int
            val ancLevel: Int
            val cached: Boolean
            val caseLive: Boolean
            val liveAnc: Boolean
            val staleLink: Boolean
            val ancHint: String

            if (g != null) {
                val st = g.st
                connected = st.usable
                staleLink = st.connected && st.handshakeOk && !st.linkAlive
                val rxFresh = st.isRxFresh(
                    background = !g.isAppForeground(),
                    deepPowerSave = g.isDeepPowerSave()
                )
                status = if (staleLink) "链路无响应" else st.statusText
                batL = st.batL
                batR = st.batR
                batCase = st.batCase
                chargeBits = if (connected && rxFresh) st.chargeBits else 0
                noiseMode = st.noiseMode
                ancLevel = st.ancLevel
                cached = st.cachedBat || !connected || !rxFresh
                caseLive = st.batCaseLive && connected && rxFresh
                liveAnc = rxFresh && st.ancConfirmedAt > 0L && st.ancConfirmedAt >= st.handshakeAt
                ancHint = st.widgetAncHint
            } else {
                connected = false
                staleLink = false
                status = "未连接"
                batL = p.getInt("cacheBatL", -1)
                batR = p.getInt("cacheBatR", -1)
                batCase = p.getInt("cacheBatCase", -1)
                chargeBits = 0
                noiseMode = p.getInt("cacheNoiseMode", -1)
                ancLevel = p.getInt("cacheAncLevel", -1)
                cached = true
                caseLive = false
                liveAnc = false
                ancHint = ""
            }

            val ancKnown = noiseMode == 1 || noiseMode == 2 ||
                (noiseMode == 0 && (ancLevel == 1 || ancLevel == 4))
            val anc = if (ancHint.isNotEmpty()) {
                ancHint
            } else {
                when {
                    noiseMode == 0 && ancLevel == 1 -> "轻度降噪"
                    noiseMode == 0 && ancLevel == 4 -> "均衡降噪"
                    noiseMode == 1 -> "降噪关闭"
                    noiseMode == 2 -> "通透"
                    noiseMode == 0 -> "降噪未知档位"
                    else -> "降噪未知"
                }
            }
            val conn = widgetConnectionText(connected, cached, humanStatus(status))
            val hasCache = batL >= 0 || batR >= 0 || batCase >= 0 || ancKnown
            // 1.2：超新鲜度窗口（cached=true，即使 connected 仍为 true）也必须标注「（上次）」，不得冒充实时状态
            val suffix = if (cached && hasCache) "（上次）" else ""
            val fullStatus = "$conn · $anc$suffix"
            val compactStatus = if (ancHint.isNotEmpty()) "$conn · $ancHint" else "$conn$suffix"
            val chgL = !cached && (chargeBits and 1) != 0
            val chgR = !cached && (chargeBits and 2) != 0
            val chgCase = caseLive && (chargeBits and 4) != 0
            val batLText = pct(batL, chgL)
            val batRText = pct(batR, chgR)
            val casePct = pct(batCase, chgCase)
            val lineBat = batteryLine(batLText, batRText, caseLive, batCase, casePct)
            val compactBat = "L$batLText R$batRText" +
                if (caseLive || batCase >= 0) " 盒$casePct" else ""
            val caseLabel = if (caseLive || batCase < 0) "充电盒" else "充电盒(上次)"

            val map = linkedMapOf(
                SizeF(104f, 48f) to layoutLine(ctx, R.layout.widget_tws_2x1, compactStatus, compactBat, noiseMode, liveAnc, connected, staleLink),
                SizeF(220f, 48f) to layoutLine(ctx, R.layout.widget_tws_4x1, fullStatus, lineBat, noiseMode, liveAnc, connected, staleLink),
                SizeF(104f, 104f) to layoutCards(ctx, R.layout.widget_tws_2x2, compactStatus, batLText, batRText, casePct, caseLabel, noiseMode, liveAnc, connected, staleLink),
                SizeF(220f, 104f) to layoutCards(ctx, R.layout.widget_tws_4x2, fullStatus, batLText, batRText, casePct, caseLabel, noiseMode, liveAnc, connected, staleLink)
            )
            return RemoteViews(map)
        }

        private fun batteryLine(
            batLText: String,
            batRText: String,
            caseLive: Boolean,
            batCase: Int,
            casePct: String
        ): String {
            val caseStr = when {
                caseLive -> "盒 $casePct"
                batCase >= 0 -> "盒(上次)$casePct"
                else -> "盒 --%"
            }
            return "左 $batLText  右 $batRText  $caseStr"
        }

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

        private fun layoutLine(
            ctx: Context,
            layoutId: Int,
            status: String,
            battery: String,
            noiseMode: Int,
            liveAnc: Boolean,
            connected: Boolean,
            staleLink: Boolean
        ): RemoteViews {
            val v = RemoteViews(ctx.packageName, layoutId)
            v.setTextViewText(R.id.widget_status, status)
            v.setTextViewText(R.id.widget_battery, battery)
            bindButtonsAndRoot(ctx, v, noiseMode, liveAnc, connected, staleLink)
            return v
        }

        private fun layoutCards(
            ctx: Context,
            layoutId: Int,
            status: String,
            batL: String,
            batR: String,
            batCase: String,
            caseLabel: String,
            noiseMode: Int,
            liveAnc: Boolean,
            connected: Boolean,
            staleLink: Boolean
        ): RemoteViews {
            val v = RemoteViews(ctx.packageName, layoutId)
            v.setTextViewText(R.id.widget_status, status)
            v.setTextViewText(R.id.widget_bat_l, batL)
            v.setTextViewText(R.id.widget_bat_r, batR)
            v.setTextViewText(R.id.widget_bat_case, batCase)
            v.setTextViewText(R.id.widget_bat_case_label, caseLabel)
            bindButtonsAndRoot(ctx, v, noiseMode, liveAnc, connected, staleLink)
            return v
        }

        private fun bindButtonsAndRoot(
            ctx: Context,
            v: RemoteViews,
            noiseMode: Int,
            liveAnc: Boolean,
            connected: Boolean,
            staleLink: Boolean
        ) {
            val btnIds = intArrayOf(R.id.widget_anc_on, R.id.widget_anc_off, R.id.widget_anc_trans)
            val labels = arrayOf("降噪", "关闭", "通透")
            val btnTextColor = ctx.getColor(
                if (liveAnc) android.R.color.system_neutral1_50
                else android.R.color.system_neutral1_400
            )
            for (mode in btnIds.indices) {
                v.setTextViewText(btnIds[mode], labels[mode])
                v.setInt(
                    btnIds[mode],
                    "setBackgroundResource",
                    if (liveAnc && noiseMode == mode) R.drawable.widget_btn_selected else R.drawable.widget_btn
                )
                v.setTextColor(btnIds[mode], btnTextColor)
                val desc = widgetAncDescription(
                    label = labels[mode],
                    connected = connected,
                    liveAnc = liveAnc,
                    selected = noiseMode == mode,
                    staleLink = staleLink
                )
                v.setContentDescription(btnIds[mode], desc)
            }
            val open = PendingIntent.getActivity(
                ctx, 0,
                Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            v.setOnClickPendingIntent(R.id.widget_root, open)
            // 未连接时直接绑定 Activity PendingIntent，彻底规避 Android 14/15 后台广播拉起 Activity 被 BAL 静默拦截
            val canSwitchDirect = connected || staleLink
            v.setOnClickPendingIntent(R.id.widget_anc_on, if (canSwitchDirect) ancIntent(ctx, 0) else open)
            v.setOnClickPendingIntent(R.id.widget_anc_off, if (canSwitchDirect) ancIntent(ctx, 1) else open)
            v.setOnClickPendingIntent(R.id.widget_anc_trans, if (canSwitchDirect) ancIntent(ctx, 2) else open)
        }

        private fun ancIntent(ctx: Context, mode: Int): PendingIntent {
            val i = Intent(ctx, TwsWidget::class.java)
                .setAction(ACTION_SET_ANC)
                .putExtra("mode", mode)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            return PendingIntent.getBroadcast(
                ctx, 10 + mode, i,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }

        private fun pct(v: Int, charging: Boolean = false): String =
            if (v in 0..100) "${if (charging) "⚡" else ""}$v%" else "--%"
    }

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        val views = buildViews(ctx)
        for (id in ids) mgr.updateAppWidget(id, views)
        scheduleNext(ctx)
        val app = ctx.applicationContext
        val pending = goAsync()
        WORK.launch {
            try {
                withTimeoutOrNull(2_500L) {
                    val g = GaiaClient.peek()
                    if (g != null) {
                        g.onWidgetVisibleSync()
                    } else {
                        maybeWakeClientForWidget(app)
                    }
                    refreshNow(app)
                }
            } finally {
                pending.finish()
            }
        }
    }

    override fun onDisabled(ctx: Context) {
        super.onDisabled(ctx)
        synchronized(Companion) {
            scheduledRun?.let { UI.removeCallbacks(it) }
            pendingRun?.let { UI.removeCallbacks(it) }
            scheduled = false
            scheduledPeriodMs = 0L
            scheduledDueAtMs = 0L
            refreshPending = false
        }
    }

    override fun onAppWidgetOptionsChanged(
        ctx: Context,
        mgr: AppWidgetManager,
        id: Int,
        options: Bundle
    ) {
        GaiaClient.peek()?.onWidgetVisibleSync()
        mgr.updateAppWidget(id, buildViews(ctx))
        scheduleNext(ctx)
    }

    private fun maybeWakeClientForWidget(ctx: Context) {
        val p = ctx.applicationContext.getSharedPreferences("tws", Context.MODE_PRIVATE)
        if (p.getBoolean("manualDisconnect", false) || !p.getBoolean("fgService", true)) return
        val mac = p.getString("targetMac", "").orEmpty().ifBlank { p.getString("lastMac", "").orEmpty() }
        if (mac.isBlank()) return
        if (ctx.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) return
        val online = try {
            val ad = ctx.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter
            if (ad == null || !ad.isEnabled) false
            else {
                val dev = ad.getRemoteDevice(mac)
                dev.bondState == android.bluetooth.BluetoothDevice.BOND_BONDED &&
                    GaiaClient.probeDeviceAclConnected(dev) == true
            }
        } catch (_: Exception) {
            false
        }
        if (online) {
            GaiaClient.get(ctx).requestAutoConnect("小部件唤醒连接", allowCooldownRelease = true)
        }
    }

    override fun onReceive(ctx: Context, intent: Intent) {
        super.onReceive(ctx, intent)
        if (ACTION_SET_ANC != intent.action) return
        val mode = intent.getIntExtra("mode", -1)
        if (mode !in 0..2) return
        val app = ctx.applicationContext
        val g = GaiaClient.peek()
        if (g != null && (g.usable() || (g.st.connected && g.st.handshakeOk))) {
            // 使用 goAsync() 保持前台广播优先级直至 304 写出与 560 读回完成，防后台进程被系统冻结导致小部件无响应
            val pending = goAsync()
            WORK.launch {
                try {
                    withTimeoutOrNull(4_500L) {
                        g.requestWidgetAncSwitchAwait(mode)
                    }
                } finally {
                    pending.finish()
                }
            }
        } else {
            try {
                ctx.startActivity(
                    Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Exception) {
                // 极端情况下 BAL 拦截时仍尝试后台静默唤醒目标耳机
                maybeWakeClientForWidget(app)
                refreshImmediate(app)
            }
        }
    }
}
