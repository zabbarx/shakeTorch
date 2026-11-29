package com.example.ui

import android.annotation.SuppressLint
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.apps.InstalledAppInfo
import com.example.apps.InstalledAppsRepository
import com.example.battery.BatteryOptimizationManager
import com.example.diagnostics.DiagnosticsLogger
import com.example.diagnostics.SystemStatusSnapshot
import com.example.flashlight.FlashlightController
import com.example.lsposed.ModuleBridge
import com.example.preferences.ShakeAction
import com.example.preferences.ShakeConfig
import com.example.preferences.ShakeDirection
import com.example.preferences.ShakePreferencesStore
import com.example.preferences.TorchPattern
import com.example.preferences.VoicePreset
import com.example.root.RootManager
import com.example.root.RootStatus
import com.example.sensors.LiveSensorTelemetry
import com.example.sensors.LiveShakeMonitor
import com.example.smartbar.SmartBarOverlayService
import com.example.voice.VoiceEngineBus
import com.example.voice.VoiceEngineState
import com.example.voice.VoiceMixerService
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class ShakeTorchViewModel(application: Application) : AndroidViewModel(application) {

  private val appContext = application.applicationContext
  private val prefsStore = ShakePreferencesStore(appContext)
  private val flashlight = FlashlightController(appContext)
  private val batteryManager = BatteryOptimizationManager(appContext)
  private val logger = DiagnosticsLogger(appContext)
  private val rootManager = RootManager()
  private val liveMonitor = LiveShakeMonitor(appContext)
  private val appsRepo = InstalledAppsRepository(appContext)

  val telemetryFlow: StateFlow<LiveSensorTelemetry> = liveMonitor.telemetry
  val voiceStateFlow: StateFlow<VoiceEngineState> = VoiceEngineBus.state

  private val _installedApps = MutableStateFlow<List<InstalledAppInfo>>(emptyList())
  val installedApps: StateFlow<List<InstalledAppInfo>> = _installedApps.asStateFlow()

  private val _isLoadingApps = MutableStateFlow(true)
  val isLoadingApps: StateFlow<Boolean> = _isLoadingApps.asStateFlow()

  private var isResumed = false
  private var isTelemetryTabActive = false
  private var lastRootCheckElapsedMs = 0L
  private var pendingRootSyncJob: Job? = null
  private var pendingEngineCheckJob: Job? = null
  private var localPatternJob: Job? = null
  private var localLogicalTorch = false

  private val _uiState = MutableStateFlow(
    SystemStatusSnapshot(
      config = prefsStore.loadConfig(),
      isModuleActive = ModuleBridge.isModuleActive(),
      hookStatusText = ModuleBridge.getHookStatus(),
      hasFlashHardware = flashlight.hasFlashHardware(),
      isBatteryUnrestricted = batteryManager.isIgnoringBatteryOptimizations(),
      autoReviveCount = logger.getLocalReviveCount(),
      logs = logger.loadLogs(),
    ),
  )
  val uiState: StateFlow<SystemStatusSnapshot> = _uiState.asStateFlow()

  private val torchCallback = object : CameraManager.TorchCallback() {
    override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
      if (_uiState.value.config.torchPattern == TorchPattern.STEADY && _uiState.value.isTorchOn != enabled) {
        localLogicalTorch = enabled
        _uiState.update { it.copy(isTorchOn = enabled) }
      }
    }
  }

  private val statusReceiver = object : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
      when (intent.action) {
        ModuleBridge.ACTION_STATUS_REPORT -> {
          val engineActive = intent.getBooleanExtra("engineActive", false)
          val sigMatched = intent.getStringExtra("engineSignature") == ModuleBridge.ENGINE_SIGNATURE
          val torchOn = intent.getBooleanExtra("isTorchOn", _uiState.value.isTorchOn)
          val triggerCount = intent.getIntExtra("triggerCount", _uiState.value.triggerCount)
          val lastTrigger = intent.getLongExtra("lastTriggerTimeMs", _uiState.value.lastTriggerTimeMs)
          val wakeLockHeld = intent.getBooleanExtra("wakeLockHeld", false)
          val reviveCount = intent.getIntExtra("autoReviveCount", _uiState.value.autoReviveCount)
          pendingEngineCheckJob?.cancel()
          _uiState.update {
            it.copy(
              isEngineCheckPending = false,
              isSystemEngineResponding = engineActive,
              engineSignatureMatched = sigMatched,
              isTorchOn = torchOn,
              triggerCount = triggerCount,
              lastTriggerTimeMs = lastTrigger,
              wakeLockHeld = wakeLockHeld,
              autoReviveCount = maxOf(reviveCount, logger.getLocalReviveCount()),
            )
          }
        }
        ModuleBridge.ACTION_AUTO_REVIVE -> {
          _uiState.update {
            it.copy(
              autoReviveCount = logger.getLocalReviveCount(),
              logs = logger.loadLogs(),
            )
          }
        }
      }
    }
  }

  init {
    registerReceivers()
    refreshSystemStatus(forceRootCheck = true)
    loadInstalledApps()
    if (_uiState.value.config.voiceEngineEnabled) {
      val svcIntent = Intent(appContext, VoiceMixerService::class.java).apply {
        action = VoiceMixerService.ACTION_START
      }
      runCatching { appContext.startService(svcIntent) }
    }
  }

  @SuppressLint("UnspecifiedRegisterReceiverFlag")
  private fun registerReceivers() {
    flashlight.registerTorchCallback(torchCallback)
    val filter = IntentFilter().apply {
      addAction(ModuleBridge.ACTION_STATUS_REPORT)
      addAction(ModuleBridge.ACTION_AUTO_REVIVE)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      appContext.registerReceiver(statusReceiver, filter, Context.RECEIVER_EXPORTED)
    } else {
      appContext.registerReceiver(statusReceiver, filter)
    }
  }

  fun onAppResumed() {
    isResumed = true
    liveMonitor.setActive(isTelemetryTabActive)
    refreshSystemStatus(forceRootCheck = false)
  }

  fun onAppPaused() {
    isResumed = false
    liveMonitor.setActive(false)
  }

  fun setLiveTelemetryTabActive(active: Boolean) {
    isTelemetryTabActive = active
    liveMonitor.setActive(isResumed && active)
  }

  fun resetPeakG() {
    liveMonitor.resetPeak()
  }

  fun loadInstalledApps(forceRefresh: Boolean = false) {
    viewModelScope.launch {
      _isLoadingApps.value = true
      try {
        _installedApps.value = appsRepo.getLaunchableApps(forceRefresh)
      } finally {
        _isLoadingApps.value = false
      }
    }
  }

  fun getCachedAppIcon(packageName: String) = appsRepo.getCachedIcon(packageName)

  suspend fun loadAppIconAsync(packageName: String) = appsRepo.loadAppIconAsync(packageName)

  fun getAppIcon(packageName: String) = appsRepo.loadAppIcon(packageName)

  fun hasOverlayPermission(): Boolean = Settings.canDrawOverlays(appContext)

  fun openSmartBarDrawer() {
    if (!hasOverlayPermission()) {
      _uiState.update { it.copy(statusBannerMessage = "Grant Display Over Other Apps permission first.") }
      return
    }
    val intent = Intent(appContext, SmartBarOverlayService::class.java).apply {
      action = SmartBarOverlayService.ACTION_SHOW_DRAWER
    }
    runCatching { appContext.startService(intent) }
  }

  fun syncSmartBarOverlays() {
    if (!hasOverlayPermission()) return
    val cfg = _uiState.value.config
    val intent = Intent(appContext, SmartBarOverlayService::class.java).apply {
      action = if (cfg.smartBarEnabled && (cfg.smartBarEdgeHandleEnabled || cfg.showFloatingVoicePill)) {
        SmartBarOverlayService.ACTION_SYNC_OVERLAYS
      } else {
        SmartBarOverlayService.ACTION_STOP_ALL
      }
    }
    runCatching { appContext.startService(intent) }
  }

  fun startVoiceMixerService() {
    updateConfig { it.copy(voiceEngineEnabled = true) }
    val intent = Intent(appContext, VoiceMixerService::class.java).apply {
      action = VoiceMixerService.ACTION_START
    }
    runCatching { appContext.startService(intent) }
  }

  fun stopVoiceMixerService() {
    updateConfig { it.copy(voiceEngineEnabled = false) }
    val intent = Intent(appContext, VoiceMixerService::class.java).apply {
      action = VoiceMixerService.ACTION_STOP
    }
    runCatching { appContext.startService(intent) }
  }

  fun toggleVoicePreviewRecordPlay() {
    val intent = Intent(appContext, VoiceMixerService::class.java).apply {
      action = VoiceMixerService.ACTION_PREVIEW_RECORD_PLAY
    }
    runCatching { appContext.startService(intent) }
  }

  fun stopVoicePreview() {
    val intent = Intent(appContext, VoiceMixerService::class.java).apply {
      action = VoiceMixerService.ACTION_PREVIEW_STOP
    }
    runCatching { appContext.startService(intent) }
  }

  fun toggleSelectedApp(packageName: String) {
    updateConfig { cfg ->
      val current = cfg.selectedAppPackages.toMutableList()
      if (current.contains(packageName)) {
        current.remove(packageName)
      } else {
        current.add(packageName)
      }
      cfg.copy(selectedAppPackages = current)
    }
  }

  fun resetCalibrationDefaults() {
    updateConfig { cfg ->
      cfg.copy(
        enabled = true,
        thresholdG = 2.35f,
        requiredShakes = 2,
        shakeDurationMs = 0L,
        direction = ShakeDirection.ANY,
        cooldownMs = 700L,
        screenOffEnabled = true,
        zeroLagWakeLock = true,
        pocketGuard = false,
        vibrateEnabled = true,
        autoOffMinutes = 0,
        torchPattern = TorchPattern.STEADY,
        strobeHz = 6,
        shakeAction = ShakeAction.TOGGLE_TORCH,
      )
    }
    logger.appendEvent("Shake calibration reset to default settings")
    _uiState.update {
      it.copy(
        logs = logger.loadLogs(),
        statusBannerMessage = "Calibration reset to defaults.",
      )
    }
  }

  fun resetVoiceDefaults() {
    updateConfig { cfg ->
      cfg.copy(
        voiceEngineEnabled = false,
        voicePreset = VoicePreset.NORMAL,
        pitchFactor = 1.0f,
        micGain = 1.0f,
        mediaMixVolume = 1.0f,
        echoAmount = 0.0f,
        mixBackgroundAudio = true,
        monitorAudioLocally = false,
        onlyInSelectedApps = true,
        showFloatingVoicePill = true,
        selectedAppPackages = emptyList(),
      )
    }
    stopVoiceMixerService()
    logger.appendEvent("Voice Changer & Mixer reset to default settings")
    _uiState.update {
      it.copy(
        logs = logger.loadLogs(),
        statusBannerMessage = "Voice settings reset to defaults.",
      )
    }
  }

  fun resetAllDefaults() {
    val defaults = ShakeConfig()
    prefsStore.saveConfig(defaults)
    stopVoiceMixerService()
    logger.appendEvent("All settings restored to factory defaults")
    _uiState.update {
      it.copy(
        config = defaults,
        logs = logger.loadLogs(),
        statusBannerMessage = "All settings reset to defaults.",
      )
    }
    syncSmartBarOverlays()
    if (_uiState.value.rootStatus == RootStatus.GRANTED) {
      viewModelScope.launch { rootManager.syncConfigFile(defaults.toJsonString()) }
    }
  }

  fun buildBatteryExemptionIntent(): Intent = batteryManager.buildExemptionIntent()

  fun buildBatteryFallbackIntent(): Intent = batteryManager.buildSettingsFallbackIntent()

  fun refreshSystemStatus(forceRootCheck: Boolean = true) {
    val active = ModuleBridge.isModuleActive()
    val hookText = ModuleBridge.getHookStatus()
    val batteryOk = batteryManager.isIgnoringBatteryOptimizations()
    _uiState.update {
      it.copy(
        isModuleActive = active,
        hookStatusText = hookText,
        isBatteryUnrestricted = batteryOk || it.rootDiagnostics.isDozeWhitelisted,
        isEngineCheckPending = true,
        logs = logger.loadLogs(),
      )
    }
    prefsStore.querySystemEngineStatus()
    pendingEngineCheckJob?.cancel()
    pendingEngineCheckJob = viewModelScope.launch {
      delay(750L)
      _uiState.update { it.copy(isEngineCheckPending = false) }
    }

    val now = SystemClock.elapsedRealtime()
    if (forceRootCheck || now - lastRootCheckElapsedMs > 20_000L) {
      checkRootDiagnostics()
    }
  }

  fun rebootDevice() {
    viewModelScope.launch {
      val res = rootManager.rebootDevice()
      if (!res.success) {
        logger.appendEvent("Reboot command failed: ${res.output}")
        _uiState.update {
          it.copy(
            logs = logger.loadLogs(),
            statusBannerMessage = "Reboot failed. Please reboot manually from power menu.",
          )
        }
      }
    }
  }

  fun checkRootDiagnostics() {
    viewModelScope.launch {
      _uiState.update { it.copy(rootStatus = RootStatus.CHECKING) }
      val diag = rootManager.checkDiagnostics(appContext.packageName)
      lastRootCheckElapsedMs = SystemClock.elapsedRealtime()
      _uiState.update { state ->
        state.copy(
          rootStatus = if (diag.isRootGranted) RootStatus.GRANTED else RootStatus.DENIED,
          rootDiagnostics = diag,
          isBatteryUnrestricted = batteryManager.isIgnoringBatteryOptimizations() || diag.isDozeWhitelisted,
        )
      }
    }
  }

  fun applyRootHardening() {
    if (_uiState.value.isHardeningInProgress) return
    viewModelScope.launch {
      _uiState.update { it.copy(isHardeningInProgress = true, statusBannerMessage = null) }
      val cfgJson = _uiState.value.config.toJsonString()
      val (success, cmdLogs) = rootManager.applyHardening(appContext.packageName, cfgJson)
      cmdLogs.forEach { logger.appendEvent(it) }
      val diag = rootManager.checkDiagnostics(appContext.packageName)
      lastRootCheckElapsedMs = SystemClock.elapsedRealtime()
      prefsStore.pushConfigToSystemServer(_uiState.value.config)
      _uiState.update {
        it.copy(
          isHardeningInProgress = false,
          rootStatus = if (diag.isRootGranted) RootStatus.GRANTED else RootStatus.DENIED,
          rootDiagnostics = diag,
          isBatteryUnrestricted = batteryManager.isIgnoringBatteryOptimizations() || diag.isDozeWhitelisted,
          logs = logger.loadLogs(),
          statusBannerMessage = if (success) {
            "Root hardening + Freeform floating windows enabled."
          } else {
            "Root hardening completed with warnings. Check System Console."
          },
        )
      }
    }
  }

  fun updateConfig(transform: (ShakeConfig) -> ShakeConfig) {
    val oldCfg = _uiState.value.config
    val updated = transform(oldCfg)
    if (updated == oldCfg) return
    prefsStore.saveConfig(updated)
    _uiState.update { it.copy(config = updated) }

    if (oldCfg.smartBarEnabled != updated.smartBarEnabled ||
      oldCfg.smartBarEdgeHandleEnabled != updated.smartBarEdgeHandleEnabled
    ) {
      syncSmartBarOverlays()
    }

    if (localLogicalTorch && !_uiState.value.isSystemEngineResponding &&
      (oldCfg.torchPattern != updated.torchPattern || oldCfg.strobeHz != updated.strobeHz)
    ) {
      startLocalPatternLoop(updated)
    }

    if (_uiState.value.rootStatus == RootStatus.GRANTED) {
      pendingRootSyncJob?.cancel()
      pendingRootSyncJob = viewModelScope.launch {
        delay(350L)
        rootManager.syncConfigFile(updated.toJsonString())
      }
    }
  }

  fun toggleTorchManual() {
    val state = _uiState.value
    if (state.isSystemEngineResponding) {
      prefsStore.requestSystemTorchToggle(state.config.torchPattern)
    } else {
      val target = !state.isTorchOn
      localLogicalTorch = target
      localPatternJob?.cancel()
      if (target) {
        if (state.config.torchPattern == TorchPattern.STEADY) {
          flashlight.setTorchEnabled(true).onSuccess {
            _uiState.update { it.copy(isTorchOn = true) }
          }.onFailure { err ->
            localLogicalTorch = false
            logger.appendEvent("Torch toggle error: ${err.message}")
            _uiState.update {
              it.copy(
                logs = logger.loadLogs(),
                statusBannerMessage = err.message ?: "Unable to access camera flash",
              )
            }
          }
        } else {
          _uiState.update { it.copy(isTorchOn = true) }
          startLocalPatternLoop(state.config)
        }
      } else {
        flashlight.setTorchEnabled(false)
        _uiState.update { it.copy(isTorchOn = false) }
      }
    }
  }

  private fun startLocalPatternLoop(cfg: ShakeConfig) {
    localPatternJob?.cancel()
    localPatternJob = viewModelScope.launch {
      when (cfg.torchPattern) {
        TorchPattern.STEADY -> flashlight.setTorchEnabled(true)
        TorchPattern.STROBE -> {
          var on = true
          val halfPeriod = (500L / cfg.strobeHz.coerceIn(2, 16)).coerceAtLeast(30L)
          while (isActive && localLogicalTorch) {
            flashlight.setTorchEnabled(on)
            on = !on
            delay(halfPeriod)
          }
        }
        TorchPattern.SOS -> {
          val sos = longArrayOf(180, 180, 180, 180, 180, 360, 460, 180, 460, 180, 460, 360, 180, 180, 180, 180, 180, 900)
          var idx = 0
          while (isActive && localLogicalTorch) {
            flashlight.setTorchEnabled((idx % 2) == 0)
            delay(sos[idx])
            idx = (idx + 1) % sos.size
          }
        }
      }
    }
  }

  fun clearBanner() {
    _uiState.update { it.copy(statusBannerMessage = null) }
  }

  fun clearLogs() {
    logger.clearLogs()
    _uiState.update { it.copy(logs = emptyList()) }
  }

  override fun onCleared() {
    super.onCleared()
    localPatternJob?.cancel()
    liveMonitor.setActive(false)
    flashlight.unregisterTorchCallback(torchCallback)
    runCatching { appContext.unregisterReceiver(statusReceiver) }
  }
}
