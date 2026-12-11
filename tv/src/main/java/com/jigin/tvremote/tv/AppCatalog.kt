package com.jigin.tvremote.tv

import android.content.ComponentName
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.drawable.Drawable

data class LaunchableApp(
    val packageName: String,
    val label: String,
    val banner: Drawable?,
    val icon: Drawable,
)

/** Discovers leanback / launcher apps for the home screen. */
object AppCatalog {

    fun loadAll(pm: PackageManager, excludePackage: String): List<LaunchableApp> {
        val leanback = query(pm, Intent.CATEGORY_LEANBACK_LAUNCHER)
        val leanbackPkgs = leanback.map { it.activityInfo.packageName }.toHashSet()

        val phoneOnly = query(pm, Intent.CATEGORY_LAUNCHER)
            .filter { it.activityInfo.packageName !in leanbackPkgs }

        val byPackage = LinkedHashMap<String, LaunchableApp>()
        for (ri in leanback + phoneOnly) {
            val pkg = ri.activityInfo.packageName
            if (pkg == excludePackage) continue
            if (byPackage.containsKey(pkg)) continue
            byPackage[pkg] = toApp(pm, ri)
        }
        return byPackage.values.sortedBy { it.label.lowercase() }
    }

    fun loadFavorites(
        pm: PackageManager,
        excludePackage: String,
        favoriteOrder: List<String>,
    ): List<LaunchableApp> {
        val all = loadAll(pm, excludePackage).associateBy { it.packageName }
        return favoriteOrder.mapNotNull { all[it] }
    }

    private fun query(pm: PackageManager, category: String): List<ResolveInfo> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(category)
        return pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
    }

    private fun toApp(pm: PackageManager, ri: ResolveInfo): LaunchableApp {
        val ai: ApplicationInfo = ri.activityInfo.applicationInfo
        val label = ri.loadLabel(pm)?.toString()
            ?: ai.loadLabel(pm)?.toString()
            ?: ri.activityInfo.packageName
        val component = ComponentName(ri.activityInfo.packageName, ri.activityInfo.name)
        val banner = ri.activityInfo.loadBanner(pm)
            ?: ai.loadBanner(pm)
            ?: try {
                pm.getActivityBanner(component)
            } catch (_: Exception) {
                null
            }
        val icon = ri.loadIcon(pm) ?: ai.loadIcon(pm)
        return LaunchableApp(
            packageName = ri.activityInfo.packageName,
            label = label,
            banner = banner,
            icon = icon,
        )
    }
}
