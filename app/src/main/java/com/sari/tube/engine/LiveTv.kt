package com.sari.tube.engine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** One channel with every stream address the playlist lists for it, in playlist order. */
data class LiveChannel(val name: String, val logo: String, val urls: List<String>) {
    val key: String get() = SearchText.compactOf(name).ifEmpty { name }
}

/** Permanent live-channel store plus silent playlist URL refresh. */
object LiveTvSource {
    private const val DISK_NAME = "live_channels_permanent.json"
    private const val ICON_DIR = "live_channel_icons"
    private const val TIMEOUT_MS = 8_000
    private const val MAX_CHARS = 8_000_000
    private const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Mobile Safari/537.36"

    val PLAYLIST_URLS = listOf(
        "https://iptv-org.github.io/iptv/languages/ara.m3u",
        "https://iptv-org.github.io/iptv/languages/eng.m3u",
        "https://iptv-org.github.io/iptv/countries/sa.m3u",
        "https://iptv-org.github.io/iptv/countries/ae.m3u",
        "https://iptv-org.github.io/iptv/countries/eg.m3u",
        "https://iptv-org.github.io/iptv/countries/us.m3u",
        "https://iptv-org.github.io/iptv/countries/gb.m3u",
        "https://iptv-org.github.io/iptv/countries/fr.m3u",
        "https://iptv-org.github.io/iptv/countries/de.m3u"
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val fetchPermit = Semaphore(3)
    @Volatile private var memory: List<LiveChannel>? = null

    suspend fun channels(rootDir: File): List<LiveChannel> = withContext(Dispatchers.IO) {
        memory?.let { return@withContext it }
        val stored = readPermanent(rootDir)
        val popular = popularChannels()
        val merged = mergePermanent(stored, popular)
        memory = merged
        persist(rootDir, merged)
        return@withContext merged
    }

    /** Refreshes only matching channel URLs; it never overwrites names, logos or positions. */
    fun refreshChannelsInBackground(rootDir: File) {
        scope.launch {
            val permanent = readPermanent(rootDir) ?: memory ?: popularChannels()
            val jobs = PLAYLIST_URLS.map { url -> scope.async { runCatching { parse(download(url)) }.getOrDefault(emptyList()) } }
            val fresh = jobs.map { it.await() }.filter { it.isNotEmpty() }
            if (fresh.isEmpty()) return@launch

            val refreshed = permanent.mapIndexed { index, saved ->
                val candidates = fresh.flatten().filter { it.key == saved.key }
                val urls = candidates.flatMap { it.urls }.distinct()
                LiveChannel(saved.name, saved.logo, if (urls.isNotEmpty()) urls else saved.urls)
            }.toMutableList()

            // New playlist channels are appended once, preserving all saved order and position.
            for (channel in merge(fresh)) {
                if (channel.key !in refreshed.map { it.key }) {
                    val localLogo = persistIcon(rootDir, channel)
                    refreshed += channel.copy(logo = localLogo)
                }
            }
            persist(rootDir, refreshed)
            memory = refreshed
        }
    }

    private fun mergePermanent(saved: List<LiveChannel>?, popular: List<LiveChannel>): List<LiveChannel> {
        if (saved == null) return popular
        val map = LinkedHashMap(saved.associateBy { it.key }.mapValues { it.value }.toMap())
        for (ch in popular) if (!map.containsKey(ch.key)) map[ch.key] = ch
        return map.values.toList()
    }

    private fun popularChannels(): List<LiveChannel> = listOf(
        channel("National Geographic", "", emptyList()),
        channel("National Geographic Arabic", "", emptyList()),
        channel("Cartoon Network Arabic", "", emptyList()),
        channel("CN Arabic", "", emptyList()),
        channel("Nickelodeon", "", emptyList()),
        channel("Nick Jr", "", emptyList()),
        channel("Disney Channel", "", emptyList()),
        channel("Disney Junior", "", emptyList()),
        channel("Discovery Channel", "", emptyList()),
        channel("Animal Planet", "", emptyList()),
        channel("BBC Earth", "", emptyList()),
        channel("Cartoon Network", "", emptyList())
    )

    private fun channel(name: String, logo: String, urls: List<String>) = LiveChannel(name, logo, urls)

    fun persist(rootDir: File, list: List<LiveChannel>) {
        try {
            val array = JSONArray()
            list.forEach { ch ->
                val localLogo = if (ch.logo.startsWith("http")) persistIcon(rootDir, ch) else ch.logo
                array.put(JSONObject().put("n", ch.name).put("l", localLogo).put("u", JSONArray(ch.urls)))
            }
            File(rootDir, DISK_NAME).writeText(JSONObject().put("v", 2).put("c", array).toString())
        } catch (_: Exception) {}
    }

    fun readPermanent(rootDir: File): List<LiveChannel>? = try {
        val file = File(rootDir, DISK_NAME)
        if (!file.exists()) null else {
            val root = JSONObject(file.readText())
            val array = root.optJSONArray("c") ?: JSONArray()
            (0 until array.length()).map { i ->
                val c = array.getJSONObject(i)
                val urls = c.optJSONArray("u")?.let { u -> (0 until u.length()).map { u.getString(it) } } ?: emptyList()
                LiveChannel(c.getString("n"), c.optString("l"), urls)
            }
        }
    } catch (_: Exception) { null }

    private fun persistIcon(rootDir: File, channel: LiveChannel): String {
        val logo = channel.logo.trim()
        if (logo.isBlank()) return ""
        val targetDir = File(rootDir, ICON_DIR).apply { mkdirs() }
        val target = File(targetDir, "${channel.key}.jpg")
        if (target.exists()) return target.absolutePath
        return try {
            val conn = URL(logo).openConnection() as HttpURLConnection
            conn.connectTimeout = 5_000
            conn.readTimeout = 5_000
            conn.setRequestProperty("User-Agent", UA)
            val bitmap = conn.inputStream.use { BitmapFactory.decodeStream(it) }
            conn.disconnect()
            if (bitmap == null) logo else {
                FileOutputStream(target).use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
                bitmap.recycle()
                target.absolutePath
            }
        } catch (_: Exception) { logo }
    }

    fun merge(lists: List<List<LiveChannel>>): List<LiveChannel> {
        val names = LinkedHashMap<String, String>()
        val logos = HashMap<String, String>()
        val urls = LinkedHashMap<String, LinkedHashSet<String>>()
        for (list in lists) for (ch in list) {
            names.putIfAbsent(ch.key, ch.name)
            if (ch.logo.isNotBlank()) logos.putIfAbsent(ch.key, ch.logo)
            urls.getOrPut(ch.key) { LinkedHashSet() }.addAll(ch.urls)
        }
        return names.map { (key, name) -> LiveChannel(name, logos[key].orEmpty(), urls[key]?.toList().orEmpty()) }
    }

    fun parse(text: String): List<LiveChannel> {
        val names = LinkedHashMap<String, String>()
        val logos = HashMap<String, String>()
        val urls = LinkedHashMap<String, LinkedHashSet<String>>()
        var pendingName: String? = null
        var pendingLogo = ""
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("#EXTINF")) {
                pendingName = line.substringAfterLast(',').trim().ifEmpty { null }
                pendingLogo = Regex("""tvg-logo="([^"]*)"""").find(line)?.groupValues?.get(1).orEmpty()
            } else if (line.startsWith("http://") || line.startsWith("https://")) {
                val name = pendingName
                if (name != null) {
                    val key = SearchText.compactOf(name).ifEmpty { name }
                    names.putIfAbsent(key, name)
                    if (pendingLogo.isNotBlank()) logos.putIfAbsent(key, pendingLogo)
                    urls.getOrPut(key) { LinkedHashSet() } += line
                }
                pendingName = null
                pendingLogo = ""
            }
        }
        return names.map { (key, name) -> LiveChannel(name, logos[key].orEmpty(), urls[key]?.toList().orEmpty()) }
    }

