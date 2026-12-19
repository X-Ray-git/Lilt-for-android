package com.lilt.app.playback

import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ShuffleOrder
import kotlin.random.Random

/** Read one pass in Media3's order. Positions always refer to the original playlist. */
internal fun Player.playbackOrder(): List<Int> {
    val timeline = currentTimeline
    val count = timeline.windowCount
    if (!shuffleModeEnabled) return List(count) { it }
    return buildList(count) {
        var index = timeline.getFirstWindowIndex(true)
        while (index in 0 until count && size < count) {
            add(index)
            index = timeline.getNextWindowIndex(index, Player.REPEAT_MODE_OFF, true)
        }
    }.takeIf { it.isPlaybackOrder(count) } ?: List(count) { it }
}

/** Start a fresh shuffle at the selected song so every other song gets a turn. */
internal fun startAtCurrent(order: List<Int>, current: Int): List<Int> {
    val slot = order.indexOf(current)
    return if (slot <= 0) order else order.drop(slot) + order.take(slot)
}

@androidx.annotation.OptIn(UnstableApi::class)
internal fun ExoPlayer.applyShuffleOrder(order: List<Int>) {
    setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(order.toIntArray(), Random.nextLong()))
}

/** Repeat-one affects automatic transitions only. The next button still moves forward. */
internal fun upcomingIndices(order: List<Int>, current: Int, repeatMode: Int): List<Int> {
    val position = order.indexOf(current)
    if (position < 0) return emptyList()
    val remaining = order.drop(position + 1)
    return if (repeatMode == Player.REPEAT_MODE_ALL) remaining + order.take(position) else remaining
}

/** Slot numbers within the linear playback order, usable for both normal and shuffled queues. */
internal data class QueueMove(val from: Int, val to: Int)

internal fun upcomingMove(
    order: List<Int>, current: Int, repeatMode: Int, moving: Int, destination: Int,
): QueueMove? {
    val upcoming = upcomingIndices(order, current, repeatMode)
    val source = upcoming.indexOf(moving)
    if (source < 0 || destination !in upcoming.indices || source == destination) return null
    val from = order.indexOf(moving)
    val target = order.indexOf(upcoming[destination])
    // A drag across the repeat boundary can move down on screen but up in the playlist.
    // Insert after the target for downward drags, accounting for the removed slot.
    val insertion = if (source < destination) target + 1 else target
    return QueueMove(from, if (from < insertion) insertion - 1 else insertion)
}

/** Keep the old relative order while Media3 shifts physical indices for an insertion. */
internal fun insertShuffled(
    order: List<Int>, index: Int, count: Int, after: Int? = null,
): List<Int> {
    val slot = after?.let { order.indexOf(it) }?.takeIf { it >= 0 }?.plus(1) ?: order.size
    val insertion = index.coerceIn(0, order.size)
    val updated = order.mapTo(ArrayList(order.size + count)) { if (it >= insertion) it + count else it }
    updated.addAll(slot, List(count) { insertion + it })
    return updated
}
