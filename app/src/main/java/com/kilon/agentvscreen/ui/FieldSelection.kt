package com.kilon.agentvscreen.ui

import android.graphics.Rect
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.kilon.agentvscreen.S
import com.kilon.agentvscreen.cmd.El
import com.kilon.agentvscreen.cmd.FieldCapture
import com.kilon.agentvscreen.cmd.FieldLayout
import com.kilon.agentvscreen.cmd.FieldMatch
import com.kilon.agentvscreen.cmd.VScreenOffloadHandler
import com.kilon.agentvscreen.cmd.captureField
import com.kilon.agentvscreen.core.BackgroundOperation.ActionError
import com.kilon.agentvscreen.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val fieldInk = listOf(Color(0xFF6C5CE7), Color(0xFF3B82F6), Color(0xFFB57BFF))

internal fun fieldBounds(start: Offset, end: Offset, w: Int, h: Int, frameW: Int, frameH: Int): Rect {
    fun x(point: Offset) = (point.x * frameW / w).toInt().coerceIn(0, frameW - 1)
    fun y(point: Offset) = (point.y * frameH / h).toInt().coerceIn(0, frameH - 1)
    return Rect(minOf(x(start), x(end)), minOf(y(start), y(end)),
        maxOf(x(start), x(end)) + 1, maxOf(y(start), y(end)) + 1)
}

private fun anchorCellsOf(result: FieldMatch): List<El> = buildList {
    add(result.value)
    if (result.rule.layout != FieldLayout.REGION && result.label != result.value && !result.label.box.isEmpty) add(result.label)
    if (!result.page.box.isEmpty && result.page != result.value && result.page != result.label) add(result.page)
}

/** All mutations, including acceptance of a completed read, run on the UI thread. */
internal class FieldMarkState {
    data class Read(val askId: Int, val revision: Long, val earlier: FieldMatch?, val send: Boolean)
    private var forId = -1
    var selectionRevision = 0L
        private set
    var pending by mutableStateOf<Read?>(null)
        private set
    val loading get() = pending != null
    var capture by mutableStateOf<FieldCapture?>(null)
        private set
    var picked by mutableStateOf<List<El>>(emptyList())
        private set
    var match by mutableStateOf<FieldMatch?>(null)
        private set
    var problem by mutableStateOf<String?>(null)
    var finding by mutableStateOf(false)
        private set
    /** False by default: 1-tap smart inference handles key-value, bottom titles, and standalone numeric displays. */
    var manualMode by mutableStateOf(false)
        private set

    private fun invalidate() {
        selectionRevision++
        pending = null
        problem = null
    }

    fun reset(id: Int) {
        forId = id
        finding = false
        manualMode = false
        capture = null
        clearPicks()
        requestRead()
    }

    fun find(active: Boolean) {
        finding = active
        manualMode = false
        capture = null
        clearPicks()
    }

    fun clearPicks() {
        invalidate()
        picked = emptyList()
        match = null
    }

    fun enterManualMode() {
        invalidate()
        manualMode = true
        picked = picked.firstOrNull()?.let { listOf(it) } ?: emptyList()
        match = null
    }

    fun exitManualMode() {
        invalidate()
        manualMode = false
        picked = emptyList()
        match = null
    }

    fun undoPick() {
        invalidate()
        if (!manualMode && match != null) {
            picked = emptyList()
            match = null
            return
        }
        picked = picked.dropLast(1)
        match = null
    }

    fun requestRead(sendAfter: Boolean = false) {
        if (loading || finding || (sendAfter && match == null)) return
        invalidate()
        pending = Read(forId, selectionRevision, match, sendAfter)
    }

    private fun current(read: Read) = pending === read && read.askId == forId && read.revision == selectionRevision

    fun accept(read: Read, fresh: FieldCapture, result: FieldMatch?, confirm: (FieldMatch) -> Unit) {
        if (!current(read)) return
        clearPicks()
        capture = fresh
        val earlier = read.earlier ?: return
        if (result == null) return
        picked = anchorCellsOf(result)
        match = result
        if (!result.confirms(earlier)) problem = tr(S.field_new_value)
        else if (read.send) confirm(result)
    }

    fun fail(read: Read, error: Exception) {
        if (!current(read)) return
        clearPicks()
        capture = null
        problem = (error as? ActionError)?.message ?: tr(S.field_unavailable)
    }

