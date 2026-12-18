package com.lilt.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.concurrent.futures.await
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.lilt.app.LiltApplication
import com.lilt.app.MainActivity
import com.lilt.app.R
import com.lilt.app.playback.LiltPlaybackService
import com.lilt.app.playback.NotificationControls
import com.lilt.app.playback.previousOrRestart
import com.lilt.app.playback.togglePlayback
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

@androidx.annotation.OptIn(UnstableApi::class)
class PlayerWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        // One responsive RemoteViews covers every instance, including resizes and rotation.
        val refresh = (context.applicationContext as LiltApplication).widgets.refresh()
        runAsync { refresh.join() }
    }

    override fun onDisabled(context: Context) {
        (context.applicationContext as LiltApplication).widgets.disable()
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = WidgetAction.entries.firstOrNull { it.action == intent.action }
            ?: return super.onReceive(context, intent)
        val app = context.applicationContext as LiltApplication
        runAsync {
            try {
                dispatch(app, action, intent)
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                Log.w("PlayerWidget", "Could not send playback command", error)
                Toast.makeText(app, R.string.widget_error, Toast.LENGTH_SHORT).show()
                app.widgets.refresh()
            }
        }
    }

    private fun runAsync(block: suspend () -> Unit) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.Main).launch {
            try { withTimeoutOrNull(8_000) { block() } }
            finally { pending.finish() }
        }
    }

    /** Bind just for the tap. Media3 restores the queue and manages foreground playback. */
    private suspend fun dispatch(app: LiltApplication, action: WidgetAction, intent: Intent) {
        val token = SessionToken(app, ComponentName(app, LiltPlaybackService::class.java))
        val future = MediaController.Builder(app, token).buildAsync()
        try {
            val controller = future.await()
            if (controller.mediaItemCount == 0) {
                app.widgets.refresh()
                return
            }
            when (action) {
                WidgetAction.Previous -> controller.previousOrRestart()
                WidgetAction.Toggle -> controller.togglePlayback()
                WidgetAction.Next -> if (controller.hasNextMediaItem()) controller.seekToNextMediaItem()
                WidgetAction.Like, WidgetAction.Unlike -> {
                    val args = Bundle().apply {
                        putString(NotificationControls.EXPECTED_MID, intent.identifier)
                        putBoolean(NotificationControls.TARGET_LIKED, action == WidgetAction.Like)
                    }
                    controller.sendCustomCommand(NotificationControls.LIKE, args).await()
                }
            }
        } finally {
            MediaController.releaseFuture(future)
        }
    }
}

internal enum class WidgetAction {
    Previous, Toggle, Next, Like, Unlike;

    val action get() = "com.lilt.app.widget.$name"

    fun pending(context: Context, mid: String? = null): PendingIntent {
        val intent = Intent(context, PlayerWidgetProvider::class.java)
            .setAction(action).setIdentifier(mid).addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
    }
}

internal fun openApp(context: Context, action: String): PendingIntent {
    val intent = Intent(context, MainActivity::class.java).setAction(action)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
}
