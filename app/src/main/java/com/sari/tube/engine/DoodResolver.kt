package com.sari.tube.engine

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.random.Random

data class ResolvedStream(val url: String, val headers: Map<String, String>)

/**
 * DoodStream extraction, ported from the original script:
 * embed page -> pass_md5 path -> base URL -> random suffix, token and expiry appended.
 *
 * Every hop is followed by hand (up to [MAX_REDIRECTS]), so cookies set by a redirecting response are not lost.
 * The requests use the same headers as the script: the stream request carries only the User-Agent and the embed
 * page as Referer. Returns null on any failure or after [BUDGET_MS], so the caller can fall back to another engine.
 */
object DoodResolver {
    private val DOMAINS = listOf("dood.to", "dood.so", "dood.ws", "doodstream.com", "dood.re")
    // The same headers as the backup script that works in Pydroid. A mobile User-Agent and extra cookies are
    // not sent: the script sends none, and the server answers it.
    private const val PAGE_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"
    private const val STREAM_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"

    /** All domains together may not use more time than this, so a blocked network does not hang the download. */
    private const val BUDGET_MS = 25_000L
    private const val CHARS = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
    private const val MAX_REDIRECTS = 5
    private val ID_IN_PATH = Regex("""/(?:d|e)/([A-Za-z0-9]+)""")
    private val ID_ONLY = Regex("""[A-Za-z0-9]{8,15}""")
    private val PASS_MD5 = Regex("""(/pass_md5/[^'"\s]+)""")

    fun isDoodUrl(url: String): Boolean {
        val host = runCatching { URL(url).host.lowercase() }.getOrDefault("")
        return DOMAINS.any { host == it || host.endsWith(".$it") }
    }

    /**
     * The script's rule for any address: it is treated as DoodStream when it contains "dood", "/e/" or "/d/".
     * DoodStream has many mirror domains that serve the same video id, so the id is tried on the known domains.
     */
    fun looksLikeEmbed(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("dood") || lower.contains("/e/") || lower.contains("/d/")
    }

    fun extractId(input: String): String? {
        ID_IN_PATH.find(input)?.let { return it.groupValues[1] }
        val trimmed = input.trim()
        return if (ID_ONLY.matches(trimmed)) trimmed else null
    }

    fun resolve(input: String): ResolvedStream? {
        val id = extractId(input) ?: return null
        val deadline = System.currentTimeMillis() + BUDGET_MS
        for (domain in DOMAINS) {
            if (System.currentTimeMillis() > deadline) break
            val cookies = LinkedHashMap<String, String>()
            try {
                val target = "https://$domain/e/$id"
                val embed = get(target, mapOf("User-Agent" to PAGE_UA, "Referer" to target), cookies)
                if (embed.code != 200) continue
                val path = PASS_MD5.find(embed.body)?.groupValues?.get(1) ?: continue
                val token = path.substringAfterLast('/')
                // The base URL is requested from the host the embed page finally lives on.
                val base = get(
                    URL(URL(embed.finalUrl), path).toString(),
                    mapOf("User-Agent" to PAGE_UA, "Referer" to target),
                    cookies
                ).body.trim()
                if (!base.startsWith("http") || base.any { it.isWhitespace() }) continue

                val random = (1..10).map { CHARS[Random.nextInt(CHARS.length)] }.joinToString("")
                val direct = "$base$random?token=$token&expiry=${System.currentTimeMillis()}"
                // Same headers as the script's download request: User-Agent and the embed page as Referer.
                return ResolvedStream(direct, linkedMapOf("User-Agent" to STREAM_UA, "Referer" to target))
            } catch (e: Exception) {
                // Next domain.
            }
        }
        return null
    }

    private fun cookieHeader(cookies: Map<String, String>): String =
        cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }

    private class Page(val code: Int, val body: String, val finalUrl: String)

    /** Follows redirects by hand. Cookies from every hop are kept; [finalUrl] is where the chain ended. */
    private fun get(url: String, headers: Map<String, String>, cookies: MutableMap<String, String>): Page {
        var current = url
        for (hop in 0..MAX_REDIRECTS) {
            val conn = URL(current).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 8_000
                conn.readTimeout = 10_000
                conn.instanceFollowRedirects = false
                headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
                if (cookies.isNotEmpty()) conn.setRequestProperty("Cookie", cookieHeader(cookies))
                conn.connect()
                conn.headerFields.entries
                    .filter { it.key?.equals("Set-Cookie", ignoreCase = true) == true }
                    .flatMap { it.value ?: emptyList() }
                    .forEach { raw ->
                        val pair = raw.substringBefore(';')
                        val key = pair.substringBefore('=').trim()
                        if (key.isNotEmpty()) cookies[key] = pair.substringAfter('=', "")
                    }
                val code = conn.responseCode
                if (code in 300..399 && hop < MAX_REDIRECTS) {
                    val location = conn.getHeaderField("Location") ?: return Page(code, "", current)
                    current = URL(URL(current), location).toString()
                    continue
                }
                val body = if (code in 200..299) {
                    conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                } else {
                    ""
                }
                return Page(code, body, current)
            } finally {
                conn.disconnect()
            }
        }
        return Page(0, "", current)
    }

    /**
     * Checks the address with a one-byte range request. Rejects HTTP errors and HTML/JSON answers.
     * A network error here is not proof of a bad link, so the link is kept and the player decides.
     */
    private fun looksPlayable(stream: ResolvedStream): Boolean {
        val conn = URL(stream.url).openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.instanceFollowRedirects = true
            stream.headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            conn.setRequestProperty("Range", "bytes=0-1")
            val code = conn.responseCode
            val type = conn.contentType.orEmpty().lowercase()
            val answeredWithFile = code == 200 || code == 206
            answeredWithFile && !type.contains("html") && !type.contains("json") && !type.contains("text/")
        } catch (e: IOException) {
            true
        } finally {
            conn.disconnect()
        }
    }
}
