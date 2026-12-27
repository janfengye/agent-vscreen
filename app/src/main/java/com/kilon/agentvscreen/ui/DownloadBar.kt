package com.kilon.agentvscreen.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kilon.agentvscreen.I18n
import com.kilon.agentvscreen.S
import com.kilon.agentvscreen.host.Downloads
import com.kilon.agentvscreen.tr
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Megabytes with one decimal, written as the app's language does. */
internal fun mb(bytes: Long): String = String.format(I18n.locale, "%.1f", bytes / 1_048_576.0)

@Composable
internal fun downloadState(id: String?): Downloads.State? {
    val all by Downloads.states.collectAsState()
    return all[id]
}

/** At the end of a row: how far it is. */
internal fun Downloads.State.short(): String? = when (this) {
    is Downloads.State.Loading -> if (total > 0L) "${got * 100 / total}%" else "${mb(got)} MB"
    is Downloads.State.Connecting -> tr(S.live_connecting)
    is Downloads.State.Checking -> tr(S.update_verifying)
    else -> null
}

/** A download while it runs, or why it did not finish. The same for everything the app downloads. */
@Composable
internal fun DownloadBar(state: Downloads.State) {
    if (state is Downloads.State.Failed) {
        Text(state.why, fontSize = 14.sp, lineHeight = 20.sp, color = MiuixTheme.colorScheme.error)
        return
    }
    if (!state.running) return
    val c = MiuixTheme.colorScheme
    val loading = state as? Downloads.State.Loading
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (loading != null && loading.total > 0L) {
            // The network gives in bursts, some 300 ms apart; a glide longer than that reads as one movement.
            val at by animateFloatAsState(loading.got.toFloat() / loading.total, tween(500, easing = LinearEasing), label = "download")
            LinearProgressIndicator(progress = at, modifier = Modifier.fillMaxWidth())
        } else LinearProgressIndicator(progress = if (animateLook) null else 0f, modifier = Modifier.fillMaxWidth())
        Row(Modifier.fillMaxWidth()) {
            Text(if (loading != null) tr(S.update_progress, mb(loading.got), if (loading.total > 0L) mb(loading.total) else "…") else state.short().orEmpty(),
                fontSize = 14.sp, color = c.onSurfaceVariantSummary, modifier = Modifier.weight(1f))
            if (loading != null && loading.perSecond > 0L) Text("${mb(loading.perSecond)} MB/s", fontSize = 14.sp, color = c.onSurfaceVariantSummary)
        }
    }
}
