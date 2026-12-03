package com.sari.tube.engine

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Web results grouped by how far they can be trusted.
 * - [playable]: a real video was found and the page confirms the requested title (and episode).
 * - [unconfirmed]: a real video was found, but the page does not name the requested episode.
 * - [uncertain]: relevant pages that could not be checked because of the network or the time limit.
 */
data class WebScan(
    val playable: List<VideoItem>,
    val uncertain: List<VideoItem>,
    val rejected: Int,
    val unconfirmed: List<VideoItem> = emptyList()
)

/**
 * What the user asked to watch. A film uses [year] when it is known. A series episode uses [season]
 * and [episode]. [altTitles] are other names of the same title, such as the original English name
 * when the metadata is in another language.
 */
data class WatchTarget(
    val title: String,
    val year: Int? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val altTitles: List<String> = emptyList()
) {
    val isEpisode: Boolean get() = season != null && episode != null

    /** Short text shown above the results, for example "Breaking Bad S02E04" or "Dune (2021)". */
    fun label(): String {
        val s = season
        val e = episode
        return when {
            s != null && e != null -> String.format(Locale.US, "%s S%02dE%02d", title, s, e)
            year != null -> "$title ($year)"
            else -> title
        }
    }
}

/** What kind of result the query most likely asks for. */
enum class SearchIntent { EPISODE, SERIES, MOVIE, MUSIC, GENERAL }

/**
 * Multi-engine web discovery. Results are ranked by how well the page matches the requested title,
 * the year and the episode. A page is listed as playable only after its video is verified.
 */
object WebSearch {
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
    private const val MAX_RESULTS = 24
    private const val MAX_QUERIES = 5

    /** Search queries that run at the same time. Each one asks two engines. */
    private const val QUERY_PARALLEL = 3

    /** Pages checked per phase, how many run at once, and the time allowed for the whole phase. */
    private const val VERIFY_LIMIT = 8
    private const val VERIFY_LIMIT_EPISODE = 12
    private const val VERIFY_PARALLEL = 3
    private const val VERIFY_BUDGET_MS = 10_000L
    private const val VERIFY_BUDGET_EPISODE_MS = 16_000L

    private const val UNCERTAIN_LIMIT = 4
    private const val UNCONFIRMED_LIMIT = 8

    // User-provided fallback sources. They are queried only when the normal search has no page with a
    // playable video. Their results still have to match the title and pass the safety filter.
    private val FALLBACK_SITES = listOf(
        "latino.solo-latino.com",
        "flixlat.com",
        "ww20.321moviesfree.com",
        "www3.dramasfree.com",
        "peliculaplay.com",
        "ww1.123flmsfree.com"
    )

    /**
     * Sites that never host the film or episode itself: social networks, search engines, shops and
     * music services. Information sites such as IMDb or Wikipedia are NOT listed here: they are checked
     * like any other page, and they only count as playable when they really contain a video.
     */
    private val NON_PLAYBACK_DOMAINS = listOf(
        "youtube.com", "youtu.be", "youtube-nocookie.com", "instagram.com", "twitter.com", "x.com",
        "threads.net", "tiktok.com", "facebook.com", "fb.com", "pinterest.com", "reddit.com",
        "bing.com", "duckduckgo.com", "yahoo.com", "amazon.com", "ebay.com", "apple.com",
        "github.com", "quora.com", "medium.com", "tumblr.com", "linkedin.com", "spotify.com",
        "soundcloud.com", "google.com", "play.google.com"
    )

    /** Words that mark a trailer, review, clip or commentary. Rejected unless the title itself uses them. */
    private val NON_FEATURE_WORDS = setOf(
        "trailer", "trailers", "tráiler", "tráilers", "teaser", "review", "reviews", "reseña", "resena",
        "clip", "clips", "promo", "reaction", "recap", "lyrics", "soundtrack", "interview",
        "gameplay", "explained", "wiki", "news"
    )

