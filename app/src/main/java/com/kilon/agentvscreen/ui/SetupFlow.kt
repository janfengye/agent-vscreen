package com.kilon.agentvscreen.ui

import com.kilon.agentvscreen.S
import top.yukonga.miuix.kmp.basic.Text
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccessibilityNew
import androidx.compose.material.icons.outlined.BatterySaver
import androidx.compose.material.icons.outlined.CropFree
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.PictureInPictureAlt
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.SettingsApplications
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kilon.agentvscreen.host.Liveness
import com.kilon.agentvscreen.host.Setup
import com.kilon.agentvscreen.host.ShizukuManager
import com.kilon.agentvscreen.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.theme.MiuixTheme

/*
 * 1.4 首次配置: one step per screen. The step says what it is for and has one action; optional steps can be
 * skipped; the full list stays below so nothing is hidden. Finished steps drop out by themselves (polled every 2 s).
 */

private val OPTIONAL = setOf("accessibility", "vendor_bg", "detector")

private fun setupIcon(key: String) = when (key) {
    "privilege" -> Icons.Outlined.Key
    "overlay" -> Icons.Outlined.PictureInPictureAlt
    "accessibility" -> Icons.Outlined.AccessibilityNew
    "notifications" -> Icons.Outlined.NotificationsActive
    "battery" -> Icons.Outlined.BatterySaver
    "vendor_bg" -> Icons.Outlined.SettingsApplications
    "detector" -> Icons.Outlined.CropFree
    else -> Icons.Outlined.Settings
}

