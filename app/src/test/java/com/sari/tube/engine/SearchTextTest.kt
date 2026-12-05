package com.sari.tube.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Plain JVM tests for the fuzzy title matching and the query parser. They need no Android classes. */
class SearchTextTest {
    private fun coverage(title: String, page: String): Double =
        SearchText.matchTitle(title, SearchText.TokenIndex(page)).coverage

    private fun relevant(title: String, page: String): Boolean {
        val m = SearchText.matchTitle(title, SearchText.TokenIndex(page))
        return m.coverage >= SearchText.requiredCoverage(m.wantedCount)
    }

    @Test
    fun typoInTitleStillMatchesFully() {
        assertTrue(coverage("Matix Resurrections", "The Matrix Resurrections (2021) Watch Online") >= SearchText.STRONG_COVERAGE)
        assertTrue(coverage("the matrx", "The Matrix (1999) full movie") >= SearchText.STRONG_COVERAGE)
        assertTrue(coverage("inceptoin", "Inception (2010) watch online") >= SearchText.STRONG_COVERAGE)
    }

    @Test
    fun partialWordsAndWordOrder() {
        assertTrue(coverage("matrix resurrect", "The Matrix Resurrections 2021") >= SearchText.STRONG_COVERAGE)
        assertTrue(coverage("resurrections matrix", "The Matrix Resurrections 2021") >= SearchText.STRONG_COVERAGE)
        assertTrue(coverage("spiderman no way home", "Spider-Man: No Way Home (2021)") >= SearchText.STRONG_COVERAGE)
        assertTrue(coverage("Breaking Bad", "breakingbad s02e04 watch") >= SearchText.STRONG_COVERAGE)
    }

    @Test
    fun arabicAndEnglishNamesMatchBySound() {
        assertTrue(relevant("ماتريكس", "The Matrix Resurrections 2021"))
        assertTrue(relevant("The Matrix", "فيلم ماتريكس 1999 مترجم كامل"))
        assertTrue(relevant("بريكنج باد", "Breaking Bad S02E04"))
        assertEquals(SearchText.phoneticKey("matrix"), SearchText.phoneticKey("ماتريكس"))
        assertEquals(SearchText.phoneticKey("muhammad"), SearchText.phoneticKey("mohamed"))
    }

    @Test
    fun differentTitlesAreNotRelevant() {
        assertTrue(!relevant("Matrix Resurrections", "The Matrix (1999)"))
        assertTrue(!relevant("matrix", "Metrics dashboard for sales"))
        // A different sequel number is a different film.
        assertTrue(!relevant("Toy Story 2", "Toy Story 3 (2010)"))
        assertTrue(relevant("Toy Story 2", "Toy Story 2 (1999) watch online"))
        assertTrue(!relevant("1917", "Movies of 1918"))
    }

    @Test
    fun arabicLetterVariantsAreFolded() {
        assertEquals(SearchText.fold("أحمد"), SearchText.fold("احمد"))
        assertEquals(SearchText.fold("مدرسة"), SearchText.fold("مدرسه"))
        assertEquals("4", SearchText.asciiDigits("٤"))
    }

    @Test
    fun parserReadsSeasonAndEpisode() {
        val a = QueryParser.parseDetailed("breaking bad s2 e4")
        assertEquals(2, a.target.season)
        assertEquals(4, a.target.episode)
        assertEquals("breaking bad", a.target.title)
        assertEquals(SearchIntent.EPISODE, a.intent)
        assertEquals("breaking bad S02E04", a.target.label())

        val b = QueryParser.parseDetailed("مسلسل بريكنج باد الموسم الثاني الحلقة ٤")
        assertEquals(2, b.target.season)
        assertEquals(4, b.target.episode)

        val c = QueryParser.parseDetailed("الحلقة 4 من الموسم 2 مسلسل ذا بير")
        assertEquals(2, c.target.season)
        assertEquals(4, c.target.episode)
    }

    @Test
    fun parserIntentsAndYears() {
        assertEquals(SearchIntent.MOVIE, QueryParser.parseDetailed("dune 2021").intent)
        assertEquals(2021, QueryParser.parseDetailed("dune 2021").target.year)
        assertEquals(SearchIntent.MUSIC, QueryParser.parseDetailed("adele hello lyrics 2015").intent)
        assertEquals(SearchIntent.SERIES, QueryParser.parseDetailed("the bear season 3").intent)
        assertEquals(SearchIntent.GENERAL, QueryParser.parseDetailed("the matrx").intent)
        // A bare number is a title, not a year or an episode.
        val n = QueryParser.parseDetailed("1917")
        assertEquals("1917", n.target.title)
        assertNull(n.target.year)
        // An episode without a season is not enough for an episode search.
        val e = QueryParser.parseDetailed("Naruto episode 12")
        assertNull(e.target.episode)
        assertEquals("Naruto", e.target.title)
    }

    @Test
    fun sameAddressIsOneResult() {
        assertEquals(
            SearchText.canonicalUrl("https://www.example.com/watch/matrix/?utm_source=x#top"),
            SearchText.canonicalUrl("http://example.com/watch/matrix")
        )
        assertTrue(
            SearchText.canonicalUrl("https://youtube.com/watch?v=AbC") !=
                SearchText.canonicalUrl("https://youtube.com/watch?v=abc")
        )
    }
}
