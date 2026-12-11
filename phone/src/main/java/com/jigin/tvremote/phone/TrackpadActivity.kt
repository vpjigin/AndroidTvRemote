package com.jigin.tvremote.phone

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.jigin.tvremote.phone.atv.AtvPrefs
import com.jigin.tvremote.phone.atv.AtvRemote
import com.jigin.tvremote.phone.atv.RemoteMessages

/** Full-screen joystick remote; reuses [ConnectionManager]'s persistent TV socket. */
class TrackpadActivity : Activity(), ConnectionListener {

    private lateinit var titleView: TextView
    private lateinit var statusView: TextView
    private lateinit var joystick: JoystickView
    private lateinit var speedValueView: TextView

    private var atvRemote: AtvRemote? = null
    private var atvPaired = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val density = resources.displayMetrics.density
        val pad = (12 * density).toInt()
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val savedLevel = prefs.getInt(KEY_POINTER_SPEED, DEFAULT_SPEED_LEVEL).coerceIn(1, 10)

        titleView = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        statusView = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.GRAY)
            setPadding((8 * density).toInt(), 0, (8 * density).toInt(), 0)
        }
        val closeBtn = Button(this).apply {
            text = "Close"
            isAllCaps = false
            setOnClickListener { finish() }
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(Color.parseColor("#EEEEEE"))
            addView(titleView)
            addView(statusView)
            addView(closeBtn)
        }

        val hint = TextView(this).apply {
            text = "Arrows to move · OK to select"
            textSize = 13f
            setTextColor(Color.parseColor("#9AA3B2"))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        speedValueView = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#9AA3B2"))
        }
        val speedLabel = TextView(this).apply {
            text = "Pointer speed"
            textSize = 14f
            setTextColor(Color.parseColor("#D0D5DE"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val speedHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(speedLabel)
            addView(speedValueView)
        }
        val seekBar = SeekBar(this).apply {
            max = 9 // 0..9 → levels 1..10
            progress = savedLevel - 1
        }
        val speedRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * density).toInt(), pad, (20 * density).toInt(), pad)
            visibility = android.view.View.GONE
            addView(speedHeader)
            addView(seekBar)
        }

        val joySize = (200 * density).toInt()
        joystick = JoystickView(this).apply {
            layoutParams = LinearLayout.LayoutParams(joySize, joySize).also {
                it.gravity = Gravity.CENTER_HORIZONTAL
                it.bottomMargin = (16 * density).toInt()
            }
            showKnob = false
            maxSpeed = speedToMax(savedLevel)
            onCommand = { line -> handleCommand(line) }
        }
        speedValueView.text = savedLevel.toString()

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val level = progress + 1
                speedValueView.text = level.toString()
                joystick.maxSpeed = speedToMax(level)
                if (fromUser) prefs.edit().putInt(KEY_POINTER_SPEED, level).apply()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        val volRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(pad, 0, pad, pad)
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(navButton("Vol −") { volumeKey(RemoteMessages.KEY_VOLUME_DOWN) }, LinearLayout.LayoutParams(lp))
            addView(navButton("Mute") { volumeKey(RemoteMessages.KEY_VOLUME_MUTE) }, LinearLayout.LayoutParams(lp))
            addView(navButton("Vol +") { volumeKey(RemoteMessages.KEY_VOLUME_UP) }, LinearLayout.LayoutParams(lp))
        }

        val navRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(pad, pad, pad, pad)
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(navButton("Back") { navAction("BACK", RemoteMessages.KEY_BACK) }, LinearLayout.LayoutParams(lp))
            addView(navButton("Home") { navAction("HOME", RemoteMessages.KEY_HOME) }, LinearLayout.LayoutParams(lp))
            addView(navButton("Recents") { navAction("RECENTS", RemoteMessages.KEY_APP_SWITCH) }, LinearLayout.LayoutParams(lp))
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F1218"))
            addView(topBar)
            addView(hint)
            addView(speedRow)
            addView(joystick)
            addView(volRow)
            addView(navRow)
        }
        setContentView(root)
        refreshHeader()
    }

    override fun onResume() {
        super.onResume()
        ConnectionManager.setListener(this)
        refreshHeader()
        ensureAtvSession()
    }

    override fun onPause() {
        ConnectionManager.setListener(null)
        stopAtvSession()
        super.onPause()
    }

    override fun onStatus(connected: Boolean) {
        statusView.text = if (connected) "Connected" else "Reconnecting…"
        refreshHeader()
    }

    override fun onReply(reply: String) {
        val name = ConnectionManager.selected?.name ?: "TV"
        when {
            reply == "PONG" || reply.startsWith("OK") -> toast("$name: $reply")
            reply.startsWith("ERR") -> showError(name, reply)
            else -> showError(name, "Unexpected reply: $reply")
        }
    }

    override fun onForeignService(got: String?) {
        val name = ConnectionManager.selected?.name ?: "TV"
        showError(name, "Port is used by another service on the TV (got: $got)")
    }

    private fun ensureAtvSession() {
        val tv = ConnectionManager.selected
        atvPaired = tv != null && AtvPrefs.isPaired(this, tv.ip)
        if (!atvPaired || tv == null) {
            stopAtvSession()
            return
        }
        val existing = atvRemote
        if (existing != null) return
        Log.i(TAG, "starting AtvRemote for ${tv.ip}")
        val remote = AtvRemote(
            context = applicationContext,
            host = tv.ip,
            networkProvider = { wifiNetwork() },
            onAuthFailed = {
                AtvPrefs.setPaired(this, tv.ip, false)
                atvPaired = false
                stopAtvSession()
                showError("Pair again", "Remote TLS auth failed. Pair the remote again.")
                refreshHeader()
            },
            onConnectedChanged = { connected ->
                if (atvPaired) {
                    statusView.text = if (connected) "ATV remote" else "ATV reconnecting…"
                }
            }
        )
        atvRemote = remote
        remote.start()
    }

    private fun stopAtvSession() {
        atvRemote?.stop()
        atvRemote = null
    }

    private fun handleCommand(line: String) {
        if (atvPaired) {
            val remote = atvRemote
            if (remote == null) {
                toast("Remote not ready")
                return
            }
            when (line) {
                "DPAD UP" -> remote.sendKey(RemoteMessages.KEY_DPAD_UP)
                "DPAD DOWN" -> remote.sendKey(RemoteMessages.KEY_DPAD_DOWN)
                "DPAD LEFT" -> remote.sendKey(RemoteMessages.KEY_DPAD_LEFT)
                "DPAD RIGHT" -> remote.sendKey(RemoteMessages.KEY_DPAD_RIGHT)
                "DPAD CENTER" -> remote.sendKey(RemoteMessages.KEY_DPAD_CENTER)
                "LONGPRESS_START" ->
                    remote.sendKey(RemoteMessages.KEY_DPAD_CENTER, RemoteMessages.DIR_START_LONG)
                "LONGPRESS_END" ->
                    remote.sendKey(RemoteMessages.KEY_DPAD_CENTER, RemoteMessages.DIR_END_LONG)
                else -> {
                    // Mouse / custom commands still go to our TV app if present.
                    if (!ConnectionManager.send(line)) toast("Not connected")
                }
            }
        } else {
            val mapped = when (line) {
                "LONGPRESS_START" -> "LONGPRESS"
                "LONGPRESS_END" -> null
                else -> line
            }
            if (mapped != null && !ConnectionManager.send(mapped)) toast("Not connected")
        }
    }

    private fun navAction(legacy: String, keyCode: Int) {
        if (atvPaired) {
            atvRemote?.sendKey(keyCode) ?: toast("Remote not ready")
        } else {
            send(legacy)
        }
    }

    private fun volumeKey(keyCode: Int) {
        if (atvPaired) {
            atvRemote?.sendKey(keyCode) ?: toast("Remote not ready")
        } else {
            toast("Pair remote for volume keys")
        }
    }

    private fun refreshHeader() {
        val tv = ConnectionManager.selected
        titleView.text = tv?.name ?: "No TV"
        atvPaired = tv != null && AtvPrefs.isPaired(this, tv.ip)
        if (statusView.text.isNullOrEmpty()) {
            statusView.text = when {
                atvPaired && atvRemote?.isConnected == true -> "ATV remote"
                atvPaired -> "ATV reconnecting…"
                ConnectionManager.connected -> "Connected"
                else -> "Reconnecting…"
            }
        }
    }

    private fun send(command: String) {
        if (!ConnectionManager.send(command)) toast("Not connected")
    }

    private fun wifiNetwork(): Network? {
        val cm = getSystemService(ConnectivityManager::class.java)
        for (network in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(network) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            ) {
                return network
            }
        }
        return null
    }

    private fun navButton(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun showError(title: String, message: String) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    companion object {
        private const val TAG = "AtvRemote"
        private const val PREFS = "tvremote_prefs"
        private const val KEY_POINTER_SPEED = "pointer_speed"
        private const val DEFAULT_SPEED_LEVEL = 4

        private fun speedToMax(level: Int): Float = 4f + (level - 1) * 3.5f
    }
}
