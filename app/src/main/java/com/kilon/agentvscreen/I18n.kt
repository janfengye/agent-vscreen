package com.kilon.agentvscreen

import android.content.Context
import android.content.SharedPreferences
import java.util.Locale

/**
 * 1.1.7: one language for everything the app says, to the user (UI, overlay, notifications) and to the agent
 * (guide, memory note, command replies). AUTO follows the system where the table has its language, English otherwise. Texts stay next to their use as tr("中文", "English") pairs, so a string and its translation never drift
 * apart.
 *
 * 2.0.1-beta2 (rainbow: support Japanese, languages on an equal footing): texts live in one table, a column per
 * language ([Strings]); code calls tr(S.<key>, values…). Agents read Chinese or English only.
 */
object I18n {
    /** [key] is the table's column, [label] the language's own name. */
    enum class Lang(val key: String, val label: String = "") {
        AUTO("auto"), ZH("zh", "简体中文"), ZH_HANT("zh-hant", "繁體中文"), EN("en", "English"), JA("ja", "日本語"), KO("ko", "한국어"),
        ES("es", "Español"), FR("fr", "Français"), PT("pt", "Português (Brasil)"), RU("ru", "Русский"), ID("id", "Bahasa Indonesia"),
    }

    private var prefs: SharedPreferences? = null
    @Volatile private var cached: Lang = Lang.AUTO

    fun init(ctx: Context) {
        prefs = ctx.getSharedPreferences("agent_vscreen_api", Context.MODE_PRIVATE)
        cached = Lang.entries.firstOrNull { it.key == prefs?.getString("lang", null) } ?: Lang.AUTO
    }

    var choice: Lang
        get() = cached
        set(v) { cached = v; prefs?.edit()?.putString("lang", v.key)?.apply() }

    /**
     * 1.2: a caller may ask for its own reply language (`lang` in the request). It holds for the thread that runs the
     * command; work handed to another thread keeps it through [carry]. The app's own UI is never affected.
     */
    private val forced = ThreadLocal<Boolean?>()

    /** "zh" / "en" → that language for [block] on this thread; anything else → the app's language. */
    fun <T> with(lang: String?, block: () -> T): T {
        val want = when (lang?.trim()?.lowercase()?.take(2)) { "zh" -> false; "en" -> true; else -> null }
        if (want == null) return block()
        val before = forced.get()
        forced.set(want)
        try { return block() } finally { if (before == null) forced.remove() else forced.set(before) }
    }

    /** A wrapper that runs work on another thread in this thread's reply language. */
    fun <T> carry(block: () -> T): () -> T {
        val f = forced.get() ?: return block
        return { val before = forced.get(); forced.set(f); try { block() } finally { if (before == null) forced.remove() else forced.set(before) } }
    }

    /** True when what is not in the user's own language is English; Chinese otherwise. Agents read one of the two. */
    val en: Boolean
        get() = forced.get() ?: when (cached) {
            Lang.ZH, Lang.ZH_HANT -> false
            Lang.AUTO -> !Locale.getDefault().language.equals("zh", ignoreCase = true)
            else -> true
        }
    val code: String get() = if (en) "en" else "zh"

    /**
     * The table's code of [locale]. Android before 14 still calls Indonesian by its old code, "in". Chinese is
     * Traditional by its script, or where the region writes it when none is given.
     */
    internal fun codeOf(locale: Locale): String = when (val l = locale.language.lowercase()) {
        "in" -> "id"
        "zh" -> if (locale.script == "Hant" || locale.script.isEmpty() && locale.country in setOf("TW", "HK", "MO")) "zh-hant" else l
        else -> l
    }

    /** For numbers and dates in the app's own language. */
    val locale: Locale get() = if (cached == Lang.AUTO) Locale.getDefault() else Locale.forLanguageTag(cached.key)

    /** The table column for the current text language: a caller's forced reply language, else the app's. */
    val column: Int
        get() {
            forced.get()?.let { return if (it) Strings.EN else Strings.ZH }
            val code = when (cached) {
                Lang.AUTO -> codeOf(Locale.getDefault())
                else -> cached.key
            }
            val c = Strings.column(code)
            return if (c >= 0) c else Strings.EN
        }

    /** The app's own language is Japanese (never while a caller forced a reply language on this thread). */
    val ja: Boolean
        get() = forced.get() == null && when (cached) {
            Lang.JA -> true
            Lang.AUTO -> Locale.getDefault().language.equals("ja", ignoreCase = true)
            else -> false
        }
}

/**
 * The text [id] (an `S.` constant) in the current language, with `{0}`, `{1}` filled from [args] in order. A language
 * column left empty (agent-only rows) falls back to English, Traditional Chinese to Simplified.
 */
fun tr(id: Int, vararg args: Any?): String {
    val text = Strings.text(id, I18n.column)
    return if (args.isEmpty()) text else Strings.fill(text, args)
}

/** Always formats [id] in English, for technical diagnostic logs that must survive non-ASCII scrubbing. */
fun trEn(id: Int, vararg args: Any?): String {
    val text = Strings.text(id, Strings.EN)
    return if (args.isEmpty()) text else Strings.fill(text, args)
}

