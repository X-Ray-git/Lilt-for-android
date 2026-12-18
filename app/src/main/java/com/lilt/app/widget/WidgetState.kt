package com.lilt.app.widget

import com.lilt.app.playback.QueueArchive
import com.lilt.app.playback.ResolvedTrack

internal enum class Heart { Hidden, Login, Like, Unlike }

/** Favor saturated pixels over black borders and white lettering in the small cover sample. */
internal fun coverColor(pixels: IntArray): Int {
    var red = 0
    var green = 0
    var blue = 0
    var total = 0
    for (pixel in pixels) {
        if (pixel ushr 24 < 128) continue
        val r = pixel shr 16 and 255
        val g = pixel shr 8 and 255
        val b = pixel and 255
        val weight = 8 + maxOf(r, g, b) - minOf(r, g, b)
        red += r * weight
        green += g * weight
        blue += b * weight
        total += weight
    }
    if (total == 0) return 0xFF30A46C.toInt()
    return 0xFF000000.toInt() or (red / total shl 16) or (green / total shl 8) or (blue / total)
}

internal data class WidgetState(
    val track: ResolvedTrack? = null,
    val showsPause: Boolean = false,
    val progress: Int = 0,
    val heart: Heart = Heart.Hidden,
) {
    companion object {
        fun from(track: ResolvedTrack?, showsPause: Boolean, positionMs: Long, durationMs: Long,
            signedIn: Boolean, liked: Boolean): WidgetState {
            if (track == null) return WidgetState()
            val duration = durationMs.takeIf { it > 0 } ?: track.song?.durationMs ?: 0L
            val progress = if (duration > 0) (positionMs.coerceIn(0, duration) * 1000.0 / duration).toInt() else 0
            val heart = when {
                !track.url.startsWith("lilt://") -> Heart.Hidden
                !signedIn -> Heart.Login
                liked -> Heart.Unlike
                else -> Heart.Like
            }
            return WidgetState(track, showsPause, progress, heart)
        }

        fun restored(archive: QueueArchive?, signedIn: Boolean, liked: Set<String>): WidgetState {
            val track = archive?.tracks?.getOrNull(archive.index) ?: return WidgetState()
            return from(track, false, archive.positionMs, 0L, signedIn, track.id in liked)
        }
    }
}
