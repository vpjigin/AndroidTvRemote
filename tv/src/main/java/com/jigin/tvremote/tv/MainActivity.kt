package com.jigin.tvremote.tv

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.net.Inet4Address

/** Simple status screen. Opening it once starts the background receiver. */
class MainActivity : Activity() {

    private lateinit var status: TextView
    private val refreshHandler = Handler(Looper.getMainLooper())
    private val refreshRunnable = object : Runnable {
        override fun run() {
            updateStatus()
            refreshHandler.postDelayed(this, 1500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        startForegroundService(Intent(this, ReceiverService::class.java))

        status = TextView(this).apply {
            textSize = 26f
            setTextColor(Color.WHITE)
            setLineSpacing(0f, 1.4f)
        }
        val launcherBtn = Button(this).apply {
            text = "Launcher settings"
            isAllCaps = false
            textSize = 18f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).also { it.topMargin = 32 }
            setOnClickListener {
                startActivity(Intent(this@MainActivity, LauncherSettingsActivity::class.java))
            }
        }
        val homeBtn = Button(this).apply {
            text = "Open home screen"
            isAllCaps = false
            textSize = 18f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).also { it.topMargin = 16 }
            setOnClickListener {
                startActivity(
                    Intent(this@MainActivity, LauncherActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                )
            }
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.parseColor("#0B0D12"))
            setPadding(96, 54, 96, 54)
            addView(status)
            addView(launcherBtn)
            addView(homeBtn)
        }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0B0D12"))
            addView(root)
        })
    }

    override fun onResume() {
        super.onResume()
        refreshRunnable.run()
    }

    override fun onPause() {
        refreshHandler.removeCallbacks(refreshRunnable)
        super.onPause()
    }

    private fun updateStatus() {
        val overlay = Settings.canDrawOverlays(this)
        val port = ReceiverService.boundPort
        val bindError = ReceiverService.bindError
        val commandsLine = when {
            port != null -> "Commands   : TCP $port"
            bindError != null -> "Commands   : bind failed — $bindError"
            else -> "Commands   : binding…"
        }
        status.text = buildString {
            appendLine("v${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE}) · built ${BuildConfig.BUILD_TIME}")
            appendLine()
            appendLine("TV Remote Receiver is running")
            appendLine()
            appendLine("TV address : ${localIp() ?: "not connected"}")
            appendLine("Beacon     : UDP ${Protocol.BEACON_PORT} (every 2s)")
            appendLine(commandsLine)
            appendLine()
            val mouseOn = CursorAccessibilityService.instance != null
            appendLine("Mouse (accessibility): ${if (mouseOn) "ON" else "OFF"}")
            if (!mouseOn) {
                appendLine("Enable: Settings > Accessibility > TV Remote Receiver")
                appendLine("adb shell settings put secure enabled_accessibility_services $packageName/.CursorAccessibilityService")
            }
            appendLine()
            if (overlay) {
                appendLine("Open-app permission: granted ✓")
            } else {
                appendLine("Open-app permission: NOT granted")
                appendLine("Run on your computer:")
                appendLine("adb shell appops set $packageName SYSTEM_ALERT_WINDOW allow")
            }
        }
    }

    /** Works for both Wi-Fi and Ethernet. */
    private fun localIp(): String? {
        val cm = getSystemService(ConnectivityManager::class.java)
        val props = cm.getLinkProperties(cm.activeNetwork) ?: return null
        return props.linkAddresses
            .map { it.address }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress
    }
}
