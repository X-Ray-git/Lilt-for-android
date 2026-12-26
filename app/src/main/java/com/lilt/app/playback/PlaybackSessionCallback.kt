package com.lilt.app.playback

import android.os.Bundle
import android.os.Process
import androidx.core.net.toUri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/**
 * Keep library and command callbacks on the same instance. Kotlin interface delegation
 * skips Media3's Java default methods, including the framework browser's root request.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class PlaybackSessionCallback(
    private val archive: ServicePlaybackArchive,
    private val controls: NotificationControls,
    private val queue: QueueCommands,
) : MediaLibrarySession.Callback {
    override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
        val base = super.onConnect(session, controller)
        if (!base.isAccepted) return base
        val own = controller.uid == Process.myUid()
        val commands = base.availableSessionCommands.buildUpon()
        if (own || controller.isTrusted) commands.add(NotificationControls.MODE).add(NotificationControls.LIKE)
        if (own) commands.add(QueueCommands.EDIT)
        val playerCommands = base.availablePlayerCommands.buildUpon()
        // Framework playFromMediaId needs SET_MEDIA_ITEM. Validate that request in onSetMediaItems.
        if (!own) playerCommands.remove(Player.COMMAND_CHANGE_MEDIA_ITEMS)
        return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
            .setAvailableSessionCommands(commands.build())
            .setAvailablePlayerCommands(playerCommands.build())
            .build()
    }

    override fun onCustomCommand(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        customCommand: SessionCommand,
        args: Bundle,
    ): ListenableFuture<SessionResult> {
        val own = controller.uid == Process.myUid()
        val result = when {
            own && customCommand == QueueCommands.EDIT ->
                if (queue.edit(session.player, args)) SessionResult.RESULT_SUCCESS else SessionError.INFO_CANCELLED
            !own && !controller.isTrusted -> SessionError.ERROR_PERMISSION_DENIED
            customCommand == NotificationControls.LIKE -> return controls.toggleLike(args)
            customCommand == NotificationControls.MODE -> {
                controls.cycleMode()
                SessionResult.RESULT_SUCCESS
            }
            else -> return super.onCustomCommand(session, controller, customCommand, args)
        }
        return Futures.immediateFuture(SessionResult(result))
    }

    override fun onSetMediaItems(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: List<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        // Restore the service's queue and position, never a caller-supplied URI or seek position.
        if (PlaybackLibrary.isRecentRequest(mediaItems)) return onPlaybackResumption(session, controller)
        if (controller.uid != Process.myUid()) return Futures.immediateFailedFuture(
            UnsupportedOperationException("Only the recent item is available for playback"),
        )
        return super.onSetMediaItems(session, controller, mediaItems, startIndex, startPositionMs)
    }

    override fun onAddMediaItems(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: List<MediaItem>,
    ): ListenableFuture<List<MediaItem>> {
        if (controller.uid != Process.myUid()) return Futures.immediateFuture(emptyList())
        if (mediaItems.all { it.localConfiguration != null }) return Futures.immediateFuture(mediaItems)
        val saved = archive.currentArchive()
        val byId = saved?.tracks?.associateBy { it.id }.orEmpty()
        return Futures.immediateFuture(mediaItems.map { item ->
            if (item.localConfiguration != null) item
            else byId[item.mediaId]?.let { TrackMediaItem.toMediaItem(it, saved?.source.orEmpty()) } ?: item
        })
    }

    override fun onPlaybackResumption(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        val saved = archive.currentArchive()
        return Futures.immediateFuture(MediaSession.MediaItemsWithStartPosition(
            saved?.tracks?.map { TrackMediaItem.toMediaItem(it, saved.source) }.orEmpty(),
            saved?.index ?: 0, saved?.positionMs ?: 0,
        ))
    }

    override fun onGetLibraryRoot(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<MediaItem>> = Futures.immediateFuture(LibraryResult.ofItem(PlaybackLibrary.root, params))

    override fun onGetItem(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        mediaId: String,
    ): ListenableFuture<LibraryResult<MediaItem>> {
        val item = when (mediaId) {
            PlaybackLibrary.ROOT -> PlaybackLibrary.root
            PlaybackLibrary.RECENT -> PlaybackLibrary.recentItem(archive.currentArchive())
            else -> null
        }
        return Futures.immediateFuture(if (item == null) LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
            else LibraryResult.ofItem(item, null))
    }

    override fun onGetChildren(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        parentId: String,
        page: Int,
        pageSize: Int,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
        if (parentId != PlaybackLibrary.ROOT || page < 0 || pageSize <= 0)
            return Futures.immediateFuture(LibraryResult.ofError(SessionError.ERROR_BAD_VALUE))
        val items = if (page == 0) listOfNotNull(PlaybackLibrary.recentItem(archive.currentArchive())) else emptyList()
        return Futures.immediateFuture(LibraryResult.ofItemList(items, params))
    }
}

/** The public browser exposes only the most recent track. */
internal object PlaybackLibrary {
    const val ROOT = "lilt-recent"
    const val RECENT = "lilt-recent-item"
    val root = MediaItem.Builder().setMediaId(ROOT)
        .setMediaMetadata(MediaMetadata.Builder().setTitle("Lilt").setIsBrowsable(true).setIsPlayable(false).build())
        .build()

    fun isRecentRequest(items: List<MediaItem>): Boolean {
        val item = items.singleOrNull() ?: return false
        return item.mediaId == RECENT && item.localConfiguration == null && item.requestMetadata.mediaUri == null
    }

    // Local track IDs can be file URIs. Publish just the description, without queue extras.
    fun recentItem(saved: QueueArchive?): MediaItem? {
        val track = saved?.tracks?.getOrNull(saved.index) ?: return null
        val metadata = MediaMetadata.Builder()
            .setTitle(track.title).setArtist(track.artist).setAlbumTitle(track.album)
            .setIsBrowsable(false).setIsPlayable(true)
        if (track.artwork.startsWith("https://")) metadata.setArtworkUri(track.artwork.toUri())
        return MediaItem.Builder().setMediaId(RECENT).setMediaMetadata(metadata.build()).build()
    }
}
