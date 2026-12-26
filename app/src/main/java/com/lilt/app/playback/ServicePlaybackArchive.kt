package com.lilt.app.playback

import android.content.Context
import android.util.AtomicFile
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/** Service-owned persistence continues when the Activity and its controller are gone. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class ServicePlaybackArchive(
    context: Context,
    private val player: Player,
    serviceScope: CoroutineScope,
    private val exo: ExoPlayer? = player as? ExoPlayer,
) {
    private val store = archiveFile(context)
    private val writerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pending = Channel<QueueArchive>(Channel.CONFLATED)
    private var last: QueueArchive? = null
    private var started = false
    private val writer = writerScope.launch {
        for (archive in pending) runCatching { store.write(archive) }
    }.also { it.invokeOnCompletion { writerScope.cancel() } }
    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) { save() }
    }
    private val ticker: Job = serviceScope.launch {
        while (isActive) {
            delay(1_000)
            if (started && player.isPlaying) save()
        }
    }

    /** Called before publishing the session; a live queue always takes precedence. */
    fun restoreIfEmpty() {
        if (player.mediaItemCount == 0) {
            val archive = store.read()
            if (archive != null && archive.tracks.isNotEmpty()) {
                player.setMediaItems(archive.tracks.map { TrackMediaItem.toMediaItem(it, archive.source) }, archive.index, archive.positionMs)
                player.shuffleModeEnabled = archive.shuffle
                // Enabling shuffle can generate a new order. Restore the saved edits afterwards.
                if (archive.shuffleOrder.isNotEmpty()) exo?.applyShuffleOrder(archive.shuffleOrder)
                player.repeatMode = archive.repeatMode
                player.playWhenReady = false
                // Do not prepare: reopening the app must neither play nor start an offline load.
            }
        }
        started = true
        player.addListener(listener)
    }

    private fun capture(): QueueArchive = QueueArchive(
        (0 until player.mediaItemCount).map { TrackMediaItem.fromMediaItem(player.getMediaItemAt(it)) },
        player.currentMediaItemIndex, player.currentPosition, player.shuffleModeEnabled, player.repeatMode,
        player.currentMediaItem?.let(TrackMediaItem::source).orEmpty(),
        shuffleOrder = if (player.shuffleModeEnabled) player.playbackOrder() else emptyList(),
    ).normalized()

    private fun save() {
        if (!started) return
        val archive = capture()
        if (archive == last) return
        last = archive
        pending.trySend(archive)
    }

    fun close() {
        save()
        player.removeListener(listener)
        ticker.cancel()
        // Drain the final snapshot on IO even when the service's coroutine scope is cancelled.
        pending.close()
    }

    fun currentArchive(): QueueArchive? =
        if (player.mediaItemCount > 0) capture() else store.read()

    private class ArchiveFile(file: File) {
        private val atomic = AtomicFile(file)
        @Synchronized fun read(): QueueArchive? = runCatching {
            QueueArchiveJson.decode(String(atomic.readFully(), Charsets.UTF_8))
        }.getOrNull()

        @Synchronized fun write(archive: QueueArchive) {
            val bytes = QueueArchiveJson.encode(archive).toByteArray(Charsets.UTF_8)
            val stream = atomic.startWrite()
            try {
                stream.write(bytes)
                atomic.finishWrite(stream)
            } catch (error: Exception) {
                atomic.failWrite(stream)
                throw error
            }
        }
    }

    companion object {
        private fun archiveFile(context: Context) = ArchiveFile(File(context.filesDir, "playback-queue.json"))

        /** A widget may be added before the playback service has ever been started this boot. */
        fun readSaved(context: Context): QueueArchive? = archiveFile(context).read()
    }
}
