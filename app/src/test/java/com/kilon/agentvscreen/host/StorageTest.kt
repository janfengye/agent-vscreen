package com.kilon.agentvscreen.host

import android.app.Application
import android.content.Context
import com.kilon.agentvscreen.core.DetectorModels
import com.kilon.agentvscreen.core.TaskLog
import com.kilon.agentvscreen.host.Storage.Kind
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** 2.1.1-beta8: picking the small icon model keeps the downloaded one, and what Settings › Storage may and may not clear. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class StorageTest {
    private lateinit var ctx: Context
    private val large get() = File(ctx.noBackupFilesDir, "detector/large.onnx")

    @Before fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
        AppLogger.init(ctx); Audit.init(ctx); TaskLog.init(ctx)
    }

    @After fun tearDown() { DetectorModels.remove(ctx) }

    private fun put(path: File, bytes: Int = 1_000): File { path.parentFile!!.mkdirs(); path.writeBytes(ByteArray(bytes)); return path }

    private fun download() {
        put(large)
        File(large.parentFile, "installed.json").writeText(JSONObject().put("id", "large").put("file", large.name).put("sha256", "a".repeat(64)).put("bytes", large.length())
            .put("w", 640).put("h", 640).put("threshold", 0.3).put("source", "test").toString())
        DetectorModels.use(ctx, large = true)
    }

    @Test fun theSmallModelIsAChoiceNotADeletion() {
        assertTrue(DetectorModels.installed(ctx)!!.builtIn)
        download()
        assertEquals("large", DetectorModels.installed(ctx)!!.id)
        DetectorModels.use(ctx, large = false)
        assertTrue("the small one is used", DetectorModels.installed(ctx)!!.builtIn)
        assertTrue("and the download stays", large.isFile)
        assertNotNull(DetectorModels.downloaded(ctx))
        DetectorModels.use(ctx, large = true)
        assertEquals("back without a download", "large", DetectorModels.installed(ctx)!!.id)
    }

    @Test fun clearingTheModelFallsBackToTheBuiltInOne() {
        download()
        val builtIn = put(File(ctx.noBackupFilesDir, "detector/built-in/x.onnx"))
        val begun = put(File(ctx.noBackupFilesDir, "detector/other.onnx.part"), 500)
        assertEquals(1_000L + 500L + File(large.parentFile, "installed.json").length(), Storage.sizes(ctx)[Kind.MODEL])
        Storage.clear(ctx, Kind.MODEL)
        assertFalse(large.exists()); assertFalse(begun.exists())
        assertTrue("the copy of the built-in model is no download", builtIn.exists())
        assertNull(DetectorModels.downloaded(ctx))
        assertTrue(DetectorModels.installed(ctx)!!.builtIn)
        assertEquals(0L, Storage.sizes(ctx)[Kind.MODEL])
    }

    @Test fun eachKindClearsItsOwnAndNothingElse() {
        val gone = mapOf(
            Kind.TEMPORARY to listOf(put(File(ctx.filesDir, "shots/vscreen_a.jpg")), put(File(ctx.cacheDir, "share/pack.avs"))),
            Kind.UPDATE to listOf(put(File(ctx.cacheDir, "update/agent-vscreen-9.9.9.apk.part"))),
            Kind.TASKS to listOf(put(File(ctx.filesDir, "tasks/t5_123.jpg")), put(File(ctx.filesDir, "tasks/t5.steps.jsonl")), put(File(ctx.filesDir, "tasks/log.jsonl"), 0)),
            Kind.LIVE to listOf(put(File(ctx.filesDir, "live/sessions.json"), 2), put(File(ctx.filesDir, "live/memory/77.json"))),
            Kind.LOGS to listOf(put(File(ctx.filesDir, "logs/agent-vscreen.1.log")), put(File(ctx.filesDir, "audit/audit.1.jsonl"))),
        )
        val kept = listOf("vscreen/maps/com.a.json", "vscreen/keeps.json", "vscreen/lessons/com.a/x.jpg", "tailscale/state", "tokens.json").map { put(File(ctx.filesDir, it)) } +
            put(File(ctx.cacheDir, "ask/open.jpg"))
        gone.keys.forEach { k ->
            assertTrue("$k is counted", Storage.sizes(ctx)[k]!! > 0L)
            Storage.clear(ctx, k)
            gone[k]!!.forEach { assertFalse("$k: ${it.name}", it.exists()) }
            gone.filterKeys { it > k }.values.flatten().forEach { assertTrue("$k took ${it.name}", it.exists()) }
        }
        kept.forEach { assertTrue(it.path, it.exists()) }
    }

    @Test fun aRunningTaskKeepsItsRecord() {
        TaskLog.onCommand("s1", "main", listOf("look"), "OK", 0)
        TaskLog.flushForTest()
        val id = TaskLog.recent(5).first { it.running }.id
        val mine = put(File(ctx.filesDir, "tasks/t${id}_9.jpg")); val old = put(File(ctx.filesDir, "tasks/t${id + 100}_9.jpg"))
        Storage.clear(ctx, Kind.TASKS)
        assertTrue(mine.exists()); assertFalse(old.exists())
        assertEquals(id, TaskLog.recent(5).single().id)
    }
}
