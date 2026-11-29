package com.example.lsposed

object ModuleBridge {
  const val PREFS_NAME = "shaketorch_prefs"
  const val SYSTEM_CONFIG_PATH = "/data/system/shaketorch_system_config.json"
  const val TMP_CONFIG_PATH = "/data/local/tmp/shaketorch_config.json"

  const val ACTION_UPDATE_CONFIG = "com.example.ACTION_UPDATE_CONFIG"
  const val ACTION_QUERY_STATUS = "com.example.ACTION_QUERY_STATUS"
  const val ACTION_STATUS_REPORT = "com.example.ACTION_STATUS_REPORT"
  const val ACTION_TOGGLE_TORCH = "com.example.ACTION_TOGGLE_TORCH"
  const val ACTION_AUTO_REVIVE = "com.example.ACTION_AUTO_REVIVE"
  const val ACTION_SMART_BAR_TRIGGER = "com.example.ACTION_SMART_BAR_TRIGGER"
  const val ACTION_TOGGLE_VOICE_MIX = "com.example.ACTION_TOGGLE_VOICE_MIX"
  const val ACTION_FOREGROUND_APP_CHANGED = "com.example.ACTION_FOREGROUND_APP_CHANGED"
  const val ACTION_LAUNCH_FLOATING_APP = "com.example.ACTION_LAUNCH_FLOATING_APP"
  const val ACTION_QUERY_APP_CONFIG = "com.example.ACTION_QUERY_APP_CONFIG"
  const val ACTION_APP_CONFIG_SYNC = "com.example.ACTION_APP_CONFIG_SYNC"

  const val EXTRA_FREEFORM_MAGIC = "shaketorch_freeform"

  const val AUDIO_PIPE_HOST = "127.0.0.1"
  const val AUDIO_PIPE_PORT = 49215
  const val MEDIA_TAP_PORT = 49216
  const val TELEMETRY_PORT = 49217
  const val ENGINE_SIGNATURE = "st_m3_nofg_v5"

  @JvmStatic
  fun isModuleActive(): Boolean = false

  @JvmStatic
  fun getHookStatus(): String = "Inactive (Enable ShakeTorch in LSPosed Manager)"
}