/**
 * A pair that lives as data rather than in the table: enum titles, command specs, release notes, and replies an agent
 * composes from pieces (agents read Chinese or English only). In another language the English is looked up in the
 * table, so a title that is also a table text still shows translated; what is not there stays English (Simplified
 * Chinese for a reader of Traditional).
 */
fun trPair(zh: String, en: String): String = when (val c = I18n.column) {
    Strings.ZH -> zh
    Strings.EN -> en
    else -> Strings.byEnglish(en, c) ?: if (I18n.en) en else zh
}

/** "3 步" / "3 steps", "1 step". */
fun steps(n: Int): String = if (n == 1) tr(S.i18n_one_step) else tr(S.i18n_n_steps, n)

/**
 * 2.0.1-beta2 (rainbow: languages on an equal footing, more to come): every text the app shows is one row of
 * resources/i18n/strings.tsv (key, scope, then one column per language), and code names it by its [S] constant.
 * Edit the table with tools/i18n/strings.py, which regenerates [S] and checks every column is filled.
 */
object Strings {
    const val ZH = 0
    const val EN = 1

    /** Chinese and English are always there; the app shows one more language at a time, read when it is first asked for. */
    private class Table(val langs: List<String>, val zh: Array<String>, val en: Array<String>, val english: Map<String, Int>)

    private val table: Table by lazy { load() }
    private val more = java.util.concurrent.ConcurrentHashMap<Int, Array<String>>()
    /** For a diagnostic report only, so nothing holds on to it. */
    @Volatile private var toEnglish = java.lang.ref.SoftReference<Map<String, String>>(null)

    private fun <T> lines(block: (Sequence<String>) -> T): T =
        (Strings::class.java.classLoader?.getResourceAsStream("i18n/strings.tsv") ?: error("i18n/strings.tsv is missing from the app"))
            .bufferedReader(Charsets.UTF_8).useLines(block)

    /** Cell [n] of a row; "" past its end. */
    private fun cell(line: String, n: Int): String {
        var from = 0
        repeat(n) { from = line.indexOf('\t', from) + 1; if (from == 0) return "" }
        val to = line.indexOf('\t', from)
        return line.substring(from, if (to < 0) line.length else to).replace('⏎', '\n')
    }

    private fun load(): Table = lines { all ->
        val rows = all.filter { it.isNotEmpty() }.iterator()
        val langs = rows.next().split('\t').drop(2)
        val zh = ArrayList<String>(4_096); val en = ArrayList<String>(4_096)
        val english = HashMap<String, Int>(8_192)
        for (row in rows) {
            zh += cell(row, 2)
            en += cell(row, 3).also { if (it.indexOf('{') < 0) english.putIfAbsent(it, en.size) }
        }
        Table(langs, zh.toTypedArray(), en.toTypedArray(), english)
    }

    private fun texts(col: Int): Array<String> = when (col) {
        ZH -> table.zh
        EN -> table.en
        else -> more.getOrPut(col) { lines { all -> all.filter { it.isNotEmpty() }.drop(1).map { cell(it, col + 2) }.toList().toTypedArray() } }
    }

    private fun reverse(): Map<String, String> = toEnglish.get() ?: HashMap<String, String>(16_384).also { m ->
        lines { all ->
            for (row in all.drop(1)) {
                if (row.isEmpty()) continue
                val en = cell(row, 3)
                if (en.isEmpty() || en.indexOf('{') >= 0) continue
                // Only parameterless app strings >= 4 chars containing non-ASCII text: never short words
                // or user screen content, always verbatim static app copy from our own strings.tsv.
                for (loc in row.split('\t').drop(2)) if (loc.length >= 4 && loc.indexOf('{') < 0 && loc.any { it.code > 127 }) m.putIfAbsent(loc.replace('⏎', '\n'), en)
            }
        }
        toEnglish = java.lang.ref.SoftReference(m)
    }

    /** Reverse-lookup a verbatim localized static string from `strings.tsv` back to English (for log scrubbing). */
    fun toEnglish(localized: String): String? = reverse()[localized]

    /** The column of a language code ("zh", "en", "ja"…), or -1 when the table has none. */
    fun column(code: String): Int = table.langs.indexOf(code)

    fun text(id: Int, col: Int): String {
        if (col == ZH) return table.zh[id].ifEmpty { table.en[id] }
        if (col == EN) return table.en[id]
        return texts(col)[id].ifEmpty { if (table.langs[col].startsWith("zh")) table.zh[id] else table.en[id] }
    }

    fun byEnglish(en: String, col: Int): String? =
        table.english[en]?.let { texts(col)[it] }?.takeIf { it.isNotEmpty() }

    fun fill(text: String, args: Array<out Any?>): String {
        val sb = StringBuilder(text.length + 16)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '{') {
                var j = i + 1
                while (j < text.length && text[j].isDigit()) j++
                if (j > i + 1 && j < text.length && text[j] == '}') {
                    val n = text.substring(i + 1, j).toInt()
                    if (n < args.size) { sb.append(args[n]); i = j + 1; continue }
                }
            }
            sb.append(c); i++
        }
        return sb.toString()
    }
}
