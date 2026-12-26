package com.lilt.app.playback

import android.os.Bundle
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand

/**
 * Resolve gestures on the service looper. In particular, several drag steps can arrive
 * before the controller has received the first timeline update.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class QueueCommands(private val exo: ExoPlayer) {
    fun edit(player: Player, args: Bundle): Boolean {
        val key = args.getString(KEY) ?: return false
        val index = (0 until player.mediaItemCount).firstOrNull {
            TrackMediaItem.queueKey(player.getMediaItemAt(it), it) == key
        } ?: return false
        val current = player.currentMediaItemIndex
        if (index == current) return false
        val order = player.playbackOrder()
        when (args.getString(ACTION)) {
            MOVE -> {
                val move = upcomingMove(order, current, player.repeatMode, index, args.getInt(TO, -1)) ?: return false
                if (player.shuffleModeEnabled) {
                    val updated = order.toMutableList()
                    updated.add(move.to, updated.removeAt(move.from))
                    exo.applyShuffleOrder(updated)
                } else {
                    player.moveMediaItem(move.from, move.to)
                }
            }
            REMOVE -> {
                if (index !in upcomingIndices(order, current, player.repeatMode)) return false
                player.removeMediaItem(index)
            }
            PLAY -> {
                player.seekToDefaultPosition(index)
                if (player.playbackState == Player.STATE_IDLE) player.prepare()
                player.play()
            }
            else -> return false
        }
        return true
    }

    companion object {
        val EDIT = SessionCommand("com.lilt.playback.EDIT_QUEUE", Bundle.EMPTY)
        private const val KEY = "key"
        private const val ACTION = "action"
        private const val TO = "to"
        const val PLAY = "play"
        const val REMOVE = "remove"
        const val MOVE = "move"

        fun send(controller: MediaController, action: String, key: String, to: Int = -1) {
            controller.sendCustomCommand(EDIT, Bundle().apply {
                putString(KEY, key)
                putString(ACTION, action)
                putInt(TO, to)
            })
        }
    }
}
