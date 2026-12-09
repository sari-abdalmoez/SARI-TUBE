package com.sari.tube.ui.tv

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import coil.compose.AsyncImage
import com.sari.tube.R
import com.sari.tube.engine.LiveChannel
import com.sari.tube.engine.LiveStreamSession
import com.sari.tube.engine.LiveTvSource
import com.sari.tube.engine.SearchText
import com.sari.tube.ui.player.VideoPlayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.draw.shadow
import androidx.compose.foundation.border
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.outlined.FavoriteBorder

/** A stream that does not start (or stalls) for this long is replaced by another address of the channel. */
private const val STALL_MS = 15_000L
private const val LIVE_UA =
    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Mobile Safari/537.36"

/**
 * The two round buttons in the top-left corner of the home screen: live TV (the golden, glowing one) and the
 * favorite channels. They sit in one pill so they read as a pair.
 */
@Composable
fun LiveTvEntryPill(onTv: () -> Unit, onFavorites: () -> Unit, modifier: Modifier = Modifier) {
    val gold = MaterialTheme.colorScheme.primary
    val shape = RoundedCornerShape(30.dp)
    Row(
        modifier
            .clip(shape)
            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.85f))
            .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f), shape)
            .padding(6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(
            Modifier
                .size(46.dp)
                .shadow(10.dp, CircleShape, ambientColor = gold, spotColor = gold)
                .clip(CircleShape)
                .background(gold)
                .clickable(onClick = onTv),
            contentAlignment = Alignment.Center
        ) {
            Image(
                painter = painterResource(R.drawable.ic_tv),
                contentDescription = "القنوات المباشرة",
                colorFilter = ColorFilter.tint(MaterialTheme.colorScheme.onPrimary),
                modifier = Modifier.size(26.dp)
            )
        }
        Box(
            Modifier.size(46.dp).clip(CircleShape).clickable(onClick = onFavorites),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                Icons.Outlined.FavoriteBorder,
                contentDescription = "المفضلة",
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** Live channels: a searchable list. Tapping a channel opens its player. */
@Composable
fun LiveTvScreen(onBack: () -> Unit, favoritesOnly: Boolean = false) {
    val context = LocalContext.current
    val favorites = remember { LiveFavorites.of(context) }
    var channels by remember { mutableStateOf<List<LiveChannel>?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var loadAttempt by remember { mutableIntStateOf(0) }
    var query by rememberSaveable { mutableStateOf("") }
    var selectedKey by rememberSaveable { mutableStateOf<String?>(null) }
    val listState = rememberLazyListState()

    LaunchedEffect(loadAttempt) {
        // The favorites screen needs no playlist: every favorite carries its own stream addresses.
        if (favoritesOnly) return@LaunchedEffect
        loadError = null
        try {
            // channels() manages cache loading, network refresh and background completion.
            channels = LiveTvSource.channels(context.filesDir)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            loadError = "تعذّر تحميل قائمة القنوات. تأكد من اتصالك بالإنترنت."
        }
    }

    val list = if (favoritesOnly) favorites.items else channels
    val selected = if (list != null && selectedKey != null) list.firstOrNull { it.key == selectedKey } else null

    if (selected != null) {
        LiveTvPlayer(channel = selected, onClose = { selectedKey = null })
        return
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) {
                Icon(Icons.Filled.ArrowBack, contentDescription = "رجوع", tint = MaterialTheme.colorScheme.onBackground)
            }
            Text(
                if (favoritesOnly) "المفضلة" else "القنوات المباشرة",
                color = MaterialTheme.colorScheme.onBackground,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold
            )
        }
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            singleLine = true,
            placeholder = { Text("ابحث عن قناة") },
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(12.dp))

        when {
            loadError != null && !favoritesOnly -> Column(
                Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text(loadError!!, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(12.dp))
                Text(
                    "إعادة المحاولة",
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable { loadAttempt++ }
                )
            }
            list == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
            }
            else -> {
                val shown = remember(list, query) { list.filter { matches(it.name, query) } }
                if (shown.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            if (favoritesOnly && list.isEmpty()) {
                                "لا توجد قنوات في المفضلة بعد. اضغط على القلب بجانب أي قناة لإضافتها."
                            } else {
                                "لا توجد قنوات مطابقة لبحثك."
                            },
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    LazyColumn(state = listState, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(shown, key = { it.key }) { ch ->
                            ChannelRow(
                                channel = ch,
                                favorite = favorites.isFavorite(ch.key),
                                onToggleFavorite = { favorites.toggle(ch) },
                                onClick = { selectedKey = ch.key }
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun matches(name: String, query: String): Boolean {
    val q = query.trim()
    if (q.isEmpty()) return true
    // Spaces and punctuation are ignored, so "MBC1" finds "MBC 1" and "Al Jazeera" finds "AlJazeera".
    val compactQuery = SearchText.compactOf(q)
    if (compactQuery.isNotEmpty() && SearchText.compactOf(name).contains(compactQuery)) return true
    // Arabic typed for a Latin name: compare sound skeletons. Each extra letter narrows the list
    // instead of emptying it.
    val wanted = soundOf(q)
    if (wanted.length >= 2 && soundOf(name).contains(wanted)) return true
    return SearchText.matchTitle(q, SearchText.TokenIndex(name)).coverage >= 0.75
}

/** Consonant skeleton of a text, the same for Arabic and Latin spellings of one name. */
private fun soundOf(text: String): String =
    SearchText.tokens(text).joinToString("") { SearchText.phoneticKey(it) }

@Composable
private fun ChannelRow(
    channel: LiveChannel,
    favorite: Boolean,
    onToggleFavorite: () -> Unit,
    onClick: () -> Unit
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surface)
            .clickable(onClick = onClick)
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.size(48.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.background),
            contentAlignment = Alignment.Center
        ) {
            if (channel.logo.isNotBlank()) {
                AsyncImage(
                    model = channel.logo,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.size(40.dp)
                )
            } else {
                Image(
                    painter = painterResource(R.drawable.ic_tv),
                    contentDescription = null,
                    colorFilter = ColorFilter.tint(MaterialTheme.colorScheme.onSurfaceVariant),
                    modifier = Modifier.size(26.dp)
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Text(
            channel.name,
            color = MaterialTheme.colorScheme.onSurface,
            fontSize = 15.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        // An empty heart adds the channel to the favorites; a full one removes it. It is saved at once.
        IconButton(onClick = onToggleFavorite) {
            Icon(
                if (favorite) Icons.Filled.Favorite else Icons.Outlined.FavoriteBorder,
                contentDescription = if (favorite) "إزالة من المفضلة" else "إضافة إلى المفضلة",
                tint = if (favorite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * Plays one channel full screen (VideoPlayer already provides the full-screen mode).
 *
 * When a stream fails, or stays in buffering for [STALL_MS], the next address of the same channel is played.
 * When the addresses run out, the playlist is read again and the channel is searched once more. This happens
 * without user action; a message appears only when every option has been tried.
 */
@Composable
fun LiveTvPlayer(channel: LiveChannel, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    var session by remember(channel.key) { mutableStateOf(LiveStreamSession(channel)) }
    var url by remember(channel.key) { mutableStateOf(session.next()) }
    var attempt by remember(channel.key) { mutableIntStateOf(0) }
    var player by remember(channel.key) { mutableStateOf<ExoPlayer?>(null) }
    var recovering by remember(channel.key) { mutableStateOf(false) }
    var gaveUp by remember(channel.key) { mutableStateOf(false) }
    var recoverJob by remember(channel.key) { mutableStateOf<Job?>(null) }

    /** Moves to another address of the channel. Only the address that failed can trigger it, so one failure switches once. */
    fun recover(failedUrl: String) {
        if (recovering || failedUrl != url) return
        recovering = true
        recoverJob = scope.launch {
            var next = session.next()
            while (next == null && session.canRefresh()) {
                session.markRefreshed()
                val extra = try {
                    // Use the engine API and respect its internal refresh interval.
                    LiveTvSource.alternatives(
                        channel,
                        LiveTvSource.channels(context.filesDir, forceRefresh = true)
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    emptyList()
                }
                session.offer(extra)
                next = session.next()
            }
            recovering = false
            if (next == null) {
                gaveUp = true
            } else {
                url = next
            }
        }
    }

    DisposableEffect(channel.key, url, attempt) {
        val current = url
        if (current == null) {
            gaveUp = true
            return@DisposableEffect onDispose { }
        }
        val p = createLivePlayer(context)
        p.setMediaItem(liveMediaItem(current))
        p.prepare()
        p.playWhenReady = true
        player = p

        var stallJob: Job? = null
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                recover(current)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                stallJob?.cancel()
                stallJob = null
                if (playbackState == Player.STATE_BUFFERING) {
                    stallJob = scope.launch {
                        delay(STALL_MS)
                        recover(current)
                    }
                }
            }
        }
        p.addListener(listener)
        onDispose {
            stallJob?.cancel()
            p.removeListener(listener)
            p.release()
            player = null
        }
    }

    // Nothing plays in the background: the stream pauses when the app leaves the screen.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) player?.pause()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    BackHandler(onBack = onClose)

    val current = player
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (current != null) {
            VideoPlayer(
                player = current,
                title = channel.name,
                onBack = onClose,
                modifier = Modifier.fillMaxSize(),
                errorMessage = if (gaveUp) "تعذّر تشغيل القناة حالياً. جرّب لاحقاً أو اختر قناة أخرى." else null,
                onRetry = {
                    recoverJob?.cancel()
                    recovering = false
                    gaveUp = false
                    session = LiveStreamSession(channel)
                    url = session.next()
                    attempt++
                }
            )
        } else {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = Color(0xFFFFB300))
            }
        }
        if (recovering) {
            Text(
                "جارٍ البحث عن بث بديل…",
                color = Color.White,
                fontSize = 13.sp,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 64.dp)
                    .background(Color(0x99000000), RoundedCornerShape(8.dp))
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            )
        }
    }
}

@OptIn(UnstableApi::class)
private fun createLivePlayer(context: Context): ExoPlayer {
    val http = DefaultHttpDataSource.Factory()
        .setUserAgent(LIVE_UA)
        .setAllowCrossProtocolRedirects(true)
        .setConnectTimeoutMs(10_000)
        .setReadTimeoutMs(10_000)
    return ExoPlayer.Builder(context)
        .setMediaSourceFactory(DefaultMediaSourceFactory(http))
        .setAudioAttributes(AudioAttributes.DEFAULT, true)
        .build()
}

private fun liveMediaItem(url: String): MediaItem {
    val builder = MediaItem.Builder().setUri(url)
    if (url.contains(".m3u8", ignoreCase = true)) builder.setMimeType(MimeTypes.APPLICATION_M3U8)
    return builder.build()
}
