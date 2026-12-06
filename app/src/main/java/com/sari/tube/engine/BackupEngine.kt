package com.sari.tube.engine

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.Locale

/**
 * Automatic page-to-media fallback.
 * Called after yt-dlp fails. It scans the original URL, HTML, scripts,
 * video/source tags and nested iframes with bounded network usage.
 */
object BackupEngine {
    // The script's headers: a desktop User-Agent for pages, the short one for the media request.
    private const val PAGE_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"
    private const val STREAM_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
    private const val MAX_REDIRECTS = 6

    private const val MAX_DEPTH = 3
    private const val MAX_FRAMES_PER_PAGE = 8
    private const val MAX_PAGES = 20
    private const val MAX_PAGE_CHARS = 1_500_000

    private val mediaPattern = Regex(
        """(?i)(https?:)?//[^\s"'<>\\]+?\.(?:mp4|m4v|webm|mkv|m3u8|mpd)(?:[?#][^\s"'<>\\]*)?|(?:/|\.{1,2}/)[^\s"'<>\\]+?\.(?:mp4|m4v|webm|mkv|m3u8|mpd)(?:[?#][^\s"'<>\\]*)?"""
    )

    private val iframePattern = Regex(
        """(?is)<iframe\b[^>]*?\bsrc\s*=\s*["']([^"']+)["']"""
    )

    private val sourcePattern = Regex(
        """(?is)<(?:video|source)\b[^>]*?\bsrc\s*=\s*["']([^"']+)["']"""
    )

    private val attributePattern = Regex(
        """(?is)\b(?:data-src|data-video|data-file|data-href|file|contentUrl)\s*=\s*["']([^"']+)["']"""
    )

    private val qualityHints = listOf(
        "2160", "1440", "1080", "720", "480", "master", "playlist"
    )

    private data class Page(
        val html: String,
        val finalUrl: String,
        val headers: Map<String, String>
    )

    fun candidates(input: String): List<Candidate> {
        val start = UrlParser.firstHttpUrl(input)
            ?: DoodResolver.extractId(input)?.let { "https://dood.to/e/$it" }
            ?: return emptyList()

        val found = LinkedHashMap<String, Candidate>()
        val visited = HashSet<String>()
        var pagesVisited = 0

        collect(
            start,
            referer = start,
            depth = 0,
            found = found,
            visited = visited,
            pageCounter = { pagesVisited++ ; pagesVisited }
        )

        return found.values.sortedByDescending { candidate ->
            qualityHints.any { candidate.url.contains(it, ignoreCase = true) }
        }
    }

    private fun collect(
        pageUrl: String,
        referer: String,
        depth: Int,
        found: MutableMap<String, Candidate>,
        visited: MutableSet<String>,
        pageCounter: () -> Int
    ) {
        if (depth > MAX_DEPTH || found.size >= 40) return
        if (!visited.add(pageUrl)) return
        if (pageCounter() > MAX_PAGES) return

        // The script's rule: an address with "dood", "/e/" or "/d/" is a DoodStream embed (mirror domains
        // serve the same id). When DoodStream gives nothing, the page is still scanned like any other.
        if (DoodResolver.looksLikeEmbed(pageUrl)) {
            val dood = runCatching { DoodResolver.resolve(pageUrl) }.getOrNull()
            if (dood != null) {
                val id = DoodResolver.extractId(pageUrl) ?: "video"
                found.putIfAbsent(
                    dood.url,
                    Candidate(dood.url, dood.headers, "DoodStream", "doodstream_$id.mp4", "video/mp4")
                )
                return
            }
        }

        if (isMediaUrl(pageUrl)) {
            addMedia(pageUrl, pageUrl, emptyMap(), found)
            return
        }

        val page = fetchPage(pageUrl, referer) ?: return
        val html = decodePage(page.html)
        val baseUrl = page.finalUrl

        // Extract direct media URLs from HTML, embedded scripts and player data.
        val mediaLinks = LinkedHashSet<String>()

        for (match in mediaPattern.findAll(html)) {
            normalizeLink(match.value)?.let { raw ->
                resolve(baseUrl, raw)?.let { mediaLinks.add(it) }
            }
        }

        for (regex in listOf(sourcePattern, attributePattern)) {
            for (match in regex.findAll(html)) {
                val raw = normalizeLink(match.groupValues[1]) ?: continue
                resolve(baseUrl, raw)?.let { mediaLinks.add(it) }
            }
        }

        for (media in mediaLinks) {
            addMedia(media, baseUrl, page.headers, found)
        }

        // Do not stop after the first candidate. It may be a dead URL.
        // Continue through all bounded iframe candidates.
        val frames = LinkedHashSet<String>()

        for (match in iframePattern.findAll(html)) {
            normalizeLink(match.groupValues[1])?.let { raw ->
                resolve(baseUrl, raw)?.let { frames.add(it) }
            }
            if (frames.size >= MAX_FRAMES_PER_PAGE) break
        }

        for (frame in frames) {
            if (found.size >= 40) break
            // The frame is requested with the page that contains it as Referer, as the script does.
            collect(
                frame,
                baseUrl,
                depth + 1,
                found,
                visited,
                pageCounter
            )
        }
    }

