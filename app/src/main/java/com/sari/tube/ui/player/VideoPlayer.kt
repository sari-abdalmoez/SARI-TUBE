package com.sari.tube.ui.player

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.sari.tube.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val Accent = Color(0xFFFFB300)
private val Overlay = Color(0x66000000)
private const val CONTROLS_HIDE_MS = 3_500L

@Stable
private class PlayerUi(val player: ExoPlayer) {
    var isPlaying by mutableStateOf(player.isPlaying)
    var buffering by mutableStateOf(player.playbackState == Player.STATE_BUFFERING)
    var position by mutableLongStateOf(0L)
    var duration by mutableLongStateOf(0L)
    var tracks by mutableStateOf(player.currentTracks)
    // FIT is the safe default: preserve the entire picture instead of cropping half of it.
    var fill by mutableStateOf(false)
    var locked by mutableStateOf(false)
    var controlsVisible by mutableStateOf(true)
    var tick by mutableLongStateOf(0L)

    fun touch() {
        controlsVisible = true
        tick++
    }

    fun togglePlay() {
        if (player.isPlaying) player.pause() else {
            if (player.playbackState == Player.STATE_ENDED) player.seekToDefaultPosition()
            player.play()
        }
    }
}

private class TrackOption(val label: String, val selected: Boolean, val apply: (ExoPlayer) -> Unit)

/** Full-screen player. It reuses an enclosing dialog when present to avoid nested-window half-screen layouts. */
@Composable
fun VideoPlayer(
    player: ExoPlayer,
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    qualityLabels: List<String> = emptyList(),
    selectedQuality: Int = 0,
    onQualitySelected: (Int) -> Unit = {},
    errorMessage: String? = null,
    onRetry: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val ui = remember(player) { PlayerUi(player) }
    val lifecycleOwner = LocalLifecycleOwner.current
    val enclosingWindow = (LocalView.current.parent as? DialogWindowProvider)?.window

    DisposableEffect(ui) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) { ui.isPlaying = isPlaying }
            override fun onPlaybackStateChanged(playbackState: Int) {
                ui.buffering = playbackState == Player.STATE_BUFFERING
            }
            override fun onTracksChanged(tracks: Tracks) { ui.tracks = tracks }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }

    LaunchedEffect(ui) {
        while (isActive) {
            ui.position = player.currentPosition.coerceAtLeast(0L)
            ui.duration = player.duration.takeIf { it > 0L } ?: 0L
            delay(1_000L)
        }
    }

    LaunchedEffect(ui.tick, ui.isPlaying) {
        ui.controlsVisible = true
        if (ui.isPlaying) {
            delay(CONTROLS_HIDE_MS)
            ui.controlsVisible = false
        }
    }

    DisposableEffect(lifecycleOwner, ui) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) player.pause()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    BackHandler(onBack = onBack)

    val content: @Composable (Window?) -> Unit = { window ->
        FullscreenEffects(activity, window)
        PlayerContent(
            ui = ui,
            title = title,
            onBack = onBack,
            qualityLabels = qualityLabels,
            selectedQuality = selectedQuality,
            onQualitySelected = onQualitySelected,
            errorMessage = errorMessage,
            onRetry = onRetry,
            modifier = modifier
        )
    }

    // DownloadsScreen already hosts local playback in a full-screen Dialog. Creating a second Dialog
    // here can leave the child window at its pre-rotation width (the right-half picture in the report).
    if (enclosingWindow != null) {
        content(enclosingWindow)
    } else {
        Dialog(
            onDismissRequest = onBack,
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            val window = (LocalView.current.parent as? DialogWindowProvider)?.window
            content(window)
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun PlayerContent(
    ui: PlayerUi,
    title: String,
    onBack: () -> Unit,
    qualityLabels: List<String>,
    selectedQuality: Int,
    onQualitySelected: (Int) -> Unit,
    errorMessage: String?,
    onRetry: (() -> Unit)?,
    modifier: Modifier
) {
    var showSettings by remember { mutableStateOf(false) }
    val resizeMode = if (ui.fill) AspectRatioFrameLayout.RESIZE_MODE_ZOOM else AspectRatioFrameLayout.RESIZE_MODE_FIT
    val clock = rememberClock()

    Box(modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { context ->
                (android.view.LayoutInflater.from(context)
                    .inflate(R.layout.view_player_surface, null) as PlayerView).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    player = ui.player
                    setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FIT)
                    useController = false
                }
            },
            update = { view ->
                if (view.player !== ui.player) view.player = ui.player
                view.setResizeMode(resizeMode)
                view.keepScreenOn = ui.isPlaying
                view.requestLayout()
            },
            modifier = Modifier.fillMaxSize()
        )

        Box(
            Modifier.fillMaxSize().clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) { if (ui.controlsVisible) ui.controlsVisible = false else ui.touch() }
        )

        if (ui.buffering && errorMessage == null) {
            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.Center).size(46.dp),
                color = Accent,
                strokeWidth = 3.dp
            )
        }

        when {
            errorMessage != null -> ErrorOverlay(errorMessage, onBack, onRetry)
            ui.locked -> if (ui.controlsVisible) {
                IconButton(
                    onClick = { ui.locked = false; ui.touch() },
                    modifier = Modifier.align(Alignment.CenterEnd).padding(end = 20.dp)
                ) { Icon(Icons.Filled.Lock, "إلغاء القفل", tint = Color.White) }
            }
            ui.controlsVisible -> Box(Modifier.fillMaxSize().background(Overlay)) {
                TopBar(title, clock, ui, onBack) { showSettings = true; ui.touch() }
                IconButton(
                    onClick = { ui.locked = true; ui.touch() },
                    modifier = Modifier.align(Alignment.CenterEnd).padding(end = 16.dp)
                ) { Icon(Icons.Filled.LockOpen, "قفل الشاشة", tint = Color.White) }
                BottomBar(ui, qualityLabels, selectedQuality) { showSettings = true; ui.touch() }
            }
        }
    }

    if (showSettings) {
        SettingsDialog(
            ui = ui,
            qualityLabels = qualityLabels,
            selectedQuality = selectedQuality,
            onQualitySelected = onQualitySelected,
            onDismiss = { showSettings = false }
        )
    }
}