    private val ADULT_HOST_MARKERS = listOf(
        "xhamster", "xvideos", "xnxx", "pornhub", "redtube", "youporn",
        "tube8", "spankbang", "eporner", "chaturbate", "bongacams",
        "stripchat", "onlyfans", "fapello", "xozilla", "motherless"
    )
    private val ADULT_TEXT_MARKERS = listOf(
        "porn", "porno", "xxx", "adult video", "adult videos",
        "sex video", "sex videos", "nude", "nudity", "hentai"
    )

    private data class SearchHit(val item: VideoItem, val context: String)

    /**
     * A candidate page. [full] means every significant title word matched. [strongEpisode] means the
     * page names the requested episode in its title or address, or in its snippet.
     */
    private data class Scored(
        val item: VideoItem,
        val score: Int,
        val full: Boolean,
        val strongEpisode: Boolean
    )

    /** How a checked page relates to the requested episode. */
    private enum class EpisodeEvidence { STRONG, NONE, CONFLICT }

    /**
     * Searches the web and checks the pages.
     * [query] is parsed for season, episode, year and intent when [target] is not given.
     * Throws [SearchException] when nothing playable, unconfirmed or uncertain was found.
     */
    suspend fun searchPlayable(
        query: String,
        site: String? = null,
        target: WatchTarget? = null
    ): WebScan {
        val wanted = target ?: QueryParser.parse(query)
        if (wanted.titleVariants().isEmpty()) {
            throw SearchException("اكتب اسم الفيلم أو المسلسل أولاً.")
        }

        val primary = rankedCandidates(wanted, site, primaryQueries(wanted, site))
        var scan = verify(wanted, primary)

        // The fallback sources are used only when the normal search gives no playable page.
        if (scan.playable.isEmpty() && site == null) {
            val known = primary.map { normalizedUrl(it.item.url) }.toHashSet()
            val fallbackQueries = FALLBACK_SITES.map { "site:$it \"${searchText(wanted)}\"" }
            val fallback = rankedCandidates(wanted, null, fallbackQueries)
                .filter { normalizedUrl(it.item.url) !in known }
            val extra = verify(wanted, fallback)
            scan = WebScan(
                playable = scan.playable + extra.playable,
                uncertain = scan.uncertain + extra.uncertain,
                rejected = scan.rejected + extra.rejected,
                unconfirmed = scan.unconfirmed + extra.unconfirmed
            )
        }

        if (scan.playable.isEmpty() && scan.unconfirmed.isEmpty() && scan.uncertain.isEmpty()) {
            throw SearchException(
                "لم نجد صفحات تحتوي فيديو قابلاً للتشغيل لهذا العنوان. جرّب كتابة الاسم بالإنجليزية أو ابحث لاحقاً."
            )
        }
        return scan
    }

    /** Text for the first title variant, with the season and episode or the year. */
    private fun searchText(target: WatchTarget): String {
        val title = target.titleVariants().firstOrNull() ?: target.title
        val s = target.season
        val e = target.episode
        return when {
            s != null && e != null -> String.format(Locale.US, "%s S%02dE%02d", title, s, e)
            target.year != null -> "$title ${target.year}"
            else -> title
        }
    }

    /**
     * Search phrases for every title variant. Episodes are searched as S02E04 and in Spanish
     * ("temporada 2 episodio 4"), since many sources use that wording.
     */
    private fun primaryQueries(target: WatchTarget, site: String?): List<String> {
        val titles = target.titleVariants().take(2)
        val queries = ArrayList<String>()
        for (title in titles) {
            val s = target.season
            val e = target.episode
            if (s != null && e != null) {
                queries += String.format(Locale.US, "%s S%02dE%02d", title, s, e)
                queries += "$title temporada $s episodio $e"
            } else {
                queries += if (target.year != null) "$title ${target.year}" else title
            }
        }
        val first = titles.firstOrNull() ?: target.title
        queries += if (target.isEpisode) {
            "\"$first\" season ${target.season} episode ${target.episode} watch online"
        } else {
            "\"$first\" watch online"
        }
        return queries
            .map { q ->
                when (site) {
                    "tiktok" -> "site:tiktok.com $q"
                    "facebook" -> "site:facebook.com $q"
                    else -> q
                }
            }
            .distinct()
            .take(MAX_QUERIES)
    }

