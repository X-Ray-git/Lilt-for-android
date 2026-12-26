package com.lilt.app.playback

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSource
import com.lilt.app.data.QualityUnavailableException
import com.lilt.app.data.StreamQuality
import java.io.IOException

/** Select a format before reading even the first cached byte. A partial SQ prefix is not an HQ prefix. */
@UnstableApi
internal class PlaybackAudioSource(
    private val audio: AudioCache,
    private val upstream: DataSource.Factory,
    private val isOnline: () -> Boolean,
    private val preferred: () -> String,
    private val autoFallback: () -> Boolean,
    private val resolve: (Uri, String) -> Uri,
    private val onQuality: (String?, PlayingQuality) -> Unit = { _, _ -> },
    private val onFailure: (String?, String, Throwable, PlayingQuality?) -> Unit = { _, _, _, _ -> },
    private val onTryLower: (QualityUnavailableException) -> Unit = {},
) : DataSource {
    private val listeners = mutableListOf<TransferListener>()
    private var source: CacheDataSource? = null
    private var pinned: PlayingQuality? = null
    private var queueKey: String? = null

    override fun addTransferListener(transferListener: TransferListener) { listeners += transferListener }

    override fun open(dataSpec: DataSpec): Long {
        queueKey = dataSpec.key
        val requested = pinned?.requested ?: preferred()
        var attempted = pinned?.actual ?: requested
        try {
            val selection = select(dataSpec, requested) { missing, next ->
                onTryLower(missing)
                attempted = next
            }
            val actual = selection.source
            source = actual
            listeners.forEach(actual::addTransferListener)
            val length = actual.open(selection.spec)
            pinned = selection.quality
            onQuality(queueKey, selection.quality)
            return length
        } catch (error: IOException) {
            onFailure(queueKey, attempted, error, pinned)
            throw error
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = try {
        requireNotNull(source).read(buffer, offset, length)
    } catch (error: IOException) {
        onFailure(queueKey, requireNotNull(pinned).actual, error, pinned)
        throw error
    }

    override fun getUri(): Uri? = source?.uri
    override fun getResponseHeaders(): Map<String, List<String>> = source?.responseHeaders.orEmpty()
    override fun close() {
        try { source?.close() } finally { source = null; audio.refresh() }
    }

    class Selection(val quality: PlayingQuality, val spec: DataSpec, val source: CacheDataSource)

    /** Prefetch uses the same selection without publishing a player event. */
    fun select(
        spec: DataSpec, requested: String,
        onSkip: (QualityUnavailableException, String) -> Unit = { _, _ -> },
    ): Selection {
        val mid = spec.uri.lastPathSegment.orEmpty()
        val connected = isOnline()
        val fixed = pinned
        if (fixed != null) return selection(spec, mid, fixed, connected)
        if (!connected) {
            val cached = audio.cachedQuality(mid, requested, false) ?: throw IOException("No complete cached audio")
            return selection(spec, mid, PlayingQuality(requested, cached), false)
        }
        // A non-zero byte offset is meaningful only in the original format.
        val order = StreamQuality.playbackOrder(requested, autoFallback() && spec.position == 0L)
        for ((index, candidate) in order.withIndex()) {
            val quality = PlayingQuality(requested, candidate, downgraded = candidate != requested)
            if (audio.cachedQuality(mid, candidate, false) == candidate) return selection(spec, mid, quality, true)
            try {
                val link = resolve(spec.uri, candidate)
                return selection(spec, mid, quality, true, link)
            } catch (missing: QualityUnavailableException) {
                val next = order.getOrNull(index + 1) ?: throw missing
                onSkip(missing, next)
            }
        }
        error("Empty playback order")
    }

    private fun selection(
        spec: DataSpec, mid: String, quality: PlayingQuality, connected: Boolean, firstLink: Uri? = null,
    ): Selection {
        val factory = CacheDataSource.Factory().setCache(audio.cache)
        if (!connected) {
            factory.setUpstreamDataSourceFactory(null).setCacheWriteDataSinkFactory(null)
        } else {
            factory.setUpstreamDataSourceFactory {
                // Only this loader sees signed links. Resolve further holes and seeks at the pinned quality.
                ResolvingDataSource(upstream.createDataSource(), object : ResolvingDataSource.Resolver {
                    private var pending = firstLink
                    override fun resolveDataSpec(dataSpec: DataSpec): DataSpec {
                        val link = pending ?: resolve(spec.uri, quality.actual)
                        pending = null
                        return dataSpec.withUri(link)
                    }

                    override fun resolveReportedUri(uri: Uri): Uri = spec.uri
                })
            }
        }
        val keyed = spec.buildUpon().setKey(AudioCacheKey.of(mid, quality.actual)).build()
        return Selection(quality, keyed, factory.createDataSource())
    }
}
