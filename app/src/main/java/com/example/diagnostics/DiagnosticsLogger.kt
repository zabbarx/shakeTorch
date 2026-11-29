package com.example.diagnostics

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import com.example.lsposed.ModuleBridge
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class DiagnosticsLogger(context: Context) {

  private val prefs: SharedPreferences = openPrefs(context)

  @SuppressLint("WorldReadableFiles")
  @Suppress("DEPRECATION")
  private fun openPrefs(ctx: Context): SharedPreferences {
    return runCatching {
      ctx.getSharedPreferences(ModuleBridge.PREFS_NAME, Context.MODE_WORLD_READABLE)
    }.getOrElse {
      ctx.getSharedPreferences(ModuleBridge.PREFS_NAME, Context.MODE_PRIVATE)
    }
  }

  fun recordAutoRevive(revivedAtMs: Long) {
    val count = prefs.getInt(KEY_LOCAL_REVIVE_COUNT, 0) + 1
    prefs.edit().putInt(KEY_LOCAL_REVIVE_COUNT, count).apply()
    appendEvent("Auto-revived by system_server (#$count) at ${formatTime(revivedAtMs)}")
  }

  fun getLocalReviveCount(): Int = prefs.getInt(KEY_LOCAL_REVIVE_COUNT, 0)

  fun appendEvent(message: String) {
    val entry = "[${formatTime(System.currentTimeMillis())}] $message"
    val existing = loadLogs().toMutableList()
    existing.add(0, entry)
    prefs.edit().putString(KEY_LOGS, existing.take(40).joinToString("\n")).apply()
  }

  fun loadLogs(): List<String> {
    val raw = prefs.getString(KEY_LOGS, "").orEmpty()
    if (raw.isBlank()) return emptyList()
    return raw.lines().filter { it.isNotBlank() }
  }

  fun clearLogs() {
    prefs.edit().remove(KEY_LOGS).apply()
  }

  private fun formatTime(ms: Long): String {
    return SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(ms))
  }

  companion object {
    private const val KEY_LOGS = "system_logs"
    private const val KEY_LOCAL_REVIVE_COUNT = "local_revive_count"
  }
}
