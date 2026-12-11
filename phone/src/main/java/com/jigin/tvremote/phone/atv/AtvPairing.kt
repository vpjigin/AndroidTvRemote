package com.jigin.tvremote.phone.atv

import android.content.Context
import android.net.Network
import android.util.Log
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket

/**
 * Android TV Remote v2 pairing on port 6467.
 * Call [pair] from a background thread. [requestCode] is invoked on the same thread
 * and must block until the user supplies the 6-character hex code (or null to cancel).
 */
class AtvPairing(
    private val context: Context,
    private val host: String,
    private val network: Network,
    private val requestCode: () -> String?,
) {
    sealed class Result {
        object Success : Result()
        data class Failure(val message: String) : Result()
    }

    fun pair(): Result {
        var socket: SSLSocket? = null
        try {
            Log.i(TAG, "pairing connect $host:${AtvTls.PAIR_PORT}")
            socket = AtvTls.connect(context, network, host, AtvTls.PAIR_PORT)
            val inp = socket.inputStream
            val out = socket.outputStream

            fun send(msg: ByteArray) {
                Log.d(TAG, "pair send ${msg.size} bytes")
                ProtoWire.writeFrame(out, msg)
            }

            fun recv(): PoloMessages.Outer {
                val frame = ProtoWire.readFrame(inp)
                Log.d(TAG, "pair recv ${frame.size} bytes")
                return PoloMessages.decodeOuter(frame)
            }

            fun check(outer: PoloMessages.Outer): Result? {
                if (outer.status != PoloMessages.STATUS_OK) {
                    return Result.Failure("Pairing error status=${outer.status}")
                }
                return null
            }

            // 1. pairing_request
            send(
                PoloMessages.encodeOuter(
                    pairingRequest = PoloMessages.pairingRequest("atvremote", "TV Remote")
                )
            )

            // 2. pairing_request_ack -> options
            val ack1 = recv()
            check(ack1)?.let { return it }
            if (!ack1.pairingRequestAck) {
                return Result.Failure("Expected pairing_request_ack, got field ${ack1.which}")
            }
            send(PoloMessages.encodeOuter(options = PoloMessages.optionsHexInput()))

            // 3. options -> configuration
            val opts = recv()
            check(opts)?.let { return it }
            if (!opts.options) {
                return Result.Failure("Expected options, got field ${opts.which}")
            }
            send(PoloMessages.encodeOuter(configuration = PoloMessages.configurationHexInput()))

            // 4. configuration_ack -> show code dialog
            val cfgAck = recv()
            check(cfgAck)?.let { return it }
            if (!cfgAck.configurationAck) {
                return Result.Failure("Expected configuration_ack, got field ${cfgAck.which}")
            }

            val code = requestCode()?.trim()?.uppercase()?.replace(" ", "")
            if (code.isNullOrEmpty()) {
                return Result.Failure("Pairing cancelled")
            }
            if (code.length != 6 || code.any { it !in "0123456789ABCDEF" }) {
                return Result.Failure("Code must be 6 hex characters")
            }

            // 5. secret
            val clientCert = AtvTls.clientCertificate(context)
            val serverCert = socket.session.peerCertificates[0] as X509Certificate
            val (cMod, cExp) = AtvTls.rsaParts(clientCert)
            val (sMod, sExp) = AtvTls.rsaParts(serverCert)
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(cMod)
            digest.update(cExp)
            digest.update(sMod)
            digest.update(sExp)
            digest.update(AtvTls.hexToBytes(code.substring(2)))
            val hash = digest.digest()
            val expected = code.substring(0, 2).toInt(16)
            val got = hash[0].toInt() and 0xFF
            if (got != expected) {
                Log.w(TAG, "wrong code: hash[0]=${"%02X".format(got)} expected=${"%02X".format(expected)}")
                return Result.Failure("Wrong code")
            }
            send(PoloMessages.encodeOuter(secret = PoloMessages.secret(hash)))

            // 6. secret_ack
            val secretAck = recv()
            check(secretAck)?.let { return it }
            if (!secretAck.secretAck) {
                return Result.Failure("Expected secret_ack, got field ${secretAck.which}")
            }
            Log.i(TAG, "paired with $host")
            return Result.Success
        } catch (e: SSLHandshakeException) {
            Log.e(TAG, "pairing handshake failed", e)
            return Result.Failure("TLS handshake failed: ${e.message}")
        } catch (e: Exception) {
            Log.e(TAG, "pairing failed", e)
            return Result.Failure(e.message ?: "Pairing failed")
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        private const val TAG = "AtvRemote"

        /** Blocks the calling thread until [deliver] is invoked on the main thread. */
        fun blockingCodePrompt(
            timeoutSec: Long = 120,
            showDialog: (deliver: (String?) -> Unit) -> Unit,
        ): String? {
            val latch = CountDownLatch(1)
            val result = AtomicReference<String?>(null)
            showDialog { code ->
                result.set(code)
                latch.countDown()
            }
            latch.await(timeoutSec, TimeUnit.SECONDS)
            return result.get()
        }
    }
}
