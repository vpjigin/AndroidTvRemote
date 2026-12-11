package com.jigin.tvremote.tv

import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Android TV home launcher. Existing [MainActivity] (receiver status) is unchanged.
 */
class LauncherActivity : Activity() {

    private lateinit var favoritesStore: FavoritesStore
    private lateinit var clockView: TextView
    private lateinit var dateView: TextView
    private lateinit var wifiView: TextView
    private lateinit var favoritesEmpty: TextView
    private lateinit var favoritesRow: RecyclerView
    private lateinit var allAppsRow: RecyclerView
    private lateinit var favoritesAdapter: AppCardAdapter
    private lateinit var allAppsAdapter: AppCardAdapter

    private val mainHandler = Handler(Looper.getMainLooper())
    private var packageReceiver: BroadcastReceiver? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var pendingFocusPackage: String? = null
    private var initialFocusDone = false

    private val clockRunnable = object : Runnable {
        override fun run() {
            updateClock()
            val now = System.currentTimeMillis()
            val delay = 60_000L - (now % 60_000L)
            mainHandler.postDelayed(this, delay)
        }
    }

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        mainHandler.post { refreshApps(keepFocusPackage = focusedPackage()) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        favoritesStore = FavoritesStore(this)
        startForegroundService(Intent(this, ReceiverService::class.java))

        val density = resources.displayMetrics.density
        val pad = (32 * density).toInt()

        favoritesAdapter = AppCardAdapter(::openApp, ::showAppMenu)
        allAppsAdapter = AppCardAdapter(::openApp, ::showAppMenu)

        clockView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 36f
            typeface = Typeface.DEFAULT_BOLD
        }
        dateView = TextView(this).apply {
            setTextColor(Color.parseColor("#B0B8C4"))
            textSize = 16f
            setPadding((16 * density).toInt(), 0, 0, 0)
        }
        wifiView = TextView(this).apply {
            setTextColor(Color.parseColor("#B0B8C4"))
            textSize = 15f
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val settingsBtn = ImageButton(this).apply {
            setImageResource(android.R.drawable.ic_menu_manage)
            setBackgroundColor(Color.TRANSPARENT)
            contentDescription = "Settings"
            isFocusable = true
            setPadding(
                (12 * density).toInt(),
                (12 * density).toInt(),
                (12 * density).toInt(),
                (12 * density).toInt(),
            )
            setOnClickListener { showSettingsMenu() }
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, (24 * density).toInt(), pad, (16 * density).toInt())
            addView(clockView)
            addView(dateView)
            addView(wifiView)
            addView(settingsBtn)
        }

        favoritesEmpty = TextView(this).apply {
            text = "Long-press an app and choose Pin to add favorites"
            setTextColor(Color.parseColor("#7A8494"))
            textSize = 14f
            setPadding(pad, 0, pad, (8 * density).toInt())
            visibility = View.GONE
        }

