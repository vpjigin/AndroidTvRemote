package com.jigin.tvremote.tv

import android.app.Activity
import android.app.AlertDialog
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** Lets the user make this app the default Android TV home launcher. */
class LauncherSettingsActivity : Activity() {

    private lateinit var statusView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val density = resources.displayMetrics.density
        val pad = (40 * density).toInt()

        val title = TextView(this).apply {
            text = "Launcher settings"
            textSize = 28f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
        }
        statusView = TextView(this).apply {
            textSize = 18f
            setTextColor(Color.parseColor("#B0B8C4"))
            setPadding(0, (24 * density).toInt(), 0, (24 * density).toInt())
            setLineSpacing(0f, 1.3f)
        }
        val setDefaultBtn = Button(this).apply {
            text = "Set as default"
            isAllCaps = false
            textSize = 18f
            setOnClickListener { requestDefaultLauncher() }
        }
        val openHomeBtn = Button(this).apply {
            text = "Open home screen"
            isAllCaps = false
            setOnClickListener {
                startActivity(
                    Intent(this@LauncherSettingsActivity, LauncherActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                )
            }
        }
        val backBtn = Button(this).apply {
            text = "Back"
            isAllCaps = false
            setOnClickListener { finish() }
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(Color.parseColor("#0B0D12"))
            gravity = Gravity.CENTER_HORIZONTAL
            addView(title)
            addView(statusView)
            addView(setDefaultBtn, matchParent())
            addView(openHomeBtn, matchParent())
            addView(backBtn, matchParent())
        }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0B0D12"))
            addView(root)
        })
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_ROLE_HOME) {
            refreshStatus()
            if (isOurAppDefault()) {
                Toast.makeText(this, "This app is now the default home", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun refreshStatus() {
        val home = resolveDefaultHome()
        val ours = isOurAppDefault()
        statusView.text = buildString {
            appendLine(
                if (ours) "This app is default"
                else "Not default"
            )
            appendLine()
            if (home != null) {
                appendLine("Current default home:")
                appendLine(home)
            } else {
                appendLine("Could not resolve a default home activity.")
            }
        }
    }

    private fun resolveDefaultHome(): String? {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val ri = packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            ?: return null
        return "${ri.activityInfo.packageName}/${ri.activityInfo.name}"
    }

    private fun isOurAppDefault(): Boolean {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val ri = packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            ?: return false
        return ri.activityInfo.packageName == packageName
    }

    private fun requestDefaultLauncher() {
        // a) Android 10+: RoleManager ROLE_HOME
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val rm = getSystemService(RoleManager::class.java)
            if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_HOME)) {
                try {
                    @Suppress("DEPRECATION")
                    startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_HOME), REQ_ROLE_HOME)
                    return
                } catch (e: Exception) {
                    // fall through
                }
            }
        }

        // b) ACTION_HOME_SETTINGS
        val homeSettings = Intent(Settings.ACTION_HOME_SETTINGS)
        if (homeSettings.resolveActivity(packageManager) != null) {
            startActivity(homeSettings)
            return
        }

        // c) ACTION_MANAGE_DEFAULT_APPS_SETTINGS
        val defaults = Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
        if (defaults.resolveActivity(packageManager) != null) {
            startActivity(defaults)
            return
        }

        // d) Explain + show adb commands from README_LAUNCHER.md
        showAdbFallbackDialog()
    }

    private fun showAdbFallbackDialog() {
        val message = """
            This TV doesn't expose a launcher chooser.

            Set this app as default with adb:

            adb shell cmd package set-home-activity $packageName/.LauncherActivity

            Or (older devices):

            adb shell pm set-home-activity $packageName/.LauncherActivity

            Restore the stock launcher (device-specific), for example:

            adb shell cmd package set-home-activity com.google.android.tvlauncher/.MainActivity

            See README_LAUNCHER.md for more.
        """.trimIndent()

        AlertDialog.Builder(this)
            .setTitle("Set default launcher")
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun matchParent() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    ).also {
        it.topMargin = (12 * resources.displayMetrics.density).toInt()
    }

    companion object {
        private const val REQ_ROLE_HOME = 1001
    }
}
