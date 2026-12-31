package com.asny374.twsair3pro.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.asny374.twsair3pro.BuildConfig
import com.asny374.twsair3pro.R
import com.asny374.twsair3pro.data.RefreshCfg
import com.asny374.twsair3pro.ui.MainUiState
import com.asny374.twsair3pro.ui.MainViewModel
import com.asny374.twsair3pro.ui.components.ConfirmActionDialog
import com.asny374.twsair3pro.ui.components.SectionCard
import com.asny374.twsair3pro.ui.components.SettingSwitchRow
import com.asny374.twsair3pro.ui.components.SliderSettingRow
import com.asny374.twsair3pro.widget.TwsWidget

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    vm: MainViewModel,
    ui: MainUiState,
    resumeTick: Int = 0,
    hasNotifPerm: Boolean,
    notifPermanentlyDenied: Boolean,
    onRequestNotifPerm: ((() -> Unit)?) -> Unit,
    onOpenAppSettings: () -> Unit
) {
    val ctx = LocalContext.current
    val scrollState = rememberScrollState()
    var showResetRefresh by remember { mutableStateOf(false) }

    LaunchedEffect(ui.devMode) {
        if (!ui.devMode) scrollState.scrollTo(0)
    }

    if (showResetRefresh) {
        ConfirmActionDialog(
            title = "恢复默认刷新？",
            message = "自定义刷新参数会回到默认值，当前调好的数值会被清掉。",
            confirmLabel = "恢复默认",
            onConfirm = {
                RefreshCfg.resetAll(ctx)
                TwsWidget.onCfgChanged(ctx)
                vm.gaia.refreshBatPoll()
                vm.bumpStats()
                vm.showFeedback("刷新参数已恢复默认", toastToo = true)
            },
            onDismiss = { showResetRefresh = false }
        )
    }

    ui.updateRelease?.let { rel ->
        AlertDialog(
            onDismissRequest = { vm.dismissUpdateDialog() },
            title = { Text("发现新版本 v${rel.version}") },
            text = {
                // 标题和按钮由 AlertDialog 固定，只滚动正文，长更新说明在小屏、横屏或大字体下也能看完
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "当前版本：v${BuildConfig.VERSION_NAME}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (rel.notes.isNotBlank()) {
                        Text(
                            text = rel.notes,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    } else {
                        Text(
                            text = "已发布新版本，可点击下方按钮前往 GitHub 下载最新 APK 安装。",
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    val targetUrl = rel.apkUrl ?: rel.htmlUrl
                    vm.dismissUpdateDialog()
                    try {
                        ctx.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    } catch (_: Exception) {
                        vm.showFeedback("打不开浏览器，请手动前往 GitHub Releases 更新", toastToo = true)
                    }
                }) {
                    Text(if (rel.apkUrl != null) "下载 APK" else "前往更新")
                }
            },
            dismissButton = {
                TextButton(onClick = { vm.dismissUpdateDialog() }) {
                    Text("稍后再说")
                }
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        // ---- 1. 外观与动效（一级可见，不再隐藏） ----
        SectionCard("外观与主题") {
            SettingSwitchRow(
                label = "莫奈动态取色",
                value = if (ui.dynamicColor) 1 else 0,
                onToggle = { vm.setDynamicColor(it == 1) }
            )
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ThemePreviewCard(
                    title = "跟随系统",
                    previewBg = Color(0xFF4F6260),
                    previewDot = Color(0xFF74F8E5),
                    selected = ui.themeMode == 0,
                    onClick = { vm.setThemeMode(0) },
                    modifier = Modifier.weight(1f)
                )
                ThemePreviewCard(
                    title = "浅色",
                    previewBg = Color(0xFFF4FBF9),
                    previewDot = Color(0xFF006A60),
                    selected = ui.themeMode == 1,
                    onClick = { vm.setThemeMode(1) },
                    modifier = Modifier.weight(1f)
                )
                ThemePreviewCard(
                    title = "深色",
                    previewBg = Color(0xFF0E1514),
                    previewDot = Color(0xFF5FB8AD),
                    selected = ui.themeMode == 2,
                    onClick = { vm.setThemeMode(2) },
                    modifier = Modifier.weight(1f)
                )
            }
            Spacer(Modifier.height(6.dp))
            SettingSwitchRow(
                label = "界面过渡动画",
                value = if (ui.animEnabled) 1 else 0,
                onToggle = { vm.setAnimEnabled(it == 1) }
            )
        }

        // ---- 2. 连接保持 ----
        SectionCard("连接保持") {
            SettingSwitchRow(
                label = "前台服务保连接",
                value = if (ui.fgService) 1 else 0,
                onToggle = { v ->
                    if (v == 1 && !hasNotifPerm) {
                        // 条目 12：无通知权限时不抢先置开；用户授权后在回调里开启，拒绝则保持关闭
                        if (notifPermanentlyDenied) {
                            vm.showFeedback("通知权限已被拒绝，请先点下方「去设置」开启通知后再打开保活", toastToo = true)
                        } else {
                            onRequestNotifPerm { vm.setFgService(true) }
                        }
                    } else {
                        vm.setFgService(v == 1)
                    }
                }
            )
            Text(
                text = "保持蓝牙后台通道活跃，支持开盒自动重连与桌面小部件快速响应。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(8.dp))
            SettingSwitchRow(
                label = "后台自动省电策略",
                value = if (ui.autoPowerSave) 1 else 0,
                onToggle = { vm.setAutoPowerSave(it == 1) }
            )
            val powerSummary = remember(ui.autoPowerSave, ui.statsVersion) {
                vm.gaia.powerPolicySummary()
            }
            Text(
                text = "事件驱动优先：状态变化、亮屏解锁与按钮点击即时同步小部件（后台保底每 120 秒）；息屏、耳机待机或系统省电时自动暂停小部件轮询并进入有界深度心跳。\n当前策略：$powerSummary",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (Build.VERSION.SDK_INT >= 33) {
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (hasNotifPerm) "通知权限：已开启" else "通知权限：未开启（保活通知不显示）",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (hasNotifPerm) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                        modifier = Modifier.weight(1f)
                    )
                    if (!hasNotifPerm) {
                        Button(onClick = {
                            if (notifPermanentlyDenied) onOpenAppSettings() else onRequestNotifPerm(null)
                        }) {
                            Text(if (notifPermanentlyDenied) "去设置" else "申请权限")
                        }
                    }
                }
            }
            val ignoringBatteryOpt = remember(resumeTick) {
                try {
                    ctx.getSystemService(PowerManager::class.java)
                        ?.isIgnoringBatteryOptimizations(ctx.packageName) == true
                } catch (_: Exception) {
                    false
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (ignoringBatteryOpt) {
                        "电池优化：已关闭限制（后台保活与小部件响应稳定）"
                    } else {
                        "电池优化：受系统限制（息屏/后台可能冻结小部件）"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (ignoringBatteryOpt) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                    modifier = Modifier.weight(1f)
                )
                if (!ignoringBatteryOpt) {
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(onClick = { openBatteryOptSettings(ctx, onOpenAppSettings) }) {
                        Text("去关闭限制")
                    }
                }
            }
        }

        // ---- 3. 开发者模式（仅保留协议调试/底层参数） ----
        if (ui.devMode || ui.devEntryRevealed) {
            SectionCard("开发者模式") {
                SettingSwitchRow(
                    label = "开启开发者模式",
                    value = if (ui.devMode) 1 else 0,
                    onToggle = { vm.setDevMode(it == 1) }
                )
                Text(
                    text = "提供原始 GAIA 帧日志、帧版本策略、自定义刷新间隔及底层音频开关。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (ui.devMode) {
            SectionCard("协议帧日志") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "抓包分析 GAIA 原始指令帧",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Button(onClick = { vm.setTab(4) }) { Text("查看日志") }
                }
                SettingSwitchRow(
                    label = "记录原始帧日志",
                    value = if (ui.logEnabled) 1 else 0,
                    onToggle = { vm.setLogEnabled(it == 1) }
                )
            }

            SectionCard("帧版本策略") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = ui.framePolicy == 0,
                        onClick = { vm.setFramePolicy(0) },
                        label = { Text("开源分层策略") }
                    )
                    FilterChip(
                        selected = ui.framePolicy == 1,
                        onClick = { vm.setFramePolicy(1) },
                        label = { Text("官方统一策略") }
                    )
                }
                Spacer(Modifier.height(8.dp))
                FilledTonalButton(onClick = { vm.resetProtocolNegotiation() }) {
                    Text("重置协议协商缓存")
                }
            }

            val tick = ui.statsVersion
            SectionCard("自定义刷新参数") {
                DevRefreshSlider(ctx, vm, tick, "状态变化节流间隔", RefreshCfg.K_THROTTLE, 200, 0, 5000, 50, "ms")
                DevRefreshSlider(ctx, vm, tick, "小部件保底刷新间隔", RefreshCfg.K_WIDGET, 120, 60, 1800, 30, "秒")
                Text(
                    text = "关键状态（连接/电量/降噪/亮屏解锁）会零延迟即时推送到小部件；开启自动省电后，息屏时将自动暂停周期轮询。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                DevRefreshSlider(ctx, vm, tick, "连接批查询间隔", RefreshCfg.K_BATCH, 0, 0, 500, 25, "ms")
                DevRefreshSlider(ctx, vm, tick, "电量轮询间隔（0=关）", RefreshCfg.K_BATPOLL, 0, 0, 600, 30, "秒")
                Spacer(Modifier.height(6.dp))
                FilledTonalButton(onClick = { showResetRefresh = true }) { Text("恢复默认刷新") }
            }
        }

        // ---- 4. 关于 ----
        SectionCard {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Image(
                    painter = painterResource(R.drawable.ic_launcher),
                    contentDescription = "TWS 轻控",
                    modifier = Modifier.size(42.dp)
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "TWS 轻控 Compose v${BuildConfig.VERSION_NAME}",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "iQOO TWS Air3 Pro 第三方控制 App",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledTonalButton(
                    onClick = { vm.checkForUpdates() },
                    enabled = !ui.checkingUpdate,
                    modifier = Modifier.weight(1f)
                ) {
                    Text(if (ui.checkingUpdate) "检查中…" else "检查更新")
                }
                OutlinedButton(
                    onClick = { openFeedbackEmail(ctx, vm) },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("反馈问题")
                }
            }
        }
    }
}

