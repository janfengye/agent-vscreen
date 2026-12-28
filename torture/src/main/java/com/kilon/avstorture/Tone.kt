package com.kilon.avstorture

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.sin

/** A tone that goes on until it is stopped, like the music of an app. */
internal object Tone {
    private const val RATE = 44_100
    private var track: AudioTrack? = null

    @Synchronized fun play(on: Boolean) {
        track?.let { it.stop(); it.release() }
        track = null
        if (!on) return
        val samples = ShortArray(RATE) { i -> (sin(2 * PI * 440 * i / RATE) * 6_000).toInt().toShort() }
        track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(samples.size * 2).build().apply {
                write(samples, 0, samples.size)
                setLoopPoints(0, samples.size, -1)
                play()
            }
    }
}
