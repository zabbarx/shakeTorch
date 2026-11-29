package com.example

import com.example.diagnostics.SystemStatusSnapshot
import com.example.lsposed.ModuleBridge
import com.example.preferences.ShakeAction
import com.example.preferences.ShakeConfig
import com.example.preferences.ShakeDirection
import com.example.preferences.TorchPattern
import com.example.preferences.VoicePreset
import com.example.root.RootStatus
import com.example.voice.VoiceDspProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExampleUnitTest {
  @Test
  fun defaultConfig_hasZeroLagScreenOffAutoReviveAndSmartBarEnabled() {
    val cfg = ShakeConfig()
    assertTrue(cfg.enabled)
    assertTrue(cfg.screenOffEnabled)
    assertTrue(cfg.zeroLagWakeLock)
    assertTrue(cfg.autoReviveEnabled)
    assertTrue(cfg.smartBarEnabled)
    assertTrue(cfg.fourFingerGestureEnabled)
    assertTrue(cfg.freeformLaunchEnabled)
    assertTrue(cfg.mixBackgroundAudio)
    assertFalse(cfg.voiceEngineEnabled)
    assertEquals(2, cfg.requiredShakes)
    assertEquals(0L, cfg.shakeDurationMs)
    assertEquals(ShakeDirection.ANY, cfg.direction)
    assertEquals(TorchPattern.STEADY, cfg.torchPattern)
    assertEquals(ShakeAction.TOGGLE_TORCH, cfg.shakeAction)
    assertEquals(VoicePreset.NORMAL, cfg.voicePreset)
    assertEquals(2.35f, cfg.thresholdG, 0.001f)
  }

  @Test
  fun shakeConfig_summaryReflectsDirectionAndDuration() {
    val holdConfig = ShakeConfig(
      shakeDurationMs = 1500L,
      direction = ShakeDirection.LEFT_AND_RIGHT,
      thresholdG = 2.5f,
    )
    assertEquals("1.5s hold • L + R • 2.5G", holdConfig.summaryLine())

    val rightConfig = ShakeConfig(
      shakeDurationMs = 0L,
      requiredShakes = 1,
      direction = ShakeDirection.RIGHT_ONLY,
      thresholdG = 2.0f,
    )
    assertEquals("1x chop • Right • 2.0G", rightConfig.summaryLine())
  }

  @Test
  fun voiceDspProcessor_mixesMicAndBackgroundVideoAudioTogether() {
    val dsp = VoiceDspProcessor(24_000)
    val count = 240
    val mic = ShortArray(count) { i -> if (i % 8 < 4) 3000 else -3000 }
    val media = ShortArray(count) { i -> if (i % 12 < 6) 4000 else -4000 }
    val out = ShortArray(count)

    val (micPeak, mediaPeak, mixedPeak) = dsp.processFrame(
      micIn = mic,
      mediaIn = media,
      sampleCount = count,
      outPcm = out,
      preset = VoicePreset.DEEP,
      pitchFactor = VoicePreset.DEEP.defaultPitch,
      micGain = 1.0f,
      mediaMixVolume = 1.0f,
      echoAmount = 0.1f,
      mixBackgroundAudio = true,
    )

    assertTrue(micPeak > 0.05f)
    assertTrue(mediaPeak > 0.05f)
    assertTrue(mixedPeak > 0.05f)
    assertTrue(out.any { it.toInt() != 0 })
  }

  @Test
  fun moduleBridge_defaultsInactiveOutsideLSPosed() {
    assertFalse(ModuleBridge.isModuleActive())
    assertEquals("shaketorch_prefs", ModuleBridge.PREFS_NAME)
    assertEquals("st_m3_nofg_v5", ModuleBridge.ENGINE_SIGNATURE)
    assertEquals(49215, ModuleBridge.AUDIO_PIPE_PORT)
    assertEquals(49216, ModuleBridge.MEDIA_TAP_PORT)
    assertEquals(49217, ModuleBridge.TELEMETRY_PORT)
    assertEquals("com.example.ACTION_LAUNCH_FLOATING_APP", ModuleBridge.ACTION_LAUNCH_FLOATING_APP)
    assertEquals("shaketorch_freeform", ModuleBridge.EXTRA_FREEFORM_MAGIC)
  }

  @Test
  fun systemStatusSnapshot_detectsWorkingVsWrongRebootStates() {
    val working = SystemStatusSnapshot(
      isModuleActive = true,
      isSystemEngineResponding = true,
      engineSignatureMatched = true,
      isEngineCheckPending = false,
      rootStatus = RootStatus.GRANTED,
      isBatteryUnrestricted = true,
    )
    assertTrue(working.isFullyOperational)
    assertFalse(working.isRebootRequired)

    val staleHookNeedsReboot = SystemStatusSnapshot(
      isModuleActive = true,
      isSystemEngineResponding = true,
      engineSignatureMatched = false,
      isEngineCheckPending = false,
    )
    assertFalse(staleHookNeedsReboot.isFullyOperational)
    assertTrue(staleHookNeedsReboot.isRebootRequired)

    val systemServerNotResponding = SystemStatusSnapshot(
      isModuleActive = true,
      isSystemEngineResponding = false,
      engineSignatureMatched = false,
      isEngineCheckPending = false,
    )
    assertFalse(systemServerNotResponding.isFullyOperational)
    assertTrue(systemServerNotResponding.isRebootRequired)

    val rootReadyButLSPosedNotHooked = SystemStatusSnapshot(
      isModuleActive = false,
      isSystemEngineResponding = false,
      engineSignatureMatched = false,
      isEngineCheckPending = false,
      rootStatus = RootStatus.GRANTED,
      isBatteryUnrestricted = true,
    )
    assertFalse(rootReadyButLSPosedNotHooked.isFullyOperational)
    assertTrue(rootReadyButLSPosedNotHooked.isRebootRequired)

    val stillChecking = SystemStatusSnapshot(
      isModuleActive = true,
      isSystemEngineResponding = false,
      engineSignatureMatched = false,
      isEngineCheckPending = true,
    )
    assertFalse(stillChecking.isRebootRequired)
  }

  @Test
  fun defaultConfig_matchesFactoryResetValues() {
    val modified = ShakeConfig(
      enabled = false,
      thresholdG = 4.5f,
      voicePreset = VoicePreset.MONSTER,
      pitchFactor = 0.65f,
      freeformLaunchEnabled = false,
      selectedAppPackages = listOf("com.dts.freefireth"),
    )
    assertFalse(modified.enabled)
    val reset = ShakeConfig()
    assertTrue(reset.enabled)
    assertTrue(reset.freeformLaunchEnabled)
    assertEquals(VoicePreset.NORMAL, reset.voicePreset)
    assertEquals(1.0f, reset.pitchFactor, 0.001f)
    assertTrue(reset.selectedAppPackages.isEmpty())
  }
}
