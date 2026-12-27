package com.kilon.agentvscreen.host

import android.app.NotificationManager
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/** Which version is offered when one is found, loaded, skipped and overtaken by the next. */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class UpdateFoundTest {
    private val ctx: Context = RuntimeEnvironment.getApplication()
    private val dir = File(ctx.cacheDir, "update")
    @Suppress("UNCHECKED_CAST")
    private val states = Downloads.javaClass.getDeclaredField("_states").apply { isAccessible = true }.get(null) as MutableStateFlow<Map<String, Downloads.State>>
    private val old = release("9.0.0-beta1")
    private val new = release("9.0.0-beta2")

    private fun release(v: String) = Updates.Release(v, v, "", "", "https://x/$v.apk", true)
    private fun files() = dir.list().orEmpty().sorted()
    private fun load(r: Updates.Release, s: Downloads.State = Downloads.State.Done) {
        dir.mkdirs(); File(dir, "agent-vscreen-${r.version}.apk" + if (s.running) ".part" else "").writeText("apk")
        states.value = mapOf(UpdateFile.idOf(r) to s, "icon-model" to Downloads.State.Done)
    }

    @Before @After fun clean() {
        ctx.getSharedPreferences("updates", Context.MODE_PRIVATE).edit().clear().commit()
        Updates.newer.value = null; Updates.skipped.value = null; states.value = emptyMap(); dir.deleteRecursively()
    }

    @Test fun aNewerVersionTakesThePlaceOfOneThatWasLoadedAndNotInstalled() {
        Updates.found(ctx, old); load(old)
        DownloadService.ended(ctx, UpdateFile(old), Downloads.State.Failed("said in the notification shade"))
        val shade = shadowOf(ctx.getSystemService(NotificationManager::class.java))
        assertEquals(1, shade.size())
        Updates.found(ctx, new)
        assertEquals("9.0.0-beta2", Updates.newer.value?.version)
        assertEquals("the old package is gone, other downloads are not", setOf("icon-model"), states.value.keys)
        assertEquals(emptyList<String>(), files())
        assertEquals("nothing offers to install it any more", 0, shade.size())
    }

    @Test fun oneOnItsWayIsSeenThrough() {
        Updates.found(ctx, old); load(old, Downloads.State.Loading(1, 9, 1))
        Updates.found(ctx, new)
        assertEquals("9.0.0-beta1", Updates.newer.value?.version)
        assertEquals(1, files().size)
        load(old); Updates.found(ctx, new)
        assertEquals("9.0.0-beta2", Updates.newer.value?.version)
    }

    @Test fun aLoadedVersionCanBeSkippedAndTheNextOneShowsAgain() {
        Updates.found(ctx, old); load(old)
        Updates.skip(ctx, old.version)
        assertFalse(UpdateFile.idOf(old) in states.value)
        assertEquals(emptyList<String>(), files())
        assertEquals(old.version, Updates.skipped.value)
        assertEquals("a check by hand still tells of it", old.version, Updates.newer.value?.version)
        Updates.found(ctx, new)
        assertTrue(Updates.newer.value?.version != Updates.skipped.value)
    }

    @Test fun findingTheSameVersionAgainKeepsWhatWasLoaded() {
        Updates.found(ctx, old); load(old)
        Updates.found(ctx, release(old.version))
        assertEquals(Downloads.State.Done, states.value[UpdateFile.idOf(old)])
        assertEquals(listOf("agent-vscreen-9.0.0-beta1.apk"), files())
    }
}
