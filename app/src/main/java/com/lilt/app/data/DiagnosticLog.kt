package com.lilt.app.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The only messages that can be written or exported. No raw response or exception text. */
enum class DiagnosticEvent(internal val label: String) {
    QQ_LOGIN("QQ 扫码登录成功"),
    WECHAT_LOGIN("微信扫码登录成功"),
    SESSION_RESTORED("已读取本地登录状态"),
    SESSION_READ_FAILED("读取本地登录状态失败"),
    REFRESH_EARLY("凭据即将到期，尝试提前续期"),
    REFRESH_EXPIRED("凭据已到期，尝试续期"),
    REFRESH_REJECTED("请求被拒绝，尝试续期"),
    REFRESH_SUCCESS("续期成功"),
    REFRESH_TEMPORARY_FAILURE("续期暂时失败，保留登录状态"),
    REFRESH_DENIED("续期请求被拒绝"),
    DEVICE_SETUP_DEFERRED("设备信息暂未就绪，续期时重试"),
    DEVICE_SETUP_FAILED("续期设备初始化失败"),
    FEATURE_REJECTED("个别请求被拒绝，保留登录状态"),
    REFRESH_UNAVAILABLE("缺少续期凭据"),
    SESSION_CLEARED("已清除失效的登录状态"),
    SIGNED_OUT("已主动退出登录"),
    SESSION_SAVE_FAILED("保存本地登录状态失败"),
}

/** Application-scoped. All file operations use the same serial IO queue, including reads and clears. */
class DiagnosticLog internal constructor(
    private val directory: File,
    private val now: () -> Long = System::currentTimeMillis,
    private val maxBytes: Int = 1024 * 1024,
    private val preferences: SharedPreferences? = null,
) {
    constructor(context: Context) : this(
        File(context.noBackupFilesDir, "diagnostics"),
        preferences = context.getSharedPreferences("lilt_settings", Context.MODE_PRIVATE),
    )

    private val file = File(directory, "session.log")
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val mutableEnabled = MutableStateFlow(preferences?.getBoolean(ENABLED, true) ?: true)
    val enabled: StateFlow<Boolean> = mutableEnabled.asStateFlow()
    private var previous: Entry? = null
    private var oldest: Long? = null
    private var bytes = 0

    init {
        // Expire old records on startup even if logging has since been turned off.
        worker.launch { runCatching { retained(now()) } }
    }

    @Synchronized fun setEnabled(value: Boolean) {
        mutableEnabled.value = value
        preferences?.edit { putBoolean(ENABLED, value) }
    }

    @Synchronized fun record(
        event: DiagnosticEvent,
        code: Int? = null,
        lifetimeSeconds: Long? = null,
        refreshable: Boolean? = null,
    ) {
        if (!enabled.value) return
        val entry = Entry(now(), event, code, lifetimeSeconds?.takeIf { it > 0 }, refreshable)
        previous?.let {
            if (entry.time - it.time in 0L until 60_000L && entry == it.copy(time = entry.time)) return
        }
        previous = entry
        worker.launch {
            // Diagnostic failures must never cancel a login or write to the system log.
            runCatching {
                val size = entry.size()
                if (size > maxBytes) return@runCatching
                if (bytes + size > maxBytes) {
                    // Leave space for a batch of new events instead of rewriting a full file on every append.
                    retained(entry.time, maxOf(size, maxBytes / 8))
                } else if (oldest?.let { entry.time - it >= WEEK } == true) {
                    retained(entry.time)
                }
                directory.mkdirs()
                file.appendText(entry.line() + "\n")
                bytes += size
                oldest = minOf(oldest ?: entry.time, entry.time)
            }
        }
    }

    suspend fun read(): String = worker.async {
        val format = TIME.withZone(ZoneId.systemDefault())
        retained(now()).joinToString("\n") { format.format(Instant.ofEpochMilli(it.time)) + "  " + it.message() }
    }.await()

    suspend fun clear() = synchronized(this) {
        previous = null
        worker.async {
            if (!file.delete() && file.exists()) throw IOException("无法清空诊断日志")
            oldest = null
            bytes = 0
        }
    }.await()

    /** Scan only at startup, on display/export, or when an age/size boundary is reached. */
    private fun retained(time: Long, reserve: Int = 0): List<Entry> {
        val lines = if (file.isFile) file.readLines() else emptyList()
        val entries = lines.mapNotNull(Entry::parse).filter { it.time > time - WEEK }.sortedBy { it.time }
        bytes = entries.sumOf { it.size() }
        var first = 0
        while (first < entries.size && bytes + reserve > maxBytes) bytes -= entries[first++].size()
        val keep = entries.subList(first, entries.size)
        if (keep.size != lines.size) {
            file.bufferedWriter().use { out -> keep.forEach { out.write(it.line()); out.newLine() } }
        }
        oldest = keep.firstOrNull()?.time
        return keep
    }

    private data class Entry(
        val time: Long, val event: DiagnosticEvent, val code: Int?, val lifetime: Long?, val refreshable: Boolean?,
    ) {
        fun line() = listOf(time, event.name, code, lifetime, refreshable).joinToString("|") { it?.toString().orEmpty() }

        // Bound both the ASCII file and the rendered UTF-8 export, including timestamp and newline.
        fun size() = maxOf(line().length + 1, message().toByteArray().size + 17)

        fun message() = buildString {
            append(event.label)
            if (code != null) append("，服务码 $code")
            if (lifetime != null) {
                append("，凭据有效期 ")
                if (lifetime % 3600 == 0L) append("${lifetime / 3600} 小时") else append("$lifetime 秒")
            }
            if (refreshable != null) append(if (refreshable) "，有续期凭据" else "，无续期凭据")
        }

        companion object {
            // Reconstruct from the allowlist, never copy arbitrary file contents into an export.
            fun parse(line: String): Entry? {
                val fields = line.split('|')
                if (fields.size != 5) return null
                val time = fields[0].toLongOrNull() ?: return null
                val event = DiagnosticEvent.entries.find { it.name == fields[1] } ?: return null
                return Entry(time, event, fields[2].toIntOrNull(), fields[3].toLongOrNull(),
                    fields[4].toBooleanStrictOrNull()).takeIf { it.line() == line }
            }
        }
    }

    private companion object {
        const val ENABLED = "diagnostic_log_enabled"
        const val WEEK = 7 * 24 * 60 * 60 * 1000L
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss", Locale.ROOT)
    }
}
