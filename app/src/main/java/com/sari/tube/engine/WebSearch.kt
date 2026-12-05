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

/**
 * Web results grouped by how far they can be trusted.
 * - [playable]: a real video was found and the page confirms the requested title (and episode).
 * - [unconfirmed]: a real video was found, but the page does not name the requested episode.
 * - [uncertain]: relevant pages that could not be checked (network, time limit), or pages with a real
 *   video whose title only partly matches the request.
 * - [info]: metadata pages (IMDb, Wikipedia, TMDB and similar) about the title. They describe it and
 *   are never claimed to be playable, because they hold no video of the film or episode itself.
 */
data class WebScan(
    val playable: List<VideoItem>,
    val uncertain: List<VideoItem>,
    val rejected: Int,
    val unconfirmed: List<VideoItem> = emptyList(),
    val info: List<VideoItem> = emptyList()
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

    private const val UNCERTAIN_LIMIT = 6
    private const val UNCONFIRMED_LIMIT = 8
    private const val INFO_LIMIT = 4

    /** Metadata pages checked per phase. They rarely hold a video, so they get few of the check slots. */
    private const val METADATA_CHECK_LIMIT = 2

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

    /**
     * Sites that describe films and series. They are not blocked: a page of such a site is listed as an
     * information page, and it counts as playable only if a real video is verified on it.
     */
    private val METADATA_DOMAINS = listOf(
        "imdb.com", "themoviedb.org", "tmdb.org", "rottentomatoes.com", "wikipedia.org", "wikidata.org",
        "letterboxd.com", "tvmaze.com", "thetvdb.com", "myanimelist.net", "anilist.co", "fandom.com",
        "justwatch.com", "metacritic.com", "trakt.tv", "filmaffinity.com", "elcinema.com", "kitsu.io",
        "anidb.net", "simkl.com", "allmovie.com"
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
     * A candidate page. [coverage] is how much of the requested title the page text contains (0 to 1).
     * [full] means the title is matched completely and the year does not contradict it.
     * [strongEpisode] means the page names the requested episode in its title or address, or in its
     * snippet. [metadata] marks information sites. [score] ranks candidates; higher is better.
     */
    private data class Scored(
        val item: VideoItem,
        val score: Double,
        val coverage: Double,
        val full: Boolean,
        val strongEpisode: Boolean,
        val metadata: Boolean
    )

    private class Ranked(val item: VideoItem, val rank: Double)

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
        val parsed = target ?: QueryParser.parse(query)
        if (parsed.titleVariants().isEmpty()) {
            throw SearchException("اكتب اسم الفيلم أو المسلسل أولاً.")
        }
        // A typed query may hold typos or another script. A metadata lookup gives the proper spelling
        // and the other-language name, which are then matched and searched as alternative titles.
        val wanted = if (target == null) {
            val alternatives = TitleResolver.alternatives(parsed.title)
            if (alternatives.isEmpty()) parsed
            else parsed.copy(altTitles = (parsed.altTitles + alternatives).distinct())
        } else {
            parsed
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
                unconfirmed = scan.unconfirmed + extra.unconfirmed,
                info = (scan.info + extra.info).take(INFO_LIMIT)
            )
        }

        if (scan.playable.isEmpty() && scan.unconfirmed.isEmpty() &&
            scan.uncertain.isEmpty() && scan.info.isEmpty()
        ) {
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

    /**
     * Checks the best candidates in parallel within a time budget, then sorts them by evidence.
     *
     * A page is playable only when a real video was verified on it AND the title is confirmed, by the
     * search hit or by the page's own title. A verified video on a page whose title only partly
     * matches goes to the uncertain section. Metadata pages never count as playable without a
     * verified video; otherwise they go to the information section.
     */
    private suspend fun verify(target: WatchTarget, items: List<Scored>): WebScan {
        if (items.isEmpty()) return WebScan(emptyList(), emptyList(), 0, emptyList(), emptyList())

        val limit = if (target.isEpisode) VERIFY_LIMIT_EPISODE else VERIFY_LIMIT
        val budget = if (target.isEpisode) VERIFY_BUDGET_EPISODE_MS else VERIFY_BUDGET_MS
        val toCheck = items.filter { !it.metadata }.take(limit) +
            items.filter { it.metadata }.take(METADATA_CHECK_LIMIT)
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

        val variants = target.titleVariants()
        val playable = ArrayList<Ranked>()
        val unconfirmed = ArrayList<Ranked>()
        val uncertain = ArrayList<Ranked>()
        val info = ArrayList<Ranked>()
        var rejected = 0

        for (scored in toCheck) {
            val result = results[scored.item.url]
            val own = Ranked(scored.item, scored.score)

            // Unchecked pages (time limit) are listed as uncertain, never as playable.
            if (result == null) {
                when {
                    scored.metadata -> info += own
                    !target.isEpisode || scored.strongEpisode -> uncertain += own
                    else -> rejected++
                }
                continue
            }

            when (result.check) {
                PageCheck.PLAYABLE -> {
                    // The page's own title is evidence too: it can confirm a page the search hit only partly matched.
                    val evidenceCoverage = evidenceCoverage(variants, result.evidence)
                    val titleConfirmed = scored.full || evidenceCoverage >= SearchText.STRONG_COVERAGE
                    val boosted = Ranked(scored.item, scored.score + evidenceCoverage * 20.0 + PLAYBACK_BONUS)
                    if (!target.isEpisode) {
                        if (titleConfirmed) playable += boosted else uncertain += boosted
                    } else when (episodeEvidence(target, result.evidence)) {
                        EpisodeEvidence.STRONG ->
                            if (titleConfirmed) playable += boosted else uncertain += boosted
                        EpisodeEvidence.NONE -> unconfirmed += boosted
                        EpisodeEvidence.CONFLICT -> rejected++
                    }
                }
                PageCheck.NETWORK_ERROR -> when {
                    scored.metadata -> info += own
                    !target.isEpisode || scored.strongEpisode -> uncertain += own
                    else -> rejected++
                }
                PageCheck.NO_VIDEO -> if (scored.metadata) info += own else rejected++
                else -> rejected++
            }
        }

        fun sorted(list: List<Ranked>): List<VideoItem> = list.sortedByDescending { it.rank }.map { it.item }
        return WebScan(
            playable = sorted(playable),
            uncertain = sorted(uncertain).take(UNCERTAIN_LIMIT),
            rejected = rejected,
            unconfirmed = sorted(unconfirmed).take(UNCONFIRMED_LIMIT),
            info = sorted(info).take(INFO_LIMIT)
        )
    }

    /** How much of the requested title the page's own title text contains. */
    private fun evidenceCoverage(variants: List<String>, evidence: String): Double {
        if (evidence.isBlank()) return 0.0
        val page = SearchText.TokenIndex(evidence)
        return SearchText.bestMatch(variants, page)?.coverage ?: 0.0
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
     * typos, other word order and the other script are tolerated: the hit gets a score from the share
     * of the title it contains, and only a clearly different title is dropped. A year that contradicts
     * the request lowers the score and prevents a "playable" result; it does not hide the page. A page
     * without the episode number in its snippet is kept: it is verified later with its own title. Only
     * a page that names a different episode is dropped.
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
        val page = SearchText.TokenIndex(pageText)

        val match = SearchText.bestMatch(target.titleVariants(), page) ?: return null
        if (match.coverage < SearchText.requiredCoverage(match.wantedCount)) return null

        val titleWords = target.titleVariants().flatMap { SearchText.contentTokens(it) }.toHashSet()
        if (SearchText.tokens(headline).any { it in NON_FEATURE_WORDS && it !in titleWords }) return null

        var score = match.coverage * 100.0 + (if (match.ordered) 5.0 else 0.0)

        // Few extra words in the title mean the page is about this title and not a list or a blog post.
        val headlineWords = SearchText.contentTokens(titleText).size
        if (headlineWords > 0) score += minOf(1.0, match.wantedCount.toDouble() / headlineWords) * 8.0

        var yearConflict = false
        val year = target.year
        if (year != null && !target.isEpisode) {
            val titleYears = YEAR_IN_TEXT.findAll(SearchText.asciiDigits(titleText))
                .map { it.value.toInt() }.toList()
            if (titleYears.isNotEmpty()) {
                if (year in titleYears) {
                    score += 8.0
                } else {
                    yearConflict = true
                    score -= 20.0
                }
            }
        }

        var strongEpisode = false
        val season = target.season
        val episode = target.episode
        if (season != null && episode != null) {
            val lowerHeadline = SearchText.asciiDigits(headline).lowercase(Locale.ROOT)
            val lowerAll = SearchText.asciiDigits(pageText).lowercase(Locale.ROOT)
            val right = episodePatterns(season, episode).any { it.containsMatchIn(lowerAll) }
            val otherEpisode = EPISODE_MARKER.findAll(lowerHeadline).any { m ->
                m.groupValues[1].toInt() != season || m.groupValues[2].toInt() != episode
            }
            // The title or address names another episode and not this one: a wrong page.
            if (otherEpisode && !right) return null
            strongEpisode = right
            if (right) score += EPISODE_BONUS
        }

        val metadata = isMetadataHost(host)
        if (metadata) score -= METADATA_PENALTY

        return Scored(
            item = hit.item,
            score = score,
            coverage = match.coverage,
            full = match.coverage >= SearchText.STRONG_COVERAGE && !yearConflict,
            strongEpisode = strongEpisode,
            metadata = metadata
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
        val lower = SearchText.asciiDigits(evidence).lowercase(Locale.ROOT)
        if (episodePatterns(season, episode).any { it.containsMatchIn(lower) }) return EpisodeEvidence.STRONG
        val otherEpisode = EPISODE_MARKER.findAll(lower).any { m ->
            m.groupValues[1].toInt() != season || m.groupValues[2].toInt() != episode
        }
        return if (otherEpisode) EpisodeEvidence.CONFLICT else EpisodeEvidence.NONE
    }

    /** Ways a page can name one episode: S02E04, 2x04, "season 2 episode 4", Spanish, or Arabic. */
    private fun episodePatterns(season: Int, episode: Int): List<Regex> = listOf(
        Regex("\\bs0*$season\\W{0,3}e0*$episode(?!\\d)"),
        Regex("\\b${season}x0*$episode(?!\\d)"),
        Regex("\\bseason\\W{0,3}0*$season\\W{0,8}(?:episode|ep|e)\\W{0,3}0*$episode(?!\\d)"),
        Regex("\\btemporada\\W{0,3}0*$season\\W{0,8}(?:episodio|capitulo|cap|ep)\\W{0,3}0*$episode(?!\\d)"),
        Regex("(?:الموسم|موسم)\\D{0,6}$season\\D{0,12}(?:الحلقة|الحلقه|حلقة|حلقه)\\D{0,6}$episode(?!\\d)"),
        Regex("(?:الحلقة|الحلقه|حلقة|حلقه)\\D{0,6}$episode\\D{0,12}(?:الموسم|موسم)\\D{0,6}$season(?!\\d)")
    )

    private fun isMetadataHost(host: String): Boolean = METADATA_DOMAINS.any { domainMatches(host, it) }

    /**
     * Relation of a text to the requested episode: 1 when it names the episode, -1 when it names another
     * one, 0 when it names none. Used to rank video results from other sources.
     */
    internal fun episodeRelation(season: Int, episode: Int, text: String): Int {
        val lower = SearchText.asciiDigits(text).lowercase(Locale.ROOT)
        if (episodePatterns(season, episode).any { it.containsMatchIn(lower) }) return 1
        val other = EPISODE_MARKER.findAll(lower).any { m ->
            m.groupValues[1].toInt() != season || m.groupValues[2].toInt() != episode
        }
        return if (other) -1 else 0
    }

    /** True when the text has a word such as "trailer" or "review" that the requested title does not use. */
    internal fun hasNonFeatureWords(target: WatchTarget, text: String): Boolean {
        val titleWords = target.titleVariants().flatMap { SearchText.contentTokens(it) }.toHashSet()
        return SearchText.tokens(text).any { it in NON_FEATURE_WORDS && it !in titleWords }
    }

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

    private fun normalizedUrl(url: String): String = SearchText.canonicalUrl(url)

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

private const val EPISODE_BONUS = 15.0
private const val PLAYBACK_BONUS = 10.0
private const val METADATA_PENALTY = 12.0

private val YEAR_IN_TEXT = Regex("(?<![\\p{L}\\p{N}])(?:19|20)\\d{2}(?![\\p{L}\\p{N}])")

/** Season and episode marker such as S02E04 in a title or address. */
private val EPISODE_MARKER = Regex("\\bs(\\d{1,2})\\s*e(\\d{1,3})(?!\\d)")

/** Folded words of a text, letters and digits of any script. */
private fun words(value: String): List<String> = SearchText.tokens(value)

/** Significant words of a title: no stop words, no single letters. Digits such as 1917 are kept. */
private fun contentWords(value: String): List<String> = SearchText.contentTokens(value)

/** Title without punctuation, with single spaces. */
private fun cleanTitle(value: String): String =
    value.replace(Regex("[^\\p{L}\\p{N}']+"), " ").replace(Regex("\\s+"), " ").trim()

/** Title variants used for matching: the main title, then the alternatives that have content words. */
internal fun WatchTarget.titleVariants(): List<String> =
    (listOf(title) + altTitles)
        .map { cleanTitle(it) }
        .filter { contentWords(it).isNotEmpty() }
        .distinct()
        .take(3)

/**
 * Turns a free-text query into a target: season and episode, year, title and intent. English, Spanish
 * and Arabic wordings are read, with Arabic-Indic digits and Arabic ordinals ("الموسم الثاني").
 */
object QueryParser {
    class Parsed(val target: WatchTarget, val intent: SearchIntent)

    private class EpisodePattern(val regex: Regex, val seasonGroup: Int, val episodeGroup: Int)

    private val IC = RegexOption.IGNORE_CASE

    /** Wordings that give both the season and the episode. */
    private val EPISODE_PATTERNS = listOf(
        EpisodePattern(Regex("""\bs\s*(\d{1,2})\s*[-_.]?\s*e\s*(\d{1,3})\b""", IC), 1, 2),
        EpisodePattern(Regex("""\bseason\s*(\d{1,2})\s*[-_.,]?\s*(?:episode|ep)\.?\s*(\d{1,3})\b""", IC), 1, 2),
        EpisodePattern(Regex("""\b(?:episode|ep)\.?\s*(\d{1,3})\s*(?:of\s*|,\s*)?season\s*(\d{1,2})\b""", IC), 2, 1),
        EpisodePattern(Regex("""\btemporada\s*(\d{1,2})\s*(?:episodio|capitulo|cap)\.?\s*(\d{1,3})\b""", IC), 1, 2),
        EpisodePattern(Regex("""(?<![\p{L}\p{N}])(\d{1,2})x(\d{1,3})(?![\p{L}\p{N}])""", IC), 1, 2),
        EpisodePattern(Regex("""(?:الموسم|موسم)\s*(\d{1,2})\s*[-_.,،]?\s*(?:الحلقة|الحلقه|حلقة|حلقه)\s*(\d{1,3})"""), 1, 2),
        EpisodePattern(Regex("""(?:الحلقة|الحلقه|حلقة|حلقه)\s*(\d{1,3})\s*[-_.,،]?\s*(?:من\s*)?(?:الموسم|موسم)\s*(\d{1,2})"""), 2, 1)
    )

    /** A season or an episode alone. It is not enough for an episode search, but it is not part of the title. */
    private val SEASON_ONLY = listOf(
        Regex("""\bseason\s*(\d{1,2})\b""", IC),
        Regex("""\bs(\d{1,2})\b""", IC),
        Regex("""(?:الموسم|موسم)\s*(\d{1,2})""")
    )
    private val EPISODE_ONLY = listOf(
        Regex("""\b(?:episode|ep)\.?\s*(\d{1,3})\b""", IC),
        Regex("""(?:الحلقة|الحلقه|حلقة|حلقه)\s*(\d{1,3})""")
    )

    private val ORDINALS = mapOf(
        "اول" to 1, "اولي" to 1, "ثاني" to 2, "ثانيه" to 2, "ثالث" to 3, "ثالثه" to 3,
        "رابع" to 4, "رابعه" to 4, "خامس" to 5, "خامسه" to 5, "سادس" to 6, "سادسه" to 6,
        "سابع" to 7, "سابعه" to 7, "ثامن" to 8, "ثامنه" to 8, "تاسع" to 9, "تاسعه" to 9,
        "عاشر" to 10, "عاشره" to 10
    )
    private val ORDINAL_AFTER_LABEL = Regex(
        "(الموسم|موسم|الحلقة|الحلقه|حلقة|حلقه)\\s+(ال[\\p{L}]+)"
    )

    private val YEAR = Regex("""(?<![\p{L}\p{N}])(?:19|20)\d{2}(?![\p{L}\p{N}])""")

    // Intent words are folded (see SearchText.fold) and have no Arabic article.
    private val MUSIC_WORDS = setOf(
        "lyrics", "lyric", "song", "songs", "karaoke", "audio", "music", "mp3", "remix",
        "كلمات", "اغنيه", "اغاني", "اغنيات", "كاريوكي", "كليب", "ريمكس", "موسيقي"
    )
    private val SERIES_WORDS = setOf(
        "series", "serie", "tv", "show", "season", "temporada", "episode", "ep", "anime", "drama",
        "مسلسل", "مسلسلات", "موسم", "حلقه", "انمي", "دراما"
    )
    private val MOVIE_WORDS = setOf(
        "movie", "movies", "film", "films", "cinema", "فيلم", "فلم", "افلام", "مترجم", "سينما"
    )

    fun parse(raw: String, altTitles: List<String> = emptyList()): WatchTarget = parseDetailed(raw, altTitles).target

    /** "الموسم الثاني" becomes "الموسم 2", so one set of patterns reads both. */
    private fun numberOrdinals(text: String): String =
        ORDINAL_AFTER_LABEL.replace(text) { m ->
            val n = ORDINALS[SearchText.fold(m.groupValues[2]).removePrefix("ال")]
            if (n == null) m.value else "${m.groupValues[1]} $n"
        }

    fun parseDetailed(raw: String, altTitles: List<String> = emptyList()): Parsed {
        var text = numberOrdinals(SearchText.asciiDigits(raw.trim()))
        var season: Int? = null
        var episode: Int? = null
        for (p in EPISODE_PATTERNS) {
            val m = p.regex.find(text) ?: continue
            season = m.groupValues[p.seasonGroup].toIntOrNull()
            episode = m.groupValues[p.episodeGroup].toIntOrNull()
            text = text.removeRange(m.range)
            break
        }

        var seasonOnly = false
        var episodeOnly = false
        if (season == null || episode == null) {
            season = null
            episode = null
            for (re in SEASON_ONLY) {
                val m = re.find(text) ?: continue
                text = text.removeRange(m.range)
                seasonOnly = true
                break
            }
            for (re in EPISODE_ONLY) {
                val m = re.find(text) ?: continue
                text = text.removeRange(m.range)
                episodeOnly = true
                break
            }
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
        val tokens = SearchText.tokens(raw).toHashSet()
        val intent = when {
            season != null && episode != null -> SearchIntent.EPISODE
            tokens.any { it in MUSIC_WORDS } -> SearchIntent.MUSIC
            seasonOnly || episodeOnly || tokens.any { it in SERIES_WORDS } -> SearchIntent.SERIES
            year != null || tokens.any { it in MOVIE_WORDS } -> SearchIntent.MOVIE
            else -> SearchIntent.GENERAL
        }
        return Parsed(WatchTarget(title, year, season, episode, altTitles), intent)
    }
}
