package com.lilt.app

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.media.browse.MediaBrowser
import android.media.session.MediaController
import android.service.media.MediaBrowserService
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lilt.app.playback.LiltPlaybackService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlaybackBrowserTest {
    @Test fun androidAndVivoDiscoverTheSamePlaybackService() {
        val app = ApplicationProvider.getApplicationContext<LiltApplication>()
        for (action in listOf(MediaBrowserService.SERVICE_INTERFACE, "com.vivo.musicwidgetmix.support.service")) {
            val intent = Intent(action).setPackage(app.packageName)
            val service = app.packageManager.resolveService(intent, PackageManager.MATCH_DEFAULT_ONLY)?.serviceInfo
            assertEquals(action, LiltPlaybackService::class.java.name, service?.name)
            assertTrue(action, service?.exported == true)
        }
    }

    // Exercise Media3 1.8's framework bridge. In-app playback can work even when the root is lost.
    @Test fun frameworkBrowserConnectsAndBrowsesRecentPlayback() = runBlocking<Unit> {
        val app = ApplicationProvider.getApplicationContext<LiltApplication>()
        withContext(Dispatchers.Main) {
            val connected = CompletableDeferred<Unit>()
            val items = CompletableDeferred<List<MediaBrowser.MediaItem>>()
            val connection = object : MediaBrowser.ConnectionCallback() {
                override fun onConnected() { connected.complete(Unit) }
                override fun onConnectionFailed() {
                    connected.completeExceptionally(AssertionError("MediaBrowser connection failed"))
                }
                override fun onConnectionSuspended() {
                    val error = AssertionError("MediaBrowser connection suspended")
                    if (!connected.completeExceptionally(error)) items.completeExceptionally(error)
                }
            }
            val service = ComponentName(app, LiltPlaybackService::class.java)
            val browser = MediaBrowser(app, service, connection, null)
            try {
                withTimeout(10_000) {
                    browser.connect()
                    connected.await()
                    val root = browser.root
                    assertTrue(root.isNotBlank())
                    assertEquals(app.packageName, MediaController(app, browser.sessionToken).packageName)
                    browser.subscribe(root, object : MediaBrowser.SubscriptionCallback() {
                        override fun onChildrenLoaded(parentId: String, children: List<MediaBrowser.MediaItem>) {
                            if (parentId == root) items.complete(children)
                        }
                        override fun onError(parentId: String) {
                            items.completeExceptionally(AssertionError("Cannot browse the library root"))
                        }
                    })
                    val recent = items.await()
                    assertTrue(recent.size <= 1)
                    assertTrue(recent.all { it.isPlayable })
                }
            } finally {
                browser.disconnect()
            }
        }
    }
}
