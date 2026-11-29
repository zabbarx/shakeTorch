package com.example.preferences

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import com.example.lsposed.ModuleBridge

class ShakePreferencesStore(private val context: Context) {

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

  fun loadConfig(): ShakeConfig {
    val raw = prefs.getString(KEY_CONFIG_JSON, null)
    return if (raw.isNullOrBlank()) ShakeConfig() else ShakeConfig.fromJsonString(raw)
  }

  fun saveConfig(config: ShakeConfig) {
    prefs.edit().putString(KEY_CONFIG_JSON, config.toJsonString()).apply()
    pushConfigToSystemServer(config)
  }

  fun pushConfigToSystemServer(config: ShakeConfig = loadConfig()) {
    val intent = Intent(ModuleBridge.ACTION_UPDATE_CONFIG).apply {
      addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
    }
    config.putIntoIntent(intent)
    context.sendBroadcast(intent)
  }

  fun querySystemEngineStatus() {
    val intent = Intent(ModuleBridge.ACTION_QUERY_STATUS).apply {
      addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
    }
    context.sendBroadcast(intent)
  }

  fun requestSystemTorchToggle(pattern: TorchPattern? = null) {
    val intent = Intent(ModuleBridge.ACTION_TOGGLE_TORCH).apply {
      addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
      if (pattern != null) putExtra("torchPattern", pattern.name)
    }
    context.sendBroadcast(intent)
  }

  companion object {
    private const val KEY_CONFIG_JSON = "config_json"
  }
}
