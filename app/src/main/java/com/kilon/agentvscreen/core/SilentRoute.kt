package com.kilon.agentvscreen.core

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecord
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log

/**
 * 2.1.1-beta8 (#154): the second way to silence an app, for systems that take the PLAY_AUDIO app-op, answer that all is
 * well and keep nothing (vivo's OriginOS, some ColorOS builds). Lives in the screen service, which runs as the shell or
 * root and so may route audio (Android 13 and up; before that the system refuses and [take] says so).
 *
 * The system is told that whatever this uid plays goes to a loopback of ours instead of the speaker or the headset.
 * Nobody reads the loopback. It holds for players the app has already and for those it makes later, and leaves nothing
 * behind: the route ends with this process, whatever ended it.
 *
 * The loopback is there only while something records it, and recording keeps the phone from sleeping. For an app on the
 * background screen it records all the time ([Why.SCREEN]: no first note may escape). For one the user silenced for
 * good ([Why.HAND]) it records while the app has a player at work and for [LINGER_MS] after.
 */
@SuppressLint("PrivateApi", "SoonBlockedPrivateApi", "DiscouragedPrivateApi", "MissingPermission", "NewApi") // [take] asks for the release
internal class SilentRoute(private val context: () -> Context) {
    enum class Why { SCREEN, HAND }

    private class Route(val policy: Any, val address: String) {
        val why = HashSet<Why>()
        var sink: AudioRecord? = null
    }

    private val routes = HashMap<Int, Route>()
    private val audio by lazy { AudioManager::class.java.getDeclaredConstructor(Context::class.java).apply { isAccessible = true }.newInstance(context()) }
    private val handler by lazy { Handler(HandlerThread("vscreen-silent-route").apply { isDaemon = true; start() }.looper) }
    private var watching: AudioManager.AudioPlaybackCallback? = null

    /** Silence [uid]; false when the system does not allow it, and then nothing of ours is left. */
    @Synchronized fun take(uid: Int, why: Why): Boolean = asOurselves {
        if (Build.VERSION.SDK_INT < 31) return false
        val had = routes[uid]
        val r = had ?: runCatching { register(uid) }.onFailure { Log.w(TAG, "uid $uid: ${it.javaClass.simpleName}: ${it.message ?: it.cause?.message}") }.getOrNull() ?: return false
        if (!listen(r)) { if (had == null) unregister(r); return false }
        r.why += why
        routes[uid] = r
        watch()
        true
    }

    @Synchronized fun give(uid: Int, why: Why): Unit = asOurselves {
        val r = routes[uid] ?: return
        r.why -= why
        if (r.why.isEmpty()) { routes -= uid; unregister(r) }
        watch()
    }

    /**
     * We are called by the app. Inside its call the audio classes name the app as the one who records, under the shell's
     * package; as root the system takes that at its word and refuses the pair.
     */
    private inline fun <T> asOurselves(block: () -> T): T {
        val caller = Binder.clearCallingIdentity()
        try { return block() } finally { Binder.restoreCallingIdentity(caller) }
    }

    @Synchronized fun holds(uid: Int): Boolean = uid in routes

    /** Every silenced uid, and whether it is heard all the same. */
    fun state(): Map<Int, Boolean> {
        val held = synchronized(this) { routes.keys.toSet() }
        return if (held.isEmpty()) emptyMap() else players().let { ps -> held.associateWith { uid -> ps.any { it.uid == uid && it.loud } } }
    }

    private class Playing(val uid: Int, val started: Boolean, val device: Int?) {
        /** Playing into something other than a loopback. No device named: it has not been given one yet. */
        val loud get() = started && device != null && device != REMOTE_SUBMIX
    }

    private fun players(from: List<AudioPlaybackConfiguration>? = null): List<Playing> = runCatching {
        (from ?: audio.activePlaybackConfigurations).map { c ->
            Playing(call(c, "getClientUid") as Int, call(c, "getPlayerState") as Int == STARTED, runCatching { c.audioDeviceInfo?.type }.getOrNull())
        }
    }.getOrDefault(emptyList())

    private fun register(uid: Int): Route {
        val rule = make("AudioMixingRule") { b -> call(b, "setTargetMixRole", MIX_ROLE_PLAYERS); call(b, "addMixRule", RULE_MATCH_UID, uid) }
        val mix = make("AudioMix", rule) { b -> call(b, "setFormat", format(AudioFormat.CHANNEL_OUT_STEREO)); call(b, "setRouteFlags", ROUTE_FLAG_LOOP_BACK) }
        val policy = make("AudioPolicy", context()) { b -> call(b, "addMix", mix) }
        val rc = call(audio, "registerAudioPolicy", policy)
        check(rc == 0) { "audio policy refused ($rc)" }
        return Route(policy, call(mix, "getRegistration") as String)
    }

