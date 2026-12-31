package com.asny374.twsair3pro.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.asny374.twsair3pro.bluetooth.GaiaState
import com.asny374.twsair3pro.data.ExportValidator
import com.asny374.twsair3pro.data.UsageTracker
import com.asny374.twsair3pro.ui.MainUiState
import com.asny374.twsair3pro.ui.MainViewModel
import com.asny374.twsair3pro.ui.components.AncDonutChart
import com.asny374.twsair3pro.ui.components.CaseBatteryLineChart
import com.asny374.twsair3pro.ui.components.ConfirmActionDialog
import com.asny374.twsair3pro.ui.components.SectionCard
import com.asny374.twsair3pro.ui.components.SettingSwitchRow
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs

/**
 * 一级数据可视化与使用记录页。
 */
@Composable
fun StatsScreen(
    vm: MainViewModel,
    st: GaiaState,
    ui: MainUiState
) {
    val ctx = LocalContext.current
    val tick = Triple(ui.statsVersion, st.deviceMac, st.handshakeOk)
    var showClearUsage by remember(st.deviceMac) { mutableStateOf(false) }

    LaunchedEffect(st.usable) {
        while (st.usable) {
            delay(30_000L)
            vm.bumpStats()
        }
    }

    if (showClearUsage) {
        ConfirmActionDialog(
            title = "清空所有设备的使用记录？",
            message = "使用、充电和盒电量记录会被全部删掉，续航预测也会重新学习。",
            confirmLabel = "清空",
            onConfirm = {
                UsageTracker.clearAll(ctx)
                if (st.connected) {
                    UsageTracker.onConnect(ctx)
                    vm.gaia.syncUsageStateNow()
                }
                vm.bumpStats()
                vm.showFeedback("使用记录已清空", toastToo = true)
            },
            onDismiss = { showClearUsage = false }
        )
    }

    val usageEnabled = remember(tick) { UsageTracker.enabled(ctx) }
    val stats = remember(tick, st.batL, st.batR, st.noiseMode) {
        UsageTracker.statsForDevice(ctx, st.deviceMac, st.batL, st.batR, st.noiseMode)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        // ---- 1. 续航与健康 KPI 概览 ----
        SectionCard("当前设备的使用概览与续航预测") {
            SettingSwitchRow(
                label = "记录使用情况",
                value = if (usageEnabled) 1 else 0,
                onToggle = { v ->
                    UsageTracker.setEnabled(ctx, v == 1)
                    if (v == 1 && st.connected) {
                        UsageTracker.onConnect(ctx)
                        vm.gaia.syncUsageStateNow()
                    }
                    vm.bumpStats()
                    vm.showFeedback("使用记录${if (v == 1) "已开启" else "已关闭"}", toastToo = true)
                }
            )
            Spacer(Modifier.height(8.dp))
            if (stats == null) {
                Text("连接成功后将显示这副耳机的使用记录。", style = MaterialTheme.typography.bodyMedium)
                OutlinedButton(onClick = { showClearUsage = true }) { Text("清空所有设备的记录") }
                return@SectionCard
            }
            val sum = stats.summary
            val curS = stats.current
            val pred = stats.predictedMinutes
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
                    subValue = if (st.usable && st.noiseMode in 0..2) "按${UsageTracker.ancName(st.noiseMode)}档" else null,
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

            if (curS != null && st.connected) {
                Spacer(Modifier.height(10.dp))
                val standby = curS.inStandby || !st.usable
                val standbyLabel = when {
                    !st.usable -> "链路待机"
                    curS.standbyReason.isNotBlank() -> curS.standbyReason
                    else -> "待机中"
                }
                Surface(
                    color = if (standby) MaterialTheme.colorScheme.surfaceContainerHighest
                    else MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = if (standby) {
                            "待机中（$standbyLabel） · 已暂停计时 · 本次有效使用 ${UsageTracker.fmtDur(curS.durationMs(System.currentTimeMillis()))}"
                        } else {
                            "使用中 · 本次已用 ${UsageTracker.fmtDur(curS.durationMs(System.currentTimeMillis()))}  ·  左掉 ${curS.dropL}%  右掉 ${curS.dropR}%"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = if (standby) MaterialTheme.colorScheme.onSurfaceVariant
                        else MaterialTheme.colorScheme.onSecondaryContainer,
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

        if (stats == null) return@Column

        // ---- 2. 降噪时长占比环形图 ----
        SectionCard("降噪模式占比") {
            AncDonutChart(ancMs = stats.summary.ancMs)
        }

        // ---- 3. 充电盒电量趋势折线图 ----
        SectionCard("充电盒 7 天电量趋势") {
            CaseBatteryLineChart(samples = stats.caseSamples)
            Spacer(Modifier.height(6.dp))
            Text(
                text = stats.summary.caseTrend,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        // ---- 4. 最近使用 & 充电历史 + CSV 导出 ----
        SectionCard("历史记录与导出") {
            val sess = stats.sessions
            val chgs = stats.charges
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
                        val csv = UsageTracker.exportCsv(ctx, stats.owner)
                        if (csv == null) {
                            vm.bumpStats()
                            vm.showFeedback("设备已切换，请确认使用记录后重新导出", toastToo = true)
                            return@FilledTonalButton
                        }
                        var copied = false
                        var copyErr: String? = null
                        when (val clipCheck = ExportValidator.validateForClipboard(csv, "暂无统计记录")) {
                            is ExportValidator.CheckResult.Fail -> copyErr = clipCheck.message
                            is ExportValidator.CheckResult.Ok -> {
                                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                if (cm == null) {
                                    copyErr = "剪贴板不可用"
                                } else {
                                    try {
                                        cm.setPrimaryClip(ClipData.newPlainText("使用记录CSV", clipCheck.text))
                                        copied = true
                                    } catch (_: RuntimeException) {
                                        copyErr = "剪贴板写入超限或失败"
                                    }
                                }
                            }
                        }
                        when (val shareCheck = ExportValidator.validateForShare(csv, "暂无统计记录")) {
                            is ExportValidator.CheckResult.Fail -> {
                                vm.showFeedback(
                                    if (copied) "CSV 已复制，但${shareCheck.message}" else shareCheck.message,
                                    toastToo = true
                                )
                            }
                            is ExportValidator.CheckResult.Ok -> {
                                val share = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_TEXT, shareCheck.text)
                                }
                                try {
                                    ctx.startActivity(Intent.createChooser(share, "分享使用记录 CSV"))
                                    vm.showFeedback(
                                        if (copied) "CSV 已复制，可分享" else "已打开分享（复制失败：${copyErr ?: "未知"}）",
                                        toastToo = true
                                    )
                                } catch (_: Exception) {
                                    vm.showFeedback(
                                        if (copied) "CSV 已复制到剪贴板（无可用分享应用）" else "导出失败：${copyErr ?: "无可用剪贴板或分享应用"}",
                                        toastToo = true
                                    )
                                }
                            }
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) { Text("导出 CSV") }
                OutlinedButton(
                    onClick = { showClearUsage = true },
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
