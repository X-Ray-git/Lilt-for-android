package com.lilt.app.playback

import android.animation.ValueAnimator
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.FlagSet
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.DefaultMediaNotificationProvider
import com.lilt.app.LiltApplication
import com.lilt.app.R
import com.lilt.app.data.SkipAction
import com.lilt.app.data.SkipHistory
import com.lilt.app.data.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.math.pow

/**
 * Owns the player independently from the Activity. MediaSessionService supplies the
 * foreground notification and routes lock-screen / headset controls to this player.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class LiltPlaybackService : MediaLibraryService() {
    private var session: MediaLibrarySession? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val preferences by lazy { getSharedPreferences("lilt_settings", Context.MODE_PRIVATE) }
    private var archive: ServicePlaybackArchive? = null
    private var prefetchJob: Job? = null
    @Volatile private var prefetchWriter: CacheWriter? = null
    private var prefetchIdentity: String? = null
    private var lyricJob: Job? = null
    private var lyricMid: String? = null
    private var playbackNotice: Toast? = null
    private val downloads by lazy { com.lilt.app.data.DownloadLibrary(this) }

    override fun onCreate() {
        super.onCreate()
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this).build().apply {
                setSmallIcon(R.mipmap.ic_lilt)
            },
        )
        val app = application as LiltApplication
        val http = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
        val httpFactory = OkHttpDataSource.Factory(http)
            .setUserAgent("Lilt-Android/0.1")
            .setDefaultRequestProperties(
                mapOf("Referer" to "https://y.qq.com/", "Origin" to "https://y.qq.com"),
            )
        val plain = DefaultDataSource.Factory(this, httpFactory)
        val reports = app.playbackReports
        val onlineAudio = {
            PlaybackAudioSource(app.audioCache, plain, { app.network.isOnline },
                ::preferredQuality, ::autoFallback, { uri, quality ->
                    // Only invoked on a loader or prefetch thread.
                    Uri.parse(runBlocking { app.repository.songUrl(songFromUri(uri), quality, strictQuality = true) })
                }, reports::opened, reports::failed, reports::tryingLower)
        }
        val routing = RoutingDataSource.Factory(DataSource.Factory(onlineAudio), plain, downloads::uri) { key ->
            reports.opened(key, PlayingQuality(preferredQuality(), "", local = true))
        }
        val exo = ExoPlayer.Builder(this)
            .setMediaSourceFactory(
                androidx.media3.exoplayer.source.DefaultMediaSourceFactory(routing)
                    .setLoadErrorHandlingPolicy(PlaybackLoadPolicy()),
            )
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        val player = ShapedPlayer(exo)
        player.addListener(UnavailableTrackSkipper(player, ::autoSkipUnavailable, app.skipHistory::record, ::showPlaybackNotice))
        exo.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                skipUnavailable(exo)
                fetchCurrentLyrics(exo)
                prefetchNext(exo, onlineAudio)
            }
        })
        scope.launch {
            app.network.online.collectLatest { online ->
                if (!online) {
                    cancelPrefetch()
                    reopenOffline(exo)
                }
                skipUnavailable(exo)
                fetchCurrentLyrics(exo)
                prefetchNext(exo, onlineAudio)
            }
        }
        scope.launch {
            app.audioCache.available.collectLatest { skipUnavailable(exo) }
        }
        scope.launch {
            app.audioCache.generation.collectLatest { cancelPrefetch() }
        }
        archive = ServicePlaybackArchive(this, player, scope, exo).also { it.restoreIfEmpty() }
        val launchIntent = Intent().setClassName(packageName, "com.lilt.app.MainActivity")
            .setAction(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val activity = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        app.widgets.attach(player)
        val controls = NotificationControls(this, player, app.repository, scope, app.widgets::onFavorite) { item ->
            TrackMediaItem.song(item) ?: item.localConfiguration?.uri?.let(::songFromUri)
        }
        val callback = PlaybackSessionCallback(requireNotNull(archive), controls, QueueCommands(exo))
        session = MediaLibrarySession.Builder(this, player, callback)
            .setSessionActivity(activity)
            .setMediaButtonPreferences(controls.buttons())
            .build()
            .also { controls.session = it }
    }

    private fun canPlay(item: MediaItem): Boolean {
        val app = application as LiltApplication
        return item.localConfiguration?.uri?.scheme != "lilt" || item.mediaId in app.audioCache.available.value || downloads.uri(item.mediaId) != null
    }

    /** Drop an open network loader so a complete alternate quality can be selected immediately. */
    private fun reopenOffline(exo: ExoPlayer) {
        if (exo.playerError != null) return
        val app = application as LiltApplication
        val item = exo.currentMediaItem ?: return
        val uri = item.localConfiguration?.uri ?: return
        if (uri.scheme != "lilt") return
        val current = app.playbackReports[TrackMediaItem.queueKey(item, exo.currentMediaItemIndex)]?.quality
        val requested = current?.actual ?: preferredQuality()
        if (current?.local == true || app.audioCache.cachedQuality(item.mediaId, requested, false) == requested) return
        val index = exo.currentMediaItemIndex
        val position = exo.currentPosition
        // Losing the network during a stream is different from starting an offline queue.
        if (exo.playWhenReady && !canPlay(item)) {
            exo.pause()
            showPlaybackNotice("网络连接中断，已暂停播放")
        }
        exo.stop()
        exo.seekTo(index, position)
        if (exo.playWhenReady && canPlay(item)) exo.prepare()
    }

    private fun skipUnavailable(exo: ExoPlayer) {
        val app = application as LiltApplication
        if (app.network.isOnline || !exo.playWhenReady || exo.mediaItemCount == 0 || exo.playerError != null) return
        val current = exo.currentMediaItem ?: return
        if (canPlay(current)) return
        // An offline queue can use complete local tracks without attempting each missing stream.
        val skip = if (!autoSkipUnavailable() || exo.repeatMode == Player.REPEAT_MODE_ONE) null
            else offlineSkip(exo.playbackOrder(), exo.currentMediaItemIndex) { canPlay(exo.getMediaItemAt(it)) }
        if (skip == null) { exo.pause(); exo.stop(); return }
        val time = System.currentTimeMillis()
        val records = if (!app.skipHistory.enabled.value) emptyList() else
            skip.skipped.takeLast(SkipHistory.MAX_RECORDS).map {
                exo.getMediaItemAt(it).skipRecord(SkipAction.OFFLINE, time = time)
            }
        exo.seekToDefaultPosition(skip.next)
        app.skipHistory.record(records)
        exo.prepare()
    }

    private fun fetchCurrentLyrics(exo: ExoPlayer) {
        val app = application as LiltApplication
        val item = exo.currentMediaItem ?: return
        if (!app.network.isOnline || item.localConfiguration?.uri?.scheme != "lilt") return
        val song = TrackMediaItem.song(item) ?: songFromUri(item.localConfiguration!!.uri)
        if (lyricMid == song.mid) return
        lyricJob?.cancel()
        lyricMid = song.mid
        lyricJob = scope.launch(Dispatchers.IO) {
            try {
                if (app.lyricCache.get(song.mid) == null) app.lyricCache.put(song.mid, downloads.lyrics(song) ?: app.repository.lyrics(song))
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                lyricMid = null
            }
        }
    }

    private fun preferredQuality() = preferences.getString("quality", "standard") ?: "standard"
    private fun autoFallback() = preferences.getBoolean("auto_fallback", true)
    private fun autoSkipUnavailable() = preferences.getBoolean("auto_skip_unavailable", true)

    private fun showPlaybackNotice(message: String) {
        playbackNotice?.cancel()
        playbackNotice = Toast.makeText(this, message, Toast.LENGTH_SHORT).also { it.show() }
    }

    private fun prefetchNext(exo: ExoPlayer, onlineAudio: () -> PlaybackAudioSource) {
        val app = application as LiltApplication
        if (!app.network.isOnline || !exo.playWhenReady) { cancelPrefetch(); return }
        val nextIndex = exo.nextMediaItemIndex
        if (nextIndex == C.INDEX_UNSET || nextIndex == exo.currentMediaItemIndex) { cancelPrefetch(); return }
        val item = exo.getMediaItemAt(nextIndex)
        val uri = item.localConfiguration?.uri
        if (uri?.scheme != "lilt") { cancelPrefetch(); return }
        val quality = preferredQuality()
        val key = AudioCacheKey.of(item.mediaId, quality) + "|" + autoFallback()
        if (prefetchIdentity == key) return
        cancelPrefetch()
        prefetchIdentity = key
        val song = TrackMediaItem.song(item) ?: songFromUri(uri)
        prefetchJob = scope.launch(Dispatchers.IO) {
            var writer: CacheWriter? = null
            try {
                if (downloads.uri(item.mediaId) != null) return@launch
                try {
                    if (app.lyricCache.get(song.mid) == null) app.lyricCache.put(song.mid, app.repository.lyrics(song))
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                }
                ensureActive()
                val selected = onlineAudio().select(DataSpec.Builder().setUri(uri).build(), quality)
                ensureActive()
                writer = CacheWriter(selected.source, selected.spec, null, null)
                prefetchWriter = writer
                ensureActive()
                writer.cache()
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                // Prefetch never turns an otherwise playable queue into an error state.
            } finally {
                if (prefetchWriter === writer) prefetchWriter = null
                app.audioCache.refresh()
            }
        }
    }

    private fun cancelPrefetch() {
        prefetchWriter?.cancel()
        prefetchJob?.cancel()
        prefetchJob = null
        prefetchIdentity = null
    }

    private fun songFromUri(uri: Uri) = Song(uri.lastPathSegment.orEmpty(),
        uri.getQueryParameter("id")?.toLongOrNull() ?: 0, uri.getQueryParameter("title").orEmpty(),
        uri.getQueryParameter("artist").orEmpty(), mediaMid = uri.getQueryParameter("mediaMid").orEmpty(),
        albumMid = uri.getQueryParameter("albumMid").orEmpty())

    /**
     * Applies the volume shaping of the settings: loudness normalization from QQ's measured
     * gain, and short fades on play, pause and skipping. Neither ever blocks playback. A fading
     * pause is reported at once, so controls follow the tap rather than the end of the fade.
     */
    private inner class ShapedPlayer(private val exo: ExoPlayer) : ForwardingPlayer(exo) {
        private var loudness = 1f
        private var fade = 1f
        private var animator: ValueAnimator? = null
        private var lookup: Job? = null
        private var fadingOut = false
        private val listeners = mutableListOf<Player.Listener>()

        private val settingsListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "normalize") normalize(exo.currentMediaItem)
        }

        init {
            exo.addListener(object : Player.Listener {
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    normalize(mediaItem)
                    if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK && fades() && playWhenReady) ramp(0f, 1f, 420)
                }
            })
            normalize(exo.currentMediaItem)
            preferences.registerOnSharedPreferenceChangeListener(settingsListener)
        }

        override fun addListener(listener: Player.Listener) { super.addListener(listener); listeners += listener }
        override fun removeListener(listener: Player.Listener) { super.removeListener(listener); listeners -= listener }
        override fun getPlayWhenReady() = !fadingOut && super.getPlayWhenReady()
        override fun isPlaying() = !fadingOut && super.isPlaying()

        override fun setShuffleModeEnabled(enabled: Boolean) {
            if (enabled == shuffleModeEnabled) return
            super.setShuffleModeEnabled(enabled)
            if (enabled) startShuffle()
        }

        override fun setMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long) {
            super.setMediaItems(mediaItems, startIndex, startPositionMs)
            if (shuffleModeEnabled) startShuffle()
        }

        private fun startShuffle() {
            val order = playbackOrder()
            if (order.firstOrNull() != currentMediaItemIndex && order.isNotEmpty()) {
                exo.applyShuffleOrder(startAtCurrent(order, currentMediaItemIndex))
            }
        }

        // Media3 normally inserts new tracks at random slots. An indexed insert is
        // "play next" in Lilt, while personal FM appends to the end of this pass.
        override fun addMediaItems(index: Int, mediaItems: List<MediaItem>) {
            val order = if (shuffleModeEnabled) playbackOrder() else null
            val after = currentMediaItemIndex
            super.addMediaItems(index, mediaItems)
            if (order != null) exo.applyShuffleOrder(insertShuffled(order, index, mediaItems.size, after))
        }

        override fun addMediaItems(mediaItems: List<MediaItem>) {
            val order = if (shuffleModeEnabled) playbackOrder() else null
            super.addMediaItems(mediaItems)
            if (order != null) exo.applyShuffleOrder(insertShuffled(order, order.size, mediaItems.size))
        }

        override fun play() {
            if (!fades() || exo.isPlaying) { cancelRamp(); fade = 1f; apply(); super.play(); return }
            fade = 0f; apply()
            super.play()
            ramp(0f, 1f, 360)
        }

        override fun pause() {
            if (fadingOut) return
            if (!fades() || !exo.isPlaying) { cancelRamp(); super.pause(); fade = 1f; apply(); return }
            ramp(fade, 0f, 280) { super.pause(); fade = 1f; apply(); setFadingOut(false) }
            setFadingOut(true)
        }

        override fun release() {
            cancelRamp(); lookup?.cancel()
            preferences.unregisterOnSharedPreferenceChangeListener(settingsListener)
            super.release()
        }

        private fun fades() = preferences.getBoolean("fade", false)

        /** gain = 10^((dB + 4)/20), capped by the peak; Android can attenuate but not amplify. */
        private fun normalize(item: MediaItem?) {
            lookup?.cancel()
            loudness = 1f; apply()
            val mid = item?.mediaId?.takeUnless { it.startsWith("content:") || it.contains(':') } ?: return
            if (!preferences.getBoolean("normalize", false)) return
            lookup = scope.launch {
                val (gain, peak) = runCatching { (application as LiltApplication).repository.loudness(mid) }.getOrNull() ?: return@launch
                if (exo.currentMediaItem?.mediaId != mid || gain == 0.0 && peak == 0.0) return@launch
                var value = 10.0.pow((gain + 4) / 20)
                if (peak > 0) value = min(value, 1 / peak)
                loudness = value.coerceIn(0.05, 1.0).toFloat()
                apply()
            }
        }

        private fun ramp(from: Float, to: Float, duration: Long, then: (() -> Unit)? = null) {
            cancelRamp()
            animator = ValueAnimator.ofFloat(from, to).apply {
                this.duration = duration
                addUpdateListener { fade = it.animatedValue as Float; apply() }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    private var cancelled = false
                    override fun onAnimationCancel(animation: android.animation.Animator) { cancelled = true }
                    override fun onAnimationEnd(animation: android.animation.Animator) { if (!cancelled) then?.invoke() }
                })
                start()
            }
        }

        private fun cancelRamp() { animator?.cancel(); animator = null; setFadingOut(false) }

        /** The wrapped player only learns of the pause when the fade ends, so tell the listeners here. */
        private fun setFadingOut(value: Boolean) {
            val wasReady = playWhenReady
            val wasPlaying = isPlaying
            fadingOut = value
            val ready = playWhenReady
            val playing = isPlaying
            if (ready == wasReady && playing == wasPlaying) return
            val events = FlagSet.Builder().add(Player.EVENT_PLAY_WHEN_READY_CHANGED)
                .addIf(Player.EVENT_IS_PLAYING_CHANGED, playing != wasPlaying).build()
            listeners.toList().forEach {
                if (ready != wasReady) it.onPlayWhenReadyChanged(ready, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                if (playing != wasPlaying) it.onIsPlayingChanged(playing)
                it.onEvents(this, Player.Events(events))
            }
        }
        private fun apply() { exo.volume = loudness * fade }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = session?.player
        if (
            player == null || !player.playWhenReady || player.mediaItemCount == 0 ||
            player.playbackState == Player.STATE_IDLE || player.playbackState == Player.STATE_ENDED
        ) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        cancelPrefetch()
        (application as LiltApplication).widgets.detach()
        archive?.close()
        session?.let {
            it.player.release()
            it.release()
        }
        session = null
        scope.cancel()
        super.onDestroy()
    }
}
