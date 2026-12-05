package com.sari.tube.engine

import android.util.Log
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** A yt-dlp failure. The caller may try the fallback engine. */
open class YtDlpException(message: String) : IOException(message)

/** The site is not supported by yt-dlp. Fallback is useful here. */
class YtUnsupportedException(message: String) : YtDlpException(message)

/** Access is blocked (private, removed, login, region). No other engine can get around this. */
class YtBlockedException(message: String) : YtDlpException(message)

/** HTTP 403 may be caused by an outdated extractor. */
class YtHttp403Exception(message: String) : YtDlpException(message)

/** The site changed its page or player, so yt-dlp no longer reads it. Only this case refreshes yt-dlp. */
class YtExtractorBreakException(message: String) : YtDlpException(message)

/**
 * Downloads one item with yt-dlp.
 *
 * The selector comes from MediaFormats and prefers a single ready-made file. A merge
 * (video + audio joined by FFmpeg) happens only when no single file exists for that height.
 * Merging is the step that failed with "Unable to rename file" in earlier builds, so it is avoided when possible.
 */
object YtDlpDownloader {
    private const val TAG = "SariTube"
    private val FRAGMENT_REGEX = Regex("""\.f\d+\.""")
    private val OUTPUT_EXT = setOf("mp4", "mkv", "webm", "m4a", "mp3", "ogg", "opus")

    fun idFor(url: String): String = url.hashCode().toUInt().toString()

    fun mimeFor(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "mp4" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "m4a" -> "audio/mp4"
        "mp3" -> "audio/mpeg"
        "ogg", "opus" -> "audio/ogg"
        else -> "application/octet-stream"
    }

    /**
     * Blocking call: run it on Dispatchers.IO. The file name starts with a stable id per URL,
     * so an interrupted download can resume. If yt-dlp fails only at the rename step, one retry
     * uses ASCII-only names, because titles with symbols caused that failure.
     */
    fun download(
        url: String,
        outDir: File,
        control: DownloadControl,
        selector: String,
        audioOnly: Boolean,
        headers: Map<String, String> = emptyMap(),
        onProgress: (percent: Float, etaSec: Long) -> Unit
    ): File {
        outDir.mkdirs()
        val id = idFor(url)
        return try {
            runOnce(url, outDir, id, control, selector, audioOnly, headers, onProgress, asciiNames = false, embedCover = audioOnly)
        } catch (e: YtDlpException) {
            if (control.isCancelled || e is YtBlockedException || e is YtUnsupportedException) throw e
            val msg = e.message.orEmpty()
            when {
                // A short network drop is common. One retry after a pause is worth it.
                msg.contains("Network is unreachable", true) -> {
                    Log.w(TAG, "network unreachable, retrying once: $msg")
                    Thread.sleep(3000)
                    runOnce(url, outDir, id, control, selector, audioOnly, headers, onProgress, asciiNames = false, embedCover = audioOnly)
                }
                // Embedding the cover needs FFmpeg post-processing. If it fails, keep the audio and skip the cover.
                audioOnly && !msg.contains("rename", true) -> {
                    Log.w(TAG, "embedding cover failed, retrying without it: $msg")
                    runOnce(url, outDir, id, control, selector, audioOnly, headers, onProgress, asciiNames = false, embedCover = false)
                }
                msg.contains("rename", true) -> {
                    Log.w(TAG, "rename failed, retrying with ASCII names: $msg")
                    runOnce(url, outDir, id, control, selector, audioOnly, headers, onProgress, asciiNames = true, embedCover = false)
                }
                else -> throw e
            }
        }
    }

