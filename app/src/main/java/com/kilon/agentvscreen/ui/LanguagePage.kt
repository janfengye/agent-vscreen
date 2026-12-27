package com.kilon.agentvscreen.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import com.kilon.agentvscreen.I18n
import com.kilon.agentvscreen.S
import com.kilon.agentvscreen.host.HostService
import com.kilon.agentvscreen.tr

/** Named in both, so it is found by someone who cannot read the language that is set. */
internal const val LANGUAGE = "语言 / Language"

/** The languages on a page of their own: in a drop-down half of them were out of sight, and nothing said so. */
@Composable
fun LanguagePage() {
    val ctx = LocalContext.current
    val host = LocalHost.current
    fun choose(l: I18n.Lang) {
        if (l == I18n.choice) return
        I18n.choice = l
        Overlay.refresh()
        if (HostService.isAlive) HostService.start(ctx)
        host.recreateForLanguage()
    }
    MiuixPage(LANGUAGE) {
        Group { SelectRow(tr(S.settings_system), I18n.choice == I18n.Lang.AUTO) { choose(I18n.Lang.AUTO) } }
        Group { (I18n.Lang.entries - I18n.Lang.AUTO).forEach { l -> SelectRow(l.label, I18n.choice == l) { choose(l) } } }
    }
}
