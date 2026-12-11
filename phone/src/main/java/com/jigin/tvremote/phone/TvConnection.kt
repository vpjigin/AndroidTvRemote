package com.jigin.tvremote.phone

import android.net.Network
import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One persistent TCP connection to the TV, bound to the Wi-Fi [Network].
 * Lines are enqueued by [send]; a writer thread drains them. Replies go to [onReply] on the UI thread.
 */
class TvConnection(
    private val ip: String,
    private val port: Int,
    private val networkProvider: () -> Network?,
    private val runOnUi: (block: () -> Unit) -> Unit,
    private val onStatus: (connected: Boolean) -> Unit,
    private val onReply: (String) -> Unit,
    private val onForeignService: (got: String?) -> Unit,
) {
    private val queue = LinkedBlockingQueue<String>()
    private val wantConnected = AtomicBoolean(false)
    private var connectThread: Thread? = null

    @Volatile private var socket: Socket? = null
    private var foreignReported = false

    fun start() {
        if (wantConnected.getAndSet(true)) return
        connectThread = Thread({
            while (wantConnected.get()) {
                try {
                    connectOnce()
                } catch (e: Exception) {
                    if (wantConnected.get()) Log.e(TAG, "connect failed", e)
                }
                closeSocket()
                if (!wantConnected.get()) break
                runOnUi { onStatus(false) }
                try {
                    Thread.sleep(2_000)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "tv-connect").also { it.start() }
    }

    fun stop() {
        wantConnected.set(false)
        connectThread?.interrupt()
        closeSocket()
        queue.clear()
        connectThread = null
    }

    fun send(line: String) {
        if (!wantConnected.get()) return
        queue.offer(line)
    }

    private fun connectOnce() {
        val net = networkProvider() ?: throw IllegalStateException("Not on Wi-Fi")
        val s = Socket()
        net.bindSocket(s)
        s.tcpNoDelay = true
        s.connect(InetSocketAddress(ip, port), 3_000)
        val reader = BufferedReader(InputStreamReader(s.getInputStream()))
        val writer = PrintWriter(s.getOutputStream(), true)
        val handshake = reader.readLine()
        if (handshake != "TVREMOTE 1") {
            s.close()
            if (!foreignReported) {
                foreignReported = true
                runOnUi { onForeignService(handshake) }
            }
            return
        }
        foreignReported = false
        socket = s
        runOnUi { onStatus(true) }

        val writerThread = Thread({
            try {
                while (wantConnected.get() && !s.isClosed) {
                    val line = queue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                    writer.println(line)
                    if (writer.checkError()) break
                }
            } catch (_: Exception) {
            }
        }, "tv-writer")

        val readerThread = Thread({
            try {
                while (wantConnected.get() && !s.isClosed) {
                    val reply = reader.readLine() ?: break
                    runOnUi { onReply(reply) }
                }
            } catch (_: Exception) {
            }
        }, "tv-reader")

        writerThread.start()
        readerThread.start()
        readerThread.join()
        closeSocket()
        writerThread.interrupt()
        writerThread.join(500)
    }

    private fun closeSocket() {
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
    }

    companion object {
        private const val TAG = "TvRemote"
    }
}