    /** Checks the best candidates in parallel within a time budget, then sorts them by evidence. */
    private suspend fun verify(target: WatchTarget, items: List<Scored>): WebScan {
        if (items.isEmpty()) return WebScan(emptyList(), emptyList(), 0, emptyList())

        val limit = if (target.isEpisode) VERIFY_LIMIT_EPISODE else VERIFY_LIMIT
        val budget = if (target.isEpisode) VERIFY_BUDGET_EPISODE_MS else VERIFY_BUDGET_MS
        val toCheck = items.take(limit)
        val results = ConcurrentHashMap<String, PageScraper.PageInspection>()
        val gate = Semaphore(VERIFY_PARALLEL)

        withTimeoutOrNull(budget) {
            coroutineScope {
                toCheck.forEach { scored ->
                    launch(Dispatchers.IO) {
                        gate.withPermit {
                            results[scored.item.url] = PageScraper.inspect(scored.item.url)
                        }
                    }
                }
            }
        }

        val playable = ArrayList<VideoItem>()
        val unconfirmed = ArrayList<VideoItem>()
        val uncertain = ArrayList<VideoItem>()
        var rejected = 0

        for (scored in toCheck) {
            val result = results[scored.item.url]
            // Unchecked pages (time limit) are listed only when they matched the title completely.
            if (result == null) {
                if (scored.full && (!target.isEpisode || scored.strongEpisode)) uncertain += scored.item
                continue
            }
            when (result.check) {
                PageCheck.PLAYABLE -> {
                    if (!target.isEpisode) {
                        playable += scored.item
                    } else when (episodeEvidence(target, result.evidence)) {
                        EpisodeEvidence.STRONG -> playable += scored.item
                        EpisodeEvidence.NONE -> unconfirmed += scored.item
                        EpisodeEvidence.CONFLICT -> rejected++
                    }
                }
                PageCheck.NETWORK_ERROR -> {
                    if (scored.full && (!target.isEpisode || scored.strongEpisode)) uncertain += scored.item
                    else rejected++
                }
                else -> rejected++
            }
        }

        return WebScan(
            playable = playable,
            uncertain = uncertain.take(UNCERTAIN_LIMIT),
            rejected = rejected,
            unconfirmed = unconfirmed.take(UNCONFIRMED_LIMIT)
        )
    }

    private suspend fun rankedCandidates(
        target: WatchTarget,
        site: String?,
        queries: List<String>
    ): List<Scored> = ranked(target, site, collect(queries)).take(MAX_RESULTS)

    /** Runs the queries with a small limit on how many run at once. Each query asks DuckDuckGo and Bing. */
    private suspend fun collect(queries: List<String>): List<SearchHit> = coroutineScope {
        val gate = Semaphore(QUERY_PARALLEL)
        queries.map { query ->
            async(Dispatchers.IO) {
                gate.withPermit {
                    coroutineScope {
                        val duck = async(Dispatchers.IO) { searchDuckDuckGo(query) }
                        val bing = async(Dispatchers.IO) { searchBing(query) }
                        duck.await() + bing.await()
                    }
                }
            }
        }.awaitAll().flatten()
    }

    /** Keeps the pages that can be about the requested title, unique, best match first. */
    private fun ranked(target: WatchTarget, site: String?, hits: List<SearchHit>): List<Scored> {
        val seen = HashSet<String>()
        return hits.asSequence()
            .filter { !isAdult(it.item, it.context) }
            .mapNotNull { scoreHit(target, it, site) }
            .sortedByDescending { it.score }
            .filter { seen.add(normalizedUrl(it.item.url)) }
            .toList()
    }

