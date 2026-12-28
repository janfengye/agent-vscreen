package com.kilon.agentvscreen.core

import android.content.Context
import com.kilon.agentvscreen.S
import com.kilon.agentvscreen.host.AppLogger
import com.kilon.agentvscreen.host.Downloads
import com.kilon.agentvscreen.tr
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * [vscreen] 2.0: where the textless-element detector's model comes from ([VScreenDetector]).
 *
 * The small model (student 704x320, ~5 MB) is built in as a separate file, assets/vscreen-detector/ (model.onnx,
 * model.json, NOTICE.txt, LICENSE-AGPL-3.0.txt): those weights are AGPL-3.0, the app is MIT, and the app only reads
 * the file as data through ONNX Runtime. Nothing runs until the user has seen the license notice
 * ([VScreenDetector.licenseAccepted]). A larger model can be downloaded and then takes the built-in one's place. Going
 * back to the built-in one ([use]) keeps the download for the next change of mind; only [remove] deletes it. A release is a folder with `manifest.json` (written by
 * tools/detector/train_colab.ipynb: each model's file, sha256, size, input size, threshold, license) and the model
 * files, on GitHub and on a CDN that mirrors it; the first that answers is used. [Large] is that download ([Downloads]): every file is checked against the manifest's
 * sha256 before it is used, a bad one is deleted, never loaded.
 *
 * Downloaded state is one small JSON next to the model (noBackupFilesDir/detector/installed.json).
 */
object DetectorModels {
    private const val TAG = "DetectorModels"
    private const val DIR = "detector"

    /**
     * Where a release lives, the first to answer wins; each is a base URL that `manifest.json` and the files sit under. The
     * files are committed to the kilolonion/agent-vscreen-models repository (main) — no GitHub Release needed — and
     * jsDelivr serves the same files from a CDN that phones in mainland China usually reach when GitHub does not.
     */
    val SOURCES = listOf(
        "GitHub" to "https://raw.githubusercontent.com/kilolonion/agent-vscreen-models/main/",
        "jsDelivr" to "https://cdn.jsdelivr.net/gh/kilolonion/agent-vscreen-models@main/",
    )
    const val LICENSE = "AGPL-3.0"

    class Offer(val id: String, val file: String, val sha256: String, val bytes: Long, val inW: Int, val inH: Int,
                val threshold: Float, val default: Boolean, val hitRate: Double?, val source: String, val base: String)

    class Installed(val id: String, val file: File, val sha256: String, val inW: Int, val inH: Int, val threshold: Float, val source: String,
                    val builtIn: Boolean = false)

    const val ASSET_DIR = "vscreen-detector"
    const val BUILT_IN = "built-in"
    @Volatile private var builtInCache: Installed? = null

    @Volatile private var cache: Pair<Long, Installed?>? = null

    private fun dir(ctx: Context) = File(ctx.noBackupFilesDir ?: ctx.filesDir, DIR).apply { mkdirs() }

    private const val K_BUILT_IN = "use_built_in"

    /** The model in use: a downloaded one unless the user picked the built-in one (null only if there is none). Cheap. */
    fun installed(ctx: Context): Installed? {
        val large = downloaded(ctx)
        return if (large != null && !VScreenDetector.prefs(ctx).getBoolean(K_BUILT_IN, false)) large else builtIn(ctx) ?: large
    }

    /** The user picks the downloaded model ([large]) or the built-in one. Nothing is deleted. */
    fun use(ctx: Context, large: Boolean) {
        VScreenDetector.prefs(ctx).edit().putBoolean(K_BUILT_IN, !large).apply()
        VScreenDetector.reset(ctx)
    }

    /** What [remove] deletes: the download, whole or begun. */
    internal fun downloadFiles(ctx: Context): List<File> = dir(ctx).listFiles()?.filter { it.isFile }.orEmpty()

    /**
     * The built-in model (assets/vscreen-detector/model.json). Its file is copied out of the APK on first use
     * ([ensureFile]); the descriptor is read without touching the 5 MB file, so this is safe on the main thread.
     */
    fun builtIn(ctx: Context): Installed? {
        builtInCache?.let { return it }
        return runCatching {
            val o = JSONObject(ctx.assets.open("$ASSET_DIR/model.json").use { it.readBytes() }.toString(Charsets.UTF_8))
            Installed(o.getString("id"), File(File(dir(ctx), BUILT_IN), o.getString("sha256").take(16) + ".onnx"), o.getString("sha256"),
                o.getInt("w"), o.getInt("h"), o.getDouble("threshold").toFloat(), BUILT_IN, builtIn = true)
        }.getOrNull()?.also { builtInCache = it }
    }

    /** Make sure [m]'s file is on disk (the built-in model is copied out of the APK once). Call off the main thread. */
    @Synchronized
    fun ensureFile(ctx: Context, m: Installed): File {
        if (!m.builtIn || m.file.isFile) return m.file
        val d = m.file.parentFile!!.apply { mkdirs() }
        d.listFiles()?.forEach { it.delete() }   // an older app version's copy
        val tmp = File(d, m.file.name + ".part")
        ctx.assets.open("$ASSET_DIR/model.onnx").use { input -> tmp.outputStream().use { input.copyTo(it, 64 * 1024) } }
        if (!tmp.renameTo(m.file)) { tmp.copyTo(m.file, overwrite = true); tmp.delete() }
        return m.file
    }

    /** The downloaded model, or null. Cheap (cached on the state file's time). */
    fun downloaded(ctx: Context): Installed? {
        val f = File(dir(ctx), "installed.json")
        val stamp = if (f.isFile) f.lastModified() else 0L
        cache?.let { if (it.first == stamp) return it.second }
        val v = if (stamp == 0L) null else runCatching {
            val o = JSONObject(f.readText())
            val file = File(dir(ctx), o.getString("file"))
            if (!file.isFile || file.length() != o.getLong("bytes")) null
            else Installed(o.getString("id"), file, o.getString("sha256"), o.getInt("w"), o.getInt("h"), o.getDouble("threshold").toFloat(), o.optString("source"))
        }.getOrNull()
        cache = stamp to v
        return v
    }

    /** Parse a release manifest (pure; see tools/detector/train_colab.ipynb step 8). */
    internal fun parseManifest(text: String, source: String, base: String): List<Offer> {
        val o = JSONObject(text)
        require(o.optString("kind") == "vscreen-detector") { "not a detector manifest" }
        val arr = o.getJSONArray("models")
        return (0 until arr.length()).map { i ->
            val m = arr.getJSONObject(i); val inp = m.getJSONObject("input")
            val sha = m.getString("sha256").lowercase()
            require(Regex("^[0-9a-f]{64}$").matches(sha)) { "bad sha256" }
            val file = m.getString("file")
            require(Regex("^[A-Za-z0-9._-]{1,120}$").matches(file) && !file.startsWith(".")) { "bad file name" }
            Offer(m.getString("id"), file, sha, m.getLong("bytes"), inp.getInt("w"), inp.getInt("h"),
                m.optDouble("threshold", 0.25).toFloat(), m.optBoolean("default"), m.optJSONObject("val")?.optDouble("hit_rate"), source, base)
        }
    }

    /** Hosts the shell's way out leads to for a model (ADR-013). */
    private val HOSTS = listOf("raw.githubusercontent.com", "cdn.jsdelivr.net")

    private fun sources(ctx: Context, file: String): List<Downloads.Source> =
        SOURCES.flatMap { (name, base) -> Downloads.ways(ctx, name, base + file, HOSTS) }.sortedBy { it.turn }

    /** The larger model of the newest release. */
    object Large : Downloads.Item {
        override val id = "icon-model"
        override val title get() = tr(S.detector_large_model_40_mb_slower)
        override val page = "SETTINGS"
        override val done get() = tr(S.download_installed)
        @Volatile private var offer: Offer? = null

        override fun plan(ctx: Context): Downloads.Plan {
            val (from, text) = Downloads.text(sources(ctx, "manifest.json"), 256 * 1024)
            val name = SOURCES.first { from.name.startsWith(it.first) }
            val here = setOf(builtIn(ctx)?.sha256, downloaded(ctx)?.sha256)
            val pick = parseManifest(text, name.first, name.second).filter { it.sha256 !in here }.maxByOrNull { it.bytes }
                ?: throw Downloads.Refused(tr(S.detector_no_larger_model_yet))
            offer = pick
            return Downloads.Plan(sources(ctx, pick.file), File(dir(ctx), pick.file), pick.bytes, pick.sha256)
        }

        override fun finish(ctx: Context, file: File) {
            val o = offer ?: throw IOException("no offer")
            val d = dir(ctx)
            d.listFiles()?.forEach { if (it.isFile && it.name != file.name && it.name.endsWith(".onnx")) it.delete() }
            val state = JSONObject().put("id", o.id).put("file", o.file).put("sha256", o.sha256).put("bytes", o.bytes)
                .put("w", o.inW).put("h", o.inH).put("threshold", o.threshold.toDouble()).put("source", o.source)
                .put("license", LICENSE).put("at", System.currentTimeMillis())
            if (!File(d, "installed.json.tmp").apply { writeText(state.toString()) }.renameTo(File(d, "installed.json"))) throw IOException("installed.json")
            cache = null
            use(ctx, large = true)
            AppLogger.info(TAG, "installed ${o.id}")
        }
    }

    /** Delete the downloaded model from the phone; the built-in one is used again. */
    fun remove(ctx: Context) {
        Downloads.cancel(Large.id)
        VScreenDetector.close()
        downloadFiles(ctx).forEach { it.delete() }
        cache = null
        VScreenDetector.reset(ctx)
    }
}
