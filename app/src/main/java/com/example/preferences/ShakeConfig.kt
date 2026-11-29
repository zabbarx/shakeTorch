package com.example.preferences

import android.content.Intent
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

enum class ShakeDirection(val label: String, val shortLabel: String) {
  ANY("Any Direction", "Any"),
  ONE_SIDE("One Side (L or R)", "1-Side"),
  RIGHT_ONLY("Right Only", "Right"),
  LEFT_ONLY("Left Only", "Left"),
  LEFT_AND_RIGHT("Left + Right", "L + R");

  companion object {
    fun fromName(name: String?): ShakeDirection {
      return entries.firstOrNull { it.name == name } ?: ANY
    }
  }
}

enum class TorchPattern(val label: String) {
  STEADY("Steady"),
  STROBE("Strobe"),
  SOS("SOS Beacon");

  companion object {
    fun fromName(name: String?): TorchPattern {
      return entries.firstOrNull { it.name == name } ?: STEADY
    }
  }
}

enum class ShakeAction(val label: String) {
  TOGGLE_TORCH("Toggle Flashlight"),
  OPEN_SMART_BAR("Open Smart Bar"),
  TOGGLE_VOICE_MIX("Toggle Voice Mix");

  companion object {
    fun fromName(name: String?): ShakeAction {
      return entries.firstOrNull { it.name == name } ?: TOGGLE_TORCH
    }
  }
}

enum class VoicePreset(
  val label: String,
  val defaultPitch: Float,
  val robotHz: Float,
  val echoMix: Float,
  val warmth: Float,
) {
  NORMAL("Natural", 1.0f, 0f, 0f, 0f),
  DEEP("Deep Bass", 0.74f, 0f, 0.08f, 0.45f),
  HIGH("High / Bright", 1.32f, 0f, 0.05f, 0f),
  CHIPMUNK("Chipmunk", 1.62f, 0f, 0f, 0f),
  ROBOT("Cyber Robot", 0.96f, 48f, 0.14f, 0.1f),
  STUDIO("Studio Mic", 0.98f, 0f, 0.12f, 0.35f),
  ECHO("Concert Hall", 1.0f, 0f, 0.48f, 0.2f),
  MONSTER("Monster", 0.62f, 26f, 0.25f, 0.6f);

  companion object {
    fun fromName(name: String?): VoicePreset {
      return entries.firstOrNull { it.name == name } ?: NORMAL
    }
  }
}

