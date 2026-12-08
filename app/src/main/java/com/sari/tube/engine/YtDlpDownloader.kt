package com.sari.tube.engine

import android.util.Log
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

open class YtDlpException(message: String) : IOException(message)
class YtUnsupportedException(message: String) : YtDlpException(message)
class YtBlockedException(message: String) : YtDlpException(message)
class YtHttp403Exception(message: String) : YtDlpException(message)
class YtExtractorBreakException(message: String) : YtDlpException(message)

/** Downloads a selected yt-dlp format and embeds artwork in audio outputs when supported. */
object YtDlpDownloader {
    private const val TAG = "SariTube"
    private val FRAGMENT_REGEX = Regex("""\.f\d+\.""")
    private val OUTPUT_EXT = setOf("mp4", "mkv", "webm", "m4a", "mp3", "ogg", "opus")

    fun idFor(url: String): String = url.hashCode().toUInt().toString()
    fun mimeFor(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "mp4" -> "video/mp4"; "mkv" -> "video/x-matroska"; "webm" -> "video/webm"
        "m4a" -> "audio/mp4"; "mp3" -> "audio/mpeg"; "ogg", "opus" -> "audio/ogg"
        else -> "application/octet-stream"
    }

    fun download(url: String, outDir: File, control: DownloadControl, selector: String, audioOnly: Boolean,
                 headers: Map<String, String> = emptyMap(), onProgress: (percent: Float, etaSec: Long) -> Unit): File {
        outDir.mkdirs()
        val id = idFor(url)
        val mp3 = audioOnly && selector.startsWith("mp3:")
        val actualSelector = if (mp3) selector.removePrefix("mp3:") else selector
        return try {
            runOnce(url, outDir, id, control, actualSelector, audioOnly, headers, onProgress, false, audioOnly, mp3)
        } catch (e: YtDlpException) {
            if (control.isCancelled || e is YtBlockedException || e is YtUnsupportedException) throw e
            val msg = e.message.orEmpty()
            when {
                msg.contains("Network is unreachable", true) -> {
                    Log.w(TAG, "network unreachable, retrying once: $msg")
                    Thread.sleep(3000)
                    runOnce(url, outDir, id, control, actualSelector, audioOnly, headers, onProgress, false, audioOnly, mp3)
                }
                msg.contains("rename", true) -> {
                    Log.w(TAG, "rename failed, retrying with ASCII names: $msg")
                    runOnce(url, outDir, id, control, actualSelector, audioOnly, headers, onProgress, true, audioOnly, mp3)
                }
                audioOnly -> {
                    // Preserve audio download compatibility on extractors that cannot attach artwork.
                    Log.w(TAG, "thumbnail embedding failed; retrying audio without artwork: $msg")
                    runOnce(url, outDir, id, control, actualSelector, true, headers, onProgress, false, false, mp3)
                }
                else -> throw e
            }
        }
    }

    private fun runOnce(url: String, outDir: File, id: String, control: DownloadControl, selector: String,
                        audioOnly: Boolean, headers: Map<String, String>, onProgress: (Float, Long) -> Unit,
                        asciiNames: Boolean, embedCover: Boolean, mp3: Boolean): File {
        val processId = "dl-$id-${if (asciiNames) "a" else "t"}"
        val template = File(outDir, "${id}_%(title).50s.%(ext)s").absolutePath
        val request = YoutubeDLRequest(url).apply {
            addOption("-f", selector)
            headers.forEach { (name, value) -> addOption("--add-header", "$name:$value") }
            if (audioOnly && mp3) {
                addOption("-x")
                addOption("--audio-format", "mp3")
            } else if (!audioOnly) addOption("--merge-output-format", "mp4")
            addOption("-o", template)
            if (asciiNames) addOption("--restrict-filenames")
            if (audioOnly) {
                addOption("--write-thumbnail")
                addOption("--convert-thumbnails", "jpg")
                if (embedCover) {
                    addOption("--embed-thumbnail")
                    addOption("--add-metadata")
                }
            }
            addOption("--no-playlist")
            addOption("--no-mtime")
            addOption("--continue")
            addOption("--newline")
        }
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
                YoutubeDL.getInstance().execute(request, processId) { progress, etaInSeconds, _ -> onProgress(progress, etaInSeconds) }
            }
        } catch (e: YoutubeDLException) {
            if (control.isCancelled) throw DownloadCancelledException()
            val raw = e.message.orEmpty()
            Log.w(TAG, "yt-dlp download failed for $url: $raw")
            throw classify(raw)
        } finally { finished.set(true) }
        if (control.isCancelled) throw DownloadCancelledException()
        return findOutput(outDir, id)
    }

    fun fetchSubtitles(url: String, outDir: File) {
        outDir.mkdirs()
        val id = idFor(url)
        val request = YoutubeDLRequest(url).apply {
            addOption("--skip-download"); addOption("--write-subs"); addOption("--sub-langs", "ar.*,en.*")
            addOption("--no-playlist"); addOption("-o", File(outDir, "$id.%(ext)s").absolutePath)
        }
        YtDlpLock.shared { YoutubeDL.getInstance().execute(request, "subs-$id") }
    }

    private fun classify(raw: String): YtDlpException {
        val firstLine = raw.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().take(160)
        return when {
            raw.contains("Unsupported URL", true) -> YtUnsupportedException("الموقع غير مدعوم من yt-dlp")
            raw.contains("Private video", true) -> YtBlockedException("الفيديو خاص ولا يمكن تنزيله")
            raw.contains("Video unavailable", true) || raw.contains("has been removed", true) -> YtBlockedException("الفيديو غير متاح أو تم حذفه")
            raw.contains("members only", true) || raw.contains("Sign in", true) -> YtBlockedException("المحتوى يتطلب تسجيل دخول، والتطبيق لا يتجاوز ذلك")
            raw.contains("not available in your country", true) || (raw.contains("geo", true) && raw.contains("restrict", true)) -> YtBlockedException("المحتوى غير متاح في منطقتك")
            raw.contains("HTTP Error 429", true) -> YtDlpException("الموقع يحد الطلبات مؤقتاً، جرّب بعد قليل")
            raw.contains("HTTP Error 403", true) -> YtHttp403Exception("رفض الموقع الطلب (403)، سيتم تحديث محرك الاستخراج وإعادة المحاولة")
            raw.contains("SSL", true) -> YtDlpException("تعذّر التحقق من شهادة SSL للموقع")
            raw.contains("Unable to extract", true) || raw.contains("nsig", true) || raw.contains("Requested format is not available", true) -> YtExtractorBreakException("تغيّر تصميم الموقع ولم يعد المستخرج يقرؤه، جرّب تحديث المحرك")
            else -> YtDlpException("فشل الاستخراج: $firstLine")
        }
    }

    private fun findOutput(dir: File, id: String): File {
        val file = dir.listFiles { f -> f.name.startsWith(id) && f.extension.lowercase() in OUTPUT_EXT && !FRAGMENT_REGEX.containsMatchIn(f.name) }
            ?.maxByOrNull { it.length() } ?: throw YtDlpException("لم يُنتج yt-dlp ملفاً نهائياً")
        if (file.length() < 1024) throw YtDlpException("الملف الناتج صغير جداً وغير صالح")
        return file
    }
}
