package com.kilon.agentvscreen.live.skydive

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

class SkydiveMemoryTest {
    @get:Rule val dir = TemporaryFolder()
    private val disk = Executors.newSingleThreadScheduledExecutor()
    @After fun stop() { disk.shutdownNow() }

    private val nowSec = 1_790_000_000L
    private fun memory(account: String = "me") = SkydiveMemory(java.io.File(dir.root, "live/memory/7.json"), account, disk) { nowSec * 1000 }
    private fun written() { disk.submit {}.get(5, TimeUnit.SECONDS) }

    private fun task(id: Int, request: String, title: String = "", state: String = "active", source: String = "typed") =
        JSONObject().put("id", id).put("title", title).put("request", request).put("source", source).put("state", state).put("hidden", false).put("created", nowSec)
    private fun item(id: String, kind: String, created: Long = nowSec, expires: Long = nowSec + 86_400, body: String = "sealed") =
        JSONObject().put("id", id).put("revision", 1).put("kind", kind).put("created", created).put("expires_at", expires).put("task_ids", JSONArray())
            .put(if (kind == "user_text") "text" else "ciphertext", body)
    private fun update(id: String, base: Long, vararg fields: Pair<String, Any>) = JSONObject().put("update_id", id).put("base_revision", base).put("next_task_id", 9)
        .put("upsert_tasks", JSONArray()).put("delete_task_ids", JSONArray()).put("upsert_files", JSONArray()).put("delete_file_ids", JSONArray()).also { o -> fields.forEach { (k, v) -> o.put(k, v) } }
    private fun SkydiveMemory.Reader.keep(u: JSONObject, told: (List<SkydiveMemory.Task>) -> Unit = {}) = update(JSONObject().put("type", "memory.update").put("update", u), told)!!
    private fun rows(vararg o: JSONObject) = JSONArray(o.toList())
    private fun ids(a: JSONArray) = (0 until a.length()).map { a.getJSONObject(it).get("id").toString() }

    @Test fun whatOneConnectionHandsOverTheNextOneIsGiven() {
        val m = memory()
        assertTrue(m.empty)
        val first = m.offer()
        assertEquals(0, first.snapshot.getLong("revision")); assertEquals(1, first.snapshot.getLong("next_task_id")); assertFalse(first.snapshot.has("last_update_id"))
        val done = first.keep(update("u1", 0, "upsert_tasks" to rows(task(1, "打开设置")), "upsert_items" to rows(item("session1/window0/item000001", "user_text", nowSec - 5, body = "打开设置"), item("session1/window0/item000002", "reasoning"))))
        assertEquals("memory.updated committed 1 u1", listOf("type", "outcome", "revision", "update_id").joinToString(" ") { done.get(it).toString() })
        m.flush(); written()

        for (again in listOf(m, memory())) { // the same process, and one that was killed in between
            val next = again.offer()
            assertEquals(1, next.snapshot.getLong("revision")); assertEquals("u1", next.snapshot.getString("last_update_id")); assertEquals(9, next.snapshot.getLong("next_task_id"))
            assertEquals("打开设置", next.snapshot.getJSONArray("tasks").getJSONObject(0).getString("request"))
            assertEquals("the newest first", listOf("session1/window0/item000002", "session1/window0/item000001"), ids(next.snapshot.getJSONArray("items")))
            assertNotEquals(first.history.getString("id"), next.history.getString("id"))
            assertFalse(next.history.getBoolean("resume")); assertEquals(0, next.history.getInt("remaining_items"))
            assertTrue(next.history.getLong("number") > first.history.getLong("number"))
        }
        assertTrue("sealed for somebody else", memory("another").empty)
    }

    @Test fun anUpdateIsKeptOnceAndOnlyOnWhatItWasMadeFor() {
        val m = memory()
        val r = m.offer()
        r.keep(update("u1", 0))
        assertEquals("asked again, it is told again", "committed 1", r.keep(update("u1", 0)).let { "${it.get("outcome")} ${it.get("revision")}" })
        val wrong = r.keep(update("u2", 0, "upsert_tasks" to rows(task(3, "x"))))
        assertEquals("rejected revision_conflict 1", "${wrong.get("outcome")} ${wrong.get("reason")} ${wrong.get("revision")}")
        m.offer()
        assertEquals("a connection that was given up changes nothing any more", "rejected", r.keep(update("u3", 1)).get("outcome"))
        assertEquals(0, m.offer().snapshot.getJSONArray("tasks").length())
        assertEquals("rejected", m.offer().keep(JSONObject().put("update_id", "u4")).get("outcome"))
    }

