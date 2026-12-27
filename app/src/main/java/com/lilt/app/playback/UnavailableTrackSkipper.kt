package com.lilt.app.playback

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import com.lilt.app.data.QualityUnavailableException
import com.lilt.app.data.SkipAction
import com.lilt.app.data.SkipAttempt
import com.lilt.app.data.SkipRecord

/** The queue's mediaId is the song MID. Never persist its URI, extras or the exception text. */
internal fun MediaItem.skipRecord(
    action: SkipAction, attempts: List<SkipAttempt> = emptyList(), time: Long = System.currentTimeMillis(),
) = SkipRecord(
    time, mediaMetadata.title?.toString().orEmpty(), mediaMetadata.artist?.toString().orEmpty(),
    mediaId, action, attempts,
)

/** One run starts at a natural transition. Only our own seek can extend it. */
internal class AutoSkipSequence {
    enum class Decision { Stay, Skip, Limit }

    private var automaticKey: String? = null
    private var pendingSeek: String? = null
    private val failed = mutableSetOf<String>()

    fun reset() {
        automaticKey = null
        pendingSeek = null
        failed.clear()
    }

    fun transition(key: String?, reason: Int) {
        val continuing = reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK && key != null && key == pendingSeek
        if (!continuing) reset()
        pendingSeek = null
        if (continuing || reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) automaticKey = key
    }

    fun failure(
        key: String, nextKey: String?, cause: Throwable?, enabled: Boolean, playWhenReady: Boolean, repeatMode: Int,
    ): Decision {
        // A failed RPC, expired session, HTTP error or single missing premium format is not
        // evidence that this track is unavailable. Let the player show its original error.
        if (!enabled || !playWhenReady || repeatMode == Player.REPEAT_MODE_ONE || automaticKey != key ||
            cause !is QualityUnavailableException || !cause.signedIn || cause.quality != "standard") {
            reset()
            return Decision.Stay
        }
        failed += key
        if (failed.size >= 3) {
            reset()
            return Decision.Limit
        }
        if (nextKey == null || nextKey in failed) {
            reset()
            return Decision.Stay
        }
        automaticKey = null
        pendingSeek = nextKey
        return Decision.Skip
    }
}

/** React to the playing period's final error, never to a quality attempt or a prefetch. */
internal class UnavailableTrackSkipper(
    private val player: Player,
    private val enabled: () -> Boolean,
    private val record: (List<SkipRecord>) -> Unit,
    private val notify: (String) -> Unit,
) : Player.Listener {
    private val sequence = AutoSkipSequence()

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        sequence.transition(mediaItem?.let { TrackMediaItem.queueKey(it, player.currentMediaItemIndex) }, reason)
    }

    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        // Seeking within the same item need not produce a media item transition.
        if (reason == Player.DISCONTINUITY_REASON_SEEK && oldPosition.mediaItemIndex == newPosition.mediaItemIndex)
            sequence.reset()
    }

    override fun onEvents(player: Player, events: Player.Events) {
        if (!player.playWhenReady || player.isPlaying) {
            sequence.reset()
            return
        }
        if (!events.contains(Player.EVENT_PLAYER_ERROR)) return
        val error = player.playerError ?: return
        val item = player.currentMediaItem ?: return
        // Media3 computes this index from the current shuffle order, repeat mode and queue edits.
        val next = player.nextMediaItemIndex
        val nextKey = if (next == C.INDEX_UNSET) null else TrackMediaItem.queueKey(player.getMediaItemAt(next), next)
        val missing = error.cause as? QualityUnavailableException
        val decision = sequence.failure(
            TrackMediaItem.queueKey(item, player.currentMediaItemIndex), nextKey, missing,
            enabled(), player.playWhenReady, player.repeatMode,
        )
        if (decision != AutoSkipSequence.Decision.Skip) {
            // Leave the failed item and error intact for an explicit retry.
            player.pause()
            if (decision == AutoSkipSequence.Decision.Limit && missing != null) {
                record(listOf(item.skipRecord(SkipAction.LIMIT, missing.attempts)))
                notify("连续 3 首歌曲无法播放，已暂停")
            }
            return
        }
        val title = item.mediaMetadata.title?.toString()?.takeIf { it.isNotBlank() }
        player.seekToDefaultPosition(next)
        if (missing != null) record(listOf(item.skipRecord(SkipAction.SKIP, missing.attempts)))
        player.prepare()
        notify(if (title == null) "当前歌曲暂时无法播放，已跳过" else "《$title》暂时无法播放，已跳过")
    }
}
