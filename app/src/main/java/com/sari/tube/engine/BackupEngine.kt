package com.sari.tube.engine

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Backup download engine: a Kotlin port of the backup script.
 *
 * - DoodStream addresses use [DoodResolver], which already implements the script's DoodStream logic.
 * - Other pages are scanned for video addresses: progressive files (mp4, webm) and streaming manifests
 *   (m3u8, mpd). When the page has none, its iframes are checked too, up to [MAX_DEPTH] levels and
 *   [MAX_FRAMES] frames per page. The caller uses [MediaKind] to choose the download method.
 */
object BackupEngine {
    private const val UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Mobile Safari/537.36"
    private const val MAX_DEPTH = 2
    private const val MAX_FRAMES = 4
    private const val MAX_PAGE_CHARS = 1_500_000

    private val QUOTED_MEDIA = Regex(
        """["']([^"']+\.(?:mp4|webm|m3u8|mpd)(?:\?[^"']*)?)["']""", RegexOption.IGNORE_CASE
    )
    private val BARE_MEDIA = Regex(
        """https?://[^\s"'<>]+\.(?:mp4|webm|m3u8|mpd)(?:\?[^\s"'<>]*)?""", RegexOption.IGNORE_CASE
    )
    private val IFRAME_SRC = Regex("""<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val MEDIA_END = Regex("""\.(?:mp4|webm|m3u8|mpd)(?:\?|$)""", RegexOption.IGNORE_CASE)
    private val QUALITY_HINTS = listOf("2k", "1080", "720", "master", "playlist")

    /**
     * Download candidates for [input] (a page address, an embed address, or a DoodStream id).
     * Best quality first. Empty when nothing was found. Blocking: call it from a background thread.
     */
    fun candidates(input: String): List<Candidate> {
        val start = UrlParser.firstHttpUrl(input)
            ?: DoodResolver.extractId(input)?.let { "https://dood.to/e/$it" }
            ?: return emptyList()
        val found = LinkedHashMap<String, Candidate>()
        collect(start, depth = 0, found = found)
        return found.values.sortedByDescending { c -> QUALITY_HINTS.any { c.url.lowercase().contains(it) } }
    }

    private fun collect(pageUrl: String, depth: Int, found: MutableMap<String, Candidate>) {
        if (DoodResolver.isDoodUrl(pageUrl)) {
            DoodResolver.resolve(pageUrl)?.let { r ->
                val id = DoodResolver.extractId(pageUrl) ?: "video"
                found.putIfAbsent(r.url, Candidate(r.url, r.headers, "DoodStream", "doodstream_$id.mp4", "video/mp4"))
            }
            return
        }
        if (MEDIA_END.containsMatchIn(pageUrl)) {
            addMedia(pageUrl, referer = pageUrl, found = found)
            return
        }
        if (depth > MAX_DEPTH) return

        val html = fetchText(pageUrl) ?: return
        for (media in findMedia(html, pageUrl)) addMedia(media, referer = pageUrl, found = found)
        if (found.isNotEmpty()) return

        val frames = IFRAME_SRC.findAll(html).map { it.groupValues[1] }.take(MAX_FRAMES).toList()
        for (src in frames) {
            val frame = resolve(pageUrl, src) ?: continue
            collect(frame, depth + 1, found)
            if (found.isNotEmpty()) return
        }
    }

    private fun findMedia(html: String, base: String): List<String> {
        val out = LinkedHashSet<String>()
        for (regex in listOf(BARE_MEDIA, QUOTED_MEDIA)) {
            for (m in regex.findAll(html)) {
                val raw = if (regex === BARE_MEDIA) m.value else m.groupValues[1]
                resolve(base, raw)?.let { out += it }
            }
        }
        return out.toList()
    }

    private fun addMedia(url: String, referer: String, found: MutableMap<String, Candidate>) {
        val name = MediaResolver.sanitize(url.substringBefore('?').substringAfterLast('/'))
            .ifBlank { "video.mp4" }
        val mime = when (MediaKind.of(url)) {
            MediaKind.HLS -> "application/vnd.apple.mpegurl"
            MediaKind.DASH -> "application/dash+xml"
            else -> if (name.endsWith(".webm", ignoreCase = true)) "video/webm" else "video/mp4"
        }
        found.putIfAbsent(url, Candidate(url, mapOf("Referer" to referer, "User-Agent" to UA), "احتياطي", name, mime))
    }

    private fun resolve(base: String, raw: String): String? = try {
        URL(URL(base), raw.trim()).toString().takeIf { it.startsWith("http") }
    } catch (e: Exception) {
        null
    }

    private fun fetchText(url: String): String? {
        val conn = URL(url).openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", UA)
            conn.setRequestProperty("Referer", url)
            if (conn.responseCode !in 200..299) return null
            val sb = StringBuilder()
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { r ->
                val buf = CharArray(8192)
                while (sb.length < MAX_PAGE_CHARS) {
                    val n = r.read(buf)
                    if (n < 0) break
                    sb.append(buf, 0, n)
                }
            }
            sb.toString()
        } catch (e: IOException) {
            null
        } finally {
            conn.disconnect()
        }
    }
}
