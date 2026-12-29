package com.asny374.twsair3pro.ui.screens

import android.annotation.SuppressLint
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.asny374.twsair3pro.R
import com.asny374.twsair3pro.bluetooth.GaiaState
import com.asny374.twsair3pro.data.PrivacyMask
import com.asny374.twsair3pro.data.UsageTracker
import com.asny374.twsair3pro.ui.MainUiState
import com.asny374.twsair3pro.ui.MainViewModel
import com.asny374.twsair3pro.ui.components.BatteryArcGauge
import com.asny374.twsair3pro.ui.components.SectionCard
import com.asny374.twsair3pro.ui.components.StatusPulseDot
import kotlinx.coroutines.delay

@Composable
private fun rememberRxFresh(st: GaiaState): Boolean {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val fresh = remember(st.usable, st.lastRxAt, st.lastProbeAt) { mutableStateOf(st.isRxFresh()) }
    if (st.usable) {
        // 仅在首页可见时等待本次过期；新收包会取消旧计时，无需轮询或发送额外指令。
        LaunchedEffect(lifecycle, fresh) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                val remaining = st.rxFreshForMs(System.currentTimeMillis())
                fresh.value = remaining > 0L
                if (remaining > 0L) {
                    delay(remaining)
                    fresh.value = false
                }
            }
        }
    }
    return fresh.value
}

