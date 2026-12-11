package com.jigin.tvremote.phone

import android.net.Network
import android.os.Handler
import android.os.Looper

data class Tv(val name: String, val ip: String, val port: Int)

/** Callbacks delivered on the main thread to whichever activity is currently visible. */
interface ConnectionListener {
    fun onStatus(connected: Boolean)
    fun onReply(reply: String)
    fun onForeignService(got: String?)
}

/**
 * Process-wide TCP connection so MainActivity and TrackpadActivity share one socket.
 * Disconnect only when the home screen is finishing, not when switching screens.
 */
object ConnectionManager {
    @Volatile
    var connection: TvConnection? = null
        private set

    @Volatile
    var selected: Tv? = null
        private set

    @Volatile
    var connected: Boolean = false
        private set

    private val mainHandler = Handler(Looper.getMainLooper())
    private var listener: ConnectionListener? = null

    fun setListener(listener: ConnectionListener?) {
        this.listener = listener
        listener?.onStatus(connected)
    }

    fun connect(tv: Tv, networkProvider: () -> Network?) {
        val sameTarget = selected?.ip == tv.ip && selected?.port == tv.port && connection != null
        selected = tv
        if (sameTarget) {
            listener?.onStatus(connected)
            return
        }
        disconnect(keepSelected = true)
        connected = false
        listener?.onStatus(false)
        val conn = TvConnection(
            ip = tv.ip,
            port = tv.port,
            networkProvider = networkProvider,
            runOnUi = { block -> mainHandler.post(block) },
            onStatus = { c ->
                connected = c
                listener?.onStatus(c)
            },
            onReply = { reply -> listener?.onReply(reply) },
            onForeignService = { got -> listener?.onForeignService(got) },
        )
        connection = conn
        conn.start()
    }

    fun send(line: String): Boolean {
        val conn = connection ?: return false
        conn.send(line)
        return true
    }

    fun disconnect(keepSelected: Boolean = false) {
        connection?.stop()
        connection = null
        connected = false
        if (!keepSelected) selected = null
    }
}
