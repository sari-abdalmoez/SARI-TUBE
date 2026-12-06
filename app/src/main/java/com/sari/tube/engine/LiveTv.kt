package com.sari.tube.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** One channel with every stream address the playlist lists for it, in playlist order. */
data class LiveChannel(val name: String, val logo: String, val urls: List<String>) {
    val key: String get() = SearchText.compactOf(name).ifEmpty { name }
}

/**
 * Arabic channel list from the public IPTV playlist. The list is cached for 30 minutes, and an old list
 * is kept when a refresh fails.
 */
object LiveTvSource {
    /**
     * Public playlists merged into one list: the Arabic language list and the country lists of the Arab
     * world. A list that fails to load is skipped; the others still count.
     */
    val PLAYLIST_URLS: List<String> = listOf(
        "https://iptv-org.github.io/iptv/languages/ara.m3u",
        "https://iptv-org.github.io/iptv/countries/sa.m3u",
        "https://iptv-org.github.io/iptv/countries/ae.m3u",
        "https://iptv-org.github.io/iptv/countries/eg.m3u",
        "https://iptv-org.github.io/iptv/countries/ma.m3u",
        "https://iptv-org.github.io/iptv/countries/dz.m3u",
        "https://iptv-org.github.io/iptv/countries/tn.m3u",
        "https://iptv-org.github.io/iptv/countries/iq.m3u",
        "https://iptv-org.github.io/iptv/countries/jo.m3u",
        "https://iptv-org.github.io/iptv/countries/lb.m3u",
        "https://iptv-org.github.io/iptv/countries/sy.m3u",
        "https://iptv-org.github.io/iptv/countries/ps.m3u",
        "https://iptv-org.github.io/iptv/countries/ye.m3u",
        "https://iptv-org.github.io/iptv/countries/kw.m3u",
        "https://iptv-org.github.io/iptv/countries/qa.m3u",
        "https://iptv-org.github.io/iptv/countries/bh.m3u",
        "https://iptv-org.github.io/iptv/countries/om.m3u",
        "https://iptv-org.github.io/iptv/countries/ly.m3u",
        "https://iptv-org.github.io/iptv/countries/sd.m3u"
    )

    /** Playlists are downloaded three at a time, so a low-end phone is not flooded with connections. */
    private val FETCH_PERMITS = Semaphore(3)

    /** Downloads started here are not tied to the screen that asked, so slow ones can finish in the background. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private const val CACHE_MS = 30 * 60 * 1000L
    private const val TIMEOUT_MS = 8_000
    private const val DISK_NAME = "live_channels.json"
    private const val DISK_FRESH_MS = 6 * 60 * 60 * 1000L
    private const val MIN_REFRESH_GAP_MS = 2 * 60 * 1000L
    /** The first playlists are awaited at most this long, and only [GRACE_MS] once one of them has arrived. */
    private const val FIRST_WAIT_MS = 9_000L
    private const val GRACE_MS = 3_500L
    private const val MAX_CHARS = 8_000_000
    private const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Mobile Safari/537.36"

    @Volatile private var cache: List<LiveChannel>? = null
    @Volatile private var cachedAt = 0L

    /**
     * The merged channel list. Order of sources: memory, then the file in [cacheDir] (kept six hours, so opening
     * the TV screen is instant), then the network. On the network the first lists are awaited for a short time
     * only; slower playlists finish in the background and refresh the cache for the next opening.
     * [forceRefresh] asks for a newer list, but never more often than every two minutes.
     */
    suspend fun channels(cacheDir: File? = null, forceRefresh: Boolean = false): List<LiveChannel> =
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val memory = cache
            val maxAge = if (forceRefresh) MIN_REFRESH_GAP_MS else CACHE_MS
            if (memory != null && now - cachedAt < maxAge) return@withContext memory

            var stale = memory
            if (!forceRefresh && memory == null && cacheDir != null) {
                val disk = readDisk(cacheDir)
                if (disk != null) {
                    stale = disk.first
                    if (now - disk.second < DISK_FRESH_MS) {
                        cache = disk.first
                        cachedAt = disk.second
                        return@withContext disk.first
                    }
                }
            }

            val jobs = PLAYLIST_URLS.map { url ->
                scope.async {
                    FETCH_PERMITS.withPermit {
                        try {
                            parse(download(url))
                        } catch (e: IOException) {
                            emptyList()
                        }
                    }
                }
            }
            val collected = ArrayList<List<LiveChannel>>()
            val pending = jobs.toMutableList()
            while (pending.isNotEmpty()) {
                val elapsed = System.currentTimeMillis() - now
                if (elapsed >= FIRST_WAIT_MS) break
                if (elapsed >= GRACE_MS && collected.any { it.isNotEmpty() }) break
                val done = pending.filter { it.isCompleted }
                for (job in done) {
                    collected += job.await()
                    pending.remove(job)
                }
                if (pending.isNotEmpty()) delay(100)
            }

