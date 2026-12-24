package com.kilon.agentvscreen.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AddCircleOutline
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.FrontHand
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kilon.agentvscreen.S
import com.kilon.agentvscreen.core.AppCatalog
import com.kilon.agentvscreen.core.VScreenStore
import com.kilon.agentvscreen.core.VScreenStore.Rule
import com.kilon.agentvscreen.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

private fun Rule.label() = tr(when (this) {
    Rule.BLOCK -> S.vscreen_app_rules_blocked_no_opening_reading_or
    Rule.READONLY -> S.vscreen_app_rules_read_only_look_and_scroll
    Rule.ASK -> S.vscreen_app_rules_confirm_every_time_asks_you
})

/** Picking an app never changes access. Only a named rule or explicit removal writes to the store. */
@Composable
fun VScreenAppRules() {
    val rules by VScreenStore.rules.collectAsState()
    var adding by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<String?>(null) }
    var labels by remember { mutableStateOf<Map<String, String>?>(null) }
    LaunchedEffect(Unit) {
        labels = withContext(Dispatchers.IO) { AppCatalog.launchable().associate { it.pkg to it.label } }
    }
    fun name(pkg: String) = labels?.get(pkg) ?: pkg.substringAfterLast('.')
    fun close() { editing = null; adding = false }

    if (rules.isEmpty()) BasicComponent(title = tr(S.vscreen_app_rules_no_rules_yet_every_app))
    rules.entries.sortedBy { name(it.key) }.forEach { (pkg, rule) ->
        ArrowPreference(title = name(pkg), startAction = { PackageIcon(pkg) },
            endActions = { StatusChip(rule.label(), if (rule == Rule.BLOCK) Palette.stopped else MiuixTheme.colorScheme.primary) },
            onClick = { editing = pkg })
    }
    ArrowPreference(title = tr(S.vscreen_app_rules_add_app), startAction = { SettingsIconBadge(Icons.Outlined.AddCircleOutline) },
        onClick = { adding = true })

    val pkg = editing
    if (pkg != null) {
        val current = rules[pkg]
        GlassDialog(
            onDismissRequest = ::close,
            title = { DialogTitle(name(pkg)) },
            text = {
                // Disambiguate same-name apps before relaxing a rule, not on every list row.
                Note(pkg)
                Rule.entries.forEach { rule ->
                    SelectRow(title = rule.label(), selected = current == rule,
                        icon = when (rule) {
                            Rule.BLOCK -> Icons.Outlined.Block
                            Rule.READONLY -> Icons.Outlined.Visibility
                            Rule.ASK -> Icons.Outlined.FrontHand
                        }, onClick = { VScreenStore.setRule(pkg, rule); close() })
                }
            },
            dismissButton = {
                LinkButton(onClick = { if (adding) editing = null else close() }) {
                    Text(tr(if (adding) S.app_back else S.app_picker_cancel))
                }
            },
            confirmButton = {
                if (current != null) LinkButton(onClick = { VScreenStore.setRule(pkg, null); close() }) {
                    Text(tr(S.sound_page_remove), color = Palette.stopped)
                }
            },
        )
    } else if (adding) {
        var query by remember { mutableStateOf("") }
        GlassDialog(onDismissRequest = ::close, title = { DialogTitle(tr(S.vscreen_app_rules_choose_app)) },
            text = {
                Column {
                    AvsField(value = query, onValueChange = { query = it }, placeholder = tr(S.app_picker_search_name_or_package))
                    val q = query.trim()
                    val shown = labels.orEmpty().filter { (id, label) ->
                        id !in rules && (label.contains(q, ignoreCase = true) || id.contains(q, ignoreCase = true))
                    }
                    if (labels == null) Note(tr(S.app_picker_loading_apps))
                    LazyColumn(Modifier.fillMaxWidth().height(360.dp)) {
                        items(shown.keys.toList(), key = { it }) { id ->
                            Row(Modifier.fillMaxWidth().clickable { editing = id }.padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                PackageIcon(id)
                                Text(name(id), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            },
            confirmButton = { LinkButton(onClick = ::close) { Text(tr(S.app_picker_cancel)) } })
    }
}