    fun onBounds(bounds: Rect) {
        val image = capture ?: return
        if (loading || finding || (manualMode && match != null)) return
        invalidate()
        try {
            val cell = image.page.pick(bounds)
            val userBox = bounds.takeIf { it.width() > 1 || it.height() > 1 }
            if (!manualMode) {
                if (picked.isEmpty() || match != null) {
                    when (val smart = image.page.smartSelect(cell, userBox)) {
                        is com.kilon.agentvscreen.cmd.FieldPage.SmartPick.Matched -> {
                            picked = anchorCellsOf(smart.match)
                            match = smart.match
                        }
                        is com.kilon.agentvscreen.cmd.FieldPage.SmartPick.NeedPage -> {
                            picked = listOf(smart.value, smart.label)
                            match = null
                        }
                        is com.kilon.agentvscreen.cmd.FieldPage.SmartPick.NeedLabel -> {
                            picked = listOf(smart.value)
                            match = null
                        }
                    }
                    return
                }
                when (picked.size) {
                    1 -> {
                        image.page.validateStep2(picked[0], cell)
                        val auto = image.page.autoCompletePage(picked[0], cell)
                        if (auto != null) {
                            picked = anchorCellsOf(auto)
                            match = auto
                        } else {
                            picked = listOf(picked[0], cell)
                        }
                        return
                    }
                    2 -> {
                        val m = image.page.validateAndSelect(picked[0], picked[1], cell)
                        match = m
                        picked = anchorCellsOf(m)
                        return
                    }
                }
            }
            when (picked.size) {
                1 -> image.page.validateStep2(picked[0], cell)
                2 -> {
                    val m = image.page.validateAndSelect(picked[0], picked[1], cell)
                    match = m
                    picked = anchorCellsOf(m)
                    return
                }
            }
            picked = picked + cell
        } catch (e: ActionError) { problem = e.message }
    }

    fun hint(): String = when {
        finding -> tr(S.screen_request_bring_the_target_into_view)
        match != null -> {
            val m = match!!
            when {
                m.rule.layout == FieldLayout.REGION && m.page.text.isNotBlank() ->
                    tr(S.field_preview, m.page.text, m.rule.label)
                m.page.text.isNotBlank() -> tr(S.field_preview, m.page.text, m.label.text)
                else -> m.rule.label
            }
        }
        !manualMode && picked.isEmpty() -> tr(S.field_tap_smart)
        picked.isEmpty() -> tr(S.field_value)
        picked.size == 1 -> tr(S.field_label, picked[0].text)
        picked.size == 2 -> tr(S.field_page, picked[1].text)
        else -> tr(S.field_preview, picked[2].text, picked[1].text)
    }
}

@Composable
internal fun FieldSelectionRead(state: FieldMarkState, session: String, generation: Long,
                                captureReady: Boolean = true, confirm: (FieldMatch) -> Unit) {
    val ctx = LocalContext.current.applicationContext
    val handler = remember(ctx) { VScreenOffloadHandler(ctx) }
    val callback by rememberUpdatedState(confirm)
    val read = state.pending
    LaunchedEffect(state, read, session, generation, captureReady) {
        if (read == null || !captureReady) return@LaunchedEffect
        val observed = try {
            withContext(Dispatchers.IO) {
                val fresh = handler.captureField(session, generation)
                val current = read.earlier?.let { fresh.page.resolve(it.rule) }
                if (current != null) fresh.verify(session, current)
                fresh to current
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            state.fail(read, e)
            return@LaunchedEffect
        }
        state.accept(read, observed.first, observed.second, callback)
    }
}

/** Host supplies the frame and chrome; gestures and highlights always use frozen bitmap coordinates. */
@Composable
internal fun FieldSelectionFrame(state: FieldMarkState, modifier: Modifier) {
    val capture = state.capture ?: return
    val bitmap = capture.frame
    val enabled = !state.loading && (state.match == null || !state.manualMode)
    var drag by remember(capture) { mutableStateOf<Rect?>(null) }
    Box(modifier.pointerInput(capture, enabled) {
        if (!enabled) return@pointerInput
        awaitEachGesture {
            val down = awaitFirstDown()
            down.consume()
            val start = down.position
            val revision = state.selectionRevision
            try {
                while (true) {
                    val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                    val cancelled = !change.pressed && change.isConsumed
                    val end = change.position
                    val tap = (end - start).getDistance() < viewConfiguration.touchSlop
                    val bounds = fieldBounds(start, if (tap) start else end, size.width, size.height, bitmap.width, bitmap.height)
                    if (!cancelled) change.consume()
                    if (!change.pressed) {
                        if (!cancelled && state.selectionRevision == revision) state.onBounds(bounds)
                        break
                    }
                    drag = bounds.takeUnless { tap }
                }
            } finally { drag = null }
        }
    }) {
        Image(bitmap.asImageBitmap(), tr(S.field_pick), Modifier.matchParentSize(), contentScale = ContentScale.FillBounds)
        Canvas(Modifier.matchParentSize()) {
            val sx = size.width / bitmap.width
            val sy = size.height / bitmap.height
            fun mark(box: Rect, color: Color) {
                val origin = Offset(box.left * sx, box.top * sy)
                val extent = Size(box.width() * sx, box.height() * sy)
                drawRect(color.copy(alpha = 0.20f), origin, extent)
                drawRect(color, origin, extent, style = Stroke(2.5.dp.toPx()))
            }
            state.picked.forEachIndexed { i, cell -> mark(cell.box, fieldInk[i.coerceAtMost(2)]) }
            drag?.let { mark(it, fieldInk[state.picked.size.coerceAtMost(2)]) }
        }
    }
}
