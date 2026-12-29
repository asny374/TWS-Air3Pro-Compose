package com.asny374.twsair3pro.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.asny374.twsair3pro.data.ExportValidator
import com.asny374.twsair3pro.ui.MainUiState
import com.asny374.twsair3pro.ui.MainViewModel
import com.asny374.twsair3pro.ui.components.ConfirmActionDialog
import com.asny374.twsair3pro.ui.components.SectionCard
import kotlinx.coroutines.launch
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LogScreen(
    vm: MainViewModel,
    ui: MainUiState
) {
    val ctx = LocalContext.current
    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()
    var autoScroll by remember { mutableStateOf(true) }
    var showClearDialog by remember { mutableStateOf(false) }
    var pendingUnredacted by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }

    fun withRedactCheck(action: String, run: () -> Unit) {
        if (ui.redactLog) run() else pendingUnredacted = action to run
    }

    if (showClearDialog) {
        ConfirmActionDialog(
            title = "清空日志？",
            message = "当前日志会被删掉，删了找不回来。需要留底先复制或导出。",
            confirmLabel = "清空",
            onConfirm = { vm.clearLogs() },
            onDismiss = { showClearDialog = false }
        )
    }

    pendingUnredacted?.let { (action, run) ->
        ConfirmActionDialog(
            title = "脱敏已关，确定$action？",
            message = "日志里可能含耳机和手机的 MAC、SN 等信息，${action}出去别人就能看到。",
            confirmLabel = "确定$action",
            onConfirm = run,
            onDismiss = { pendingUnredacted = null }
        )
    }

    val lines = remember(ui.logVersion, ui.showSpamLog, ui.redactLog) {
        vm.gaia.logText()
            .split("\n")
            .takeLast(300)
            .filter { it.isNotEmpty() && (ui.showSpamLog || !vm.isSpamLog(it)) }
            .map { vm.redactDisplayLine(it) }
    }

    LaunchedEffect(lines.size, autoScroll) {
        if (autoScroll && lines.isNotEmpty()) {
            listState.scrollToItem(lines.lastIndex)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        SectionCard("日志") {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                OutlinedButton(onClick = { vm.setTab(3) }) { Text("返回设置") }
                FilledTonalButton(onClick = {
                    withRedactCheck("复制") {
                        when (val check = ExportValidator.validateForClipboard(vm.exportLogText(), "暂无日志可复制")) {
                            is ExportValidator.CheckResult.Fail -> vm.showFeedback(check.message, toastToo = true)
                            is ExportValidator.CheckResult.Ok -> {
                                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                if (cm == null) {
                                    vm.showFeedback("复制失败：剪贴板服务不可用", toastToo = true)
                                } else {
                                    try {
                                        cm.setPrimaryClip(ClipData.newPlainText("tws-log", check.text))
                                        vm.showFeedback("已复制", toastToo = true)
                                    } catch (e: RuntimeException) {
                                        vm.showFeedback("复制失败：系统拒绝写入剪贴板（可能超限）", toastToo = true)
                                    }
                                }
                            }
                        }
                    }
                }) { Text("复制全部") }
                FilledTonalButton(onClick = {
                    withRedactCheck("分享") {
                        when (val check = ExportValidator.validateForShare(vm.exportLogText(), "暂无日志可分享")) {
                            is ExportValidator.CheckResult.Fail -> vm.showFeedback(check.message, toastToo = true)
                            is ExportValidator.CheckResult.Ok -> {
                                try {
                                    val intent = Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_SUBJECT, "TWS轻控帧日志")
                                        putExtra(Intent.EXTRA_TEXT, check.text)
                                    }
                                    ctx.startActivity(Intent.createChooser(intent, "导出日志"))
                                } catch (_: Exception) {
                                    vm.showFeedback("分享失败：没有可用分享应用或超过系统限制，请改用「导出文件」", toastToo = true)
                                }
                            }
                        }
                    }
                }) { Text("分享") }
                Button(onClick = {
                    withRedactCheck("导出") { exportLogFile(ctx, vm) }
                }) { Text("导出文件") }
                OutlinedButton(onClick = { showClearDialog = true }) { Text("清空") }
            }
            Spacer(Modifier.height(8.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = ui.redactLog,
                    onClick = { vm.toggleRedactLog() },
                    label = { Text(if (ui.redactLog) "导出脱敏：开" else "导出脱敏：关") }
                )
                FilterChip(
                    selected = ui.showSpamLog,
                    onClick = { vm.toggleSpamLog() },
                    label = { Text(if (ui.showSpamLog) "折叠使用数据帧" else "展开使用数据帧") }
                )
                FilterChip(
                    selected = autoScroll,
                    onClick = {
                        autoScroll = !autoScroll
                        if (autoScroll && lines.isNotEmpty()) {
                            coroutineScope.launch { listState.scrollToItem(lines.lastIndex) }
                        }
                    },
                    label = { Text(if (autoScroll) "自动滚底：开" else "自动滚底：关") }
                )
            }
        }

        SectionCard(modifier = Modifier.weight(1f)) {
            if (lines.isEmpty()) {
                Text(
                    text = if (ui.logEnabled) "暂无日志" else "日志记录未开启，可在设置页打开「记录日志」。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                SelectionContainer {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize()
                    ) {
                        items(lines) { line ->
                            Text(
                                text = line,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun exportLogFile(ctx: Context, vm: MainViewModel) {
    val content = when (val check = ExportValidator.validateForFile(vm.exportLogText(), "暂无日志可导出")) {
        is ExportValidator.CheckResult.Fail -> {
            vm.showFeedback(check.message, toastToo = true)
            return
        }
        is ExportValidator.CheckResult.Ok -> check.text
    }
    var createdUri: android.net.Uri? = null
    try {
        val name = "TWS轻控日志-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())}.txt"
        val cv = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        }
        val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
        createdUri = uri
        if (uri == null) {
            vm.showFeedback("导出失败：没能写入 Download，检查存储空间后再试", toastToo = true)
            return
        }
        val os = ctx.contentResolver.openOutputStream(uri)
            ?: throw java.io.IOException("无法打开 Download 输出流")
        os.use { it.write(content.toByteArray(StandardCharsets.UTF_8)) }
        vm.showFeedback("已导出到 Download/$name", toastToo = true)
        try {
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            ctx.startActivity(Intent.createChooser(share, "分享日志文件"))
        } catch (_: Exception) {
        }
    } catch (e: Exception) {
        createdUri?.let {
            try { ctx.contentResolver.delete(it, null, null) } catch (_: Exception) {}
        }
        val detail = if (vm.gaia.devMode()) "（原始：${e.message}）" else ""
        vm.showFeedback("导出失败：没能写入 Download，检查存储空间后再试$detail", toastToo = true)
    }
}