    fun alternatives(channel: LiveChannel, playlist: List<LiveChannel>): List<String> {
        val same = playlist.filter { it.key == channel.key }
        return (if (same.isNotEmpty()) same else playlist.filter { sameWords(channel.name, it.name) }).flatMap { it.urls }
    }

    private fun sameWords(a: String, b: String): Boolean {
        val wanted = SearchText.contentTokens(a)
        if (wanted.isEmpty() || SearchText.contentTokens(b).size != wanted.size) return false
        return SearchText.matchTitle(a, SearchText.TokenIndex(b)).coverage >= 0.9
    }

    private fun download(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.setRequestProperty("User-Agent", UA)
            if (conn.responseCode !in 200..299) throw IOException("HTTP ${conn.responseCode}")
            val sb = StringBuilder()
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { r ->
                val buf = CharArray(8192)
                while (true) {
                    val n = r.read(buf)
                    if (n < 0) break
                    sb.append(buf, 0, n)
                    if (sb.length > MAX_CHARS) throw IOException("الملف أكبر من الحد المسموح")
                }
            }
            return sb.toString()
        } finally { conn.disconnect() }
    }
}

class LiveStreamSession(channel: LiveChannel) {
    private val pending = ArrayDeque(channel.urls.distinct())
    private val tried = HashSet<String>()
    private var refreshes = 0
    fun next(): String? { while (pending.isNotEmpty()) { val url = pending.removeFirst(); if (tried.add(url)) return url }; return null }
    fun offer(urls: List<String>) { for (u in urls) if (u !in tried) pending.addLast(u) }
    fun canRefresh(): Boolean = refreshes < MAX_REFRESHES
    fun markRefreshed() { refreshes++ }
    companion object { const val MAX_REFRESHES = 2 }
}
