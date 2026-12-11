package com.jigin.tvremote.tv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Runs in the background on the TV:
 *  1. Beacon thread  - shouts "I'm here" on the Wi-Fi every 2 seconds (UDP broadcast).
 *  2. Command thread - listens on TCP COMMAND_PORT (+ fallbacks) and executes commands.
 */
class ReceiverService : Service() {

    @Volatile private var running = false
    private var beaconSocket: DatagramSocket? = null
    private var serverSocket: ServerSocket? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startAsForeground()
        running = true
        Thread(::beaconLoop, "beacon").start()
        Thread(::serverLoop, "command-server").start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        running = false
        beaconSocket?.close()
        serverSocket?.close()
        super.onDestroy()
    }

    // ---------- 1. Discovery: TV shouts "I'm here" ----------

    private fun beaconLoop() {
        try {
            val socket = DatagramSocket().apply { broadcast = true }
            beaconSocket = socket
            val target = InetAddress.getByName("255.255.255.255")

            while (running) {
                val port = boundPort
                if (port != null) {
                    try {
                        val payload = JSONObject()
                            .put("app", Protocol.APP_ID)
                            .put("name", tvName())
                            .put("port", port)
                            .toString()
                            .toByteArray()
                        socket.send(DatagramPacket(payload, payload.size, target, Protocol.BEACON_PORT))
                    } catch (e: Exception) {
                        Log.w(TAG, "beacon send failed: ${e.message}") // e.g. Wi-Fi briefly down
                    }
                }
                Thread.sleep(Protocol.BEACON_INTERVAL_MS)
            }
        } catch (e: Exception) {
            if (running) Log.e(TAG, "beacon stopped", e)
        }
    }

    // ---------- 2. Commands from the phone ----------

    private fun serverLoop() {
        var lastError: Exception? = null
        var server: ServerSocket? = null
        for (offset in 0..10) {
            val port = Protocol.COMMAND_PORT + offset
            try {
                server = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(port))
                }
                boundPort = port
                bindError = null
                Log.i(TAG, "command server bound on $port")
                break
            } catch (e: Exception) {
                Log.e(TAG, "bind failed on port $port", e)
                lastError = e
            }
        }
        if (server == null) {
            boundPort = null
            bindError = lastError?.message ?: "bind failed"
            if (running) Log.e(TAG, "server could not bind any port", lastError)
            return
        }
        serverSocket = server
        try {
            while (running) {
                val client = server.accept()
                Thread({ handleClient(client) }, "client").start()
            }
        } catch (e: Exception) {
            if (running) Log.e(TAG, "server stopped", e)
        }
    }

    private fun handleClient(client: Socket) {
        client.use { socket ->
            // Same-network check: only accept phones with a private (LAN) address.
            val addr = socket.inetAddress
            if (!addr.isSiteLocalAddress && !addr.isLoopbackAddress) {
                Log.w(TAG, "rejected non-local client $addr")
                return
            }
            val writer = PrintWriter(socket.getOutputStream(), true)
            writer.println(Protocol.HANDSHAKE)
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            while (true) {
                val line = reader.readLine() ?: break
                val reply = handleCommand(line.trim())
                Log.i(TAG, "$addr: '$line' -> ${reply ?: "(no reply)"}")
                if (reply != null) writer.println(reply)
            }
        }
    }

    /** Returns null for fire-and-forget commands (MOVE / SCROLL). */
    private fun handleCommand(cmd: String): String? {
        when {
            cmd == "PING" -> return "PONG"
            cmd.startsWith("OPEN ") -> return openApp(cmd.removePrefix("OPEN ").trim())
            cmd.startsWith("MOVE ") -> {
                val parts = cmd.split(' ')
                if (parts.size >= 3) {
                    val dx = parts[1].toIntOrNull()
                    val dy = parts[2].toIntOrNull()
                    if (dx != null && dy != null) {
                        CursorAccessibilityService.instance?.move(dx, dy)
                    }
                }
                return null
            }
            cmd.startsWith("SCROLL ") -> {
                val parts = cmd.split(' ')
                when {
                    parts.size >= 3 -> {
                        val dx = parts[1].toIntOrNull()
                        val dy = parts[2].toIntOrNull()
                        if (dx != null && dy != null) {
                            CursorAccessibilityService.instance?.scroll(dx, dy)
                        }
                    }
                    parts.size == 2 -> {
                        val dy = parts[1].toIntOrNull()
                        if (dy != null) CursorAccessibilityService.instance?.scroll(0, dy)
                    }
                }
                return null
            }
            cmd.startsWith("DPAD ") -> {
                val c = CursorAccessibilityService.instance ?: return "ERR accessibility off"
                val dir = cmd.removePrefix("DPAD ").trim()
                return c.dpad(dir)
            }
            cmd == "CLICK" -> {
                val c = CursorAccessibilityService.instance ?: return "ERR accessibility off"
                return c.click()
            }
            cmd == "LONGPRESS" -> {
                val c = CursorAccessibilityService.instance ?: return "ERR accessibility off"
                return c.longPress()
            }
            cmd == "BACK" -> {
                val c = CursorAccessibilityService.instance ?: return "ERR accessibility off"
                return if (c.back()) "OK" else "ERR back failed"
            }
            cmd == "HOME" -> return bringHome()
            cmd == "LIST_FAVORITES" -> {
                val list = FavoritesStore(this).list()
                return "FAVORITES ${list.joinToString(",")}"
            }
            cmd.startsWith("PIN ") -> {
                val pkg = cmd.removePrefix("PIN ").trim()
                if (pkg.isEmpty()) return "ERR missing package"
                return if (FavoritesStore(this).pin(pkg)) "OK" else "ERR pin failed"
            }
            cmd.startsWith("UNPIN ") -> {
                val pkg = cmd.removePrefix("UNPIN ").trim()
                if (pkg.isEmpty()) return "ERR missing package"
                return if (FavoritesStore(this).unpin(pkg)) "OK" else "ERR not pinned"
            }
            cmd == "RECENTS" -> {
                val c = CursorAccessibilityService.instance ?: return "ERR accessibility off"
                return if (c.recents()) "OK" else "ERR recents failed"
            }
            else -> return "ERR unknown command"
        }
    }

    private fun bringHome(): String {
        val intent = Intent(this, LauncherActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        mainHandler.post {
            try {
                startActivity(intent)
            } catch (e: Exception) {
                Log.e(TAG, "could not bring home", e)
            }
        }
        return "OK"
    }

    private fun openApp(pkg: String): String {
        val pm = packageManager
        val intent = pm.getLeanbackLaunchIntentForPackage(pkg)
            ?: pm.getLaunchIntentForPackage(pkg)
            ?: return "ERR $pkg not installed"
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        mainHandler.post {
            try {
                startActivity(intent)
            } catch (e: Exception) {
                Log.e(TAG, "could not open $pkg", e)
            }
        }
        return "OK"
    }

    // ---------- helpers ----------

    private fun tvName(): String = "${Build.MANUFACTURER} ${Build.MODEL}".trim()

    private fun startAsForeground() {
        val channelId = "receiver"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(channelId, "Phone remote", NotificationManager.IMPORTANCE_LOW)
        )
        val notification = Notification.Builder(this, channelId)
            .setContentTitle("Phone remote is active")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(1, notification)
        }
    }

    companion object {
        private const val TAG = "TvRemote"

        /** Port the command server actually bound, or null if not yet / failed. */
        @Volatile var boundPort: Int? = null

        /** Last bind failure message when no port in the fallback range worked. */
        @Volatile var bindError: String? = null
    }
}
