package com.lilt.app.playback

import androidx.media3.common.Player
import com.lilt.app.data.Song

/** The stable playback address and complete catalog identity, never a signed stream URL. */
data class ResolvedTrack(
    val id: String,
    val title: String,
    val artist: String,
    val album: String = "",
    val artwork: String = "",
    val url: String,
    val song: Song? = null,
)

data class PlayingQuality(
    val requested: String,
    val actual: String,
    val downgraded: Boolean = false,
    val local: Boolean = false,
)

data class PlaybackSnapshot(
    val tracks: List<ResolvedTrack> = emptyList(),
    val currentIndex: Int = -1,
    val isPlaying: Boolean = false,
    /** What the play button shows: the request, which leads [isPlaying] through buffering and the IPC round trip. */
    val showsPause: Boolean = false,
    val isBuffering: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val shuffle: Boolean = false,
    val repeatMode: Int = 0,
    val error: String? = null,
    /** SystemClock.elapsedRealtime() when [positionMs] was read, so a view can advance it smoothly. */
    val sampledAtMs: Long = 0,
    val source: String = "",
    /** Stable per occurrence, including multiple copies of the same song. */
    val queueKeys: List<String> = emptyList(),
    /** Positions in [tracks] in next-button order, wrapping at most once. */
    val upcomingIndices: List<Int> = emptyList(),
    val playingQuality: PlayingQuality? = null,
) {
    val current: ResolvedTrack?
        get() = tracks.getOrNull(currentIndex)

    val needsRadioTracks: Boolean
        get() = isPlaying && current != null && repeatMode == Player.REPEAT_MODE_OFF &&
            upcomingIndices.size <= 1

    /** The position now, extrapolated from the last sample while playing. */
    fun positionAt(elapsedRealtimeMs: Long): Long {
        if (!isPlaying || sampledAtMs == 0L) return positionMs
        val position = positionMs + (elapsedRealtimeMs - sampledAtMs).coerceAtLeast(0)
        return if (durationMs > 0) position.coerceAtMost(durationMs) else position
    }

    val progress: Float
        get() = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
}
