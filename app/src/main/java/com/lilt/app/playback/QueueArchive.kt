package com.lilt.app.playback

import com.lilt.app.data.ModelJson
import org.json.JSONArray
import org.json.JSONObject

/** Pure persisted state: playback is deliberately never restored as playing. */
internal data class QueueArchive(
    val tracks: List<ResolvedTrack>,
    val index: Int = 0,
    val positionMs: Long = 0,
    val shuffle: Boolean = false,
    val repeatMode: Int = 0,
    val source: String = "",
    /** Full playback order by queue index. Earlier v1 archives only stored the shuffle switch. */
    val shuffleOrder: List<Int> = emptyList(),
) {
    fun normalized(): QueueArchive = copy(
        index = if (tracks.isEmpty()) 0 else index.coerceIn(tracks.indices),
        positionMs = positionMs.coerceAtLeast(0),
        repeatMode = repeatMode.takeIf { it in 0..2 } ?: 0,
        shuffleOrder = shuffleOrder.takeIf { shuffle && it.isPlaybackOrder(tracks.size) }.orEmpty(),
    )
}

internal fun List<Int>.isPlaybackOrder(size: Int): Boolean {
    if (this.size != size) return false
    val seen = BooleanArray(size)
    for (index in this) {
        if (index !in seen.indices || seen[index]) return false
        seen[index] = true
    }
    return true
}

internal object QueueArchiveJson {
    fun encode(archive: QueueArchive): String {
        val value = archive.normalized()
        return JSONObject().put("version", 1)
            .put("tracks", JSONArray(value.tracks.map { track ->
                require(stableAddress(track.url)) { "Only stable playback addresses may be archived" }
                JSONObject().put("id", track.id).put("title", track.title).put("artist", track.artist)
                    .put("album", track.album).put("artwork", track.artwork).put("address", track.url)
                    .apply { track.song?.let { put("song", ModelJson.encodeSong(it)) } }
            }))
            .put("index", value.index).put("positionMs", value.positionMs)
            .put("shuffle", value.shuffle).put("repeatMode", value.repeatMode).put("source", value.source)
            .apply { if (value.shuffleOrder.isNotEmpty()) put("shuffleOrder", JSONArray(value.shuffleOrder)) }
            .toString()
    }

    fun decode(text: String): QueueArchive {
        val json = JSONObject(text)
        require(json.getInt("version") == 1) { "Unsupported queue archive version" }
        val tracks = json.getJSONArray("tracks")
        val order = json.optJSONArray("shuffleOrder")?.takeIf { it.length() == tracks.length() }?.let { indices ->
            List(indices.length()) { indices.opt(it) as? Int ?: -1 }
        }.orEmpty()
        return QueueArchive((0 until tracks.length()).map { index ->
            val track = tracks.getJSONObject(index)
            val address = track.getString("address")
            require(stableAddress(address)) { "Invalid playback address" }
            ResolvedTrack(track.getString("id"), track.getString("title"), track.getString("artist"),
                track.optString("album"), track.optString("artwork"), address,
                track.optJSONObject("song")?.let(ModelJson::decodeSong))
        }, json.optInt("index"), json.optLong("positionMs"), json.optBoolean("shuffle"),
            json.optInt("repeatMode"), json.optString("source"), order).normalized()
    }

    private fun stableAddress(address: String): Boolean =
        address.startsWith("lilt://") || address.startsWith("content://") || address.startsWith("file:/")
}
