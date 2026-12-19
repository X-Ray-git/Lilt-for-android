package com.lilt.app.playback

import androidx.media3.common.Player.REPEAT_MODE_ALL
import androidx.media3.common.Player.REPEAT_MODE_OFF
import androidx.media3.common.Player.REPEAT_MODE_ONE
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.ShuffleOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QueueOrderTest {
    private val shuffled = listOf(2, 4, 1, 3, 0)

    @Test fun lastPlaylistEntryCanStillHaveSeveralSongsLeftInShuffle() {
        assertEquals(listOf(1, 3, 0), upcomingIndices(shuffled, 4, REPEAT_MODE_OFF))
        assertTrue(upcomingIndices(shuffled, 0, REPEAT_MODE_OFF).isEmpty())
        assertEquals(listOf(3, 4), upcomingIndices((0..4).toList(), 2, REPEAT_MODE_OFF))
    }

    @Test fun repeatAllWrapsOnceAndNeverIncludesTheCurrentOccurrence() {
        assertEquals(listOf(3, 0, 2, 4), upcomingIndices(shuffled, 1, REPEAT_MODE_ALL))
        assertEquals(listOf(0, 1), upcomingIndices(listOf(0, 1, 2), 2, REPEAT_MODE_ALL))
        assertTrue(upcomingIndices(listOf(0), 0, REPEAT_MODE_ALL).isEmpty())
        assertTrue(upcomingIndices(emptyList(), -1, REPEAT_MODE_ALL).isEmpty())
        assertTrue(upcomingIndices(shuffled, -1, REPEAT_MODE_ALL).isEmpty())
    }

    @Test fun repeatOneLeavesOnlyTheManualNextSequence() {
        assertEquals(listOf(3, 0), upcomingIndices(shuffled, 1, REPEAT_MODE_ONE))
        assertTrue(upcomingIndices(shuffled, 0, REPEAT_MODE_ONE).isEmpty())
    }

    @Test fun aFreshShuffleStartsWithTheSelectedItemAndKeepsTheEntirePass() {
        assertEquals(listOf(0, 2, 4, 1, 3), startAtCurrent(shuffled, 0))
        assertEquals(shuffled, startAtCurrent(shuffled, 2))
        assertEquals(emptyList<Int>(), startAtCurrent(emptyList(), -1))
    }

    @Test fun playNextShiftsPhysicalIndicesAndTakesPriorityEvenAtTheEndOfShuffle() {
        val inserted = insertShuffled(shuffled, index = 2, count = 2, after = 1)
        assertEquals(listOf(4, 6, 1, 2, 3, 5, 0), inserted)
        assertEquals(listOf(2, 3, 5, 0, 4, 6), upcomingIndices(inserted, 1, REPEAT_MODE_ALL))
        assertEquals(listOf(3, 5, 2, 4, 0, 1), insertShuffled(shuffled, index = 1, count = 1, after = 0))
        assertEquals(listOf(2, 4, 5, 1, 3, 0), insertShuffled(shuffled, index = 5, count = 1, after = 4))
        assertEquals(listOf(2, 4, 5, 1, 3, 0), insertShuffled(shuffled, index = 8, count = 1, after = 4))
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    @Test fun media3RemovalRetainsTheAnnouncedShuffleOrderForRemainingEntries() {
        val order = ShuffleOrder.DefaultShuffleOrder(shuffled.toIntArray(), 7L)
        for (removed in shuffled.indices) {
            val remaining = order.cloneAndRemove(removed, removed + 1)
            val originalIndices = shuffled.indices.filterNot { it == removed }
            var index = remaining.firstIndex
            val actual = List(remaining.length) {
                val original = originalIndices[index]
                index = remaining.getNextIndex(index)
                original
            }
            assertEquals(shuffled - removed, actual)
            assertEquals(-1, index)
        }
    }

    @Test fun radioAppendsAndDoesNotDisplaceManuallyQueuedSongs() {
        assertEquals(shuffled + listOf(5, 6), insertShuffled(shuffled, index = 5, count = 2))
        val track = ResolvedTrack("a", "A", "Artist", url = "file:/a")
        val playing = PlaybackSnapshot(tracks = List(5) { track }, isPlaying = true, shuffle = true,
            currentIndex = 4, upcomingIndices = upcomingIndices(shuffled, 4, REPEAT_MODE_OFF))
        assertFalse(playing.needsRadioTracks)
        val nearEnd = playing.copy(currentIndex = 3, upcomingIndices = listOf(0))
        assertTrue(nearEnd.needsRadioTracks)
        assertFalse(nearEnd.copy(repeatMode = REPEAT_MODE_ALL).needsRadioTracks)
        assertFalse(nearEnd.copy(repeatMode = REPEAT_MODE_ONE).needsRadioTracks)
        assertFalse(nearEnd.copy(isPlaying = false).needsRadioTracks)
    }

    @Test fun draggingBetweenAnyTwoVisibleRowsAlsoWorksAcrossTheLoopBoundary() {
        for (order in listOf(shuffled, (0..4).toList())) {
            for (mode in listOf(REPEAT_MODE_OFF, REPEAT_MODE_ALL, REPEAT_MODE_ONE)) {
                for (current in order) {
                    val visible = upcomingIndices(order, current, mode)
                    for (from in visible.indices) for (to in visible.indices) {
                        val move = upcomingMove(order, current, mode, visible[from], to)
                        if (from == to) {
                            assertNull(move)
                            continue
                        }
                        requireNotNull(move)
                        val result = order.toMutableList()
                        result.add(move.to, result.removeAt(move.from))
                        val expected = visible.toMutableList()
                        expected.add(to, expected.removeAt(from))
                        assertEquals(expected, upcomingIndices(result, current, mode))
                    }
                }
            }
        }
    }

    @Test fun staleDragsCannotMoveCurrentOrAlreadyPlayedSongs() {
        assertNull(upcomingMove(shuffled, 1, REPEAT_MODE_OFF, 1, 0))
        assertNull(upcomingMove(shuffled, 1, REPEAT_MODE_OFF, 2, 0))
        assertNull(upcomingMove(shuffled, 1, REPEAT_MODE_OFF, 0, 2))
        assertNull(upcomingMove(shuffled, 1, REPEAT_MODE_ALL, 99, 0))
    }
}
