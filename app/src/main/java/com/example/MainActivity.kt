package com.example

import android.content.res.ColorStateList
import android.os.Bundle
import android.view.View
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.databinding.ActivityMainBinding
import com.example.root.RootStatus
import com.example.ui.CalibrateFragment
import com.example.ui.MonitorFragment
import com.example.ui.ShakeTorchViewModel
import com.example.ui.SmartBarFragment
import com.example.ui.SystemFragment
import com.example.ui.ViewAnimations
import com.example.ui.VoiceMixFragment
import com.google.android.material.R as MaterialR
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

  private lateinit var binding: ActivityMainBinding
  private val viewModel: ShakeTorchViewModel by viewModels()

  private var currentTabId: Int = R.id.nav_monitor

  override fun onCreate(savedInstanceState: Bundle?) {
    enableEdgeToEdge()
    super.onCreate(savedInstanceState)
    binding = ActivityMainBinding.inflate(layoutInflater)
    setContentView(binding.root)

    if (savedInstanceState != null) {
      currentTabId = savedInstanceState.getInt(KEY_CURRENT_TAB, R.id.nav_monitor)
    }

    setupWindowInsets()
    setupHeaderActions()
    setupNavigation()
    setupBackHandling()
    observeGlobalState()

    selectTab(currentTabId, forceCommit = true)
  }

  override fun onSaveInstanceState(outState: Bundle) {
    super.onSaveInstanceState(outState)
    outState.putInt(KEY_CURRENT_TAB, currentTabId)
  }

  override fun onResume() {
    super.onResume()
    viewModel.onAppResumed()
  }

  override fun onPause() {
    super.onPause()
    viewModel.onAppPaused()
  }

  fun navigateToTab(tabId: Int) {
    binding.bottomNav?.selectedItemId = tabId
    binding.navRail?.selectedItemId = tabId
    selectTab(tabId)
  }

  private fun setupWindowInsets() {
    ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { _, insets ->
      val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
      binding.topHeaderBar.updatePadding(
        top = bars.top + dpToPx(10),
      )
      binding.bottomNav?.updatePadding(bottom = bars.bottom)
      binding.navRail?.updatePadding(top = bars.top, bottom = bars.bottom)
      insets
    }
  }

  private fun setupHeaderActions() {
    ViewAnimations.attachPressFeedback(binding.btnHeaderReset)
    binding.btnHeaderReset.setOnClickListener {
      MaterialAlertDialogBuilder(this)
        .setTitle(R.string.dialog_reset_title)
        .setMessage(R.string.dialog_reset_message)
        .setNegativeButton(R.string.action_cancel, null)
        .setPositiveButton(R.string.action_reset) { _, _ ->
          viewModel.resetAllDefaults()
        }
        .show()
    }

    binding.btnTopRecheck.setOnClickListener {
      viewModel.refreshSystemStatus(forceRootCheck = true)
    }

    binding.btnTopReboot.setOnClickListener {
      MaterialAlertDialogBuilder(this)
        .setTitle(R.string.dialog_reboot_title)
        .setMessage(R.string.dialog_reboot_message)
        .setNegativeButton(R.string.action_cancel, null)
        .setPositiveButton(R.string.btn_reboot_now) { _, _ ->
          viewModel.rebootDevice()
        }
        .show()
    }
  }

  private fun setupNavigation() {
    binding.bottomNav?.selectedItemId = currentTabId
    binding.bottomNav?.setOnItemSelectedListener { item ->
      selectTab(item.itemId)
      true
    }
    binding.navRail?.selectedItemId = currentTabId
    binding.navRail?.setOnItemSelectedListener { item ->
      selectTab(item.itemId)
      true
    }
  }

  private fun setupBackHandling() {
    onBackPressedDispatcher.addCallback(
      this,
      object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
          if (currentTabId != R.id.nav_monitor) {
            navigateToTab(R.id.nav_monitor)
          } else {
            isEnabled = false
            onBackPressedDispatcher.onBackPressed()
          }
        }
      },
    )
  }

  private fun selectTab(tabId: Int, forceCommit: Boolean = false) {
    if (!forceCommit && currentTabId == tabId) return
    currentTabId = tabId

    binding.tvAppSubtitle.setText(
      when (tabId) {
        R.id.nav_calibrate -> R.string.nav_calibrate
        R.id.nav_smart_bar -> R.string.nav_smart_bar
        R.id.nav_voice_mix -> R.string.nav_voice_mix
        R.id.nav_system -> R.string.nav_system
        else -> R.string.nav_monitor
      },
    )

    viewModel.setLiveTelemetryTabActive(tabId == R.id.nav_calibrate)

    val tag = tabTag(tabId)
    val fm = supportFragmentManager
    val tx = fm.beginTransaction()
      .setCustomAnimations(android.R.anim.fade_in, android.R.anim.fade_out)

    for (frag in fm.fragments) {
      if (frag.tag != tag && frag.isAdded && !frag.isHidden) {
        tx.hide(frag)
      }
    }

    var target: Fragment? = fm.findFragmentByTag(tag)
    if (target == null) {
      target = createFragmentForTab(tabId)
      tx.add(R.id.fragmentContainer, target, tag)
    } else {
      tx.show(target)
    }
    tx.commit()
  }

  private fun createFragmentForTab(tabId: Int): Fragment {
    return when (tabId) {
      R.id.nav_calibrate -> CalibrateFragment()
      R.id.nav_smart_bar -> SmartBarFragment()
      R.id.nav_voice_mix -> VoiceMixFragment()
      R.id.nav_system -> SystemFragment()
      else -> MonitorFragment()
    }
  }

  private fun tabTag(tabId: Int): String {
    return when (tabId) {
      R.id.nav_calibrate -> "tab_calibrate"
      R.id.nav_smart_bar -> "tab_smart_bar"
      R.id.nav_voice_mix -> "tab_voice_mix"
      R.id.nav_system -> "tab_system"
      else -> "tab_monitor"
    }
  }

  private fun observeGlobalState() {
    lifecycleScope.launch {
      repeatOnLifecycle(Lifecycle.State.STARTED) {
        viewModel.uiState.collect { state ->
          val pill = binding.tvTopStatusPill
          when {
            state.isEngineCheckPending -> {
              pill.setText(R.string.status_lsposed_checking)
              pill.backgroundTintList = ColorStateList.valueOf(
                MaterialColors.getColor(pill, MaterialR.attr.colorSurfaceContainerHigh),
              )
              pill.setTextColor(
                MaterialColors.getColor(pill, MaterialR.attr.colorOnSurfaceVariant),
              )
              binding.cardTopWrongBanner.visibility = View.GONE
            }
            state.isFullyOperational -> {
              pill.setText(R.string.status_lsposed_active)
              pill.backgroundTintList = ColorStateList.valueOf(
                MaterialColors.getColor(pill, MaterialR.attr.colorPrimaryContainer),
              )
              pill.setTextColor(
                MaterialColors.getColor(pill, MaterialR.attr.colorOnPrimaryContainer),
              )
              binding.cardTopWrongBanner.visibility = View.GONE
            }
            else -> {
              pill.setText(R.string.status_lsposed_wrong)
              pill.backgroundTintList = ColorStateList.valueOf(
                MaterialColors.getColor(pill, MaterialR.attr.colorErrorContainer),
              )
              pill.setTextColor(
                MaterialColors.getColor(pill, MaterialR.attr.colorOnErrorContainer),
              )
              binding.cardTopWrongBanner.visibility = View.VISIBLE
              binding.tvTopWrongTitle.setText(
                if (state.isRebootRequired) R.string.banner_wrong_reboot_title else R.string.banner_wrong_setup_title,
              )
              binding.tvTopWrongBody.setText(
                if (state.isRebootRequired) R.string.banner_wrong_reboot_body else R.string.banner_wrong_setup_body,
              )
              binding.btnTopReboot.visibility =
                if (state.rootStatus == RootStatus.GRANTED) View.VISIBLE else View.GONE
            }
          }

          val msg = state.statusBannerMessage
          if (!msg.isNullOrBlank()) {
            Snackbar.make(binding.rootContainer, msg, Snackbar.LENGTH_SHORT)
              .setAnchorView(binding.bottomNav)
              .show()
            viewModel.clearBanner()
          }
        }
      }
    }
  }

  private fun dpToPx(dp: Int): Int {
    return (dp * resources.displayMetrics.density).toInt()
  }

  companion object {
    private const val KEY_CURRENT_TAB = "current_tab_id"
  }
}