    private fun unregister(r: Route) {
        quiet(r)
        runCatching { call(audio, "unregisterAudioPolicy", r.policy) }
            .onFailure { Log.w(TAG, "unregister: ${it.cause ?: it}") }
    }

    /** Bring the loopback of [r] into being. It is never read: what is not fetched in time is dropped. */
    private fun listen(r: Route): Boolean {
        if (r.sink?.recordingState == AudioRecord.RECORDSTATE_RECORDING) return true
        quiet(r)
        return runCatching {
            val asked = AudioAttributes.Builder().also { call(it, "setInternalCapturePreset", SOURCE_REMOTE_SUBMIX); call(it, "addTag", "addr=${r.address}"); call(it, "addTag", "fixedVolume") }.build()
            val size = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(4_096)
            val sink = AudioRecord.Builder().setContext(context()).setAudioFormat(format(AudioFormat.CHANNEL_IN_STEREO)).setBufferSizeInBytes(size).also { call(it, "setAudioAttributes", asked) }.build()
            r.sink = sink
            sink.startRecording()
            sink.recordingState == AudioRecord.RECORDSTATE_RECORDING
        }.onFailure { Log.w(TAG, "loopback: ${it.javaClass.simpleName}: ${it.message ?: it.cause?.message}") }.getOrDefault(false).also { if (!it) quiet(r) }
    }

    private fun quiet(r: Route) {
        r.sink?.let { s -> runCatching { s.stop() }; runCatching { s.release() } }
        r.sink = null
    }

    /** Follow the players as long as an app is silenced by hand only. */
    private fun watch() {
        val need = routes.values.any { Why.SCREEN !in it.why }
        val was = watching
        if (need && was == null) {
            val cb = object : AudioManager.AudioPlaybackCallback() {
                override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) = follow(players(configs))
            }
            runCatching { audio.registerAudioPlaybackCallback(cb, handler); watching = cb }.onFailure { Log.w(TAG, "players: $it") }
        } else if (!need && was != null) {
            runCatching { audio.unregisterAudioPlaybackCallback(was) }
            watching = null
        }
        handler.removeCallbacks(rest)
        if (need) handler.postDelayed(rest, LINGER_MS)
    }

    @Synchronized private fun follow(ps: List<Playing>) {
        val at = ps.filter { it.started }.mapTo(HashSet()) { it.uid }
        routes.forEach { (uid, r) -> if (uid in at) listen(r) }
        handler.removeCallbacks(rest)
        handler.postDelayed(rest, LINGER_MS)
    }

    private val rest = Runnable {
        synchronized(this) {
            // Without the callback nothing would start it again.
            if (watching == null) return@synchronized
            val at = players().filter { it.started }.mapTo(HashSet()) { it.uid }
            routes.forEach { (uid, r) -> if (Why.SCREEN !in r.why && uid !in at) quiet(r) }
        }
    }

    private fun format(channels: Int): AudioFormat = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE).setChannelMask(channels).build()

    /** `android.media.audiopolicy.<name>.Builder(arg)`, filled by [fill] and built. */
    private fun make(name: String, arg: Any? = null, fill: (Any) -> Unit): Any {
        val c = Class.forName("android.media.audiopolicy.$name\$Builder").declaredConstructors.first { it.parameterCount == if (arg == null) 0 else 1 }.apply { isAccessible = true }
        return call((if (arg == null) c.newInstance() else c.newInstance(arg)).also(fill), "build")!!
    }

    private fun call(on: Any, name: String, vararg args: Any): Any? =
        generateSequence<Class<*>>(on.javaClass) { it.superclass }.flatMap { it.declaredMethods.asSequence() }.first { it.name == name && it.parameterCount == args.size }
            .apply { isAccessible = true }.invoke(on, *args)

    private companion object {
        const val TAG = "VScreenSilentRoute"
        const val LINGER_MS = 30_000L
        const val RATE = 48_000
        // Hidden constants of android.media.audiopolicy and AudioPlaybackConfiguration, the same since Android 9.
        const val MIX_ROLE_PLAYERS = 0
        const val RULE_MATCH_UID = 0x1 shl 2
        const val ROUTE_FLAG_LOOP_BACK = 0x1 shl 1
        const val SOURCE_REMOTE_SUBMIX = 8
        const val STARTED = 2
        const val REMOTE_SUBMIX = 25
    }
}
