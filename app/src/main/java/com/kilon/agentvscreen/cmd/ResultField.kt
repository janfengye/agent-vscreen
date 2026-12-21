package com.kilon.agentvscreen.cmd

import android.graphics.Rect
import com.kilon.agentvscreen.S
import com.kilon.agentvscreen.core.BackgroundOperation.ActionError
import com.kilon.agentvscreen.core.Clock
import com.kilon.agentvscreen.core.VScreenOcr
import com.kilon.agentvscreen.tr
import org.json.JSONObject
import java.util.UUID
import kotlin.math.abs

/**
 * Scoped field readout for `vscreen ask --field` / `vscreen look --field <id>`:
 * reads a single live text or numeric value without ever returning full-screen pixels to the agent.
 *
 * Supports:
 * - Semantic label-anchored fields ([FieldLayout.BESIDE], [FieldLayout.BELOW], [FieldLayout.ABOVE]) with a page
 *   landmark located anywhere on screen ([PagePlacement.ABOVE], [PagePlacement.BELOW], [PagePlacement.ANY]) or none
 *   ([PagePlacement.NONE]) when a screen has no unique text headers.
 * - Standalone display / game HUD values with no text label ([FieldLayout.REGION], e.g. calculator output `30` or
 *   icon + number `145/160`), anchored by activity, optional page landmark, and normalized [0..1000] slot bounds.
 */
internal enum class FieldLayout(val key: String) {
    BESIDE("beside"),
    BELOW("below"),
    ABOVE("above"),
    REGION("region"),
}

internal enum class PagePlacement { ABOVE, BELOW, ANY, NONE }

internal data class FieldRule(
    val activity: String, val page: String, val label: String, val numeric: Boolean, val unit: String,
    val between: Int? = null,
    val layout: FieldLayout = FieldLayout.BESIDE,
    val pagePlacement: PagePlacement = PagePlacement.ABOVE,
    /** Normalized [0..1000] permille region box used only when [layout] == [FieldLayout.REGION]. */
    val region: Rect? = null,
)

internal class FieldValue private constructor(val raw: String, val number: Double?, val unit: String) {
    companion object {
        // Deliberately narrow. A date, range, room number, localized decimal or ambiguous grouping
        // stays text. Never strip arbitrary characters to turn an error message into a number.
        private val suffixDecimal = Regex("""([+-]?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?)\s*([\p{L}%℃°](?:[\p{L}%℃°/·]{0,7})?)?""")
        private val prefixCurrency = Regex("""([¥$€£])\s*([+-]?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?)""")
        fun parse(text: String): FieldValue {
            prefixCurrency.matchEntire(text)?.let { parts ->
                val (_, cur, literal) = parts.groupValues
                val number = literal.toDoubleOrNull()
                if (literal.count(Char::isDigit) <= 15 && number != null && number.isFinite())
                    return FieldValue(text, number, cur)
            }
            val parts = suffixDecimal.matchEntire(text)
            if (parts != null) {
                val literal = parts.groupValues[1]
                val unit = parts.groupValues[2]
                val number = literal.toDoubleOrNull()
                if (unit.length <= 8 && !unit.startsWith('/') && !unit.endsWith('/') &&
                    literal.count(Char::isDigit) <= 15 && number != null && number.isFinite())
                    return FieldValue(text, number, unit)
            }
            return FieldValue(text, null, "")
        }
    }
}

internal data class FieldMatch(
    val rule: FieldRule, val value: El, val label: El, val page: El,
    val frameVersion: Long, val checkedAt: Long,
) {
    /** The Send tap applies to exactly the reviewed rule and value. A refresh is never consent. */
    fun confirms(reviewed: FieldMatch): Boolean = rule == reviewed.rule && value.text == reviewed.value.text

    /** All non-empty anchor boxes whose pixels must stay exactly as reviewed. */
    val anchors: List<Rect> get() = listOf(value.box, label.box, page.box).filter { !it.isEmpty }.distinct()

    // Page marker and activity stay local. Only the approved label and value leave this reader.
    fun result(id: String): JSONObject {
        val parsed = FieldValue.parse(value.text)
        return JSONObject().put("id", id).put("label", rule.label).put("value", parsed.raw)
            .put("type", if (rule.numeric) "number" else "text")
            .put("source", if (value.fromA11y) "accessibility" else "ocr")
            .put("frame_version", frameVersion).put("checked_at_ms", checkedAt).apply {
                if (parsed.number != null) put("number", parsed.number).put("unit", parsed.unit)
            }
    }
}

private val El.privateField: Boolean
    get() = fieldExcluded || password || editable || search || kind == ElKind.LINK

private fun fieldMask(b: Rect) = El(0, "", Rect(b), true, kind = ElKind.NO_TEXT, fieldExcluded = true)

