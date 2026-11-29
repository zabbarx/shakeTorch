package com.example.ui

import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.MainActivity
import com.example.R
import com.example.databinding.FragmentMonitorBinding
import com.example.diagnostics.SystemStatusSnapshot
import com.example.preferences.TorchPattern
import com.example.root.RootStatus
import com.google.android.material.R as MaterialR
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.launch

class MonitorFragment : Fragment() {

  private var _binding: FragmentMonitorBinding? = null
  private val binding get() = _binding!!
  private val viewModel: ShakeTorchViewModel by activityViewModels()

  private var diagnosticsExpanded = false
  private var lastRenderedTorchState: Boolean? = null
  private var isSyncingUi = false

  override fun onCreateView(
    inflater: LayoutInflater,
    container: ViewGroup?,
    savedInstanceState: Bundle?,
  ): View {
    _binding = FragmentMonitorBinding.inflate(inflater, container, false)
    return binding.root
  }

  override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
    super.onViewCreated(view, savedInstanceState)

    ViewAnimations.attachPressFeedback(binding.btnToggleTorch)
    ViewAnimations.attachPressFeedback(binding.torchCircleBadge, pressedScale = 0.92f)
    ViewAnimations.attachPressFeedback(binding.btnQuickSmartBar)
    ViewAnimations.attachPressFeedback(binding.btnQuickVoiceMix)
    ViewAnimations.setExpanded(
      binding.layoutAdvancedDiagnostics,
      binding.ivExpandChevron,
      diagnosticsExpanded,
      animate = false,
    )

    val toggleAction = View.OnClickListener {
      ViewAnimations.pulseBadge(binding.torchCircleBadge)
      viewModel.toggleTorchManual()
    }
    binding.btnToggleTorch.setOnClickListener(toggleAction)
    binding.torchCircleBadge.setOnClickListener(toggleAction)

    binding.chipGroupTorchPattern.setOnCheckedStateChangeListener { _, checkedIds ->
      if (isSyncingUi || checkedIds.isEmpty()) return@setOnCheckedStateChangeListener
      val pattern = when (checkedIds.first()) {
        R.id.chipPatternStrobe -> TorchPattern.STROBE
        R.id.chipPatternSos -> TorchPattern.SOS
        else -> TorchPattern.STEADY
      }
      viewModel.updateConfig { it.copy(torchPattern = pattern) }
    }

    binding.btnQuickSmartBar.setOnClickListener {
      if (viewModel.hasOverlayPermission()) {
        viewModel.openSmartBarDrawer()
      } else {
        (activity as? MainActivity)?.navigateToTab(R.id.nav_smart_bar)
      }
    }

    binding.btnQuickVoiceMix.setOnClickListener {
      (activity as? MainActivity)?.navigateToTab(R.id.nav_voice_mix)
    }

    binding.btnQuickRefresh.setOnClickListener {
      viewModel.refreshSystemStatus(forceRootCheck = true)
    }

    binding.btnMonitorHarden.setOnClickListener {
      viewModel.applyRootHardening()
    }

    binding.rowExpandDiagnostics.setOnClickListener {
      diagnosticsExpanded = !diagnosticsExpanded
      binding.tvExpandLabel.setText(
        if (diagnosticsExpanded) R.string.collapse_diagnostics else R.string.expand_diagnostics,
      )
      ViewAnimations.setExpanded(
        binding.layoutAdvancedDiagnostics,
        binding.ivExpandChevron,
        diagnosticsExpanded,
        animate = true,
      )
    }

