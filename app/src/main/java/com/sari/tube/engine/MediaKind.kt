package com.sari.tube.engine

/**
 * How a media address has to be downloaded.
 * - [FILE]: one progressive file (mp4, webm, mkv...). Downloaded in parts by [SmartDownloader].
 * - [HLS] and [DASH]: a streaming manifest made of many segments. Saving the manifest would give a text file,
 *   so it goes to yt-dlp, which fetches the segments and merges them.
 */
enum class MediaKind {
    FILE, HLS, DASH, UNKNOWN;

    companion object {
        fun of(url: String, mime: String? = null): MediaKind {
            val path = url.substringBefore('?').lowercase()
            val type = mime?.lowercase().orEmpty()
            return when {
                path.endsWith(".m3u8") || type.contains("mpegurl") -> HLS
                path.endsWith(".mpd") || type.contains("dash+xml") -> DASH
                path.endsWith(".mp4") || path.endsWith(".webm") || path.endsWith(".mkv") ||
                    path.endsWith(".m4v") || type.startsWith("video/") -> FILE
                else -> UNKNOWN
            }
        }
    }
}
