package com.asny374.twsair3pro.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.asny374.twsair3pro.bluetooth.DualDevice
import com.asny374.twsair3pro.bluetooth.GaiaState
import com.asny374.twsair3pro.data.PrivacyMask
import com.asny374.twsair3pro.ui.MainUiState
import com.asny374.twsair3pro.ui.MainViewModel
import com.asny374.twsair3pro.ui.components.ConfirmActionDialog
import com.asny374.twsair3pro.ui.components.SectionCard
import com.asny374.twsair3pro.ui.components.SettingDropdownRow
import com.asny374.twsair3pro.ui.components.SettingSwitchRow

@Composable
fun NotConnectedCard(
    vm: MainViewModel,
    st: GaiaState,
    hasBtPerm: Boolean,
    btEnabled: Boolean,
    onGoHome: () -> Unit
) {
    val ad = vm.adapter()
    val isStaleLink = st.connected && st.handshakeOk && !st.linkAlive
    val isBusyConn = !st.connected && (st.connecting || st.reconnecting)
    val title = when {
        isStaleLink -> "链路无响应"
        st.reconnecting -> "重连中…"
        st.connecting -> "连接中…"
        else -> "未连接"
    }
    val hint = when {
        !hasBtPerm -> "还没给蓝牙权限，先回首页处理。"
        ad == null -> "这台手机没有蓝牙，用不了耳机控制。"
        !btEnabled -> "蓝牙没开，先回首页打开蓝牙。"
        isStaleLink -> "耳机已连接但暂时未回应，可点「立即探活」恢复或回首页重新连接。"
        isBusyConn -> vm.humanStatus(st.statusText)
        else -> "先回首页连接耳机后再调整手势与功能。"
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        SectionCard(title) {
            Text(
                text = hint,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (isStaleLink) {
                    Button(onClick = { vm.probeLink() }) { Text("立即探活") }
                    OutlinedButton(onClick = onGoHome) { Text("去首页") }
                } else {
                    Button(onClick = onGoHome) { Text("去首页") }
                    if (!isBusyConn && vm.gaia.lastMac().isNotEmpty() && hasBtPerm && btEnabled) {
                        OutlinedButton(onClick = { vm.reconnectLast() }) { Text("连接上次耳机") }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ControlScreen(
    vm: MainViewModel,
    st: GaiaState,
    ui: MainUiState,
    hasBtPerm: Boolean,
    btEnabled: Boolean
) {
    if (!st.usable) {
        NotConnectedCard(vm = vm, st = st, hasBtPerm = hasBtPerm, btEnabled = btEnabled, onGoHome = { vm.setTab(0) })
        return
    }

    var deleteTarget by remember { mutableStateOf<DualDevice?>(null) }

    deleteTarget?.let { target ->
        ConfirmActionDialog(
            title = "删除配对记录？",
            message = "会把「${target.name}」从耳机的双连接配对记录里删掉，之后要用需重新配对。",
            confirmLabel = "删除",
            onConfirm = { vm.deleteDualPairing(target) },
            onDismiss = { deleteTarget = null }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        val subTabs = listOf("手势操作", "功能与双连")
        SingleChoiceSegmentedButtonRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 12.dp)
        ) {
            subTabs.forEachIndexed { idx, label ->
                SegmentedButton(
                    selected = ui.controlSubTab == idx,
                    onClick = { vm.setControlSubTab(idx) },
                    shape = SegmentedButtonDefaults.itemShape(index = idx, count = subTabs.size)
                ) { Text(label) }
            }
        }

        if (ui.controlSubTab == 0) {
            val doubleNames = listOf("播放/暂停", "上一首", "下一首", "语音助手", "翻译模式", "无")
            val doubleLeftCodes = listOf(1, 2, 3, 0, 5, 6)
            val doubleRightCodes = listOf(17, 18, 19, 16, 21, 22)
            val doublePending = "double" in ui.pendingKeys

            SectionCard("双击") {
                SettingDropdownRow(
                    label = "左耳双击",
                    names = doubleNames,
                    codes = doubleLeftCodes,
                    current = st.doubleL,
                    enabled = st.doubleR >= 0,
                    isPending = doublePending,
                    onSelect = { vm.setDoubleGesture(isLeft = true, code = it) }
                )
                SettingDropdownRow(
                    label = "右耳双击",
                    names = doubleNames,
                    codes = doubleRightCodes,
                    current = st.doubleR,
                    enabled = st.doubleL >= 0,
                    isPending = doublePending,
                    onSelect = { vm.setDoubleGesture(isLeft = false, code = it) }
                )
            }

            val longNames = listOf("开/关降噪", "开/关通透", "降噪↔通透", "三档循环", "无")
            val longCodes = listOf(8, 9, 10, 11, 255)
            val longPending = "long" in ui.pendingKeys

            SectionCard("长按") {
                SettingDropdownRow(
                    label = "左耳长按",
                    names = longNames,
                    codes = longCodes,
                    current = st.longL,
                    enabled = st.longR >= 0,
                    isPending = longPending,
                    onSelect = { vm.setLongOrTripleGesture(isLong = true, isLeft = true, code = it) }
                )
                SettingDropdownRow(
                    label = "右耳长按",
                    names = longNames,
                    codes = longCodes,
                    current = st.longR,
                    enabled = st.longL >= 0,
                    isPending = longPending,
                    onSelect = { vm.setLongOrTripleGesture(isLong = true, isLeft = false, code = it) }
                )
            }

            val tripleNames = listOf("上一首", "下一首", "语音助手", "翻译", "无")
            val tripleCodes = listOf(6, 7, 3, 5, 255)
            val triplePending = "triple" in ui.pendingKeys

            SectionCard("三击") {
                SettingDropdownRow(
                    label = "左耳三击",
                    names = tripleNames,
                    codes = tripleCodes,
                    current = st.tripleL,
                    enabled = st.tripleR >= 0,
                    isPending = triplePending,
                    onSelect = { vm.setLongOrTripleGesture(isLong = false, isLeft = true, code = it) }
                )
                SettingDropdownRow(
                    label = "右耳三击",
                    names = tripleNames,
                    codes = tripleCodes,
                    current = st.tripleR,
                    enabled = st.tripleL >= 0,
                    isPending = triplePending,
                    onSelect = { vm.setLongOrTripleGesture(isLong = false, isLeft = false, code = it) }
                )
            }

            FilledTonalButton(
                onClick = { vm.refreshGestures() },
                modifier = Modifier.padding(top = 2.dp, bottom = 12.dp)
            ) { Text("刷新手势配置") }
        } else {
            SectionCard("佩戴与播放") {
                SettingSwitchRow(
                    label = "入耳检测",
                    value = st.wearMonitor,
                    isPending = "wear" in ui.pendingKeys,
                    onToggle = { vm.switchOp("wear", "入耳检测", 259, 515, it) { vm.gaia.st.wearMonitor } }
                )
                SettingSwitchRow(
                    label = "自动播放",
                    value = st.autoPlay,
                    isPending = "autoplay" in ui.pendingKeys,
                    onToggle = { vm.switchOp("autoplay", "自动播放", 267, 523, it) { vm.gaia.st.autoPlay } }
                )
                SettingSwitchRow(
                    label = "游戏低延迟",
                    value = st.lowLatency,
                    isPending = "lowlat" in ui.pendingKeys,
                    onToggle = { vm.switchOp("lowlat", "游戏低延迟", 337, 593, it) { vm.gaia.st.lowLatency } }
                )
                SettingSwitchRow(
                    label = "听力保护",
                    value = st.hearing,
                    isPending = "hearing" in ui.pendingKeys,
                    onToggle = { vm.switchOp("hearing", "听力保护", 338, 594, it) { vm.gaia.st.hearing } }
                )
                if (ui.devMode) {
                    SettingSwitchRow(
                        label = "听力提示音",
                        value = st.hearingTone,
                        isPending = "htone" in ui.pendingKeys,
                        onToggle = { vm.switchOp("htone", "听力提示音", 339, 595, it) { vm.gaia.st.hearingTone } }
                    )
                    SettingDropdownRow(
                        label = "麦克风模式",
                        names = listOf("0", "1", "2"),
                        codes = listOf(0, 1, 2),
                        current = st.micMode,
                        isPending = "mic" in ui.pendingKeys,
                        onSelect = { code ->
                            vm.sendOp(
                                key = "mic",
                                label = "麦克风模式",
                                successText = "麦克风模式已设置",
                                ackCmd = 260,
                                confirmCmds = intArrayOf(516),
                                checker = { vm.gaia.st.micMode == code },
                                sendAction = { vm.gaia.sendAwaitWrite(260, code).isSuccess },
                                rollbackQuery = { if (vm.gaia.usable()) vm.gaia.sendForce(516) },
                                readbackCmd = 516
                            )
                        }
                    )
                    SettingDropdownRow(
                        label = "AOV",
                        names = listOf("0", "1"),
                        codes = listOf(0, 1),
                        current = st.aov,
                        isPending = "aov" in ui.pendingKeys,
                        onSelect = { code ->
                            vm.sendOp(
                                key = "aov",
                                label = "AOV",
                                successText = "AOV 已设置",
                                ackCmd = 261,
                                confirmCmds = intArrayOf(517),
                                checker = { vm.gaia.st.aov == code },
                                sendAction = { vm.gaia.sendAwaitWrite(261, code).isSuccess },
                                rollbackQuery = { if (vm.gaia.usable()) vm.gaia.sendForce(517) },
                                readbackCmd = 517
                            )
                        }
                    )
                }
                Spacer(Modifier.height(6.dp))
                FilledTonalButton(onClick = { vm.refreshFeatures() }) { Text("刷新状态") }
            }

            SectionCard("双设备连接") {
                val dualBusy = "dual" in ui.pendingKeys || "dualsw" in ui.pendingKeys || "dualdel" in ui.pendingKeys
                SettingSwitchRow(
                    label = "双连接开关",
                    value = st.dualSwitch,
                    isPending = "dual" in ui.pendingKeys,
                    onToggle = { vm.setDualSwitch(it) }
                )
                if (st.dualDevices.isEmpty()) {
                    Text(
                        text = "暂无已读取的双连设备记录，可点「刷新双连」重新获取。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
                st.dualDevices.forEach { dev ->
                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                    val stateTxt = when (dev.state) {
                        2 -> "活动播放"
                        1 -> "已连"
                        0 -> "未连"
                        else -> "状态未知"
                    }
                    Text(dev.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                    Text("${PrivacyMask.maskMac(dev.mac)} · $stateTxt", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(6.dp))
                    val compactPad = PaddingValues(horizontal = 12.dp, vertical = 0.dp)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        val switchingThis = "dualsw" in ui.pendingKeys &&
                            dev.mac == ui.dualPendingMac && ui.dualPendingAction == "switch"
                        val disconnThis = "dualsw" in ui.pendingKeys &&
                            dev.mac == ui.dualPendingMac && ui.dualPendingAction == "disconnect"
                        Button(
                            onClick = { vm.dualSwitchTo(dev) },
                            enabled = !dualBusy && dev.state != 2,
                            contentPadding = compactPad
                        ) { Text(if (switchingThis) "设置中…" else if (dev.state == 2) "当前活动" else "切换到它") }
                        OutlinedButton(
                            onClick = { vm.dualDisconnect(dev) },
                            enabled = !dualBusy,
                            contentPadding = compactPad
                        ) { Text(if (disconnThis) "设置中…" else "断开") }
                        OutlinedButton(
                            onClick = { deleteTarget = dev },
                            enabled = !dualBusy,
                            contentPadding = compactPad,
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
                        ) { Text(if ("dualdel" in ui.pendingKeys) "设置中…" else "删除") }
                    }
                }
                Spacer(Modifier.height(10.dp))
                FilledTonalButton(onClick = { vm.refreshDual() }) { Text("刷新双连") }
            }

            SectionCard("固件与设备信息") {
                Text(
                    text = "固件版本：${st.fwDisplayText}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                if (ui.devMode) {
                    Spacer(Modifier.height(4.dp))
                    val primaryStr = when (st.primary) { 0 -> "左耳"; 1 -> "右耳"; else -> if (st.primary >= 0) st.primary.toString() else "未知" }
                    if (st.model >= 0) {
                        Text("型号码：${st.model} · 主耳：$primaryStr", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (st.project.isNotEmpty() || st.platform.isNotEmpty()) {
                        Text("项目 / 平台：${st.project.ifEmpty { "-" }} / ${st.platform.ifEmpty { "-" }}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (st.sn.isNotEmpty()) {
                        Text("序列号 SN：${PrivacyMask.maskSn(st.sn)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (st.localMac.isNotEmpty()) {
                        Text("本机地址：${PrivacyMask.maskMac(st.localMac)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (st.caps.isNotEmpty()) {
                        Text("能力表：${st.caps}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Spacer(Modifier.height(8.dp))
                    FilledTonalButton(onClick = { vm.refreshHardwareInfo() }) { Text("刷新硬件信息") }
                }
            }
        }
    }
}
