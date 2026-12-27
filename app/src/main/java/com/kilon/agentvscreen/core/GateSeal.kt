package com.kilon.agentvscreen.core

import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * How [Gate] knows that who answers on an internal port is the app. Any app on the phone may listen on a loopback port
 * that ours has left (killed, or restarting), and what Gate forwards carries access tokens. So Gate asks every
 * connection something new, and only the holder of the app's key can answer. The key is made anew in each process and
 * goes to Gate over Binder. The port is part of the answer: one that listens elsewhere cannot have the app answer for it.
 */
internal object GateSeal {
    const val KEY = 32
    const val ASK = 16
    private const val ANSWER = 33
    private const val WAIT_MS = 300
    private val random = SecureRandom()

    /** Of this process. The one that counts is the app's; in Gate's own process nobody knows it. */
    val key: ByteArray = ByteArray(KEY).also(random::nextBytes)

    private fun answerTo(ask: ByteArray, port: Int, key: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        update("avs-gate-1".toByteArray()); update(ask); update((port ushr 8).toByte()); update(port.toByte())
        byteArrayOf(Gate.ACCEPT_ACK_BYTE.toByte()) + doFinal()
    }

    private fun InputStream.exactly(n: Int): ByteArray? {
        val b = ByteArray(n); var at = 0
        while (at < n) { val k = read(b, at, n - at); if (k < 0) return null; at += k }
        return b
    }

    /** The app's side, on a connection just accepted: answer what Gate asks. False when nothing is asked in time. */
    fun answer(s: Socket, key: ByteArray = this.key): Boolean {
        val before = s.soTimeout
        return try {
            s.soTimeout = WAIT_MS
            val ask = s.getInputStream().exactly(ASK) ?: return false
            s.getOutputStream().run { write(answerTo(ask, s.localPort, key)); flush() }
            s.soTimeout = before
            true
        } catch (_: IOException) { false }
    }

    /** Gate's side, on a connection just made, within the timeout set on it: true when the app answered. */
    fun isApp(s: Socket, key: ByteArray): Boolean = try {
        val ask = ByteArray(ASK).also(random::nextBytes)
        s.getOutputStream().run { write(ask); flush() }
        val said = s.getInputStream().exactly(ANSWER)
        said != null && MessageDigest.isEqual(said, answerTo(ask, s.port, key))
    } catch (_: IOException) { false }
}
