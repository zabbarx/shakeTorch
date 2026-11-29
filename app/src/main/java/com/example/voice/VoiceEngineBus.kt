package com.example.voice

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class VoiceEngineState(
  val isRunning: Boolean = false,
  val isMediaCaptureActive: Boolean = false,
  val isPreviewRecording: Boolean = false,
  val isPreviewPlaying: Boolean = false,
  val previewProgress: Float = 0f,
  val micLevel: Float = 0f,
  val mediaLevel: Float = 0f,
  val mixedLevel: Float = 0f,
  val currentForegroundPackage: String = "",
  val isSelectedAppActive: Boolean = false,
  val activeTargetPackage: String = "",
  val activeStatusLabel: String = "Standby",
)

object VoiceEngineBus {
  private val _state = MutableStateFlow(VoiceEngineState())
  val state: StateFlow<VoiceEngineState> = _state.asStateFlow()

  fun update(transform: (VoiceEngineState) -> VoiceEngineState) {
    _state.update(transform)
  }
}
