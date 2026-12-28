package com.kilon.agentvscreen.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CropFree
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kilon.agentvscreen.S
import com.kilon.agentvscreen.core.DetectorModels
import com.kilon.agentvscreen.host.Storage
import com.kilon.agentvscreen.host.Storage.Kind
import com.kilon.agentvscreen.live.LivePrefs
import com.kilon.agentvscreen.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** The three groups of the page, each with its colour in the bar. */
private class Part(val title: Int, val color: Color, val kinds: List<Kind>)

private val PARTS = listOf(
    Part(S.storage_cache, Palette.brand, Storage.CACHE),
    Part(S.storage_models, Palette.standby, listOf(Kind.MODEL)),
    Part(S.storage_records, Palette.takeover, listOf(Kind.TASKS, Kind.LIVE, Kind.LOGS)),
)

@Composable
private fun icon(k: Kind): ImageVector = when (k) {
    Kind.TEMPORARY -> Icons.Outlined.PhotoLibrary
    Kind.UPDATE -> Icons.Outlined.SystemUpdate
    Kind.MODEL -> Icons.Outlined.CropFree
    Kind.TASKS -> Icons.Outlined.History
    Kind.LIVE -> LiveIcon
    Kind.LOGS -> Icons.Outlined.Description
}

/** Less than this reads 0.0 and is not worth a tap. */
private const val NOTHING = 52_429L

internal fun sizeText(bytes: Long): String = if (bytes < NOTHING) "0 MB" else "${mb(bytes)} MB"

/** Settings › Storage: what the app keeps that may go, by kind, and a tap to let it go. */
@Composable
fun StoragePage() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var tick by remember { mutableIntStateOf(0) }
    var sizes by remember { mutableStateOf<Map<Kind, Long>?>(null) }
    var ask by remember { mutableStateOf<Kind?>(null) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(tick) { sizes = withContext(Dispatchers.IO) { Storage.sizes(ctx) } }
    fun of(kinds: List<Kind>) = kinds.sumOf { sizes?.get(it) ?: 0L }
    fun clear(kinds: List<Kind>) {
        if (busy) return
        busy = true
        scope.launch {
            withContext(Dispatchers.IO) { kinds.forEach { Storage.clear(ctx, it) } }
            busy = false; tick++
        }
    }
    @Composable fun name(k: Kind) = when (k) {
        Kind.TEMPORARY -> tr(S.storage_temporary)
        Kind.UPDATE -> tr(S.storage_update)
        Kind.MODEL -> tr(S.detector_icon_without_text_detection)
        Kind.TASKS -> tr(S.records_tasks)
        Kind.LIVE -> remember { LivePrefs.provider(ctx).title }
        Kind.LOGS -> tr(S.storage_logs)
    }

    MiuixPage(title = tr(S.storage_title)) {
        Group(padded = true) { Total(sizes != null, PARTS.map { it to of(it.kinds) }, !busy && of(Storage.CACHE) >= NOTHING) { clear(Storage.CACHE) } }
        PARTS.forEach { part ->
            Group(tr(part.title)) {
                part.kinds.forEach { k ->
                    val load = if (k == Kind.MODEL) downloadState(DetectorModels.Large.id) else null
                    LaunchedEffect(load?.running) { if (load != null) tick++ }
                    val size = sizes?.get(k) ?: 0L
                    ArrowPreference(
                        title = name(k),
                        startAction = { SettingsIconBadge(icon(k)) },
                        endActions = { Value(load?.short() ?: if (sizes == null) "…" else sizeText(size)) },
                        enabled = !busy && size >= NOTHING,
                        onClick = { ask = k },
                    )
                }
            }
        }
    }
    ask?.let { k ->
        GlassDialog(
            onDismissRequest = { ask = null },
            title = { DialogTitle(tr(S.storage_clear_one, name(k))) },
            text = when (k) {
                Kind.TASKS, Kind.LIVE, Kind.LOGS -> { { Text(tr(S.records_this_cannot_be_undone)) } }
                Kind.MODEL -> { { Text(tr(S.storage_model_after)) } }
                else -> null
            },
            confirmButton = { LinkButton(onClick = { ask = null; clear(listOf(k)) }) { Text(tr(S.storage_clear), color = Palette.stopped) } },
            dismissButton = { LinkButton(onClick = { ask = null }) { Text(tr(S.app_picker_cancel)) } },
        )
    }
}

/** How much there is, what of, and the one button that costs nothing. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ColumnScope.Total(read: Boolean, parts: List<Pair<Part, Long>>, enabled: Boolean, clear: () -> Unit) {
    val c = MiuixTheme.colorScheme
    val all = parts.sumOf { it.second }
    Row(verticalAlignment = Alignment.Bottom) {
        Text(if (!read) "…" else if (all < NOTHING) "0" else mb(all), fontSize = 38.sp, fontWeight = FontWeight.SemiBold)
        Text("MB", fontSize = 16.sp, color = c.onSurfaceVariantSummary, modifier = Modifier.padding(start = 6.dp, bottom = 7.dp))
    }
    Row(Modifier.fillMaxWidth().height(10.dp).clip(CircleShape).background(c.onSurface.copy(alpha = 0.07f)), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        parts.forEach { (part, size) ->
            val share by animateFloatAsState(if (all < NOTHING) 0f else size.toFloat() / all, tween(if (animateLook) 400 else 0), label = "share")
            // A weight must be above nothing.
            if (share > 0.004f) Box(Modifier.weight(share).fillMaxHeight().background(part.color))
        }
        if (all < NOTHING) Box(Modifier.weight(1f))
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        parts.forEach { (part, size) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).clip(RoundedCornerShape(4.dp)).background(part.color))
                Text("${tr(part.title)} ${if (read) sizeText(size) else "…"}", fontSize = 13.sp, color = c.onSurfaceVariantSummary, modifier = Modifier.padding(start = 6.dp))
            }
        }
    }
    SoftButton(onClick = clear, modifier = Modifier.fillMaxWidth().padding(top = 4.dp), enabled = enabled) { Text(tr(S.storage_clear_cache), color = if (enabled) c.primary else c.onSurfaceVariantSummary) }
}