private val DECORATIVE_EDGE = Regex("""^[:：·•›>‹<\-|]+|[:：·•›>‹<\-|]+$""")

internal fun fieldTextValid(s: String, max: Int = 64): Boolean = s.length in 1..max &&
    s == ScreenText.clean(s, maxLen = 0).trim() &&
    s.none { Character.isISOControl(it) } && !s.endsWith("…") && !s.endsWith("...") && ShotStore.REF !in s

/**
 * Agreement between a tree node and OCR words at the same box:
 * - Numeric cells (any digit in either text) require exact agreement after whitespace removal so a lagging
 *   accessibility number, sign, or unit never overrides what is actually drawn.
 * - Pure text labels tolerate case and edge punctuation differences (e.g. "存储 >" or "电量:") so real UI
 *   labels are not needlessly masked out.
 */
internal fun fieldWordKey(text: String): String {
    val clean = ScreenText.clean(text, maxLen = 0).filterNot(Char::isWhitespace)
    if (clean.any(Char::isDigit)) return clean
    return DECORATIVE_EDGE.replace(clean, "").lowercase(java.util.Locale.ROOT).ifEmpty { clean }
}

internal fun fieldWordsAgree(treeText: String, drawnText: String): Boolean =
    fieldWordKey(treeText).let { it.isNotEmpty() && it == fieldWordKey(drawnText) }

internal fun fieldElements(height: Int, nodes: List<El>, ocr: List<VScreenOcr.Item>?, pkg: String? = null): List<El> {
    if (ocr == null) throw ActionError("OCR_DOWN", VScreenOcr.downLine(null) ?: tr(S.field_unavailable))
    val masks = nodes.filter { it.privateField || (pkg != null && it.pkg != null && it.pkg != pkg) }
    fun allowed(b: Rect) = !b.isEmpty && b.top >= 0 && b.bottom <= height &&
        masks.none { Rect.intersects(it.box, b) }
    val ocrItems = ocr.filter { allowed(it.box) && !VScreenOcr.isJunk(it) }
    val words = ocrItems.map {
        val (kind, text) = tidy(it.text)
        El(0, if (kind == ElKind.TEXT) text else "", Rect(it.box), false, kind = kind)
    }
    val consumed = HashSet<Int>()
    val disputed = ArrayList<Rect>()
    val tree = nodes.filter { node ->
        node !in masks && !node.placeholder && !node.scrollable && !node.iconButton &&
            !node.detected && allowed(node.box) && node.text.isNotBlank()
    }
    val own = tree.filter { it.textBoxes.isEmpty() }
    val cand = own.filter { node ->
        val b = node.box
        own.none { it !== node && b != it.box && b.contains(it.box) }
    }
    val preAccepted = HashSet<Int>()
    fun boxArea(r: Rect) = r.width().toLong() * r.height()
    val glyphHits = Array(cand.size) { ArrayList<Pair<Rect, String>>() }
    ocrItems.forEachIndexed { wi, item ->
        val glyphs = item.glyphs.filter { it.ch.isNotBlank() && !it.box.isEmpty }
        if (glyphs.isNotEmpty() && glyphs.joinToString("") { it.ch }.filterNot(Char::isWhitespace) == item.text.filterNot(Char::isWhitespace)) {
            var anyOwned = false
            var unownedValueGlyph = false
            val itemOwners = HashSet<Int>()
            for (g in glyphs) {
                val owners = cand.indices.filter { cand[it].box.contains(g.box.centerX(), g.box.centerY()) }
                val least = owners.minOfOrNull { boxArea(cand[it].box) }
                if (least == null) {
                    if (g.ch.any { it.isDigit() || it in "-+−¥\$€£%.,℃°/" }) unownedValueGlyph = true
                    continue
                }
                anyOwned = true
                owners.filter { boxArea(cand[it].box) == least }.forEach {
                    itemOwners += it
                    glyphHits[it] += Rect(g.box) to g.ch
                }
            }
            if (anyOwned && unownedValueGlyph) {
                itemOwners.forEach { glyphHits[it].clear(); disputed += Rect(cand[it].box) }
                consumed += wi
                return@forEachIndexed
            }
            if (anyOwned) consumed += wi
            return@forEachIndexed
        }
        val covered = cand.indices.filter { item.box.contains(cand[it].box.centerX(), cand[it].box.centerY()) }
        if (covered.size >= 2) {
            val ordered = covered.sortedWith(compareBy<Int>({ cand[it].box.centerY() / 16 }, { cand[it].box.left }))
            val combined = ordered.joinToString("") { cand[it].text }
            if (fieldWordsAgree(combined, words[wi].text)) {
                preAccepted += ordered
                consumed += wi
            }
        }
    }
    val accepted = cand.indices.mapNotNull { idx ->
        val node = cand[idx]
        if (idx in preAccepted) return@mapNotNull node
        val b = node.box
        val byGlyph = glyphHits[idx]
        if (byGlyph.isNotEmpty()) {
            val visual = byGlyph.sortedWith(compareBy<Pair<Rect, String>>({ it.first.centerY() / 12 }, { it.first.left }))
                .joinToString("") { it.second }
            if (fieldWordsAgree(node.text, visual)) {
                val vbox = Rect(byGlyph.first().first).also { r -> byGlyph.forEach { r.union(it.first) } }
                return@mapNotNull node.copy(visualBox = vbox)
            }
            disputed += Rect(b)
            return@mapNotNull null
        }
        val drawnIdx = words.indices.filter { wi ->
            val wb = words[wi].box
            b.contains(wb.centerX(), wb.centerY()) || wb.contains(b.centerX(), b.centerY())
        }
        if (drawnIdx.isEmpty()) return@mapNotNull null
        val visual = drawnIdx.sortedBy { words[it].box.left }.joinToString("") { words[it].text }
        val same = fieldWordsAgree(node.text, visual)
        consumed += drawnIdx
        if (!same) disputed += Rect(b)
        if (same) {
            val vbox = Rect(words[drawnIdx.first()].box).also { r -> drawnIdx.forEach { r.union(words[it].box) } }
            node.copy(visualBox = vbox)
        } else null
    }
    val leftoverWords = words.indices.filterNot { it in consumed }.map { words[it] }
    return accepted + leftoverWords +
        masks.map { fieldMask(it.box).copy(password = it.password, editable = it.editable, search = it.search) } +
        disputed.map(::fieldMask)
}

