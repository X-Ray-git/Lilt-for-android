package com.lilt.app.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun DiagnosticsScreen(vm: LiltViewModel) {
    val log = vm.diagnostics
    val enabled by log.enabled.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val resolver = LocalContext.current.contentResolver
    var entries by remember { mutableStateOf<List<String>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    var readFailed by remember { mutableStateOf(false) }

    fun perform(failure: String, operation: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                operation()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                vm.notify(failure)
            } finally {
                busy = false
            }
        }
    }

    fun refresh() = perform("无法读取诊断日志，请重试") {
        readFailed = true
        entries = withContext(Dispatchers.IO) {
            log.read().lineSequence().filter { it.isNotBlank() }.toList().asReversed()
        }
        readFailed = false
    }
    LaunchedEffect(log) { refresh() }

    // If Android recreated the screen while the picker was open, wait for the
    // initial read before writing the displayed snapshot in chronological order.
    var pendingExport by remember { mutableStateOf<Uri?>(null) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { pendingExport = it }
    LaunchedEffect(pendingExport, busy) {
        val uri = pendingExport ?: return@LaunchedEffect
        if (busy) return@LaunchedEffect
        pendingExport = null
        val snapshot = entries
        perform("无法导出日志，请重试") {
            check(snapshot.isNotEmpty())
            withContext(Dispatchers.IO) {
                checkNotNull(resolver.openOutputStream(uri)).bufferedWriter().use { writer ->
                    snapshot.asReversed().joinTo(writer, "\n")
                }
            }
            vm.notify("诊断日志已导出")
        }
    }
    val idle = !busy && pendingExport == null
    LazyColumn(Modifier.fillMaxSize().navigationBarsPadding(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = topPadding(8.dp), bottom = 32.dp)) {
        item {
            CircleAction(Glyph.Back, "返回", MaterialTheme.colorScheme.surface, Modifier.offset(x = (-4).dp),
                shadow = true, onClick = vm::back)
            Text("诊断日志", Modifier.padding(top = 14.dp, bottom = 20.dp), style = MaterialTheme.typography.headlineLarge)
            GroupCard {
                SettingsToggleRow(Glyph.Clock, "记录诊断日志", enabled,
                    "记录登录、续期、播放失败和音质降级情况，不含账号、登录凭据或听歌记录", log::setEnabled)
                RowDivider()
                Row(Modifier.fillMaxWidth()) {
                    QuietTextButton({
                        runCatching { export.launch("Lilt-diagnostics.txt") }
                            .onFailure { vm.notify("无法打开文件选择器") }
                    }, Modifier.weight(1f), enabled = idle && entries.isNotEmpty()) {
                        AppIcon(Glyph.Download, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("导出日志")
                    }
                    QuietTextButton({ confirmClear = true }, Modifier.weight(1f), enabled = idle && (readFailed || entries.isNotEmpty()),
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                        AppIcon(Glyph.Trash, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("清空日志")
                    }
                }
            }
            Text("日志仅保存在本机，不会自动上传。最多保留 7 天，总大小不超过 1 MB。",
                Modifier.padding(horizontal = 2.dp, vertical = 10.dp), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("最近记录", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                IconAction(Glyph.Refresh, "刷新日志", enabled = idle, iconSize = 20.dp,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant, onClick = ::refresh)
            }
        }
        if (entries.isEmpty()) item {
            when {
                busy -> LoadingState()
                readFailed -> EmptyState("无法读取日志", glyph = Glyph.Alert, action = "重试", onAction = ::refresh)
                else -> EmptyState("暂无诊断日志", if (enabled) "登录、续期、播放失败或音质降级后，记录会显示在这里" else "日志记录已关闭",
                    glyph = Glyph.Clock)
            }
        }
        itemsIndexed(entries) { index, line ->
            val top = if (index == 0) 22.dp else 0.dp
            val bottom = if (index == entries.lastIndex) 22.dp else 0.dp
            Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface,
                RoundedCornerShape(top, top, bottom, bottom)).padding(horizontal = 16.dp)) {
                if (index > 0) RowDivider()
                Text(line.substringBefore("  "), Modifier.padding(top = 12.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                Text(line.substringAfter("  "), Modifier.padding(top = 3.dp, bottom = 12.dp),
                    style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
    if (confirmClear) {
        LiltDialog("清空诊断日志？", "清空", onDismiss = { confirmClear = false }, destructive = true,
            onConfirm = {
                confirmClear = false
                perform("无法清空日志，请重试") {
                    log.clear()
                    entries = emptyList()
                    readFailed = false
                    vm.notify("诊断日志已清空")
                }
            }) { Text("只删除本机的诊断记录，不影响登录状态和已导出的文件。") }
    }
}
