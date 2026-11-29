package com.example.lsposed

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import com.example.BuildConfig
import com.example.preferences.ShakeAction
import com.example.preferences.ShakeConfig
import com.example.preferences.ShakeDirection
import com.example.preferences.TorchPattern
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import java.io.File
import kotlin.math.abs

class SystemShakeEngine(
  private val context: Context,
) : SensorEventListener {

  private val handlerThread = HandlerThread("ShakeTorchSystemEngine").apply { start() }
  private val engineHandler = Handler(handlerThread.looper)
  private val mainHandler = Handler(Looper.getMainLooper())

  private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
  private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
  private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager

  @Volatile var config: ShakeConfig = ShakeConfig()
    private set

  @Volatile private var isTorchOn: Boolean = false
  @Volatile private var isTorchLogicalActive: Boolean = false
  @Volatile private var isScreenOn: Boolean = true
  @Volatile private var isProximityNear: Boolean = false
  @Volatile private var triggerCount: Int = 0
  @Volatile private var lastTriggerTimeMs: Long = 0L
  @Volatile private var autoReviveCount: Int = 0
  @Volatile private var lastForegroundPackage: String = ""

  private var rearFlashCameraId: String? = null
  private var accelerometer: Sensor? = null
  private var proximitySensor: Sensor? = null
  private var wakeLock: PowerManager.WakeLock? = null

  private val gravity = FloatArray(3)
  private var gravityInitialized = false
  private var lastSampleElapsedMs = 0L
  private var shakeHits = 0
  private var firstHitElapsedMs = 0L
  private var lastHitElapsedMs = 0L
  private var lastToggleElapsedMs = 0L
  private var continuousStartElapsedMs = 0L
  private var lastContinuousMotionElapsedMs = 0L
  private var seenLeft = false
  private var seenRight = false
  private var lastStrokeElapsedMs = 0L
  private var sensorRegistered = false
  private var proximityRegistered = false

  private var patternStepIndex = 0
  private var strobeLedOn = false
  private var lastSmartBarTriggerMs = 0L

  private val sosSteps = longArrayOf(
    180, 180, 180, 180, 180, 360,
    460, 180, 460, 180, 460, 360,
    180, 180, 180, 180, 180, 900,
  )

  private val patternRunnable = object : Runnable {
    override fun run() {
      if (!isTorchLogicalActive) return
      val cfg = config
      when (cfg.torchPattern) {
        TorchPattern.STEADY -> return
        TorchPattern.STROBE -> {
          strobeLedOn = !strobeLedOn
          setPhysicalFlash(strobeLedOn)
          val halfPeriodMs = (500L / cfg.strobeHz.coerceIn(2, 16)).coerceAtLeast(30L)
          engineHandler.postDelayed(this, halfPeriodMs)
        }
        TorchPattern.SOS -> {
          val isOn = (patternStepIndex % 2) == 0
          setPhysicalFlash(isOn)
          val delay = sosSteps[patternStepIndex]
          patternStepIndex = (patternStepIndex + 1) % sosSteps.size
          engineHandler.postDelayed(this, delay)
        }
      }
    }
  }

  private val autoOffRunnable = Runnable {
    if (isTorchLogicalActive || isTorchOn) {
      setTorchInternal(false, vibrate = false)
      XposedBridge.log("ShakeTorch: Auto-off safety timer turned flashlight OFF")
    }
  }

  private val torchCallback = object : CameraManager.TorchCallback() {
    override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
      if (cameraId == rearFlashCameraId || rearFlashCameraId == null) {
        if (config.torchPattern == TorchPattern.STEADY && isTorchOn != enabled) {
          isTorchOn = enabled
          isTorchLogicalActive = enabled
          if (!enabled) {
            engineHandler.removeCallbacks(autoOffRunnable)
          }
          broadcastStatusReport()
        }
      }
    }
  }

  private val proximityListener = object : SensorEventListener {
    override fun onSensorChanged(event: SensorEvent) {
      val maxRange = proximitySensor?.maximumRange ?: 5f
      isProximityNear = event.values[0] < maxRange && event.values[0] < 3.0f
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
  }

  private val systemReceiver = object : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
      when (intent.action) {
        Intent.ACTION_SCREEN_ON -> {
          isScreenOn = true
          evaluateSensorAndWakeLock()
        }
        Intent.ACTION_SCREEN_OFF -> {
          isScreenOn = false
          evaluateSensorAndWakeLock()
        }
        ModuleBridge.ACTION_UPDATE_CONFIG -> {
          val updated = ShakeConfig.fromIntent(intent, config)
          applyConfig(updated, persistToSystem = true)
          broadcastStatusReport()
          broadcastAppConfigSync(null)
        }
        ModuleBridge.ACTION_QUERY_STATUS -> {
          broadcastStatusReport()
        }
        ModuleBridge.ACTION_QUERY_APP_CONFIG -> {
          val reqPkg = intent.getStringExtra("requestPackage")
          broadcastAppConfigSync(reqPkg)
        }
        ModuleBridge.ACTION_TOGGLE_TORCH -> {
          setTorchInternal(!isTorchLogicalActive, vibrate = config.vibrateEnabled)
        }
        ModuleBridge.ACTION_LAUNCH_FLOATING_APP -> {
          val pkg = intent.getStringExtra("packageName") ?: return
          val bounds = Rect(
            intent.getIntExtra("left", 100),
            intent.getIntExtra("top", 220),
            intent.getIntExtra("right", 920),
            intent.getIntExtra("bottom", 1560),
          )
          launchFreeformFromSystemServer(pkg, bounds)
        }
      }
    }
  }

  @SuppressLint("UnspecifiedRegisterReceiverFlag")
  fun start() {
    rearFlashCameraId = findRearFlashCameraId()
    accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    proximitySensor = sensorManager.getDefaultSensor(Sensor.TYPE_PROXIMITY)
    isScreenOn = runCatching { powerManager.isInteractive }.getOrDefault(true)

    wakeLock = powerManager.newWakeLock(
      PowerManager.PARTIAL_WAKE_LOCK,
      "ShakeTorch:ZeroLagSensor",
    ).apply { setReferenceCounted(false) }

    cameraManager.registerTorchCallback(torchCallback, engineHandler)

    val filter = IntentFilter().apply {
      addAction(Intent.ACTION_SCREEN_ON)
      addAction(Intent.ACTION_SCREEN_OFF)
      addAction(ModuleBridge.ACTION_UPDATE_CONFIG)
      addAction(ModuleBridge.ACTION_QUERY_STATUS)
      addAction(ModuleBridge.ACTION_QUERY_APP_CONFIG)
      addAction(ModuleBridge.ACTION_TOGGLE_TORCH)
      addAction(ModuleBridge.ACTION_LAUNCH_FLOATING_APP)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      context.registerReceiver(systemReceiver, filter, Context.RECEIVER_EXPORTED)
    } else {
      context.registerReceiver(systemReceiver, filter)
    }

    ensureFreeformSettingsEnabled()

    val initialConfig = loadPersistedConfig()
    applyConfig(initialConfig, persistToSystem = false)
    XposedBridge.log(
      "ShakeTorch: SystemShakeEngine started (camera=$rearFlashCameraId, accel=${accelerometer != null})",
    )
  }

  private fun ensureFreeformSettingsEnabled() {
    runCatching {
      val cr = context.contentResolver
      Settings.Global.putInt(cr, "enable_freeform_support", 1)
      Settings.Global.putInt(cr, "force_resizable_activities", 1)
      Settings.Global.putInt(cr, "enable_non_resizable_multi_window", 1)
    }
  }

  private fun launchFreeformFromSystemServer(packageName: String, bounds: Rect) {
    mainHandler.post {
      ensureFreeformSettingsEnabled()
      runCatching {
        val pm = context.packageManager
        val baseIntent = pm.getLaunchIntentForPackage(packageName) ?: return@runCatching
        val launchIntent = Intent(baseIntent).apply {
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
          putExtra(ModuleBridge.EXTRA_FREEFORM_MAGIC, true)
        }
        val options = ActivityOptions.makeBasic().apply {
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            setLaunchBounds(bounds)
          }
        }
        runCatching {
          val m = ActivityOptions::class.java.getMethod(
            "setLaunchWindowingMode",
            Int::class.javaPrimitiveType,
          )
          m.invoke(options, 5) // WINDOWING_MODE_FREEFORM
        }
        context.startActivity(launchIntent, options.toBundle())
      }.onFailure { err ->
        XposedBridge.log("ShakeTorch: System freeform launch error: ${err.message}")
      }
    }
  }

  fun onAutoReviveTriggered() {
    autoReviveCount++
    broadcastStatusReport()
  }

  fun triggerSmartBarFromGesture() {
    val cfg = config
    if (!cfg.smartBarEnabled || !cfg.fourFingerGestureEnabled) return
    val now = SystemClock.elapsedRealtime()
    if (now - lastSmartBarTriggerMs < 900L) return
    lastSmartBarTriggerMs = now
    sendCompanionAction(ModuleBridge.ACTION_SMART_BAR_TRIGGER)
  }

  fun notifyForegroundPackage(packageName: String) {
    if (packageName.isBlank() || packageName == lastForegroundPackage) return
    lastForegroundPackage = packageName
    val cfg = config
    if (!cfg.showFloatingVoicePill && !cfg.onlyInSelectedApps) return

    mainHandler.post {
      runCatching {
        val intent = Intent(ModuleBridge.ACTION_FOREGROUND_APP_CHANGED).apply {
          setPackage(BuildConfig.APPLICATION_ID)
          addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES or Intent.FLAG_RECEIVER_FOREGROUND)
          putExtra("packageName", packageName)
        }
        context.sendBroadcast(intent)
      }
    }
  }

  @Synchronized
  fun applyConfig(newConfig: ShakeConfig, persistToSystem: Boolean) {
    val patternChanged = config.torchPattern != newConfig.torchPattern || config.strobeHz != newConfig.strobeHz
    config = newConfig
    resetGestureState()
    if (persistToSystem) {
      persistSystemConfig(newConfig)
    }
    if (patternChanged && isTorchLogicalActive) {
      restartTorchPatternIfActive()
    }
    evaluateSensorAndWakeLock()
  }

  private fun resetGestureState() {
    shakeHits = 0
    continuousStartElapsedMs = 0L
    lastContinuousMotionElapsedMs = 0L
    seenLeft = false
    seenRight = false
  }

  @SuppressLint("WakelockTimeout")
  @Synchronized
  private fun evaluateSensorAndWakeLock() {
    val cfg = config
    val shouldListen = cfg.enabled && (isScreenOn || cfg.screenOffEnabled)

    if (shouldListen && !sensorRegistered && accelerometer != null) {
      sensorManager.registerListener(
        this,
        accelerometer,
        SensorManager.SENSOR_DELAY_GAME,
        engineHandler,
      )
      sensorRegistered = true
      gravityInitialized = false
      resetGestureState()
    } else if (!shouldListen && sensorRegistered) {
      sensorManager.unregisterListener(this)
      sensorRegistered = false
      resetGestureState()
    }

    val shouldUseProximity = shouldListen && cfg.pocketGuard && !isScreenOn && proximitySensor != null
    if (shouldUseProximity && !proximityRegistered) {
      sensorManager.registerListener(
        proximityListener,
        proximitySensor,
        SensorManager.SENSOR_DELAY_NORMAL,
        engineHandler,
      )
      proximityRegistered = true
    } else if (!shouldUseProximity && proximityRegistered) {
      sensorManager.unregisterListener(proximityListener)
      proximityRegistered = false
      isProximityNear = false
    }

    val shouldHoldWakeLock = cfg.enabled && cfg.screenOffEnabled && cfg.zeroLagWakeLock
    val lock = wakeLock
    if (lock != null) {
      if (shouldHoldWakeLock && !lock.isHeld) {
        runCatching { lock.acquire() }
      } else if (!shouldHoldWakeLock && lock.isHeld) {
        runCatching { lock.release() }
      }
    }
  }

  override fun onSensorChanged(event: SensorEvent) {
    if (event.sensor.type != Sensor.TYPE_ACCELEROMETER) return
    val cfg = config
    if (!cfg.enabled) return
    if (!isScreenOn && !cfg.screenOffEnabled) return

    val now = SystemClock.elapsedRealtime()
    if (now - lastSampleElapsedMs < 16L) return
    lastSampleElapsedMs = now

    val x = event.values[0]
    val y = event.values[1]
    val z = event.values[2]

    if (!gravityInitialized) {
      gravity[0] = x
      gravity[1] = y
      gravity[2] = z
      gravityInitialized = true
      return
    }

    val alpha = 0.80f
    gravity[0] = alpha * gravity[0] + (1f - alpha) * x
    gravity[1] = alpha * gravity[1] + (1f - alpha) * y
    gravity[2] = alpha * gravity[2] + (1f - alpha) * z

    val lx = x - gravity[0]
    val ly = y - gravity[1]
    val lz = z - gravity[2]

    val thresholdMs2 = cfg.thresholdG * SensorManager.GRAVITY_EARTH
    val thresholdSq = thresholdMs2 * thresholdMs2

    val linearSq = lx * lx + ly * ly + lz * lz
    val absX = abs(lx)

    val lateralMatch: Boolean
    when (cfg.direction) {
      ShakeDirection.ANY -> {
        if (linearSq < thresholdSq) return
        lateralMatch = true
      }
      ShakeDirection.ONE_SIDE -> {
        if (absX < thresholdMs2) return
        lateralMatch = true
      }
      ShakeDirection.RIGHT_ONLY -> {
        if (absX < thresholdMs2) return
        if (now - lastStrokeElapsedMs < 180L) return
        lastStrokeElapsedMs = now
        lateralMatch = lx > 0f
      }
      ShakeDirection.LEFT_ONLY -> {
        if (absX < thresholdMs2) return
        if (now - lastStrokeElapsedMs < 180L) return
        lastStrokeElapsedMs = now
        lateralMatch = lx < 0f
      }
      ShakeDirection.LEFT_AND_RIGHT -> {
        if (absX < thresholdMs2) return
        if (now - firstHitElapsedMs > 900L && cfg.shakeDurationMs == 0L) {
          seenLeft = false
          seenRight = false
          shakeHits = 0
        }
        if (lx > 0f) seenRight = true else seenLeft = true
        lateralMatch = true
      }
    }

    if (!lateralMatch) return
    if (now - lastToggleElapsedMs < cfg.cooldownMs) return

    if (cfg.shakeDurationMs > 0L) {
      if (continuousStartElapsedMs == 0L || now - lastContinuousMotionElapsedMs > 420L) {
        continuousStartElapsedMs = now
        seenLeft = lx < 0f
        seenRight = lx > 0f
      }
      lastContinuousMotionElapsedMs = now

      val heldEnough = now - continuousStartElapsedMs >= cfg.shakeDurationMs
      val directionSatisfied = cfg.direction != ShakeDirection.LEFT_AND_RIGHT || (seenLeft && seenRight)
      if (heldEnough && directionSatisfied) {
        resetGestureState()
        executeShakeAction(cfg, now)
      }
      return
    }

    if (now - lastHitElapsedMs < 95L) return
    if (shakeHits > 0 && now - firstHitElapsedMs > 850L) {
      shakeHits = 0
      seenLeft = false
      seenRight = false
    }

    if (shakeHits == 0) {
      firstHitElapsedMs = now
    }
    lastHitElapsedMs = now
    shakeHits++

    val ready = if (cfg.direction == ShakeDirection.LEFT_AND_RIGHT) {
      seenLeft && seenRight && shakeHits >= maxOf(2, cfg.requiredShakes)
    } else {
      shakeHits >= cfg.requiredShakes
    }

    if (ready) {
      resetGestureState()
      executeShakeAction(cfg, now)
    }
  }

  private fun executeShakeAction(cfg: ShakeConfig, nowElapsedMs: Long) {
    if (cfg.pocketGuard && !isScreenOn && isProximityNear) {
      XposedBridge.log("ShakeTorch: Ignored shake due to Pocket Proximity Guard")
      return
    }
    lastToggleElapsedMs = nowElapsedMs
    triggerCount++
    lastTriggerTimeMs = System.currentTimeMillis()

    when (cfg.shakeAction) {
      ShakeAction.TOGGLE_TORCH -> setTorchInternal(!isTorchLogicalActive, vibrate = cfg.vibrateEnabled)
      ShakeAction.OPEN_SMART_BAR -> {
        if (cfg.vibrateEnabled) pulseHaptic()
        sendCompanionAction(ModuleBridge.ACTION_SMART_BAR_TRIGGER)
        broadcastStatusReport()
      }
      ShakeAction.TOGGLE_VOICE_MIX -> {
        if (cfg.vibrateEnabled) pulseHaptic()
        sendCompanionAction(ModuleBridge.ACTION_TOGGLE_VOICE_MIX)
        broadcastStatusReport()
      }
    }
  }

  private fun sendCompanionAction(action: String) {
    mainHandler.post {
      runCatching {
        val intent = Intent(action).apply {
          setPackage(BuildConfig.APPLICATION_ID)
          addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES or Intent.FLAG_RECEIVER_FOREGROUND)
        }
        context.sendBroadcast(intent)
      }
    }
  }

  override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

  private fun restartTorchPatternIfActive() {
    engineHandler.removeCallbacks(patternRunnable)
    patternStepIndex = 0
    strobeLedOn = false
    when (config.torchPattern) {
      TorchPattern.STEADY -> setPhysicalFlash(true)
      TorchPattern.STROBE, TorchPattern.SOS -> engineHandler.post(patternRunnable)
    }
  }

  private fun setTorchInternal(enable: Boolean, vibrate: Boolean) {
    isTorchLogicalActive = enable
    engineHandler.removeCallbacks(patternRunnable)
    engineHandler.removeCallbacks(autoOffRunnable)

    if (enable) {
      if (config.torchPattern == TorchPattern.STEADY) {
        setPhysicalFlash(true)
      } else {
        patternStepIndex = 0
        strobeLedOn = false
        engineHandler.post(patternRunnable)
      }
      val autoOffMin = config.autoOffMinutes
      if (autoOffMin > 0) {
        engineHandler.postDelayed(autoOffRunnable, autoOffMin * 60_000L)
      }
    } else {
      setPhysicalFlash(false)
    }

    isTorchOn = enable
    if (vibrate) {
      pulseHaptic()
    }
    broadcastStatusReport()
  }

  private fun setPhysicalFlash(enable: Boolean) {
    val camId = rearFlashCameraId ?: findRearFlashCameraId().also { rearFlashCameraId = it }
    if (camId == null) return
    runCatching {
      cameraManager.setTorchMode(camId, enable)
    }.onFailure { err ->
      XposedBridge.log("ShakeTorch: setTorchMode failed: ${err.message}")
    }
  }

  @Suppress("DEPRECATION")
  private fun pulseHaptic() {
    runCatching {
      val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
        vm?.defaultVibrator
      } else {
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
      } ?: return

      if (!vibrator.hasVibrator()) return
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        vibrator.vibrate(VibrationEffect.createOneShot(40L, VibrationEffect.DEFAULT_AMPLITUDE))
      } else {
        vibrator.vibrate(40L)
      }
    }
  }

  private fun findRearFlashCameraId(): String? {
    return runCatching {
      for (id in cameraManager.cameraIdList) {
        val chars = cameraManager.getCameraCharacteristics(id)
        val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        val facing = chars.get(CameraCharacteristics.LENS_FACING)
        if (hasFlash && facing == CameraCharacteristics.LENS_FACING_BACK) {
          return@runCatching id
        }
      }
      cameraManager.cameraIdList.firstOrNull { id ->
        cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
      }
    }.getOrNull()
  }

  fun broadcastStatusReport() {
    mainHandler.post {
      runCatching {
        val report = Intent(ModuleBridge.ACTION_STATUS_REPORT).apply {
          setPackage(BuildConfig.APPLICATION_ID)
          addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES or Intent.FLAG_RECEIVER_FOREGROUND)
          putExtra("engineActive", true)
          putExtra("engineSignature", ModuleBridge.ENGINE_SIGNATURE)
          putExtra("isTorchOn", isTorchLogicalActive)
          putExtra("triggerCount", triggerCount)
          putExtra("lastTriggerTimeMs", lastTriggerTimeMs)
          putExtra("wakeLockHeld", wakeLock?.isHeld == true)
          putExtra("autoReviveCount", autoReviveCount)
          putExtra("screenOffEnabled", config.screenOffEnabled)
        }
        context.sendBroadcast(report)
      }
    }
  }

  private fun broadcastAppConfigSync(targetPackage: String?) {
    val json = config.toJsonString()
    mainHandler.post {
      runCatching {
        val syncIntent = Intent(ModuleBridge.ACTION_APP_CONFIG_SYNC).apply {
          addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
          putExtra("config_json", json)
          if (!targetPackage.isNullOrBlank()) {
            setPackage(targetPackage)
          }
        }
        context.sendBroadcast(syncIntent)
      }
    }
  }

  private fun persistSystemConfig(cfg: ShakeConfig) {
    runCatching {
      File(ModuleBridge.SYSTEM_CONFIG_PATH).writeText(cfg.toJsonString())
    }
  }

  private fun loadPersistedConfig(): ShakeConfig {
    runCatching {
      val sysFile = File(ModuleBridge.SYSTEM_CONFIG_PATH)
      if (sysFile.exists() && sysFile.canRead()) {
        return ShakeConfig.fromJsonString(sysFile.readText())
      }
    }
    runCatching {
      val tmpFile = File(ModuleBridge.TMP_CONFIG_PATH)
      if (tmpFile.exists() && tmpFile.canRead()) {
        return ShakeConfig.fromJsonString(tmpFile.readText())
      }
    }
    runCatching {
      val xPrefs = XSharedPreferences(BuildConfig.APPLICATION_ID, ModuleBridge.PREFS_NAME)
      xPrefs.reload()
      if (xPrefs.contains("config_json")) {
        val json = xPrefs.getString("config_json", null)
        if (!json.isNullOrBlank()) {
          return ShakeConfig.fromJsonString(json)
        }
      }
    }
    return ShakeConfig()
  }
}
