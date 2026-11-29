package com.example.background

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
import com.example.diagnostics.DiagnosticsLogger
import com.example.lsposed.ModuleBridge
import com.example.preferences.ShakePreferencesStore
import com.example.smartbar.SmartBarOverlayService
import com.example.voice.VoiceEngineBus
import com.example.voice.VoiceMixerService

class BootAndReviveReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    val action = intent.action ?: return
    val appContext = context.applicationContext
    val prefsStore = ShakePreferencesStore(appContext)
    val logger = DiagnosticsLogger(appContext)

    when (action) {
      Intent.ACTION_BOOT_COMPLETED,
      Intent.ACTION_LOCKED_BOOT_COMPLETED,
      Intent.ACTION_MY_PACKAGE_REPLACED -> {
        val cfg = prefsStore.loadConfig()
        prefsStore.pushConfigToSystemServer(cfg)
        logger.appendEvent("Boot/Update sync pushed to system_server")
        if (cfg.smartBarEnabled && cfg.smartBarEdgeHandleEnabled && Settings.canDrawOverlays(appContext)) {
          startOverlayAction(appContext, SmartBarOverlayService.ACTION_SYNC_OVERLAYS)
        }
        if (cfg.voiceEngineEnabled) {
          runCatching {
            appContext.startService(
              Intent(appContext, VoiceMixerService::class.java).setAction(VoiceMixerService.ACTION_START),
            )
          }
        }
      }
      ModuleBridge.ACTION_AUTO_REVIVE -> {
        val revivedAt = intent.getLongExtra("revivedAtMs", System.currentTimeMillis())
        logger.recordAutoRevive(revivedAt)
        val cfg = prefsStore.loadConfig()
        prefsStore.pushConfigToSystemServer(cfg)
        if (cfg.voiceEngineEnabled) {
          runCatching {
            appContext.startService(
              Intent(appContext, VoiceMixerService::class.java).setAction(VoiceMixerService.ACTION_START),
            )
          }
        }
      }
      ModuleBridge.ACTION_SMART_BAR_TRIGGER -> {
        if (Settings.canDrawOverlays(appContext)) {
          startOverlayAction(appContext, SmartBarOverlayService.ACTION_SHOW_DRAWER)
        } else {
          logger.appendEvent("Smart Bar 4-finger trigger ignored: Overlay permission needed")
        }
      }
      ModuleBridge.ACTION_TOGGLE_VOICE_MIX -> {
        val currentCfg = prefsStore.loadConfig()
        val nextEnabled = !currentCfg.voiceEngineEnabled
        prefsStore.saveConfig(currentCfg.copy(voiceEngineEnabled = nextEnabled))
        val svcIntent = Intent(appContext, VoiceMixerService::class.java).apply {
          this.action = if (nextEnabled) {
            VoiceMixerService.ACTION_START
          } else {
            VoiceMixerService.ACTION_STOP
          }
        }
        runCatching { appContext.startService(svcIntent) }
      }
      ModuleBridge.ACTION_FOREGROUND_APP_CHANGED -> {
        val pkg = intent.getStringExtra("packageName").orEmpty()
        val cfg = prefsStore.loadConfig()
        val matched = pkg.isNotBlank() && cfg.selectedAppPackages.contains(pkg)
        VoiceEngineBus.update {
          it.copy(currentForegroundPackage = pkg, isSelectedAppActive = matched)
        }
        if (VoiceEngineBus.state.value.isRunning) {
          val voiceIntent = Intent(appContext, VoiceMixerService::class.java).apply {
            this.action = VoiceMixerService.ACTION_UPDATE_FOREGROUND_APP
            putExtra(VoiceMixerService.EXTRA_PACKAGE_NAME, pkg)
          }
          runCatching { appContext.startService(voiceIntent) }
        }
        if (Settings.canDrawOverlays(appContext)) {
          val pillIntent = Intent(appContext, SmartBarOverlayService::class.java).apply {
            this.action = SmartBarOverlayService.ACTION_SHOW_VOICE_PILL
            putExtra(SmartBarOverlayService.EXTRA_PACKAGE, pkg)
          }
          runCatching { appContext.startService(pillIntent) }
        }
      }
    }
  }

  private fun startOverlayAction(context: Context, action: String) {
    val svcIntent = Intent(context, SmartBarOverlayService::class.java).setAction(action)
    runCatching { context.startService(svcIntent) }
  }
}
