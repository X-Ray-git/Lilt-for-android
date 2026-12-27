package com.lilt.app

import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceUtil
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.ContentMetadataMutations
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lilt.app.data.MusicApiException
import com.lilt.app.data.QualityUnavailableException
import com.lilt.app.data.SkipAction
import com.lilt.app.data.SkipAttempt
import com.lilt.app.data.SkipReason
import com.lilt.app.data.SkipRecord
import com.lilt.app.data.StreamQuality
import com.lilt.app.playback.AudioCache
import com.lilt.app.playback.AudioCacheKey
import com.lilt.app.playback.PlaybackAudioSource
import com.lilt.app.playback.PlaybackLoadPolicy
import com.lilt.app.playback.PlayingQuality
import com.lilt.app.playback.ResolvedTrack
import com.lilt.app.playback.RoutingDataSource
import com.lilt.app.playback.TrackMediaItem
import com.lilt.app.playback.UnavailableTrackSkipper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** A real Media3 cache and decoder, with a file-only upstream and synthetic silence. */
@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(UnstableApi::class)
class PlaybackQualityTest {
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val root = File(app.cacheDir, "quality-${UUID.randomUUID()}")
    private val levels = ConcurrentHashMap<String, PlayingQuality>()
    private val wav = silence()
    private lateinit var audio: AudioCache
    private lateinit var file: Uri

    @Before fun setUp() {
        audio = AudioCache(object : ContextWrapper(app) {
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
        })
        file = Uri.fromFile(File(root, "silence.wav").apply { writeBytes(wav) })
    }

    @After fun tearDown() {
        audio.cache.release()
        root.deleteRecursively()
    }

    @Test fun partialSqDoesNotPolluteHqAndSeekKeepsTheSameEncoding() {
        val sq = AudioCacheKey.of("first", "lossless")
        val hq = AudioCacheKey.of("first", "hq")
        val prefix = ByteArray(4096) { 0x5A }
        seedPrefix(sq, prefix)
        val attempts = mutableListOf<String>()
        var sqAvailable = false
        val source = sources { uri, quality ->
            attempts += quality
            fixtureLink(uri, quality, if (quality == "lossless" && !sqAvailable) 104003 else 0)
        }.createDataSource()

        assertArrayEquals(wav, source.readFixture())
        assertEquals(listOf("lossless", "hq"), attempts)
        assertEquals(PlayingQuality("lossless", "hq", downgraded = true), levels["one"])
        assertArrayEquals(prefix, audio.cache.getCachedSpans(sq).single().file!!.readBytes())
        assertTrue(audio.cache.isCached(hq, 0, wav.size.toLong()))
        assertEquals("hq", audio.cachedQuality("first", "hq", false))
        val redirect = ContentMetadata.getRedirectedUri(audio.cache.getContentMetadata(hq))
        assertTrue(redirect == null || redirect.scheme == "lilt")

        // The same period reopens at a byte offset inside the incompatible SQ prefix.
        sqAvailable = true
        attempts.clear()
        assertArrayEquals(wav.copyOfRange(512, wav.size), source.readFixture(position = 512L))
        assertTrue(attempts.isEmpty())
        assertEquals("hq", levels["one"]?.actual)
    }

    @Test fun disablingFallbackOrTimingOutStopsAtTheRequestedQuality() {
        for (enabled in listOf(false, true)) {
            val attempts = mutableListOf<String>()
            val source = sources(enabled) { uri, quality ->
                attempts += quality
                if (enabled) throw SocketTimeoutException("fixture")
                fixtureLink(uri, quality, if (quality == "lossless") 104003 else 0)
            }.createDataSource()
            val failure = runCatching { source.readFixture() }.exceptionOrNull()
            assertNotNull(failure)
            if (enabled) assertTrue(failure is SocketTimeoutException)
            else assertEquals(104003, (failure as QualityUnavailableException).code)
            assertEquals(listOf("lossless"), attempts)
            assertTrue(levels.isEmpty())
        }
    }

    @Test fun accessDenialsAndTopLevelErrorsNeverTriggerLowerQualityRequests() {
        for (code in listOf(401, 403, 104003)) {
            val attempts = mutableListOf<String>()
            val source = sources { uri, quality ->
                attempts += quality
                // A failed RPC throws before per-track results are parsed, even for the same code.
                if (code == 104003) throw MusicApiException("RPC rejected", code)
                fixtureLink(uri, quality, code)
            }.createDataSource()
            val failure = runCatching { source.readFixture() }.exceptionOrNull()
            assertEquals(code, (failure as MusicApiException).serviceCode)
            assertEquals(listOf("lossless"), attempts)
            assertTrue(levels.isEmpty())
            assertTrue(audio.cache.keys.isEmpty())
        }
    }

