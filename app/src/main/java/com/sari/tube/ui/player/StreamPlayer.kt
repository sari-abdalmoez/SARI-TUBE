package com.sari.tube.ui.player

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.sari.tube.engine.PlaybackResolver
import com.sari.tube.engine.PlaybackSession
import com.sari.tube.engine.ResolveException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/** A failure shown on the error panel. [canOpenBrowser] offers the page in the embedded browser by choice. */
private data class StreamError(val message: String, val canOpenBrowser: Boolean)

/** Watchdog limits. Each one separates a slow source from one that has actually stopped. */
private const val PREPARE_LIMIT_MS = 45_000L
private const val BUFFER_LIMIT_MS = 30_000L
private const val PICTURE_LIMIT_MS = 20_000L

/**
 * Plays a web page (for example a search result). It extracts the media URL, plays it, and handles the
 * common failures:
 * - a link that expired (the server returns 403): extracted again once, keeping the position;
 * - a quality change: the player is rebuilt at the same position;
 * - a network or extraction error: a readable message with a retry button.
 *
 * The page is never opened in a browser by itself. When extraction fails, the error panel offers the
 * embedded browser as a choice, and the user decides.
 */
@Composable
fun StreamPlayer(
    pageUrl: String,
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var retryNonce by remember(pageUrl) { mutableIntStateOf(0) }
    var autoRefreshed by remember(pageUrl) { mutableIntStateOf(0) }
    var playbackRecoveryAttempts by remember(pageUrl) { mutableIntStateOf(0) }
    var session by remember(pageUrl) { mutableStateOf<PlaybackSession?>(null) }
    var selected by remember(pageUrl) { mutableIntStateOf(-1) }
    var resolving by remember(pageUrl) { mutableStateOf(true) }
    var streamError by remember(pageUrl) { mutableStateOf<StreamError?>(null) }
    var browserOpen by remember(pageUrl) { mutableStateOf(false) }
    var playerError by remember(pageUrl) { mutableStateOf<String?>(null) }
    var player by remember(pageUrl) { mutableStateOf<ExoPlayer?>(null) }
    var resumeMs by remember(pageUrl) { mutableLongStateOf(0L) }

    // Extracts the qualities. Runs again on retry, and when the link has expired.
    LaunchedEffect(pageUrl, retryNonce) {
        resolving = true
        streamError = null
        browserOpen = false
        playerError = null
        session = null
        try {
            val s = PlaybackResolver.resolve(context, pageUrl)
            session = s
            if (selected !in s.streams.indices) selected = s.defaultIndex
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val resolveError = e as? ResolveException
            streamError = StreamError(
                message = e.message?.takeIf { it.isNotBlank() } ?: "تعذر تشغيل الفيديو.",
                canOpenBrowser = resolveError?.canRetryWithBrowser == true
            )
        } finally {
            resolving = false
        }
    }

    val stream = session?.streams?.getOrNull(selected)

    // Creates the player for the chosen quality. Releases it when the quality changes or the screen closes.
    DisposableEffect(stream) {
        if (stream == null) {
            player = null
            return@DisposableEffect onDispose { }
        }
        val p = try {
            PlaybackResolver.createPlayer(context, stream, resumeMs)
        } catch (e: Exception) {
            // A bad address must not crash the screen; the error panel offers the browser instead.
            session = null
            player = null
            streamError = StreamError("تعذّر تجهيز المشغل لهذا المصدر.", canOpenBrowser = true)
            return@DisposableEffect onDispose { }
        }
        player = p
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                resumeMs = p.currentPosition.coerceAtLeast(0L)
                if (PlaybackResolver.isExpiredLink(error) && autoRefreshed < 1) {
                    // Signed media URLs can expire shortly after playback starts.
                    autoRefreshed++
                    retryNonce++
                } else if (playbackRecoveryAttempts < 1) {
                    // Re-resolve once for transient CDN/network failures before giving up.
                    playbackRecoveryAttempts++
                    retryNonce++
                } else {
                    // Stop the failed player and show the options. The browser is offered, never opened.
                    session = null
                    playerError = null
                    streamError = StreamError(
                        message = PlaybackResolver.describe(error),
                        canOpenBrowser = true
                    )
                }
            }
        }
        p.addListener(listener)
        onDispose {
            resumeMs = p.currentPosition.coerceAtLeast(0L)
            p.removeListener(listener)
            p.release()
            player = null
        }
    }

    // Watchdog. It checks three phases separately, so a slow source is not stopped early:
    // - preparation: the source is still opening (allowed up to PREPARE_LIMIT_MS);
    // - buffering: playback has started and then stalls (stops after BUFFER_LIMIT_MS without progress);
    // - picture: sound plays but no frame size arrives (allowed up to PICTURE_LIMIT_MS, since the
    //   size can be reported late on low-end devices). Audio-only media is reported as such.
    LaunchedEffect(player) {
        val p = player ?: return@LaunchedEffect
        val startedAt = System.currentTimeMillis()
        var everReady = false
        var bufferingSince = 0L
        var playingSince = 0L
        while (isActive) {
            delay(1_000L)
            if (playerError != null) return@LaunchedEffect
            val now = System.currentTimeMillis()

            if (!everReady) {
                if (p.playbackState == Player.STATE_READY) {
                    everReady = true
                } else if (now - startedAt > PREPARE_LIMIT_MS) {
                    playerError = "المصدر لم يبدأ التحميل في الوقت المحدد. أعد المحاولة أو اختر نتيجة أخرى."
                    return@LaunchedEffect
                }
            }

            bufferingSince = if (everReady && p.playbackState == Player.STATE_BUFFERING) {
                if (bufferingSince == 0L) now else bufferingSince
            } else {
                0L
            }
            if (bufferingSince != 0L && now - bufferingSince > BUFFER_LIMIT_MS) {
                playerError = "المصدر لا يرسل بيانات كافية. أعد المحاولة أو اختر نتيجة أخرى."
                return@LaunchedEffect
            }

            playingSince = if (p.isPlaying) {
                if (playingSince == 0L) now else playingSince
            } else {
                0L
            }
            if (playingSince != 0L && now - playingSince > PICTURE_LIMIT_MS && p.videoSize.width == 0) {
                playerError = if (p.currentTracks.containsType(C.TRACK_TYPE_VIDEO)) {
                    "الفيديو لم يظهر من هذا المصدر. جرّب نتيجة أخرى."
                } else {
                    "يعمل الصوت لكن لا توجد صورة في هذا المصدر. جرّب نتيجة أخرى."
                }
                return@LaunchedEffect
            }
        }
    }

    val current: ExoPlayer? = player
    val qualities = session?.streams?.map { it.label }.orEmpty()

    // Back leaves the embedded browser and returns to the error panel. It never leaves the screen by itself.
    BackHandler(enabled = browserOpen) { browserOpen = false }

    Box(modifier.fillMaxSize().background(Color.Black)) {
        val error = streamError
        when {
            browserOpen -> EmbeddedBrowserPage(
                pageUrl = pageUrl,
                title = title,
                onClose = { browserOpen = false }
            )

            resolving -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = Color(0xFFFFB300))
            }

            error != null -> ErrorPanel(
                message = error.message,
                canOpenBrowser = error.canOpenBrowser,
                onRetry = {
                    autoRefreshed = 0
                    playbackRecoveryAttempts = 0
                    retryNonce++
                },
                onOpenBrowser = { browserOpen = true },
                onBack = onBack
            )

            current != null -> VideoPlayer(
                player = current,
                title = title,
                onBack = onBack,
                modifier = Modifier.fillMaxSize(),
                qualityLabels = qualities,
                selectedQuality = selected.coerceAtLeast(0),
                onQualitySelected = { index ->
                    if (index != selected) selected = index
                },
                errorMessage = playerError,
                onRetry = {
                    autoRefreshed = 0
                    playbackRecoveryAttempts = 0
                    retryNonce++
                }
            )

            else -> Box(Modifier.fillMaxSize())
        }
    }
}

@Composable
private fun ErrorPanel(
    message: String,
    canOpenBrowser: Boolean,
    onRetry: () -> Unit,
    onOpenBrowser: () -> Unit,
    onBack: () -> Unit
) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            message,
            color = Color.White,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(16.dp))
        Button(onClick = onRetry) { Text("إعادة المحاولة") }
        if (canOpenBrowser) {
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = onOpenBrowser) { Text("فتح الصفحة في المتصفح المدمج") }
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = onBack) { Text("رجوع إلى النتائج") }
    }
}
