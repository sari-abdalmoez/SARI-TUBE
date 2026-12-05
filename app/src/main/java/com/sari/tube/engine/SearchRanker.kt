package com.sari.tube.engine

/**
 * Re-orders YouTube results by how well they fit the query. YouTube's own order is kept as a strong
 * prior, so the list does not jump around; the title match, the year and the episode only move results
 * that clearly fit better, or clearly worse (trailers and reviews when a film or episode was asked for).
 * Nothing is removed.
 */
object SearchRanker {
    private const val POSITION_WEIGHT = 60.0
    private const val TITLE_WEIGHT = 40.0

    fun rerank(items: List<VideoItem>, parsed: QueryParser.Parsed): List<VideoItem> {
        if (items.size < 2) return items
        val target = parsed.target
        val variants = target.titleVariants()
        if (variants.isEmpty()) return items

        val watching = parsed.intent == SearchIntent.EPISODE ||
            parsed.intent == SearchIntent.SERIES ||
            parsed.intent == SearchIntent.MOVIE
        val n = items.size
        val scored = items.mapIndexed { index, item ->
            val text = item.title + " " + item.channel
            val coverage = SearchText.bestMatch(variants, SearchText.TokenIndex(text))?.coverage ?: 0.0
            var score = (n - index).toDouble() / n * POSITION_WEIGHT + coverage * TITLE_WEIGHT

            val season = target.season
            val episode = target.episode
            if (season != null && episode != null) {
                when (WebSearch.episodeRelation(season, episode, item.title)) {
                    1 -> score += 15.0
                    -1 -> score -= 15.0
                }
            }
            val year = target.year
            if (year != null && !target.isEpisode && item.title.contains(year.toString())) score += 5.0
            if (watching && WebSearch.hasNonFeatureWords(target, item.title)) score -= 20.0
            item to score
        }
        // sortedByDescending is stable: equal scores keep YouTube's order.
        return scored.sortedByDescending { it.second }.map { it.first }
    }
}
