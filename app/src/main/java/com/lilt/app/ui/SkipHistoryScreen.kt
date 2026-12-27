package com.lilt.app.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lilt.app.LiltViewModel
import com.lilt.app.data.SkipAction
import com.lilt.app.data.SkipRecord
import com.lilt.app.data.description
import com.lilt.app.data.exportSkipHistory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable
internal fun SkipHistoryScreen(vm: LiltViewModel) {
    val history = vm.skipHistory
    val enabled by history.enabled.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val resolver = LocalContext.current.contentResolver
    var records by remember { mutableStateOf<List<SkipRecord>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var readFailed by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    var pendingExport by remember { mutableStateOf<Uri?>(null) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { pendingExport = it }

    fun perform(failure: String, action: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                action()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                vm.notify(failure)
            } finally {
                busy = false
            }
        }
    }

    fun refresh() = perform("无法读取自动跳过记录，请重试") {
        readFailed = true
        records = history.read()
        readFailed = false
    }
    LaunchedEffect(history) { refresh() }

    // The document picker may have recreated this screen. Wait for the initial read.
    LaunchedEffect(pendingExport, busy) {
        val uri = pendingExport ?: return@LaunchedEffect
        if (busy) return@LaunchedEffect
        pendingExport = null
        perform("无法导出自动跳过记录，请重试") {
            val snapshot = history.read()
            records = snapshot
            check(snapshot.isNotEmpty())
            withContext(Dispatchers.IO) {
                checkNotNull(resolver.openOutputStream(uri)).bufferedWriter().use { it.write(snapshot.exportSkipHistory()) }
            }
            vm.notify("自动跳过记录已导出")
        }
    }

    val idle = !busy && pendingExport == null
    val pauses = remember(records) { records.count { it.action == SkipAction.LIMIT } }
    val offline = remember(records) { records.count { it.action == SkipAction.OFFLINE } }
    LazyColumn(Modifier.fillMaxSize().navigationBarsPadding(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = topPadding(8.dp), bottom = 32.dp)) {
        item {
            CircleAction(Glyph.Back, "返回", MaterialTheme.colorScheme.surface, Modifier.offset(x = (-4).dp),
                shadow = true, onClick = vm::back)
            Text("自动跳过记录", Modifier.padding(top = 14.dp, bottom = 20.dp), style = MaterialTheme.typography.headlineLarge)
            GroupCard {
                SettingsToggleRow(Glyph.Clock, "保存自动跳过记录", enabled,
                    "仅记录自动跳过的歌曲和连续 3 首失败后暂停的歌曲", history::setEnabled)
                RowDivider()
                Row(Modifier.fillMaxWidth()) {
                    QuietTextButton({
                        runCatching { export.launch("Lilt-skip-history.txt") }
                            .onFailure { vm.notify("无法打开文件选择器") }
                    }, Modifier.weight(1f), enabled = idle && records.isNotEmpty()) {
                        AppIcon(Glyph.Download, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("导出记录")
                    }
                    QuietTextButton({ confirmClear = true }, Modifier.weight(1f), enabled = idle && (readFailed || records.isNotEmpty()),
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                        AppIcon(Glyph.Trash, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("清空记录")
                    }
                }
            }
            Text("记录仅保存在本机，不会自动上传。保留最近 30 天，最多 500 条。导出的文件包含歌名、歌手和歌曲 MID，分享前请留意隐私。",
                Modifier.padding(horizontal = 2.dp, vertical = 10.dp), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(if (records.isEmpty()) "最近记录" else "跳过 ${records.size - pauses} 次 · 连续失败暂停 $pauses 次",
                        style = MaterialTheme.typography.titleSmall)
                    if (offline > 0) Text("其中 $offline 次因离线且没有完整缓存而跳过",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconAction(Glyph.Refresh, "刷新记录", enabled = idle, iconSize = 20.dp,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant, onClick = ::refresh)
            }
        }
        if (records.isEmpty()) item {
            when {
                busy -> LoadingState()
                readFailed -> EmptyState("无法读取记录", glyph = Glyph.Alert, action = "重试", onAction = ::refresh)
                else -> EmptyState("暂无自动跳过记录", if (enabled) "发生自动跳过或连续失败暂停后，可在这里查看原因" else "已关闭记录",
                    glyph = Glyph.Clock)
            }
        }
        items(records) { record -> SkipRecordCard(record) }
    }
    if (confirmClear) {
        LiltDialog("清空自动跳过记录？", "清空", onDismiss = { confirmClear = false }, destructive = true,
            onConfirm = {
                confirmClear = false
                perform("无法清空自动跳过记录，请重试") {
                    history.clear()
                    records = emptyList()
                    readFailed = false
                    vm.notify("自动跳过记录已清空")
                }
            }) { Text("只删除本机的自动跳过记录，诊断日志和已导出的文件不受影响。") }
    }
}

private val skipTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT)

@Composable
private fun SkipRecordCard(record: SkipRecord) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    GroupCard(Modifier.padding(top = 10.dp), vertical = 14.dp) {
        Text(skipTime.format(Instant.ofEpochMilli(record.time).atZone(ZoneId.systemDefault())),
            style = MaterialTheme.typography.bodySmall, color = muted)
        Text(record.title.ifBlank { "未知歌曲" }, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.titleSmall)
        Text(record.artist.ifBlank { "未知歌手" }, style = MaterialTheme.typography.bodyMedium, color = muted)
        if (record.mid.isNotBlank()) SelectionContainer {
            Text("MID  ${record.mid}", style = MaterialTheme.typography.bodySmall, color = muted)
        }
        RowDivider(Modifier.padding(vertical = 10.dp))
        record.attempts.forEach { Text(it.description(), style = MaterialTheme.typography.bodyMedium, color = muted) }
        Text(record.action.description(), Modifier.padding(top = if (record.attempts.isEmpty()) 0.dp else 6.dp),
            style = MaterialTheme.typography.labelLarge,
            color = if (record.action == SkipAction.LIMIT) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
    }
}