@SuppressLint("MissingPermission")
@Composable
fun HomeScreen(
    vm: MainViewModel,
    st: GaiaState,
    ui: MainUiState,
    hasBtPerm: Boolean,
    btEnabled: Boolean,
    resumeTick: Int,
    btPermanentlyDenied: Boolean,
    onRequestPerms: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onEnableBluetooth: () -> Unit,
    onOpenBtSettings: () -> Unit
) {
    val ctx = LocalContext.current
    var refreshListTick by remember { mutableIntStateOf(0) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        if (!hasBtPerm) {
            SectionCard("需要蓝牙权限") {
                Text(
                    text = if (btPermanentlyDenied) {
                        "「附近设备」权限已被拒绝，系统不会再弹窗。去设置里打开后才能连接耳机。"
                    } else {
                        "控制耳机需要「附近设备」权限。"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(10.dp))
                Button(onClick = { if (btPermanentlyDenied) onOpenAppSettings() else onRequestPerms() }) {
                    Text(if (btPermanentlyDenied) "去设置打开" else "申请权限")
                }
            }
            return
        }

        val ad = vm.adapter()
        if (ad == null) {
            SectionCard("没有蓝牙") {
                Text(
                    text = "这台手机没有蓝牙，用不了耳机控制。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            return
        }

        if (!btEnabled) {
            SectionCard("蓝牙未开启") {
                Text(
                    text = "打开蓝牙后才能连接耳机。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onEnableBluetooth) { Text("打开蓝牙") }
                    OutlinedButton(onClick = onOpenBtSettings) { Text("去蓝牙设置") }
                }
            }
            return
        }

        if (st.fgFailed) {
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp)
            ) {
                Text(
                    text = "后台保活服务未能启动，退到后台可能被系统断开（请在设置中关闭电池优化并开启通知权限）",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                )
            }
        }

        if (!st.connected && !st.connecting && !st.reconnecting &&
            st.statusText.isNotEmpty() && st.statusText != "未连接" && st.statusText != "已断开"
        ) {
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp)
            ) {
                Text(
                    text = vm.humanStatus(st.statusText),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                )
            }
        }

        if (!st.connected && (st.connecting || st.reconnecting)) {
            SectionCard(if (st.reconnecting) "等待耳机回来" else "连接中…") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusPulseDot(color = MaterialTheme.colorScheme.primary, pulsing = true)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = vm.humanStatus(st.statusText),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (st.connecting) {
                    Spacer(Modifier.height(10.dp))
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (st.reconnecting) {
                        Button(onClick = { vm.reconnectLast() }) { Text("立即重连") }
                    }
                    OutlinedButton(onClick = { vm.disconnectByUser() }) {
                        Text(if (st.reconnecting) "取消重连" else "取消连接")
                    }
                }
            }
        }

        if (!st.connected) {
            // 未连接时如果有上次缓存电量，明确标注已断开非实时，不冒充实时
            if (st.batL >= 0 || st.batR >= 0 || st.batCase >= 0) {
                SectionCard("上次电量缓存（已断开 · 非实时）") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly
                    ) {
                        BatteryArcGauge("左耳", "上次", st.batL, charging = false, dimmed = true, animate = ui.animEnabled, size = 82.dp)
                        BatteryArcGauge("右耳", "上次", st.batR, charging = false, dimmed = true, animate = ui.animEnabled, size = 82.dp)
                        BatteryArcGauge(
                            label = "充电盒",
                            subLabel = if (st.batCase >= 0) "上次入盒" else "入盒可见",
                            percent = st.batCase,
                            charging = false,
                            dimmed = true,
                            animate = ui.animEnabled,
                            size = 82.dp
                        )
                    }
                }
            }

            val bonded = remember(refreshListTick, resumeTick, st.statusText) {
                val raw = try { ad.bondedDevices?.toList().orEmpty() } catch (_: SecurityException) { emptyList() }
                raw.sortedByDescending { earbudRank(it, vm.gaia.lastMac()) }
            }
            SectionCard {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "选择已配对设备",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    FilledTonalButton(
                        onClick = {
                            if (!hasBtPerm || !btEnabled) {
                                vm.showFeedback("刷新配对列表失败：请先开启蓝牙并授予权限", toastToo = true)
                            } else {
                                try {
                                    ad.bondedDevices
                                    refreshListTick++
                                    vm.showFeedback("已刷新配对列表", toastToo = false)
                                } catch (_: SecurityException) {
                                    vm.showFeedback("刷新配对列表失败：缺少蓝牙权限", toastToo = true)
                                }
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                        modifier = Modifier.height(32.dp)
                    ) { Text("刷新", style = MaterialTheme.typography.labelMedium) }
                }
                val lastMac = vm.gaia.lastMac()
                var lastShown = bonded.any { it.address.equals(lastMac, ignoreCase = true) }

                if (!lastShown && lastMac.isNotEmpty()) {
                    val fallbackDev = try { ad.getRemoteDevice(lastMac) } catch (_: IllegalArgumentException) { null }
                    if (fallbackDev != null) {
                        lastShown = true
                        val name = safeDeviceName(fallbackDev).ifEmpty { st.deviceName.ifEmpty { "上次耳机" } }
                        val isTargetConnecting = st.connecting && fallbackDev.address.equals(st.deviceMac, true)
                        DeviceRow(name, isLast = true, connecting = isTargetConnecting) {
                            vm.connectDevice(fallbackDev, byUser = true)
                        }
                    }
                }

                for (dev in bonded) {
                    val name = safeDeviceName(dev).ifEmpty { PrivacyMask.maskMac(dev.address) }
                    val isLast = dev.address.equals(lastMac, ignoreCase = true)
                    val isTargetConnecting = st.connecting && dev.address.equals(st.deviceMac, true)
                    DeviceRow(name, isLast = isLast, connecting = isTargetConnecting) {
                        vm.connectDevice(dev, byUser = true)
                    }
                }

                if (bonded.isEmpty() && !lastShown) {
                    Text(
                        text = "还没有已配对设备。先打开耳机盒盖让耳机进入配对，再到系统蓝牙里配对，回来点「刷新」。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(10.dp))
                    Button(onClick = onOpenBtSettings) { Text("去系统蓝牙配对") }
                }
            }
            return
        }

        // ==================== 已连接：Hero 视觉电量仪表主卡 ====================
        val rxFresh = rememberRxFresh(st)
        val stale = !st.usable || st.cachedBat || !rxFresh
        val total = if (st.batL >= 0 && st.batR >= 0) minOf(st.batL, st.batR) else maxOf(st.batL, st.batR)
        val predMins = if (!stale) {
            UsageTracker.predictMinutes(ctx, st.batL, st.batR, st.noiseMode)
        } else -1

        ElevatedCard(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 14.dp),
            shape = RoundedCornerShape(26.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp)
            ) {
                // 顶部状态与预计续航徽章
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        StatusPulseDot(
                            color = if (st.linkAlive && rxFresh) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                            pulsing = ui.animEnabled && st.usable && rxFresh
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = when {
                                !st.linkAlive -> "链路无响应 · 电量可能陈旧"
                                !rxFresh -> "已连接 · 同步中（数据可能陈旧）"
                                st.cachedBat -> "已连接 · 刷新电量中"
                                else -> "已连接 · 实时电量"
                            },
                            style = MaterialTheme.typography.labelLarge,
                            color = if (st.linkAlive && rxFresh) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = RoundedCornerShape(999.dp)
                    ) {
                        Text(
                            text = when {
                                !st.linkAlive -> "链路异常"
                                !rxFresh -> "等待同步"
                                predMins >= 0 -> "约可用 ${UsageTracker.fmtDur(predMins * 60000L)}"
                                else -> "续航学习中"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }

                Spacer(Modifier.height(16.dp))

                // 三圆环电量仪表盘（左耳 / 右耳 / 充电盒）
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    BatteryArcGauge(
                        label = "左耳",
                        subLabel = when {
                            !st.linkAlive || !rxFresh -> "陈旧"
                            st.cachedBat -> "上次"
                            else -> null
                        },
                        percent = st.batL,
                        charging = !stale && (st.chargeBits and 1) != 0,
                        dimmed = stale,
                        animate = ui.animEnabled
                    )
                    BatteryArcGauge(
                        label = "右耳",
                        subLabel = when {
                            !st.linkAlive || !rxFresh -> "陈旧"
                            st.cachedBat -> "上次"
                            else -> null
                        },
                        percent = st.batR,
                        charging = !stale && (st.chargeBits and 2) != 0,
                        dimmed = stale,
                        animate = ui.animEnabled
                    )
                    BatteryArcGauge(
                        label = "充电盒",
                        subLabel = when {
                            !st.linkAlive || !rxFresh -> if (st.batCase >= 0) "陈旧" else "待入盒"
                            st.batCaseLive -> "实时"
                            st.batCase >= 0 -> "上次"
                            else -> "待入盒"
                        },
                        percent = st.batCase,
                        charging = st.usable && rxFresh && st.batCaseLive && (st.chargeBits and 4) != 0,
                        dimmed = !st.usable || !rxFresh || (!st.batCaseLive && st.batCase < 0),
                        animate = ui.animEnabled
                    )
                }

                val lowCharging = (st.batL == total && (st.chargeBits and 1) != 0) ||
                    (st.batR == total && (st.chargeBits and 2) != 0)
                if (!stale && total in 0..20 && !lowCharging) {
                    Spacer(Modifier.height(10.dp))
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "耳机电量偏低（$total%），建议尽快放回充电盒",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                        )
                    }
                }

                Spacer(Modifier.height(14.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilledTonalButton(
                        onClick = { vm.refreshBattery() },
                        modifier = Modifier.weight(1f)
                    ) { Text("刷新电量") }
                    OutlinedButton(
                        onClick = { vm.disconnectByUser() },
                        modifier = Modifier.weight(1f)
                    ) { Text("断开连接") }
                }
            }
        }

        // ==================== 降噪模式大图标 2x2 可视化卡片 ====================
        val ancUnknown = !(st.noiseMode == 1 || st.noiseMode == 2 ||
            (st.noiseMode == 0 && (st.ancLevel == 1 || st.ancLevel == 4)))
        val ancConfirmedThisConn = rxFresh && st.ancConfirmedAt > 0L && st.ancConfirmedAt >= st.handshakeAt
        val ancPending = "noise" in ui.pendingKeys
        val ancTitle = "降噪模式" + when {
            ancPending -> "（切换中…）"
            !st.linkAlive -> "（链路无响应 · 未确认）"
            ancUnknown -> if (st.noiseMode == 0 && st.ancLevel >= 0) "（未知档位）" else "（读取中）"
            !ancConfirmedThisConn -> "（缓存 · 未确认）"
            else -> ""
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 4.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = ancTitle,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
            if (ui.devMode) {
                FilterChip(
                    selected = false,
                    onClick = { vm.refreshNoise() },
                    label = { Text("刷新560") }
                )
            }
        }

        val safeLevel = if (st.ancLevel == 1 || st.ancLevel == 4) st.ancLevel else 4
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                AncModeTile(
                    title = "均衡降噪",
                    subtitle = "日常强效降噪",
                    iconRes = R.drawable.ic_anc_balanced,
                    selected = st.noiseMode == 0 && st.ancLevel == 4,
                    enabled = !ancPending,
                    animate = ui.animEnabled,
                    onClick = { vm.setNoise(0, 4) },
                    modifier = Modifier.weight(1f)
                )
                AncModeTile(
                    title = "轻度降噪",
                    subtitle = "安静环境舒适",
                    iconRes = R.drawable.ic_anc_mild,
                    selected = st.noiseMode == 0 && st.ancLevel == 1,
                    enabled = !ancPending,
                    animate = ui.animEnabled,
                    onClick = { vm.setNoise(0, 1) },
                    modifier = Modifier.weight(1f)
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                AncModeTile(
                    title = "关闭降噪",
                    subtitle = "省电自然听感",
                    iconRes = R.drawable.ic_anc_off,
                    selected = st.noiseMode == 1,
                    enabled = !ancPending,
                    animate = ui.animEnabled,
                    onClick = { vm.setNoise(1, safeLevel) },
                    modifier = Modifier.weight(1f)
                )
                AncModeTile(
                    title = "通透模式",
                    subtitle = "清晰听见人声",
                    iconRes = R.drawable.ic_anc_trans,
                    selected = st.noiseMode == 2,
                    enabled = !ancPending,
                    animate = ui.animEnabled,
                    onClick = { vm.setNoise(2, safeLevel) },
                    modifier = Modifier.weight(1f)
                )
            }
            if (ancUnknown && !ancPending) {
                Text(
                    text = "还没读到当前降噪模式，点击上方任意一档即可直接切换。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 4.dp)
                )
            }
        }

        // ==================== 快捷开关双瓷砖（首页直达，带链路新鲜度/陈旧标注） ====================
        val lowLatStale = !st.usable || !rxFresh || st.lowLatencyConfirmedAt < st.handshakeAt
        val wearStale = !st.usable || !rxFresh || st.wearMonitorConfirmedAt < st.handshakeAt
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            QuickToggleTile(
                title = "游戏低延迟",
                state = st.lowLatency,
                stale = lowLatStale,
                linkAlive = st.linkAlive,
                pending = "lowlat" in ui.pendingKeys,
                onClick = {
                    if (st.lowLatency == 0 || st.lowLatency == 1) {
                        val next = if (st.lowLatency == 1) 0 else 1
                        vm.switchOp("lowlat", "游戏低延迟", 337, 593, next) { vm.gaia.st.lowLatency }
                    } else {
                        vm.refreshQuickToggles()
                    }
                },
                modifier = Modifier.weight(1f)
            )
            QuickToggleTile(
                title = "入耳检测",
                state = st.wearMonitor,
                stale = wearStale,
                linkAlive = st.linkAlive,
                pending = "wear" in ui.pendingKeys,
                onClick = {
                    if (st.wearMonitor == 0 || st.wearMonitor == 1) {
                        val next = if (st.wearMonitor == 1) 0 else 1
                        vm.switchOp("wear", "入耳检测", 259, 515, next) { vm.gaia.st.wearMonitor }
                    } else {
                        vm.refreshQuickToggles()
                    }
                },
                modifier = Modifier.weight(1f)
            )
        }

        // ==================== 快捷查找 ====================
        val findPending = "find" in ui.pendingKeys
        val ringing = st.usable && (ui.findTarget == 2 || ui.findTarget == 4 || st.findState in listOf(1, 2, 4))
        val ringStatus = when {
            !st.usable -> ""
            ui.findTarget == 2 || st.findState == 2 -> "（左耳响铃中）"
            ui.findTarget == 4 || st.findState == 4 -> "（右耳响铃中）"
            st.findState == 1 -> "（双耳响铃中）"
            else -> ""
        }
        SectionCard("快捷查找$ringStatus") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledTonalButton(
                    onClick = { vm.setFind(2) },
                    enabled = !findPending,
                    contentPadding = PaddingValues(horizontal = 8.dp),
                    modifier = Modifier.weight(1f)
                ) { Text("左耳响铃", maxLines = 1) }
                FilledTonalButton(
                    onClick = { vm.setFind(4) },
                    enabled = !findPending,
                    contentPadding = PaddingValues(horizontal = 8.dp),
                    modifier = Modifier.weight(1f)
                ) { Text("右耳响铃", maxLines = 1) }
            }
            Spacer(Modifier.height(8.dp))
            if (ringing) {
                Button(
                    onClick = { vm.setFind(0) },
                    enabled = !(findPending && ui.findTarget == 0),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                ) { Text("立即停止响铃", fontWeight = FontWeight.Bold) }
            } else {
                OutlinedButton(
                    onClick = { vm.setFind(0) },
                    enabled = !(findPending && ui.findTarget == 0),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                ) { Text("停止响铃") }
            }
        }

        SectionCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "固件  ${st.fwDisplayText}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                if (ui.devMode) {
                    FilledTonalButton(
                        onClick = { vm.refreshHardwareInfo() },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp)
                    ) { Text("刷新信息") }
                }
            }
        }
    }
}

