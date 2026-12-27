package com.lilt.app

import android.app.Application
import com.lilt.app.data.DiagnosticLog
import com.lilt.app.data.QqMusicRepository
import com.lilt.app.data.NetworkMonitor
import com.lilt.app.data.LyricCache
import com.lilt.app.data.SkipHistory
import com.lilt.app.playback.AudioCache
import com.lilt.app.playback.PlaybackReports
import com.lilt.app.widget.PlayerWidgets

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class LiltApplication : Application() {
    val network by lazy { NetworkMonitor(this) }
    val diagnostics by lazy { DiagnosticLog(this) }
    internal val skipHistory by lazy { SkipHistory(this) }
    internal val playbackReports by lazy { PlaybackReports(diagnostics) }
    val repository by lazy { QqMusicRepository(this, network, diagnostics).also { it.maintainSession() } }
    val lyricCache by lazy { LyricCache(this) }
    /** One instance per process: SimpleCache locks its directory. */
    val audioCache by lazy { AudioCache(this) }
    internal val widgets by lazy { PlayerWidgets(this) }
}