private const val FEEDBACK_EMAIL = "asny374yx@gmail.com"

private fun openFeedbackEmail(ctx: Context, vm: MainViewModel) {
    val subject = "TWS轻控反馈 v${BuildConfig.VERSION_NAME}"
    val body = buildString {
        appendLine("请在此描述你遇到的问题或建议：")
        appendLine()
        appendLine("----------------")
        appendLine("应用版本：v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        appendLine("设备型号：${Build.MANUFACTURER} ${Build.MODEL}")
        appendLine("系统版本：Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
    }
    val mailtoUri = Uri.parse(
        "mailto:$FEEDBACK_EMAIL?subject=${Uri.encode(subject)}&body=${Uri.encode(body)}"
    )
    val intent = Intent(Intent.ACTION_SENDTO, mailtoUri).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    try {
        ctx.startActivity(intent)
    } catch (_: Exception) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("反馈邮箱", FEEDBACK_EMAIL))
        vm.showFeedback("未找到邮件应用，已复制邮箱 $FEEDBACK_EMAIL", toastToo = true)
    }
}

@Composable
private fun ThemePreviewCard(
    title: String,
    previewBg: Color,
    previewDot: Color,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
        ),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(vertical = 10.dp, horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(previewBg),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(14.dp)
                        .clip(CircleShape)
                        .background(previewDot)
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun DevRefreshSlider(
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
    val cur = remember(tick) { RefreshCfg.raw(ctx, key, def).coerceIn(min, max) }
    SliderSettingRow(
        label = label,
        value = cur,
        min = min,
        max = max,
        step = step,
        unit = unit,
        onValueChange = { },
        onValueChangeFinished = { v ->
            RefreshCfg.set(ctx, key, v)
            TwsWidget.onCfgChanged(ctx)
            vm.gaia.refreshBatPoll()
            vm.showFeedback("$label：$v$unit", toastToo = true)
        }
    )
}

private fun openBatteryOptSettings(ctx: Context, fallbackOpenAppSettings: () -> Unit) {
    try {
        ctx.startActivity(
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    } catch (_: Exception) {
        fallbackOpenAppSettings()
    }
}
