package com.kilon.agentvscreen.cmd

import android.graphics.Rect
import com.kilon.agentvscreen.I18n
import com.kilon.agentvscreen.api.AgentLedger
import com.kilon.agentvscreen.core.VScreenMap
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Kept notes and lessons are brought to the agent when it can use them: entering an app (however it got there), on a
 * lesson's starting page, when stuck, and at `done` after a step that worked only after a miss. Each once per session.
 * Two unrelated made-up apps, both languages: nothing here depends on what an app is.
 */
@RunWith(RobolectricTestRunner::class)
class KeptRecallTest {

    @Before fun setUp() {
        KeptRecall.clear(); Loud.resetForTest(); ActHold.sdkIntFn = { 34 }; I18n.choice = I18n.Lang.ZH
    }
    @After fun tearDown() {
        KeptRecall.clear(); Loud.resetForTest(); ActHold.resetForTest(); I18n.choice = I18n.Lang.AUTO
    }

    private fun page(app: String, act: String?, vararg words: String) =
        JSONObject().put("app", app).put("activity", act ?: JSONObject.NULL).put("words", JSONArray(words.toList()))

    private fun shows(vararg words: String): (String) -> Boolean = { w -> val p = TextPat(w); words.any { p.hit(it) } }

    private fun mapFor(pkg: String): VScreenMap.AppMap = VScreenMap.AppMap(pkg).apply {
        notes += VScreenMap.Note(1, "old general note", 1_000L)
        notes += VScreenMap.Note(2, "on the search page, the box is under the banner", 500L, page = page(pkg, "$pkg.Search", "Search", "History"))
        notes += VScreenMap.Note(3, "newest note", 3_000L)
        notes += VScreenMap.Note(4, "x".repeat(200), 2_000L)
        segments += VScreenMap.Segment("find", "tap Search; type {1} until text:{1}", 10L, 2, start = page(pkg, "$pkg.Home", "Home", "Feed", "Search"),
            taught = true, asked = "look up an item:find", lastUsedAt = 50L)
        segments += VScreenMap.Segment("refresh", "swipe down until change", 20L, 0)
    }

    @Test
    fun entryOncePerSessionRankedByPageWithUsageAndPurpose() {
        for ((lang, pkg) in listOf(I18n.Lang.ZH to "com.example.alpha", I18n.Lang.EN to "org.sample.beta")) {
            I18n.choice = lang; KeptRecall.clear()
            val m = mapFor(pkg)
            val onSearch = shows("Search", "History", "Results")
            val first = KeptRecall.lines("s1", pkg, "$pkg/$pkg.Search", onSearch, failed = false, map = m)
            assertEquals(first.toString(), 1, first.size)
            val line = first[0]
            // The note written on this page comes first, even though it is the oldest.
            assertTrue(line, line.indexOf("2. on the search page") in 0 until line.indexOf("3. newest note"))
            assertFalse("only ${KeptRecall.MAX_NOTES} notes: $line", line.contains("old general note"))
            assertTrue("long notes are clipped: $line", !line.contains("x".repeat(KeptRecall.NOTE_CHARS)) && line.contains("…"))
            assertTrue("blanks of a segment are said: $line", line.contains("use find <1>"))
            assertTrue("what a lesson shows is said: $line", line.contains("look up an item"))
            assertTrue(line, line.contains("use refresh"))
            assertFalse("steps are not expanded: $line", line.contains("swipe down"))
            // Said once: the next reply in the same app adds nothing.
            assertTrue(KeptRecall.lines("s1", pkg, "$pkg/$pkg.Search", onSearch, false, m).isEmpty())
            // Another session hears it too.
            assertEquals(1, KeptRecall.lines("s2", pkg, "$pkg/$pkg.Search", onSearch, false, m).size)
            // A launch is a new start: said again.
            KeptRecall.fresh("s1", pkg)
            assertEquals(1, KeptRecall.lines("s1", pkg, "$pkg/$pkg.Search", onSearch, false, m).size)
        }
    }

    @Test
    fun lessonStartPageIsPointedOutOnceAndNotAfterUse() {
        val pkg = "com.example.alpha"
        val m = mapFor(pkg)
        val home = shows("Home", "Search", "Feed")
        // Entering on the start page: the entry and the start hint.
        val l1 = KeptRecall.lines("s", pkg, "$pkg/$pkg.Home", home, false, m)
        assertEquals(l1.toString(), 2, l1.size)
        assertTrue(l1[1], l1[1].contains("find") && l1[1].contains("use find <1>"))
        // Not again on the next reply.
        assertTrue(KeptRecall.lines("s", pkg, "$pkg/$pkg.Home", home, false, m).isEmpty())
        // A page without the start's words is not its start; a segment without a start is never "here".
        assertTrue(KeptRecall.startsHere(m, pkg, "$pkg/$pkg.Other", shows("Cart")).isEmpty())
        // Already used in this session: not pointed out.
        KeptRecall.clear()
        KeptRecall.used("t", pkg, "find")
        assertEquals(1, KeptRecall.lines("t", pkg, "$pkg/$pkg.Home", home, false, m).size)
        // Another app with the same words is not this app's start.
        assertTrue(KeptRecall.startsHere(m, "org.other.app", "org.other.app/.Home", home).isEmpty())
    }