    private fun runOnce(
        url: String,
        outDir: File,
        id: String,
        control: DownloadControl,
        selector: String,
        audioOnly: Boolean,
        headers: Map<String, String>,
        onProgress: (percent: Float, etaSec: Long) -> Unit,
        asciiNames: Boolean,
        embedCover: Boolean
    ): File {
        val processId = "dl-$id-${if (asciiNames) "a" else "t"}"
        // Keep the real media title in both normal and ASCII retry filenames.
        val template = File(outDir, "${id}_%(title).50s.%(ext)s").absolutePath

        val request = YoutubeDLRequest(url).apply {
            addOption("-f", selector)
            // Referer and Cookie of the page the manifest came from. Needed by many segment hosts.
            headers.forEach { (name, value) -> addOption("--add-header", "$name:$value") }
            if (!audioOnly) addOption("--merge-output-format", "mp4")
            addOption("-o", template)
            if (asciiNames) addOption("--restrict-filenames")
            addOption("--write-thumbnail")
            addOption("--convert-thumbnails", "jpg")
            if (embedCover) addOption("--embed-thumbnail")
            addOption("--no-playlist")
            addOption("--no-mtime")
            addOption("--continue")
            addOption("--newline")
        }

        // yt-dlp does not stop on its own when the user cancels, so a watcher kills the process.
        val finished = AtomicBoolean(false)
        Thread {
            while (!finished.get()) {
                if (control.isCancelled) {
                    runCatching { YoutubeDL.getInstance().destroyProcessById(processId) }
                    break
                }
                Thread.sleep(400)
            }
        }.apply { isDaemon = true; start() }

        try {
            YtDlpLock.shared {
                YoutubeDL.getInstance().execute(request, processId) { progress, etaInSeconds, outputLine ->
                    onProgress(progress, etaInSeconds)
                }
            }
        } catch (e: YoutubeDLException) {
            if (control.isCancelled) throw DownloadCancelledException()
            val raw = e.message.orEmpty()
            Log.w(TAG, "yt-dlp download failed for $url: $raw")
            throw classify(raw)
        } finally {
            finished.set(true)
        }

        if (control.isCancelled) throw DownloadCancelledException()
        return findOutput(outDir, id)
    }

    /** Captions only, run after the media is saved. Files land next to the temp media and are saved from there. */
    fun fetchSubtitles(url: String, outDir: File) {
        outDir.mkdirs()
        val id = idFor(url)
        val request = YoutubeDLRequest(url).apply {
            addOption("--skip-download")
            addOption("--write-subs")
            addOption("--sub-langs", "ar.*,en.*")
            addOption("--no-playlist")
            addOption("-o", File(outDir, "$id.%(ext)s").absolutePath)
        }
        YtDlpLock.shared { YoutubeDL.getInstance().execute(request, "subs-$id") }
    }

    /** Turns raw yt-dlp output into a message the user can act on, and decides whether to fall back. */
    private fun classify(raw: String): YtDlpException {
        val firstLine = raw.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().take(160)
        return when {
            raw.contains("Unsupported URL", true) ->
                YtUnsupportedException("الموقع غير مدعوم من yt-dlp")
            raw.contains("Private video", true) ->
                YtBlockedException("الفيديو خاص ولا يمكن تنزيله")
            raw.contains("Video unavailable", true) || raw.contains("has been removed", true) ->
                YtBlockedException("الفيديو غير متاح أو تم حذفه")
            raw.contains("members only", true) || raw.contains("Sign in", true) ->
                YtBlockedException("المحتوى يتطلب تسجيل دخول، والتطبيق لا يتجاوز ذلك")
            raw.contains("not available in your country", true) ||
                (raw.contains("geo", true) && raw.contains("restrict", true)) ->
                YtBlockedException("المحتوى غير متاح في منطقتك")
            raw.contains("HTTP Error 429", true) ->
                YtDlpException("الموقع يحد الطلبات مؤقتاً، جرّب بعد قليل")
            raw.contains("HTTP Error 403", true) ->
                YtHttp403Exception("رفض الموقع الطلب (403)، سيتم تحديث محرك الاستخراج وإعادة المحاولة")
            raw.contains("SSL", true) ->
                YtDlpException("تعذّر التحقق من شهادة SSL للموقع")
            raw.contains("Unable to extract", true) || raw.contains("nsig", true) ||
                raw.contains("Requested format is not available", true) ->
                YtExtractorBreakException("تغيّر تصميم الموقع ولم يعد المستخرج يقرؤه، جرّب تحديث المحرك")
            else -> YtDlpException("فشل الاستخراج: $firstLine")
        }
    }

    /** Picks the final file and skips fragments such as .f137.mp4 and partial files. */
    private fun findOutput(dir: File, id: String): File {
        val file = dir.listFiles { f ->
            f.name.startsWith(id) &&
                f.extension.lowercase() in OUTPUT_EXT &&
                !FRAGMENT_REGEX.containsMatchIn(f.name)
        }?.maxByOrNull { it.length() }
            ?: throw YtDlpException("لم يُنتج yt-dlp ملفاً نهائياً")
        if (file.length() < 1024) throw YtDlpException("الملف الناتج صغير جداً وغير صالح")
        return file
    }
}