@Composable
private fun AncModeTile(
    title: String,
    subtitle: String,
    iconRes: Int,
    selected: Boolean,
    enabled: Boolean,
    animate: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val bg by animateColorAsState(
        targetValue = if (selected) MaterialTheme.colorScheme.primaryContainer
        else MaterialTheme.colorScheme.surfaceContainerLow,
        animationSpec = tween(if (animate) 220 else 0),
        label = "ancBg-$title"
    )
    val fg by animateColorAsState(
        targetValue = if (selected) MaterialTheme.colorScheme.onPrimaryContainer
        else MaterialTheme.colorScheme.onSurface,
        animationSpec = tween(if (animate) 220 else 0),
        label = "ancFg-$title"
    )
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(20.dp),
        color = bg,
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
        ),
        modifier = modifier
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = title,
                tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp)
            )
            Spacer(Modifier.width(10.dp))
            Column {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    color = fg,
                    maxLines = 1
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (selected) fg.copy(alpha = 0.8f) else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun QuickToggleTile(
    title: String,
    state: Int,
    stale: Boolean,
    linkAlive: Boolean,
    pending: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val on = state == 1 && !stale
    val statusText = when {
        pending -> "设置中…"
        !linkAlive -> if (state == 1) "陈旧 · 已开启" else if (state == 0) "陈旧 · 已关闭" else "链路无响应"
        stale && state == 1 -> "待同步 · 已开启"
        stale && state == 0 -> "待同步 · 已关闭"
        state == 1 -> "已开启"
        state == 0 -> "已关闭"
        else -> "点按读取"
    }
    Surface(
        onClick = onClick,
        enabled = !pending,
        shape = RoundedCornerShape(18.dp),
        color = if (on) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, if (on) MaterialTheme.colorScheme.primary.copy(alpha = 0.4f) else MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                color = if (on) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
                maxLines = 1
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = statusText,
                style = MaterialTheme.typography.labelSmall,
                color = when {
                    !linkAlive -> MaterialTheme.colorScheme.error
                    on -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
        }
    }
}

@Composable
private fun DeviceRow(name: String, isLast: Boolean, connecting: Boolean, onConnect: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = name,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            if (isLast) {
                Spacer(Modifier.width(6.dp))
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = RoundedCornerShape(6.dp)
                ) {
                    Text(
                        text = "上次",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
        }
        Spacer(Modifier.width(8.dp))
        Button(
            onClick = onConnect,
            enabled = !connecting,
            contentPadding = PaddingValues(horizontal = 16.dp)
        ) { Text(if (connecting) "连接中…" else "连接") }
    }
}

@SuppressLint("MissingPermission")
private fun safeDeviceName(d: BluetoothDevice): String = try {
    d.name.orEmpty()
} catch (_: SecurityException) {
    ""
}

@SuppressLint("MissingPermission")
private fun earbudRank(d: BluetoothDevice, lastMac: String): Int {
    if (d.address.equals(lastMac, ignoreCase = true)) return 3
    val n = safeDeviceName(d).lowercase()
    val hints = listOf("iqoo", "vivo", "tws", "buds", "earbud", "headphone", "headset", "airpods", "freebuds", "耳机", "耳塞")
    if (hints.any { n.contains(it) }) return 2
    val bc = try { d.bluetoothClass } catch (_: SecurityException) { null }
    if (bc?.majorDeviceClass == BluetoothClass.Device.Major.AUDIO_VIDEO) return 1
    return 0
}
