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
import java.io.File

class DiagnosticLogTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun recordingIsOrderedSurvivesRestartAndPreservesOnlyTypedFields() = runBlocking<Unit> {
        val directory = temporary.newFolder()
        var now = 1_800_000_000_000L
        val log = DiagnosticLog(directory, now = { now })
        assertTrue(log.enabled.value)
        log.record(DiagnosticEvent.QQ_LOGIN, lifetimeSeconds = 172_800, refreshable = true)
        now += 1000
        log.record(DiagnosticEvent.REFRESH_EARLY)
        log.record(DiagnosticEvent.REFRESH_TEMPORARY_FAILURE, code = -9)
        val text = log.read()
        val lines = text.lines()
        assertEquals(3, lines.size)
        assertTrue(lines.first().matches(Regex("""\d\d-\d\d \d\d:\d\d:\d\d  QQ 扫码登录成功，凭据有效期 48 小时，有续期凭据""")))
        assertTrue(lines[1].endsWith("尝试提前续期"))
        assertTrue(lines[2].endsWith("服务码 -9"))
        assertEquals(text, DiagnosticLog(directory, now = { now }).read())
    }

    @Test fun disabledLoggingDropsNewEventsAndClearAlsoResetsTheDuplicateFilter() = runBlocking<Unit> {
        val directory = temporary.newFolder()
        val log = DiagnosticLog(directory)
        log.record(DiagnosticEvent.SESSION_RESTORED)
        log.setEnabled(false)
        assertFalse(log.enabled.value)
        log.record(DiagnosticEvent.REFRESH_EXPIRED)
        log.playback(DiagnosticEvent.PLAYBACK_NETWORK_FAILED, "hq")
        assertTrue(log.read().lines().single().endsWith("已读取本地登录状态"))
        log.clear()
        assertEquals("", log.read())
        assertTrue(directory.listFiles().isNullOrEmpty())
        log.setEnabled(true)
        log.record(DiagnosticEvent.SESSION_RESTORED)
        log.clear()
        log.record(DiagnosticEvent.SESSION_RESTORED)
        assertTrue(log.read().lines().single().endsWith("已读取本地登录状态"))
    }

    @Test fun renewalCausesRemainReadableAlongsideLegacyRowsAfterRestart() = runBlocking<Unit> {
        val directory = temporary.newFolder()
        val now = 1_800_000_000_000L
        File(directory, "session.log").writeText("${now - 1}|REFRESH_TEMPORARY_FAILURE|10006||\n")
        val log = DiagnosticLog(directory, now = { now })
        log.record(DiagnosticEvent.REFRESH_API_FAILED, 10006)
        log.record(DiagnosticEvent.REFRESH_NETWORK_FAILED)
        log.record(DiagnosticEvent.REFRESH_RESPONSE_INVALID)
        log.record(DiagnosticEvent.REFRESH_ACCOUNT_MISMATCH)
        val text = log.read()
        val lines = text.lines()
        assertEquals(5, lines.size)
        assertTrue(lines[0].endsWith("续期暂时失败，保留登录状态，服务码 10006"))
        assertTrue(lines[1].endsWith("续期接口返回错误，保留登录状态，服务码 10006"))
        assertTrue(lines[2].endsWith("续期网络请求失败，保留登录状态"))
        assertTrue(lines[3].endsWith("续期响应无效或无法解析，保留登录状态"))
        assertTrue(lines[4].endsWith("续期返回的账号不匹配，保留原登录状态"))
        assertEquals(text, DiagnosticLog(directory, now = { now }).read())
    }

    @Test fun playbackPreservesLegacyRowsAndDistinguishesActualQualities() = runBlocking<Unit> {
        val directory = temporary.newFolder()
        val now = 1_800_000_000_000L
        File(directory, "session.log").writeText("${now - 1}|QQ_LOGIN||86400|true\n")
        val log = DiagnosticLog(directory, now = { now })
        repeat(2) { log.playback(DiagnosticEvent.PLAYBACK_FALLBACK, "lossless", "hq") }
        log.playback(DiagnosticEvent.PLAYBACK_FALLBACK, "lossless", "standard")
        log.playback(DiagnosticEvent.PLAYBACK_QUALITY_UNAVAILABLE, "hq", code = -1)
        val text = log.read()
        val lines = text.lines()
        assertEquals(4, lines.size)
        assertTrue(lines[0].endsWith("QQ 扫码登录成功，凭据有效期 24 小时，有续期凭据"))
        assertTrue(lines[1].endsWith("已降低音质播放，请求音质 无损 SQ，实际音质 高品质 HQ"))
        assertTrue(lines[2].endsWith("实际音质 标准"))
        assertTrue(lines[3].endsWith("所选音质不可用，服务码 -1，请求音质 高品质 HQ"))
        assertEquals(text, DiagnosticLog(directory, now = { now }).read())
    }

    @Test fun playbackNeverPersistsUntrustedStringsOrExportsMalformedRows() = runBlocking<Unit> {
        val directory = temporary.newFolder()
        val now = 1_800_000_000_000L
        val log = DiagnosticLog(directory, now = { now })
        log.playback(DiagnosticEvent.PLAYBACK_SOURCE_FAILED, "secret|hq\n", "https://example.org/secret")
        log.playback(DiagnosticEvent.PLAYBACK_ACCESS_DENIED, "HQ", code = 7)
        log.playback(DiagnosticEvent.PLAYBACK_LOGIN_REQUIRED, "standard", "higher")
        val original = log.read()
        val lines = original.lines()
        assertEquals(3, lines.size)
        assertTrue(lines[0].endsWith("获取播放链接失败"))
        assertTrue(lines[1].endsWith("播放权限不足，服务码 7"))
        assertTrue(lines[2].endsWith("播放需要登录，请求音质 标准"))
        val file = directory.listFiles()!!.single()
        val saved = file.readText()
        assertFalse(saved.contains("secret"))
        file.appendText("$now|PLAYBACK_FALLBACK||lossless|secret\n$now|PLAYBACK_NETWORK_FAILED||123|true\n")
        assertEquals(original, log.read())
        assertEquals(saved, file.readText())
    }

    @Test fun duplicateBurstDoesNotHideDifferentFailureCodesOrLaterRetries() = runBlocking<Unit> {
        var now = 1_800_000_000_000L
        val log = DiagnosticLog(temporary.newFolder(), now = { now })
        repeat(500) { log.record(DiagnosticEvent.REFRESH_TEMPORARY_FAILURE, code = 5) }
        log.record(DiagnosticEvent.REFRESH_TEMPORARY_FAILURE, code = 6)
        now += 60_000
        log.record(DiagnosticEvent.REFRESH_TEMPORARY_FAILURE, code = 6)
        assertEquals(listOf("5", "6", "6"), log.read().lines().map { it.substringAfter("服务码 ") })
    }

    @Test fun sevenDayWindowIsEnforcedOnDiskWhileDisabled() = runBlocking<Unit> {
        val directory = temporary.newFolder()
        var now = 1_800_000_000_000L
        val log = DiagnosticLog(directory, now = { now })
        log.record(DiagnosticEvent.WECHAT_LOGIN)
        now += 1000
        log.record(DiagnosticEvent.SIGNED_OUT)
        log.setEnabled(false)
        assertEquals(2, log.read().lines().size)
        now += 7 * 24 * 60 * 60 * 1000L - 1000
        assertTrue(log.read().lines().single().endsWith("已主动退出登录"))
        assertFalse(directory.listFiles()!!.single().readText().contains("WECHAT_LOGIN"))
        now += 1000
        assertEquals("", DiagnosticLog(directory, now = { now }).read())
    }

    @Test fun byteLimitDropsOldestEntriesWithoutTruncatingUtf8() = runBlocking<Unit> {
        val directory = temporary.newFolder()
        val limit = 256
        val log = DiagnosticLog(directory, maxBytes = limit)
        repeat(40) { log.record(DiagnosticEvent.REFRESH_TEMPORARY_FAILURE, it) }
        val text = log.read()
        assertTrue(text.toByteArray().size <= limit)
        assertTrue(directory.listFiles()!!.sumOf(File::length) <= limit)
        val codes = text.lines().map { it.substringAfter("服务码 ").toInt() }
        assertTrue(codes.size in 2..39)
        assertEquals((40 - codes.size..39).toList(), codes)
        assertEquals(text, DiagnosticLog(directory, maxBytes = limit).read())
    }

    @Test fun untrustedOrMalformedRowsCannotLeakIntoAnExport() = runBlocking<Unit> {
        val directory = temporary.newFolder()
        val log = DiagnosticLog(directory)
        log.record(DiagnosticEvent.REFRESH_SUCCESS)
        val original = log.read()
        val file = directory.listFiles()!!.single()
        file.appendText("raw response\n${System.currentTimeMillis()}|QQ_LOGIN|sensitive-text||true\n")
        assertEquals(original, log.read())
        assertFalse(file.readText().contains("sensitive-text"))
    }

    @Test fun concurrentCallersWriteCompleteRowsWithoutLosingCodes() = runBlocking<Unit> {
        val log = DiagnosticLog(temporary.newFolder())
        coroutineScope {
            repeat(100) { launch(Dispatchers.Default) { log.record(DiagnosticEvent.REFRESH_DENIED, it) } }
        }
        val codes = log.read().lines().map { it.substringAfter("服务码 ").toInt() }
        assertEquals((0..99).toList(), codes.sorted())
    }
}
