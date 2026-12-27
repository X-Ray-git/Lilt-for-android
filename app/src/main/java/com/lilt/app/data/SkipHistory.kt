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
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class SkipAction { SKIP, LIMIT, OFFLINE }
internal enum class SkipReason { REFUSED, EMPTY, MISMATCH }
internal data class SkipAttempt(val quality: String, val code: Int?, val reason: SkipReason)
internal data class SkipRecord(
    val time: Long, val title: String, val artist: String, val mid: String,
    val action: SkipAction, val attempts: List<SkipAttempt>,
)

private val qualityNames = mapOf("lossless" to "无损 SQ", "hq" to "高品质 HQ", "standard" to "标准")

internal fun SkipAttempt.description(): String {
    val message = when (reason) {
        SkipReason.REFUSED -> "播放请求被拒绝"
        SkipReason.EMPTY -> "未提供播放链接"
        SkipReason.MISMATCH -> "返回音质不符"
    }
    return "${qualityNames[quality] ?: "未知音质"} · $message" + (code?.let { " · 服务码 $it" } ?: "")
}

internal fun SkipAction.description(): String = when (this) {
    SkipAction.SKIP -> "已自动跳过"
    SkipAction.LIMIT -> "连续 3 首无法播放，已暂停"
    SkipAction.OFFLINE -> "离线且无完整缓存，已自动跳过"
}

internal fun List<SkipRecord>.exportSkipHistory(): String {
    val format = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT).withZone(ZoneId.systemDefault())
    return joinToString("\n\n") { record ->
        with(record.sanitized()) {
            buildString {
                appendLine(format.format(Instant.ofEpochMilli(time)))
                appendLine("《${title.ifBlank { "未知歌曲" }}》 - ${artist.ifBlank { "未知歌手" }}")
                appendLine("歌曲 MID  ${mid.ifBlank { "未知" }}")
                attempts.forEach { appendLine(it.description()) }
                append("处理结果  ${action.description()}")
            }
        }
    }
}

private val controlCharacters = Regex("[\\p{Cc}\\p{Zl}\\p{Zp}\\u202A-\\u202E\\u2066-\\u2069]+")
private val songMid = Regex("[a-zA-Z0-9_-]{1,128}")
private fun String.singleLine() = take(512).replace(controlCharacters, " ").trim()
private fun SkipRecord.sanitized() = copy(
    title = title.singleLine(), artist = artist.singleLine(), mid = mid.takeIf(songMid::matches).orEmpty(),
    attempts = attempts.filter { it.quality in qualityNames }.take(3),
)

/** Separate from DiagnosticLog because this opt-out history identifies individual tracks. */
internal class SkipHistory(
    private val directory: File,
    private val now: () -> Long = System::currentTimeMillis,
    private val preferences: SharedPreferences? = null,
) {
    constructor(context: Context) : this(
        File(context.noBackupFilesDir, "skip-history"),
        preferences = context.getSharedPreferences("lilt_settings", Context.MODE_PRIVATE),
    )

    private val file = File(directory, "skips.jsonl")
    private val temporary = File(directory, "skips.tmp")
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val mutableEnabled = MutableStateFlow(preferences?.getBoolean(ENABLED, true) ?: true)
    val enabled: StateFlow<Boolean> = mutableEnabled.asStateFlow()

    init {
        worker.launch {
            runCatching {
                Files.deleteIfExists(temporary.toPath())
                retained()
            }
        }
    }

    @Synchronized fun setEnabled(value: Boolean) {
        mutableEnabled.value = value
        preferences?.edit { putBoolean(ENABLED, value) }
    }

    @Synchronized fun record(entries: List<SkipRecord>) {
        if (!enabled.value || entries.isEmpty()) return
        val batch = entries.takeLast(MAX_RECORDS)
        // File errors must never stop playback or expose track names through the system log.
        worker.launch { runCatching { retained(batch) } }
    }

    suspend fun read(): List<SkipRecord> = worker.async { retained().asReversed() }.await()

    suspend fun clear() = worker.async {
        Files.deleteIfExists(temporary.toPath())
        Files.deleteIfExists(file.toPath())
        Unit
    }.await()

    /** Every operation runs on the same serial queue. Equal timestamps retain queue order. */
    private fun retained(batch: List<SkipRecord> = emptyList()): List<SkipRecord> {
        val cutoff = now() - RETENTION
        val lines = if (file.isFile) file.readLines() else emptyList()
        val records = (lines.mapNotNull { runCatching { decode(it) }.getOrNull() } + batch)
            .filter { it.time > cutoff }.sortedBy { it.time }.takeLast(MAX_RECORDS).map { it.sanitized() }
        val updated = records.map(::encode)
        if (updated != lines) {
            directory.mkdirs()
            try {
                temporary.bufferedWriter().use { writer ->
                    updated.forEach { writer.write(it); writer.newLine() }
                }
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } finally {
                Files.deleteIfExists(temporary.toPath())
            }
        }
        return records
    }

    private fun encode(entry: SkipRecord): String = with(entry) {
        JSONObject().put("time", time).put("title", title).put("artist", artist).put("mid", mid)
            .put("action", action.name).put("attempts", JSONArray().apply {
                attempts.forEach {
                    put(JSONObject().put("quality", it.quality).put("code", it.code).put("reason", it.reason.name))
                }
            }).toString()
    }

    private fun decode(line: String): SkipRecord = with(JSONObject(line)) {
        val attempts = getJSONArray("attempts")
        require(attempts.length() <= 3)
        SkipRecord(getLong("time"), getString("title"), getString("artist"), getString("mid"),
            SkipAction.valueOf(getString("action")), List(attempts.length()) { index ->
                val attempt = attempts.getJSONObject(index)
                SkipAttempt(attempt.getString("quality"), if (attempt.isNull("code")) null else attempt.getInt("code"),
                    SkipReason.valueOf(attempt.getString("reason")))
            })
    }

    companion object {
        const val MAX_RECORDS = 500
        private const val ENABLED = "skip_history_enabled"
        private const val RETENTION = 30 * 24 * 60 * 60 * 1000L
    }
}