    @Test
    fun stuckPointsToKeptOrSuggestsTeachAfterRepeatedMisses() {
        for (lang in listOf(I18n.Lang.ZH, I18n.Lang.EN)) {
            I18n.choice = lang; KeptRecall.clear()
            val pkg = "com.example.alpha"
            val m = mapFor(pkg)
            val other = shows("Cart")
            KeptRecall.lines("s", pkg, "$pkg/$pkg.Cart", other, false, m) // entry said
            val stuck = KeptRecall.lines("s", pkg, "$pkg/$pkg.Cart", other, failed = true, map = m)
            assertEquals(stuck.toString(), 1, stuck.size)
            assertTrue(stuck[0], stuck[0].contains("use find <1>") && stuck[0].contains("4"))
            assertTrue("once per page", KeptRecall.lines("s", pkg, "$pkg/$pkg.Cart", other, true, m).isEmpty())

            // Nothing kept: a lesson is suggested only after repeated misses on the same page.
            val bare = "org.sample.beta"
            assertTrue(KeptRecall.lines("s", bare, "$bare/.Pay", other, true, null).isEmpty())
            val teach = KeptRecall.lines("s", bare, "$bare/.Pay", other, true, null)
            assertEquals(teach.toString(), 1, teach.size)
            assertTrue(teach[0], teach[0].contains("teach"))
            assertTrue(KeptRecall.lines("s", bare, "$bare/.Pay", other, true, null).isEmpty())
            // A success in between starts the count again.
            val fresh = "net.third.app"
            KeptRecall.lines("s", fresh, "$fresh/.A", other, true, null)
            KeptRecall.lines("s", fresh, "$fresh/.A", other, false, null)
            assertTrue(KeptRecall.lines("s", fresh, "$fresh/.A", other, true, null).isEmpty())
        }
    }

    @Test
    fun doneAsksForANoteOnlyAfterARecoveryWithoutNote() {
        val pkg = "com.example.alpha"
        val none = shows()
        assertNull(KeptRecall.doneHint("s") { it })
        KeptRecall.lines("s", pkg, "$pkg/.A", none, false, null)
        assertNull("no miss, nothing to ask", KeptRecall.doneHint("s") { it })
        KeptRecall.lines("s", pkg, "$pkg/.A", none, true, null)
        KeptRecall.lines("s", pkg, "$pkg/.A", none, false, null)
        val hint = KeptRecall.doneHint("s") { "Alpha" }
        assertTrue(hint, hint!!.contains("Alpha") && hint.contains("note"))
        assertNull("asked once", KeptRecall.doneHint("s") { it })
        // A note written after the recovery: not asked.
        KeptRecall.lines("s", pkg, "$pkg/.A", none, true, null)
        KeptRecall.lines("s", pkg, "$pkg/.A", none, false, null)
        KeptRecall.noted("s", pkg)
        assertNull(KeptRecall.doneHint("s") { it })
    }

    private fun command(sid: String, sub: String, vararg args: String) =
        KeptRecall.onCommand(sid, sub, VScreenOptions.args(sub, args.toList()))

    private fun zoom(sid: String, pkg: String? = "a", display: Int = 7, x: Int = 10): String? {
        command(sid, "look", "$x,10,90,90")
        return KeptRecall.zoomHint(sid, pkg, display, Rect(x, 10, 90, 90))
    }

    private fun look(sid: String, ms: Long, pkg: String = "a", moving: Boolean = true): String? {
        command(sid, "look")
        return KeptRecall.lookHint(sid, pkg, 7, ms, moving)
    }

