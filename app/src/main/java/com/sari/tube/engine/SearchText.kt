package com.sari.tube.engine

import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Text helpers for approximate title matching. They use no Android classes, so they also run in
 * plain JVM tests.
 *
 * Matching works on tokens, not on whole strings, so it tolerates:
 * - typos and swapped letters ("matrx", "matirx"),
 * - partial words ("resurrect"),
 * - missing words and a different word order,
 * - articles ("the", "el", Arabic "ال"),
 * - Arabic letter variants and Arabic-Indic digits,
 * - the same name written in Arabic and Latin letters (through a rough sound key).
 */
object SearchText {
    private val TOKEN = Regex("[\\p{L}\\p{N}]+")

    /** Arabic definite article, in folded form. */
    private const val ARTICLE = "ال"

    /** Words that carry no meaning for matching a title. Arabic entries are in folded form, without "ال". */
    val STOP_WORDS: Set<String> = setOf(
        "watch", "online", "full", "movie", "movies", "film", "films",
        "series", "stream", "streaming", "free", "download", "episode",
        "episodes", "season", "seasons", "the", "and", "for", "with", "from",
        "of", "in", "on", "at", "to", "by", "el", "la", "los", "las", "de",
        "del", "y", "le", "les", "und", "der", "die", "das", "a", "an",
        "hd", "hq", "sub", "subs", "subbed", "subtitled", "dubbed",
        "bluray", "webrip", "hdrip", "dvdrip", "1080p", "720p", "480p",
        "مشاهده", "اون", "لاين", "اونلاين", "فيلم", "افلام", "فلم",
        "مسلسل", "مسلسلات", "مترجم", "مترجمه", "مدبلج", "مدبلجه",
        "كامل", "كامله", "حلقه", "حلقات", "جميع", "تحميل", "تنزيل", "مجانا",
        "جوده", "عاليه", "موسم"
    )

    // ---- Normalising -------------------------------------------------------------------------

    /** Arabic-Indic and Persian digits become ASCII digits. Other text is untouched. */
    fun asciiDigits(value: String): String {
        if (value.none { it in '\u0660'..'\u0669' || it in '\u06F0'..'\u06F9' }) return value
        val sb = StringBuilder(value.length)
        for (ch in value) {
            sb.append(
                when (ch) {
                    in '\u0660'..'\u0669' -> '0' + (ch - '\u0660')
                    in '\u06F0'..'\u06F9' -> '0' + (ch - '\u06F0')
                    else -> ch
                }
            )
        }
        return sb.toString()
    }