/** True when the first strong character of [text] reads right to left (Arabic, Hebrew, …). */
internal fun rightToLeft(text: String): Boolean {
    for (c in text) when (Character.getDirectionality(c)) {
        Character.DIRECTIONALITY_RIGHT_TO_LEFT, Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC -> return true
        Character.DIRECTIONALITY_LEFT_TO_RIGHT -> return false
    }
    return false
}

private fun sameRow(a: Rect, b: Rect): Boolean {
    val minH = minOf(a.height(), b.height())
    if (minH <= 0) return false
    val overlap = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
    return overlap * 2 >= minH || abs(b.centerY() - a.centerY()) * 2 <= minH
}

private fun edgePad(a: Rect, b: Rect): Int = minOf(6, minOf(a.height(), b.height()) / 6).coerceAtLeast(0)

private fun sameColumn(a: Rect, b: Rect): Boolean {
    val overlap = minOf(a.right, b.right) - maxOf(a.left, b.left)
    return overlap > 0 && (overlap * 10 >= minOf(a.width(), b.width()) * 3 ||
        a.centerX() in b.left until b.right || b.centerX() in a.left until a.right)
}

private fun boxDistanceSq(r: Rect, x: Int, y: Int): Long {
    val dx = when { x < r.left -> (r.left - x).toLong(); x > r.right -> (x - r.right).toLong(); else -> 0L }
    val dy = when { y < r.top -> (r.top - y).toLong(); y > r.bottom -> (y - r.bottom).toLong(); else -> 0L }
    return dx * dx + dy * dy
}

private val EMPTY_ANCHOR = El(0, "", Rect(), false)

