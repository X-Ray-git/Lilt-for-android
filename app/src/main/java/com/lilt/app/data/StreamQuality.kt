package com.lilt.app.data

import org.json.JSONObject
import java.io.IOException

/** A valid stream lookup without a playable URL. Transport and API errors never trigger fallback. */
internal class QualityUnavailableException(
    val signedIn: Boolean,
    val quality: String = "standard",
    val code: Int? = null,
) : IOException("No link for requested quality")

/** Playback must not label a lower quality response with a higher quality cache key. */
internal object StreamQuality {
    const val TRACK_QUALITY_REFUSED = 104003

    fun playbackOrder(preferred: String, autoFallback: Boolean): List<String> = when {
        !autoFallback -> listOf(preferred)
        preferred == "lossless" -> listOf("lossless", "hq", "standard")
        preferred == "hq" -> listOf("hq", "standard")
        else -> listOf(preferred)
    }

    fun playbackPath(data: JSONObject, mid: String, quality: String, signedIn: Boolean): String {
        val items = data.optJSONArray("midurlinfo") ?: throw MusicApiException("播放地址响应不完整")
        var missing: QualityUnavailableException? = null
        for (index in 0 until items.length()) {
            val item = items.optJSONObject(index) ?: continue
            if (item.text("songmid").ifBlank { mid } != mid) continue
            val code = if (item.has("result")) {
                item.statusCode("result") ?: throw MusicApiException("播放地址状态无效")
            } else 0
            val path = item.opt("purl")
            if (code == 401 || code == 403) throw MusicApiException("播放请求被拒绝", code)
            // This is the result for one requested file, not an RPC or session error.
            // Never use its URL. Lower qualities require their own successful authorization.
            if (code == TRACK_QUALITY_REFUSED) {
                missing = QualityUnavailableException(signedIn, quality, code)
                continue
            }
            if (code != 0 && code != 12) throw MusicApiException("QQ 音乐未能提供播放地址", code)
            if (path is String && path.isNotBlank() && code == 0) {
                // Only compare known QQ filenames. Opaque CDN paths do not specify a format.
                val file = path.substringBefore('?').substringAfterLast('/')
                val prefix = candidates(quality, signedIn, strict = true).single().first
                if (listOf("F000", "M800", "M500").any { it != prefix && file.startsWith(it + mid) })
                    throw QualityUnavailableException(signedIn, quality)
                return path
            }
            if (path is String && path.isBlank() || code == 12 && item.isNull("purl"))
                missing = QualityUnavailableException(signedIn, quality, code.takeUnless { it == 0 })
        }
        throw missing ?: MusicApiException("未收到这首歌的播放地址信息")
    }

    fun candidates(quality: String, signedIn: Boolean, strict: Boolean): List<Pair<String, String>> {
        if (strict) return listOf(when (quality) {
            "lossless", "hires" -> "F000" to "flac"
            "hq", "higher", "exhigh" -> "M800" to "mp3"
            else -> "M500" to "mp3"
        })
        // Preserve the existing download behavior, which accepts the best available lower quality.
        return buildList {
            if (signedIn && quality in listOf("lossless", "hires")) add("F000" to "flac")
            if (signedIn && quality in listOf("hq", "higher", "exhigh", "lossless", "hires")) add("M800" to "mp3")
            add("M500" to "mp3")
        }
    }
}
