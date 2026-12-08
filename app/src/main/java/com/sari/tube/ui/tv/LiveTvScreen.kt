package com.sari.tube.ui.tv

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.outlined.FavoriteBorder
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
import androidx.compose.ui.draw.shadow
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
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import coil.compose.AsyncImage
import coil.request.ImageRequest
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

private const val STALL_MS = 15_000L
private const val LIVE_UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Mobile Safari/537.36"

@Composable
fun LiveTvEntryPill(onTv: () -> Unit, onFavorites: () -> Unit, modifier: Modifier = Modifier) {
    val gold = MaterialTheme.colorScheme.primary
    val shape = RoundedCornerShape(30.dp)
    Row(modifier.clip(shape).background(MaterialTheme.colorScheme.surface.copy(alpha = 0.85f)).border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f), shape).padding(6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.size(46.dp).shadow(10.dp, CircleShape, ambientColor = gold, spotColor = gold).clip(CircleShape).background(gold).clickable(onClick = onTv), contentAlignment = Alignment.Center) {
            Image(painter = painterResource(R.drawable.ic_tv), contentDescription = "القنوات المباشرة", colorFilter = ColorFilter.tint(MaterialTheme.colorScheme.onPrimary), modifier = Modifier.size(26.dp))
        }
        Box(Modifier.size(46.dp).clip(CircleShape).clickable(onClick = onFavorites), contentAlignment = Alignment.Center) {
            Icon(Icons.Outlined.FavoriteBorder, contentDescription = "المفضلة", tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Live channels with an instantly restored Recycler/Lazy list scroll state. */
@Composable
fun LiveTvScreen(onBack: () -> Unit, favoritesOnly: Boolean = false) {
    val context = LocalContext.current
    val favorites = remember { LiveFavorites.of(context) }
    var channels by remember { mutableStateOf<List<LiveChannel>?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var loadAttempt by remember { mutableIntStateOf(0) }
    var query by rememberSaveable { mutableStateOf("") }
    var selectedKey by rememberSaveable { mutableStateOf<String?>(null) }
    val listState = rememberSaveable(favoritesOnly) { androidx.compose.foundation.lazy.LazyListState() }

    LaunchedEffect(loadAttempt) {
        if (favoritesOnly) return@LaunchedEffect
        val saved = LiveTvSource.channels(context.filesDir)
        channels = saved
        loadError = null
        // Silent refresh changes only URLs. Names, logo identity and order remain permanent.
        LiveTvSource.refreshChannelsInBackground(context.filesDir)
    }

    val list = if (favoritesOnly) favorites.items else channels
    val selected = if (list != null && selectedKey != null) list.firstOrNull { it.key == selectedKey } else null
    if (selected != null) {
        LiveTvPlayer(channel = selected, onClose = { selectedKey = null })
        return
    }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).statusBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, contentDescription = "رجوع", tint = MaterialTheme.colorScheme.onBackground) }
            Text(if (favoritesOnly) "المفضلة" else "القنوات المباشرة", color = MaterialTheme.colorScheme.onBackground, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(value = query, onValueChange = { query = it }, singleLine = true, placeholder = { Text("ابحث عن قناة") }, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(12.dp))

        when {
            loadError != null && !favoritesOnly -> Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                Text(loadError!!, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(12.dp))
                Text("إعادة المحاولة", color = MaterialTheme.colorScheme.primary, modifier = Modifier.clickable { loadAttempt++ })
            }
            list == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = MaterialTheme.colorScheme.primary) }
            else -> {
                val shown = remember(list, query) { list.filter { matches(it.name, query) } }
                if (shown.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(if (favoritesOnly && list.isEmpty()) "لا توجد قنوات في المفضلة بعد. اضغط على القلب بجانب أي قناة لإضافتها." else "لا توجد قنوات مطابقة لبحثك.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else {
                    LazyColumn(state = listState, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(shown, key = { it.key }) { ch ->
                            ChannelRow(channel = ch, favorite = favorites.isFavorite(ch.key), onToggleFavorite = { favorites.toggle(ch) }, onClick = { selectedKey = ch.key })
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
    val compactQuery = SearchText.compactOf(q)
    if (compactQuery.isNotEmpty() && SearchText.compactOf(name).contains(compactQuery)) return true
    val wanted = soundOf(q)
    if (wanted.length >= 2 && soundOf(name).contains(wanted)) return true
    return SearchText.matchTitle(q, SearchText.TokenIndex(name)).coverage >= 0.75
}

private fun soundOf(text: String): String = SearchText.tokens(text).joinToString("") { SearchText.phoneticKey(it) }

@Composable
private fun ChannelRow(channel: LiveChannel, favorite: Boolean, onToggleFavorite: () -> Unit, onClick: () -> Unit) {
    Row(Modifier.fillFillWidth(), Modifier.fillMaxWidth())
}