    /**
     * Relevance of one search hit, or null when it is clearly about something else. Missing words,
     * typos and different word order are tolerated. A page without the episode number in its snippet is
     * kept: it is verified later with its own title. Only a page that names a different episode is dropped.
     */
    private fun scoreHit(target: WatchTarget, hit: SearchHit, site: String?): Scored? {
        val uri = Uri.parse(hit.item.url)
        val host = uri.host.orEmpty().lowercase(Locale.ROOT).removePrefix("www.")
        if (isBlockedHost(host, site)) return null

        val path = uri.path.orEmpty()
        val query = uri.query.orEmpty()
        // A home page with no path and no query is not about one title.
        if ((path.isBlank() || path == "/") && query.isBlank()) return null

        val titleText = hit.item.title
        val addressText = (path + " " + query).replace(Regex("[-_+./=&?]+"), " ")
        val headline = "$titleText $addressText"
        val pageText = "$headline ${hit.context}"
        val pageWords = words(pageText)
        val pageSet = pageWords.toHashSet()
        val compactPage = compact(pageText)

        var best = -1
        var bestFull = false
        for (variant in target.titleVariants()) {
            val size = contentWords(variant).size
            val matched = titleMatch(variant, pageWords, pageSet, compactPage)
            if (matched > best) {
                best = matched
                bestFull = matched >= size
            }
        }
        if (best < 0) return null

        val titleWords = target.titleVariants().flatMap { contentWords(it) }.toHashSet()
        if (words(headline).any { it in NON_FEATURE_WORDS && it !in titleWords }) return null

        val year = target.year
        if (year != null && !target.isEpisode) {
            val titleYears = Regex("(?<![\\p{L}\\p{N}])(?:19|20)\\d{2}(?![\\p{L}\\p{N}])")
                .findAll(titleText).map { it.value.toInt() }.toList()
            if (titleYears.isNotEmpty() && year !in titleYears) return null
        }

        var strongEpisode = false
        val season = target.season
        val episode = target.episode
        if (season != null && episode != null) {
            val lowerHeadline = headline.lowercase(Locale.ROOT)
            val lowerAll = pageText.lowercase(Locale.ROOT)
            val right = episodePatterns(season, episode).any { it.containsMatchIn(lowerAll) }
            val otherEpisode = EPISODE_MARKER.findAll(lowerHeadline).any { m ->
                m.groupValues[1].toInt() != season || m.groupValues[2].toInt() != episode
            }
            // The title or address names another episode and not this one: a wrong page.
            if (otherEpisode && !right) return null
            strongEpisode = right
        }

        return Scored(
            item = hit.item,
            score = best + (if (strongEpisode) EPISODE_BONUS else 0),
            full = bestFull,
            strongEpisode = strongEpisode
        )
    }

    /**
     * Compares the episode named on a checked page with the requested episode. The page's own title
     * is the main evidence. A page naming only another episode is a conflict; a page naming nothing is
     * unconfirmed, not wrong.
     */
    private fun episodeEvidence(target: WatchTarget, evidence: String): EpisodeEvidence {
        val season = target.season ?: return EpisodeEvidence.NONE
        val episode = target.episode ?: return EpisodeEvidence.NONE
        val lower = evidence.lowercase(Locale.ROOT)
        if (episodePatterns(season, episode).any { it.containsMatchIn(lower) }) return EpisodeEvidence.STRONG
        val otherEpisode = EPISODE_MARKER.findAll(lower).any { m ->
            m.groupValues[1].toInt() != season || m.groupValues[2].toInt() != episode
        }
        return if (otherEpisode) EpisodeEvidence.CONFLICT else EpisodeEvidence.NONE
    }

    /** Matched title words, or -1 when the title is not matched well enough. */
    private fun titleMatch(
        title: String,
        pageWords: List<String>,
        pageSet: Set<String>,
        compactPage: String
    ): Int {
        val wanted = contentWords(title)
        if (wanted.isEmpty()) return -1
        // "breakingbad" in the page matches "Breaking Bad" in the query.
        val compactTitle = compact(title)
        if (compactTitle.length >= 4 && compactPage.contains(compactTitle)) return wanted.size
        val matched = wanted.count { wordMatches(it, pageWords, pageSet) }
        // Two words must both match; longer titles need about three quarters of their words.
        val needed = if (wanted.size <= 2) wanted.size else (wanted.size * 3 + 3) / 4
        return if (matched >= needed) matched else -1
    }

