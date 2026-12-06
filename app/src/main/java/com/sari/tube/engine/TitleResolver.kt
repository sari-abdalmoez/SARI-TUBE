package com.sari.tube.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Finds other spellings and names of a typed title: the corrected spelling ("Matix Resurrections" gives
 * "The Matrix Resurrections") and, for an Arabic title, the English name. It asks Wikipedia, which is a
 * metadata source: it only gives names, never video. The names become alternative titles for matching and
 * for the search queries. A failure or a slow answer gives an empty list and the search goes on without it.
 */
object TitleResolver {
    /** The whole lookup, one request, must finish inside this time. */
    private const val TIMEOUT_MS = 1_200L
    private const val HTTP_TIMEOUT_MS = 1_000
    private const val MAX_ALTERNATIVES = 2
    private const val CACHE_SIZE = 32

    private val cache = object : LinkedHashMap<String, List<String>>(CACHE_SIZE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<String>>?): Boolean =
            size > CACHE_SIZE
    }

    /** Up to two other names for [title]. Empty when none was found or the lookup failed. */
    suspend fun alternatives(title: String): List<String> {
        val key = SearchText.fold(title).trim()
        if (key.length < 3) return emptyList()
        synchronized(cache) { cache[key] }?.let { return it }

        val found = withTimeoutOrNull(TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                try {
                    lookup(title)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    emptyList()
                }
            }
        }
        // A timeout is not cached: the next search may be faster.
        if (found != null) synchronized(cache) { cache[key] = found }
        return found ?: emptyList()
    }

    private fun lookup(title: String): List<String> {
        val arabic = title.any { it in '\u0600'..'\u06FF' }
        val q = URLEncoder.encode(title, "UTF-8")
        val out = LinkedHashSet<String>()
        val wantedCount = SearchText.contentTokens(title).size

        if (!arabic) {
            val json = JSONObject(
                get(
                    "https://en.wikipedia.org/w/api.php?action=query&list=search&srsearch=$q" +
                        "&srlimit=4&srinfo=suggestion&srprop=&format=json&formatversion=2&utf8=1"
                )
            )
            val query = json.optJSONObject("query") ?: return emptyList()
            // The search engine's own spelling correction.
            clean(query.optJSONObject("searchinfo")?.optString("suggestion").orEmpty())?.let { out += it }
            val results = query.optJSONArray("search")
            if (results != null) {
                for (i in 0 until minOf(results.length(), 3)) {
                    val t = clean(results.optJSONObject(i)?.optString("title").orEmpty()) ?: continue
                    if (closeTo(title, t, wantedCount)) out += t
                }
            }
        } else {
            val json = JSONObject(
                get(
                    "https://ar.wikipedia.org/w/api.php?action=query&generator=search&gsrsearch=$q" +
                        "&gsrlimit=4&prop=langlinks&lllang=en&lllimit=10&format=json&formatversion=2&utf8=1"
                )
            )
            val pages = json.optJSONObject("query")?.optJSONArray("pages") ?: return emptyList()
            val list = (0 until pages.length()).mapNotNull { pages.optJSONObject(it) }
                .sortedBy { it.optInt("index", 99) }
            for (page in list.take(3)) {
                val own = clean(page.optString("title")) ?: continue
                if (!closeTo(title, own, wantedCount)) continue
                out += own
                val links = page.optJSONArray("langlinks") ?: continue
                for (j in 0 until links.length()) {
                    val link = links.optJSONObject(j) ?: continue
                    val en = clean(link.optString("title").ifBlank { link.optString("*") }) ?: continue
                    out += en
                }
            }
        }
        return out.filter { !sameTitle(it, title) }.take(MAX_ALTERNATIVES)
    }

    /** The candidate names the same title: its words match the typed words and it adds no extra word. */
    private fun closeTo(typed: String, candidate: String, typedCount: Int): Boolean {
        val words = SearchText.contentTokens(candidate)
        if (words.isEmpty() || words.size > maxOf(typedCount, 1)) return false
        val m = SearchText.matchTitle(typed, SearchText.TokenIndex(candidate))
        return m.coverage >= 0.75
    }

    private fun sameTitle(a: String, b: String): Boolean =
        SearchText.contentTokens(a) == SearchText.contentTokens(b)

    /** Drops "(film)" and similar endings. Lists, categories and disambiguation pages give null. */
    private fun clean(raw: String): String? {
        val t = raw.replace(Regex("\\s*\\([^)]*\\)\\s*$"), "").trim()
        if (t.isEmpty() || t.length > 80) return null
        val lower = t.lowercase()
        if (lower.startsWith("list of") || lower.contains(":") || lower.contains("disambiguation")) return null
        return t
    }

    private fun get(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = HTTP_TIMEOUT_MS
            conn.readTimeout = HTTP_TIMEOUT_MS
            conn.setRequestProperty("User-Agent", "SARI-Loop/0.8 (title spelling lookup)")
            conn.setRequestProperty("Accept", "application/json")
            if (conn.responseCode !in 200..299) throw IOException("HTTP ${conn.responseCode}")
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }
}
