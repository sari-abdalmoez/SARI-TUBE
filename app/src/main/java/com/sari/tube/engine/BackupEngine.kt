package com.sari.tube.engine

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.Locale

/** Bounded page-to-media fallback, with redirects and page cookies forwarded to media hosts. */
object BackupEngine {
    private const val PAGE_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"
    private const val STREAM_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"
    private const val MAX_REDIRECTS = 6
    private const val MAX_DEPTH = 3
    private const val MAX_FRAMES_PER_PAGE = 8
    private const val MAX_PAGES = 20
    private const val MAX_PAGE_CHARS = 1_500_000
    private val mediaPattern = Regex("""(?i)(https?:)?//[^\s"'<>\\]+?\.(?:mp4|m4v|webm|mkv|m3u8|mpd)(?:[?#][^\s"'<>\\]*)?|(?:/|\.{1,2}/)[^\s"'<>\\]+?\.(?:mp4|m4v|webm|mkv|m3u8|mpd)(?:[?#][^\s"'<>\\]*)?""")
    private val iframePattern = Regex("""(?is)<iframe\b[^>]*?\bsrc\s*=\s*["']([^"']+)["']""")
    private val sourcePattern = Regex("""(?is)<(?:video|source)\b[^>]*?\bsrc\s*=\s*["']([^"']+)["']""")
    private val attributePattern = Regex("""(?is)\b(?:data-src|data-video|data-file|data-href|file|contentUrl)\s*=\s*["']([^"']+)["']""")
    private val qualityHints = listOf("2160", "1440", "1080", "720", "480", "master", "playlist")
    private data class Page(val html: String, val finalUrl: String, val headers: Map<String, String>)

    fun candidates(input: String): List<Candidate> {
        val start = UrlParser.firstHttpUrl(input) ?: DoodResolver.extractId(input)?.let { "https://dood.to/e/$it" } ?: return emptyList()
        val found = LinkedHashMap<String, Candidate>()
        val visited = HashSet<String>()
        var pages = 0
        collect(start, start, 0, found, visited) { ++pages }
        return found.values.sortedByDescending { c -> qualityHints.any { c.url.contains(it, true) } }
    }

    private fun collect(pageUrl: String, referer: String, depth: Int, found: MutableMap<String, Candidate>, visited: MutableSet<String>, countPage: () -> Int) {
        if (depth > MAX_DEPTH || found.size >= 40 || !visited.add(pageUrl) || countPage() > MAX_PAGES) return
        if (DoodResolver.looksLikeEmbed(pageUrl)) {
            runCatching { DoodResolver.resolve(pageUrl) }.getOrNull()?.let { stream ->
                val id = DoodResolver.extractId(pageUrl) ?: "video"
                found.putIfAbsent(stream.url, Candidate(stream.url, stream.headers + mapOf("User-Agent" to STREAM_UA), "DoodStream", "doodstream_$id.mp4", "video/mp4"))
                return
            }
        }
        if (isMediaUrl(pageUrl)) { addMedia(pageUrl, referer, emptyMap(), found); return }
        val page = fetchPage(pageUrl, referer) ?: return
        val html = decodePage(page.html)
        val links = LinkedHashSet<String>()
        for (m in mediaPattern.findAll(html)) normalizeLink(m.value)?.let { resolve(page.finalUrl, it)?.let(links::add) }
        for (regex in listOf(sourcePattern, attributePattern)) for (m in regex.findAll(html)) normalizeLink(m.groupValues[1])?.let { resolve(page.finalUrl, it)?.let(links::add) }
        links.forEach { addMedia(it, page.finalUrl, page.headers, found) }
        val frames = LinkedHashSet<String>()
        for (m in iframePattern.findAll(html)) {
            normalizeLink(m.groupValues[1])?.let { resolve(page.finalUrl, it)?.let(frames::add) }
            if (frames.size >= MAX_FRAMES_PER_PAGE) break
        }
        for (frame in frames) { if (found.size >= 40) break; collect(frame, page.finalUrl, depth + 1, found, visited, countPage) }
    }

