package com.kilon.agentvscreen.host

import com.kilon.agentvscreen.core.Clock
import com.kilon.agentvscreen.S
import android.content.Context
import com.kilon.agentvscreen.BuildConfig
import com.kilon.agentvscreen.I18n
import com.kilon.agentvscreen.live.LiveFault
import com.kilon.agentvscreen.live.LiveNet
import com.kilon.agentvscreen.live.LiveRoute
import com.kilon.agentvscreen.live.LiveWay
import com.kilon.agentvscreen.tr
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * 1.3.0-beta19: check for a newer version on the project's GitHub releases (rainbow). By hand in Settings, and quietly
 * when the app is opened and when a version found some time ago is looked at; a newer one shows on the home page until it
 * is installed or skipped. There is one version to get at a time, the newest: finding it does away with what was loaded
 * of the one before.
 * Nothing is downloaded or installed by itself: [UpdateFile] is, when the user asks. No data about the phone is sent
 * (a generic User-Agent, no token). GitHub is reached like a realtime vendor (ADR-013): users whose VPN leaves this app
 * out often cannot reach it from here, but can as the shell.
 */
object Updates {
    const val PAGE = "https://github.com/kilolonion/agent-vscreen/releases"
    private const val REPO = "https://api.github.com/repos/kilolonion/agent-vscreen"
    /** Opening the app asks again after this long, looking at the version found after this long. */
    private const val OPENED_MS = 3600_000L
    private const val LOOKED_MS = 10 * 60_000L
    private const val HEAD_START_MS = 4_000L
    /** What a check and a download touch (a release file is handed out by the last two). */
    internal val HOSTS = listOf("api.github.com", "github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com")

    /** [asset] is [apk] at GitHub's API; [size] and [sha256] are the file's, as GitHub states them (0 / null: it did not). */
    class Release(val version: String, val name: String, val notes: String, val page: String, val apk: String?, val prerelease: Boolean,
        val size: Long = 0L, val sha256: String? = null, val asset: String? = null) {
        internal fun with(notes: String) = Release(version, name, notes, page, apk, prerelease, size, sha256, asset)
        internal fun json(): String = JSONObject().put("version", version).put("name", name).put("notes", notes).put("page", page)
            .put("apk", apk).put("prerelease", prerelease).put("size", size).put("sha256", sha256).put("asset", asset).toString()
        internal companion object {
            fun of(json: String): Release = JSONObject(json).run {
                Release(getString("version"), optString("name"), optString("notes"), optString("page").ifEmpty { PAGE },
                    optString("apk").ifEmpty { null }, optBoolean("prerelease"), optLong("size"), optString("sha256").ifEmpty { null }, optString("asset").ifEmpty { null })
            }
        }
    }
    sealed class Outcome {
        class Newer(val r: Release) : Outcome()
        class Latest(val newest: String?) : Outcome()
        class Failed(val why: String) : Outcome()
    }

    /**
     * 1.4.2 (rainbow): which releases count. STABLE: only full releases (no "-beta", not marked pre-release on GitHub);
     * BETA: those and the pre-releases. Chosen in Settings; until chosen it follows this build (a beta build looks for
     * betas, a release build for releases).
     */
    enum class Channel { STABLE, BETA }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("updates", Context.MODE_PRIVATE)

    fun channel(ctx: Context): Channel = prefs(ctx).getString("channel", null)?.let { runCatching { Channel.valueOf(it) }.getOrNull() }
        ?: if (BuildConfig.VERSION_NAME.contains('-')) Channel.BETA else Channel.STABLE

    fun setChannel(ctx: Context, c: Channel) {
        prefs(ctx).edit().putString("channel", c.name).putLong("checked_at", 0L).apply()
        found(ctx, null)
    }

    /** Pure: is [r] on [c]? */
    fun onChannel(r: Release, c: Channel): Boolean = when (c) {
        Channel.STABLE -> !r.prerelease && !r.version.contains('-')
        // 2.1.0-beta1: betas and release candidates only. An alpha (or any other label) is for testers who install it by hand.
        Channel.BETA -> preLabel(r.version).let { it.isEmpty() || it.startsWith("beta") || it.startsWith("rc") }
    }