/** A single immutable observation. The picker and later reads run exactly the same resolver. */
internal class FieldPage(
    val activity: String, elements: List<El>, val version: Long, val checkedAt: Long,
    frameW: Int = 0, frameH: Int = 0,
) {
    private val excluded = elements.filter { el ->
        el.privateField || el.text.length > 80 || el.text.endsWith("…") || el.text.endsWith("...") ||
            ShotStore.REF in ScreenText.clean(el.text, maxLen = 0)
    }.map { Rect(it.box) }
    private fun usable(el: El) = !el.placeholder && !el.iconButton && !el.detected && !el.scrollable && !el.box.isEmpty &&
        el.text.isNotBlank() && excluded.none { Rect.intersects(it, el.box) }
    private val cells = elements.filter { it.textBoxes.isEmpty() && usable(it) }
        .map { it.copy(text = ScreenText.clean(it.text), box = Rect(it.box)) }.filter { it.text.isNotBlank() }
    private val normW: Int = if (frameW > 0) frameW else maxOf(1, elements.maxOfOrNull { it.box.right } ?: 1000)
    private val normH: Int = if (frameH > 0) frameH else maxOf(1, elements.maxOfOrNull { it.box.bottom } ?: 1000)

    private fun unique(matches: List<El>): El = when (matches.size) {
        0 -> throw ActionError("NOT_FOUND", tr(S.field_missing))
        1 -> matches.single()
        else -> throw ActionError("AMBIGUOUS", tr(S.field_ambiguous))
    }

    private fun toPermille(r: Rect): Rect = Rect(
        (r.left * 1000 / normW).coerceIn(0, 1000),
        (r.top * 1000 / normH).coerceIn(0, 1000),
        (r.right * 1000 / normW).coerceIn(1, 1000),
        (r.bottom * 1000 / normH).coerceIn(1, 1000),
    )

    private fun fromPermille(r: Rect): Rect = Rect(
        (r.left * normW / 1000).coerceIn(0, normW),
        (r.top * normH / 1000).coerceIn(0, normH),
        (r.right * normW / 1000).coerceIn(0, normW),
        (r.bottom * normH / 1000).coerceIn(0, normH),
    )

    fun pick(bounds: Rect): El {
        if (bounds.width() == 1 && bounds.height() == 1) {
            val x = bounds.left; val y = bounds.top
            val inside = cells.filter { it.box.contains(x, y) }
            if (inside.isNotEmpty()) {
                return inside.minBy { it.box.width().toLong() * it.box.height() }
            }
            val nearby = cells.map { it to boxDistanceSq(it.box, x, y) }
                .filter { it.second <= 24L * 24L }
                .sortedBy { it.second }
            if (nearby.size == 1 || (nearby.size >= 2 && nearby[0].second * 4 < nearby[1].second)) {
                return nearby.first().first
            }
            throw ActionError("NOT_FOUND", tr(S.field_pick_empty))
        }
        val hits = cells.filter { bounds.contains(it.box.centerX(), it.box.centerY()) }
        if (hits.size == 1) return hits.single()
        if (hits.size > 1) throw ActionError("AMBIGUOUS", tr(S.field_pick_multiple))
        val visualHits = cells.filter { cell ->
            val vb = cell.visualBox ?: return@filter false
            bounds.contains(vb.centerX(), vb.centerY())
        }
        return when (visualHits.size) {
            0 -> throw ActionError("NOT_FOUND", tr(S.field_pick_empty))
            1 -> visualHits.single()
            else -> throw ActionError("AMBIGUOUS", tr(S.field_pick_multiple))
        }
    }

    private fun detectLayout(label: El, value: El): FieldLayout? {
        val a = label.box; val b = value.box
        val pad = edgePad(a, b)
        val rtl = rightToLeft(label.text)
        if (sameRow(a, b)) {
            val onValueSide = if (rtl) b.right <= a.left + pad && b.centerX() < a.centerX()
                else b.left >= a.right - pad && b.centerX() > a.centerX()
            return if (onValueSide) FieldLayout.BESIDE else null
        }
        if (sameColumn(a, b)) {
            val maxGap = minOf(a.height(), b.height()) * 5 / 2
            val belowGap = b.top - a.bottom
            if (belowGap in -pad..maxGap && b.centerY() > a.centerY()) return FieldLayout.BELOW
            val aboveGap = a.top - b.bottom
            if (aboveGap in -pad..maxGap && b.centerY() < a.centerY()) return FieldLayout.ABOVE
        }
        return null
    }

    private fun inferLayout(label: El, value: El): FieldLayout = detectLayout(label, value) ?: FieldLayout.BESIDE

    private fun detectPagePlacement(page: El, label: El, value: El): PagePlacement {
        val topY = minOf(label.box.top, value.box.top)
        val bottomY = maxOf(label.box.bottom, value.box.bottom)
        val pad = edgePad(page.box, label.box)
        return when {
            page.box.bottom <= topY + pad -> PagePlacement.ABOVE
            page.box.top >= bottomY - pad -> PagePlacement.BELOW
            else -> PagePlacement.ANY
        }
    }

    /**
     * Immediate step-2 picker validation on a frozen capture so invalid pairs never trap the user at step 3 with
     * misleading "page changed" messages.
     */
    internal fun validateStep2(value: El, label: El) {
        if (label == value || label.box == value.box) {
            throw ActionError("INVALID_ARGS", tr(S.field_pick_same_cell))
        }
        if (cells.count { fieldWordsAgree(it.text, label.text) } > 1) {
            throw ActionError("AMBIGUOUS", tr(S.field_label_duplicate, label.text))
        }
        val layout = detectLayout(label, value)
        if (layout == null) {
            val rtl = rightToLeft(label.text)
            val pad = edgePad(label.box, value.box)
            val reversedRow = sameRow(label.box, value.box) && (
                if (rtl) value.box.left >= label.box.right - pad && value.box.centerX() > label.box.centerX()
                else value.box.right <= label.box.left + pad && value.box.centerX() < label.box.centerX()
            )
            if (reversedRow) {
                throw ActionError("INVALID_ARGS", tr(S.field_pick_order_reversed, label.text, value.text))
            }
            throw ActionError("INVALID_ARGS", tr(S.field_pick_bad_relation, value.text, label.text))
        }
        if (layout == FieldLayout.BESIDE) {
            if (excluded.any { slotMatches(label, FieldLayout.BESIDE, it) }) {
                throw ActionError("NOT_FOUND", tr(S.field_missing))
            }
            val matches = cells.filter { it !== label && slotMatches(label, FieldLayout.BESIDE, it.box) }
            if (matches.size > 1) throw ActionError("AMBIGUOUS", tr(S.field_ambiguous))
            if (matches.singleOrNull() != value) throw ActionError("NOT_FOUND", tr(S.field_missing))
        } else {
            val below = layout == FieldLayout.BELOW
            fun gap(b: Rect) = if (below) b.top - label.box.bottom else label.box.top - b.bottom
            val column = cells.filter { it !== label && gap(it.box) >= -edgePad(label.box, it.box) && sameColumn(label.box, it.box) &&
                (if (below) it.box.centerY() > label.box.centerY() else it.box.centerY() < label.box.centerY()) }
            val first = column.minByOrNull { gap(it.box) }
            if (first != value) throw ActionError("NOT_FOUND", tr(S.field_missing))
            val parsed = FieldValue.parse(value.text)
            val numeric = parsed.number != null
            val firstGap = gap(first.box).coerceAtLeast(0)
            val farEdge = firstGap + first.box.height()
            if (excluded.any { sameColumn(label.box, it) && gap(it) in -edgePad(label.box, it)..farEdge }) {
                throw ActionError("NOT_FOUND", tr(S.field_missing))
            }
            if (below) {
                val localEnd = if (numeric) farEdge + minOf(label.box.height(), first.box.height())
                    else farEdge + minOf(label.box.height(), first.box.height()) / 2
                if (column.any { other ->
                    other !== first && (sameRow(first.box, other.box) ||
                        ((gap(other.box) <= localEnd || (numeric && slotMatches(label, layout, other.box))) &&
                            FieldValue.parse(other.text).let { (it.number != null) == numeric && it.unit == parsed.unit }))
                }) throw ActionError("AMBIGUOUS", tr(S.field_ambiguous))
            }
        }
    }

    /** Result of 1-tap smart selection on a frozen [FieldPage]. */
    internal sealed interface SmartPick {
        data class Matched(val match: FieldMatch) : SmartPick
        data class NeedLabel(val value: El) : SmartPick
        data class NeedPage(val value: El, val label: El) : SmartPick
    }

    /**
     * Rank unique stable text landmarks anywhere on screen:
     * top toolbar/heading first, then bottom tabs/keypads, then side landmarks.
     * Supports screens whose titles sit at the bottom or alongside the target.
     */
    private fun rankedPageMarkers(topY: Int, bottomY: Int, exclude: Set<El>): List<El> =
        cells.filter { c ->
            c !in exclude &&
                fieldTextValid(c.text) &&
                FieldValue.parse(c.text).number == null &&
                cells.count { fieldWordsAgree(it.text, c.text) } == 1
        }.sortedWith(
            compareByDescending<El> { it.box.bottom <= topY + edgePad(it.box, it.box) }
                .thenByDescending { it.toolbarTitle }
                .thenByDescending { it.heading }
                .thenByDescending { it.box.top >= bottomY - edgePad(it.box, it.box) }
                .thenByDescending { it.fromA11y && it.plain }
                .thenBy { it.box.top / 160 }
                .thenByDescending { it.box.height() }
                .thenBy { it.box.top }
        )

    /** Auto-complete the best unique page marker anywhere on screen (or activity-only when none exists). */
    internal fun autoCompletePage(value: El, label: El): FieldMatch? {
        val topY = minOf(value.box.top, label.box.top)
        val bottomY = maxOf(value.box.bottom, label.box.bottom)
        for (marker in rankedPageMarkers(topY, bottomY, setOf(value, label))) {
            val m = runCatching { select(value, label, marker) }.getOrNull() ?: continue
            if (m.value == value && m.label == label && m.page == marker) return m
        }
        return runCatching { selectWithoutPage(value, label) }.getOrNull()
    }

    /** Build a safe normalized slot around [tapped] for standalone values (calculator output, game HUD numbers). */
    private fun selectRegion(tapped: El, userBox: Rect?): FieldMatch? {
        val parsed = FieldValue.parse(tapped.text)
        val marker = rankedPageMarkers(tapped.box.top, tapped.box.bottom, setOf(tapped)).firstOrNull()
        val placement = if (marker != null) detectPagePlacement(marker, tapped, tapped) else PagePlacement.NONE
        val candidateBox = if (userBox != null && (userBox.width() > 1 || userBox.height() > 1) &&
            userBox.contains(tapped.box.centerX(), tapped.box.centerY()) &&
            cells.count { userBox.contains(it.box.centerX(), it.box.centerY()) } == 1 &&
            excluded.none { Rect.intersects(it, userBox) }
        ) {
            Rect(userBox)
        } else {
            val padX = minOf(tapped.box.height().coerceAtLeast(12), 40)
            val padY = minOf((tapped.box.height() / 3).coerceAtLeast(6), 18)
            val grown = Rect(
                (tapped.box.left - padX).coerceAtLeast(0),
                (tapped.box.top - padY).coerceAtLeast(0),
                (tapped.box.right + padX).coerceAtMost(normW),
                (tapped.box.bottom + padY).coerceAtMost(normH),
            )
            if (cells.count { grown.contains(it.box.centerX(), it.box.centerY()) } == 1 &&
                excluded.none { Rect.intersects(it, grown) }) grown else Rect(tapped.box)
        }
        val region = toPermille(candidateBox)
        val labelName = marker?.text ?: activity.substringAfterLast('.').removeSuffix("Activity").ifBlank { tr(S.field_region_label) }
        val rule = FieldRule(
            activity = activity,
            page = marker?.text.orEmpty(),
            label = labelName,
            numeric = parsed.number != null,
            unit = parsed.unit,
            between = null,
            layout = FieldLayout.REGION,
            pagePlacement = placement,
            region = region,
        )
        val match = runCatching { resolve(rule) }.getOrNull() ?: return null
        return match.takeIf { it.value == tapped }
    }

    /**
     * 1-tap smart field inference:
     * 1-4) Semantic label-anchored pairing (Settings, lists, cards — works with top, bottom, side, or no title).
     * 5) Standalone display / game HUD region readout (Calculator `30`, icon + number `145/160` with no text label).
     */
    internal fun smartSelect(tapped: El, userBox: Rect? = null): SmartPick {
        var fallbackNeedPage: SmartPick.NeedPage? = null
        fun tryPair(value: El, label: El): SmartPick.Matched? {
            if (label == value || !fieldTextValid(label.text)) return null
            if (cells.count { fieldWordsAgree(it.text, label.text) } != 1) return null
            if (runCatching { validateStep2(value, label) }.isFailure) return null
            val matched = autoCompletePage(value, label)
            if (matched != null) return SmartPick.Matched(matched)
            if (fallbackNeedPage == null) fallbackNeedPage = SmartPick.NeedPage(value, label)
            return null
        }

        // 1) Tapped cell is the value beside a unique label on the same row.
        val besideLabels = cells.filter { lbl -> lbl != tapped && detectLayout(lbl, tapped) == FieldLayout.BESIDE }
            .sortedWith(
                compareBy<El> { FieldValue.parse(it.text).number != null }
                    .thenBy { abs(tapped.box.left - it.box.right).coerceAtMost(abs(it.box.left - tapped.box.right)) }
            )
        for (lbl in besideLabels) tryPair(value = tapped, label = lbl)?.let { return it }

        // 2) Tapped cell is the label of a unique value on the same row.
        if (fieldTextValid(tapped.text) && cells.count { fieldWordsAgree(it.text, tapped.text) } == 1) {
            val besideValues = cells.filter { v -> v != tapped && detectLayout(tapped, v) == FieldLayout.BESIDE }
            if (besideValues.size == 1) {
                tryPair(value = besideValues.single(), label = tapped)?.let { return it }
            }
        }

        // 3) Tapped cell is a vertical value under/above a label.
        val tappedIsNumeric = FieldValue.parse(tapped.text).number != null
        val verticalLabels = cells.mapNotNull { lbl ->
            if (lbl == tapped) return@mapNotNull null
            val lay = detectLayout(lbl, tapped) ?: return@mapNotNull null
            if (lay != FieldLayout.BELOW && lay != FieldLayout.ABOVE) return@mapNotNull null
            if (lay == FieldLayout.ABOVE && !tappedIsNumeric) return@mapNotNull null
            if (FieldValue.parse(lbl.text).number != null && !tappedIsNumeric) return@mapNotNull null
            val gap = (if (lay == FieldLayout.BELOW) tapped.box.top - lbl.box.bottom else lbl.box.top - tapped.box.bottom).coerceAtLeast(0)
            val minH = minOf(lbl.box.height(), tapped.box.height())
            if (!tappedIsNumeric && gap > minH * 4 / 3) return@mapNotNull null
            Triple(lbl, lay, gap)
        }.sortedWith(
            compareBy<Triple<El, FieldLayout, Int>> { FieldValue.parse(it.first.text).number != null }
                .thenBy { it.second != FieldLayout.BELOW }
                .thenBy { it.third }
        )
        for ((lbl, _, _) in verticalLabels) tryPair(value = tapped, label = lbl)?.let { return it }

        // 4) Tapped cell is the label above/below a tight vertical value.
        if (fieldTextValid(tapped.text) && cells.count { fieldWordsAgree(it.text, tapped.text) } == 1) {
            val verticalValues = cells.mapNotNull { v ->
                if (v == tapped) return@mapNotNull null
                val lay = detectLayout(tapped, v) ?: return@mapNotNull null
                if (lay != FieldLayout.BELOW && lay != FieldLayout.ABOVE) return@mapNotNull null
                val vNumeric = FieldValue.parse(v.text).number != null
                if (lay == FieldLayout.ABOVE && !vNumeric) return@mapNotNull null
                val gap = (if (lay == FieldLayout.BELOW) v.box.top - tapped.box.bottom else tapped.box.top - v.box.bottom).coerceAtLeast(0)
                val minH = minOf(tapped.box.height(), v.box.height())
                if (!vNumeric && gap > minH) return@mapNotNull null
                Triple(v, lay, gap)
            }.sortedWith(
                compareBy<Triple<El, FieldLayout, Int>> { it.second != FieldLayout.BELOW }
                    .thenBy { it.third }
            )
            verticalValues.firstOrNull()?.let { (v, _, _) ->
                tryPair(value = v, label = tapped)?.let { return it }
            }
        }

        // 5) Standalone display / game HUD value with no text label (e.g. Calculator `30`, `[icon] 145/160`).
        selectRegion(tapped, userBox)?.let { return SmartPick.Matched(it) }

        return fallbackNeedPage ?: SmartPick.NeedLabel(tapped)
    }

    /**
     * Step-3 picker validation + selection on a frozen capture: supports top, bottom, and side page landmarks.
     */
    internal fun validateAndSelect(value: El, label: El, page: El): FieldMatch {
        if (page == value || page == label || page.box == value.box || page.box == label.box) {
            throw ActionError("INVALID_ARGS", tr(S.field_pick_same_cell))
        }
        if (cells.count { fieldWordsAgree(it.text, page.text) } > 1) {
            throw ActionError("AMBIGUOUS", tr(S.field_page_duplicate, page.text))
        }
        validateStep2(value, label)
        return select(value, label, page)
    }

    fun select(value: El, label: El, page: El): FieldMatch {
        val parsed = FieldValue.parse(value.text)
        val layout = inferLayout(label, value)
        val placement = detectPagePlacement(page, label, value)
        val betweenCount = if (placement == PagePlacement.ABOVE) between(page, label, value) else null
        val rule = FieldRule(activity, page.text, label.text, parsed.number != null, parsed.unit,
            betweenCount, layout, placement)
        val match = resolve(rule)
        if (match.value != value || match.label != label || match.page != page) fieldChanged()
        return match
    }

    private fun selectWithoutPage(value: El, label: El): FieldMatch {
        val parsed = FieldValue.parse(value.text)
        val layout = inferLayout(label, value)
        val rule = FieldRule(activity, "", label.text, parsed.number != null, parsed.unit,
            between = null, layout = layout, pagePlacement = PagePlacement.NONE)
        val match = resolve(rule)
        if (match.value != value || match.label != label) fieldChanged()
        return match
    }

    /** Lines alone on their row (headings) between the top marker and the label/value pair, over their columns. */
    private fun between(page: El, label: El, value: El): Int {
        val left = minOf(label.box.left, value.box.left)
        val right = maxOf(label.box.right, value.box.right)
        val targetTop = minOf(label.box.top, value.box.top)
        return cells.count { c ->
            c !== page && c !== label && c !== value && c.box.top >= page.box.bottom && c.box.bottom <= targetTop &&
                c.box.right > left && c.box.left < right && cells.none { it !== c && sameRow(it.box, c.box) }
        }
    }

    private fun slotMatches(label: El, layout: FieldLayout, b: Rect): Boolean {
        val a = label.box
        val pad = edgePad(a, b)
        return when (layout) {
            FieldLayout.BESIDE -> {
                val rtl = rightToLeft(label.text)
                (if (rtl) b.right <= a.left + pad && b.centerX() < a.centerX()
                    else b.left >= a.right - pad && b.centerX() > a.centerX()) && sameRow(a, b)
            }
            FieldLayout.BELOW, FieldLayout.ABOVE -> {
                val below = layout == FieldLayout.BELOW
                val gap = if (below) b.top - a.bottom else a.top - b.bottom
                gap in -pad..(minOf(a.height(), b.height()) * 5 / 2) && sameColumn(a, b) &&
                    (if (below) b.centerY() > a.centerY() else b.centerY() < a.centerY())
            }
            FieldLayout.REGION -> false
        }
    }

    fun resolve(rule: FieldRule): FieldMatch {
        if (activity != rule.activity) fieldChanged()
        val page = if (rule.pagePlacement == PagePlacement.NONE || rule.page.isEmpty()) EMPTY_ANCHOR
            else unique(cells.filter { fieldWordsAgree(it.text, rule.page) })

        if (rule.layout == FieldLayout.REGION) {
            val reg = rule.region ?: fieldChanged()
            val pxBox = fromPermille(reg)
            if (excluded.any { Rect.intersects(it, pxBox) }) throw ActionError("NOT_FOUND", tr(S.field_missing))
            val hits = cells.filter { it !== page && pxBox.contains(it.box.centerX(), it.box.centerY()) }
            val value = unique(hits)
            when (rule.pagePlacement) {
                PagePlacement.ABOVE -> if (page.box.bottom > value.box.top + edgePad(page.box, value.box)) fieldChanged()
                PagePlacement.BELOW -> if (page.box.top < value.box.bottom - edgePad(page.box, value.box)) fieldChanged()
                PagePlacement.ANY, PagePlacement.NONE -> {}
            }
            val parsed = FieldValue.parse(value.text)
            if ((parsed.number != null) != rule.numeric || parsed.unit != rule.unit) fieldChanged()
            return FieldMatch(rule, value, value, page, version, checkedAt)
        }

        val label = unique(cells.filter { fieldWordsAgree(it.text, rule.label) })
        when (rule.pagePlacement) {
            PagePlacement.ABOVE -> if (page.box.bottom > label.box.top + edgePad(page.box, label.box)) fieldChanged()
            PagePlacement.BELOW -> if (page.box.top < label.box.bottom - edgePad(page.box, label.box)) fieldChanged()
            PagePlacement.ANY, PagePlacement.NONE -> {}
        }
        val value = when (rule.layout) {
            FieldLayout.BESIDE -> {
                if (excluded.any { slotMatches(label, FieldLayout.BESIDE, it) }) throw ActionError("NOT_FOUND", tr(S.field_missing))
                unique(cells.filter { it !== label && it !== page && slotMatches(label, FieldLayout.BESIDE, it.box) })
            }
            FieldLayout.BELOW, FieldLayout.ABOVE -> {
                val below = rule.layout == FieldLayout.BELOW
                fun gap(b: Rect) = if (below) b.top - label.box.bottom else label.box.top - b.bottom
                val column = cells.filter { it !== label && it !== page &&
                    (rule.pagePlacement != PagePlacement.ABOVE || it.box.top + edgePad(page.box, it.box) >= page.box.bottom) &&
                    gap(it.box) >= -edgePad(label.box, it.box) && sameColumn(label.box, it.box) &&
                    (if (below) it.box.centerY() > label.box.centerY() else it.box.centerY() < label.box.centerY()) }
                val first = column.minByOrNull { gap(it.box) }
                    ?.takeIf { slotMatches(label, rule.layout, it.box) }
                    ?: throw ActionError("NOT_FOUND", tr(S.field_missing))
                val farEdge = gap(first.box).coerceAtLeast(0) + first.box.height()
                if (excluded.any { sameColumn(label.box, it) && gap(it) in -edgePad(label.box, it)..farEdge })
                    throw ActionError("NOT_FOUND", tr(S.field_missing))
                val localEnd = if (rule.numeric) farEdge + minOf(label.box.height(), first.box.height())
                    else farEdge + minOf(label.box.height(), first.box.height()) / 2
                if (column.any { other ->
                    other !== first && (sameRow(first.box, other.box) ||
                        ((gap(other.box) <= localEnd || (rule.numeric && slotMatches(label, rule.layout, other.box))) &&
                            FieldValue.parse(other.text).let { (it.number != null) == rule.numeric && it.unit == rule.unit }))
                }) throw ActionError("AMBIGUOUS", tr(S.field_ambiguous))
                first
            }
            FieldLayout.REGION -> fieldChanged()
        }
        if (rule.pagePlacement == PagePlacement.ABOVE && rule.between != null && between(page, label, value) != rule.between)
            throw ActionError("NOT_FOUND", tr(S.field_page_section))
        val parsed = FieldValue.parse(value.text)
        if ((parsed.number != null) != rule.numeric || parsed.unit != rule.unit) fieldChanged()
        return FieldMatch(rule, value, label, page, version, checkedAt)
    }
}

internal fun fieldChanged(): Nothing = throw ActionError("STALE_ELEMENT", tr(S.field_changed))

/** Lives only with the answered question. The random suffix also prevents collisions after restart.
 * The expiry is absolute on the monotonic clock. Reading cannot renew it. */
internal class FieldTicket(
    askId: Int, private val owner: String, private val token: String, private val session: String,
    private val generation: Long, private val rule: FieldRule,
) {
    val id = "f$askId-" + UUID.randomUUID()
    private val issued = Clock.monoMs()
    fun requireRule(key: String, caller: Call, sid: String, currentGeneration: Long): FieldRule {
        if (key != id || caller.runOwner != owner || caller.tokenId != token || caller.session != session ||
            sid != session || generation != currentGeneration || Clock.monoMs() - issued !in 0L until TTL_MS)
            fieldChanged()
        return rule
    }

    companion object {
        const val TTL_MS = 10 * 60_000L
    }
}
