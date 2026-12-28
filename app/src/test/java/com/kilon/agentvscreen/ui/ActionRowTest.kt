package com.kilon.agentvscreen.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PanTool
import androidx.compose.material.icons.filled.Stop
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.kilon.agentvscreen.I18n
import com.kilon.agentvscreen.S
import com.kilon.agentvscreen.tr
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.io.FileOutputStream

/** The home page's round buttons: a longer word or another state must not squeeze one of them (seen in Indonesian: an oval). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, qualifiers = "w1000dp-h1600dp-xhdpi")
class ActionRowTest {
    private val was = I18n.choice
    @After fun back() { I18n.choice = was }

    /** The words of the buttons while an agent works, after the user stopped it, and with the screen idle. */
    private val states = listOf(
        listOf(S.fullscreen_activity_take_over, S.connect_stop, S.overview_release),
        listOf(S.fullscreen_activity_take_over, S.overview_resume_agent, S.overview_release),
        listOf(S.overview_open_app, S.overview_view, S.overview_release),
        listOf(S.overview_open_app),
        listOf(S.overview_turn_on),
    )
    private val icons = listOf(Icons.Filled.PanTool, Icons.Filled.Stop, Icons.Filled.Close)

    private fun owner(v: View): RootForTest? = v as? RootForTest ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { owner(g.getChildAt(it)) } }
    private fun all(n: SemanticsNode): List<SemanticsNode> = listOf(n) + n.children.flatMap(::all)

    @Test fun everyButtonIsAsWideAsTheOthersInEveryLanguageAndState() {
        for (l in I18n.Lang.entries) for (scale in listOf(1f, 1.3f)) {
            I18n.choice = l
            val a = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
            a.setContent {
                val d = LocalDensity.current.density
                CompositionLocalProvider(LocalDensity provides Density(d, scale)) {
                    AvsTheme {
                        Column(Modifier.background(Color(0xFFF0ECF4)).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            // Beside the picture on a phone 360 dp wide, on a wider one, and under a picture that lies.
                            states.forEach { words -> Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                                for ((room, widest) in listOf(176 to 84, 227 to 84, 304 to 60)) Box(Modifier.width(room.dp).background(Color.White)) {
                                    ActionRow(words.mapIndexed { i, w -> StageAction(icons[i], tr(w), Color(0xFF5B4B9A)) {} }, widest.dp)
                                }
                            } }
                        }
                    }
                }
            }
            repeat(4) { ShadowLooper.idleMainLooper() }
            System.getenv("AVS_SHOTS")?.let { out ->
                val v = a.window.decorView; val b = Bitmap.createBitmap(1600, 1000, Bitmap.Config.ARGB_8888); v.draw(Canvas(b))
                FileOutputStream(File(out, "actions-${l.key.ifEmpty { "system" }}-$scale.png")).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
            val nodes = all(owner(a.window.decorView)!!.semanticsOwner.unmergedRootSemanticsNode)
            val buttons = nodes.filter { it.config.getOrNull(SemanticsActions.OnClick) != null }
            assertEquals(3 * states.sumOf { it.size }, buttons.size)
            val density = a.resources.displayMetrics.density
            buttons.groupBy { it.boundsInRoot.top to (it.boundsInRoot.left / density).toInt().let { x -> if (x < 200) 0 else if (x < 450) 1 else 2 } }.forEach { (at, row) ->
                val w = row.map { it.size.width / density }
                assertTrue("$l x$scale $at: $w", w.max() - w.min() <= 1f && w.min() >= 44f)
            }
            nodes.mapNotNull { n -> n.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.let { get -> ArrayList<TextLayoutResult>().also { get.action?.invoke(it) }.firstOrNull() } }.forEach { t ->
                val text = t.layoutInput.text.text
                assertFalse("$l x$scale: \"$text\" is cut, ${t.lineCount} lines, ${t.size} for ${t.multiParagraph.width} x ${t.multiParagraph.height}", t.didOverflowHeight || t.isLineEllipsized(t.lineCount - 1))
                for (line in 0 until t.lineCount - 1) {
                    val end = t.getLineEnd(line)
                    // Chinese and Japanese may break anywhere.
                    fun inWord(c: Char) = c.code in 0x41..0x2FF || c.code in 0x400..0x4FF || c in '가'..'힣' || c == '\u2060'
                    assertFalse("$l x$scale: \"$text\" breaks inside a word", inWord(text[end - 1]) && inWord(text[end]))
                }
            }
            a.finish()
        }
    }
}