    @Test fun prefetchCachesOnlyTheSelectedQualityWithoutPublishingPlayback() {
        val attempts = mutableListOf<String>()
        val source = PlaybackAudioSource(audio, FileDataSource.Factory(), { true }, { "lossless" }, { true },
            resolve = { _, quality ->
                attempts += quality
                if (quality != "standard") throw QualityUnavailableException(signedIn = true, quality = quality)
                file
            },
            onQuality = { _, _ -> fail("Prefetch changed the playing quality") },
            onTryLower = { fail("Prefetch published a playback event") })
        val spec = DataSpec.Builder().setUri("lilt://song/next?quality=lossless").setKey("two").build()
        val selected = source.select(spec, "lossless")
        CacheWriter(selected.source, selected.spec, null, null).cache()
        audio.refresh()
        assertEquals(listOf("lossless", "hq", "standard"), attempts)
        assertEquals(setOf(AudioCacheKey.of("next", "standard")), audio.cache.keys)
        assertEquals("standard", audio.cachedQuality("next", "lossless", false))
    }

    @Test fun networkFailureOnHqAfterRefusedSqIsReportedAtHq() {
        val skipped = mutableListOf<String>()
        var failureQuality: String? = null
        val source = PlaybackAudioSource(audio, FileDataSource.Factory(), { true }, { "lossless" }, { true },
            resolve = { uri, quality ->
                if (quality == "hq") throw SocketTimeoutException("fixture")
                fixtureLink(uri, quality, 104003)
            },
            onFailure = { _, quality, _, _ -> failureQuality = quality },
            onTryLower = { skipped += it.quality })
        val failure = runCatching { source.readFixture() }.exceptionOrNull()
        assertTrue(failure is SocketTimeoutException)
        assertEquals(listOf("lossless"), skipped)
        assertEquals("hq", failureQuality)
    }

    @Test fun playerDoesNotRepeatAnExhaustedQualityLadder() = runBlocking<Unit>(Dispatchers.Main) {
        val attempts = mutableListOf<String>()
        val factory = sources { uri, quality ->
            attempts.add(quality)
            fixtureLink(uri, quality, 104003)
        }
        val player = ExoPlayer.Builder(app).setMediaSourceFactory(DefaultMediaSourceFactory(factory)
            .setLoadErrorHandlingPolicy(PlaybackLoadPolicy())).build()
        try {
            player.setMediaItem(TrackMediaItem.toMediaItem(
                ResolvedTrack("missing", "Silence", "Fixture", url = "lilt://song/missing")))
            player.prepare()
            withTimeout(8_000) { while (player.playerError == null) delay(50) }
            assertEquals(listOf("lossless", "hq", "standard"), attempts)
            val failure = generateSequence<Throwable>(player.playerError) { it.cause }
                .filterIsInstance<QualityUnavailableException>().first()
            assertEquals(104003, failure.code)
            assertEquals("standard", failure.quality)
            assertTrue(failure.signedIn)
            assertTrue(audio.cache.keys.isEmpty())
            assertTrue(levels.isEmpty())
        } finally { player.release() }
    }

    @Test fun completeOfflineAlternativeRequiresNoNetworkOrOnlineDowngrade() {
        val writer = sources { _, _ -> file }.createDataSource()
        assertArrayEquals(wav, writer.readFixture())
        val offline = PlaybackAudioSource(audio, FileDataSource.Factory(), { false }, { "hq" }, { false },
            resolve = { _, _ -> error("Offline playback must not request a link") },
            onQuality = { key, value -> levels[requireNotNull(key)] = value })
        assertArrayEquals(wav, offline.readFixture())
        assertEquals(PlayingQuality("hq", "lossless"), levels["one"])
    }

    @Test fun playerSeeksAndRetriesThePreferredQualityOnTheNextItem() = runBlocking<Unit>(Dispatchers.Main) {
        val factory = sources { uri, quality ->
            fixtureLink(uri, quality, if (uri.lastPathSegment == "first" && quality == "lossless") 104003 else 0)
        }
        val player = ExoPlayer.Builder(app).setMediaSourceFactory(DefaultMediaSourceFactory(factory)).build()
        try {
            val queue = listOf("first", "second").map { mid ->
                TrackMediaItem.toMediaItem(ResolvedTrack(mid, mid, "Fixture", "", "", "lilt://song/$mid?quality=lossless"))
            }
            val first = TrackMediaItem.queueKey(queue[0], 0)
            val second = TrackMediaItem.queueKey(queue[1], 1)
            player.setMediaItems(queue)
            player.prepare()
            player.play()
            player.awaitPlaying(0, 100)
            assertEquals(PlayingQuality("lossless", "hq", downgraded = true), levels[first])
            player.seekTo(5_000)
            player.awaitPlaying(0, 5_100)
            player.seekToNextMediaItem()
            player.awaitPlaying(1, 100)
            assertEquals(PlayingQuality("lossless", "lossless"), levels[second])
            assertEquals("hq", levels[first]?.actual)
        } finally { player.release() }
    }

