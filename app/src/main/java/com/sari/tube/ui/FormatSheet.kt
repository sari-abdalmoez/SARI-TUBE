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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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

/** Download options are usable immediately; detailed format metadata fills in asynchronously. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FormatSheet(
    url: String,
    onDismiss: () -> Unit,
    onConfirm: (MediaOption) -> Unit,
    modifier: Modifier = Modifier
) {
    val quickOptions = remember(url) {
        listOf(
            MediaOption("audio_fast", "سريع · M4A", true, null, "bestaudio[ext=m4a]/bestaudio"),
            MediaOption("audio_mp3", "تنزيل MP3 الكلاسيكي", true, null, "mp3:bestaudio/best"),
            MediaOption("v480", "سريع (480p)", false, null, "b[height<=480][ext=mp4]/bv*[height<=480]+ba/b[height<=480]"),
            MediaOption("v720", "جودة عالية (720p)", false, null, "b[height<=720][ext=mp4]/bv*[height<=720]+ba/b[height<=720]")
        )
    }
    var loading by remember(url) { mutableStateOf(true) }
    var errorMsg by remember(url) { mutableStateOf<String?>(null) }
    var options by remember(url) { mutableStateOf(quickOptions) }
    var selected by remember(url) { mutableStateOf(quickOptions.first { it.id == "v720" }) }
    var attempt by remember(url) { mutableStateOf(0) }
    var expanded by remember(url) { mutableStateOf(false) }

    LaunchedEffect(url, attempt) {
        loading = true
        errorMsg = null
        try {
            val fetched = MediaFormats.fetch(url)
            options = mergePrimaryOptions(quickOptions, fetched)
            selected = options.firstOrNull { it.id == "v720" } ?: options.firstOrNull()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            errorMsg = e.message ?: "تعذّر جلب التنسيقات"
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
            Spacer(Modifier.height(16.dp))

            LazyColumn(
                modifier = Modifier.weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                item { SectionLabel("الموسيقى") }
                items(options.filter { it.isAudio && (expanded || it.id == "audio_fast" || it.id == "audio_mp3") }, key = { it.id }) { option ->
                    OptionRow(option, option == selected) { selected = option }
                }
                if (options.count { it.isAudio } > 2) {
                    item {
                        TextButton(onClick = { expanded = !expanded }) {
                            Text(if (expanded) "إخفاء التنسيقات الأخرى" else "عرض كل التنسيقات الصوتية", color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
                item { SectionLabel("فيديو") }
                val videoOptions = options.filterNot { it.isAudio }
                items(videoOptions.filter { expanded || it.id == "v480" || it.id == "v720" }, key = { it.id }) { option ->
                    OptionRow(option, option == selected) { selected = option }
                }
                if (videoOptions.size > 2) {
                    item {
                        TextButton(onClick = { expanded = !expanded }) {
                            Text(if (expanded) "إخفاء التنسيقات الأخرى" else "المزيد من التنسيقات", color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }

            if (loading) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 6.dp)) {
                    CircularProgressIndicator(modifier = Modifier.height(16.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.primary)
                    Text(" جارٍ تحميل التنسيقات الإضافية…", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                }
            }
            errorMsg?.let { message ->
                Text(message, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                TextButton(onClick = { attempt++ }) { Text("إعادة المحاولة", color = MaterialTheme.colorScheme.primary) }
            }
            Spacer(Modifier.height(10.dp))
            GradientAction("ابدأ التنزيل", selected != null) { selected?.let(onConfirm) }
        }
    }
}

private fun mergePrimaryOptions(primary: List<MediaOption>, fetched: List<MediaOption>): List<MediaOption> {
    val byId = fetched.associateBy { it.id }
    val audio = fetched.filter { it.isAudio }
    val fast = audio.firstOrNull { it.id == "audio_fast" } ?: primary.first { it.id == "audio_fast" }
    val mp3 = audio.firstOrNull { it.id == "audio_mp3" } ?: primary.first { it.id == "audio_mp3" }
    val audioOther = audio.filterNot { it.id == "audio_fast" || it.id == "audio_mp3" }
    val video = fetched.filterNot { it.isAudio }
    val v480 = video.firstOrNull { it.id == "v480" } ?: primary.first { it.id == "v480" }
    val v720 = video.firstOrNull { it.id == "v720" } ?: primary.first { it.id == "v720" }
    val otherVideo = video.filterNot { it.id == "v480" || it.id == "v720" }
    return listOf(fast, mp3) + audioOther + listOf(v480, v720) + otherVideo
}

@Composable
private fun SectionLabel(text: String) {
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp, modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
}

@Composable
private fun OptionRow(option: MediaOption, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Text(option.label, color = Color.White, fontSize = 15.sp, modifier = Modifier.weight(1f).padding(start = 8.dp))
        Text(formatSize(option.sizeBytes), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
    }
}

@Composable
private fun GradientAction(text: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.fillMaxWidth().height(56.dp).alpha(if (enabled) 1f else 0.4f)
            .clip(RoundedCornerShape(28.dp))
            .background(Brush.horizontalGradient(listOf(Color(0xFFFFC53D), Color(0xFFFFC53D))))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(text, color = Color(0xFF141414), fontWeight = FontWeight.Bold, fontSize = 18.sp)
    }
}

private fun formatSize(bytes: Long?): String = when {
    bytes == null -> ""
    bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
    bytes >= 1024L -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
    else -> "$bytes B"
}