    @Test fun anUpdateInPiecesIsOneUpdate() {
        val r = memory().offer()
        val whole = update("u1", 0, "upsert_tasks" to rows(task(1, "一件很长的事"))).toString().toByteArray()
        val parts = whole.toList().chunked(40).map { it.toByteArray() }
        fun piece(i: Int) = r.update(JSONObject().put("chunk", JSONObject().put("update_id", "u1").put("index", i).put("count", parts.size).put("data", Base64.getEncoder().encodeToString(parts[i])))) {}
        for (i in 0 until parts.lastIndex) assertNull(piece(i))
        assertEquals("committed", piece(parts.lastIndex)!!.get("outcome"))
        assertEquals("out of order", "rejected", piece(3)!!.get("outcome"))
    }

    @Test fun whatIsOldOrBelongsToNothingIsNotGivenBack() {
        val m = memory()
        m.offer().keep(update("u1", 0,
            "upsert_files" to rows(JSONObject().put("id", "f1").put("revision", 1).put("ciphertext", "x").put("referenced_task_ids", JSONArray()).put("referenced_item_ids", JSONArray(listOf("seen")))),
            "upsert_items" to rows(item("seen", "observation", expires = nowSec - 1), item("unseen", "observation"), item("gone", "command", expires = nowSec - 1), item("old", "user_text", created = nowSec - 31 * 86_400L), item("new", "user_text"))))
        assertEquals(setOf("seen", "new"), ids(m.offer().snapshot.getJSONArray("items")).toSet())
        // A task takes its files along, and they what only they referred to.
        m.offer().keep(update("u2", 1, "upsert_tasks" to rows(task(2, "x")), "upsert_files" to rows(JSONObject().put("id", "f1").put("revision", 2).put("owner_task_id", 2).put("referenced_item_ids", JSONArray(listOf("seen"))))))
        val r = m.offer()
        r.keep(update("u3", 2, "delete_task_ids" to JSONArray(listOf(2))))
        val left = m.offer().snapshot
        assertEquals(0, left.getJSONArray("tasks").length() + left.getJSONArray("files").length()); assertEquals(listOf("new"), ids(left.getJSONArray("items")))
    }

    @Test fun whatDoesNotFitIntoTheOfferIsFetchedInPages() {
        val m = memory()
        val big = (1..9).map { item("i$it", "reasoning", nowSec - it, body = java.util.Random(it.toLong()).ints(75_000, 0, 64).toArray().joinToString("") { c -> "%02x".format(c) }) }
        m.offer().keep(update("u1", 0, "upsert_items" to JSONArray(big)))
        val r = m.offer()
        val inline = ids(r.snapshot.getJSONArray("items"))
        assertEquals((1..6).map { "i$it" }, inline); assertEquals(3, r.history.getInt("remaining_items"))
        val pages = sortedMapOf<Long, ByteArray>()
        fun ask(origin: Long, page: Int, stream: String? = "gzip-binary-v1", told: (JSONObject) -> Unit = {}) = r.history(JSONObject().put("origin_revision", origin).put("page_index", page).putOpt("stream", stream), { f ->
            val b = ByteBuffer.wrap(f)
            assertEquals(1L, b.long); val n = b.long; val i = b.int; val count = b.int
            assertTrue(i < count && b.remaining() <= 32 * 1024)
            pages[n] = (pages[n] ?: ByteArray(0)) + ByteArray(b.remaining()).also(b::get)
        }, told)
        ask(1, 0)
        val rest = pages.values.flatMap { ids(JSONArray(GZIPInputStream(it.inputStream()).readBytes().decodeToString())) }
        assertEquals(listOf("i7", "i8", "i9"), rest)
        val said = StringBuilder()
        ask(1, 1, stream = null) { e -> assertEquals("memory.history.page", e.getString("type")); said.append(Base64.getDecoder().decode(e.getString("data")).decodeToString()) }
        assertEquals("without the stream, the page that was asked for", listOf("i8"), ids(JSONArray(said.toString())))
        pages.clear(); ask(5, 0); ask(1, 9)
        assertTrue("nothing of another revision", pages.isEmpty())
    }

    @Test fun itSaysWhatWasHeardAndWhatCameOfIt() {
        val r = memory().offer()
        val told = ArrayList<String>()
        fun keep(id: String, base: Long, t: JSONObject) = r.keep(update(id, base, "upsert_tasks" to rows(t))) { all -> all.forEach { told += "${it.id} ${it.request} ${if (it.heard) "heard" else "typed"} ${if (it.done) it.title else "-"}" } }
        keep("u1", 0, task(1, "打开微信", "打开微信", source = "spoken_summary"))
        keep("u2", 1, task(1, "打开微信", "打开微信", source = "spoken_summary").put("changed", nowSec + 1)) // nothing to hear about
        keep("u3", 2, task(1, "打开 QQ", "已打开 QQ", "done", "spoken_summary"))
        assertEquals(listOf("1 打开微信 heard -", "1 打开 QQ heard 已打开 QQ"), told)
    }
}
