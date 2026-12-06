package com.sari.tube.ui.tv

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.sari.tube.engine.LiveChannel
import org.json.JSONArray
import org.json.JSONObject

/**
 * Favorite channels, kept in the app's private storage so they survive closing the app. The list is Compose
 * state: every screen that reads it updates by itself when a heart is pressed. A channel is stored with its
 * name, logo and stream addresses, so it can be played from the favorites screen without loading the playlist.
 */
class LiveFavorites private constructor(context: Context) {
    private val prefs = context.getSharedPreferences("live_tv", Context.MODE_PRIVATE)

    var items by mutableStateOf(load())
        private set

    fun isFavorite(key: String): Boolean = items.any { it.key == key }

    /** Adds the channel, or removes it when it is already a favorite. Saved at once. */
    fun toggle(channel: LiveChannel) {
        items = if (isFavorite(channel.key)) items.filterNot { it.key == channel.key } else items + channel
        save()
    }

    private fun load(): List<LiveChannel> = try {
        val array = JSONArray(prefs.getString(KEY, null) ?: "[]")
        (0 until array.length()).mapNotNull { i ->
            val o = array.optJSONObject(i) ?: return@mapNotNull null
            val u = o.optJSONArray("u") ?: JSONArray()
            val urls = (0 until u.length()).map { u.getString(it) }
            val name = o.optString("n")
            if (name.isBlank() || urls.isEmpty()) null else LiveChannel(name, o.optString("l"), urls)
        }
    } catch (e: Exception) {
        emptyList()
    }

    private fun save() {
        val array = JSONArray()
        for (ch in items) {
            array.put(JSONObject().put("n", ch.name).put("l", ch.logo).put("u", JSONArray(ch.urls)))
        }
        prefs.edit().putString(KEY, array.toString()).apply()
    }

    companion object {
        private const val KEY = "favorites"

        @Volatile
        private var instance: LiveFavorites? = null

        fun of(context: Context): LiveFavorites =
            instance ?: synchronized(this) {
                instance ?: LiveFavorites(context.applicationContext).also { instance = it }
            }
    }
}