    private val flow = "tap 50 50; type apple; key back"
    private fun act(
        sid: String, body: String = "tap 50 50", pkg: String = "a", point: Pair<Int, Int> = 50 to 50,
        before: Boolean = false, failedBefore: Boolean = false, hasBefore: Boolean = false,
        error: String? = null, recalled: Boolean = false,
    ): String? {
        val args = VScreenOptions.args("act", listOf(body, "--fast"))
        KeptRecall.onCommand(sid, "act", args)
        val steps = Steps.parseAll(args.positional.joinToString(" "))
        val ctx = ActLoudCtx(steps, null, false, false, pkg, null, before, 0L, false,
            hasBefore = hasBefore || failedBefore, beforeFailed = failedBefore, segmentSig = segmentSig(steps))
        val notes = Notes().apply { if (error != null) add(error, error) }
        val outcome = when (notes.firstBlocking()) { null -> "done"; "STEP_MISSED" -> "missed"; else -> "refused" }
        val reasons = loudReasons(LoudInput(outcome = outcome, beforeChanged = before))
        val tap = StepOut("1", steps.first().raw, "done", "").also {
            it.point = point; it.isAgentTap = steps.first().kind == StepKind.TAP
        }
        return KeptRecall.actHint(sid, pkg, 7, ctx, listOf(tap), outcome, reasons, notes, recalled)
    }

    private fun popup(sid: String, sig: String = "p") = KeptRecall.sawPopup(sid, "a", 7, KeptRecall.Popup(Rect(30, 30, 80, 80), sig))

    @Test fun sameCropNeedsThreeSuccessfulReadsAndUsesTheCallerNotTheOwner() {
        val s = "owner"
        repeat(3) { assertNull(zoom(s, null)) }
        repeat(2) { assertNull(zoom(s, "b")) }
        repeat(2) { assertNull(zoom(s)) }
        repeat(2) { assertNull(zoom(s, display = 8)) }
        repeat(2) { assertNull(zoom(s)) }
        assertNull(zoom(s, x = 20))
        repeat(2) { assertNull(zoom(s)) }
        KeptRecall.zoomHint(s, "a", 7, null) // no saved picture
        repeat(2) { assertNull(zoom(s)) }
        command(s, "frames")
        repeat(2) { assertNull(zoom(s)) }
        Call.with(Call("reader", scopes = setOf("look"))) {
            repeat(2) { assertNull(zoom(s)) }
            val hint = zoom(s)!!
            for (part in listOf("ask --field \"<question>\"", "field.id", "look --field <id>", "10 minutes")) assertTrue(hint, part in hint)
            KeptRecall.fresh(s, "a")
            repeat(3) { assertNull(zoom(s)) }
        }
        assertTrue(zoom(s)!!.contains("ask --field"))
        assertNull(zoom(s))
    }

    @Test fun onlyAnImmediateNearbyTapCountsAndOneHintWinsEvenOnAQuietReply() {
        val s = "popup"
        popup(s); command(s, "look"); assertNull(act(s))
        popup(s); assertNull(act(s, point = 500 to 500))
        popup(s); assertNull(act(s, "press 50 50"))
        popup(s); assertNull(act(s, hasBefore = true))
        popup(s); assertNull(act(s, error = "NOT_FOUND"))
        popup(s); assertNull(act(s, flow))
        popup(s); val hint = act(s, flow)!!
        assertTrue(hint, "act --on \"<cond> => <step>\"" in hint && "note before" in hint && "payment" in hint && "authorization" in hint)
        assertFalse("don't combine two hints", "note save" in hint)
        val card = PageBook.Card(1, "a/.Home", emptyList(), "Home", seenTurn = 1, version = 1)
        val short = formatShortReply(1, card, emptyList(), 100L, emptyList(), Notes().apply { this += hint })
        assertTrue(hint in short && quietEscapeLine() in short)
        assertTrue(act(s, flow)!!.contains("note save"))
        repeat(2) { popup(s); assertNull(act(s, flow)) }
        popup("other"); assertNull(act("other")); popup("other", "different"); assertNull(act("other"))
    }

    @Test fun repeatedActionStructureIgnoresTypedValuesButNotTargetsOrFailure() {
        for (body in listOf("wait 1s; wait 1s; wait 1s", "tap 1 2; wait 1s; key back", "use saved; $flow")) {
            assertNull(segmentSig(Steps.parseAll(body)))
        }
        val s = "flow"
        assertNull(act(s, flow)); assertNull(act(s, flow, pkg = "b")); assertNull(act(s, flow))
        assertNull(act(s, flow.replace("50", "80"))); assertNull(act(s, flow))
        assertNull(act(s, flow, error = "STEP_MISSED")); assertNull(act(s, flow))
        assertNull(act(s, flow, recalled = true))
        val hint = act(s, flow.replace("apple", "secret"))!!
        assertTrue(hint, "note save <name> \"<steps>\"" in hint && "secret" !in hint)
        assertNull(act(s, flow))
    }

