package com.jigin.tvremote.phone

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.util.Log
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.jigin.tvremote.phone.atv.AtvPairing
import com.jigin.tvremote.phone.atv.AtvPrefs
import com.jigin.tvremote.phone.atv.AtvTls
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress

/**
 * Discovers TVs and opens apps / ping. Trackpad lives in [TrackpadActivity]
 * and shares the socket via [ConnectionManager].
 */
class MainActivity : Activity(), ConnectionListener {

    // Keep in sync with the TV app's Protocol.kt
    private val appId = "tvremote"
    private val beaconPort = 9999

    private val tvs = LinkedHashMap<String, Tv>()   // key = ip

    @Volatile private var listening = false
    private var udpSocket: DatagramSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    private lateinit var status: TextView
    private lateinit var tvList: LinearLayout
    private lateinit var pairRemoteBtn: Button
    private lateinit var pairStatus: TextView
    private lateinit var openTrackpadBtn: Button
    @Volatile private var pairingInProgress = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AtvTls.migrateLegacy(this)
        AtvTls.ensureClientKey(this)

        status = TextView(this).apply { textSize = 16f; setPadding(0, 0, 0, 24) }
        tvList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val versionInfo = TextView(this).apply {
            text = "v${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE}) · built ${BuildConfig.BUILD_TIME}"
            textSize = 12f
            setTextColor(Color.GRAY)
            setPadding(0, 0, 0, 16)
        }

