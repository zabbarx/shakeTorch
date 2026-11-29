package com.example.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.apps.InstalledAppInfo
import com.example.databinding.FragmentVoiceMixBinding
import com.example.preferences.ShakeConfig
import com.example.preferences.VoicePreset
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class VoiceMixFragment : Fragment() {

  private var _binding: FragmentVoiceMixBinding? = null
  private val binding get() = _binding!!
  private val viewModel: ShakeTorchViewModel by activityViewModels()

  private var isSyncingUi = false
  private var pendingActionAfterMicPerm: (() -> Unit)? = null

  private val requestMicPerm =
    registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
      if (granted) {
        pendingActionAfterMicPerm?.invoke()
      }
      pendingActionAfterMicPerm = null
    }

  override fun onCreateView(
    inflater: LayoutInflater,
    container: ViewGroup?,
    savedInstanceState: Bundle?,
  ): View {
    _binding = FragmentVoiceMixBinding.inflate(inflater, container, false)
    return binding.root
  }

  override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
    super.onViewCreated(view, savedInstanceState)

    ViewAnimations.attachPressFeedback(binding.btnToggleVoiceMixer)
    ViewAnimations.attachPressFeedback(binding.btnPreviewRecordPlay)
    ViewAnimations.attachPressFeedback(binding.btnChooseSelectedApps)
    ViewAnimations.attachPressFeedback(binding.btnResetVoice)

    setupControls()

    viewLifecycleOwner.lifecycleScope.launch {
      viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
        launch {
          viewModel.uiState.collect { snapshot ->
            renderConfig(snapshot.config)
          }
        }
        launch {
          viewModel.voiceStateFlow.collect { voiceState ->
            val cfgArmed = viewModel.uiState.value.config.voiceEngineEnabled
            val isArmed = cfgArmed || voiceState.isRunning
            binding.tvVoiceEngineStatus.text = "Status: ${voiceState.activeStatusLabel}"
            binding.btnToggleVoiceMixer.setText(
              if (isArmed) R.string.btn_stop_voice_mix else R.string.btn_start_voice_mix,
            )

            val previewBusy = voiceState.isPreviewRecording || voiceState.isPreviewPlaying
            binding.progressVoicePreview.visibility = if (previewBusy) View.VISIBLE else View.GONE
            binding.progressVoicePreview.setProgressCompat(
              (voiceState.previewProgress * 100f).roundToInt().coerceIn(0, 100),
              true,
            )
            binding.btnPreviewRecordPlay.setText(
              if (previewBusy) R.string.btn_preview_stop else R.string.btn_preview_record_play,
            )

            binding.progressMicLevel.setProgressCompat((voiceState.micLevel * 100f).roundToInt().coerceIn(0, 100), true)
            binding.progressMediaLevel.setProgressCompat((voiceState.mediaLevel * 100f).roundToInt().coerceIn(0, 100), true)
            binding.progressMixedLevel.setProgressCompat((voiceState.mixedLevel * 100f).roundToInt().coerceIn(0, 100), true)
          }
        }
      }
    }
  }

  private fun setupControls() {
    binding.btnToggleVoiceMixer.setOnClickListener {
      val currentlyArmed = viewModel.uiState.value.config.voiceEngineEnabled ||
        viewModel.voiceStateFlow.value.isRunning
      if (currentlyArmed) {
        viewModel.stopVoiceMixerService()
      } else {
        viewModel.startVoiceMixerService()
      }
    }

    binding.btnPreviewRecordPlay.setOnClickListener {
      val st = viewModel.voiceStateFlow.value
      if (st.isPreviewRecording || st.isPreviewPlaying) {
        viewModel.stopVoicePreview()
      } else {
        ensureMicPermissionThen {
          viewModel.toggleVoicePreviewRecordPlay()
        }
      }
    }

    binding.chipGroupVoicePreset.setOnCheckedStateChangeListener { _, checkedIds ->
      if (isSyncingUi || checkedIds.isEmpty()) return@setOnCheckedStateChangeListener
      val preset = when (checkedIds.first()) {
        R.id.chipPresetDeep -> VoicePreset.DEEP
        R.id.chipPresetHigh -> VoicePreset.HIGH
        R.id.chipPresetChipmunk -> VoicePreset.CHIPMUNK
        R.id.chipPresetRobot -> VoicePreset.ROBOT
        R.id.chipPresetStudio -> VoicePreset.STUDIO
        R.id.chipPresetEcho -> VoicePreset.ECHO
        R.id.chipPresetMonster -> VoicePreset.MONSTER
        else -> VoicePreset.NORMAL
      }
      viewModel.updateConfig {
        it.copy(
          voicePreset = preset,
          pitchFactor = preset.defaultPitch,
          echoAmount = preset.echoMix,
        )
      }
    }

    binding.sliderPitch.addOnChangeListener { _, value, fromUser ->
      val p = ((value * 20f).roundToInt() / 20f).coerceIn(0.5f, 2.0f)
      binding.tvPitchValue.text = String.format(Locale.US, "%.2fx", p)
      if (fromUser && !isSyncingUi) {
        viewModel.updateConfig { it.copy(pitchFactor = p) }
      }
    }

    binding.sliderMicGain.addOnChangeListener { _, value, fromUser ->
      val g = ((value * 20f).roundToInt() / 20f).coerceIn(0f, 2f)
      binding.tvMicGainValue.text = "${(g * 100f).roundToInt()}%"
      if (fromUser && !isSyncingUi) {
        viewModel.updateConfig { it.copy(micGain = g) }
      }
    }

    binding.sliderMediaVolume.addOnChangeListener { _, value, fromUser ->
      val v = ((value * 20f).roundToInt() / 20f).coerceIn(0f, 2f)
      binding.tvMediaVolValue.text = "${(v * 100f).roundToInt()}%"
      if (fromUser && !isSyncingUi) {
        viewModel.updateConfig { it.copy(mediaMixVolume = v) }
      }
    }

    binding.sliderEcho.addOnChangeListener { _, value, fromUser ->
      val e = ((value * 20f).roundToInt() / 20f).coerceIn(0f, 0.85f)
      binding.tvEchoValue.text = "${(e * 100f).roundToInt()}%"
      if (fromUser && !isSyncingUi) {
        viewModel.updateConfig { it.copy(echoAmount = e) }
      }
    }

    binding.switchMixBackgroundAudio.setOnCheckedChangeListener { _, isChecked ->
      if (!isSyncingUi) viewModel.updateConfig { it.copy(mixBackgroundAudio = isChecked) }
    }
    binding.switchOnlySelectedApps.setOnCheckedChangeListener { _, isChecked ->
      if (!isSyncingUi) viewModel.updateConfig { it.copy(onlyInSelectedApps = isChecked) }
    }
    binding.switchFloatingVoicePill.setOnCheckedChangeListener { _, isChecked ->
      if (!isSyncingUi) viewModel.updateConfig { it.copy(showFloatingVoicePill = isChecked) }
    }
    binding.switchMonitorLocally.setOnCheckedChangeListener { _, isChecked ->
      if (isSyncingUi) return@setOnCheckedChangeListener
      if (isChecked) {
        ensureMicPermissionThen {
          viewModel.updateConfig { it.copy(monitorAudioLocally = true) }
          if (!viewModel.voiceStateFlow.value.isRunning) {
            viewModel.startVoiceMixerService()
          }
        }
      } else {
        viewModel.updateConfig { it.copy(monitorAudioLocally = false) }
      }
    }

    binding.btnChooseSelectedApps.setOnClickListener {
      showSelectedAppsPickerDialog()
    }

    binding.btnResetVoice.setOnClickListener {
      MaterialAlertDialogBuilder(requireContext())
        .setTitle(R.string.dialog_reset_title)
        .setMessage(R.string.dialog_reset_message)
        .setNegativeButton(R.string.action_cancel, null)
        .setPositiveButton(R.string.action_reset) { _, _ ->
          viewModel.resetVoiceDefaults()
        }
        .show()
    }
  }

  private fun ensureMicPermissionThen(onGranted: () -> Unit) {
    val ctx = requireContext()
    if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
      onGranted()
    } else {
      pendingActionAfterMicPerm = onGranted
      requestMicPerm.launch(Manifest.permission.RECORD_AUDIO)
    }
  }

  private fun showSelectedAppsPickerDialog() {
    val ctx = requireContext()
    val dialog = BottomSheetDialog(ctx)
    val sheetView = layoutInflater.inflate(R.layout.dialog_selected_apps, null)
    dialog.setContentView(sheetView)

    val etSearch = sheetView.findViewById<EditText>(R.id.etSearchSelectedApps)
    val recycler = sheetView.findViewById<RecyclerView>(R.id.recyclerSelectedApps)
    val layoutLoading = sheetView.findViewById<View>(R.id.layoutSelectedAppsLoading)
    val tvEmpty = sheetView.findViewById<TextView>(R.id.tvSelectedAppsEmpty)
    val tvSheetCount = sheetView.findViewById<TextView>(R.id.tvSelectedSheetCount)
    val btnDone = sheetView.findViewById<MaterialButton>(R.id.btnDoneSelectedApps)

    recycler.layoutManager = LinearLayoutManager(ctx)
    recycler.setHasFixedSize(true)
    recycler.setItemViewCacheSize(20)

    btnDone.setOnClickListener { dialog.dismiss() }

    val adapter = SelectedAppsAdapter(
      scope = viewLifecycleOwner.lifecycleScope,
      getCachedIcon = { pkg -> viewModel.getCachedAppIcon(pkg) },
      loadIconAsync = { pkg -> viewModel.loadAppIconAsync(pkg) },
      isSelected = { pkg -> viewModel.uiState.value.config.selectedAppPackages.contains(pkg) },
      onToggle = { pkg ->
        viewModel.toggleSelectedApp(pkg)
        val n = viewModel.uiState.value.config.selectedAppPackages.size
        tvSheetCount.text = "$n selected app${if (n == 1) "" else "s"} targeted"
      },
    )
    recycler.adapter = adapter

    fun applyFilter(q: String) {
      val clean = q.trim().lowercase()
      val apps = viewModel.installedApps.value
      val filtered = if (clean.isEmpty()) {
        apps
      } else {
        apps.filter { it.label.lowercase().contains(clean) || it.packageName.lowercase().contains(clean) }
      }
      adapter.submitList(filtered)
      val loading = viewModel.isLoadingApps.value
      tvEmpty.visibility = if (!loading && apps.isNotEmpty() && filtered.isEmpty()) View.VISIBLE else View.GONE
    }

    val n = viewModel.uiState.value.config.selectedAppPackages.size
    tvSheetCount.text = "$n selected app${if (n == 1) "" else "s"} targeted"

    val observerJob = viewLifecycleOwner.lifecycleScope.launch {
      launch {
        viewModel.isLoadingApps.collect { loading ->
          layoutLoading.visibility = if (loading) View.VISIBLE else View.GONE
          recycler.visibility = if (loading) View.INVISIBLE else View.VISIBLE
        }
      }
      launch {
        viewModel.installedApps.collect {
          applyFilter(etSearch.text?.toString().orEmpty())
        }
      }
    }

    dialog.setOnDismissListener { observerJob.cancel() }

    etSearch.addTextChangedListener(object : TextWatcher {
      override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
      override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
        applyFilter(s?.toString().orEmpty())
      }
      override fun afterTextChanged(s: Editable?) = Unit
    })

    dialog.show()
  }

  private fun renderConfig(cfg: ShakeConfig) {
    isSyncingUi = true
    try {
      binding.btnToggleVoiceMixer.setText(
        if (cfg.voiceEngineEnabled || viewModel.voiceStateFlow.value.isRunning) {
          R.string.btn_stop_voice_mix
        } else {
          R.string.btn_start_voice_mix
        },
      )

      val presetId = when (cfg.voicePreset) {
        VoicePreset.DEEP -> R.id.chipPresetDeep
        VoicePreset.HIGH -> R.id.chipPresetHigh
        VoicePreset.CHIPMUNK -> R.id.chipPresetChipmunk
        VoicePreset.ROBOT -> R.id.chipPresetRobot
        VoicePreset.STUDIO -> R.id.chipPresetStudio
        VoicePreset.ECHO -> R.id.chipPresetEcho
        VoicePreset.MONSTER -> R.id.chipPresetMonster
        VoicePreset.NORMAL -> R.id.chipPresetNormal
      }
      if (binding.chipGroupVoicePreset.checkedChipId != presetId) {
        binding.chipGroupVoicePreset.check(presetId)
      }

      val pSnapped = ((cfg.pitchFactor * 20f).roundToInt() / 20f).coerceIn(0.5f, 2.0f)
      if (kotlin.math.abs(binding.sliderPitch.value - pSnapped) > 0.01f) {
        binding.sliderPitch.value = pSnapped
      }
      binding.tvPitchValue.text = String.format(Locale.US, "%.2fx", pSnapped)

      val mSnapped = ((cfg.micGain * 20f).roundToInt() / 20f).coerceIn(0f, 2f)
      if (kotlin.math.abs(binding.sliderMicGain.value - mSnapped) > 0.01f) {
        binding.sliderMicGain.value = mSnapped
      }
      binding.tvMicGainValue.text = "${(mSnapped * 100f).roundToInt()}%"

      val vSnapped = ((cfg.mediaMixVolume * 20f).roundToInt() / 20f).coerceIn(0f, 2f)
      if (kotlin.math.abs(binding.sliderMediaVolume.value - vSnapped) > 0.01f) {
        binding.sliderMediaVolume.value = vSnapped
      }
      binding.tvMediaVolValue.text = "${(vSnapped * 100f).roundToInt()}%"

      val eSnapped = ((cfg.echoAmount * 20f).roundToInt() / 20f).coerceIn(0f, 0.85f)
      if (kotlin.math.abs(binding.sliderEcho.value - eSnapped) > 0.01f) {
        binding.sliderEcho.value = eSnapped
      }
      binding.tvEchoValue.text = "${(eSnapped * 100f).roundToInt()}%"

      if (binding.switchMixBackgroundAudio.isChecked != cfg.mixBackgroundAudio) {
        binding.switchMixBackgroundAudio.isChecked = cfg.mixBackgroundAudio
      }
      if (binding.switchOnlySelectedApps.isChecked != cfg.onlyInSelectedApps) {
        binding.switchOnlySelectedApps.isChecked = cfg.onlyInSelectedApps
      }
      if (binding.switchFloatingVoicePill.isChecked != cfg.showFloatingVoicePill) {
        binding.switchFloatingVoicePill.isChecked = cfg.showFloatingVoicePill
      }
      if (binding.switchMonitorLocally.isChecked != cfg.monitorAudioLocally) {
        binding.switchMonitorLocally.isChecked = cfg.monitorAudioLocally
      }

      val count = cfg.selectedAppPackages.size
      binding.tvSelectedAppsSummary.text = if (count == 0) {
        "Selected Apps: None (Applies globally when armed)"
      } else {
        val names = cfg.selectedAppPackages.joinToString(", ") { it.substringAfterLast('.') }
        "Selected Apps ($count): $names"
      }
    } finally {
      isSyncingUi = false
    }
  }

  override fun onDestroyView() {
    super.onDestroyView()
    _binding = null
  }

  private class SelectedAppsAdapter(
    private val scope: CoroutineScope,
    private val getCachedIcon: (String) -> Drawable?,
    private val loadIconAsync: suspend (String) -> Drawable?,
    private val isSelected: (String) -> Boolean,
    private val onToggle: (String) -> Unit,
  ) : RecyclerView.Adapter<SelectedAppsAdapter.VH>() {

    private var items: List<InstalledAppInfo> = emptyList()

    fun submitList(newItems: List<InstalledAppInfo>) {
      items = newItems
      notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
      val v = LayoutInflater.from(parent.context).inflate(R.layout.item_selected_app, parent, false)
      return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
      val item = items[position]
      holder.boundPackage = item.packageName
      holder.iconJob?.cancel()
      holder.name.text = item.label
      holder.pkg.text = item.packageName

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

      holder.check.setOnCheckedChangeListener(null)
      holder.check.isChecked = isSelected(item.packageName)

      val toggleClick = View.OnClickListener {
        onToggle(item.packageName)
        holder.check.isChecked = isSelected(item.packageName)
      }
      holder.itemView.setOnClickListener(toggleClick)
      holder.check.setOnClickListener(toggleClick)
    }

    override fun getItemCount(): Int = items.size

    class VH(view: View) : RecyclerView.ViewHolder(view) {
      val icon: ImageView = view.findViewById(R.id.ivSelAppIcon)
      val name: TextView = view.findViewById(R.id.tvSelAppName)
      val pkg: TextView = view.findViewById(R.id.tvSelAppPackage)
      val check: MaterialCheckBox = view.findViewById(R.id.cbAppSelected)
      var boundPackage: String? = null
      var iconJob: Job? = null
    }
  }
}
