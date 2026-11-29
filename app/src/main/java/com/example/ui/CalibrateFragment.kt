package com.example.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.R
import com.example.databinding.FragmentCalibrateBinding
import com.example.preferences.ShakeConfig
import com.example.preferences.ShakeDirection
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

class CalibrateFragment : Fragment() {

  private var _binding: FragmentCalibrateBinding? = null
  private val binding get() = _binding!!
  private val viewModel: ShakeTorchViewModel by activityViewModels()

  private var isSyncingUi = false

  override fun onCreateView(
    inflater: LayoutInflater,
    container: ViewGroup?,
    savedInstanceState: Bundle?,
  ): View {
    _binding = FragmentCalibrateBinding.inflate(inflater, container, false)
    return binding.root
  }

  override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
    super.onViewCreated(view, savedInstanceState)

    setupControls()

    viewLifecycleOwner.lifecycleScope.launch {
      viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
        launch {
          viewModel.uiState.collect { snapshot ->
            renderConfig(snapshot.config)
          }
        }
        launch {
          viewModel.telemetryFlow.collect { telemetry ->
            binding.tvSensorUnavailable.visibility =
              if (telemetry.hasAccelerometer) View.GONE else View.VISIBLE
            binding.tvCurrentG.text =
              String.format(Locale.US, "Live: %.2f G", telemetry.currentG)
            binding.tvPeakG.text =
              String.format(Locale.US, "Peak: %.2f G", telemetry.peakG)
            val progress = (telemetry.currentG * 100f).roundToInt().coerceIn(0, 500)
            binding.progressLiveG.setProgressCompat(progress, true)
          }
        }
      }
    }
  }

  private fun setupControls() {
    ViewAnimations.attachPressFeedback(binding.btnResetCalibration)

    binding.btnResetPeakG.setOnClickListener {
      viewModel.resetPeakG()
    }

    binding.btnResetCalibration.setOnClickListener {
      MaterialAlertDialogBuilder(requireContext())
        .setTitle(R.string.dialog_reset_title)
        .setMessage(R.string.dialog_reset_message)
        .setNegativeButton(R.string.action_cancel, null)
        .setPositiveButton(R.string.action_reset) { _, _ ->
          viewModel.resetCalibrationDefaults()
        }
        .show()
    }

    binding.switchMasterEnabled.setOnCheckedChangeListener { _, isChecked ->
      if (!isSyncingUi) viewModel.updateConfig { it.copy(enabled = isChecked) }
    }

    binding.chipGroupDirection.setOnCheckedStateChangeListener { _, checkedIds ->
      if (isSyncingUi || checkedIds.isEmpty()) return@setOnCheckedStateChangeListener
      val dir = when (checkedIds.first()) {
        R.id.chipDirOneSide -> ShakeDirection.ONE_SIDE
        R.id.chipDirRight -> ShakeDirection.RIGHT_ONLY
        R.id.chipDirLeft -> ShakeDirection.LEFT_ONLY
        R.id.chipDirLeftRight -> ShakeDirection.LEFT_AND_RIGHT
        else -> ShakeDirection.ANY
      }
      viewModel.updateConfig { it.copy(direction = dir) }
    }

    binding.sliderDuration.addOnChangeListener { _, value, fromUser ->
      val ms = (value * 1000f).roundToInt().toLong().coerceIn(0L, 3000L)
      updateDurationLabel(ms)
      if (fromUser && !isSyncingUi) {
        viewModel.updateConfig { it.copy(shakeDurationMs = ms) }
      }
    }

    binding.chipGroupChops.setOnCheckedStateChangeListener { _, checkedIds ->
      if (isSyncingUi || checkedIds.isEmpty()) return@setOnCheckedStateChangeListener
      val chops = when (checkedIds.first()) {
        R.id.chipChop1 -> 1
        R.id.chipChop3 -> 3
        else -> 2
      }
      viewModel.updateConfig { it.copy(requiredShakes = chops) }
    }

    binding.sliderThreshold.addOnChangeListener { _, value, fromUser ->
      val snapped = ((value * 20f).roundToInt() / 20f).coerceIn(1.2f, 5.0f)
      binding.tvThresholdValue.text = String.format(Locale.US, "%.2f G", snapped)
      if (fromUser && !isSyncingUi) {
        viewModel.updateConfig { it.copy(thresholdG = snapped) }
      }
    }

    binding.sliderCooldown.addOnChangeListener { _, value, fromUser ->
      val ms = value.roundToInt().toLong().coerceIn(250L, 2500L)
      binding.tvCooldownValue.text = "$ms ms"
      if (fromUser && !isSyncingUi) {
        viewModel.updateConfig { it.copy(cooldownMs = ms) }
      }
    }

    binding.switchScreenOff.setOnCheckedChangeListener { _, isChecked ->
      if (!isSyncingUi) viewModel.updateConfig { it.copy(screenOffEnabled = isChecked) }
    }
    binding.switchWakeLock.setOnCheckedChangeListener { _, isChecked ->
      if (!isSyncingUi) viewModel.updateConfig { it.copy(zeroLagWakeLock = isChecked) }
    }
    binding.switchPocketGuard.setOnCheckedChangeListener { _, isChecked ->
      if (!isSyncingUi) viewModel.updateConfig { it.copy(pocketGuard = isChecked) }
    }
    binding.switchVibrate.setOnCheckedChangeListener { _, isChecked ->
      if (!isSyncingUi) viewModel.updateConfig { it.copy(vibrateEnabled = isChecked) }
    }

    binding.chipGroupAutoOff.setOnCheckedStateChangeListener { _, checkedIds ->
      if (isSyncingUi || checkedIds.isEmpty()) return@setOnCheckedStateChangeListener
      val mins = when (checkedIds.first()) {
        R.id.chipAutoOff1 -> 1
        R.id.chipAutoOff5 -> 5
        R.id.chipAutoOff10 -> 10
        else -> 0
      }
      viewModel.updateConfig { it.copy(autoOffMinutes = mins) }
    }
  }

  private fun renderConfig(cfg: ShakeConfig) {
    isSyncingUi = true
    try {
      if (binding.switchMasterEnabled.isChecked != cfg.enabled) {
        binding.switchMasterEnabled.isChecked = cfg.enabled
      }

      val targetDirChip = when (cfg.direction) {
        ShakeDirection.ANY -> R.id.chipDirAny
        ShakeDirection.ONE_SIDE -> R.id.chipDirOneSide
        ShakeDirection.RIGHT_ONLY -> R.id.chipDirRight
        ShakeDirection.LEFT_ONLY -> R.id.chipDirLeft
        ShakeDirection.LEFT_AND_RIGHT -> R.id.chipDirLeftRight
      }
      if (binding.chipGroupDirection.checkedChipId != targetDirChip) {
        binding.chipGroupDirection.check(targetDirChip)
      }

      val durationSec = ((cfg.shakeDurationMs / 500f).roundToInt() * 0.5f).coerceIn(0f, 3f)
      if (kotlin.math.abs(binding.sliderDuration.value - durationSec) > 0.01f) {
        binding.sliderDuration.value = durationSec
      }
      updateDurationLabel(cfg.shakeDurationMs)

      val targetChopChip = when (cfg.requiredShakes) {
        1 -> R.id.chipChop1
        3 -> R.id.chipChop3
        else -> R.id.chipChop2
      }
      if (binding.chipGroupChops.checkedChipId != targetChopChip) {
        binding.chipGroupChops.check(targetChopChip)
      }

      val thresholdSnapped = ((cfg.thresholdG * 20f).roundToInt() / 20f).coerceIn(1.2f, 5.0f)
      if (kotlin.math.abs(binding.sliderThreshold.value - thresholdSnapped) > 0.01f) {
        binding.sliderThreshold.value = thresholdSnapped
      }
      binding.tvThresholdValue.text = String.format(Locale.US, "%.2f G", thresholdSnapped)

      val cooldownSnapped = ((cfg.cooldownMs / 50f).roundToInt() * 50f).coerceIn(250f, 2500f)
      if (kotlin.math.abs(binding.sliderCooldown.value - cooldownSnapped) > 1f) {
        binding.sliderCooldown.value = cooldownSnapped
      }
      binding.tvCooldownValue.text = "${cfg.cooldownMs} ms"

      if (binding.switchScreenOff.isChecked != cfg.screenOffEnabled) {
        binding.switchScreenOff.isChecked = cfg.screenOffEnabled
      }
      if (binding.switchWakeLock.isChecked != cfg.zeroLagWakeLock) {
        binding.switchWakeLock.isChecked = cfg.zeroLagWakeLock
      }
      if (binding.switchPocketGuard.isChecked != cfg.pocketGuard) {
        binding.switchPocketGuard.isChecked = cfg.pocketGuard
      }
      if (binding.switchVibrate.isChecked != cfg.vibrateEnabled) {
        binding.switchVibrate.isChecked = cfg.vibrateEnabled
      }

      val targetAutoOffChip = when (cfg.autoOffMinutes) {
        1 -> R.id.chipAutoOff1
        5 -> R.id.chipAutoOff5
        10 -> R.id.chipAutoOff10
        else -> R.id.chipAutoOff0
      }
      if (binding.chipGroupAutoOff.checkedChipId != targetAutoOffChip) {
        binding.chipGroupAutoOff.check(targetAutoOffChip)
      }
    } finally {
      isSyncingUi = false
    }
  }

  private fun updateDurationLabel(durationMs: Long) {
    if (durationMs <= 0L) {
      binding.tvDurationValue.setText(R.string.duration_chop_mode)
      binding.layoutChopCount.visibility = View.VISIBLE
    } else {
      binding.tvDurationValue.text =
        String.format(Locale.US, "%.1f sec continuous", durationMs / 1000f)
      binding.layoutChopCount.visibility = View.GONE
    }
  }

  override fun onDestroyView() {
    super.onDestroyView()
    _binding = null
  }
}