    @Test fun recoveryDoesNotSpendFlowCoachingAndANewPreludeGetsItsOwnBareHint() {
        val s = "default"
        for (failed in listOf(true, false)) KeptRecall.lines(s, "a", null, shows(), failed, null)
        assertFalse("note save" in KeptRecall.doneHint(s) { it }!!)
        KeptRecall.fresh(s, "a")
        val taps = "tap 清除; tap 3; tap 8"
        val hints = List(5) { act(s, taps) }.filterNotNull()
        assertTrue("note save" in hints.single())
        command(s, "act", "tap 6", "--bare")
        command(s, "note", "before", "wait text:QA2366NONE max 500ms")
        assertTrue("--bare" in act(s, "tap 7", failedBefore = true, error = "STEP_MISSED")!!)
        assertNull(act(s, "tap 7", failedBefore = true, error = "STEP_MISSED"))
    }

    @Test fun holdSharesOneIdWithBeforeAndLookUsesARollingWindowPerCaller() {
        val s = "owner"
        Call.with(Call("reader", scopes = setOf("look"))) {
            assertTrue("--detail high" in look(s, 0)!!); assertNull(look(s, 1))
        }
        assertTrue("--detail high" in look(s, 0)!!); assertNull(look(s, 10_000))
        assertNull(look(s, 15_001)); assertNull(look(s, 16_000, moving = false))
        assertNull(look(s, 17_000, "b")); assertNull(look(s, 18_000)); assertNull(look(s, 19_000))
        val hint = look(s, 20_000)!!
        for (part in listOf("--hold", "Android 14+", "Android 15+", "kill", "refreshing")) assertTrue(hint, part in hint)
        repeat(3) { assertNull(act(s, before = true)) }
        repeat(2) { assertNull(act("other", pkg = "b", before = true)) }
        repeat(2) { assertNull(act("other", before = true)) }
        assertNull(act("other", before = true, recalled = true))
        assertEquals(hint, act("other", before = true))
        assertTrue("--detail high" in look("other", 0)!!)
        repeat(3) { assertNull(look("other", 100L + it)) }
    }

    @Test fun noHoldOnOlderAndroidWithDefaultOrAfterRefusal() {
        fun noHold(s: String) { repeat(4) { assertFalse(look(s, it * 100L).orEmpty().contains("--hold")) } }
        ActHold.sdkIntFn = { 33 }; noHold("old")
        ActHold.sdkIntFn = { 35 }
        for (code in listOf("HOLD_UNSUPPORTED", "HOLD_REFUSED")) { act(code, error = code); noHold(code) }
        AgentLedger.setHoldDefault("test-hold", true)
        try { Call.with(Call("default", tokenId = "test-hold")) { noHold("default") } }
        finally { AgentLedger.setHoldDefault("test-hold", false) }
    }

    @Test fun bareRequiresFailureOfThePreludeNotPictureMotionOrAnOrdinaryMiss() {
        for (s in listOf("one", "two")) {
            assertNull(act(s, before = true, error = "NOT_FOUND"))
            assertNull(act(s, failedBefore = true, error = "NEEDS_CONFIRM"))
            assertTrue("act --bare" in act(s, failedBefore = true, error = "NOT_FOUND")!!)
            assertNull(act(s, failedBefore = true, error = "NOT_FOUND"))
        }
        // Generic [Kept] app recall must not suppress the direct --bare fix when a saved before step fails.
        assertTrue("act --bare" in act("recalled-bare", failedBefore = true, error = "STEP_MISSED", recalled = true)!!)
        assertNull(act("recalled-bare", failedBefore = true, error = "STEP_MISSED", recalled = true))
    }

    @Test fun explicitUseSuppressesEverySuggestionEvenAfterFresh() {
        for (s in listOf("flags", "notes")) {
            if (s == "flags") {
                command(s, "ask", "--field", "Which?")
                command(s, "act", "--on", "text:Close => tap Close", "--save", "flow", "--hold", "--bare")
            } else {
                command(s, "look", "--field", "id")
                command(s, "note", "before", "tap Close"); command(s, "note", "save", "flow", flow)
                command(s, "note", "hold", "on"); command(s, "act", "--bare")
            }
            KeptRecall.fresh(s, "a")
            repeat(3) { assertNull(zoom(s)) }
            repeat(3) { popup(s); assertNull(act(s, flow, before = true)) }
            assertNull(act(s, failedBefore = true, error = "NOT_FOUND"))
        }
    }

    @Test
    fun notePageSurvivesTheFile() {
        val n = VScreenMap.Note(7, "t", 1L, page = page("a.b", "a.b.X", "One"))
        val back = n.json()
        assertEquals("a.b", back.getJSONObject("page").getString("app"))
        assertFalse(VScreenMap.Note(8, "t", 1L).json().has("page"))
    }
}
