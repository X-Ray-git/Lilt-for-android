package com.lilt.app.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.os.PowerManager
import android.util.Log
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import com.lilt.app.LiltApplication
import com.lilt.app.playback.ServicePlaybackArchive
import com.lilt.app.playback.TrackMediaItem
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** All player access stays on its main looper. No controller or service is kept alive by a widget. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class PlayerWidgets(private val app: LiltApplication) : Player.Listener {
    private val manager = AppWidgetManager.getInstance(app)
    private val component = ComponentName(app, PlayerWidgetProvider::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate +
        CoroutineExceptionHandler { _, error -> Log.w("PlayerWidget", "Widget update failed", error) })
    private val writes = Mutex()
    private var player: Player? = null
    private var enabled = false
    private var likedMid: String? = null
    private var state: WidgetState? = null
    private var artwork: WidgetArt? = null
    private var load: Job? = null
    private var restore: Job? = null
    private var render: Job? = null
    private var ticker: Job? = null

    fun attach(player: Player) {
        this.player = player
        likedMid = null
        player.addListener(this)
        refresh()
    }

    fun detach() {
        player?.let {
            it.removeListener(this)
            if (enabled) show(snapshot(it).copy(showsPause = false))
        }
        player = null
        ticker?.cancel()
    }

    fun disable() {
        enabled = false
        restore?.cancel()
        ticker?.cancel()
        load?.cancel()
        render?.cancel()
        state = null
        artwork = null
    }

    fun refresh(): Job {
        restore?.cancel()
        return scope.launch {
            enabled = withContext(Dispatchers.IO) { manager.getAppWidgetIds(component).isNotEmpty() }
            if (!enabled) {
                disable()
                return@launch
            }
            val live = player
            if (live != null) {
                show(snapshot(live), force = true)
                updateTicker(live)
            } else {
                val saved = withContext(Dispatchers.IO) {
                    val archive = ServicePlaybackArchive.readSaved(app)
                    val repository = app.repository
                    WidgetState.restored(archive, repository.profile.value != null, repository.cachedLiked())
                }
                show(saved, force = true)
            }
            load?.join()
            render?.join()
        }.also { restore = it }
    }

    override fun onEvents(player: Player, events: Player.Events) {
        if (!enabled) return
        show(snapshot(player))
        updateTicker(player)
    }

    fun onFavorite(mid: String?) {
        likedMid = mid
        if (enabled) player?.let { show(snapshot(it)) }
    }

    private fun snapshot(player: Player) = WidgetState.from(
        player.currentMediaItem?.let(TrackMediaItem::fromMediaItem), !Util.shouldShowPlayButton(player),
        player.currentPosition, player.duration, app.repository.profile.value != null,
        liked = likedMid != null && player.currentMediaItem?.mediaId == likedMid,
    )

    private fun updateTicker(player: Player) {
        if (!player.isPlaying) {
            ticker?.cancel()
            return
        }
        if (ticker?.isActive == true) return
        ticker = scope.launch {
            val power = app.getSystemService(PowerManager::class.java)
            while (isActive) {
                delay(12_000)
                if (power.isInteractive) show(snapshot(player))
            }
        }
    }

    /** Show controls immediately. A late image may only decorate its own song. */
    private fun show(next: WidgetState, force: Boolean = false) {
        if (!force && state == next) return
        val url = next.track?.artwork.orEmpty()
        val changed = url != state?.track?.artwork.orEmpty()
        state = next
        if (changed) {
            load?.cancel()
            artwork = null
        }
        publish(next, artwork)
        if (url.isBlank() || artwork != null || (!changed && !force)) return
        load?.cancel()
        load = scope.launch {
            val art = withTimeoutOrNull(6_000) {
                withContext(Dispatchers.IO) { loadWidgetArt(app, url) }
            } ?: return@launch
            val current = state ?: return@launch
            if (current.track?.artwork != url) return@launch
            artwork = art
            publish(current, art)
        }
    }

    private fun publish(next: WidgetState, art: WidgetArt?) {
        render?.cancel()
        render = scope.launch(Dispatchers.IO) {
            writes.withLock {
                val views = widgetViews(app, next, art)
                ensureActive()
                manager.updateAppWidget(component, views)
            }
        }
    }
}