data class ShakeConfig(
  val enabled: Boolean = true,
  val thresholdG: Float = 2.35f,
  val requiredShakes: Int = 2,
  val shakeDurationMs: Long = 0L,
  val direction: ShakeDirection = ShakeDirection.ANY,
  val cooldownMs: Long = 700L,
  val screenOffEnabled: Boolean = true,
  val zeroLagWakeLock: Boolean = true,
  val pocketGuard: Boolean = false,
  val vibrateEnabled: Boolean = true,
  val autoOffMinutes: Int = 0,
  val autoReviveEnabled: Boolean = true,
  val torchPattern: TorchPattern = TorchPattern.STEADY,
  val strobeHz: Int = 6,
  val shakeAction: ShakeAction = ShakeAction.TOGGLE_TORCH,
  val smartBarEnabled: Boolean = true,
  val fourFingerGestureEnabled: Boolean = true,
  val smartBarEdgeHandleEnabled: Boolean = false,
  val freeformLaunchEnabled: Boolean = true,
  val pinnedSmartApps: List<String> = emptyList(),
  val voiceEngineEnabled: Boolean = false,
  val voicePreset: VoicePreset = VoicePreset.NORMAL,
  val pitchFactor: Float = 1.0f,
  val micGain: Float = 1.0f,
  val mediaMixVolume: Float = 1.0f,
  val echoAmount: Float = 0.0f,
  val mixBackgroundAudio: Boolean = true,
  val monitorAudioLocally: Boolean = false,
  val onlyInSelectedApps: Boolean = true,
  val showFloatingVoicePill: Boolean = true,
  val selectedAppPackages: List<String> = emptyList(),
) {
  fun toJsonString(): String {
    return JSONObject()
      .put("enabled", enabled)
      .put("thresholdG", thresholdG.toDouble())
      .put("requiredShakes", requiredShakes)
      .put("shakeDurationMs", shakeDurationMs)
      .put("direction", direction.name)
      .put("cooldownMs", cooldownMs)
      .put("screenOffEnabled", screenOffEnabled)
      .put("zeroLagWakeLock", zeroLagWakeLock)
      .put("pocketGuard", pocketGuard)
      .put("vibrateEnabled", vibrateEnabled)
      .put("autoOffMinutes", autoOffMinutes)
      .put("autoReviveEnabled", autoReviveEnabled)
      .put("torchPattern", torchPattern.name)
      .put("strobeHz", strobeHz)
      .put("shakeAction", shakeAction.name)
      .put("smartBarEnabled", smartBarEnabled)
      .put("fourFingerGestureEnabled", fourFingerGestureEnabled)
      .put("smartBarEdgeHandleEnabled", smartBarEdgeHandleEnabled)
      .put("freeformLaunchEnabled", freeformLaunchEnabled)
      .put("pinnedSmartApps", JSONArray(pinnedSmartApps))
      .put("voiceEngineEnabled", voiceEngineEnabled)
      .put("voicePreset", voicePreset.name)
      .put("pitchFactor", pitchFactor.toDouble())
      .put("micGain", micGain.toDouble())
      .put("mediaMixVolume", mediaMixVolume.toDouble())
      .put("echoAmount", echoAmount.toDouble())
      .put("mixBackgroundAudio", mixBackgroundAudio)
      .put("monitorAudioLocally", monitorAudioLocally)
      .put("onlyInSelectedApps", onlyInSelectedApps)
      .put("showFloatingVoicePill", showFloatingVoicePill)
      .put("selectedAppPackages", JSONArray(selectedAppPackages))
      .toString()
  }

  fun putIntoIntent(intent: Intent): Intent {
    return intent
      .putExtra("config_json", toJsonString())
      .putExtra("enabled", enabled)
      .putExtra("thresholdG", thresholdG)
      .putExtra("requiredShakes", requiredShakes)
      .putExtra("shakeDurationMs", shakeDurationMs)
      .putExtra("direction", direction.name)
      .putExtra("cooldownMs", cooldownMs)
      .putExtra("screenOffEnabled", screenOffEnabled)
      .putExtra("zeroLagWakeLock", zeroLagWakeLock)
      .putExtra("pocketGuard", pocketGuard)
      .putExtra("vibrateEnabled", vibrateEnabled)
      .putExtra("autoOffMinutes", autoOffMinutes)
      .putExtra("autoReviveEnabled", autoReviveEnabled)
      .putExtra("torchPattern", torchPattern.name)
      .putExtra("strobeHz", strobeHz)
      .putExtra("shakeAction", shakeAction.name)
      .putExtra("smartBarEnabled", smartBarEnabled)
      .putExtra("fourFingerGestureEnabled", fourFingerGestureEnabled)
      .putExtra("freeformLaunchEnabled", freeformLaunchEnabled)
  }

  fun summaryLine(): String {
    val timing = if (shakeDurationMs > 0L) {
      "${String.format(Locale.US, "%.1f", shakeDurationMs / 1000f)}s hold"
    } else {
      "${requiredShakes}x chop"
    }
    return "$timing • ${direction.shortLabel} • ${String.format(Locale.US, "%.1f", thresholdG)}G"
  }

  companion object {
    private fun jsonArrayToList(arr: JSONArray?): List<String> {
      if (arr == null) return emptyList()
      val list = ArrayList<String>(arr.length())
      for (i in 0 until arr.length()) {
        val v = arr.optString(i)
        if (v.isNotBlank()) list.add(v)
      }
      return list
    }

    fun fromJsonString(json: String): ShakeConfig {
      return try {
        val obj = JSONObject(json)
        ShakeConfig(
          enabled = obj.optBoolean("enabled", true),
          thresholdG = obj.optDouble("thresholdG", 2.35).toFloat().coerceIn(1.2f, 5.0f),
          requiredShakes = obj.optInt("requiredShakes", 2).coerceIn(1, 3),
          shakeDurationMs = obj.optLong("shakeDurationMs", 0L).coerceIn(0L, 3000L),
          direction = ShakeDirection.fromName(obj.optString("direction", ShakeDirection.ANY.name)),
          cooldownMs = obj.optLong("cooldownMs", 700L).coerceIn(250L, 2500L),
          screenOffEnabled = obj.optBoolean("screenOffEnabled", true),
          zeroLagWakeLock = obj.optBoolean("zeroLagWakeLock", true),
          pocketGuard = obj.optBoolean("pocketGuard", false),
          vibrateEnabled = obj.optBoolean("vibrateEnabled", true),
          autoOffMinutes = obj.optInt("autoOffMinutes", 0).coerceIn(0, 60),
          autoReviveEnabled = obj.optBoolean("autoReviveEnabled", true),
          torchPattern = TorchPattern.fromName(obj.optString("torchPattern", TorchPattern.STEADY.name)),
          strobeHz = obj.optInt("strobeHz", 6).coerceIn(2, 16),
          shakeAction = ShakeAction.fromName(obj.optString("shakeAction", ShakeAction.TOGGLE_TORCH.name)),
          smartBarEnabled = obj.optBoolean("smartBarEnabled", true),
          fourFingerGestureEnabled = obj.optBoolean("fourFingerGestureEnabled", true),
          smartBarEdgeHandleEnabled = obj.optBoolean("smartBarEdgeHandleEnabled", false),
          freeformLaunchEnabled = obj.optBoolean("freeformLaunchEnabled", true),
          pinnedSmartApps = jsonArrayToList(obj.optJSONArray("pinnedSmartApps")),
          voiceEngineEnabled = obj.optBoolean("voiceEngineEnabled", false),
          voicePreset = VoicePreset.fromName(obj.optString("voicePreset", VoicePreset.NORMAL.name)),
          pitchFactor = obj.optDouble("pitchFactor", 1.0).toFloat().coerceIn(0.5f, 2.0f),
          micGain = obj.optDouble("micGain", 1.0).toFloat().coerceIn(0.0f, 2.0f),
          mediaMixVolume = obj.optDouble("mediaMixVolume", 1.0).toFloat().coerceIn(0.0f, 2.0f),
          echoAmount = obj.optDouble("echoAmount", 0.0).toFloat().coerceIn(0.0f, 1.0f),
          mixBackgroundAudio = obj.optBoolean("mixBackgroundAudio", true),
          monitorAudioLocally = obj.optBoolean("monitorAudioLocally", false),
          onlyInSelectedApps = obj.optBoolean("onlyInSelectedApps", true),
          showFloatingVoicePill = obj.optBoolean("showFloatingVoicePill", true),
          selectedAppPackages = jsonArrayToList(obj.optJSONArray("selectedAppPackages")),
        )
      } catch (_: Throwable) {
        ShakeConfig()
      }
    }

    fun fromIntent(intent: Intent, fallback: ShakeConfig = ShakeConfig()): ShakeConfig {
      val json = intent.getStringExtra("config_json")
      if (!json.isNullOrBlank()) {
        return fromJsonString(json)
      }
      return fallback.copy(
        enabled = intent.getBooleanExtra("enabled", fallback.enabled),
        thresholdG = intent.getFloatExtra("thresholdG", fallback.thresholdG).coerceIn(1.2f, 5.0f),
        requiredShakes = intent.getIntExtra("requiredShakes", fallback.requiredShakes).coerceIn(1, 3),
        shakeDurationMs = intent.getLongExtra("shakeDurationMs", fallback.shakeDurationMs).coerceIn(0L, 3000L),
        direction = ShakeDirection.fromName(intent.getStringExtra("direction") ?: fallback.direction.name),
        cooldownMs = intent.getLongExtra("cooldownMs", fallback.cooldownMs).coerceIn(250L, 2500L),
        screenOffEnabled = intent.getBooleanExtra("screenOffEnabled", fallback.screenOffEnabled),
        zeroLagWakeLock = intent.getBooleanExtra("zeroLagWakeLock", fallback.zeroLagWakeLock),
        pocketGuard = intent.getBooleanExtra("pocketGuard", fallback.pocketGuard),
        vibrateEnabled = intent.getBooleanExtra("vibrateEnabled", fallback.vibrateEnabled),
        autoOffMinutes = intent.getIntExtra("autoOffMinutes", fallback.autoOffMinutes).coerceIn(0, 60),
        autoReviveEnabled = intent.getBooleanExtra("autoReviveEnabled", fallback.autoReviveEnabled),
        torchPattern = TorchPattern.fromName(intent.getStringExtra("torchPattern") ?: fallback.torchPattern.name),
        strobeHz = intent.getIntExtra("strobeHz", fallback.strobeHz).coerceIn(2, 16),
        shakeAction = ShakeAction.fromName(intent.getStringExtra("shakeAction") ?: fallback.shakeAction.name),
        smartBarEnabled = intent.getBooleanExtra("smartBarEnabled", fallback.smartBarEnabled),
        fourFingerGestureEnabled = intent.getBooleanExtra("fourFingerGestureEnabled", fallback.fourFingerGestureEnabled),
        freeformLaunchEnabled = intent.getBooleanExtra("freeformLaunchEnabled", fallback.freeformLaunchEnabled),
      )
    }
  }
}
