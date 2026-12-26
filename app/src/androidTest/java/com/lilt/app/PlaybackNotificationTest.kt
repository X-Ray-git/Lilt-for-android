package com.lilt.app

import android.app.Notification
import android.app.NotificationManager
import android.media.session.MediaController
import android.media.session.MediaSession
import androidx.activity.ComponentActivity
import androidx.core.os.BundleCompat
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lilt.app.playback.PlaybackConnection
import com.lilt.app.playback.ResolvedTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(AndroidJUnit4::class)
class PlaybackNotificationTest {
    @Test fun mediaNotificationControlsLocalPlaybackInBackground() = runBlocking<Unit> {
        val app = ApplicationProvider.getApplicationContext<LiltApplication>()
        val notifications = requireNotNull(app.getSystemService(NotificationManager::class.java))
        assumeTrue("Enable notifications for the debug app before this test", notifications.areNotificationsEnabled())

        // The empty activity from ui-test-manifest starts the service in the foreground without loading the catalog.
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val start = automation.executeShellCommand("am start -W -n ${app.packageName}/androidx.activity.ComponentActivity")
        ParcelFileDescriptor.AutoCloseInputStream(start).use { it.readBytes() }
        val activity = withTimeout(5_000) {
            withContext(Dispatchers.Main) {
                val monitor = ActivityLifecycleMonitorRegistry.getInstance()
                while (monitor.getActivitiesInStage(Stage.RESUMED).isEmpty()) delay(50)
                monitor.getActivitiesInStage(Stage.RESUMED).single() as ComponentActivity
            }
        }
        val audio = File.createTempFile("notification-", ".wav", app.cacheDir)
        val connection = PlaybackConnection(app)
        val uri = audio.toURI().toString()
        try {
            audio.writeBytes(silence())
            withTimeout(10_000) { connection.connect() }
            assumeTrue("Keep an existing debug queue intact", connection.state.value.tracks.isEmpty())
            connection.setQueue(listOf(ResolvedTrack(uri, "Notification test", "Local fixture", url = uri)))
            val started = withTimeout(15_000) {
                connection.state.first {
                    it.current?.id == uri && it.isPlaying && it.durationMs > 0 && it.playingQuality != null
                }
            }
            assertTrue("Local WAV must be identified as local playback", started.playingQuality?.local == true)
            withContext(Dispatchers.Main) { activity.moveTaskToBack(true) }

            // Use the session published to Android, independently of the in-app controller.
            val session = MediaController(app, awaitNotificationSession(notifications))
            assertEquals(app.packageName, session.packageName)
            session.transportControls.pause()
            val paused = withTimeout(5_000) {
                connection.state.first { it.current?.id == uri && !it.isPlaying && !it.showsPause && it.error == null }
            }
            session.transportControls.play()
            withTimeout(5_000) {
                connection.state.first { it.current?.id == uri && it.isPlaying && it.positionMs > paused.positionMs }
            }
            assertEquals(session.sessionToken, awaitNotificationSession(notifications))
        } finally {
            withContext(Dispatchers.Main) {
                if (connection.state.value.current?.id == uri) connection.remove(0)
                connection.close()
                activity.finish()
            }
            audio.delete()
        }
    }

    private suspend fun awaitNotificationSession(manager: NotificationManager): MediaSession.Token = withTimeout(5_000) {
        fun token() = manager.activeNotifications.firstNotNullOfOrNull {
            BundleCompat.getParcelable(it.notification.extras, Notification.EXTRA_MEDIA_SESSION, MediaSession.Token::class.java)
        }
        var session = token()
        while (session == null) {
            delay(100)
            session = token()
        }
        session
    }

    private fun silence(): ByteArray {
        val samples = 8000 * 30
        return ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + samples * 2); put("WAVEfmt ".toByteArray())
            putInt(16); putShort(1); putShort(1); putInt(8000); putInt(16000); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(samples * 2)
        }.array()
    }
}