    private fun fetchPage(url: String, referer: String): Page? {
        var current = url
        for (hop in 0..MAX_REDIRECTS) {
            var connection: HttpURLConnection? = null
            try {
                connection = URL(current).openConnection() as HttpURLConnection
                connection.connectTimeout = 10_000
                connection.readTimeout = 15_000
                // Redirects are followed by hand: HttpURLConnection refuses to follow http -> https
                // (and the reverse), while the script's HTTP library follows both.
                connection.instanceFollowRedirects = false
                connection.requestMethod = "GET"
                connection.setRequestProperty("User-Agent", PAGE_UA)
                connection.setRequestProperty("Referer", referer)
                connection.setRequestProperty(
                    "Accept",
                    "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
                )

                val status = connection.responseCode
                if (status in 300..399 && hop < MAX_REDIRECTS) {
                    val location = connection.getHeaderField("Location") ?: return null
                    current = URL(URL(current), location).toString()
                    continue
                }
                if (status !in 200..299) return null

                val contentType = connection.contentType.orEmpty()
                if (contentType.contains("video/", ignoreCase = true) ||
                    contentType.contains("application/octet-stream", ignoreCase = true)
                ) return null

                val output = StringBuilder()
                connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                    val buffer = CharArray(8192)
                    while (output.length < MAX_PAGE_CHARS) {
                        val count = reader.read(buffer)
                        if (count <= 0) break
                        output.append(buffer, 0, count)
                    }
                }

                // The media request carries what the script sends: the User-Agent and the page as Referer.
                val headers = linkedMapOf("User-Agent" to STREAM_UA, "Referer" to current)
                return Page(output.toString(), current, headers)
            } catch (e: Exception) {
                return null
            } finally {
                connection?.disconnect()
            }
        }
        return null
    }

    private fun decodePage(input: String): String {
        return input
            .replace("\\/", "/")
            .replace("\\u0026", "&", ignoreCase = true)
            .replace("\\x2f", "/", ignoreCase = true)
            .replace("&amp;", "&", ignoreCase = true)
            .replace("&#x2f;", "/", ignoreCase = true)
            .replace("&#47;", "/", ignoreCase = true)
            .replace("&quot;", "\"", ignoreCase = true)
            .replace("&#39;", "'", ignoreCase = true)
    }

    private fun normalizeLink(value: String): String? {
        var result = value.trim()
            .trim('"', '\'', ' ', '\n', '\r', '\t')
            .replace("\\/", "/")
            .replace("&amp;", "&", ignoreCase = true)

        if (result.isBlank() || result.startsWith("javascript:", true) ||
            result.startsWith("data:", true) || result.startsWith("blob:", true) ||
            result.startsWith("#")
        ) return null

        // Only an address that is itself percent-encoded ("http%3A%2F%2F...") is decoded. A normal address keeps
        // its escapes, because signed media URLs break when they are changed.
        if (result.startsWith("http%3A", ignoreCase = true) || result.startsWith("https%3A", ignoreCase = true)) {
            result = runCatching {
                URLDecoder.decode(result.replace("+", "%2B"), "UTF-8")
            }.getOrDefault(result)
        }

        return result.takeIf {
            it.startsWith("http://", true) ||
                it.startsWith("https://", true) ||
                it.startsWith("/") ||
                it.startsWith("./") ||
                it.startsWith("../") ||
                isMediaUrl(it)
        }
    }

    private fun resolve(base: String, raw: String): String? {
        return try {
            val resolved = URL(URL(base), raw).toString()
            resolved.takeIf {
                it.startsWith("http://", true) || it.startsWith("https://", true)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun isMediaUrl(url: String): Boolean {
        val path = runCatching { URL(url).path }.getOrDefault(url.substringBefore('?'))
        val ext = path.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext in setOf("mp4", "m4v", "webm", "mkv", "m3u8", "mpd")
    }

    private fun addMedia(
        url: String,
        referer: String,
        inheritedHeaders: Map<String, String>,
        found: MutableMap<String, Candidate>
    ) {
        if (!isMediaUrl(url)) return

        val path = runCatching { URL(url).path }.getOrDefault(url.substringBefore('?'))
        val name = MediaResolver.sanitize(path.substringAfterLast('/'))
            .ifBlank { "video.mp4" }

        val kind = MediaKind.of(url)
        val mime = when (kind) {
            MediaKind.HLS -> "application/vnd.apple.mpegurl"
            MediaKind.DASH -> "application/dash+xml"
            else -> when (name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
                "webm" -> "video/webm"
                "mkv" -> "video/x-matroska"
                else -> "video/mp4"
            }
        }

        val headers = LinkedHashMap<String, String>()
        headers.putAll(inheritedHeaders)
        headers["User-Agent"] = STREAM_UA
        headers["Referer"] = referer

        found.putIfAbsent(
            url,
            Candidate(
                url = url,
                headers = headers,
                label = "احتياطي",
                fileName = name,
                mime = mime
            )
        )
    }
}
