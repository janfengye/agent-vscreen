package com.kilon.agentvscreen.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CropFree
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.DownloadDone
import com.kilon.agentvscreen.S
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kilon.agentvscreen.core.DetectorModels
import com.kilon.agentvscreen.core.VScreenDetector
import com.kilon.agentvscreen.host.Downloads
import com.kilon.agentvscreen.tr
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 2.0 + 2.0.0-beta8 (K.1): textless-element detector settings dialog.
 *
 * - Single toggle switch row for on/off (no confusing "关闭" button next to "完成").
 * - Two radio rows for model selection (built-in small model vs downloadable large model).
 * - Non-breaking space inside "（无文字\u00A0图标）".
 * - Raw model debug summary lives in Diagnostics, not here.
 */
@Composable
fun DetectorPreference() {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    var open by remember { mutableStateOf(false) }
    val inst = remember(tick) { DetectorModels.installed(ctx) }
    val accepted = remember(tick) { VScreenDetector.licenseAccepted(ctx) }
    val on = remember(tick) { VScreenDetector.active(ctx) }
    val large = DetectorModels.Large
    val here = remember(tick) { DetectorModels.downloaded(ctx) != null }
    val load = downloadState(large.id)
    ArrowPreference(
        title = tr(S.detector_icon_without_text_detection),
        startAction = { SettingsIconBadge(Icons.Outlined.CropFree) },
        endActions = {
            Value(
                load?.short() ?: when {
                    inst == null -> tr(S.detector_unavailable)
                    !accepted -> tr(S.detector_not_on)
                    on -> tr(S.connect_on)
                    else -> tr(S.automation_off)
                },
            )
        },
        onClick = { open = true },
    )
    LaunchedEffect(load) { if (load is Downloads.State.Done) { Downloads.cancel(large.id); tick++ } }
    if (!open) return
    val small = MiuixTheme.colorScheme.onSurfaceVariantSummary

    GlassDialog(
        onDismissRequest = { open = false },
        title = { DialogTitle(tr(S.detector_icon_without_text_detection)) },
        text = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!accepted) {
                    Text(tr(S.detector_finds_tappable_items_without_words), fontSize = 13.sp, lineHeight = 19.sp, color = small)
                    Text(tr(S.detector_license) + VScreenDetector.licenseNote(), fontSize = 13.sp, lineHeight = 19.sp)
                } else if (inst != null) {
                    SwitchPreference(
                        checked = on,
                        onCheckedChange = { checked ->
                            VScreenDetector.setSwitchedOn(ctx, checked)
                            tick++
                        },
                        title = tr(S.detector_enable_icon_finder),
                        startAction = { SettingsIconBadge(Icons.Outlined.CropFree) },
                    )
                    SelectRow(
                        title = tr(S.detector_built_in_small_model),
                        icon = Icons.Outlined.Memory,
                        selected = inst.builtIn && load?.running != true,
                        onClick = {
                            if (load != null) Downloads.cancel(large.id)
                            if (!inst.builtIn) { DetectorModels.use(ctx, large = false); tick++ }
                        },
                    )
                    SelectRow(
                        title = tr(S.detector_large_model_40_mb_slower),
                        icon = if (here) Icons.Outlined.DownloadDone else Icons.Outlined.Download,
                        selected = !inst.builtIn || load?.running == true,
                        onClick = {
                            if (inst.builtIn) { if (here) { DetectorModels.use(ctx, large = true); tick++ } else Downloads.start(ctx, large) }
                        },
                    )
                }
                if (load != null) DownloadBar(load)
            }
        },
        confirmButton = {
            if (!accepted && inst != null) {
                LinkButton(onClick = { VScreenDetector.acceptLicense(ctx); tick++ }) {
                    Text(tr(S.detector_i_understand_turn_on))
                }
            } else {
                LinkButton(onClick = { open = false }) {
                    Text(tr(if (load?.running == true) S.download_in_background else S.connect_done))
                }
            }
        },
        dismissButton = when {
            !accepted && inst != null -> { { LinkButton(onClick = { open = false }) { Text(tr(S.detector_not_now)) } } }
            load?.running == true -> { { LinkButton(onClick = { Downloads.cancel(large.id) }) { Text(tr(S.app_picker_cancel)) } } }
            else -> null
        },
    )
}
