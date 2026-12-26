package com.lilt.app.playback

import com.lilt.app.data.DiagnosticEvent
import com.lilt.app.data.DiagnosticLog
import com.lilt.app.data.MusicApiException
import com.lilt.app.data.QualityUnavailableException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.SocketTimeoutException

class PlaybackReportsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun errorsSeparateNoLinkLoginPermissionAndTransport() {
        assertEquals(DiagnosticEvent.PLAYBACK_LOGIN_REQUIRED, playbackFailure(
            MusicApiException("expired", 10, loginRejected = true)).event)
        assertEquals(DiagnosticEvent.PLAYBACK_ACCESS_DENIED, playbackFailure(MusicApiException("refused", 403)).event)
        assertEquals(DiagnosticEvent.PLAYBACK_NETWORK_FAILED, playbackFailure(
            MusicApiException("offline", cause = SocketTimeoutException())).event)
        assertEquals(DiagnosticEvent.PLAYBACK_SOURCE_FAILED, playbackFailure(MusicApiException("malformed")).event)
        assertEquals(DiagnosticEvent.PLAYBACK_LOGIN_REQUIRED, playbackFailure(QualityUnavailableException(false)).event)
        assertTrue(playbackFailure(QualityUnavailableException(true, "hq")).message.contains("自动降级"))
        assertFalse(playbackFailure(QualityUnavailableException(true)).message.contains("重新登录"))
    }

    @Test fun perQualityLogsShowWhichAttemptFailedAndAvoidGuessingLoginExpiry() = runBlocking<Unit> {
        val log = DiagnosticLog(folder.root)
        val reports = PlaybackReports(log)
        reports.tryingLower(QualityUnavailableException(true, "lossless", 104003))
        reports.tryingLower(QualityUnavailableException(true, "hq", 104003))
        reports.failed("test", "standard", QualityUnavailableException(true, "standard", 104003))
        val lines = log.read().lines()
        assertEquals(3, lines.size)
        assertTrue(lines.first().endsWith("当前音质不可用，尝试下一档，服务码 104003，请求音质 无损 SQ"))
        assertTrue(lines[1].endsWith("请求音质 高品质 HQ"))
        assertTrue(lines.last().endsWith("播放权限不足，服务码 104003，请求音质 标准"))
        assertFalse(reports["test"]!!.failure!!.contains("登录"))
        assertEquals(DiagnosticEvent.PLAYBACK_ACCESS_DENIED,
            playbackFailure(MusicApiException("Failed RPC", 104003)).event)
    }

    @Test fun unrelatedEntriesAndFailedAttemptsDoNotOverwriteThePlayingItem() = runBlocking<Unit> {
        val log = DiagnosticLog(folder.root)
        val reports = PlaybackReports(log)
        val first = PlayingQuality("lossless", "hq", downgraded = true)
        reports.opened("private-key-1", first)
        reports.failed("private-key-2", "lossless", SocketTimeoutException("private link"))
        assertEquals(first, reports["private-key-1"]?.quality)
        assertNull(reports["private-key-1"]?.failure)
        assertTrue(reports["private-key-2"]!!.failure!!.contains("网络"))
        reports.opened("private-key-2", PlayingQuality("lossless", "lossless"))
        assertNull(reports["private-key-2"]?.failure)
        val text = log.read()
        assertTrue(text.contains("实际音质 高品质 HQ"))
        assertTrue(text.contains("网络请求失败"))
        assertFalse(text.contains("private"))
    }
}
