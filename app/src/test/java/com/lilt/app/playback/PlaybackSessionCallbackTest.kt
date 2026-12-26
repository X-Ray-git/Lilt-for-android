package com.lilt.app.playback

import androidx.media3.common.MediaItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackSessionCallbackTest {
    private val uri = "content://music/17"
    private val track = ResolvedTrack(uri, "Current", "Artist", "Album", "file:///private/cover", uri)
    private val archive = QueueArchive(listOf(track.copy(title = "Previous"), track), 1, source = "Private playlist")

    @Test fun sessionOverridesTheMedia3DefaultsForBrowsingAndResuming() {
        // The old Kotlin delegation silently inherited Java defaults that reject browser requests.
        val methods = PlaybackSessionCallback::class.java.methods
        for (name in listOf("onGetLibraryRoot", "onGetChildren", "onGetItem", "onPlaybackResumption", "onSetMediaItems", "onAddMediaItems")) {
            assertTrue(name, methods.any { it.name == name && !it.declaringClass.isInterface })
        }
    }

    @Test fun libraryHasABrowsableRootDistinctFromThePlayableItem() {
        val root = PlaybackLibrary.root
        assertTrue(root.mediaId.isNotBlank())
        assertEquals(true, root.mediaMetadata.isBrowsable)
        assertEquals(false, root.mediaMetadata.isPlayable)
        assertFalse(PlaybackLibrary.isRecentRequest(listOf(root)))
    }

    @Test fun emptyArchiveHasNoRecentItem() {
        assertNull(PlaybackLibrary.recentItem(null))
        assertNull(PlaybackLibrary.recentItem(QueueArchive(emptyList())))
    }

    @Test fun recentItemDescribesOnlyTheCurrentTrackWithoutPrivateData() {
        val item = requireNotNull(PlaybackLibrary.recentItem(archive))
        assertEquals(track.title, item.mediaMetadata.title)
        assertEquals(track.artist, item.mediaMetadata.artist)
        assertEquals(track.album, item.mediaMetadata.albumTitle)
        assertEquals(true, item.mediaMetadata.isPlayable)
        assertEquals(false, item.mediaMetadata.isBrowsable)
        assertFalse(item.mediaId.contains(uri))
        assertNull(item.localConfiguration)
        assertNull(item.mediaMetadata.artworkUri)
        assertNull(item.mediaMetadata.extras)
    }

    @Test fun resumeRequestRequiresExactlyTheAdvertisedItem() {
        val recent = requireNotNull(PlaybackLibrary.recentItem(archive))
        val request = MediaItem.Builder().setMediaId(recent.mediaId).build()
        assertTrue(PlaybackLibrary.isRecentRequest(listOf(request)))
        assertFalse(PlaybackLibrary.isRecentRequest(emptyList()))
        assertFalse(PlaybackLibrary.isRecentRequest(listOf(request, request)))
        assertFalse(PlaybackLibrary.isRecentRequest(listOf(request.buildUpon().setMediaId(uri).build())))
    }
}
