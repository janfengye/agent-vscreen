package com.kilon.agentvscreen.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.kilon.agentvscreen.BuildConfig
import com.kilon.agentvscreen.S
import com.kilon.agentvscreen.core.BackgroundOperation
import com.kilon.agentvscreen.host.Downloads
import com.kilon.agentvscreen.host.UpdateFile
import com.kilon.agentvscreen.host.Updates
import com.kilon.agentvscreen.tr
import kotlinx.coroutines.flow.MutableStateFlow
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.overlay.OverlayBottomSheet
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** The home page and Settings open the same sheet, hosted in [AppRoot]. */
internal object UpdateSheetHost { val open = MutableStateFlow(false) }

private fun titleOf(r: Updates.Release) = tr(S.settings_new_version, r.version)

/** Home: a newer version, until it is installed or skipped; a download shows here also when the sheet is closed. */
@Composable
internal fun UpdateRow() {
    val newer by Updates.newer.collectAsState()
    val skipped by Updates.skipped.collectAsState()
    val ctx = LocalContext.current
    val r = newer
    val file = downloadState(r?.let(UpdateFile::idOf))
    AnimatedVisibility(r != null && (r.version != skipped || file != null)) {
        if (r != null) Card(Modifier.padding(horizontal = 12.dp, vertical = 6.dp).fillMaxWidth(), insideMargin = PaddingValues(0.dp)) {
            ArrowPreference(
                title = titleOf(r),
                startAction = { SettingsIconBadge(Icons.Outlined.SystemUpdate) },
                endActions = {
                    val short = file?.short()
                    if (short != null) Value(short)
                    else Value(tr(if (file is Downloads.State.Done) S.update_install else S.update_now), MiuixTheme.colorScheme.primary)
                },
                onClick = { UpdateSheetHost.open.value = true; Updates.looked(ctx) },
            )
        }
    }
}

@Composable
internal fun UpdateSheet() {
    val open by UpdateSheetHost.open.collectAsState()
    val newer by Updates.newer.collectAsState()
    UpdateSheet(open && newer != null, newer, downloadState(newer?.let(UpdateFile::idOf))) { UpdateSheetHost.open.value = false }
}

@Composable
internal fun UpdateSheet(show: Boolean, newer: Updates.Release?, file: Downloads.State?, close: () -> Unit) {
    // What was shown last stays while the sheet slides away.
    var last by remember { mutableStateOf(newer) }
    if (newer != null) last = newer
    val r = last
    val ctx = LocalContext.current
    // Reading the notes takes as long as getting a connection does: have one stand when they tap Update.
    DisposableEffect(show, r?.version) {
        if (show && r?.apk != null) Downloads.prepare(ctx, UpdateFile(r))
        onDispose { if (r != null) Downloads.letGo(UpdateFile.idOf(r)) }
    }
    OverlayBottomSheet(show = show && r != null, title = r?.let(::titleOf).orEmpty(), onDismissRequest = close) {
        if (r != null) Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
            Text(if (r.size > 0L) tr(S.update_current_and_size, BuildConfig.VERSION_NAME, mb(r.size)) else tr(S.settings_current_version, BuildConfig.VERSION_NAME),
                fontSize = 13.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, modifier = Modifier.padding(bottom = 10.dp))
            Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                if (r.notes.isNotBlank()) MarkdownText(r.notes.take(12_000))
            }
            Column(Modifier.fillMaxWidth().padding(top = 14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) { Actions(r, file, close) }
        }
    }
}

@Composable
private fun Actions(r: Updates.Release, file: Downloads.State?, close: () -> Unit) {
    val ctx = LocalContext.current
    val front = LocalLifecycleOwner.current.lifecycle
    fun browser() { MainDisplay.start(ctx, Intent(Intent.ACTION_VIEW, Uri.parse(r.page))); close() }
    // Tapping Update means to install it: no second tap, unless they have left or that would cut a running task short.
    var asked by remember(r.version) { mutableStateOf(false) }
    fun load() { asked = true; Downloads.start(ctx, UpdateFile(r)) }
    fun install() { asked = false; MainDisplay.start(ctx, UpdateFile.installer(ctx, r)) }
    LaunchedEffect(file) { if (asked && file is Downloads.State.Done && front.currentState.isAtLeast(Lifecycle.State.RESUMED) && !BackgroundOperation.agentTurnActive()) install() }
    val done = file is Downloads.State.Done
    val failed = file is Downloads.State.Failed
    if (file != null) DownloadBar(file)
    if (failed && r.apk != null) LinkButton(onClick = ::browser, compact = true) { Text(tr(S.update_in_browser)) }
    if (done && BackgroundOperation.agentTurnActive()) Text(tr(S.update_interrupts_task), fontSize = 14.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        val half = Modifier.weight(1f)
        if (file?.running == true) {
            SoftButton(onClick = { Downloads.cancel(UpdateFile.idOf(r)) }, modifier = half) { Text(tr(S.app_picker_cancel)) }
            PrimaryButton(onClick = close, modifier = half) { Text(tr(S.download_in_background), color = MiuixTheme.colorScheme.onPrimary) }
        } else {
            SoftButton(onClick = { Updates.skip(ctx, r.version); close() }, modifier = half) { Text(tr(S.update_skip)) }
            PrimaryButton(onClick = when { done -> ::install; r.apk != null -> ::load; else -> ::browser }, modifier = half) {
                Text(tr(when { done -> S.update_install; r.apk == null -> S.update_in_browser; failed -> S.live_help_try_again; else -> S.update_now }), color = MiuixTheme.colorScheme.onPrimary)
            }
        }
    }
}