            val first = collected.filter { it.isNotEmpty() }
            if (first.isEmpty()) {
                stale?.let { return@withContext it }
                throw IOException("تعذّر تحميل قوائم القنوات")
            }
            val merged = merge(first)
            cache = merged
            cachedAt = System.currentTimeMillis()
            writeDisk(cacheDir, merged)

            // Slower playlists are added when they arrive. They are used the next time the screen opens.
            if (pending.isNotEmpty()) {
                val rest = pending.toList()
                scope.launch {
                    val more = rest.map { it.await() }.filter { it.isNotEmpty() }
                    if (more.isNotEmpty()) {
                        val all = merge(first + more)
                        cache = all
                        cachedAt = System.currentTimeMillis()
                        writeDisk(cacheDir, all)
                    }
                }
            }
            merged
        }

    private fun readDisk(dir: File): Pair<List<LiveChannel>, Long>? = try {
        val file = File(dir, DISK_NAME)
        if (!file.exists()) {
            null
        } else {
            val root = JSONObject(file.readText())
            val array = root.getJSONArray("c")
            val list = ArrayList<LiveChannel>(array.length())
            for (i in 0 until array.length()) {
                val c = array.getJSONObject(i)
                val u = c.getJSONArray("u")
                list += LiveChannel(c.getString("n"), c.optString("l"), (0 until u.length()).map { u.getString(it) })
            }
            list to root.getLong("t")
        }
    } catch (e: Exception) {
        null
    }

    private fun writeDisk(dir: File?, list: List<LiveChannel>) {
        if (dir == null) return
        try {
            val array = JSONArray()
            for (ch in list) {
                array.put(
                    JSONObject()
                        .put("n", ch.name)
                        .put("l", ch.logo)
                        .put("u", JSONArray(ch.urls))
                )
            }
            File(dir, DISK_NAME).writeText(JSONObject().put("t", System.currentTimeMillis()).put("c", array).toString())
        } catch (e: Exception) {
            // The cache is only an optimization.
        }
    }

    /** Joins several parsed playlists. A channel with the same key in two lists keeps every address once. */
    fun merge(lists: List<List<LiveChannel>>): List<LiveChannel> {
        val names = LinkedHashMap<String, String>()
        val logos = HashMap<String, String>()
        val urls = LinkedHashMap<String, LinkedHashSet<String>>()
        for (list in lists) {
            for (ch in list) {
                names.putIfAbsent(ch.key, ch.name)
                if (ch.logo.isNotBlank()) logos.putIfAbsent(ch.key, ch.logo)
                urls.getOrPut(ch.key) { LinkedHashSet() }.addAll(ch.urls)
            }
        }
        return names.map { (key, name) ->
            LiveChannel(name, logos[key].orEmpty(), urls[key]?.toList().orEmpty())
        }
    }

    /** Groups playlist entries by channel name. Entries with the same name become one channel with several addresses. */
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
        return names.map { (key, name) ->
            LiveChannel(name, logos[key].orEmpty(), urls[key]?.toList().orEmpty())
        }
    }

    /**
     * Stream addresses for [channel] from a fresh playlist: entries with the same name first. When the name
     * is missing, entries whose name has the same words (different spelling or order) are used.
     */
    fun alternatives(channel: LiveChannel, playlist: List<LiveChannel>): List<String> {
        val same = playlist.filter { it.key == channel.key }
        val pool = if (same.isNotEmpty()) same else playlist.filter { sameWords(channel.name, it.name) }
        return pool.flatMap { it.urls }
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
        } finally {
            conn.disconnect()
        }
    }
}

/**
 * Stream addresses of one channel in the order they are tried. An address is tried once. A refresh of the
 * playlist may add more addresses, at most [MAX_REFRESHES] times, so the search always ends.
 */
class LiveStreamSession(channel: LiveChannel) {
    private val pending = ArrayDeque(channel.urls.distinct())
    private val tried = HashSet<String>()
    private var refreshes = 0

    /** The next address not tried yet, or null when none is left. */
    fun next(): String? {
        while (pending.isNotEmpty()) {
            val url = pending.removeFirst()
            if (tried.add(url)) return url
        }
        return null
    }

    fun offer(urls: List<String>) {
        for (u in urls) if (u !in tried) pending.addLast(u)
    }

    fun canRefresh(): Boolean = refreshes < MAX_REFRESHES

    fun markRefreshed() {
        refreshes++
    }

    companion object {
        const val MAX_REFRESHES = 2
    }
}
