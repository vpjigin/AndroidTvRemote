package com.jigin.tvremote.phone.atv

import android.content.Context
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.BufferedInputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket

/**
 * Android TV Remote v2 session on port 6466.
 * Auto-reconnects every 3s while [start]ed. Writer queue + reader thread.
 */
class AtvRemote(
    context: Context,
    private val host: String,
    private val networkProvider: () -> Network?,
    private val onAuthFailed: () -> Unit,
    private val onConnectedChanged: (Boolean) -> Unit = {},
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val writeQueue = LinkedBlockingQueue<ByteArray>(64)

    @Volatile private var features = RemoteMessages.FEATURES
    @Volatile private var tvStarted = false
    @Volatile private var socket: SSLSocket? = null
    @Volatile private var connected = false

    private var loopThread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        Log.i(TAG, "AtvRemote start $host")
        loopThread = Thread({ runLoop() }, "atv-remote").also { it.start() }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        Log.i(TAG, "AtvRemote stop $host")
        writeQueue.clear()
        writeQueue.offer(POISON)
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        loopThread?.interrupt()
        loopThread = null
        setConnected(false)
    }

    fun sendKey(code: Int, direction: Int = RemoteMessages.DIR_SHORT) {
        if (!running.get()) return
        val msg = RemoteMessages.keyInject(code, direction)
        if (!writeQueue.offer(msg)) {
            Log.w(TAG, "write queue full, dropping key $code")
        }
    }

    val isConnected: Boolean get() = connected

    private fun runLoop() {
        while (running.get()) {
            val network = networkProvider()
            if (network == null) {
                Log.w(TAG, "no Wi-Fi network; retry in 3s")
                sleepReconnect()
                continue
            }
            var ssl: SSLSocket? = null
            try {
                Log.i(TAG, "remote connect $host:${AtvTls.REMOTE_PORT}")
                ssl = AtvTls.connect(appContext, network, host, AtvTls.REMOTE_PORT)
                socket = ssl
                // Keepalive: block on reads; TV pings ~every 5s.
                ssl.soTimeout = 30_000
                writeQueue.clear()
                setConnected(true)

                val writerAlive = AtomicBoolean(true)
                val writer = Thread({
                    try {
                        val out = ssl.outputStream
                        while (running.get() && writerAlive.get()) {
                            val msg = writeQueue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                            if (msg === POISON) break
                            Log.d(TAG, "remote send ${msg.size}B")
                            ProtoWire.writeFrame(out, msg)
                        }
                    } catch (e: Exception) {
                        if (running.get()) Log.w(TAG, "writer ended: ${e.message}")
                    } finally {
                        try {
                            ssl.close()
                        } catch (_: Exception) {
                        }
                    }
                }, "atv-writer")
                writer.start()

                val inp = BufferedInputStream(ssl.inputStream)
                while (running.get()) {
                    val frame = ProtoWire.readFrame(inp)
                    Log.d(TAG, "remote recv ${frame.size}B")
                    for (msg in RemoteMessages.decode(frame)) {
                        handle(msg)
                    }
                }
                writerAlive.set(false)
                writeQueue.offer(POISON)
                writer.join(1000)
            } catch (e: SSLHandshakeException) {
                Log.e(TAG, "remote handshake failed (pair again?)", e)
                setConnected(false)
                mainHandler.post { onAuthFailed() }
                // Still retry; caller may clear paired flag.
                sleepReconnect()
            } catch (e: SSLException) {
                Log.w(TAG, "remote SSL error: ${e.message}")
                setConnected(false)
                val msg = e.message.orEmpty().lowercase()
                if (msg.contains("certificate") || msg.contains("handshake") ||
                    msg.contains("untrusted") || msg.contains("auth")
                ) {
                    mainHandler.post { onAuthFailed() }
                }
                sleepReconnect()
            } catch (e: Exception) {
                if (running.get()) Log.w(TAG, "remote disconnected: ${e.message}")
                setConnected(false)
                sleepReconnect()
            } finally {
                try {
                    ssl?.close()
                } catch (_: Exception) {
                }
                if (socket === ssl) socket = null
            }
        }
        setConnected(false)
    }

    private fun handle(msg: RemoteMessages.Inbound) {
        when (msg) {
            is RemoteMessages.Inbound.Configure -> {
                features = RemoteMessages.FEATURES and msg.code1
                Log.i(TAG, "remote_configure tv=${msg.code1} -> features=$features")
                enqueue(
                    RemoteMessages.configure(
                        code1 = features,
                        model = Build.MODEL,
                        vendor = Build.MANUFACTURER,
                    )
                )
            }
            is RemoteMessages.Inbound.SetActive -> {
                Log.i(TAG, "remote_set_active ${msg.active}")
                enqueue(RemoteMessages.setActive(features))
            }
            is RemoteMessages.Inbound.PingRequest -> {
                Log.d(TAG, "ping ${msg.val1}")
                enqueue(RemoteMessages.pingResponse(msg.val1))
            }
            is RemoteMessages.Inbound.Start -> {
                tvStarted = msg.started
                Log.i(TAG, "remote_start started=$tvStarted")
            }
            is RemoteMessages.Inbound.Error -> {
                Log.e(TAG, "remote_error value=${msg.value}")
            }
            is RemoteMessages.Inbound.Other -> {
                Log.d(TAG, "remote other field=${msg.field}")
            }
        }
    }

    private fun enqueue(msg: ByteArray) {
        if (!writeQueue.offer(msg)) Log.w(TAG, "queue full dropping reply")
    }

    private fun setConnected(value: Boolean) {
        if (connected == value) return
        connected = value
        mainHandler.post { onConnectedChanged(value) }
    }

    private fun sleepReconnect() {
        if (!running.get()) return
        try {
            Thread.sleep(3_000)
        } catch (_: InterruptedException) {
        }
    }

    companion object {
        private const val TAG = "AtvRemote"
        private val POISON = ByteArray(0)
    }
}
