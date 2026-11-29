package com.example.apps

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class InstalledAppInfo(
  val packageName: String,
  val label: String,
  val isSystemApp: Boolean,
)

class InstalledAppsRepository(context: Context) {

  private val pm: PackageManager = context.packageManager
  private val ownPackage: String = context.packageName

  @Volatile
  private var cachedApps: List<InstalledAppInfo>? = null

  private val iconCache = LruCache<String, Drawable>(180)

  suspend fun getLaunchableApps(forceRefresh: Boolean = false): List<InstalledAppInfo> =
    withContext(Dispatchers.IO) {
      cachedApps?.takeIf { !forceRefresh }?.let { return@withContext it }

      val launcherIntent = Intent(Intent.ACTION_MAIN).apply {
        addCategory(Intent.CATEGORY_LAUNCHER)
      }
      val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        pm.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0L))
      } else {
        @Suppress("DEPRECATION")
        pm.queryIntentActivities(launcherIntent, 0)
      }

      val seen = HashSet<String>(resolved.size)
      val list = ArrayList<InstalledAppInfo>(resolved.size)
      for (info in resolved) {
        val pkg = info.activityInfo?.packageName ?: continue
        if (pkg == ownPackage || !seen.add(pkg)) continue
        val appInfo = info.activityInfo.applicationInfo
        val isSys = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
        val label = runCatching { info.loadLabel(pm).toString() }.getOrDefault(pkg)
        list.add(
          InstalledAppInfo(
            packageName = pkg,
            label = label,
            isSystemApp = isSys,
          ),
        )
      }

      list.sortWith(compareBy<InstalledAppInfo> { it.isSystemApp }.thenBy { it.label.lowercase() })
      cachedApps = list
      list
    }

  fun getCachedIcon(packageName: String): Drawable? = iconCache.get(packageName)

  suspend fun loadAppIconAsync(packageName: String): Drawable? {
    iconCache.get(packageName)?.let { return it }
    return withContext(Dispatchers.IO) {
      iconCache.get(packageName)?.let { return@withContext it }
      val icon = runCatching { pm.getApplicationIcon(packageName) }.getOrNull()
      if (icon != null) {
        iconCache.put(packageName, icon)
      }
      icon
    }
  }

  fun loadAppIcon(packageName: String): Drawable? {
    iconCache.get(packageName)?.let { return it }
    val icon = runCatching { pm.getApplicationIcon(packageName) }.getOrNull()
    if (icon != null) {
      iconCache.put(packageName, icon)
    }
    return icon
  }
}