    /** A title word matches exactly, as a partial word, or with a small number of typos. */
    private fun wordMatches(wanted: String, pageWords: List<String>, pageSet: Set<String>): Boolean {
        if (wanted in pageSet) return true
        val len = wanted.length
        if (len >= 5 && pageWords.any { it.length >= len && it.startsWith(wanted) }) return true
        val allowed = when {
            len <= 3 -> 0
            len <= 6 -> 1
            else -> 2
        }
        if (allowed == 0) return false
        return pageWords.any { w ->
            abs(w.length - len) <= allowed && editDistance(w, wanted, allowed) <= allowed
        }
    }

    /** Levenshtein distance. Stops early once it is above [limit]. */
    private fun editDistance(a: String, b: String, limit: Int): Int {
        if (a == b) return 0
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            var rowMin = cur[0]
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
                if (cur[j] < rowMin) rowMin = cur[j]
            }
            if (rowMin > limit) return limit + 1
            prev = cur
        }
        return prev[b.length]
    }

    /** Ways a page can name one episode: S02E04, 2x04, "season 2 episode 4", Spanish, or Arabic. */
    private fun episodePatterns(season: Int, episode: Int): List<Regex> = listOf(
        Regex("\\bs0*$season\\W{0,3}e0*$episode(?!\\d)"),
        Regex("\\b${season}x0*$episode(?!\\d)"),
        Regex("\\bseason\\W{0,3}0*$season\\W{0,8}(?:episode|ep|e)\\W{0,3}0*$episode(?!\\d)"),
        Regex("\\btemporada\\W{0,3}0*$season\\W{0,8}(?:episodio|capitulo|cap|ep)\\W{0,3}0*$episode(?!\\d)"),
        Regex("الموسم\\D{0,6}$season\\D{0,12}الحلقة\\D{0,6}$episode(?!\\d)")
    )

    private fun isBlockedHost(host: String, site: String?): Boolean {
        if (host.isBlank()) return true
        // The TikTok and Facebook tabs search those sites on purpose.
        if (site == "tiktok" && domainMatches(host, "tiktok.com")) return false
        if (site == "facebook" && (domainMatches(host, "facebook.com") || domainMatches(host, "fb.com"))) {
            return false
        }
        if (NON_PLAYBACK_DOMAINS.any { domainMatches(host, it) }) return true
        // Country versions such as google.es or pinterest.mx.
        return host.startsWith("google.") || host.contains(".google.") || host.startsWith("pinterest.")
    }

    private fun domainMatches(host: String, domain: String): Boolean =
        host == domain || host.endsWith(".$domain")

    private fun normalizedUrl(url: String): String =
        url.substringBefore('#').trimEnd('/').lowercase(Locale.ROOT).replace("://www.", "://")

    private fun isAdult(item: VideoItem, context: String): Boolean {
        val host = runCatching { Uri.parse(item.url).host.orEmpty().lowercase(Locale.ROOT) }
            .getOrDefault("")
        if (ADULT_HOST_MARKERS.any { host.contains(it) }) return true
        val text = item.title + " " + item.channel + " " + item.url + " " + context
        return ADULT_TEXT_MARKERS.any { text.contains(it, ignoreCase = true) }
    }

    private fun searchDuckDuckGo(query: String): List<SearchHit> = runCatching {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val doc = Jsoup.connect("https://html.duckduckgo.com/html/?q=$encoded")
            .userAgent(USER_AGENT)
            .referrer("https://duckduckgo.com/")
            .timeout(9_000)
            .maxBodySize(1024 * 1024)
            .get()

        val out = ArrayList<SearchHit>()
        doc.select("a.result__a, .result__title a").forEach { a ->
            val url = unwrap(a.attr("href").trim())
            val title = a.text().trim()
            val host = Uri.parse(url).host.orEmpty()
            val row = a.closest(".result")
            val snippet = row?.selectFirst(".result__snippet")?.text().orEmpty()
            if (isHttp(url) && host.isNotBlank() &&
                !host.contains("duckduckgo.com") && title.isNotBlank()
            ) {
                out += SearchHit(item(title, host, url), snippet)
            }
        }
        out
    }.getOrDefault(emptyList())

    private fun searchBing(query: String): List<SearchHit> = runCatching {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val body = Jsoup.connect("https://www.bing.com/search?format=rss&q=$encoded")
            .userAgent(USER_AGENT)
            .referrer("https://www.bing.com/")
            .timeout(9_000)
            .maxBodySize(1024 * 1024)
            .ignoreContentType(true)
            .execute()
            .body()

        val out = ArrayList<SearchHit>()
        if (body.contains("<rss", true) || body.contains("<item", true)) {
            val xml = Jsoup.parse(body, "", Parser.xmlParser())
            xml.select("item").forEach { node ->
                val title = node.selectFirst("title")?.text().orEmpty().trim()
                val url = node.selectFirst("link")?.text().orEmpty().trim()
                val host = Uri.parse(url).host.orEmpty()
                val snippet = node.selectFirst("description")?.text().orEmpty()
                if (title.isNotBlank() && isHttp(url) && host.isNotBlank()) {
                    out += SearchHit(item(title, host, url), snippet)
                }
            }
        }

        if (out.isEmpty()) {
            val html = Jsoup.parse(body)
            html.select("li.b_algo h2 a, h2 a").forEach { a ->
                val url = unwrap(a.attr("href").trim())
                val title = a.text().trim()
                val host = Uri.parse(url).host.orEmpty()
                val row = a.closest("li.b_algo")
                val snippet = row?.selectFirst("p")?.text().orEmpty()
                if (title.isNotBlank() && isHttp(url) &&
                    host.isNotBlank() && !host.contains("bing.com")
                ) {
                    out += SearchHit(item(title, host, url), snippet)
                }
            }
        }
        out
    }.getOrDefault(emptyList())

    private fun unwrap(raw: String): String {
        if (raw.isBlank()) return ""
        val absolute = if (raw.startsWith("//")) "https:$raw" else raw
        val parsed = Uri.parse(absolute)
        return (
            parsed.getQueryParameter("uddg")
                ?: parsed.getQueryParameter("url")
                ?: absolute
            ).trim()
    }

    private fun isHttp(url: String): Boolean =
        url.startsWith("https://", true) || url.startsWith("http://", true)

    private fun item(title: String, host: String, url: String) = VideoItem(
        id = "web_" + url.hashCode(),
        title = title,
        channel = host.removePrefix("www."),
        durationSec = 0L,
        thumbnail = null,
        url = url,
        views = null
    )
}