@Composable
private fun BoxScope.TopBar(
    title: String,
    clock: String,
    ui: PlayerUi,
    onBack: () -> Unit,
    onSettings: () -> Unit
) {
    Row(
        Modifier.align(Alignment.TopStart).fillMaxWidth().statusBarsPadding()
            .padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, "رجوع", tint = Color.White) }
        Text(
            title,
            Modifier.weight(1f).padding(horizontal = 4.dp),
            color = Color.White,
            fontWeight = FontWeight.SemiBold,
            fontSize = 15.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(clock, color = Color.White, fontSize = 14.sp)
        IconButton(onClick = { ui.fill = !ui.fill; ui.touch() }) {
            Icon(
                if (ui.fill) Icons.Filled.FullscreenExit else Icons.Filled.Fullscreen,
                contentDescription = if (ui.fill) "إظهار كامل الصورة" else "ملء الشاشة",
                tint = Color.White
            )
        }
        IconButton(onClick = onSettings) { Icon(Icons.Filled.MoreHoriz, "الإعدادات", tint = Color.White) }
    }
}

@Composable
private fun BoxScope.BottomBar(
    ui: PlayerUi,
    qualityLabels: List<String>,
    selectedQuality: Int,
    onSettings: () -> Unit
) {
    val max = ui.duration.coerceAtLeast(1L).toFloat()
    Column(
        Modifier.align(Alignment.BottomCenter).fillMaxWidth().navigationBarsPadding()
            .padding(horizontal = 20.dp, vertical = 8.dp)
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                "${formatTime(ui.position)} / ${if (ui.duration > 0) formatTime(ui.duration) else "--:--"}",
                color = Color.White,
                fontSize = 12.sp
            )
            qualityLabels.getOrNull(selectedQuality)?.let {
                Text(it, color = Color.White, fontSize = 12.sp, modifier = Modifier.clickable(onClick = onSettings))
            }
        }
        Slider(
            value = ui.position.coerceIn(0L, ui.duration.coerceAtLeast(1L)).toFloat(),
            onValueChange = { ui.position = it.toLong() },
            onValueChangeFinished = { ui.player.seekTo(ui.position); ui.touch() },
            valueRange = 0f..max,
            enabled = ui.duration > 0,
            colors = SliderDefaults.colors(
                thumbColor = Color.White,
                activeTrackColor = Color.White,
                inactiveTrackColor = Color.White.copy(alpha = 0.4f)
            )
        )
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onSettings) {
                Icon(Icons.Filled.MoreHoriz, "الترجمة والصوت", tint = Color.White)
            }
            Spacer(Modifier.weight(1f))
            IconButton(onClick = { ui.player.seekBack(); ui.touch() }) {
                Icon(Icons.Filled.Replay10, "تأخير 10 ثوانٍ", tint = Color.White, modifier = Modifier.size(34.dp))
            }
            IconButton(onClick = { ui.player.seekForward(); ui.touch() }) {
                Icon(Icons.Filled.Forward10, "تقديم 10 ثوانٍ", tint = Color.White, modifier = Modifier.size(34.dp))
            }
            IconButton(onClick = { ui.togglePlay(); ui.touch() }) {
                Icon(
                    if (ui.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                    if (ui.isPlaying) "إيقاف مؤقت" else "تشغيل",
                    tint = Color.White,
                    modifier = Modifier.size(40.dp)
                )
            }
        }
    }
}