    private fun preLabel(v: String): String = v.trim().removePrefix("v").removePrefix("V").substringAfter('-', "").lowercase()

    /** Pure: the newest release on [c] that is newer than [current], else null. */
    fun pick(list: List<Release>, c: Channel, current: String): Release? =
        list.filter { onChannel(it, c) }.maxWithOrNull { x, y -> compare(x.version, y.version) }?.takeIf { compare(it.version, current) > 0 }

    /** The newest release seen that is newer than this build (null: none, or not checked yet). Kept across starts. */
    val newer = MutableStateFlow<Release?>(null)
    val checking = MutableStateFlow(false)
    /** The version the user does not want: it leaves the home page, and a check by hand still tells of it. */
    val skipped = MutableStateFlow<String?>(null)

    fun skip(ctx: Context, version: String) {
        prefs(ctx).edit().putString("later", version).apply()
        skipped.value = version
        UpdateFile.keepOnly(ctx, null)
    }

    internal fun found(ctx: Context, r: Release?) {
        // One that is on its way is seen through; the next check brings the rest.
        if (r != null && newer.value?.let { it.version != r.version && UpdateFile.loading(it) } == true) return
        prefs(ctx).edit().putString("newer", r?.json()).apply()
        newer.value = r
        UpdateFile.keepOnly(ctx, r)
    }

    /** What the last check found, unless this build has caught up with it. */
    private fun restore(ctx: Context) {
        skipped.value = prefs(ctx).getString("later", null)
        if (newer.value == null) newer.value = prefs(ctx).getString("newer", null)?.let { runCatching { Release.of(it) }.getOrNull() }
            ?.takeIf { compare(it.version, BuildConfig.VERSION_NAME) > 0 }
    }

    /**
     * Version order: 1.3.0 > 1.3.0-rc1 > 1.3.0-beta19 > 1.3.0-beta2 > 1.3.0-alpha3 > 1.2.9; a leading v is ignored.
     * Within a label only the number right after it counts (beta10.1 is beta10). Pure.
     */
    fun compare(a: String, b: String): Int {
        fun parts(v: String): Triple<List<Int>, Int, Int> {
            val s = v.trim().removePrefix("v").removePrefix("V")
            val main = s.substringBefore('-').split('.').map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
            val pre = preLabel(s)
            val channel = when {
                pre.isEmpty() -> 3
                pre.startsWith("rc") -> 2
                pre.startsWith("beta") -> 1
                else -> 0
            }
            return Triple(main, channel, pre.dropWhile { !it.isDigit() }.takeWhile(Char::isDigit).toIntOrNull() ?: 0)
        }
        val (ma, ca, pa) = parts(a); val (mb, cb, pb) = parts(b)
        for (i in 0 until maxOf(ma.size, mb.size)) { val x = ma.getOrElse(i) { 0 }; val y = mb.getOrElse(i) { 0 }; if (x != y) return x.compareTo(y) }
        return if (ca != cb) ca.compareTo(cb) else pa.compareTo(pb)
    }

    /** Releases from the GitHub API answer (drafts left out). Pure. */
    fun parse(json: String): List<Release> {
        val arr = JSONArray(json)
        return (0 until arr.length()).map { arr.getJSONObject(it) }.filter { !it.optBoolean("draft") }.map { o ->
            val assets = o.optJSONArray("assets") ?: JSONArray()
            val apk = (0 until assets.length()).map { assets.getJSONObject(it) }.firstOrNull { it.optString("name").endsWith(".apk") }
            Release(o.optString("tag_name").removePrefix("v"), o.optString("name"), o.optString("body"), o.optString("html_url").ifEmpty { PAGE },
                apk?.optString("browser_download_url"), o.optBoolean("prerelease"), apk?.optLong("size") ?: 0L,
                apk?.optString("digest")?.takeIf { it.startsWith("sha256:") }?.substringAfter(':')?.lowercase(), apk?.optString("url")?.ifEmpty { null })
        }
    }

