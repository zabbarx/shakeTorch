package com.example.battery

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings

class BatteryOptimizationManager(private val context: Context) {

  private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager

  fun isIgnoringBatteryOptimizations(): Boolean {
    return runCatching {
      powerManager.isIgnoringBatteryOptimizations(context.packageName)
    }.getOrDefault(false)
  }

  @SuppressLint("BatteryLife")
  fun buildExemptionIntent(): Intent {
    return Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
      data = Uri.parse("package:${context.packageName}")
    }
  }

  fun buildSettingsFallbackIntent(): Intent {
    return Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
  }
}