    /**
     * Lowercase, no accents, no Arabic diacritics or tatweel, one form for the Arabic alef, ya,
     * ta marbuta and waw-hamza variants, ASCII digits.
     */
    fun fold(value: String): String {
        val decomposed = Normalizer.normalize(asciiDigits(value).lowercase(Locale.ROOT), Normalizer.Form.NFD)
        val sb = StringBuilder(decomposed.length)
        for (ch in decomposed) {
            when {
                ch.category == CharCategory.NON_SPACING_MARK -> Unit
                ch == '\u0640' -> Unit
                ch == '\u0623' || ch == '\u0625' || ch == '\u0622' || ch == '\u0671' -> sb.append('\u0627')
                ch == '\u0649' || ch == '\u0626' -> sb.append('\u064A')
                ch == '\u0629' -> sb.append('\u0647')
                ch == '\u0624' -> sb.append('\u0648')
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun stripArticle(token: String): String =
        if (token.length >= 5 && token.startsWith(ARTICLE)) token.substring(2) else token

    /** Folded words and numbers of a text, without the Arabic article. */
    fun tokens(value: String): List<String> =
        TOKEN.findAll(fold(value)).map { stripArticle(it.value) }.toList()

    /** Significant words of a title: no stop words and no single letters. Numbers such as 2 or 1917 stay. */
    fun contentTokens(value: String): List<String> =
        tokens(value)
            .filter { it !in STOP_WORDS && (it.length >= 2 || it[0].isDigit()) }
            .distinct()

    /** Letters and digits only: "Breaking Bad" and "breakingbad" give the same text. */
    fun compactOf(value: String): String = fold(value).filter { it.isLetterOrDigit() }

    /**
     * Address without scheme, "www.", fragment and tracking parameters. The host is lowercase and
     * the path keeps its case, because some sites (YouTube) use case-sensitive ids.
     */
    fun canonicalUrl(url: String): String {
        val noScheme = url.trim().substringBefore('#')
            .removePrefix("https://").removePrefix("http://").removePrefix("HTTPS://").removePrefix("HTTP://")
        val slash = noScheme.indexOf('/')
        val host = (if (slash < 0) noScheme else noScheme.substring(0, slash))
            .lowercase(Locale.ROOT).removePrefix("www.")
        val rest = if (slash < 0) "" else noScheme.substring(slash)
        val q = rest.indexOf('?')
        val path = (if (q < 0) rest else rest.substring(0, q)).trimEnd('/')
        if (q < 0) return host + path
        val kept = rest.substring(q + 1).split('&')
            .filter { it.isNotEmpty() && !it.startsWith("utm_") && !it.startsWith("fbclid") }
            .sorted()
        return if (kept.isEmpty()) host + path else host + path + "?" + kept.joinToString("&")
    }

    // ---- Sound key (cross-script and alternative spellings) ----------------------------------

    private fun isArabicChar(c: Char) = c in '\u0600'..'\u06FF'

    private fun hasArabic(token: String) = token.any { isArabicChar(it) }

    /**
     * A rough consonant skeleton of a word, the same for Arabic and Latin spellings:
     * "matrix" and "ماتريكس" both give "mtrks"; "muhammad" and "mohamed" both give "mhmd".
     * Vowels are dropped, except a leading w or y. The key is only a hint, never proof.
     */
    fun phoneticKey(token: String): String {
        val w = token.lowercase(Locale.ROOT)
        val out = StringBuilder()
        fun put(c: Char) {
            if (out.isEmpty() || out[out.length - 1] != c) out.append(c)
        }
        var i = 0
        while (i < w.length) {
            val c = w[i]
            val next = if (i + 1 < w.length) w[i + 1] else ' '
            val atStart = i == 0
            when {
                c in '0'..'9' -> put(c)
                isArabicChar(c) -> when (c) {
                    '\u0628', '\u067E' -> put('b')
                    '\u062A', '\u062B', '\u0637' -> put('t')
                    '\u062C', '\u063A', '\u06AF' -> put('j')
                    '\u062D', '\u0647' -> put('h')
                    '\u062E', '\u0643', '\u0642' -> put('k')
                    '\u062F', '\u0630', '\u0636' -> put('d')
                    '\u0631' -> put('r')
                    '\u0632', '\u0633', '\u0635', '\u0638' -> put('s')
                    '\u0634', '\u0686' -> put('x')
                    '\u0641', '\u06A4' -> put('f')
                    '\u0644' -> put('l')
                    '\u0645' -> put('m')
                    '\u0646' -> put('n')
                    '\u0648' -> if (atStart) put('w')
                    '\u064A' -> if (atStart) put('y')
                    else -> Unit
                }
                c == 'p' && next == 'h' -> { put('f'); i++ }
                c == 's' && next == 'h' -> { put('x'); i++ }
                c == 'c' && next == 'h' -> { put('x'); i++ }
                c == 'c' && next == 'k' -> { put('k'); i++ }
                c == 'k' && next == 'h' -> { put('k'); i++ }
                c == 't' && next == 'h' -> { put('t'); i++ }
                c == 'd' && next == 'h' -> { put('d'); i++ }
                c == 'g' && next == 'h' -> { put('j'); i++ }
                c == 'c' -> put(if (next == 'e' || next == 'i' || next == 'y') 's' else 'k')
                c == 'x' -> { put('k'); put('s') }
                c == 'q' || c == 'k' -> put('k')
                c == 'g' || c == 'j' -> put('j')
                c == 'p' || c == 'b' -> put('b')
                c == 'v' || c == 'f' -> put('f')
                c == 'z' || c == 's' -> put('s')
                c == 'w' || c == 'y' -> if (atStart) put(c)
                c == 'a' || c == 'e' || c == 'i' || c == 'o' || c == 'u' -> Unit
                c in 'a'..'z' -> put(c)
                else -> Unit
            }
            i++
        }
        return out.toString()
    }

    // ---- Word similarity ---------------------------------------------------------------------

    /** Edit distance where swapping two neighbouring letters counts once. Stops early above [limit]. */
    fun editDistance(a: String, b: String, limit: Int): Int {
        if (a == b) return 0
        if (abs(a.length - b.length) > limit) return limit + 1
        val n = a.length
        val m = b.length
        var prev2 = IntArray(m + 1)
        var prev = IntArray(m + 1) { it }
        for (i in 1..n) {
            val cur = IntArray(m + 1)
            cur[0] = i
            var rowMin = cur[0]
            for (j in 1..m) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                var v = min(min(prev[j] + 1, cur[j - 1] + 1), prev[j - 1] + cost)
                if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) {
                    v = min(v, prev2[j - 2] + 1)
                }
                cur[j] = v
                if (v < rowMin) rowMin = v
            }
            if (rowMin > limit) return limit + 1
            prev2 = prev
            prev = cur
        }
        return prev[m]
    }

    /**
     * How well one requested word is found in one page word: 1.0 for the same word, then partial
     * words, small typos and matching sounds. Numbers must be equal. 0.0 means no match.
     */
    fun wordSimilarity(want: String, wantKey: String, have: String, haveKey: String): Double {
        if (want == have) return 1.0
        if (want[0].isDigit() || have[0].isDigit()) return 0.0
        val len = want.length
        // A partial word ("resurrect" for "resurrections"). A plural "s" is almost the same word.
        if (len >= 4 && have.length > len && have.startsWith(want)) {
            return if (have.length - len <= 1 && have.endsWith("s")) 0.95 else 0.88
        }
        val allowed = when {
            len <= 3 -> 0
            len <= 5 -> 1
            else -> 2
        }
        if (allowed > 0 && abs(have.length - len) <= allowed && len <= 24 && have.length <= 24) {
            val d = editDistance(want, have, allowed)
            if (d == 1) return if (len >= 5) 0.9 else 0.85
            if (d == 2) return 0.75
        }
        if (wantKey.length >= 2 && wantKey == haveKey) {
            // Another script: the same name written in Arabic or Latin letters.
            if (hasArabic(want) != hasArabic(have)) {
                return when {
                    wantKey.length >= 4 -> 0.88
                    wantKey.length == 3 -> 0.82
                    else -> 0.75
                }
            }
            // Same script: only a hint (muhammad / mohamed), and weaker.
            if (wantKey.length >= 4) return 0.72
        }
        if (wantKey.length >= 5 && hasArabic(want) != hasArabic(have) &&
            abs(wantKey.length - haveKey.length) <= 1 && editDistance(wantKey, haveKey, 1) <= 1
        ) {
            return 0.7
        }
        return 0.0
    }

    /** The words of a text prepared once for many comparisons. */
    class TokenIndex(text: String) {
        val tokens: List<String> = SearchText.tokens(text)
        val compact: String = compactOf(text)
        val keys: List<String> by lazy(LazyThreadSafetyMode.NONE) { tokens.map { phoneticKey(it) } }
    }

    /**
     * Result of matching a requested title against a text.
     * [coverage] is 0.0 to 1.0: the share of the title's weight that was found. Long words weigh more
     * than short ones. [ordered] is true when the words appear in the same order as in the title.
     */
    class Match(val coverage: Double, val wantedCount: Int, val ordered: Boolean)

    private fun weightOf(w: String): Double =
        if (w[0].isDigit()) 3.0 else min(max(w.length, 2), 8).toDouble()

    fun matchTitle(title: String, page: TokenIndex): Match {
        val wanted = contentTokens(title)
        if (wanted.isEmpty()) return Match(0.0, 0, true)

        // "breakingbad" in the page matches "Breaking Bad" in the title.
        if (wanted.size >= 2) {
            val compactTitle = compactOf(title)
            if (compactTitle.length >= 6 && page.compact.contains(compactTitle)) {
                return Match(1.0, wanted.size, true)
            }
        }

        var sum = 0.0
        var total = 0.0
        var lastPos = -1
        var ordered = true
        var missedNumber = false
        for (w in wanted) {
            val weight = weightOf(w)
            val key = phoneticKey(w)
            var best = 0.0
            var bestPos = -1
            for (idx in page.tokens.indices) {
                val s = wordSimilarity(w, key, page.tokens[idx], page.keys[idx])
                if (s > best) {
                    best = s
                    bestPos = idx
                    if (best >= 1.0) break
                }
            }
            sum += best * weight
            total += weight
            if (w[0].isDigit() && best == 0.0) missedNumber = true
            if (best >= 0.7) {
                if (bestPos < lastPos) ordered = false
                lastPos = bestPos
            }
        }
        var coverage = if (total > 0.0) sum / total else 0.0
        // "Toy Story 2" is not "Toy Story 3": a number that is missing costs more than a missing word.
        if (missedNumber) coverage *= 0.8
        return Match(coverage, wanted.size, ordered)
    }

    /** Best match of any title variant. */
    fun bestMatch(variants: List<String>, page: TokenIndex): Match? =
        variants.map { matchTitle(it, page) }.maxByOrNull { it.coverage }

    /** Coverage needed before a page counts as relevant at all. Short titles must match almost fully. */
    fun requiredCoverage(wantedCount: Int): Double = when {
        wantedCount <= 1 -> 0.85
        wantedCount == 2 -> 0.70
        else -> 0.62
    }

    /** Coverage from which a title counts as fully matched. */
    const val STRONG_COVERAGE = 0.9
}