    viewLifecycleOwner.lifecycleScope.launch {
      viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
        viewModel.uiState.collect { snapshot ->
          render(snapshot)
        }
      }
    }
  }

  private fun render(state: SystemStatusSnapshot) {
    val root = binding.root

    val torchChanged = lastRenderedTorchState != state.isTorchOn
    lastRenderedTorchState = state.isTorchOn
    if (torchChanged) {
      if (state.isTorchOn) {
        binding.ivTorchHero.setImageResource(R.drawable.ic_flashlight_on)
        binding.ivTorchHero.imageTintList =
          ColorStateList.valueOf(MaterialColors.getColor(root, MaterialR.attr.colorOnTertiaryContainer))
        binding.torchCircleBadge.backgroundTintList =
          ColorStateList.valueOf(MaterialColors.getColor(root, MaterialR.attr.colorTertiaryContainer))
        binding.btnToggleTorch.setText(R.string.torch_action_turn_off)
        binding.btnToggleTorch.setIconResource(R.drawable.ic_flashlight_off)
        binding.btnToggleTorch.backgroundTintList =
          ColorStateList.valueOf(MaterialColors.getColor(root, MaterialR.attr.colorTertiary))
        binding.btnToggleTorch.setTextColor(MaterialColors.getColor(root, MaterialR.attr.colorOnTertiary))
        binding.btnToggleTorch.iconTint =
          ColorStateList.valueOf(MaterialColors.getColor(root, MaterialR.attr.colorOnTertiary))
      } else {
        binding.ivTorchHero.setImageResource(R.drawable.ic_flashlight_off)
        binding.ivTorchHero.imageTintList =
          ColorStateList.valueOf(MaterialColors.getColor(root, MaterialR.attr.colorPrimary))
        binding.torchCircleBadge.backgroundTintList =
          ColorStateList.valueOf(MaterialColors.getColor(root, MaterialR.attr.colorSurfaceContainerLowest))
        binding.btnToggleTorch.setText(R.string.torch_action_turn_on)
        binding.btnToggleTorch.setIconResource(R.drawable.ic_flashlight_on)
        binding.btnToggleTorch.backgroundTintList =
          ColorStateList.valueOf(MaterialColors.getColor(root, MaterialR.attr.colorPrimary))
        binding.btnToggleTorch.setTextColor(MaterialColors.getColor(root, MaterialR.attr.colorOnPrimary))
        binding.btnToggleTorch.iconTint =
          ColorStateList.valueOf(MaterialColors.getColor(root, MaterialR.attr.colorOnPrimary))
      }
    }

    isSyncingUi = true
    val targetPatternId = when (state.config.torchPattern) {
      TorchPattern.STROBE -> R.id.chipPatternStrobe
      TorchPattern.SOS -> R.id.chipPatternSos
      TorchPattern.STEADY -> R.id.chipPatternSteady
    }
    if (binding.chipGroupTorchPattern.checkedChipId != targetPatternId) {
      binding.chipGroupTorchPattern.check(targetPatternId)
    }
    isSyncingUi = false

    binding.tvTorchTitle.setText(
      when {
        state.isTorchOn -> R.string.torch_state_on
        state.config.enabled -> R.string.torch_state_ready
        else -> R.string.torch_state_paused
      },
    )

    binding.tvRuleSummaryPill.text =
      "${state.config.summaryLine()} • ${state.config.torchPattern.label}"
    binding.btnToggleTorch.isEnabled = state.hasFlashHardware
    binding.tvNoHardwareWarning.visibility = if (state.hasFlashHardware) View.GONE else View.VISIBLE

    binding.pillEngineStatus.text = when {
      state.isFullyOperational -> "Engine: Working"
      state.isRebootRequired -> "Engine: Reboot"
      else -> "Engine: Wrong"
    }
    setPillAttrs(
      binding.pillEngineStatus,
      if (state.isFullyOperational) MaterialR.attr.colorPrimaryContainer else MaterialR.attr.colorErrorContainer,
      if (state.isFullyOperational) MaterialR.attr.colorOnPrimaryContainer else MaterialR.attr.colorOnErrorContainer,
    )

    val rootGranted = state.rootStatus == RootStatus.GRANTED
    binding.pillRootStatus.text = when (state.rootStatus) {
      RootStatus.GRANTED -> "Root: Granted"
      RootStatus.CHECKING -> "Root: Checking"
      RootStatus.DENIED -> "Root: Denied"
      RootStatus.UNKNOWN -> "Root: Unknown"
    }
    setPillAttrs(
      binding.pillRootStatus,
      if (rootGranted) MaterialR.attr.colorSecondaryContainer else MaterialR.attr.colorSurfaceContainerHigh,
      if (rootGranted) MaterialR.attr.colorOnSecondaryContainer else MaterialR.attr.colorOnSurfaceVariant,
    )

    binding.pillBatteryStatus.text =
      if (state.isBatteryUnrestricted) "Battery: Unrestricted" else "Battery: Restricted"
    setPillAttrs(
      binding.pillBatteryStatus,
      if (state.isBatteryUnrestricted) MaterialR.attr.colorTertiaryContainer else MaterialR.attr.colorErrorContainer,
      if (state.isBatteryUnrestricted) MaterialR.attr.colorOnTertiaryContainer else MaterialR.attr.colorOnErrorContainer,
    )

    binding.pillReviveStatus.text =
      if (state.config.autoReviveEnabled) "Auto-Revive: ON" else "Auto-Revive: OFF"
    setPillAttrs(
      binding.pillReviveStatus,
      if (state.config.autoReviveEnabled) MaterialR.attr.colorSecondaryContainer else MaterialR.attr.colorSurfaceContainerHigh,
      if (state.config.autoReviveEnabled) MaterialR.attr.colorOnSecondaryContainer else MaterialR.attr.colorOnSurfaceVariant,
    )

    binding.tvDiagLine1.text =
      "Shakes Triggered: ${state.triggerCount}  •  Auto-Revives: ${state.autoReviveCount}"
    binding.tvDiagLine2.text =
      "Screen-Off: ${if (state.config.screenOffEnabled) "Enabled" else "Off"}  •  WakeLock: ${if (state.wakeLockHeld) "Active" else "Idle"}"
    binding.tvDiagHookInfo.text = state.hookStatusText
    binding.btnMonitorHarden.isEnabled = !state.isHardeningInProgress
    binding.btnMonitorHarden.text = getString(
      if (state.isHardeningInProgress) R.string.btn_hardening_running else R.string.btn_harden_quick,
    )
  }

  private fun setPillAttrs(view: android.widget.TextView, bgAttr: Int, inkAttr: Int) {
    view.backgroundTintList = ColorStateList.valueOf(MaterialColors.getColor(view, bgAttr))
    view.setTextColor(MaterialColors.getColor(view, inkAttr))
  }

  override fun onDestroyView() {
    super.onDestroyView()
    _binding = null
  }
}
