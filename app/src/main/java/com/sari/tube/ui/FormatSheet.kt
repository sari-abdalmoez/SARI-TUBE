package com.sari.tube.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sari.tube.engine.MediaFormats
import com.sari.tube.engine.MediaOption
import kotlinx.coroutines.CancellationException
import java.util.Locale

/** Fast local choices render immediately; exhaustive format extraction starts only when expanded. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FormatSheet(url: String, onDismiss: () -> Unit, onConfirm: (MediaOption) -> Unit, modifier: Modifier = Modifier) {
    val quick = remember(url) {
        listOf(
            MediaOption("audio_fast", "سريع", true, null, "bestaudio[ext=m4a]/bestaudio"),
            MediaOption("audio_mp3", "تنزيل MP3 الكلاسيكي", true, null, "mp3:bestaudio/best"),
            MediaOption("v480", "سريع (480p)", false, null, "b[height<=480][ext=mp4]/bv*[height<=480]+ba/b[height<=480]"),
            MediaOption("v720", "جودة عالية (720p)", false, null, "b[height<=720][ext=mp4]/bv*[height<=720]+ba/b[height<=720]")
        )
    }
    var selected by remember(url) { mutableStateOf(quick.last()) }
    var expanded by remember(url) { mutableStateOf(false) }
    var loading by remember(url) { mutableStateOf(false) }
    var error by remember(url) { mutableStateOf<String?>(null) }
    var options by remember(url) { mutableStateOf(quick) }
    var refresh by remember(url) { mutableStateOf(0) }

    LaunchedEffect(url, expanded, refresh) {
        if (!expanded) return@LaunchedEffect
        loading = true
        error = null
        try {
            val fetched = MediaFormats.fetch(url)
            options = mergeQuick(quick, fetched)
            selected = options.firstOrNull { it.id == selected.id } ?: options.firstOrNull { it.id == "v720" } ?: options.first()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: "تعذّر جلب التنسيقات"
        } finally {
            loading = false
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Color(0xFF171717)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 20.dp)) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Box(Modifier.padding(bottom = 10.dp).height(4.dp).fillMaxWidth(0.16f).clip(RoundedCornerShape(8.dp)).background(Color.DarkGray))
            }
            Text("تنزيل", fontWeight = FontWeight.Bold, fontSize = 21.sp, color = Color.White)
            Spacer(Modifier.height(12.dp))

            LazyColumn(modifier = Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                item { SectionLabel("الموسيقى") }
                items(options.filter { it.isAudio && (expanded || it.id == "audio_fast" || it.id == "audio_mp3") }, key = { it.id }) { option ->
                    OptionRow(option, option == selected) { selected = option }
                }
                item { SectionLabel("فيديو") }
                items(options.filter { !it.isAudio && (expanded || it.id == "v480" || it.id == "v720") }, key = { it.id }) { option ->
                    OptionRow(option, option == selected) { selected = option }
                }
                item {
                    Row(Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(if (expanded) "إخفاء التنسيقات" else "< الكل", color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 8.dp))
                        Spacer(Modifier.weight(1f))
                        Text("المزيد من التنسيقات", color = Color.White, fontSize = 15.sp)
                    }
                }
            }
            if (loading) Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 6.dp)) {
                CircularProgressIndicator(modifier = Modifier.height(16.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.primary)
                Text(" جارٍ تحميل التنسيقات…", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
            }
            error?.let {
                Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                Text("إعادة المحاولة", color = MaterialTheme.colorScheme.primary, modifier = Modifier.clickable { refresh++ }.padding(vertical = 4.dp))
            }
            Spacer(Modifier.height(12.dp))
            GradientAction("تنزيل", true) { onConfirm(selected) }
        }
    }
}

private fun mergeQuick(quick: List<MediaOption>, fetched: List<MediaOption>): List<MediaOption> {
    val audio = fetched.filter { it.isAudio }
    val video = fetched.filterNot { it.isAudio }
    val fast = quick[0].copy(sizeBytes = audio.firstOrNull { it.id == "audio_fast" }?.sizeBytes)
    val mp3 = quick[1].copy(sizeBytes = audio.firstOrNull { it.id == "audio_mp3" }?.sizeBytes)
    val v480 = quick[2].copy(sizeBytes = video.firstOrNull { it.id == "v480" }?.sizeBytes)
    val v720 = quick[3].copy(sizeBytes = video.firstOrNull { it.id == "v720" }?.sizeBytes)
    return listOf(fast, mp3, v480, v720) + audio.filter { it.id != "audio_fast" && it.id != "audio_mp3" } + video.filter { it.id != "v480" && it.id != "v720" }
}

@Composable
private fun SectionLabel(text: String) {
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp, modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
}

@Composable
private fun OptionRow(option: MediaOption, selected: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected = selected, onClick = onClick)
        Icon(if (option.isAudio) Icons.Filled.MusicNote else Icons.Filled.VideoLibrary, contentDescription = null, tint = Color.White, modifier = Modifier.padding(horizontal = 12.dp))
        Text(option.label, color = Color.White, fontSize = 15.sp, modifier = Modifier.weight(1f))
        Text(formatSize(option.sizeBytes), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        if (!option.isAudio) Icon(Icons.Filled.PlayArrow, contentDescription = null, tint = Color.White)
    }
}

@Composable
private fun GradientAction(text: String, enabled: Boolean, onClick: () -> Unit) {
    Box(Modifier.fillMaxWidth().height(56.dp).alpha(if (enabled) 1f else 0.4f).clip(RoundedCornerShape(28.dp)).background(Brush.horizontalGradient(listOf(Color(0xFFFFD21F), Color(0xFFFFC400)))).clickable(enabled = enabled, onClick = onClick), contentAlignment = Alignment.Center) {
        Text(text, color = Color(0xFF141414), fontWeight = FontWeight.Bold, fontSize = 18.sp)
    }
}

private fun formatSize(bytes: Long?): String = when {
    bytes == null -> ""
    bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
    bytes >= 1024L -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
    else -> "$bytes B"
}