    @Test fun automaticTransitionSkipsAnUnavailableTrackButSelectingItKeepsTheError() =
        withUnavailableTracks("missing-1") { player, messages, history ->
            // An intermediate playerError can be visible until the listener prepares the next item.
            withTimeout(10_000) {
                while (player.currentMediaItemIndex != 2 || !player.isPlaying || player.currentPosition < 100) delay(30)
            }
            assertTrue(messages.single().contains("missing-1"))
            assertNull(player.playerError)
            val entry = history.single()
            assertEquals(SkipAction.SKIP, entry.action)
            assertEquals("missing-1", entry.mid)
            assertEquals("missing-1", entry.title)
            assertEquals("Fixture", entry.artist)
            assertEquals(listOf("lossless", "hq", "standard").map {
                SkipAttempt(it, 104003, SkipReason.REFUSED)
            }, entry.attempts)

            player.seekToDefaultPosition(1)
            withTimeout(8_000) { while (player.playerError == null) delay(30) }
            assertEquals(1, player.currentMediaItemIndex)
            assertEquals(1, messages.size)
            assertEquals(1, history.size)
        }

    @Test fun threeConsecutiveUnavailableTracksStopBeforeTheNextPlayableTrack() =
        withUnavailableTracks("missing-1", "missing-2", "missing-3") { player, _, history ->
            withTimeout(10_000) {
                while (player.currentMediaItemIndex != 3 || player.playerError == null || player.playWhenReady) delay(30)
            }
            assertEquals("missing-3", player.currentMediaItem?.mediaId)
            assertFalse(player.isPlaying)
            assertEquals(listOf("missing-1", "missing-2", "missing-3"), history.map { it.mid })
            assertEquals(listOf(SkipAction.SKIP, SkipAction.SKIP, SkipAction.LIMIT), history.map { it.action })
        }

    private fun withUnavailableTracks(
        vararg missing: String,
        check: suspend (ExoPlayer, List<String>, List<SkipRecord>) -> Unit,
    ) = runBlocking<Unit>(Dispatchers.Main) {
        val messages = mutableListOf<String>()
        val history = mutableListOf<SkipRecord>()
        val factory = sources { uri, quality ->
            fixtureLink(uri, quality, if (requireNotNull(uri.lastPathSegment) in missing) 104003 else 0)
        }
        val player = ExoPlayer.Builder(app).setMediaSourceFactory(DefaultMediaSourceFactory(factory)
            .setLoadErrorHandlingPolicy(PlaybackLoadPolicy())).build()
        try {
            player.addListener(UnavailableTrackSkipper(player, { true }, { history.addAll(it) }) { messages.add(it) })
            player.setMediaItems(listOf("first", *missing, "last").map { mid ->
                TrackMediaItem.toMediaItem(ResolvedTrack(mid, mid, "Fixture", url = "lilt://song/$mid"))
            })
            player.prepare()
            player.play()
            player.awaitPlaying(0, 100)
            assertTrue(messages.isEmpty())
            assertTrue(history.isEmpty())
            // Seek inside the good track so ExoPlayer itself performs the cross-track transition.
            player.seekTo(player.duration - 600)
            check(player, messages, history)
        } finally { player.release() }
    }

    private suspend fun ExoPlayer.awaitPlaying(index: Int, position: Long) = withTimeout(10_000) {
        while (currentMediaItemIndex != index || !isPlaying || currentPosition < position) {
            playerError?.let { throw it }
            delay(30)
        }
    }

    private fun fixtureLink(uri: Uri, quality: String, result: Int): Uri {
        val mid = requireNotNull(uri.lastPathSegment)
        val item = JSONObject().put("songmid", mid).put("result", result)
            .put("purl", if (result == 0) file.toString() else "")
        val data = JSONObject().put("midurlinfo", JSONArray().put(item))
        return Uri.parse(StreamQuality.playbackPath(data, mid, quality, signedIn = true))
    }

    private fun sources(enabled: Boolean = true, resolve: (Uri, String) -> Uri): DataSource.Factory {
        val files = FileDataSource.Factory()
        return RoutingDataSource.Factory(DataSource.Factory {
            PlaybackAudioSource(audio, files, { true }, { "lossless" }, { enabled }, resolve,
                onQuality = { key, value -> levels[requireNotNull(key)] = value })
        }, files)
    }

    private fun DataSource.readFixture(position: Long = 0L): ByteArray = try {
        open(DataSpec.Builder().setUri("lilt://song/first?quality=lossless").setKey("one").setPosition(position).build())
        DataSourceUtil.readToEnd(this)
    } finally { close() }

    private fun seedPrefix(key: String, bytes: ByteArray) {
        val cache = audio.cache
        val span = cache.startReadWrite(key, 0, bytes.size.toLong())
        try {
            val target = cache.startFile(key, 0, bytes.size.toLong())
            target.writeBytes(bytes)
            cache.commitFile(target, bytes.size.toLong())
            val metadata = ContentMetadataMutations()
            ContentMetadataMutations.setContentLength(metadata, wav.size.toLong())
            cache.applyContentMetadataMutations(key, metadata)
        } finally { cache.releaseHoleSpan(span) }
        audio.refresh()
    }

    private fun silence(): ByteArray {
        val bytes = 20 * 8_000 * 2
        return ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + bytes); put("WAVEfmt ".toByteArray())
            putInt(16); putShort(1); putShort(1); putInt(8_000); putInt(16_000); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(bytes)
        }.array()
    }
}
