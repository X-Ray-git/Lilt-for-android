package com.lilt.app.data

import org.junit.Assert.assertEquals
import org.json.JSONObject
import org.junit.Assert.assertThrows
import org.junit.Test

class StreamQualityTest {
    @Test fun strictPlaybackNeverFallsBackEvenWithoutAnAccount() {
        for (signedIn in listOf(true, false)) {
            assertEquals(listOf("F000" to "flac"), StreamQuality.candidates("lossless", signedIn, true))
            assertEquals(listOf("F000" to "flac"), StreamQuality.candidates("hires", signedIn, true))
            assertEquals(listOf("M800" to "mp3"), StreamQuality.candidates("hq", signedIn, true))
            assertEquals(listOf("M500" to "mp3"), StreamQuality.candidates("standard", signedIn, true))
        }
    }

    @Test fun downloadsRetainTheirPreviousFallbackOrder() {
        assertEquals(listOf("F000" to "flac", "M800" to "mp3", "M500" to "mp3"),
            StreamQuality.candidates("lossless", true, false))
        assertEquals(listOf("M500" to "mp3"), StreamQuality.candidates("lossless", false, false))
        assertEquals(listOf("M800" to "mp3", "M500" to "mp3"), StreamQuality.candidates("hq", true, false))
    }

    @Test fun playbackStartsAtThePreferredLevelAndOnlyGoesDownWhenEnabled() {
        assertEquals(listOf("lossless", "hq", "standard"), StreamQuality.playbackOrder("lossless", true))
        assertEquals(listOf("hq", "standard"), StreamQuality.playbackOrder("hq", true))
        assertEquals(listOf("standard"), StreamQuality.playbackOrder("standard", true))
        assertEquals(listOf("lossless"), StreamQuality.playbackOrder("lossless", false))
    }

    @Test fun missingLinkForTheRightSongPermitsFallback() {
        val empty = JSONObject("""{"midurlinfo":[{"songmid":"test","purl":"","result":12}]}""")
        val error = assertThrows(QualityUnavailableException::class.java) {
            StreamQuality.playbackPath(empty, "test", "lossless", true)
        }
        assertEquals(12, error.code)
        assertEquals("lossless", error.quality)
        val valid = JSONObject("""{"midurlinfo":[{"songmid":"other","purl":"other"},{"songmid":"test","purl":"best"}]}""")
        assertEquals("best", StreamQuality.playbackPath(valid, "test", "lossless", false))
    }

    @Test fun skippedTrackIncludesTheExactResultsInOrderWithoutAnyLinks() {
        val lower = mutableListOf<String>()
        val error = assertThrows(QualityUnavailableException::class.java) {
            StreamQuality.selectPlayback("lossless", true, { _, next -> lower += next }) { quality ->
                val item = when (quality) {
                    "lossless" -> """{"songmid":"test","result":104003,"purl":"secret"}"""
                    "hq" -> """{"songmid":"test","result":0,"purl":"M500testfile.mp3"}"""
                    else -> """{"songmid":"test","result":12,"purl":""}"""
                }
                StreamQuality.playbackPath(JSONObject("""{"midurlinfo":[$item]}"""), "test", quality, true)
            }
        }
        assertEquals(listOf("hq", "standard"), lower)
        assertEquals("standard", error.quality)
        assertEquals(12, error.code)
        assertEquals(listOf(
            SkipAttempt("lossless", 104003, SkipReason.REFUSED),
            SkipAttempt("hq", 0, SkipReason.MISMATCH),
            SkipAttempt("standard", 12, SkipReason.EMPTY),
        ), error.attempts)
    }

    @Test fun separateLoadsDoNotInheritEarlierFailuresOrUntriedQualities() {
        val played = StreamQuality.selectPlayback("lossless", true, { _, _ -> }) { quality ->
            if (quality == "lossless") throw QualityUnavailableException(true, quality, 104003)
            quality
        }
        assertEquals("hq", played)
        val error = assertThrows(QualityUnavailableException::class.java) {
            StreamQuality.selectPlayback<String>("standard", true, { _, _ -> error("unexpected downgrade") }) {
                throw QualityUnavailableException(true, it)
            }
        }
        assertEquals(listOf(SkipAttempt("standard", null, SkipReason.EMPTY)), error.attempts)
    }

    @Test fun transportFailureIsNotTransformedIntoAnUnavailableSong() {
        assertThrows(java.net.SocketTimeoutException::class.java) {
            StreamQuality.selectPlayback<String>("hq", true, { _, _ -> }) {
                if (it == "hq") throw QualityUnavailableException(true, it, 104003)
                throw java.net.SocketTimeoutException()
            }
        }
    }

    @Test fun perFile104003DoesNotAcceptTheRefusedUrlOrInvalidateLogin() {
        for (entry in listOf(
            """{"songmid":"test","result":104003,"purl":""}""",
            """{"songmid":"test","result":"104003"}""",
            """{"songmid":"test","result":104003,"purl":"must-not-be-used"}""",
        )) {
            val data = JSONObject("""{"midurlinfo":[$entry]}""")
            val error = assertThrows(QualityUnavailableException::class.java) {
                StreamQuality.playbackPath(data, "test", "hq", signedIn = true)
            }
            assertEquals(104003, error.code)
            assertEquals("hq", error.quality)
            assertEquals(true, error.signedIn)
        }
    }

    @Test fun lowerQualityFilenamesCannotBeCachedUnderThePreferredKey() {
        val response = JSONObject("""{"midurlinfo":[{"songmid":"test","purl":"M800testfile.mp3"}]}""")
        assertThrows(QualityUnavailableException::class.java) {
            StreamQuality.playbackPath(response, "test", "lossless", true)
        }
        assertEquals("M800testfile.mp3", StreamQuality.playbackPath(response, "test", "hq", true))
    }

    @Test fun malformedUnrelatedAndDeniedRepliesAreNotQualityFallbackSignals() {
        for (reply in listOf("{}", """{"midurlinfo":[]}""", """{"midurlinfo":[{}]}""",
            """{"midurlinfo":[{"songmid":"other","purl":""}]}""",
            """{"midurlinfo":[{"songmid":"other","purl":"","result":104003}]}""",
            """{"midurlinfo":[{"songmid":"test","purl":"","result":104013}]}""",
            """{"midurlinfo":[{"songmid":"test","purl":"","result":500}]}""",
            """{"midurlinfo":[{"songmid":"test","purl":"unexpected","result":403}]}""",
            """{"midurlinfo":[{"songmid":"test","result":0}]}""",
            """{"midurlinfo":[{"songmid":"test","result":"bad"}]}""",
            """{"midurlinfo":[{"songmid":"test","purl":"","result":403}]}""")) {
            assertThrows(MusicApiException::class.java) {
                StreamQuality.playbackPath(JSONObject(reply), "test", "lossless", true)
            }
        }
    }
}
