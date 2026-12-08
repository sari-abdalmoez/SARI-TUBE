package com.sari.tube.engine

import android.util.Log
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** Writes a standard ID3v2.3 USLT lyrics frame into an MP3 without re-encoding its audio. */
object LyricsEmbedder {
    fun embedMp3(file: File, lyrics: String): Boolean {
        if (!file.isFile || file.extension.lowercase() != "mp3" || lyrics.isBlank()) return false
        return runCatching {
            val bytes = file.readBytes()
            var audioStart = 0
            if (bytes.size >= 10 && bytes[0] == 'I'.code.toByte() && bytes[1] == 'D'.code.toByte() && bytes[2] == '3'.code.toByte()) {
                val oldSize = ((bytes[6].toInt() and 0x7f) shl 21) or ((bytes[7].toInt() and 0x7f) shl 14) or ((bytes[8].toInt() and 0x7f) shl 7) or (bytes[9].toInt() and 0x7f)
                audioStart = (10 + oldSize).coerceAtMost(bytes.size)
            }
            val text = byteArrayOf(3, 'e'.code.toByte(), 'n'.code.toByte(), 'g'.code.toByte(), 0) + lyrics.toByteArray(Charsets.UTF_8)
            val frame = java.io.ByteArrayOutputStream().apply {
                write("USLT".toByteArray(Charsets.US_ASCII))
                write(byteArrayOf((text.size ushr 24).toByte(), (text.size ushr 16).toByte(), (text.size ushr 8).toByte(), text.size.toByte(), 0, 0))
                write(text)
            }.toByteArray()
            val tagSize = frame.size
            val header = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0,
                ((tagSize ushr 21) and 0x7f).toByte(), ((tagSize ushr 14) and 0x7f).toByte(), ((tagSize ushr 7) and 0x7f).toByte(), (tagSize and 0x7f).toByte())
            val temp = File(file.parentFile, file.name + ".lyrics.tmp")
            temp.outputStream().use { out -> out.write(header); out.write(frame); out.write(bytes, audioStart, bytes.size - audioStart) }
            if (!temp.renameTo(file)) { temp.copyTo(file, overwrite = true); temp.delete() }
            true
        }.getOrElse { false }
    }
}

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
        "mp4" -> "video/mp4"; "mkv" -> "video/x-matroska"; "webm" -> "video/webm"; "m4a" -> "audio/mp4"; "mp3" -> "audio/mpeg"; "ogg", "opus" -> "audio/ogg"; else -> "application/octet-stream"
    }

    fun download(url: String, outDir: File, control: DownloadControl, selector: String, audioOnly: Boolean, headers: Map<String, String> = emptyMap(), onProgress: (percent: Float, etaSec: Long) -> Unit): File {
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
                msg.contains("Network is unreachable", true) -> { Thread.sleep(2000); runOnce(url, outDir, id, control, actualSelector, audioOnly, headers, onProgress, false, audioOnly, mp3) }
                msg.contains("rename", true) -> runOnce(url, outDir, id, control, actualSelector, audioOnly, headers, onProgress, true, audioOnly, mp3)
                audioOnly -> runOnce(url, outDir, id, control, actualSelector, true, headers, onProgress, false, false, mp3)
                else -> throw e
            }
        }
    }

    private fun runOnce(url: String, outDir: File, id: String, control: DownloadControl, selector: String, audioOnly: Boolean, headers: Map<String, String>, onProgress: (Float, Long) -> Unit, asciiNames: Boolean, embedCover: Boolean, mp3: Boolean): File {
        val processId = "dl-$id-${if (asciiNames) "a" else "t"}"
        val request = YoutubeDLRequest(url).apply {
            addOption("-f", selector)
            headers.forEach { (name, value) -> addOption("--add-header", "$name:$value") }
            if (audioOnly && mp3) { addOption("-x"); addOption("--audio-format", "mp3") } else if (!audioOnly) addOption("--merge-output-format", "mp4")
            addOption("-o", File(outDir, "${id}_%(title).50s.%(ext)s").absolutePath)
            if (asciiNames) addOption("--restrict-filenames")
            if (audioOnly) {
                addOption("--write-thumbnail"); addOption("--convert-thumbnails", "jpg")
                addOption("--write-subs"); addOption("--write-auto-subs"); addOption("--sub-langs", "en,ar")
                if (embedCover) { addOption("--embed-thumbnail"); addOption("--add-metadata") }
            }
            addOption("--no-playlist"); addOption("--no-mtime"); addOption("--continue"); addOption("--newline")
        }
        val finished = AtomicBoolean(false)
        Thread {
            while (!finished.get()) { if (control.isCancelled) { runCatching { YoutubeDL.getInstance().destroyProcessById(processId) }; break }; Thread.sleep(400) }
        }.apply { isDaemon = true; start() }
        try {
            YtDlpLock.shared { YoutubeDL.getInstance().execute(request, processId) { progress, eta, _ -> onProgress(progress, eta) } }
        } catch (e: YoutubeDLException) {
            if (control.isCancelled) throw DownloadCancelledException()
            val raw = e.message.orEmpty(); Log.w(TAG, "yt-dlp download failed for $url: $raw"); throw classify(raw)
        } finally { finished.set(true) }
        if (control.isCancelled) throw DownloadCancelledException()
        return findOutput(outDir, id)
    }

    fun fetchSubtitles(url: String, outDir: File) {
        outDir.mkdirs(); val id = idFor(url)
        val request = YoutubeDLRequest(url).apply { addOption("--skip-download"); addOption("--write-subs"); addOption("--write-auto-subs"); addOption("--sub-langs", "ar,en"); addOption("--no-playlist"); addOption("-o", File(outDir, "$id.%(ext)s").absolutePath) }
        YtDlpLock.shared { YoutubeDL.getInstance().execute(request, "subs-$id") }
    }

    private fun classify(raw: String): YtDlpException {
        val line = raw.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().take(160)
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
            else -> YtDlpException("فشل الاستخراج: $line")
        }
    }
    private fun findOutput(dir: File, id: String): File {
        val file = dir.listFiles { f -> f.name.startsWith(id) && f.extension.lowercase() in OUTPUT_EXT && !FRAGMENT_REGEX.containsMatchIn(f.name) }?.maxByOrNull { it.length() } ?: throw YtDlpException("لم يُنتج yt-dlp ملفاً نهائياً")
        if (file.length() < 1024) throw YtDlpException("الملف الناتج صغير جداً وغير صالح")
        return file
    }
}
