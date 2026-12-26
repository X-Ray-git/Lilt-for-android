package com.lilt.app.playback

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import com.lilt.app.data.DiagnosticEvent
import com.lilt.app.data.DiagnosticLog
import com.lilt.app.data.MusicApiException
import com.lilt.app.data.QualityUnavailableException
import com.lilt.app.data.StreamQuality
import java.io.IOException

internal data class PlaybackFailure(val event: DiagnosticEvent, val message: String, val code: Int? = null)

@androidx.annotation.OptIn(UnstableApi::class)
internal fun playbackFailure(error: Throwable): PlaybackFailure {
    val api = error as? MusicApiException
    val http = error as? HttpDataSource.InvalidResponseCodeException
    val code = api?.serviceCode ?: http?.responseCode
    return when {
        api?.loginRejected == true ->
            PlaybackFailure(DiagnosticEvent.PLAYBACK_LOGIN_REQUIRED, "登录状态已失效，请重新登录后播放", code)
        http != null && (code == 401 || code == 403) ->
            PlaybackFailure(DiagnosticEvent.PLAYBACK_ACCESS_DENIED, "播放地址被拒绝或已失效，点按播放重试", code)
        code == 401 || code == 403 || code == StreamQuality.TRACK_QUALITY_REFUSED ->
            PlaybackFailure(DiagnosticEvent.PLAYBACK_ACCESS_DENIED, "播放请求被拒绝，请检查歌曲授权或会员权益", code)
        error is QualityUnavailableException -> when {
            error.quality != "standard" -> PlaybackFailure(DiagnosticEvent.PLAYBACK_QUALITY_UNAVAILABLE,
                "当前音质暂无播放链接，请更换音质或开启自动降级", error.code)
            !error.signedIn -> PlaybackFailure(DiagnosticEvent.PLAYBACK_LOGIN_REQUIRED,
                "暂无可用播放链接，请先登录 QQ 音乐后重试", error.code)
            error.code == StreamQuality.TRACK_QUALITY_REFUSED -> PlaybackFailure(DiagnosticEvent.PLAYBACK_ACCESS_DENIED,
                "QQ 音乐未提供可播放的音质，请检查歌曲授权或会员权益", error.code)
            else -> PlaybackFailure(DiagnosticEvent.PLAYBACK_QUALITY_UNAVAILABLE,
                "暂无可用音质，请检查歌曲授权或会员权益", error.code)
        }
        code == null && (api?.cause is IOException || error is IOException && api == null) ->
            PlaybackFailure(DiagnosticEvent.PLAYBACK_NETWORK_FAILED, "网络连接中断，点按播放重试")
        else -> PlaybackFailure(DiagnosticEvent.PLAYBACK_SOURCE_FAILED,
            api?.message ?: "暂时无法获取播放链接，请稍后重试", code)
    }
}

/** Do not repeat the entire quality ladder after a definitive negative response. */
@UnstableApi
internal class PlaybackLoadPolicy : DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val error = loadErrorInfo.exception
        if (error is QualityUnavailableException ||
            error is MusicApiException && (error.loginRejected || error.serviceCode == 401 ||
                error.serviceCode == 403 || error.serviceCode == StreamQuality.TRACK_QUALITY_REFUSED) ||
            error is HttpDataSource.InvalidResponseCodeException && error.responseCode in setOf(401, 403))
            return C.TIME_UNSET
        return super.getRetryDelayMsFor(loadErrorInfo)
    }
}

/**
 * MediaController can lose the exception cause across the session boundary. Keep only the
 * latest safe result per queue occurrence, so preparing a duplicate or the next item is harmless.
 */
internal class PlaybackReports(private val diagnostics: DiagnosticLog) {
    data class Result(val quality: PlayingQuality? = null, val failure: String? = null)
    private val recent = LinkedHashMap<String, Result>(16, 0.75f, true)

    @Synchronized operator fun get(key: String?): Result? = recent[key]

    @Synchronized private fun put(key: String?, result: Result) {
        if (key == null) return
        recent[key] = result
        if (recent.size > 16) recent.remove(recent.keys.first())
    }

    fun opened(key: String?, quality: PlayingQuality) {
        val changed = get(key)?.quality != quality
        put(key, Result(quality))
        if (quality.downgraded && changed) diagnostics.playback(
            DiagnosticEvent.PLAYBACK_FALLBACK, quality.requested, quality.actual,
        )
    }

    fun tryingLower(missing: QualityUnavailableException) {
        diagnostics.playback(DiagnosticEvent.PLAYBACK_TRY_LOWER, missing.quality, code = missing.code)
    }

    fun failed(key: String?, attempted: String, error: Throwable, quality: PlayingQuality? = null) {
        val failure = playbackFailure(error)
        put(key, Result(quality, failure.message))
        diagnostics.playback(failure.event, attempted, quality?.actual, failure.code)
    }
}
