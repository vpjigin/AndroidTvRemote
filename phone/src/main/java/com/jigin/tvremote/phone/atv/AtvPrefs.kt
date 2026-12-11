package com.jigin.tvremote.phone.atv

import android.content.Context
import android.util.Log

object AtvPrefs {
    private const val PREFS = "tvremote_prefs"
    private const val KEY_P12_MIGRATED = "atv_p12_client_migrated"
    private const val TAG = "AtvRemote"

    fun isPaired(context: Context, tvIp: String): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(key(tvIp), false)

    fun setPaired(context: Context, tvIp: String, paired: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(key(tvIp), paired)
            .apply()
    }

    /**
     * Once: clear every atv_paired_* flag (client cert changed) and run [onMigrate]
     * (e.g. delete old AndroidKeyStore alias).
     */
    fun migrateClientCertChanged(context: Context, onMigrate: () -> Unit) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_P12_MIGRATED, false)) return
        onMigrate()
        val editor = prefs.edit()
        for (entry in prefs.all.keys) {
            if (entry.startsWith("atv_paired_")) {
                editor.remove(entry)
                Log.i(TAG, "cleared pairing pref $entry")
            }
        }
        editor.putBoolean(KEY_P12_MIGRATED, true)
        editor.apply()
    }

    private fun key(tvIp: String) = "atv_paired_$tvIp"
}
