package com.kilon.agentvscreen.api

import com.kilon.agentvscreen.BuildConfig
import com.kilon.agentvscreen.Changes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * P0-1 single-source doc sync gate: keeps version lines in every `README*.md` and `API.md` strictly synchronized with
 * [BuildConfig], and ensures [Changes.releases] tracks the current build version. Like [AbilitiesTest], rewrites files only when `AVS_REGEN=1`.
 */
@RunWith(RobolectricTestRunner::class)
class DocsSyncTest {
    private val readmes = File("..").list { _, name -> name.startsWith("README") && name.endsWith(".md") }.orEmpty().sorted()

    @Test
    fun everyReadmeLeadsToTheOthers() {
        for (name in readmes) {
            val text = File("..", name).readText(Charsets.UTF_8)
            for (other in readmes - name) assertTrue("$name does not lead to $other", "]($other)" in text)
        }
    }

    private fun replaceBetween(text: String, start: String, end: String, body: String): String {
        val a = text.indexOf(start)
        val b = text.indexOf(end)
        require(a >= 0 && b > a) { "markers $start / $end missing" }
        return text.substring(0, a + start.length) + "\n" + body + "\n" + text.substring(b)
    }

    @Test
    fun latestChangeEntryMatchesBuildConfig() {
        assertTrue("Changes.releases must not be empty", Changes.releases.isNotEmpty())
        val latest = Changes.releases.first()
        assertEquals(
            "Add a Changes.Release entry matching app/build.gradle.kts versionCode",
            BuildConfig.VERSION_CODE,
            latest.versionCode,
        )
        assertEquals(
            "Add a Changes.Release entry matching app/build.gradle.kts versionName",
            BuildConfig.VERSION_NAME,
            latest.versionName,
        )
    }

    @Test
    fun versionBlocksStaySynced() {
        val root = File("..")
        if (!File(root, "README.md").isFile) return

        val ver = BuildConfig.VERSION_NAME
        val code = BuildConfig.VERSION_CODE
        val regen = System.getenv("AVS_REGEN") == "1"
        val changed = ArrayList<String>()

        fun sync(file: File, start: String, end: String, body: String) {
            val now = file.readText(Charsets.UTF_8)
            val want = replaceBetween(now, start, end, body)
            if (want != now) {
                if (regen) file.writeText(want, Charsets.UTF_8)
                changed += file.path
            }
        }

        val latest = "https://github.com/kilolonion/agent-vscreen/releases/latest"
        val all = "https://github.com/kilolonion/agent-vscreen/releases"
        fun line(version: String, apk: String, others: String) = "- $version · [$apk]($latest) · [$others]($all)"
        val lines = mapOf(
            "README.md" to line("Version on `main`: $ver (versionCode $code)", "Latest stable APK", "All releases / betas"),
            "README.zh-CN.md" to line("`main` 分支版本：$ver（versionCode $code）", "最新正式版 APK", "全部版本 / 测试版"),
            "README.zh-TW.md" to line("`main` 分支版本：$ver（versionCode $code）", "最新正式版 APK", "所有版本 / 測試版"),
            "README.ja.md" to line("`main` ブランチのバージョン：$ver（versionCode $code）", "最新の正式版 APK", "すべてのリリース / ベータ版"),
            "README.ko.md" to line("`main` 브랜치 버전: $ver (versionCode $code)", "최신 정식 버전 APK", "모든 릴리스 / 베타"),
            "README.es.md" to line("Versión en `main`: $ver (versionCode $code)", "Último APK estable", "Todas las versiones / betas"),
            "README.fr.md" to line("Version sur `main` : $ver (versionCode $code)", "Dernier APK stable", "Toutes les versions / bêtas"),
            "README.pt-BR.md" to line("Versão na `main`: $ver (versionCode $code)", "APK estável mais recente", "Todas as versões / betas"),
            "README.ru.md" to line("Версия в `main`: $ver (versionCode $code)", "Последний стабильный APK", "Все выпуски / бета-версии"),
            "README.id.md" to line("Versi di `main`: $ver (versionCode $code)", "APK stabil terbaru", "Semua rilis / beta"),
        )
        assertEquals("every README has its version line here", readmes.toSet(), lines.keys)
        val apiVersion = "- 包名 `com.kilon.agentvscreen`，`main` 分支版本 $ver（versionCode $code）。官方测试版与正式版同签名可覆盖安装；安装前可按 [README 的说明](README.zh-CN.md#验证下载的-apk)验证签名。"

        for ((name, body) in lines) sync(File(root, name), "<!-- version:start -->", "<!-- version:end -->", body)
        sync(File(root, "API.md"), "<!-- version:start -->", "<!-- version:end -->", apiVersion)

        assertTrue(
            "out of date, generated from BuildConfig (./build.sh regen rewrites them): $changed",
            regen || changed.isEmpty(),
        )

        // `main` routinely bumps versionName before cutting the matching git tag / GitHub Release,
        // so linking directly to /releases/tag/v<ver> produces a 404 until the release is cut.
        val tagUrl = "/releases/tag/v$ver"
        for (name in readmes + "API.md") {
            val text = File(root, name).readText(Charsets.UTF_8)
            assertFalse(
                "$name must not hardcode potentially unreleased tag URL $tagUrl; use /releases/latest or /releases",
                text.contains(tagUrl),
            )
        }
    }

    @Test
    fun docsContainNoContradictedLegacySecurityStatements() {
        val root = File("..")
        if (!File(root, "README.md").isFile) return
        val forbidden = listOf(
            "本应用不提供公网链接",
            "The app never offers a public link",
            "为什么不做公网链接",
            "不提供 Funnel 之类的公网入口",
        )
        for (name in readmes + "API.md") {
            val text = File(root, name).readText(Charsets.UTF_8)
            for (phrase in forbidden) {
                assertFalse("$name must not contain contradicted legacy statement: $phrase", text.contains(phrase))
            }
        }
    }
}