private const val EPISODE_BONUS = 3

/** Season and episode marker such as S02E04 in a title or address. */
private val EPISODE_MARKER = Regex("\\bs(\\d{1,2})\\s*e(\\d{1,3})(?!\\d)")

/** Words that carry no meaning for matching a title. */
private val STOP_WORDS = setOf(
    "watch", "online", "full", "movie", "movies", "film", "films",
    "series", "stream", "streaming", "free", "download", "episode",
    "episodes", "season", "seasons", "the", "and", "for", "with", "from",
    "of", "in", "on", "at", "to", "by", "el", "la", "los", "las", "de",
    "del", "y", "le", "les", "und", "der", "die", "das", "a", "an",
    "مشاهدة", "مشاهده", "اون", "أون", "لاين",
    "فيلم", "افلام", "أفلام", "مسلسل", "مسلسلات", "مترجم", "مدبلج",
    "كامل", "الحلقة", "الحلقات", "جميع", "اونلاين"
)

/** Lowercase words of a text, letters and digits of any script. */
private fun words(value: String): List<String> =
    Regex("[\\p{L}\\p{N}]+").findAll(value.lowercase(Locale.ROOT)).map { it.value }.toList()

/** Significant words of a title: no stop words, no single letters. Digits such as 1917 are kept. */
private fun contentWords(value: String): List<String> =
    words(value).filter { it.length >= 2 && it !in STOP_WORDS }.distinct()