@Composable
fun SetupFlowPage() {
    val ctx = LocalContext.current
    val app = LocalApp.current
    val host = LocalHost.current
    val nav = LocalNav.current
    val scope = rememberCoroutineScope()
    val sh by ShizukuManager.snapshot.collectAsState()
    val pv by com.kilon.agentvscreen.host.Privileged.snapshot.collectAsState()
    val rootPhase by com.kilon.agentvscreen.host.RootBackend.phaseFlow.collectAsState()
    val root = pv.via == com.kilon.agentvscreen.host.Privileged.Via.ROOT
    val suVisible = remember { com.kilon.agentvscreen.host.RootBackend.suVisible() }
    val api37Plus = android.os.Build.VERSION.SDK_INT >= 37
    val skipped = remember { mutableStateListOf<String>() }
    var busy by remember { mutableStateOf(false) }
    var log by remember { mutableStateOf(emptyList<String>()) }
    val items = app.items
    var revisitDetector by remember { mutableStateOf(false) }
    val step = items.firstOrNull { (!it.ok && it.key !in skipped) || (revisitDetector && it.key == "detector") }
    fun refresh() = scope.launch { app.items = withContext(Dispatchers.IO) { runCatching { Setup.check(ctx) }.getOrDefault(app.items) } }
    LaunchedEffect(sh, pv, rootPhase) { refresh() }
    fun choose(v: com.kilon.agentvscreen.host.Privileged.Via) = scope.launch {
        withContext(Dispatchers.IO) { com.kilon.agentvscreen.host.Privileged.choose(ctx, v) }
        kotlinx.coroutines.delay(600); refresh()
    }
    fun open(i: Intent) { runCatching { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.onFailure { host.say(tr(S.setup_flow_this_phone_cannot_open_that)) } }

    MiuixPage(tr(S.settings_setup), actions = { Help(tr(S.settings_setup), H.setup) }) {
        if (items.isEmpty()) { Footnote(tr(S.public_access_checking)); return@MiuixPage }
        // Progress: one dot per item, filled when done.
        Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items.forEach { Box(Modifier.weight(1f).height(4.dp).clip(RoundedCornerShape(2.dp)).background(
                if (it == step) MiuixTheme.colorScheme.primary else if (it.ok) Palette.takeover else MiuixTheme.colorScheme.dividerLine)) }
        }
        Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp), insideMargin = androidx.compose.foundation.layout.PaddingValues(20.dp)) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                if (step == null) {
                    Box(Modifier.size(56.dp).clip(CircleShape).background(Palette.takeover.copy(alpha = 0.16f)), contentAlignment = Alignment.Center) {
                        Text("✓", fontSize = 28.sp, color = Palette.takeover, fontWeight = FontWeight.Bold)
                    }
                    Text(tr(S.setup_flow_all_set), fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                    PrimaryButton(onClick = { nav.back(); nav.go(Route.Connect) }, modifier = Modifier.fillMaxWidth(), color = MiuixTheme.colorScheme.primary) {
                        Text(tr(S.setup_flow_connect_an_agent), color = MiuixTheme.colorScheme.onPrimary)
                    }
                } else {
                    val n = items.indexOf(step) + 1
                    Text(tr(S.setup_flow_step_of, n, items.size) + if (step.key in OPTIONAL) tr(S.setup_flow_optional) else "",
                        fontSize = 13.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        SettingsIconBadge(setupIcon(step.key))
                        Text(step.label, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                    }
                    val detail = if (step.key == "detector" && revisitDetector) {
                        tr(S.setup_helps_agents_find_buttons_without) + com.kilon.agentvscreen.core.VScreenDetector.licenseNote()
                    } else step.detail
                    if (step.key == "detector" || (detail.length <= 100 && '\n' !in detail)) {
                        Text(detail, fontSize = 14.sp, lineHeight = 20.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, textAlign = TextAlign.Center)
                    } else {
                        var expanded by remember(step.key, detail) { mutableStateOf(false) }
                        LinkButton(onClick = { expanded = !expanded }, compact = true) {
                            Text(tr(if (expanded) S.connect_hide else S.connect_details))
                        }
                        if (expanded) Note(detail)
                    }
                    val ready = pv.state == ShizukuManager.State.READY
                    val starting = root && rootPhase == com.kilon.agentvscreen.host.RootBackend.Phase.STARTING
                    val providerName = ShizukuManager.providerLabel() ?: "Shizuku"
                    val (label, act) = when {
                        step.key == "detector" -> tr(S.detector_i_understand_turn_on) to {
                            com.kilon.agentvscreen.core.VScreenDetector.acceptLicense(ctx)
                            revisitDetector = false
                            skipped -= step.key
                            refresh(); Unit
                        }
                        step.key == "privilege" && root -> (if (starting) tr(S.setup_flow_starting) else tr(S.setup_flow_start_with_root)) to {
                            choose(com.kilon.agentvscreen.host.Privileged.Via.ROOT); Unit
                        }
                        step.key == "privilege" -> when (sh.state) {
                            ShizukuManager.State.NOT_INSTALLED -> tr(S.setup_flow_install_shizuku) to { ShizukuManager.openInstallPage(ctx) }
                            ShizukuManager.State.NOT_RUNNING -> tr(S.setup_flow_open, providerName) to { ShizukuManager.openShizukuApp(ctx) }
                            else -> tr(S.setup_flow_grant, providerName) to { host.grantShizuku(); refresh(); Unit }
                        }
                        step.key == "vendor_bg" -> tr(S.setup_flow_open_background_management) to {
                            val opened = Liveness.openBackgroundSettings(ctx)
                            host.say(tr(S.setup_flow_opened, opened)); app.liveProblem = Liveness.problem(); Unit
                        }
                        ready && step.key != "accessibility" -> (if (busy) tr(S.setup_flow_setting_up) else tr(S.setup_flow_turn_it_on)) to {
                            busy = true
                            log = emptyList()
                            scope.launch {
                                try {
                                    val results = withContext(Dispatchers.IO) { Setup.grantAll(ctx) }
                                    // grantAll also returns unmarked single lines for 'all set' and 'not ready'.
                                    log = results.filterNot { it.startsWith("✓ ") || it == tr(S.setup_all_set) }
                                    Overlay.refresh()
                                    refresh()
                                } finally {
                                    busy = false
                                }
                            }; Unit
                        }
                        else -> tr(S.setup_flow_open_system_settings) to {
                            open(when (step.key) {
                                "overlay" -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}"))
                                "accessibility" -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                "notifications" -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                                "battery" -> Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))
                                else -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))
                            })
                        }
                    }
                    PrimaryButton(onClick = act, enabled = !busy && !starting, modifier = Modifier.fillMaxWidth().padding(top = 6.dp), color = MiuixTheme.colorScheme.primary) {
                        Text(label, color = MiuixTheme.colorScheme.onPrimary)
                    }
                    // Promote explicit Root fallback when su is visible, Shizuku failed/missing, or on Android 17+.
                    if (step.key == "privilege" && !root && (suVisible || api37Plus || sh.state != ShizukuManager.State.READY)) {
                        SoftButton(
                            onClick = { choose(com.kilon.agentvscreen.host.Privileged.Via.ROOT) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                if (suVisible) tr(S.setup_flow_root_detected_use_root_no)
                                else tr(S.setup_flow_use_root_instead_no_shizuku),
                            )
                        }
                    }
                    if (step.key == "privilege") Row(verticalAlignment = Alignment.CenterVertically) {
                        if (root) {
                            LinkButton(onClick = { choose(com.kilon.agentvscreen.host.Privileged.Via.SHIZUKU) }) {
                                Text(tr(S.setup_flow_use_shizuku_compatible_fork))
                            }
                        }
                        Help(tr(S.setup_flow_shizuku_forks_and_root), H.privilege)
                    }
                    if (step.key in OPTIONAL) LinkButton(onClick = {
                        skipped += step.key
                        if (step.key == "detector") { revisitDetector = false; com.kilon.agentvscreen.core.VScreenDetector.decline(ctx); refresh() }
                    }) { Text(tr(S.setup_flow_skip_this_step)) }
                    if (step.key == "accessibility" && ready) Text(tr(S.setup_flow_only_you_can_turn_accessibility),
                        fontSize = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                }
            }
        }
        if (step != null) log.forEach { Footnote(it) }
        val remaining = items.filterNot { it == step }
        if (remaining.isNotEmpty()) Group {
            remaining.forEach { item ->
                val skippedItem = (!item.ok && item.key in skipped) || (item.key == "detector" &&
                    com.kilon.agentvscreen.core.VScreenDetector.declined(ctx) && !com.kilon.agentvscreen.core.VScreenDetector.licenseAccepted(ctx))
                BasicComponent(title = item.label,
                    startAction = { SettingsIconBadge(setupIcon(item.key)) },
                    endActions = {
                        when {
                            skippedItem -> Value(tr(S.setup_flow_skipped))
                            item.ok -> Value(tr(S.settings_ready), Palette.takeover)
                            else -> Value(tr(S.setup_flow_pending))
                        }
                    },
                    onClick = when {
                        skippedItem && item.key == "detector" -> ({ skipped -= item.key; revisitDetector = true })
                        skippedItem -> ({ skipped -= item.key })
                        else -> null
                    })
            }
        }
    }
}