@Composable
private fun ErrorOverlay(message: String, onBack: () -> Unit, onRetry: (() -> Unit)?) {
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.88f))) {
        IconButton(onClick = onBack, modifier = Modifier.align(Alignment.TopStart).statusBarsPadding().padding(6.dp)) {
            Icon(Icons.Filled.ArrowBack, "رجوع", tint = Color.White)
        }
        Column(
            Modifier.align(Alignment.Center).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(message, color = Color.White, textAlign = TextAlign.Center, fontSize = 15.sp)
            if (onRetry != null) {
                Spacer(Modifier.height(16.dp))
                Button(onClick = onRetry) { Text("إعادة المحاولة") }
            }
        }
    }
}

@Composable
private fun SettingsDialog(
    ui: PlayerUi,
    qualityLabels: List<String>,
    selectedQuality: Int,
    onQualitySelected: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    val options = remember(ui.tracks, ui.player) { trackOptions(ui.player, ui.tracks) }
    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(16.dp), color = Color(0xFF1C1C1E), contentColor = Color.White) {
            Column(Modifier.padding(16.dp)) {
                if (qualityLabels.size > 1) {
                    Text("الجودة", color = Accent, fontWeight = FontWeight.Bold)
                    qualityLabels.forEachIndexed { index, label ->
                        OptionRow(label, index == selectedQuality) { onQualitySelected(index); onDismiss() }
                    }
                }
                if (options.isNotEmpty()) {
                    Text("الصوت والترجمة", color = Accent, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp))
                    options.forEach { option -> OptionRow(option.label, option.selected) { option.apply(ui.player); ui.touch() } }
                }
            }
        }
    }
}

@Composable
private fun OptionRow(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, Modifier.weight(1f), color = if (selected) Accent else Color.White)
        if (selected) Icon(Icons.Filled.Check, null, tint = Accent)
    }
}

private fun trackOptions(player: ExoPlayer, tracks: Tracks): List<TrackOption> {
    val options = mutableListOf<TrackOption>()
    for (group in tracks.groups) {
        if (group.type != C.TRACK_TYPE_TEXT && group.type != C.TRACK_TYPE_AUDIO) continue
        for (index in 0 until group.length) {
            if (!group.isTrackSupported(index)) continue
            val format = group.getTrackFormat(index)
            val label = format.label
                ?: format.language?.let { Locale(it).getDisplayLanguage(Locale("ar")) }?.takeIf(String::isNotBlank)
                ?: "مسار ${index + 1}"
            val type = group.type
            options += TrackOption(label, group.isTrackSelected(index)) { p ->
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index))
                    .setTrackTypeDisabled(type, false)
                    .build()
            }
        }
    }
    return options
}

/** Sets the orientation before the dialog's final layout and remeasures after rotation/cutout changes. */
@Composable
private fun FullscreenEffects(activity: Activity?, window: Window?) {
    DisposableEffect(activity, window) {
        val previous = activity?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        window?.let { w ->
            w.setBackgroundDrawable(ColorDrawable(android.graphics.Color.BLACK))
            w.setDimAmount(0f)
            WindowCompat.setDecorFitsSystemWindows(w, false)
            applyFullWindow(w)
            WindowInsetsControllerCompat(w, w.decorView).apply {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsetsCompat.Type.systemBars())
            }
        }
        onDispose {
            activity?.requestedOrientation = previous
            window?.let { w ->
                WindowCompat.setDecorFitsSystemWindows(w, true)
                WindowInsetsControllerCompat(w, w.decorView).show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }
    LaunchedEffect(window) {
        val w = window ?: return@LaunchedEffect
        repeat(8) {
            applyFullWindow(w)
            delay(200L)
        }
    }
}

private fun applyFullWindow(window: Window) {
    val attrs = window.attributes
    attrs.width = ViewGroup.LayoutParams.MATCH_PARENT
    attrs.height = ViewGroup.LayoutParams.MATCH_PARENT
    attrs.gravity = Gravity.FILL
    attrs.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
    window.attributes = attrs
    window.decorView.requestLayout()
    window.decorView.post { window.decorView.requestLayout() }
}

@Composable
private fun rememberClock(): String {
    var now by remember { mutableStateOf(formatClock()) }
    LaunchedEffect(Unit) {
        while (isActive) {
            now = formatClock()
            delay(10_000L)
        }
    }
    return now
}

private fun formatClock(): String = SimpleDateFormat("HH:mm", Locale.US).format(Date())

private fun formatTime(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0L)
    val hours = total / 3600
    val minutes = (total % 3600) / 60
    val seconds = total % 60
    return if (hours > 0) String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    else String.format(Locale.US, "%d:%02d", minutes, seconds)
}

private fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