    /**
     * The parts of a changelog between the version [current] and [target], newest first: someone who skipped versions
     * sees all they get. The betas of a finished version are left out, its own part sums them up. Pure.
     */
    fun since(changelog: String, current: String, target: String): String {
        val parts = Regex("(?m)^## +").split(changelog).drop(1).map { it.substringBefore('\n').takeWhile { c -> c !in " \t(（" } to it.substringAfter('\n', "").trim() }
            .filter { (v, _) -> compare(v, current) > 0 && compare(v, target) <= 0 }
            .filter { (v, _) -> preLabel(v).isEmpty() || preLabel(target).isNotEmpty() && v.substringBefore('-') == target.substringBefore('-') }
        return if (parts.size == 1) parts[0].second else parts.joinToString("\n\n") { (v, t) -> "## $v\n\n$t" }
    }

    private class Answer(val code: Int, val body: String)

    /**
     * The way GitHub was last reached by. The next one gets its turn when the one before fails, does not answer, or is
     * turned away (GitHub counts requests by address, and a VPN's is shared by many).
     */
    @Volatile private var way: LiveWay? = null

    private fun ask(ctx: Context, url: String, accept: String): Answer {
        val got = ConcurrentHashMap<LiveWay, Answer>()
        val ways = LiveNet.ways(LiveNet.vpn(ctx))
        val (good, fault) = LiveNet.firstGood(way?.takeIf { it in ways }?.let { w -> listOf(w) + (ways - w) } ?: ways, HEAD_START_MS) { w ->
            val c = LiveRoute(w, HOSTS).open(url).apply {
                connectTimeout = 8_000; readTimeout = 15_000
                setRequestProperty("Accept", accept)
                setRequestProperty("User-Agent", "Agent-VScreen")
            }
            val code = c.responseCode
            got[w] = Answer(code, if (code == 200) c.inputStream.bufferedReader().use { it.readText() } else "")
            if (code != 200) throw LiveFault(LiveFault.Kind.NETWORK, "HTTP $code")
        }
        if (good != null) { way = good; return got.getValue(good) }
        return got.values.firstOrNull() ?: throw fault!!
    }

    /** [r] with what changes from this build on, in the reader's language (GitHub's own notes are Chinese). */
    private fun explained(ctx: Context, r: Release): Release = runCatching {
        val a = ask(ctx, "$REPO/contents/docs/CHANGELOG${if (I18n.en) "" else ".zh-CN"}.md?ref=v${r.version}", "application/vnd.github.raw+json")
        since(a.body, BuildConfig.VERSION_NAME, r.version).takeIf { it.isNotBlank() }
    }.getOrNull()?.let { r.with(it) } ?: r

    /** Ask GitHub now (network; call off the main thread). */
    fun check(ctx: Context): Outcome {
        checking.value = true
        try {
            val a = ask(ctx, "$REPO/releases?per_page=15", "application/vnd.github+json")
            if (a.code != 200) return Outcome.Failed(tr(S.updates_github_answered, a.code) + if (a.code == 403) tr(S.updates_too_many_checks_try_again) else "")
            val list = parse(a.body)
            prefs(ctx).edit().putLong("checked_at", System.currentTimeMillis()).apply()
            val ch = channel(ctx)
            val best = pick(list, ch, BuildConfig.VERSION_NAME)?.let { explained(ctx, it) }
            found(ctx, best)
            return if (best != null) Outcome.Newer(best)
            else Outcome.Latest(list.filter { onChannel(it, ch) }.maxWithOrNull { x, y -> compare(x.version, y.version) }?.version)
        } catch (e: Exception) {
            AppLogger.info("Updates", "check: ${e.message}")
            return Outcome.Failed(tr(S.updates_could_not_reach_github, (e as? LiveFault)?.message ?: e.javaClass.simpleName))
        } finally { checking.value = false }
    }

    /** The app is in front. */
    fun opened(ctx: Context) {
        restore(ctx)
        UpdateFile.keepOnly(ctx, newer.value)
        askAgain(ctx, OPENED_MS)
    }

    /** The user looks at the version found: there may be a newer one by now. */
    fun looked(ctx: Context) = askAgain(ctx, LOOKED_MS)

    private fun askAgain(ctx: Context, after: Long) {
        if (Clock.recentWallStamp(prefs(ctx).getLong("checked_at", 0L), Clock.wallMs(), after) || checking.value) return
        Thread({ runCatching { check(ctx.applicationContext) } }, "vscreen-update-check").apply { isDaemon = true }.start()
    }
}
