package com.example.ui

import android.content.Intent
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.apps.InstalledAppInfo
import com.example.databinding.FragmentSmartBarBinding
import com.example.preferences.ShakeAction
import com.example.preferences.ShakeConfig
import com.example.smartbar.FloatingAppLauncher
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class SmartBarFragment : Fragment() {

  private var _binding: FragmentSmartBarBinding? = null
  private val binding get() = _binding!!
  private val viewModel: ShakeTorchViewModel by activityViewModels()

  private var isSyncingUi = false
  private var cachedApps: List<InstalledAppInfo> = emptyList()
  private lateinit var appGridAdapter: InTabAppGridAdapter

  override fun onCreateView(
    inflater: LayoutInflater,
    container: ViewGroup?,
    savedInstanceState: Bundle?,
  ): View {
    _binding = FragmentSmartBarBinding.inflate(inflater, container, false)
    return binding.root
  }

  override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
    super.onViewCreated(view, savedInstanceState)

    ViewAnimations.attachPressFeedback(binding.btnOpenSmartBar)

    appGridAdapter = InTabAppGridAdapter(
      scope = viewLifecycleOwner.lifecycleScope,
      getCachedIcon = { pkg -> viewModel.getCachedAppIcon(pkg) },
      loadIconAsync = { pkg -> viewModel.loadAppIconAsync(pkg) },
      onAppClick = { app ->
        val freeform = viewModel.uiState.value.config.freeformLaunchEnabled
        FloatingAppLauncher.launchApp(requireContext(), app.packageName, freeform)
      },
    )
    binding.recyclerInTabApps.layoutManager = GridLayoutManager(requireContext(), 4)
    binding.recyclerInTabApps.setHasFixedSize(true)
    binding.recyclerInTabApps.setItemViewCacheSize(24)
    binding.recyclerInTabApps.adapter = appGridAdapter

    binding.btnRefreshInTabApps.setOnClickListener {
      viewModel.loadInstalledApps(forceRefresh = true)
    }

    binding.btnOpenSmartBar.setOnClickListener {
      if (viewModel.hasOverlayPermission()) {
        viewModel.openSmartBarDrawer()
      } else {
        requestOverlayPermission()
      }
    }

    binding.switchSmartBarEnabled.setOnCheckedChangeListener { _, isChecked ->
      if (!isSyncingUi) viewModel.updateConfig { it.copy(smartBarEnabled = isChecked) }
    }
    binding.switchFourFingerGesture.setOnCheckedChangeListener { _, isChecked ->
      if (!isSyncingUi) viewModel.updateConfig { it.copy(fourFingerGestureEnabled = isChecked) }
    }
    binding.switchFreeformLaunch.setOnCheckedChangeListener { _, isChecked ->
      if (!isSyncingUi) viewModel.updateConfig { it.copy(freeformLaunchEnabled = isChecked) }
    }
    binding.switchEdgeHandle.setOnCheckedChangeListener { _, isChecked ->
      if (!isSyncingUi) {
        if (isChecked && !viewModel.hasOverlayPermission()) {
          requestOverlayPermission()
        }
        viewModel.updateConfig { it.copy(smartBarEdgeHandleEnabled = isChecked) }
      }
    }

    binding.chipGroupShakeAction.setOnCheckedStateChangeListener { _, checkedIds ->
      if (isSyncingUi || checkedIds.isEmpty()) return@setOnCheckedStateChangeListener
      val action = when (checkedIds.first()) {
        R.id.chipActionSmartBar -> ShakeAction.OPEN_SMART_BAR
        R.id.chipActionVoiceMix -> ShakeAction.TOGGLE_VOICE_MIX
        else -> ShakeAction.TOGGLE_TORCH
      }
      viewModel.updateConfig { it.copy(shakeAction = action) }
    }

    binding.sliderStrobeHz.addOnChangeListener { _, value, fromUser ->
      val hz = value.roundToInt().coerceIn(2, 16)
      binding.tvStrobeHzValue.text = "$hz Hz"
      if (fromUser && !isSyncingUi) {
        viewModel.updateConfig { it.copy(strobeHz = hz) }
      }
    }

    binding.etQuickAppSearch.addTextChangedListener(object : TextWatcher {
      override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
      override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
        filterApps(s?.toString().orEmpty())
      }
      override fun afterTextChanged(s: Editable?) = Unit
    })

    viewLifecycleOwner.lifecycleScope.launch {
      viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
        launch {
          viewModel.uiState.collect { snapshot ->
            renderConfig(snapshot.config)
          }
        }
        launch {
          viewModel.isLoadingApps.collect { loading ->
            binding.layoutInTabAppsLoading.visibility = if (loading) View.VISIBLE else View.GONE
            binding.recyclerInTabApps.visibility = if (loading) View.INVISIBLE else View.VISIBLE
            if (loading) {
              binding.tvInTabAppsEmpty.visibility = View.GONE
              binding.tvInTabAppsCount.setText(R.string.smart_bar_loading_apps)
            }
          }
        }
        launch {
          viewModel.installedApps.collect { apps ->
            cachedApps = apps
            filterApps(binding.etQuickAppSearch.text?.toString().orEmpty())
          }
        }
      }
    }
  }

  override fun onResume() {
    super.onResume()
    updateOverlayStatusBanner()
  }

  private fun updateOverlayStatusBanner() {
    val hasOverlay = viewModel.hasOverlayPermission()
    binding.tvOverlayStatusPill.text = if (hasOverlay) {
      "Overlay Permission: Granted (Ready)"
    } else {
      "Overlay Permission: Tap button to grant"
    }
    binding.btnOpenSmartBar.setText(
      if (hasOverlay) R.string.btn_open_smart_bar else R.string.btn_grant_overlay,
    )
  }

  private fun requestOverlayPermission() {
    val intent = Intent(
      Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
      Uri.parse("package:${requireContext().packageName}"),
    )
    runCatching { startActivity(intent) }
  }

  private fun filterApps(query: String) {
    val q = query.trim().lowercase()
    val filtered = if (q.isEmpty()) {
      cachedApps
    } else {
      cachedApps.filter { it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q) }
    }
    appGridAdapter.submitApps(filtered)
    val loading = viewModel.isLoadingApps.value
    binding.tvInTabAppsEmpty.visibility =
      if (!loading && cachedApps.isNotEmpty() && filtered.isEmpty()) View.VISIBLE else View.GONE
    if (!loading) {
      binding.tvInTabAppsCount.text = if (q.isEmpty()) {
        "${cachedApps.size} apps • Tap any app to float"
      } else {
        "${filtered.size} matching apps"
      }
    }
  }

  private fun renderConfig(cfg: ShakeConfig) {
    updateOverlayStatusBanner()
    isSyncingUi = true
    try {
      if (binding.switchSmartBarEnabled.isChecked != cfg.smartBarEnabled) {
        binding.switchSmartBarEnabled.isChecked = cfg.smartBarEnabled
      }
      if (binding.switchFourFingerGesture.isChecked != cfg.fourFingerGestureEnabled) {
        binding.switchFourFingerGesture.isChecked = cfg.fourFingerGestureEnabled
      }
      if (binding.switchFreeformLaunch.isChecked != cfg.freeformLaunchEnabled) {
        binding.switchFreeformLaunch.isChecked = cfg.freeformLaunchEnabled
      }
      if (binding.switchEdgeHandle.isChecked != cfg.smartBarEdgeHandleEnabled) {
        binding.switchEdgeHandle.isChecked = cfg.smartBarEdgeHandleEnabled
      }

      val targetActionChip = when (cfg.shakeAction) {
        ShakeAction.OPEN_SMART_BAR -> R.id.chipActionSmartBar
        ShakeAction.TOGGLE_VOICE_MIX -> R.id.chipActionVoiceMix
        ShakeAction.TOGGLE_TORCH -> R.id.chipActionTorch
      }
      if (binding.chipGroupShakeAction.checkedChipId != targetActionChip) {
        binding.chipGroupShakeAction.check(targetActionChip)
      }

      val hzFloat = cfg.strobeHz.toFloat().coerceIn(2f, 16f)
      if (kotlin.math.abs(binding.sliderStrobeHz.value - hzFloat) > 0.1f) {
        binding.sliderStrobeHz.value = hzFloat
      }
      binding.tvStrobeHzValue.text = "${cfg.strobeHz} Hz"
    } finally {
      isSyncingUi = false
    }
  }

  override fun onDestroyView() {
    super.onDestroyView()
    _binding = null
  }

  private class InTabAppGridAdapter(
    private val scope: CoroutineScope,
    private val getCachedIcon: (String) -> Drawable?,
    private val loadIconAsync: suspend (String) -> Drawable?,
    private val onAppClick: (InstalledAppInfo) -> Unit,
  ) : RecyclerView.Adapter<InTabAppGridAdapter.VH>() {

    private var items: List<InstalledAppInfo> = emptyList()

    fun submitApps(newItems: List<InstalledAppInfo>) {
      items = newItems
      notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
      val v = LayoutInflater.from(parent.context).inflate(R.layout.item_smart_app, parent, false)
      return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
      val item = items[position]
      holder.boundPackage = item.packageName
      holder.iconJob?.cancel()
      holder.label.text = item.label

      val cached = getCachedIcon(item.packageName)
      if (cached != null) {
        holder.icon.setImageDrawable(cached)
      } else {
        holder.icon.setImageResource(R.drawable.ic_smart_apps)
        holder.iconJob = scope.launch {
          val loaded = loadIconAsync(item.packageName)
          if (holder.boundPackage == item.packageName && loaded != null) {
            holder.icon.setImageDrawable(loaded)
          }
        }
      }
      holder.itemView.setOnClickListener { onAppClick(item) }
    }

    override fun getItemCount(): Int = items.size

    class VH(view: View) : RecyclerView.ViewHolder(view) {
      val icon: ImageView = view.findViewById(R.id.ivAppIcon)
      val label: TextView = view.findViewById(R.id.tvAppLabel)
      var boundPackage: String? = null
      var iconJob: Job? = null
    }
  }
}