/** Letters and digits only, lowercase: used to compare "Breaking Bad" with "breakingbad". */
private fun compact(value: String): String = value.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

/** Title without punctuation, with single spaces. */
private fun cleanTitle(value: String): String =
    value.replace(Regex("[^\\p{L}\\p{N}']+"), " ").replace(Regex("\\s+"), " ").trim()

/** Title variants used for matching: the main title, then the alternatives that have content words. */
private fun WatchTarget.titleVariants(): List<String> =
    (listOf(title) + altTitles)
        .map { cleanTitle(it) }
        .filter { contentWords(it).isNotEmpty() }
        .distinct()
        .take(3)

/** Turns a free-text query into a target: season and episode, year, title and intent. */
object QueryParser {
    class Parsed(val target: WatchTarget, val intent: SearchIntent)

    private val EPISODE_PATTERNS = listOf(
        Regex("""\bs\s*(\d{1,2})\s*[-_.]?\s*e\s*(\d{1,3})\b""", RegexOption.IGNORE_CASE),
        Regex("""\bseason\s*(\d{1,2})\s*(?:episode|ep)\.?\s*(\d{1,3})\b""", RegexOption.IGNORE_CASE),
        Regex("""\btemporada\s*(\d{1,2})\s*(?:episodio|capitulo|cap)\.?\s*(\d{1,3})\b""", RegexOption.IGNORE_CASE),
        Regex("""(?<![\p{L}\p{N}])(\d{1,2})x(\d{1,3})(?![\p{L}\p{N}])""", RegexOption.IGNORE_CASE),
        Regex("""الموسم\s*(\d{1,2})\s*الحلقة\s*(\d{1,3})""")
    )
    private val YEAR = Regex("""(?<![\p{L}\p{N}])(?:19|20)\d{2}(?![\p{L}\p{N}])""")
    private val MUSIC_WORDS = setOf(
        "lyrics", "lyric", "song", "songs", "karaoke", "official", "music", "audio",
        "كلمات", "أغنية", "اغنية", "كاريوكي"
    )
    private val SERIES_WORDS = setOf("series", "serie", "tv", "show", "season", "temporada", "مسلسل")
    private val MOVIE_WORDS = setOf("movie", "film", "فيلم", "فلم", "مترجم")

    fun parse(raw: String, altTitles: List<String> = emptyList()): WatchTarget = parseDetailed(raw, altTitles).target

    fun parseDetailed(raw: String, altTitles: List<String> = emptyList()): Parsed {
        var text = raw.trim()
        var season: Int? = null
        var episode: Int? = null
        for (re in EPISODE_PATTERNS) {
            val m = re.find(text) ?: continue
            season = m.groupValues[1].toIntOrNull()
            episode = m.groupValues[2].toIntOrNull()
            text = text.removeRange(m.range)
            break
        }

        var year: Int? = null
        val lastYear = YEAR.findAll(text).lastOrNull()
        if (lastYear != null) {
            val rest = text.removeRange(lastYear.range)
            // A year is only a year when the title is still there; "1917" alone stays a title.
            if (cleanTitle(rest).isNotBlank()) {
                year = lastYear.value.toInt()
                text = rest
            }
        }

        val title = cleanTitle(text).ifBlank { cleanTitle(raw) }
        val lowerWords = words(raw)
        val intent = when {
            season != null && episode != null -> SearchIntent.EPISODE
            lowerWords.any { it in MUSIC_WORDS } -> SearchIntent.MUSIC
            lowerWords.any { it in SERIES_WORDS } -> SearchIntent.SERIES
            year != null || lowerWords.any { it in MOVIE_WORDS } -> SearchIntent.MOVIE
            else -> SearchIntent.GENERAL
        }
        return Parsed(WatchTarget(title, year, season, episode, altTitles), intent)
    }
}