    private fun fetchPage(url: String, referer: String): Page? {
        var current = url
        for (hop in 0..MAX_REDIRECTS) {
            var connection: HttpURLConnection? = null
            try {
                connection = URL(current).openConnection() as HttpURLConnection
                connection.connectTimeout = 8_000; connection.readTimeout = 12_000
                connection.instanceFollowRedirects = false; connection.requestMethod = "GET"
                connection.setRequestProperty("User-Agent", PAGE_UA)
                connection.setRequestProperty("Referer", referer)
                connection.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                val status = connection.responseCode
                if (status in 300..399 && hop < MAX_REDIRECTS) {
                    val location = connection.getHeaderField("Location") ?: return null
                    current = URL(URL(current), location).toString(); continue
                }
                if (status !in 200..299) return null
                val contentType = connection.contentType.orEmpty()
                if (contentType.contains("video/", true) || contentType.contains("application/octet-stream", true)) return null
                val output = StringBuilder()
                connection.inputStream.bufferedReader(Charsets.UTF_8).use { r ->
                    val buf = CharArray(8192)
                    while (output.length < MAX_PAGE_CHARS) { val n = r.read(buf); if (n <= 0) break; output.append(buf, 0, n) }
                }
                // Preserve short-lived page session cookies: many media CDNs require them on the stream request.
                val cookie = connection.getHeaderFields().entries.firstOrNull { it.key.equals("Set-Cookie", true) }?.value
                    ?.map { it.substringBefore(';') }?.filter { it.isNotBlank() }?.joinToString("; ")
                val headers = linkedMapOf("User-Agent" to STREAM_UA, "Referer" to current)
                if (!cookie.isNullOrBlank()) headers["Cookie"] = cookie
                return Page(output.toString(), current, headers)
            } catch (_: Exception) { return null } finally { connection?.disconnect() }
        }
        return null
    }

    private fun decodePage(s: String) = s.replace("\\/", "/").replace("\\u0026", "&", true).replace("\\x2f", "/", true).replace("&amp;", "&", true).replace("&#x2f;", "/", true).replace("&#47;", "/", true).replace("&quot;", "\"", true).replace("&#39;", "'", true)
    private fun normalizeLink(value: String): String? {
        var result = value.trim().trim('"', '\'', ' ', '\n', '\r', '\t').replace("\\/", "/").replace("&amp;", "&", true)
        if (result.isBlank() || result.startsWith("javascript:", true) || result.startsWith("data:", true) || result.startsWith("blob:", true) || result.startsWith("#")) return null
        if (result.startsWith("http%3A", true) || result.startsWith("https%3A", true)) result = runCatching { URLDecoder.decode(result.replace("+", "%2B"), "UTF-8") }.getOrDefault(result)
        return result.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) || it.startsWith("/") || it.startsWith("./") || it.startsWith("../") || isMediaUrl(it) }
    }
    private fun resolve(base: String, raw: String): String? = runCatching { URL(URL(base), raw).toString().takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) } }.getOrNull()
    private fun isMediaUrl(url: String): Boolean = runCatching { URL(url).path.substringAfterLast('.', "").lowercase(Locale.ROOT) in setOf("mp4", "m4v", "webm", "mkv", "m3u8", "mpd") }.getOrDefault(false)

    private fun addMedia(url: String, referer: String, inherited: Map<String, String>, found: MutableMap<String, Candidate>) {
        if (!isMediaUrl(url)) return
        val path = runCatching { URL(url).path }.getOrDefault(url.substringBefore('?'))
        val name = MediaResolver.sanitize(path.substringAfterLast('/')).ifBlank { "video.mp4" }
        val kind = MediaKind.of(url)
        val mime = when (kind) { MediaKind.HLS -> "application/vnd.apple.mpegurl"; MediaKind.DASH -> "application/dash+xml"; else -> when (name.substringAfterLast('.', "").lowercase(Locale.ROOT)) { "webm" -> "video/webm"; "mkv" -> "video/x-matroska"; else -> "video/mp4" } }
        val headers = LinkedHashMap(inherited)
        headers["User-Agent"] = STREAM_UA; headers.putIfAbsent("Referer", referer)
        found.putIfAbsent(url, Candidate(url, headers, "احتياطي", name, mime))
    }
}
