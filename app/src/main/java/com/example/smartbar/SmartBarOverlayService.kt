package com.example.smartbar

import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.apps.InstalledAppInfo
import com.example.apps.InstalledAppsRepository
import com.example.flashlight.FlashlightController
import com.example.preferences.ShakePreferencesStore
import com.example.preferences.VoicePreset
import com.example.voice.VoiceEngineBus
import com.example.voice.VoiceMixerService
import com.google.android.material.color.DynamicColors
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class SmartBarOverlayService : Service() {

  private lateinit var windowManager: WindowManager
  private lateinit var themedInflater: LayoutInflater
  private lateinit var prefsStore: ShakePreferencesStore
  private lateinit var appsRepo: InstalledAppsRepository
  private lateinit var flashlight: FlashlightController

  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private var loadAppsJob: Job? = null

  private var drawerView: View? = null
  private var edgeHandleView: View? = null
  private var voicePillView: View? = null

  private var allApps: List<InstalledAppInfo> = emptyList()
  private var localTorchState = false

  override fun onCreate() {
    super.onCreate()
    windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
    val baseThemed = ContextThemeWrapper(this, R.style.Theme_MyApplication)
    val dynamicCtx = DynamicColors.wrapContextIfAvailable(baseThemed)
    themedInflater = LayoutInflater.from(dynamicCtx)
    prefsStore = ShakePreferencesStore(applicationContext)
    appsRepo = InstalledAppsRepository(applicationContext)
    flashlight = FlashlightController(applicationContext)
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    if (!Settings.canDrawOverlays(this)) {
      stopSelf()
      return START_NOT_STICKY
    }

    when (intent?.action) {
      ACTION_SHOW_DRAWER -> showSmartBarDrawer()
      ACTION_HIDE_DRAWER -> removeDrawer()
      ACTION_SYNC_OVERLAYS -> syncEdgeHandleAndVoicePill()
      ACTION_SHOW_VOICE_PILL -> {
        val pkg = intent.getStringExtra(EXTRA_PACKAGE).orEmpty()
        updateVoicePillVisibility(pkg)
      }
      ACTION_STOP_ALL -> {
        removeDrawer()
        removeEdgeHandle()
        removeVoicePill()
        stopSelf()
      }
      else -> syncEdgeHandleAndVoicePill()
    }

    return START_STICKY
  }

  private fun overlayType(): Int {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    } else {
      @Suppress("DEPRECATION")
      WindowManager.LayoutParams.TYPE_PHONE
    }
  }

  private fun syncEdgeHandleAndVoicePill() {
    val cfg = prefsStore.loadConfig()
    if (cfg.smartBarEnabled && cfg.smartBarEdgeHandleEnabled) {
      showEdgeHandle()
    } else {
      removeEdgeHandle()
    }
    updateVoicePillVisibility(VoiceEngineBus.state.value.currentForegroundPackage)
  }

  @SuppressLint("ClickableViewAccessibility")
  private fun showEdgeHandle() {
    if (edgeHandleView != null) return
    val view = themedInflater.inflate(R.layout.overlay_edge_handle, null)
    val params = WindowManager.LayoutParams(
      WindowManager.LayoutParams.WRAP_CONTENT,
      WindowManager.LayoutParams.WRAP_CONTENT,
      overlayType(),
      WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
      PixelFormat.TRANSLUCENT,
    ).apply {
      gravity = Gravity.END or Gravity.CENTER_VERTICAL
      x = 0
      y = 0
    }

    var downX = 0f
    var downY = 0f
    var startY = 0
    var moved = false

    view.setOnTouchListener { _, event ->
      when (event.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
          downX = event.rawX
          downY = event.rawY
          startY = params.y
          moved = false
          true
        }
        MotionEvent.ACTION_MOVE -> {
          val dx = event.rawX - downX
          val dy = event.rawY - downY
          if (abs(dy) > 18f) {
            moved = true
            params.y = (startY + dy).toInt()
            runCatching { windowManager.updateViewLayout(view, params) }
          }
          if (dx < -70f) {
            showSmartBarDrawer()
          }
          true
        }
        MotionEvent.ACTION_UP -> {
          if (!moved && abs(event.rawX - downX) < 32f) {
            showSmartBarDrawer()
          }
          true
        }
        else -> false
      }
    }

    runCatching {
      windowManager.addView(view, params)
      edgeHandleView = view
    }
  }

  private fun removeEdgeHandle() {
    edgeHandleView?.let {
      runCatching { windowManager.removeView(it) }
      edgeHandleView = null
    }
  }

  private fun showSmartBarDrawer() {
    if (drawerView != null) return
    val cfg = prefsStore.loadConfig()
    if (!cfg.smartBarEnabled) return

    val root = themedInflater.inflate(R.layout.overlay_smart_bar, null)
    val params = WindowManager.LayoutParams(
      WindowManager.LayoutParams.MATCH_PARENT,
      WindowManager.LayoutParams.MATCH_PARENT,
      overlayType(),
      WindowManager.LayoutParams.FLAG_DIM_BEHIND,
      PixelFormat.TRANSLUCENT,
    ).apply {
      dimAmount = 0.28f
      softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
    }

    val scrim = root.findViewById<View>(R.id.overlayScrim)
    val card = root.findViewById<View>(R.id.smartBarCard)
    val modePill = root.findViewById<TextView>(R.id.tvSmartModePill)
    val tvAppsCount = root.findViewById<TextView>(R.id.tvSmartAppsCount)
    val btnTorch = root.findViewById<View>(R.id.btnSmartQuickTorch)
    val btnVoice = root.findViewById<View>(R.id.btnSmartQuickVoice)
    val btnRefresh = root.findViewById<View>(R.id.btnSmartRefresh)
    val btnClose = root.findViewById<View>(R.id.btnSmartClose)
    val etSearch = root.findViewById<EditText>(R.id.etSmartSearch)
    val btnClearSearch = root.findViewById<ImageButton>(R.id.btnSmartSearchClear)
    val recycler = root.findViewById<RecyclerView>(R.id.recyclerSmartApps)
    val layoutLoading = root.findViewById<View>(R.id.layoutSmartLoading)
    val tvEmpty = root.findViewById<TextView>(R.id.tvSmartEmpty)

    modePill.text = if (cfg.freeformLaunchEnabled) "Floating Window" else "Standard Window"

    scrim.setOnClickListener { removeDrawer() }
    card.setOnClickListener { /* consume clicks inside card */ }
    btnClose.setOnClickListener { removeDrawer() }

    btnTorch.setOnClickListener {
      val stCfg = prefsStore.loadConfig()
      localTorchState = !localTorchState
      flashlight.setTorchEnabled(localTorchState)
      if (stCfg.enabled) {
        prefsStore.requestSystemTorchToggle()
      }
    }

    btnVoice.setOnClickListener {
      val currentCfg = prefsStore.loadConfig()
      val nextEnabled = !currentCfg.voiceEngineEnabled
      prefsStore.saveConfig(currentCfg.copy(voiceEngineEnabled = nextEnabled))
      val voiceIntent = Intent(this, VoiceMixerService::class.java).apply {
        action = if (nextEnabled) {
          VoiceMixerService.ACTION_START
        } else {
          VoiceMixerService.ACTION_STOP
        }
      }
      runCatching { startService(voiceIntent) }
      removeDrawer()
    }

    val adapter = SmartAppGridAdapter(
      scope = serviceScope,
      getCachedIcon = { pkg -> appsRepo.getCachedIcon(pkg) },
      loadIconAsync = { pkg -> appsRepo.loadAppIconAsync(pkg) },
      onAppClick = { app ->
        val latestCfg = prefsStore.loadConfig()
        removeDrawer()
        FloatingAppLauncher.launchApp(
          context = applicationContext,
          packageName = app.packageName,
          asFloatingWindow = latestCfg.freeformLaunchEnabled,
        )
      },
    )

    recycler.layoutManager = GridLayoutManager(root.context, 4)
    recycler.setHasFixedSize(true)
    recycler.setItemViewCacheSize(24)
    recycler.adapter = adapter

    fun applySmartFilter(query: String) {
      val q = query.trim().lowercase()
      btnClearSearch.visibility = if (q.isEmpty()) View.GONE else View.VISIBLE
      val filtered = if (q.isEmpty()) {
        allApps
      } else {
        allApps.filter { it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q) }
      }
      adapter.submitApps(filtered)
      tvEmpty.visibility = if (allApps.isNotEmpty() && filtered.isEmpty()) View.VISIBLE else View.GONE
      tvAppsCount.text = if (q.isEmpty()) {
        "${allApps.size} installed apps • Tap to float"
      } else {
        "${filtered.size} matching apps"
      }
    }

    fun loadDrawerApps(forceRefresh: Boolean) {
      layoutLoading.visibility = View.VISIBLE
      recycler.visibility = View.INVISIBLE
      tvEmpty.visibility = View.GONE
      tvAppsCount.setText(R.string.smart_bar_loading_apps)

      loadAppsJob?.cancel()
      loadAppsJob = serviceScope.launch {
        val apps = appsRepo.getLaunchableApps(forceRefresh)
        allApps = apps
        layoutLoading.visibility = View.GONE
        recycler.visibility = View.VISIBLE
        applySmartFilter(etSearch.text?.toString().orEmpty())
      }
    }

    btnRefresh.setOnClickListener { loadDrawerApps(forceRefresh = true) }
    btnClearSearch.setOnClickListener { etSearch.setText("") }

    etSearch.addTextChangedListener(object : TextWatcher {
      override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
      override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
        applySmartFilter(s?.toString().orEmpty())
      }
      override fun afterTextChanged(s: Editable?) = Unit
    })

    runCatching {
      windowManager.addView(root, params)
      drawerView = root
      card.alpha = 0f
      card.scaleX = 0.94f
      card.scaleY = 0.94f
      card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(160L).start()
    }

    loadDrawerApps(forceRefresh = false)
  }

  private fun removeDrawer() {
    loadAppsJob?.cancel()
    drawerView?.let {
      runCatching { windowManager.removeView(it) }
      drawerView = null
    }
  }

  @SuppressLint("ClickableViewAccessibility")
  private fun updateVoicePillVisibility(foregroundPkg: String) {
    val cfg = prefsStore.loadConfig()
    val shouldShow = cfg.showFloatingVoicePill &&
      foregroundPkg.isNotBlank() &&
      cfg.selectedAppPackages.contains(foregroundPkg)

    if (!shouldShow) {
      removeVoicePill()
      return
    }

    val existing = voicePillView
    if (existing != null) {
      bindVoicePillLabels(existing)
      return
    }

    val pill = themedInflater.inflate(R.layout.overlay_voice_pill, null)
    val params = WindowManager.LayoutParams(
      WindowManager.LayoutParams.WRAP_CONTENT,
      WindowManager.LayoutParams.WRAP_CONTENT,
      overlayType(),
      WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
      PixelFormat.TRANSLUCENT,
    ).apply {
      gravity = Gravity.TOP or Gravity.START
      x = 36
      y = 180
    }

    var startX = 0
    var startY = 0
    var downX = 0f
    var downY = 0f
    pill.setOnTouchListener { _, event ->
      when (event.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
          startX = params.x
          startY = params.y
          downX = event.rawX
          downY = event.rawY
          false
        }
        MotionEvent.ACTION_MOVE -> {
          val dx = event.rawX - downX
          val dy = event.rawY - downY
          if (abs(dx) > 12f || abs(dy) > 12f) {
            params.x = (startX + dx).toInt()
            params.y = (startY + dy).toInt()
            runCatching { windowManager.updateViewLayout(pill, params) }
            true
          } else {
            false
          }
        }
        else -> false
      }
    }

    pill.findViewById<TextView>(R.id.tvPillPreset).setOnClickListener {
      val current = prefsStore.loadConfig()
      val entries = VoicePreset.entries
      val next = entries[(entries.indexOf(current.voicePreset) + 1) % entries.size]
      prefsStore.saveConfig(current.copy(voicePreset = next, pitchFactor = next.defaultPitch, voiceEngineEnabled = true))
      bindVoicePillLabels(pill)
    }

    pill.findViewById<TextView>(R.id.btnPillMixToggle).setOnClickListener {
      val current = prefsStore.loadConfig()
      prefsStore.saveConfig(current.copy(mixBackgroundAudio = !current.mixBackgroundAudio))
      bindVoicePillLabels(pill)
    }

    pill.findViewById<ImageButton>(R.id.btnPillSmartBar).setOnClickListener {
      showSmartBarDrawer()
    }

    bindVoicePillLabels(pill)
    runCatching {
      windowManager.addView(pill, params)
      voicePillView = pill
    }
  }

  private fun bindVoicePillLabels(pill: View) {
    val cfg = prefsStore.loadConfig()
    pill.findViewById<TextView>(R.id.tvPillPreset).text = cfg.voicePreset.label
    pill.findViewById<TextView>(R.id.btnPillMixToggle).text =
      if (cfg.mixBackgroundAudio) "Mic+Vid: ON" else "Mic Only"
  }

  private fun removeVoicePill() {
    voicePillView?.let {
      runCatching { windowManager.removeView(it) }
      voicePillView = null
    }
  }

  override fun onDestroy() {
    removeDrawer()
    removeEdgeHandle()
    removeVoicePill()
    serviceScope.cancel()
    super.onDestroy()
  }

  override fun onBind(intent: Intent?): IBinder? = null

  private class SmartAppGridAdapter(
    private val scope: CoroutineScope,
    private val getCachedIcon: (String) -> Drawable?,
    private val loadIconAsync: suspend (String) -> Drawable?,
    private val onAppClick: (InstalledAppInfo) -> Unit,
  ) : RecyclerView.Adapter<SmartAppGridAdapter.VH>() {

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

  companion object {
    const val ACTION_SHOW_DRAWER = "com.example.smartbar.ACTION_SHOW_DRAWER"
    const val ACTION_HIDE_DRAWER = "com.example.smartbar.ACTION_HIDE_DRAWER"
    const val ACTION_SYNC_OVERLAYS = "com.example.smartbar.ACTION_SYNC_OVERLAYS"
    const val ACTION_SHOW_VOICE_PILL = "com.example.smartbar.ACTION_SHOW_VOICE_PILL"
    const val ACTION_STOP_ALL = "com.example.smartbar.ACTION_STOP_ALL"
    const val EXTRA_PACKAGE = "extra_package"
  }
}
