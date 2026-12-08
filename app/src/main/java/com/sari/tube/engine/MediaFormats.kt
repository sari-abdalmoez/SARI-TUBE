package com.sari.tube.engine

import java.util.concurrent.ConcurrentHashMap
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/** One choice the user can download: a video height or an audio file. */
data class MediaOption(val id: String, val label: String, val isAudio: Boolean, val sizeBytes: Long?, val selector: String)

/** Lightweight yt-dlp metadata extraction, with a short-lived option cache to avoid repeat extraction. */
object MediaFormats {
    private val counter = AtomicLong(0)
    private const val TTL_MS = 10 * 60_000L
    private data class Cached(val at: Long, val options: List<MediaOption>)
    private val cache = object : LinkedHashMap<String, Cached>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Cached>?): Boolean = size > 40
    }
    private val infoCache = ConcurrentHashMap<String, LinkInfo>()
    private val VIDEO_TIERS = listOf(360, 480, 720, 1080)

    private data class Fmt(val formatId: String, val ext: String, val height: Int, val size: Long?, val hasVideo: Boolean, val hasAudio: Boolean, val abr: Double)

    suspend fun fetch(url: String): List<MediaOption> = withContext(Dispatchers.IO) {
        synchronized(cache) { cache[url] }?.takeIf { System.currentTimeMillis() - it.at < TTL_MS }?.let { return@withContext it.options }
        if (!YtDlpEngine.awaitReady()) throw SearchException("محرك yt-dlp لم يجهز بعد، حاول لاحقاً")
        val processId = "fmt-${counter.incrementAndGet()}"
        val request = YoutubeDLRequest(url).apply {
            addOption("--dump-json")
            addOption("--no-playlist")
            addOption("--no-warnings")
            addOption("--skip-download")
            addOption("--no-check-formats")
            addOption("--no-write-thumbnail")
        }
        val out = try {
            YtDlpLock.shared { YoutubeDL.getInstance().execute(request, processId).out }
        } catch (e: Exception) {
            throw SearchException(friendlyFormatError(e.message))
        }
        infoOf(out)?.let { infoCache[url] = it }
        val options = parse(out)
        synchronized(cache) { cache[url] = Cached(System.currentTimeMillis(), options) }
        options
    }

    fun info(url: String): LinkInfo? = infoCache[url]

    private fun infoOf(out: String): LinkInfo? = runCatching {
        val line = out.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("{") } ?: return null
        val o = JSONObject(line)
        val title = o.s("title").ifBlank { return null }
        LinkInfo(title, o.s("thumbnail").takeIf { it.isNotBlank() })
    }.getOrNull()

    fun parse(out: String): List<MediaOption> {
        val line = out.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("{") } ?: return fallback()
        val formats: JSONArray = JSONObject(line).optJSONArray("formats") ?: return fallback()
        val fmts = ArrayList<Fmt>()
        for (i in 0 until formats.length()) {
            val f = formats.optJSONObject(i) ?: continue
            val hasV = f.s("vcodec").let { it.isNotBlank() && it != "none" }
            val hasA = f.s("acodec").let { it.isNotBlank() && it != "none" }
            if (!hasV && !hasA) continue
            val size = sequenceOf("filesize", "filesize_approx").mapNotNull { k -> if (f.isNull(k)) null else f.optLong(k, 0L).takeIf { it > 0 } }.firstOrNull()
            fmts.add(Fmt(f.s("format_id"), f.s("ext").ifBlank { "audio" }, f.optInt("height", 0), size, hasV, hasA, f.optDouble("abr", 0.0)))
        }
        val audioChoices = fmts.filter { it.hasAudio && !it.hasVideo && it.formatId.isNotBlank() }
            .groupBy { if (it.abr > 0) it.abr.roundToInt() else 0 }.values
            .mapNotNull { group -> group.maxWithOrNull(compareBy<Fmt>({ if (it.ext.equals("m4a", true)) 1 else 0 }, { it.size ?: 0L })) }
            .sortedWith(compareBy<Fmt>({ it.abr }, { it.size ?: 0L }))
        val bestAudio = audioChoices.maxWithOrNull(compareBy<Fmt>({ it.abr }, { it.size ?: 0L }))
        val result = ArrayList<MediaOption>()
        result += MediaOption("audio_fast", "سريع · M4A", true, audioChoices.firstOrNull()?.size, "bestaudio[ext=m4a]/bestaudio")
        result += MediaOption("audio_mp3", "تنزيل MP3 الكلاسيكي", true, bestAudio?.size, "mp3:bestaudio/best")
        audioChoices.forEachIndexed { index, audio ->
            result += MediaOption("audio_$index", "${if (audio.abr > 0) "${audio.abr.roundToInt()} kbps" else "صوت"} · ${audio.ext.uppercase(Locale.ROOT)}", true, audio.size, audio.formatId)
        }
        for (tier in VIDEO_TIERS) {
            val minH = (tier * 0.9).toInt()
            val best = fmts.filter { it.hasVideo && it.height in minH..tier }.maxWithOrNull(compareBy<Fmt>({ it.height }, { it.size ?: 0L })) ?: continue
            val total = best.size?.let { if (!best.hasAudio) it + (bestAudio?.size ?: 0L) else it }
            val selector = "b[height<=$tier][ext=mp4]/bv*[height<=$tier]+ba[ext=m4a]/bv*[height<=$tier]+ba/b[height<=$tier]"
            result += MediaOption("v$tier", videoLabel(tier), false, total, selector)
        }
        if (result.none { !it.isAudio }) {
            val anyVideo = fmts.filter { it.hasVideo }.maxWithOrNull(compareBy<Fmt>({ it.height }, { it.size ?: 0L }))
            if (anyVideo != null) result += MediaOption("video_best", "فيديو · أفضل جودة متاحة", false, anyVideo.size, "bv*+ba/b")
        }
        return if (result.isEmpty()) fallback() else result
    }

    private fun fallback() = listOf(
        MediaOption("audio_fast", "سريع · M4A", true, null, "bestaudio[ext=m4a]/bestaudio"),
        MediaOption("audio_mp3", "تنزيل MP3 الكلاسيكي", true, null, "mp3:bestaudio/best"),
        MediaOption("best", "أفضل جودة متاحة", false, null, "bv*+ba/b")
    )

    fun friendlyFormatError(raw: String?): String {
        val m = raw.orEmpty()
        return when {
            m.contains("Network is unreachable", true) || m.contains("Unable to download webpage", true) || m.contains("timed out", true) -> "لا يوجد اتصال بالإنترنت أو الموقع لا يستجيب. تحقق من الشبكة ثم أعد المحاولة"
            m.contains("Unsupported URL", true) -> "هذا الرابط غير مدعوم"
            m.contains("Private video", true) || m.contains("login", true) || m.contains("Sign in", true) -> "هذا المحتوى يتطلب تسجيل دخول أو خاص، ولا يمكن تنزيله"
            else -> "تعذّر قراءة الجودات لهذا الرابط. يمكنك اختيار إحدى الجودات السريعة"
        }
    }

    private fun videoLabel(tier: Int) = when (tier) {
        360 -> "سريع (360p)"
        480 -> "متوسطة (480p)"
        720 -> "جودة عالية (720p)"
        else -> "جودة عالية (${tier}p)"
    }
    private fun JSONObject.s(key: String): String = if (isNull(key)) "" else optString(key)
}

data class LinkInfo(val title: String, val thumbnail: String?)