        favoritesRow = horizontalRow(favoritesAdapter, density)
        allAppsRow = horizontalRow(allAppsAdapter, density)

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(topBar)
            addView(sectionTitle("Favorites", density, pad))
            addView(favoritesEmpty)
            addView(wrapRow(favoritesRow, density, pad))
            addView(sectionTitle("All apps", density, pad))
            addView(wrapRow(allAppsRow, density, pad))
        }

        setContentView(
            ScrollView(this).apply {
                setBackgroundColor(Color.parseColor("#0B0D12"))
                isFocusable = false
                addView(content)
            }
        )
    }

    override fun onResume() {
        super.onResume()
        favoritesStore.registerListener(prefsListener)
        registerPackageReceiver()
        registerWifiCallback()
        clockRunnable.run()
        updateWifi()
        refreshApps(keepFocusPackage = if (initialFocusDone) focusedPackage() else null)
    }

    override fun onPause() {
        mainHandler.removeCallbacks(clockRunnable)
        favoritesStore.unregisterListener(prefsListener)
        unregisterPackageReceiver()
        unregisterWifiCallback()
        super.onPause()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // Home screen: Back does nothing.
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) return true
        return super.onKeyUp(keyCode, event)
    }

    private fun refreshApps(keepFocusPackage: String?) {
        pendingFocusPackage = keepFocusPackage
        val all = AppCatalog.loadAll(packageManager, packageName)
        val favorites = AppCatalog.loadFavorites(packageManager, packageName, favoritesStore.list())

        favoritesAdapter.submit(favorites)
        allAppsAdapter.submit(all)
        favoritesEmpty.visibility = if (favorites.isEmpty()) View.VISIBLE else View.GONE
        favoritesRow.visibility = if (favorites.isEmpty()) View.GONE else View.VISIBLE

        favoritesRow.post { restoreFocus(favorites.isNotEmpty(), all.isNotEmpty()) }
    }

    private fun restoreFocus(hasFavorites: Boolean, hasAll: Boolean) {
        val want = pendingFocusPackage
        pendingFocusPackage = null
        if (want != null && focusPackage(want)) {
            initialFocusDone = true
            return
        }
        if (!initialFocusDone) {
            when {
                hasFavorites -> favoritesRow.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                hasAll -> allAppsRow.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
            }
            initialFocusDone = true
        }
    }

    private fun focusPackage(pkg: String): Boolean {
        val favIdx = favoritesAdapter.indexOfPackage(pkg)
        if (favIdx >= 0) {
            favoritesRow.scrollToPosition(favIdx)
            favoritesRow.post {
                favoritesRow.findViewHolderForAdapterPosition(favIdx)?.itemView?.requestFocus()
            }
            return true
        }
        val allIdx = allAppsAdapter.indexOfPackage(pkg)
        if (allIdx >= 0) {
            allAppsRow.scrollToPosition(allIdx)
            allAppsRow.post {
                allAppsRow.findViewHolderForAdapterPosition(allIdx)?.itemView?.requestFocus()
            }
            return true
        }
        return false
    }

    private fun focusedPackage(): String? = currentFocus?.tag as? String

    private fun openApp(app: LaunchableApp) {
        val intent = packageManager.getLeanbackLaunchIntentForPackage(app.packageName)
            ?: packageManager.getLaunchIntentForPackage(app.packageName)
        if (intent == null) {
            Toast.makeText(this, "Cannot open ${app.label}", Toast.LENGTH_SHORT).show()
            return
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "Failed: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showAppMenu(app: LaunchableApp) {
        val pinned = favoritesStore.isFavorite(app.packageName)
        val options = mutableListOf<String>()
        options += if (pinned) "Unpin favorite" else "Pin favorite"
        if (pinned) {
            options += "Move left"
            options += "Move right"
        }
        options += "App info"

        AlertDialog.Builder(this)
            .setTitle(app.label)
            .setItems(options.toTypedArray()) { _, which ->
                when (options[which]) {
                    "Pin favorite" -> {
                        favoritesStore.pin(app.packageName)
                        refreshApps(keepFocusPackage = app.packageName)
                    }
                    "Unpin favorite" -> {
                        favoritesStore.unpin(app.packageName)
                        refreshApps(keepFocusPackage = app.packageName)
                    }
                    "Move left" -> {
                        favoritesStore.move(app.packageName, left = true)
                        refreshApps(keepFocusPackage = app.packageName)
                    }
                    "Move right" -> {
                        favoritesStore.move(app.packageName, left = false)
                        refreshApps(keepFocusPackage = app.packageName)
                    }
                    "App info" -> {
                        startActivity(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                data = android.net.Uri.fromParts("package", app.packageName, null)
                            }
                        )
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showSettingsMenu() {
        AlertDialog.Builder(this)
            .setTitle("Settings")
            .setItems(arrayOf("System settings", "Launcher settings")) { _, which ->
                when (which) {
                    0 -> startActivity(Intent(Settings.ACTION_SETTINGS))
                    1 -> startActivity(Intent(this, LauncherSettingsActivity::class.java))
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun updateClock() {
        val now = Date()
        clockView.text = SimpleDateFormat("HH:mm", Locale.getDefault()).format(now)
        dateView.text = SimpleDateFormat("EEE, MMM d", Locale.getDefault()).format(now)
    }

    private fun updateWifi() {
        val wifi = applicationContext.getSystemService(WifiManager::class.java)
        val info = try {
            @Suppress("DEPRECATION")
            wifi.connectionInfo
        } catch (_: Exception) {
            null
        }
        val ssid = info?.ssid?.trim('"')
        val cm = getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val hasWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val hasEth = caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
        wifiView.text = when {
            hasWifi && !ssid.isNullOrBlank() && ssid != "<unknown ssid>" -> "Wi-Fi: $ssid"
            hasWifi -> "Wi-Fi: connected"
            hasEth -> "Ethernet"
            else -> "Network: offline"
        }
    }

    private fun registerPackageReceiver() {
        if (packageReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                refreshApps(keepFocusPackage = focusedPackage())
            }
        }
        packageReceiver = receiver
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(receiver, filter)
        }
    }

    private fun unregisterPackageReceiver() {
        packageReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (_: Exception) {
            }
        }
        packageReceiver = null
    }

    private fun registerWifiCallback() {
        if (networkCallback != null) return
        val cm = getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                mainHandler.post { updateWifi() }
            }

            override fun onLost(network: Network) {
                mainHandler.post { updateWifi() }
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                mainHandler.post { updateWifi() }
            }
        }
        networkCallback = cb
        cm.registerNetworkCallback(
            NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build(),
            cb,
        )
    }

    private fun unregisterWifiCallback() {
        val cb = networkCallback ?: return
        try {
            getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
        networkCallback = null
    }

    private fun sectionTitle(text: String, density: Float, pad: Int) = TextView(this).apply {
        this.text = text
        setTextColor(Color.WHITE)
        textSize = 20f
        typeface = Typeface.DEFAULT_BOLD
        setPadding(pad, (20 * density).toInt(), pad, (10 * density).toInt())
    }

    private fun horizontalRow(adapter: AppCardAdapter, density: Float): RecyclerView {
        return RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@LauncherActivity, RecyclerView.HORIZONTAL, false)
            this.adapter = adapter
            clipToPadding = false
            isNestedScrollingEnabled = false
            setHasFixedSize(true)
            setPadding(
                (8 * density).toInt(),
                (12 * density).toInt(),
                (8 * density).toInt(),
                (20 * density).toInt(),
            )
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
    }

    private fun wrapRow(row: RecyclerView, density: Float, pad: Int): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad - (8 * density).toInt(), 0, pad - (8 * density).toInt(), 0)
            addView(
                row,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
    }
}
