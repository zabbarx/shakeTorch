package com.example.diagnostics

import com.example.preferences.ShakeConfig
import com.example.root.RootDiagnostics
import com.example.root.RootStatus

data class SystemStatusSnapshot(
  val config: ShakeConfig = ShakeConfig(),
  val isModuleActive: Boolean = false,
  val hookStatusText: String = "",
  val isSystemEngineResponding: Boolean = false,
  val engineSignatureMatched: Boolean = false,
  val isEngineCheckPending: Boolean = true,
  val isTorchOn: Boolean = false,
  val hasFlashHardware: Boolean = true,
  val isBatteryUnrestricted: Boolean = false,
  val rootStatus: RootStatus = RootStatus.UNKNOWN,
  val rootDiagnostics: RootDiagnostics = RootDiagnostics(),
  val isHardeningInProgress: Boolean = false,
  val triggerCount: Int = 0,
  val autoReviveCount: Int = 0,
  val wakeLockHeld: Boolean = false,
  val lastTriggerTimeMs: Long = 0L,
  val logs: List<String> = emptyList(),
  val statusBannerMessage: String? = null,
) {
  val isFullyOperational: Boolean
    get() = isModuleActive && isSystemEngineResponding && engineSignatureMatched

  val isRebootRequired: Boolean
    get() = !isEngineCheckPending && (
      (isModuleActive && (!isSystemEngineResponding || !engineSignatureMatched)) ||
        (!isModuleActive && (rootStatus == RootStatus.GRANTED || isBatteryUnrestricted))
      )
}
