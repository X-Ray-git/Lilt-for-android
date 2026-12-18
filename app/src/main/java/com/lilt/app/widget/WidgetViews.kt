package com.lilt.app.widget

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.util.SizeF
import android.util.TypedValue.COMPLEX_UNIT_DIP
import android.util.TypedValue.COMPLEX_UNIT_SP
import android.view.View
import android.widget.RemoteViews
import androidx.core.graphics.drawable.toBitmap
import androidx.core.graphics.scale
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.lilt.app.MainActivity
import com.lilt.app.R
import kotlin.math.roundToInt

internal data class WidgetArt(val image: Bitmap, val color: Int)

internal suspend fun loadWidgetArt(context: Context, url: String): WidgetArt? {
    val request = ImageRequest.Builder(context).data(url).size(192).allowHardware(false).build()
    val result = context.imageLoader.execute(request) as? SuccessResult ?: return null
    // Bound binder payload even when Coil returns a larger, cached image.
    val drawable = result.drawable
    val width = drawable.intrinsicWidth.coerceAtLeast(1)
    val height = drawable.intrinsicHeight.coerceAtLeast(1)
    val scale = 192f / maxOf(width, height)
    val image = drawable.toBitmap((width * scale).roundToInt().coerceAtLeast(1),
        (height * scale).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
    val sample = image.scale(12, 12)
    val pixels = IntArray(144)
    sample.getPixels(pixels, 0, 12, 0, 0, 12, 12)
    return WidgetArt(image, coverColor(pixels))
}

internal fun widgetViews(context: Context, state: WidgetState, art: WidgetArt?): RemoteViews {
    val track = state.track
    val open = openApp(context, if (track == null) Intent.ACTION_MAIN else MainActivity.OPEN_PLAYER)
    val previous = WidgetAction.Previous.pending(context)
    val next = WidgetAction.Next.pending(context)
    val toggle = WidgetAction.Toggle.pending(context)
    val heart = when (state.heart) {
        Heart.Login -> openApp(context, MainActivity.OPEN_LOGIN)
        Heart.Like -> WidgetAction.Like.pending(context, track?.id)
        Heart.Unlike -> WidgetAction.Unlike.pending(context, track?.id)
        Heart.Hidden -> null
    }

    fun layout(resource: Int) = RemoteViews(context.packageName, resource).apply {
        setOnClickPendingIntent(R.id.widget_card, open)
        setOnClickPendingIntent(R.id.widget_cover, open)
        setOnClickPendingIntent(R.id.widget_info, open)
        setContentDescription(R.id.widget_cover, context.getString(if (track == null) R.string.widget_empty else R.string.widget_open))
        if (art == null) setImageViewResource(R.id.widget_cover, R.drawable.ic_lilt_artwork)
        else setImageViewBitmap(R.id.widget_cover, art.image)
        setInt(R.id.widget_tint, "setColorFilter", art?.color ?: context.getColor(R.color.lilt_green))
        setTextViewText(R.id.widget_title, track?.title ?: context.getString(R.string.widget_brand))
        setTextViewText(R.id.widget_artist, track?.artist ?: context.getString(R.string.widget_empty))
        setViewVisibility(R.id.widget_controls, if (track != null) View.VISIBLE else View.GONE)
        setViewVisibility(R.id.widget_heart, if (heart != null) View.VISIBLE else View.GONE)
        if (resource == R.layout.widget_small) {
            setViewVisibility(R.id.widget_actions, if (track != null) View.VISIBLE else View.GONE)
        }
        if (resource != R.layout.widget_compact) {
            setViewVisibility(R.id.widget_progress, if (track != null) View.VISIBLE else View.GONE)
            setProgressBar(R.id.widget_progress, 1000, state.progress, false)
        }
        setImageViewResource(R.id.widget_toggle, if (state.showsPause) R.drawable.widget_pause else R.drawable.widget_play)
        setContentDescription(R.id.widget_toggle, context.getString(if (state.showsPause) R.string.widget_pause else R.string.widget_play))
        setOnClickPendingIntent(R.id.widget_previous, previous)
        setOnClickPendingIntent(R.id.widget_toggle, toggle)
        setOnClickPendingIntent(R.id.widget_next, next)
        val liked = state.heart == Heart.Unlike
        setImageViewResource(R.id.widget_heart, if (liked) R.drawable.ic_heart_filled else R.drawable.ic_heart)
        setColor(R.id.widget_heart, "setColorFilter", if (liked) R.color.widget_heart else R.color.widget_ink)
        setContentDescription(R.id.widget_heart, context.getString(when (state.heart) {
            Heart.Login -> R.string.widget_login
            Heart.Unlike -> R.string.widget_unlike
            else -> R.string.widget_like
        }))
        setOnClickPendingIntent(R.id.widget_heart, heart)
    }

    fun RemoteViews.coverSize(dp: Float) {
        setViewLayoutWidth(R.id.widget_cover, dp, COMPLEX_UNIT_DIP)
        setViewLayoutHeight(R.id.widget_cover, dp, COMPLEX_UNIT_DIP)
    }

    // The host chooses by available dp, independently for each widget and orientation.
    fun compact(showInfo: Boolean, buttonWidth: Float) = layout(R.layout.widget_compact).apply {
        setViewVisibility(R.id.widget_info, if (showInfo || track == null) View.VISIBLE else View.GONE)
        setTextViewTextSize(R.id.widget_title, COMPLEX_UNIT_SP, 14f)
        setTextViewTextSize(R.id.widget_artist, COMPLEX_UNIT_SP, 12f)
        setViewLayoutWidth(R.id.widget_controls, buttonWidth * 3, COMPLEX_UNIT_DIP)
        setViewLayoutWidth(R.id.widget_heart, buttonWidth, COMPLEX_UNIT_DIP)
        coverSize(if (showInfo) 40f else 32f)
    }

    fun standard(large: Boolean) = layout(R.layout.widget_player).apply {
        coverSize(if (large) 108f else 84f)
        setTextViewTextSize(R.id.widget_title, COMPLEX_UNIT_SP, if (large) 19f else 17f)
        setTextViewTextSize(R.id.widget_artist, COMPLEX_UNIT_SP, if (large) 14f else 13f)
    }

    return RemoteViews(mapOf(
        SizeF(170f, 48f) to compact(showInfo = false, 29f),
        SizeF(238f, 48f) to compact(showInfo = true, 33f),
        SizeF(288f, 48f) to compact(showInfo = true, 40f),
        SizeF(170f, 108f) to layout(R.layout.widget_small),
        SizeF(260f, 108f) to standard(large = false),
        SizeF(320f, 144f) to standard(large = true),
    ))
}
