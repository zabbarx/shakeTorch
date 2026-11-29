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
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.R
import com.example.databinding.FragmentSystemBinding
import com.example.diagnostics.SystemStatusSnapshot
import com.example.root.RootStatus
import com.google.android.material.R as MaterialR
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch

class SystemFragment : Fragment() {

  private var _binding: FragmentSystemBinding? = null
  private val binding get() = _binding!!
  private val viewModel: ShakeTorchViewModel by activityViewModels()

  private val logAdapter = ConsoleLogAdapter()
  private var consoleExpanded = false
  private var isSyncingUi = false

  override fun onCreateView(
    inflater: LayoutInflater,
    container: ViewGroup?,
    savedInstanceState: Bundle?,
  ): View {
    _binding = FragmentSystemBinding.inflate(inflater, container, false)
    return binding.root
  }

  override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
    super.onViewCreated(view, savedInstanceState)

    binding.recyclerConsoleLogs.layoutManager = LinearLayoutManager(requireContext())
    binding.recyclerConsoleLogs.adapter = logAdapter

    ViewAnimations.attachPressFeedback(binding.btnGrantRootHarden)
    ViewAnimations.attachPressFeedback(binding.btnResetAllDefaults)
    ViewAnimations.setExpanded(
      binding.layoutConsoleBody,
      binding.ivConsoleChevron,
      consoleExpanded,
      animate = false,
    )

    binding.btnSystemRefresh.setOnClickListener {
      viewModel.refreshSystemStatus(forceRootCheck = true)
    }

    binding.btnGrantRootHarden.setOnClickListener {
      viewModel.applyRootHardening()
    }

    binding.btnBatterySettings.setOnClickListener {
      runCatching {
        startActivity(viewModel.buildBatteryExemptionIntent())
      }.onFailure {
        runCatching { startActivity(viewModel.buildBatteryFallbackIntent()) }
      }
    }

    binding.switchAutoRevive.setOnCheckedChangeListener { _, isChecked ->
      if (!isSyncingUi) {
        viewModel.updateConfig { it.copy(autoReviveEnabled = isChecked) }
      }
    }

    binding.rowConsoleHeader.setOnClickListener {
      consoleExpanded = !consoleExpanded
      ViewAnimations.setExpanded(
        binding.layoutConsoleBody,
        binding.ivConsoleChevron,
        consoleExpanded,
        animate = true,
      )
    }

    binding.btnClearLogs.setOnClickListener {
      viewModel.clearLogs()
    }

    binding.btnResetAllDefaults.setOnClickListener {
      MaterialAlertDialogBuilder(requireContext())
        .setTitle(R.string.dialog_reset_title)
        .setMessage(R.string.dialog_reset_message)
        .setNegativeButton(R.string.action_cancel, null)
        .setPositiveButton(R.string.action_reset) { _, _ ->
          viewModel.resetAllDefaults()
        }
        .show()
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

    binding.tvSysLsposed.text = when {
      state.isFullyOperational -> "Working (system_server)"
      state.isRebootRequired -> "Wrong (Reboot Required)"
      state.isModuleActive -> "Standby (Checking)"
      else -> "Wrong (Inactive)"
    }
    binding.tvSysLsposed.setTextColor(
      MaterialColors.getColor(
        root,
        if (state.isFullyOperational) MaterialR.attr.colorOnPrimaryContainer else MaterialR.attr.colorError,
      ),
    )

    binding.tvSysRoot.text = when (state.rootStatus) {
      RootStatus.GRANTED -> "Granted (${state.rootDiagnostics.suVersion})"
      RootStatus.CHECKING -> "Checking..."
      RootStatus.DENIED -> "Denied"
      RootStatus.UNKNOWN -> "Unknown"
    }
    binding.tvSysRoot.setTextColor(
      MaterialColors.getColor(
        root,
        MaterialR.attr.colorOnPrimaryContainer,
      ),
    )

    binding.tvSysBattery.text =
      if (state.isBatteryUnrestricted) "Unrestricted (Doze Safe)" else "Restricted"
    binding.tvSysBattery.setTextColor(
      MaterialColors.getColor(
        root,
        if (state.isBatteryUnrestricted) MaterialR.attr.colorOnPrimaryContainer else MaterialR.attr.colorError,
      ),
    )

    binding.tvSysStandby.text = when {
      state.rootDiagnostics.isStandbyActive && state.rootDiagnostics.isRunInBackgroundAllowed ->
        "Active / Allowed"
      state.rootDiagnostics.isRunInBackgroundAllowed -> "Background Allowed"
      else -> "Not Hardened"
    }

    binding.btnGrantRootHarden.isEnabled = !state.isHardeningInProgress
    binding.btnGrantRootHarden.setText(
      if (state.isHardeningInProgress) R.string.btn_hardening_running else R.string.btn_grant_root_harden,
    )

    isSyncingUi = true
    if (binding.switchAutoRevive.isChecked != state.config.autoReviveEnabled) {
      binding.switchAutoRevive.isChecked = state.config.autoReviveEnabled
    }
    isSyncingUi = false

    binding.tvAutoReviveCount.text =
      if (state.autoReviveCount > 0) {
        "${getString(R.string.auto_revive_desc)} (Revived ${state.autoReviveCount}x)"
      } else {
        getString(R.string.auto_revive_desc)
      }

    binding.tvConsoleTitle.text = "System Console (${state.logs.size})"
    if (state.logs.isEmpty()) {
      binding.tvConsoleEmpty.visibility = View.VISIBLE
      binding.recyclerConsoleLogs.visibility = View.GONE
    } else {
      binding.tvConsoleEmpty.visibility = View.GONE
      binding.recyclerConsoleLogs.visibility = View.VISIBLE
      logAdapter.submitList(state.logs)
    }
  }

  override fun onDestroyView() {
    super.onDestroyView()
    _binding = null
  }
}
