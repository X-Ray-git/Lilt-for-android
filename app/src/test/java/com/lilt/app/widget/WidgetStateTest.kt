package com.lilt.app.widget

import com.lilt.app.WidgetTapAction
import com.lilt.app.data.Song
import com.lilt.app.playback.QueueArchive
import com.lilt.app.playback.QueueArchiveJson
import com.lilt.app.playback.ResolvedTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetStateTest {
    private val song = Song("mid-10", 10, "雨夜", "Lilt", cover = "https://example.org/10", durationMs = 180_000)
    private val track = ResolvedTrack(song.mid, song.title, song.artist, artwork = song.cover,
        url = "lilt://song/mid-10?quality=hq", song = song)

    @Test fun widgetTapDefaultsToPlayerAndRestoresBothChoices() {
        assertEquals(WidgetTapAction.Player, WidgetTapAction.fromPreference(null))
        assertEquals(WidgetTapAction.Player, WidgetTapAction.fromPreference("unknown"))
        assertEquals(WidgetTapAction.App, WidgetTapAction.fromPreference("App"))
        assertEquals(WidgetTapAction.Player, WidgetTapAction.fromPreference("Player"))
    }

    @Test fun clearingQueueRemovesStalePlaybackAndHeart() {
        assertEquals(WidgetState(), WidgetState.from(null, true, 1_000, 2_000, true, true))
        assertEquals(WidgetState(), WidgetState.restored(null, true, setOf(song.mid)))
        assertEquals(WidgetState(), WidgetState.restored(QueueArchive(emptyList()), false, emptySet()))
    }

    @Test fun restoreUsesArchivedSongAndPositionAndNeverStartsPlaying() {
        val queue = QueueArchive(listOf(track.copy(id = "other"), track), index = 1, positionMs = 45_000)
        val archive = QueueArchiveJson.decode(QueueArchiveJson.encode(queue))
        val restored = WidgetState.restored(archive, true, setOf(song.mid))
        assertEquals(track, restored.track)
        assertEquals(250, restored.progress)
        assertFalse(restored.showsPause)
        assertEquals(Heart.Unlike, restored.heart)
    }

    @Test fun livePlayerDurationOverridesMetadataAndProgressIsBounded() {
        fun at(ms: Long) = WidgetState.from(track, true, ms, 100_000, true, false)
        assertTrue(at(1).showsPause)
        assertEquals(450, at(45_000).progress)
        assertEquals(0, at(-12).progress)
        assertEquals(1000, at(200_000).progress)
        assertEquals(0, WidgetState.from(track.copy(song = null), false, 9000, -1, false, false).progress)
    }

    @Test fun loginAndHeartActionsFollowAccountAndSong() {
        assertEquals(Heart.Login, WidgetState.from(track, false, 0, 0, false, true).heart)
        assertEquals(Heart.Like, WidgetState.from(track, false, 0, 0, true, false).heart)
        assertEquals(Heart.Unlike, WidgetState.from(track, false, 0, 0, true, true).heart)
        assertEquals(Heart.Like, WidgetState.restored(QueueArchive(listOf(track)), true, setOf("other")).heart)
    }

    @Test fun localFilesDoNotOfferCloudFavorites() {
        for (uri in listOf("content://downloads/42", "file:/storage/music/song.mp3")) {
            val local = track.copy(id = uri, url = uri)
            assertEquals(Heart.Hidden, WidgetState.from(local, true, 0, 0, true, true).heart)
            assertEquals(Heart.Hidden, WidgetState.restored(QueueArchive(listOf(local)), false, emptySet()).heart)
        }
    }

    @Test fun coverSamplingIgnoresTransparencyAndPrefersColorToBorders() {
        val green = 0xFF30A46C.toInt()
        assertEquals(green, coverColor(intArrayOf(0x00FFFFFF, 0)))
        val blue = 0xFF1055DD.toInt()
        assertEquals(blue, coverColor(intArrayOf(blue, 0x00112233)))
        val sample = coverColor(intArrayOf(blue, -1, 0xFF000000.toInt()))
        assertTrue((sample and 255) > 200)
        assertTrue((sample shr 16 and 255) < 40)
    }
}
