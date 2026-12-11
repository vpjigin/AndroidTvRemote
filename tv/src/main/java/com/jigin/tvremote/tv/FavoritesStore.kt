package com.jigin.tvremote.tv

import android.content.Context
import android.content.SharedPreferences

/** Persists favorite package names in user-defined order. */
class FavoritesStore(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun list(): List<String> {
        val raw = prefs.getString(KEY_ORDER, "") ?: ""
        if (raw.isBlank()) return emptyList()
        return raw.split(SEP).map { it.trim() }.filter { it.isNotEmpty() }
    }

    fun isFavorite(packageName: String): Boolean = list().contains(packageName)

    fun pin(packageName: String): Boolean {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return false
        val current = list().toMutableList()
        if (current.contains(pkg)) return true
        current.add(pkg)
        save(current)
        return true
    }

    fun unpin(packageName: String): Boolean {
        val current = list().toMutableList()
        val removed = current.remove(packageName.trim())
        if (removed) save(current)
        return removed
    }

    fun move(packageName: String, left: Boolean): Boolean {
        val current = list().toMutableList()
        val i = current.indexOf(packageName)
        if (i < 0) return false
        val j = if (left) i - 1 else i + 1
        if (j !in current.indices) return false
        val tmp = current[i]
        current[i] = current[j]
        current[j] = tmp
        save(current)
        return true
    }

    fun registerListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    fun unregisterListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    private fun save(order: List<String>) {
        prefs.edit().putString(KEY_ORDER, order.joinToString(SEP)).apply()
    }

    companion object {
        private const val PREFS = "launcher_favorites"
        private const val KEY_ORDER = "order"
        private const val SEP = ","
    }
}