        val density = resources.displayMetrics.density
        pairRemoteBtn = Button(this).apply {
            text = "Pair remote"
            isAllCaps = false
            visibility = android.view.View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).also { it.topMargin = (8 * density).toInt() }
            setOnClickListener { startPairing() }
        }
        pairStatus = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#2E7D32"))
            visibility = android.view.View.GONE
            setPadding(0, (4 * density).toInt(), 0, 0)
        }
        openTrackpadBtn = Button(this).apply {
            text = "Open Trackpad"
            isAllCaps = false
            textSize = 18f
            isEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (56 * density).toInt()
            ).also { it.topMargin = (16 * density).toInt(); it.bottomMargin = (8 * density).toInt() }
            setOnClickListener {
                startActivity(Intent(this@MainActivity, TrackpadActivity::class.java))
            }
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 40, 40, 40)
            addView(versionInfo)
            addView(status)
            addView(label("TVs on this Wi-Fi"))
            addView(tvList)
            addView(pairRemoteBtn)
            addView(pairStatus)
            addView(openTrackpadBtn)
            addView(label("Send to selected TV"))
            addView(button("Home") { send("HOME") })
            addView(appButton("Open YouTube", "com.google.android.youtube.tv"))
            addView(appButton("Open Netflix", "com.netflix.ninja"))
            addView(appButton("Open JioHotstar", "in.startv.hotstar"))
            addView(button("Ping") { send("PING") })
        }
        setContentView(ScrollView(this).apply { addView(root) })
    }

    override fun onResume() {
        super.onResume()
        ConnectionManager.setListener(this)
        refreshStatus()
        startListening()
        ConnectionManager.selected?.let { tv ->
            if (ConnectionManager.connection == null) {
                ConnectionManager.connect(tv) { wifiNetwork() }
            }
        }
        updateTrackpadButton()
        updatePairUi()
    }

    override fun onPause() {
        ConnectionManager.setListener(null)
        stopListening()
        super.onPause()
    }

    override fun onDestroy() {
        if (isFinishing) ConnectionManager.disconnect()
        super.onDestroy()
    }

    // ---------- ConnectionListener ----------

    override fun onStatus(connected: Boolean) {
        refreshStatus()
        updateTrackpadButton()
        updatePairUi()
    }

    override fun onReply(reply: String) {
        val name = ConnectionManager.selected?.name ?: "TV"
        when {
            reply == "PONG" || reply.startsWith("OK") -> toast("$name: $reply")
            reply.startsWith("FAVORITES") -> toast("$name: $reply")
            reply.startsWith("ERR") -> showError(name, reply)
            else -> showError(name, "Unexpected reply: $reply")
        }
    }

    override fun onForeignService(got: String?) {
        val name = ConnectionManager.selected?.name ?: "TV"
        showError(name, "Port is used by another service on the TV (got: $got)")
    }

    // ---------- Discovery ----------

    private fun startListening() {
        if (listening) return
        listening = true

        val wifi = applicationContext.getSystemService(WifiManager::class.java)
        multicastLock = wifi.createMulticastLock("tvremote").apply {
            setReferenceCounted(false)
            acquire()
        }

        Thread({
            try {
                val socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(beaconPort))
                }
                udpSocket = socket
                val buf = ByteArray(1024)
                while (listening) {
                    val packet = DatagramPacket(buf, buf.size)
                    socket.receive(packet)
                    val json = JSONObject(String(packet.data, 0, packet.length))
                    if (json.optString("app") != appId) continue
                    val tv = Tv(
                        name = json.optString("name", "TV"),
                        ip = packet.address.hostAddress ?: continue,
                        port = json.optInt("port", 48231)
                    )
                    runOnUiThread { onTvFound(tv) }
                }
            } catch (e: Exception) {
                if (listening) Log.e(TAG, "listen failed", e)
            }
        }, "beacon-listener").start()
    }

    private fun stopListening() {
        listening = false
        udpSocket?.close()
        udpSocket = null
        multicastLock?.release()
        multicastLock = null
    }

    private fun onTvFound(tv: Tv) {
        val prev = tvs.put(tv.ip, tv)
        val isNew = prev == null
        val portChanged = prev != null && prev.port != tv.port
        val selected = ConnectionManager.selected
        if (selected == null) {
            ConnectionManager.connect(tv) { wifiNetwork() }
        } else if (selected.ip == tv.ip && portChanged) {
            ConnectionManager.connect(tv) { wifiNetwork() }
        }
        if (isNew) renderTvList()
        refreshStatus()
        updateTrackpadButton()
        updatePairUi()
    }

    private fun renderTvList() {
        tvList.removeAllViews()
        tvs.values.forEach { tv ->
            tvList.addView(button("${tv.name}  •  ${tv.ip}") {
                ConnectionManager.connect(tv) { wifiNetwork() }
                refreshStatus()
                updateTrackpadButton()
                updatePairUi()
            })
        }
    }

    private fun updatePairUi() {
        val tv = ConnectionManager.selected
        if (tv == null) {
            pairRemoteBtn.visibility = android.view.View.GONE
            pairStatus.visibility = android.view.View.GONE
            return
        }
        val paired = AtvPrefs.isPaired(this, tv.ip)
        if (paired) {
            pairRemoteBtn.visibility = android.view.View.GONE
            pairStatus.visibility = android.view.View.VISIBLE
            pairStatus.text = "Remote paired ✓"
        } else {
            pairRemoteBtn.visibility = android.view.View.VISIBLE
            pairRemoteBtn.isEnabled = !pairingInProgress
            pairRemoteBtn.text = if (pairingInProgress) "Pairing…" else "Pair remote"
            pairStatus.visibility = android.view.View.GONE
        }
    }

    private fun startPairing() {
        val tv = ConnectionManager.selected ?: run {
            toast("Select a TV first")
            return
        }
        val network = wifiNetwork() ?: run {
            toast("Connect to Wi-Fi")
            return
        }
        if (pairingInProgress) return
        pairingInProgress = true
        updatePairUi()
        toast("Look at the TV for a pairing code…")
        Thread({
            val result = AtvPairing(
                context = applicationContext,
                host = tv.ip,
                network = network,
                requestCode = {
                    AtvPairing.blockingCodePrompt { deliver ->
                        runOnUiThread { showPairCodeDialog(deliver) }
                    }
                }
            ).pair()
            runOnUiThread {
                pairingInProgress = false
                when (result) {
                    is AtvPairing.Result.Success -> {
                        AtvPrefs.setPaired(this, tv.ip, true)
                        toast("Remote paired")
                        updatePairUi()
                    }
                    is AtvPairing.Result.Failure -> {
                        showError("Pair remote", result.message)
                        updatePairUi()
                    }
                }
            }
        }, "atv-pair").start()
    }

    private fun showPairCodeDialog(deliver: (String?) -> Unit) {
        val input = EditText(this).apply {
            hint = "6-character code"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            filters = arrayOf(
                InputFilter.LengthFilter(6),
                InputFilter { source, start, end, _, _, _ ->
                    source.subSequence(start, end).toString().uppercase()
                }
            )
            setPadding(48, 32, 48, 32)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Enter TV code")
            .setMessage("Type the 6-character hex code shown on the TV.")
            .setView(input)
            .setCancelable(false)
            .setPositiveButton("OK") { _, _ -> deliver(input.text?.toString()) }
            .setNegativeButton("Cancel") { _, _ -> deliver(null) }
            .create()
        dialog.setOnDismissListener {
            // If somehow dismissed without a button, treat as cancel once.
        }
        dialog.show()
    }

    private fun send(command: String) {
        if (!ConnectionManager.send(command)) toast("No TV found yet")
    }

    private fun showError(title: String, message: String) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun refreshStatus() {
        val selected = ConnectionManager.selected
        val base = when {
            !onWifi() -> "Connect to the same Wi-Fi as your TV."
            selected != null ->
                "Found ${tvs.size} TV(s). Selected: ${selected.name} (${selected.ip})"
            else -> "Searching for TVs…"
        }
        val connLabel = when {
            selected == null -> ""
            ConnectionManager.connected -> "Connected"
            ConnectionManager.connection != null -> "Reconnecting…"
            else -> ""
        }
        status.text = if (connLabel.isNotEmpty()) "$base · $connLabel" else base
    }

    private fun updateTrackpadButton() {
        openTrackpadBtn.isEnabled =
            ConnectionManager.selected != null && ConnectionManager.connected
    }

    // ---------- helpers ----------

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

    private fun onWifi(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    private fun label(text: String) = TextView(this).apply {
        this.text = text
        textSize = 18f
        setPadding(0, 32, 0, 12)
    }

    private fun button(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        setOnClickListener { onClick() }
    }

    /** App list row: tap opens on TV; long-press pins to the TV home Favorites row. */
    private fun appButton(label: String, packageName: String) = Button(this).apply {
        text = label
        isAllCaps = false
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        setOnClickListener { send("OPEN $packageName") }
        setOnLongClickListener {
            send("PIN $packageName")
            toast("Pin to TV home: $packageName")
            true
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    companion object {
        private const val TAG = "TvRemote"
    }
}
