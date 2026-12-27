package com.lilt.app.playback

import androidx.media3.common.Player
import com.lilt.app.data.MusicApiException
import com.lilt.app.data.QualityUnavailableException
import com.lilt.app.playback.AutoSkipSequence.Decision
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.SocketTimeoutException

class AutoSkipSequenceTest {
    private val sequence = AutoSkipSequence()
    private val unavailable = QualityUnavailableException(true, "standard", 104003)

    private fun failTrack(
        key: String = "a", next: String? = "b", cause: Throwable? = unavailable,
        enabled: Boolean = true, playing: Boolean = true, repeat: Int = Player.REPEAT_MODE_OFF,
    ) = sequence.failure(key, next, cause, enabled, playing, repeat)

    @Test fun skipsOnlyNaturallySelectedItems() {
        assertEquals(Decision.Stay, failTrack())
        for (reason in listOf(Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED,
            Player.MEDIA_ITEM_TRANSITION_REASON_SEEK, Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT)) {
            sequence.transition("a", reason)
            assertEquals(Decision.Stay, failTrack())
        }
        for (code in listOf(104003, 12, null)) {
            sequence.transition("a", Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
            assertEquals(Decision.Skip, failTrack(cause = QualityUnavailableException(true, "standard", code)))
        }
    }

    @Test fun transportLoginAndIncompleteQualityAttemptsStayOnTheSong() {
        for (cause in listOf(
            SocketTimeoutException(), MusicApiException("expired", 10, loginRejected = true),
            MusicApiException("refused", 403), MusicApiException("RPC failed", 104003),
            QualityUnavailableException(false, "standard", 104003),
            QualityUnavailableException(true, "hq", 104003), QualityUnavailableException(true, "lossless"),
            IllegalStateException(), null,
        )) {
            sequence.transition("a", Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
            assertEquals(Decision.Stay, failTrack(cause = cause))
            assertEquals(Decision.Stay, failTrack()) // manual retry without a transition
        }
    }

    @Test fun settingPauseRepeatOneAndQueueEndPreventSkipping() {
        fun arm() = sequence.transition("a", Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
        arm()
        assertEquals(Decision.Stay, failTrack(enabled = false))
        arm()
        assertEquals(Decision.Stay, failTrack(playing = false))
        arm()
        assertEquals(Decision.Stay, failTrack(repeat = Player.REPEAT_MODE_ONE))
        arm()
        assertEquals(Decision.Stay, failTrack(next = null))
        arm()
        assertEquals(Decision.Stay, failTrack(next = "a", repeat = Player.REPEAT_MODE_ALL))
    }

    @Test fun thirdFailurePausesAndARetryStaysOnThatItem() {
        sequence.transition("a", Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
        assertEquals(Decision.Skip, failTrack())
        sequence.transition("b", Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
        assertEquals(Decision.Skip, failTrack("b", "c"))
        sequence.transition("c", Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
        assertEquals(Decision.Limit, failTrack("c", "d"))
        assertEquals(Decision.Stay, failTrack("c", "d"))
    }

    @Test fun successfulPlaybackAndANewNaturalTransitionStartFreshRuns() {
        repeat(4) {
            sequence.transition("a", Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
            assertEquals(Decision.Skip, failTrack())
            sequence.transition("b", Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
            sequence.reset()
            assertEquals(Decision.Stay, failTrack("b", "c"))
        }
    }

    @Test fun manualSelectionOrQueueReplacementDuringASkipCancelsTheRun() {
        sequence.transition("a", Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
        assertEquals(Decision.Skip, failTrack())
        sequence.transition("c", Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
        assertEquals(Decision.Stay, failTrack("c", "d"))
        sequence.transition("a", Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
        assertEquals(Decision.Skip, failTrack())
        sequence.transition("b", Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED)
        assertEquals(Decision.Stay, failTrack("b", "c"))
        sequence.transition("d", Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
        assertEquals(Decision.Stay, failTrack("old-key", "e"))
    }

    @Test fun shuffledRepeatAllUsesQueueOccurrencesAndNeverRevisitsAFailedOne() {
        val order = listOf(2, 0, 1)
        val mode = Player.REPEAT_MODE_ALL
        val next = upcomingIndices(order, 1, mode).first()
        sequence.transition("1", Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
        assertEquals(Decision.Skip, failTrack("1", next.toString(), repeat = mode))
        sequence.transition("2", Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
        assertEquals(Decision.Stay, failTrack("2", "1", repeat = mode))
    }
}
