package com.asny374.twsair3pro.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.asny374.twsair3pro.bluetooth.GaiaState
import com.asny374.twsair3pro.data.HabitTracker
import com.asny374.twsair3pro.data.UsageTracker
import com.asny374.twsair3pro.ui.MainUiState
import com.asny374.twsair3pro.ui.MainViewModel
import com.asny374.twsair3pro.ui.components.AncDonutChart
import com.asny374.twsair3pro.ui.components.CaseBatteryLineChart
import com.asny374.twsair3pro.ui.components.ConfirmActionDialog
import com.asny374.twsair3pro.ui.components.HourlyHeatmapChart
import com.asny374.twsair3pro.ui.components.SectionCard
import com.asny374.twsair3pro.ui.components.SettingSwitchRow
import com.asny374.twsair3pro.ui.components.SliderSettingRow
import com.asny374.twsair3pro.widget.TwsWidget
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs

/**
 * 一级数据可视化与习惯分析页（原版藏在开发者模式里，现升格为核心主页面）。
 */
@Composable
fun StatsScreen(
    vm: MainViewModel,
    st: GaiaState,
    ui: MainUiState
) {
    val ctx = LocalContext.current
    val tick = ui.statsVersion
    var dialogKind by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(st.usable) {
        while (st.usable) {
            delay(30_000L)
            vm.bumpStats()
        }
    }

    when (dialogKind) {
        "clearUsage" -> ConfirmActionDialog(
            title = "清空使用记录？",
            message = "使用、充电和盒电量记录会被全部删掉，续航预测也会重新学习。",
            confirmLabel = "清空",
            onConfirm = {
                UsageTracker.clearAll(ctx)
                if (st.usable) UsageTracker.onConnect(ctx)
                vm.bumpStats()
                vm.showFeedback("使用记录已清空", toastToo = true)
            },
            onDismiss = { dialogKind = null }
        )
        "resetHabitManual" -> ConfirmActionDialog(
            title = "恢复自动判断？",
            message = "你自己指定的常用/非常用时段会被全部清掉，改回按记录自动判断。",
            confirmLabel = "恢复自动",
            onConfirm = {
                HabitTracker.resetManual(ctx)
                TwsWidget.onCfgChanged(ctx)
                vm.bumpStats()
                vm.showFeedback("已恢复自动判断常用时段", toastToo = true)
            },
            onDismiss = { dialogKind = null }
        )
        "clearHabit" -> ConfirmActionDialog(
            title = "清空习惯记录？",
            message = "会删掉已记录的连接、开盒和降噪选择。你自己指定的常用时段会保留。",
            confirmLabel = "清空",
            onConfirm = {
                HabitTracker.clearLearning(ctx)
                TwsWidget.onCfgChanged(ctx)
                vm.bumpStats()
                vm.showFeedback("习惯记录已清空", toastToo = true)
            },
            onDismiss = { dialogKind = null }
        )
    }

    val usageEnabled = remember(tick) { UsageTracker.enabled(ctx) }
    val sum = remember(tick) { UsageTracker.summary(ctx) }
    val curS = remember(tick) { UsageTracker.current(ctx) }
    val sess = remember(tick) { UsageTracker.sessions(ctx) }
    val chgs = remember(tick) { UsageTracker.charges(ctx) }
    val caseSamples = remember(tick) { UsageTracker.caseSamples(ctx) }
    val pred = remember(tick, st.batL, st.batR, st.noiseMode) {
        UsageTracker.predictMinutes(ctx, st.batL, st.batR, st.noiseMode)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        // ---- 1. 续航与健康 KPI 概览 ----
        SectionCard("使用概览与续航预测") {
            SettingSwitchRow(
                label = "记录使用情况",
                value = if (usageEnabled) 1 else 0,
                onToggle = { v ->
                    UsageTracker.setEnabled(ctx, v == 1)
                    vm.bumpStats()
                    vm.showFeedback("使用记录${if (v == 1) "已开启" else "已关闭"}", toastToo = true)
                }
            )
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                MetricTile(
                    title = "预计剩余续航",
                    value = when {
                        !st.usable -> "待连接"
                        pred >= 0 -> UsageTracker.fmtDur(pred * 60000L)
                        else -> "学习中"
                    },
                    subValue = if (st.usable && st.noiseMode in 0..2) "按${HabitTracker.ancName(st.noiseMode)}档" else null,
                    modifier = Modifier.weight(1f)
                )
                MetricTile(
                    title = "近 7 天使用",
                    value = UsageTracker.fmtDur(sum.weekMs),
                    subValue = "共 ${sum.weekCount} 次",
                    modifier = Modifier.weight(1f)
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                MetricTile(
                    title = "累计使用",
                    value = UsageTracker.fmtDur(sum.totalMs),
                    subValue = "共 ${sum.count} 次",
                    modifier = Modifier.weight(1f)
                )
                MetricTile(
                    title = "最长单次",
                    value = UsageTracker.fmtDur(sum.longestMs),
                    subValue = "单次最高纪录",
                    modifier = Modifier.weight(1f)
                )
            }

            if (curS != null) {
                Spacer(Modifier.height(10.dp))
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "本次会话已用 ${UsageTracker.fmtDur(curS.durationMs(System.currentTimeMillis()))}  ·  左掉 ${curS.dropL}%  右掉 ${curS.dropR}%",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }
            }

            Spacer(Modifier.height(10.dp))
            val rateL = if (sum.rateL >= 0) String.format(Locale.US, "%.1f%%/时", sum.rateL) else "样本不足"
            val rateR = if (sum.rateR >= 0) String.format(Locale.US, "%.1f%%/时", sum.rateR) else "样本不足"
            Text("耗电率：左耳 $rateL · 右耳 $rateR", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (sum.rateL >= 0 && sum.rateR >= 0 && abs(sum.rateL - sum.rateR) >= 2.0) {
                Text(
                    text = "左右耳耗电差明显：${if (sum.rateL > sum.rateR) "左耳" else "右耳"}耗电更快",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    fontWeight = FontWeight.Bold
                )
            }
            Text("电池健康：${sum.health}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (sum.anomalies > 0) {
                Text(
                    text = "异常耗电：${sum.anomalies} 次明显高于平时",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }

        // ---- 2. 降噪时长占比环形图 ----
        SectionCard("降噪模式占比") {
            AncDonutChart(ancMs = sum.ancMs)
        }

        // ---- 3. 充电盒电量趋势折线图 ----
        SectionCard("充电盒 7 天电量趋势") {
            CaseBatteryLineChart(samples = caseSamples)
            Spacer(Modifier.height(6.dp))
            Text(
                text = sum.caseTrend,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        // ---- 4. 24 小时使用热力图与习惯预测 ----
        val habitEnabled = remember(tick) { HabitTracker.enabled(ctx) }
        val hConn = remember(tick) { HabitTracker.connCounts(ctx) }
        val hCase = remember(tick) { HabitTracker.caseCounts(ctx) }
        val hMan = remember(tick) { HabitTracker.manual(ctx) }
        val peakHours = remember(tick) { BooleanArray(24) { h -> HabitTracker.isPeakHour(ctx, h) } }
        val predictedAnc = remember(tick) { HabitTracker.predictedAnc(ctx) }
        val isPeakNow = remember(tick) { HabitTracker.isPeak(ctx) }
        val source = remember(tick) { HabitTracker.peakSource(ctx) }
        val totalSamples = remember(tick) { HabitTracker.totalSamples(ctx) }
        val hourNow = HabitTracker.hourNow()

        SectionCard("24 小时使用热力图与习惯预测") {
            SettingSwitchRow(
                label = "开启习惯预测",
                value = if (habitEnabled) 1 else 0,
                onToggle = { v ->
                    HabitTracker.setEnabled(ctx, v == 1)
                    TwsWidget.onCfgChanged(ctx)
                    vm.bumpStats()
                    vm.showFeedback("习惯预测${if (v == 1) "已开启" else "已关闭"}", toastToo = true)
                }
            )
            val peakText = when {
                !habitEnabled -> "预测已关闭 · 打开后自动学习常用时段与降噪偏好"
                isPeakNow -> "当前 ${hourNow} 时为常用时段（$source）"
                source == "样本不足" -> "正在学习（已记录 $totalSamples 次）"
                else -> "当前 ${hourNow} 时为非常用时段（$source）"
            }
            Text(peakText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Medium)
            Text(
                text = "当前时段预测降噪：${if (predictedAnc >= 0) "${HabitTracker.ancName(predictedAnc)} ★" else "数据还不够"}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(8.dp))
            HourlyHeatmapChart(
                connCounts = hConn,
                caseCounts = hCase,
                peakHours = peakHours,
                currentHour = hourNow
            )

            Spacer(Modifier.height(10.dp))
            OutlinedButton(onClick = { vm.toggleHabitOptions() }) {
                Text(if (ui.habitOptionsExpanded) "收起习惯高级设置" else "习惯高级设置与手动时段")
            }

            if (ui.habitOptionsExpanded) {
                Spacer(Modifier.height(8.dp))
                SettingSwitchRow("记录连接时间", if (HabitTracker.learnConn(ctx)) 1 else 0) { v ->
                    HabitTracker.setLearn(ctx, "habitLearnConn", v == 1); vm.bumpStats()
                }
                SettingSwitchRow("记录开盒时间", if (HabitTracker.learnCase(ctx)) 1 else 0) { v ->
                    HabitTracker.setLearn(ctx, "habitLearnCase", v == 1); vm.bumpStats()
                }
                SettingSwitchRow("记录降噪选择", if (HabitTracker.learnAnc(ctx)) 1 else 0) { v ->
                    HabitTracker.setLearn(ctx, "habitLearnAnc", v == 1); vm.bumpStats()
                }
                HabitOptSlider(ctx, vm, tick, "开始预测需要的记录数", "habitMinSamples", 6, 3, 30, 1, "次")
                HabitOptSlider(ctx, vm, tick, "预测降噪需要的记录数", "habitAncMin", 3, 1, 10, 1, "次")
                HabitOptSlider(ctx, vm, tick, "旧记录保留上限", "habitDecayCap", 600, 100, 2000, 100, "")
                HabitOptSlider(ctx, vm, tick, "常用时段刷新速度", "habitPeakMul", 38, 10, 100, 2, "%")
                HabitOptSlider(ctx, vm, tick, "非常用时段刷新速度", "habitOffpeakMul", 250, 100, 500, 25, "%")

                Spacer(Modifier.height(8.dp))
                Text("手动指定常用时段（自动 → 常用★ → 非常用·）", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(6.dp))
                for (base in 0 until 24 step 6) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        for (h in base until base + 6) {
                            val state = hMan[h]
                            val label = "$h${if (state == 1) "★" else if (state == 0) "·" else ""}"
                            val bg = when (state) {
                                1 -> MaterialTheme.colorScheme.secondaryContainer
                                0 -> MaterialTheme.colorScheme.surfaceContainerHighest
                                else -> MaterialTheme.colorScheme.surface
                            }
                            val fg = when (state) {
                                1 -> MaterialTheme.colorScheme.onSecondaryContainer
                                0 -> MaterialTheme.colorScheme.onSurfaceVariant
                                else -> MaterialTheme.colorScheme.onSurface
                            }
                            Surface(
                                onClick = {
                                    val nv = HabitTracker.cycleManual(ctx, h)
                                    TwsWidget.onCfgChanged(ctx)
                                    vm.gaia.preconnectIfPeak()
                                    vm.bumpStats()
                                    val desc = when (nv) { 1 -> "常用"; 0 -> "非常用"; else -> "自动" }
                                    vm.showFeedback("${h}时：$desc", toastToo = true)
                                },
                                shape = RoundedCornerShape(8.dp),
                                color = bg,
                                border = if (state == 1) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(34.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        text = label,
                                        fontSize = 12.sp,
                                        fontWeight = if (state == 1) FontWeight.Bold else FontWeight.Normal,
                                        color = fg,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    FilledTonalButton(
                        onClick = { dialogKind = "resetHabitManual" },
                        contentPadding = PaddingValues(horizontal = 8.dp),
                        modifier = Modifier.weight(1f)
                    ) { Text("恢复自动", maxLines = 1) }
                    OutlinedButton(
                        onClick = { dialogKind = "clearHabit" },
                        contentPadding = PaddingValues(horizontal = 8.dp),
                        modifier = Modifier.weight(1f)
                    ) { Text("清空记录", maxLines = 1) }
                    OutlinedButton(
                        onClick = {
                            val text = HabitTracker.exportText(ctx)
                            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("习惯预测记录", text))
                            val share = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, text)
                            }
                            try {
                                ctx.startActivity(Intent.createChooser(share, "分享习惯预测记录"))
                                vm.showFeedback("习惯报告已复制，可分享", toastToo = true)
                            } catch (_: Exception) {
                                vm.showFeedback("习惯报告已复制到剪贴板", toastToo = true)
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp),
                        modifier = Modifier.weight(1f)
                    ) { Text("导出", maxLines = 1) }
                }
            }
        }

        // ---- 5. 最近使用 & 充电历史 + CSV 导出 ----
        SectionCard("历史记录与导出") {
            if (sess.isEmpty() && chgs.isEmpty()) {
                Text(
                    text = "暂无已完成的会话或充电记录，使用一次后会出现在这里。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (sess.isNotEmpty()) {
                Text("最近使用", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(4.dp))
                val now = System.currentTimeMillis()
                for (idx in sess.lastIndex downTo maxOf(0, sess.size - 5)) {
                    val x = sess[idx]
                    val sRate = UsageTracker.sessionRate(x)
                    val rStr = if (sRate >= 0) " · ${String.format(Locale.US, "%.1f", sRate)}%/时" else ""
                    Text(
                        text = "${UsageTracker.fmtTime(x.start)}  ${UsageTracker.fmtDur(x.durationMs(now))}  " +
                            "L ${if (x.sL < 0) "--" else x.sL}→${if (x.eL < 0) "--" else x.eL}% " +
                            "R ${if (x.sR < 0) "--" else x.sR}→${if (x.eR < 0) "--" else x.eR}%$rStr",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 2.dp)
                    )
                }
            }
            if (chgs.isNotEmpty()) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                Text("最近充电", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(4.dp))
                for (idx in chgs.lastIndex downTo maxOf(0, chgs.size - 3)) {
                    val ch = chgs[idx]
                    Text(
                        text = "${UsageTracker.fmtTime(ch.start)}  ${ch.what} " +
                            "${if (ch.from < 0) "--" else ch.from}%→${if (ch.to < 0) "--" else ch.to}%" +
                            if (ch.inferred) "（推断）" else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 2.dp)
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledTonalButton(
                    onClick = {
                        val csv = UsageTracker.exportCsv(ctx)
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("使用记录CSV", csv))
                        val share = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, csv)
                        }
                        try {
                            ctx.startActivity(Intent.createChooser(share, "分享使用记录 CSV"))
                            vm.showFeedback("CSV 已复制，可分享", toastToo = true)
                        } catch (_: Exception) {
                            vm.showFeedback("CSV 已复制到剪贴板", toastToo = true)
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) { Text("导出 CSV") }
                OutlinedButton(
                    onClick = { dialogKind = "clearUsage" },
                    modifier = Modifier.weight(1f)
                ) { Text("清空记录") }
            }
        }
    }
}

@Composable
private fun MetricTile(
    title: String,
    value: String,
    subValue: String? = null,
    modifier: Modifier = Modifier
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(14.dp),
        modifier = modifier
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = value,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (!subValue.isNullOrEmpty()) {
                Text(
                    text = subValue,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun HabitOptSlider(
    ctx: Context,
    vm: MainViewModel,
    tick: Int,
    label: String,
    key: String,
    def: Int,
    min: Int,
    max: Int,
    step: Int,
    unit: String
) {
    val cur = remember(tick) { HabitTracker.rawOpt(ctx, key, def).coerceIn(min, max) }
    SliderSettingRow(
        label = label,
        value = cur,
        min = min,
        max = max,
        step = step,
        unit = unit,
        onValueChange = { v ->
            HabitTracker.setOpt(ctx, key, v)
            TwsWidget.onCfgChanged(ctx)
        },
        onValueChangeFinished = { v ->
            vm.showFeedback("$label：$v$unit", toastToo = true)
        }
    )
}
