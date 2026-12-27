package com.lilt.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SkipHistoryTest {
    @get:Rule val temporary = TemporaryFolder()
    private val start = 1_800_000_000_000L
    private val skipped = SkipRecord(start, "雨夜", "甲 / 乙", "a_0-9", SkipAction.SKIP, listOf(
        SkipAttempt("lossless", 104003, SkipReason.REFUSED),
        SkipAttempt("hq", 12, SkipReason.EMPTY),
        SkipAttempt("standard", null, SkipReason.MISMATCH),
    ))

    @Test fun orderedAttemptsDuplicatesAndPauseSurviveRestart() = runBlocking<Unit> {
        val directory = temporary.newFolder()
        val history = SkipHistory(directory, now = { start + 100 })
        val paused = skipped.copy(time = start + 100, title = "海边", action = SkipAction.LIMIT)
        history.record(listOf(skipped))
        history.record(listOf(skipped, paused))
        val expected = listOf(paused, skipped, skipped)
        assertEquals(expected, history.read())
        val restored = SkipHistory(directory, now = { start + 100 }).read()
        assertEquals(expected, restored)
        val text = restored.exportSkipHistory()
        assertTrue(text.contains("《雨夜》 - 甲 / 乙"))
        assertTrue(text.contains("a_0-9"))
        assertTrue(text.contains("无损 SQ · 播放请求被拒绝 · 服务码 104003"))
        assertTrue(text.contains("高品质 HQ · 未提供播放链接 · 服务码 12"))
        assertTrue(text.contains("标准 · 返回音质不符\n"))
        assertTrue(text.contains("连续 3 首无法播放，已暂停"))
        assertTrue(text.contains("已自动跳过"))
    }

    @Test fun offlineBatchKeepsLastFiveHundredEvenWithIdenticalTimestamps() = runBlocking<Unit> {
        val directory = temporary.newFolder()
        val history = SkipHistory(directory, now = { start })
        history.record(listOf(skipped))
        val batch = (1..510).map { skipped.copy(mid = "t$it", action = SkipAction.OFFLINE, attempts = emptyList()) }
        history.record(batch)
        history.record(listOf(skipped))
        val kept = history.read()
        assertEquals(listOf(skipped) + batch.takeLast(499).asReversed(), kept)
        assertEquals(500, directory.listFiles()!!.single().readLines().size)
        val text = listOf(kept[1]).exportSkipHistory()
        assertTrue(text.contains("离线且无完整缓存"))
        assertFalse(text.contains("服务码"))
    }

    @Test fun disabledHistoryStillExpiresEntriesAtThirtyDays() = runBlocking<Unit> {
        val directory = temporary.newFolder()
        var now = start + 100
        val history = SkipHistory(directory, now = { now })
        assertTrue(history.enabled.value)
        val later = skipped.copy(time = now, title = "后来的歌")
        history.record(listOf(skipped, later))
        history.setEnabled(false)
        assertFalse(history.enabled.value)
        history.record(listOf(later))
        assertEquals(listOf(later, skipped), history.read())
        now = start + 30L * 24 * 60 * 60 * 1000
        assertEquals(listOf(later), history.read())
        assertFalse(directory.listFiles()!!.single().readText().contains(skipped.title))
        now += 100
        assertTrue(SkipHistory(directory, now = { now }).read().isEmpty())
    }

    @Test fun ignoresCorruptRowsAndFiltersControlCharactersAndInvalidIds() = runBlocking<Unit> {
        val directory = temporary.newFolder()
        val history = SkipHistory(directory, now = { start })
        history.record(listOf(skipped.copy(
            title = "歌\n名\t☺", artist = "艺\u2028人", mid = "https://example.org/secret",
            attempts = listOf(SkipAttempt("secret", 1, SkipReason.EMPTY)),
        )))
        val sanitized = skipped.copy(title = "歌 名 ☺", artist = "艺 人", mid = "", attempts = emptyList())
        assertEquals(listOf(sanitized), history.read())
        val file = directory.listFiles()!!.single()
        assertFalse(file.readText().contains("secret"))
        file.appendText("not JSON\n{\"time\":$start,\"token\":\"secret\"}\n")
        assertEquals(listOf(sanitized), history.read())
        assertFalse(file.readText().contains("secret"))
    }

    @Test fun clearAndDisableAreIndependentOfOrdinaryDiagnostics() = runBlocking<Unit> {
        val directory = temporary.newFolder()
        val history = SkipHistory(directory, now = { start })
        val diagnostics = DiagnosticLog(temporary.newFolder(), now = { start })
        diagnostics.playback(DiagnosticEvent.PLAYBACK_ACCESS_DENIED, "standard", code = 104003)
        history.record(listOf(skipped))
        val ordinary = diagnostics.read()
        assertFalse(ordinary.contains(skipped.title))
        assertFalse(ordinary.contains(skipped.mid))
        history.setEnabled(false)
        history.clear()
        history.record(listOf(skipped))
        assertTrue(history.read().isEmpty())
        assertTrue(directory.listFiles().isNullOrEmpty())
        assertEquals(ordinary, diagnostics.read())
        history.setEnabled(true)
        history.record(listOf(skipped))
        diagnostics.clear()
        assertEquals(listOf(skipped), history.read())
    }

    @Test fun concurrentCallersShareOneWriteQueue() = runBlocking<Unit> {
        val history = SkipHistory(temporary.newFolder(), now = { start })
        coroutineScope {
            repeat(20) { launch(Dispatchers.Default) { history.record(listOf(skipped.copy(mid = "m$it"))) } }
        }
        assertEquals((0..19).map { "m$it" }.toSet(), history.read().map { it.mid }.toSet())
    }
}
