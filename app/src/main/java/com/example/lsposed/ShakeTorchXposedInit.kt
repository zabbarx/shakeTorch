package com.example.lsposed

import android.annotation.SuppressLint
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import com.example.BuildConfig
import com.example.preferences.ShakeConfig
import com.example.voice.VoiceDspProcessor
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

class ShakeTorchXposedInit : IXposedHookLoadPackage {

  private val initialized = AtomicBoolean(false)
  @Volatile private var engine: SystemShakeEngine? = null

  private var fourFingerDownX = 0f
  private var fourFingerDownY = 0f
  private var fourFingerTracking = false

  // App-process live config & audio bridge state
  @Volatile private var liveAppConfig: ShakeConfig = ShakeConfig()
  @Volatile private var lastConfigReloadMs = 0L
  private val appReceiverRegistered = AtomicBoolean(false)
  @Volatile private var cachedXPrefs: XSharedPreferences? = null

  override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
    when (lpparam.packageName) {
      BuildConfig.APPLICATION_ID -> hookSelfStatus(lpparam)
      "android" -> hookSystemFramework(lpparam)
      else -> hookAppAudioBridge(lpparam)
    }
  }

  private fun hookSelfStatus(lpparam: XC_LoadPackage.LoadPackageParam) {
    runCatching {
      val bridgeClass = XposedHelpers.findClassIfExists(
        ModuleBridge::class.java.name,
        lpparam.classLoader,
      ) ?: return

      XposedHelpers.findAndHookMethod(
        bridgeClass,
        "isModuleActive",
        XC_MethodReplacement.returnConstant(true),
      )
      XposedHelpers.findAndHookMethod(
        bridgeClass,
        "getHookStatus",
        XC_MethodReplacement.returnConstant("LSPosed Active • system_server Hooked"),
      )
    }.onFailure {
      XposedBridge.log("ShakeTorch: Failed self-hook: ${it.message}")
    }
  }

  private fun hookSystemFramework(lpparam: XC_LoadPackage.LoadPackageParam) {
    val amsClass = XposedHelpers.findClassIfExists(
      "com.android.server.am.ActivityManagerService",
      lpparam.classLoader,
    )
    if (amsClass == null) {
      XposedBridge.log("ShakeTorch: ActivityManagerService not found in android scope")
      return
    }

    XposedBridge.hookAllMethods(
      amsClass,
      "systemReady",
      object : XC_MethodHook() {
        override fun afterHookedMethod(param: MethodHookParam) {
          if (!initialized.compareAndSet(false, true)) return
          runCatching {
            val systemContext = XposedHelpers.getObjectField(param.thisObject, "mContext") as Context
            val shakeEngine = SystemShakeEngine(systemContext)
            shakeEngine.start()
            engine = shakeEngine
            ensurePowerSaveWhitelist(lpparam.classLoader)
          }.onFailure { err ->
            initialized.set(false)
            XposedBridge.log("ShakeTorch: systemReady init error: ${err.message}")
          }
        }
      },
    )

    val forceStopHook = object : XC_MethodHook() {
      override fun afterHookedMethod(param: MethodHookParam) {
        val targetPkg = param.args.firstOrNull() as? String ?: return
        if (targetPkg != BuildConfig.APPLICATION_ID) return
        val currentEngine = engine ?: return
        if (!currentEngine.config.autoReviveEnabled) return

        val userId = (param.args.getOrNull(1) as? Int) ?: 0
        val sysContext = runCatching {
          XposedHelpers.getObjectField(param.thisObject, "mContext") as? Context
        }.getOrNull() ?: return

        Handler(Looper.getMainLooper()).postDelayed({
          reviveCompanionPackage(sysContext, targetPkg, userId, currentEngine)
        }, 900L)
      }
    }

    runCatching { XposedBridge.hookAllMethods(amsClass, "forceStopPackage", forceStopHook) }
    runCatching { XposedBridge.hookAllMethods(amsClass, "forceStopPackageWithMode", forceStopHook) }

    hookDeviceIdleController(lpparam.classLoader)
    hookGlobalFourFingerGesture(lpparam.classLoader)
    hookForegroundFocusTracker(lpparam.classLoader)
    hookFreeformResizeability(lpparam.classLoader)
    hookMediaFocusIsolation(lpparam.classLoader)
  }

  /**
   * Prevents games / target apps from stealing audio focus and pausing YouTube or background
   * videos whenever Voice + Video Dual Mix is active.
   */
  private fun hookMediaFocusIsolation(classLoader: ClassLoader) {
    val mfcClass = XposedHelpers.findClassIfExists(
      "com.android.server.audio.MediaFocusControl",
      classLoader,
    ) ?: return

    runCatching {
      XposedBridge.hookAllMethods(
        mfcClass,
        "propagateFocusLossFromGain_syncAf",
        object : XC_MethodHook() {
          override fun beforeHookedMethod(param: MethodHookParam) {
            val currentEngine = engine ?: return
            val cfg = currentEngine.config
            if (cfg.voiceEngineEnabled && cfg.mixBackgroundAudio) {
              // Suppress sending AUDIOFOCUS_LOSS / LOSS_TRANSIENT to background media players
              param.result = null
            }
          }
        },
      )
    }
  }

  private fun hookFreeformResizeability(classLoader: ClassLoader) {
    runCatching {
      val arClass = XposedHelpers.findClassIfExists(
        "com.android.server.wm.ActivityRecord",
        classLoader,
      )
      if (arClass != null) {
        XposedBridge.hookAllMethods(
          arClass,
          "isResizeable",
          object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
              val currentEngine = engine ?: return
              if (currentEngine.config.freeformLaunchEnabled) {
                val intent = runCatching {
                  XposedHelpers.getObjectField(param.thisObject, "intent") as? Intent
                }.getOrNull()
                if (intent?.getBooleanExtra(ModuleBridge.EXTRA_FREEFORM_MAGIC, false) == true) {
                  param.result = true
                }
              }
            }
          },
        )
      }
    }
    runCatching {
      XposedBridge.hookAllMethods(
        ActivityInfo::class.java,
        "isResizeableMode",
        object : XC_MethodHook() {
          override fun beforeHookedMethod(param: MethodHookParam) {
            val currentEngine = engine ?: return
            if (currentEngine.config.smartBarEnabled && currentEngine.config.freeformLaunchEnabled) {
              param.result = true
            }
          }
        },
      )
    }
  }

  private fun hookGlobalFourFingerGesture(classLoader: ClassLoader) {
    val pointerHook = object : XC_MethodHook() {
      override fun beforeHookedMethod(param: MethodHookParam) {
        val event = param.args.firstOrNull() as? MotionEvent ?: return
        val currentEngine = engine ?: return
        if (!currentEngine.config.smartBarEnabled || !currentEngine.config.fourFingerGestureEnabled) {
          return
        }

        val ptrCount = event.pointerCount
        when (event.actionMasked) {
          MotionEvent.ACTION_POINTER_DOWN -> {
            if (ptrCount >= 4 && !fourFingerTracking) {
              fourFingerTracking = true
              val (cx, cy) = pointerCentroid(event, 4)
              fourFingerDownX = cx
              fourFingerDownY = cy
            }
          }
          MotionEvent.ACTION_MOVE -> {
            if (fourFingerTracking && ptrCount >= 4) {
              val (cx, cy) = pointerCentroid(event, 4)
              val dx = abs(cx - fourFingerDownX)
              val dy = abs(cy - fourFingerDownY)
              if (dx > 80f || dy > 80f) {
                fourFingerTracking = false
                currentEngine.triggerSmartBarFromGesture()
              }
            }
          }
          MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
            fourFingerTracking = false
          }
          MotionEvent.ACTION_POINTER_UP -> {
            if (ptrCount <= 3) {
              fourFingerTracking = false
            }
          }
        }
      }
    }

    val pedClass = XposedHelpers.findClassIfExists(
      "com.android.server.wm.PointerEventDispatcher",
      classLoader,
    )
    if (pedClass != null) {
      runCatching { XposedBridge.hookAllMethods(pedClass, "onInputEvent", pointerHook) }
    }
    val dpClass = XposedHelpers.findClassIfExists(
      "com.android.server.wm.DisplayPolicy",
      classLoader,
    )
    if (dpClass != null) {
      runCatching { XposedBridge.hookAllMethods(dpClass, "onPointerEvent", pointerHook) }
    }
  }

  private fun pointerCentroid(event: MotionEvent, maxPointers: Int): Pair<Float, Float> {
    val n = minOf(event.pointerCount, maxPointers).coerceAtLeast(1)
    var sx = 0f
    var sy = 0f
    for (i in 0 until n) {
      sx += event.getX(i)
      sy += event.getY(i)
    }
    return (sx / n) to (sy / n)
  }

  private fun hookForegroundFocusTracker(classLoader: ClassLoader) {
    val wmsClass = XposedHelpers.findClassIfExists(
      "com.android.server.wm.WindowManagerService",
      classLoader,
    )
    if (wmsClass != null) {
      runCatching {
        XposedBridge.hookAllMethods(
          wmsClass,
          "reportFocusChanged",
          object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
              val currentEngine = engine ?: return
              val windowState = param.args.getOrNull(1) ?: return
              val pkg = runCatching {
                XposedHelpers.callMethod(windowState, "getOwningPackage") as? String
              }.getOrNull() ?: return
              currentEngine.notifyForegroundPackage(pkg)
            }
          },
        )
      }
    }

    val arClass = XposedHelpers.findClassIfExists(
      "com.android.server.wm.ActivityRecord",
      classLoader,
    )
    if (arClass != null) {
      runCatching {
        XposedBridge.hookAllMethods(
          arClass,
          "setState",
          object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
              val currentEngine = engine ?: return
              val stateObj = param.args.firstOrNull() ?: return
              if (stateObj.toString() == "RESUMED") {
                val pkg = runCatching {
                  XposedHelpers.getObjectField(param.thisObject, "packageName") as? String
                }.getOrNull() ?: return
                currentEngine.notifyForegroundPackage(pkg)
              }
            }
          },
        )
      }
    }
  }

  /**
   * Hooks AudioManager focus/music detection + AudioTrack tap + AudioRecord DSP inside
   * ALL non-system apps dynamically so selecting apps or toggling presets works immediately
   * without rebooting or force-closing apps.
   */
  private fun hookAppAudioBridge(lpparam: XC_LoadPackage.LoadPackageParam) {
    val pkg = lpparam.packageName
    liveAppConfig = readConfigFast()

    hookApplicationLifecycleForSync(pkg)
    hookAudioManagerShield(pkg)
    hookAudioTrackTap(pkg)
    hookSelectedAppAudioRecord(pkg)
  }

  private fun hookApplicationLifecycleForSync(packageName: String) {
    runCatching {
      XposedBridge.hookAllMethods(
        Application::class.java,
        "onCreate",
        object : XC_MethodHook() {
          override fun afterHookedMethod(param: MethodHookParam) {
            val app = param.thisObject as? Application ?: return
            ensureAppConfigSyncRegistered(app, packageName)
          }
        },
      )
    }
  }

  @SuppressLint("UnspecifiedRegisterReceiverFlag")
  private fun ensureAppConfigSyncRegistered(context: Context?, packageName: String) {
    val ctx = context ?: resolveCurrentAppContext() ?: return
    if (!appReceiverRegistered.compareAndSet(false, true)) return

    runCatching {
      val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
          when (intent.action) {
            ModuleBridge.ACTION_UPDATE_CONFIG,
            ModuleBridge.ACTION_APP_CONFIG_SYNC,
            -> {
              liveAppConfig = ShakeConfig.fromIntent(intent, liveAppConfig)
            }
          }
        }
      }
      val filter = IntentFilter().apply {
        addAction(ModuleBridge.ACTION_UPDATE_CONFIG)
        addAction(ModuleBridge.ACTION_APP_CONFIG_SYNC)
      }
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ctx.applicationContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
      } else {
        ctx.applicationContext.registerReceiver(receiver, filter)
      }
      requestAppConfigSyncFromSystem(ctx, packageName)
    }.onFailure {
      appReceiverRegistered.set(false)
    }
  }

  private fun requestAppConfigSyncFromSystem(ctx: Context, packageName: String) {
    runCatching {
      val query = Intent(ModuleBridge.ACTION_QUERY_APP_CONFIG).apply {
        addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        putExtra("requestPackage", packageName)
      }
      ctx.sendBroadcast(query)
    }
  }

  private fun resolveCurrentAppContext(): Context? {
    return runCatching {
      val atClass = XposedHelpers.findClass("android.app.ActivityThread", null)
      XposedHelpers.callStaticMethod(atClass, "currentApplication") as? Context
    }.getOrNull()
  }

  private fun getLiveConfig(packageName: String): ShakeConfig {
    val now = SystemClock.elapsedRealtime()
    if (now - lastConfigReloadMs > 1200L) {
      lastConfigReloadMs = now
      ensureAppConfigSyncRegistered(null, packageName)
      liveAppConfig = readConfigFast(fallback = liveAppConfig)
    }
    return liveAppConfig
  }

  private fun readConfigFast(fallback: ShakeConfig = ShakeConfig()): ShakeConfig {
    runCatching {
      val xPrefs = cachedXPrefs ?: XSharedPreferences(
        BuildConfig.APPLICATION_ID,
        ModuleBridge.PREFS_NAME,
      ).also { cachedXPrefs = it }
      if (xPrefs.hasFileChanged()) {
        xPrefs.reload()
      }
      val json = xPrefs.getString("config_json", null)
      if (!json.isNullOrBlank()) {
        return ShakeConfig.fromJsonString(json)
      }
    }
    runCatching {
      val tmp = File(ModuleBridge.TMP_CONFIG_PATH)
      if (tmp.exists() && tmp.canRead()) {
        return ShakeConfig.fromJsonString(tmp.readText())
      }
    }
    return fallback
  }

  private fun isTargetVoiceApp(cfg: ShakeConfig, packageName: String): Boolean {
    if (!cfg.voiceEngineEnabled) return false
    if (!cfg.onlyInSelectedApps || cfg.selectedAppPackages.isEmpty()) return true
    return cfg.selectedAppPackages.contains(packageName)
  }

  private fun hookAudioManagerShield(packageName: String) {
    // 1. Hide background YouTube/music playback from Target Apps checking isMusicActive()
    runCatching {
      XposedBridge.hookAllMethods(
        AudioManager::class.java,
        "isMusicActive",
        object : XC_MethodHook() {
          override fun beforeHookedMethod(param: MethodHookParam) {
            val cfg = getLiveConfig(packageName)
            if (cfg.voiceEngineEnabled && cfg.mixBackgroundAudio && isTargetVoiceApp(cfg, packageName)) {
              param.result = false
            }
          }
        },
      )
    }

    // 2. Prevent media apps (YouTube, Chrome, Video players) from auto-pausing on focus loss
    runCatching {
      val delegateClass = XposedHelpers.findClassIfExists(
        "android.media.AudioManager\$FocusEventHandlerDelegate\$1",
        AudioManager::class.java.classLoader,
      )
      if (delegateClass != null) {
        XposedBridge.hookAllMethods(
          delegateClass,
          "handleMessage",
          object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
              val msg = param.args.firstOrNull() as? android.os.Message ?: return
              val focusChange = msg.what
              if (focusChange == AudioManager.AUDIOFOCUS_LOSS ||
                focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT ||
                focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK
              ) {
                val cfg = getLiveConfig(packageName)
                if (cfg.voiceEngineEnabled && cfg.mixBackgroundAudio && !cfg.selectedAppPackages.contains(packageName)) {
                  param.result = null
                }
              }
            }
          },
        )
      }
    }

    // 3. Downgrade exclusive audio focus requests made by Target Apps so background video keeps playing
    runCatching {
      XposedBridge.hookAllMethods(
        AudioManager::class.java,
        "requestAudioFocus",
        object : XC_MethodHook() {
          override fun beforeHookedMethod(param: MethodHookParam) {
            val cfg = getLiveConfig(packageName)
            if (cfg.voiceEngineEnabled && cfg.mixBackgroundAudio && isTargetVoiceApp(cfg, packageName)) {
              param.result = AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
          }
        },
      )
    }
  }

  private fun hookAudioTrackTap(packageName: String) {
    runCatching {
      var tapSock: DatagramSocket? = null
      val localhost = InetAddress.getByName(ModuleBridge.AUDIO_PIPE_HOST)
      val outShortBuf = ShortArray(2048)
      // 4-byte "STMD" magic header + max 2048 PCM16 samples
      val outByteBuf = ByteArray(4 + 4096).apply {
        this[0] = 'S'.code.toByte()
        this[1] = 'T'.code.toByte()
        this[2] = 'M'.code.toByte()
        this[3] = 'D'.code.toByte()
      }

      fun sendDownsampledMono(monoSrc: ShortArray, srcCount: Int, srcRate: Int) {
        if (srcCount <= 0) return
        val ratio = srcRate.toFloat() / 24_000f
        val dstCount = (srcCount / ratio).toInt().coerceIn(1, outShortBuf.size)
        for (i in 0 until dstCount) {
          val srcIdx = (i * ratio).toInt().coerceIn(0, srcCount - 1)
          outShortBuf[i] = monoSrc[srcIdx]
        }
        var bi = 4
        for (i in 0 until dstCount) {
          val s = outShortBuf[i].toInt()
          outByteBuf[bi++] = (s and 0xFF).toByte()
          outByteBuf[bi++] = ((s ushr 8) and 0xFF).toByte()
        }
        val sock = tapSock ?: DatagramSocket().also { tapSock = it }
        val payloadLen = 4 + dstCount * 2
        // Send to target app (49215) AND VoiceMixerService meter/monitor (49216)
        sock.send(DatagramPacket(outByteBuf, payloadLen, localhost, ModuleBridge.AUDIO_PIPE_PORT))
        sock.send(DatagramPacket(outByteBuf, payloadLen, localhost, ModuleBridge.MEDIA_TAP_PORT))
      }

      XposedBridge.hookAllMethods(
        AudioTrack::class.java,
        "write",
        object : XC_MethodHook() {
          override fun afterHookedMethod(param: MethodHookParam) {
            val written = param.result as? Int ?: return
            if (written <= 0) return

            val cfg = getLiveConfig(packageName)
            if (!cfg.voiceEngineEnabled || !cfg.mixBackgroundAudio) return
            // Never tap audio generated by the selected target game/voice app itself (prevents echo)
            if (cfg.selectedAppPackages.contains(packageName)) return

            val track = param.thisObject as? AudioTrack ?: return
            val sr = track.sampleRate.coerceAtLeast(8000)
            val ch = track.channelCount.coerceAtLeast(1)

            runCatching {
              when (val buf = param.args.firstOrNull()) {
                is ShortArray -> {
                  val off = (param.args.getOrNull(1) as? Int) ?: 0
                  val frames = (written / ch).coerceAtMost(2048)
                  val mono = ShortArray(frames)
                  for (i in 0 until frames) {
                    mono[i] = buf[off + i * ch]
                  }
                  sendDownsampledMono(mono, frames, sr)
                }
                is ByteArray -> {
                  val off = (param.args.getOrNull(1) as? Int) ?: 0
                  val totalSamples = written / 2
                  val frames = (totalSamples / ch).coerceAtMost(2048)
                  val mono = ShortArray(frames)
                  for (i in 0 until frames) {
                    val idx = off + i * ch * 2
                    if (idx + 1 < buf.size) {
                      val lo = buf[idx].toInt() and 0xFF
                      val hi = buf[idx + 1].toInt()
                      mono[i] = ((hi shl 8) or lo).toShort()
                    }
                  }
                  sendDownsampledMono(mono, frames, sr)
                }
                is FloatArray -> {
                  val off = (param.args.getOrNull(1) as? Int) ?: 0
                  val frames = (written / ch).coerceAtMost(2048)
                  val mono = ShortArray(frames)
                  for (i in 0 until frames) {
                    mono[i] = (buf[off + i * ch] * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                  }
                  sendDownsampledMono(mono, frames, sr)
                }
              }
            }
          }
        },
      )
    }
  }

  private fun hookSelectedAppAudioRecord(packageName: String) {
    runCatching {
      val mediaRingSize = 16_384
      val mediaRingMask = mediaRingSize - 1
      val mediaRing = ShortArray(mediaRingSize)
      val mediaWriteIdx = AtomicInteger(0)
      var mediaReadIdx = 0
      var lastMediaTapMs = 0L

      val listenerStarted = AtomicBoolean(false)
      val dspLock = Any()
      val dsp = VoiceDspProcessor(24_000)

      val mic24k = ShortArray(4096)
      val media24k = ShortArray(4096)
      val out24k = ShortArray(4096)

      var telemetrySock: DatagramSocket? = null
      var lastTelemetryMs = 0L
      val localhost = InetAddress.getByName(ModuleBridge.AUDIO_PIPE_HOST)

      fun ensureMediaPipeListener() {
        if (!listenerStarted.compareAndSet(false, true)) return
        Thread(
          {
            var sock: DatagramSocket? = null
            try {
              sock = DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(ModuleBridge.AUDIO_PIPE_PORT))
                soTimeout = 1000
              }
              val pktBuf = ByteArray(4 + 4096)
              val pkt = DatagramPacket(pktBuf, pktBuf.size)
              while (true) {
                runCatching {
                  sock.receive(pkt)
                  if (pkt.length > 4 &&
                    pktBuf[0] == 'S'.code.toByte() &&
                    pktBuf[1] == 'T'.code.toByte() &&
                    pktBuf[2] == 'M'.code.toByte() &&
                    pktBuf[3] == 'D'.code.toByte()
                  ) {
                    val sampleCount = (pkt.length - 4) / 2
                    var w = mediaWriteIdx.get()
                    for (i in 0 until sampleCount) {
                      val off = 4 + i * 2
                      val lo = pktBuf[off].toInt() and 0xFF
                      val hi = pktBuf[off + 1].toInt()
                      mediaRing[w and mediaRingMask] = ((hi shl 8) or lo).toShort()
                      w++
                    }
                    mediaWriteIdx.set(w)
                    lastMediaTapMs = SystemClock.elapsedRealtime()
                  }
                }
              }
            } catch (_: Throwable) {
              listenerStarted.set(false)
            } finally {
              runCatching { sock?.close() }
            }
          },
          "ShakeTorchAudioPipe-$packageName",
        ).apply {
          isDaemon = true
          start()
        }
      }

      fun emitTelemetry(micPeak: Float, mediaPeak: Float, mixedPeak: Float, tapActive: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastTelemetryMs < 75L) return
        lastTelemetryMs = now
        runCatching {
          val msg = "STTM|$packageName|$micPeak|$mediaPeak|$mixedPeak|$tapActive"
          val bytes = msg.toByteArray(Charsets.UTF_8)
          val sock = telemetrySock ?: DatagramSocket().also { telemetrySock = it }
          sock.send(DatagramPacket(bytes, bytes.size, localhost, ModuleBridge.TELEMETRY_PORT))
        }
      }

      fun processInPlaceFrames(frames: Int, targetRate: Int, cfg: ShakeConfig, readNative: (Int) -> Short, writeNative: (Int, Short) -> Unit) {
        if (frames <= 0) return
        val count24k = ((frames.toLong() * 24_000L) / targetRate).toInt().coerceIn(1, mic24k.size)
        val srcPerDst = frames.toFloat() / count24k.toFloat()

        for (i in 0 until count24k) {
          val srcIdx = (i * srcPerDst).toInt().coerceIn(0, frames - 1)
          mic24k[i] = readNative(srcIdx)
        }

        val now = SystemClock.elapsedRealtime()
        val tapLive = cfg.mixBackgroundAudio && (now - lastMediaTapMs) < 1500L
        if (tapLive) {
          val w = mediaWriteIdx.get()
          val avail = (w - mediaReadIdx).coerceAtLeast(0)
          if (avail > mediaRingSize / 2) {
            mediaReadIdx = w - count24k
          }
          val toRead = minOf(count24k, (w - mediaReadIdx).coerceAtLeast(0))
          for (i in 0 until toRead) {
            media24k[i] = mediaRing[(mediaReadIdx + i) and mediaRingMask]
          }
          mediaReadIdx += toRead
          if (toRead < count24k) {
            media24k.fill(0, toRead, count24k)
          }
        }

        val peaks = synchronized(dspLock) {
          dsp.processFrame(
            micIn = mic24k,
            mediaIn = if (tapLive) media24k else null,
            sampleCount = count24k,
            outPcm = out24k,
            preset = cfg.voicePreset,
            pitchFactor = cfg.pitchFactor,
            micGain = cfg.micGain,
            mediaMixVolume = cfg.mediaMixVolume,
            echoAmount = cfg.echoAmount,
            mixBackgroundAudio = tapLive,
          )
        }

        val dstPerSrc = count24k.toFloat() / frames.toFloat()
        for (f in 0 until frames) {
          val idx24 = (f * dstPerSrc).toInt().coerceIn(0, count24k - 1)
          writeNative(f, out24k[idx24])
        }

        emitTelemetry(peaks.first, peaks.second, peaks.third, tapLive)
      }

      XposedBridge.hookAllMethods(
        AudioRecord::class.java,
        "startRecording",
        object : XC_MethodHook() {
          override fun beforeHookedMethod(param: MethodHookParam) {
            resolveCurrentAppContext()?.let { requestAppConfigSyncFromSystem(it, packageName) }
            val cfg = getLiveConfig(packageName)
            if (isTargetVoiceApp(cfg, packageName)) {
              ensureMediaPipeListener()
            }
          }
        },
      )

      XposedBridge.hookAllMethods(
        AudioRecord::class.java,
        "read",
        object : XC_MethodHook() {
          override fun afterHookedMethod(param: MethodHookParam) {
            val readResult = param.result as? Int ?: return
            if (readResult <= 0) return

            val cfg = getLiveConfig(packageName)
            if (!isTargetVoiceApp(cfg, packageName)) return

            ensureMediaPipeListener()

            val rec = param.thisObject as? AudioRecord ?: return
            val targetRate = rec.sampleRate.coerceAtLeast(8000)
            val channels = rec.channelCount.coerceAtLeast(1)

            when (val buffer = param.args.firstOrNull()) {
              is ByteArray -> {
                val offset = (param.args.getOrNull(1) as? Int) ?: 0
                val frames = (readResult / (2 * channels)).coerceAtLeast(0)
                processInPlaceFrames(
                  frames = frames,
                  targetRate = targetRate,
                  cfg = cfg,
                  readNative = { f ->
                    val idx = offset + f * channels * 2
                    if (idx + 1 < buffer.size) {
                      val lo = buffer[idx].toInt() and 0xFF
                      val hi = buffer[idx + 1].toInt()
                      ((hi shl 8) or lo).toShort()
                    } else 0
                  },
                  writeNative = { f, s ->
                    val v = s.toInt()
                    val lo = (v and 0xFF).toByte()
                    val hi = ((v ushr 8) and 0xFF).toByte()
                    for (c in 0 until channels) {
                      val idx = offset + (f * channels + c) * 2
                      if (idx + 1 < buffer.size) {
                        buffer[idx] = lo
                        buffer[idx + 1] = hi
                      }
                    }
                  },
                )
              }
              is ShortArray -> {
                val offset = (param.args.getOrNull(1) as? Int) ?: 0
                val frames = (readResult / channels).coerceAtLeast(0)
                processInPlaceFrames(
                  frames = frames,
                  targetRate = targetRate,
                  cfg = cfg,
                  readNative = { f ->
                    val idx = offset + f * channels
                    if (idx < buffer.size) buffer[idx] else 0
                  },
                  writeNative = { f, s ->
                    for (c in 0 until channels) {
                      val idx = offset + f * channels + c
                      if (idx < buffer.size) buffer[idx] = s
                    }
                  },
                )
              }
              is ByteBuffer -> {
                val frames = (readResult / (2 * channels)).coerceAtLeast(0)
                val startPos = (buffer.position() - readResult).coerceAtLeast(0)
                processInPlaceFrames(
                  frames = frames,
                  targetRate = targetRate,
                  cfg = cfg,
                  readNative = { f ->
                    val idx = startPos + f * channels * 2
                    if (idx + 1 < buffer.limit()) {
                      val lo = buffer.get(idx).toInt() and 0xFF
                      val hi = buffer.get(idx + 1).toInt()
                      ((hi shl 8) or lo).toShort()
                    } else 0
                  },
                  writeNative = { f, s ->
                    val v = s.toInt()
                    val lo = (v and 0xFF).toByte()
                    val hi = ((v ushr 8) and 0xFF).toByte()
                    for (c in 0 until channels) {
                      val idx = startPos + (f * channels + c) * 2
                      if (idx + 1 < buffer.limit()) {
                        buffer.put(idx, lo)
                        buffer.put(idx + 1, hi)
                      }
                    }
                  },
                )
              }
            }
          }
        },
      )
    }
  }

  private fun hookDeviceIdleController(classLoader: ClassLoader) {
    val dicClass = XposedHelpers.findClassIfExists(
      "com.android.server.deviceidle.DeviceIdleController",
      classLoader,
    ) ?: XposedHelpers.findClassIfExists(
      "com.android.server.DeviceIdleController",
      classLoader,
    )
    if (dicClass != null) {
      runCatching {
        XposedBridge.hookAllMethods(
          dicClass,
          "isPowerSaveWhitelistAppInternal",
          object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
              val pkg = param.args.firstOrNull() as? String
              if (pkg == BuildConfig.APPLICATION_ID) {
                param.result = true
              }
            }
          },
        )
      }
    }

    val amsClass = XposedHelpers.findClassIfExists(
      "com.android.server.am.ActivityManagerService",
      classLoader,
    )
    if (amsClass != null) {
      runCatching {
        XposedBridge.hookAllMethods(
          amsClass,
          "appRestrictedInBackgroundLocked",
          object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
              val pkg = param.args.getOrNull(1) as? String
              if (pkg == BuildConfig.APPLICATION_ID) {
                param.result = 0 // ActivityManager.APP_START_MODE_NORMAL
              }
            }
          },
        )
      }
    }
  }

  private fun ensurePowerSaveWhitelist(classLoader: ClassLoader) {
    runCatching {
      val smClass = XposedHelpers.findClass("android.os.ServiceManager", classLoader)
      val binder = XposedHelpers.callStaticMethod(smClass, "getService", "deviceidle") as? IBinder
        ?: return
      val stubClass = XposedHelpers.findClass(
        "android.os.IDeviceIdleController\$Stub",
        classLoader,
      )
      val dic = XposedHelpers.callStaticMethod(stubClass, "asInterface", binder) ?: return
      XposedHelpers.callMethod(dic, "addPowerSaveWhitelistApp", BuildConfig.APPLICATION_ID)
      XposedBridge.log("ShakeTorch: Added ${BuildConfig.APPLICATION_ID} to system Doze whitelist")
    }.onFailure {
      XposedBridge.log("ShakeTorch: DeviceIdle whitelist call skipped: ${it.message}")
    }
  }

  private fun reviveCompanionPackage(
    context: Context,
    packageName: String,
    userId: Int,
    shakeEngine: SystemShakeEngine,
  ) {
    runCatching {
      val appGlobalsClass = XposedHelpers.findClass("android.app.AppGlobals", context.classLoader)
      val ipm = XposedHelpers.callStaticMethod(appGlobalsClass, "getPackageManager")
      if (ipm != null) {
        runCatching {
          XposedHelpers.callMethod(ipm, "setPackageStoppedState", packageName, false, userId)
        }
      }

      val reviveIntent = Intent(ModuleBridge.ACTION_AUTO_REVIVE).apply {
        setPackage(packageName)
        addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES or Intent.FLAG_RECEIVER_FOREGROUND)
        putExtra("revivedAtMs", System.currentTimeMillis())
      }
      context.sendBroadcast(reviveIntent)
      shakeEngine.onAutoReviveTriggered()
      XposedBridge.log("ShakeTorch: Auto-revived $packageName after force-stop")
    }.onFailure { err ->
      XposedBridge.log("ShakeTorch: Auto-revive failed: ${err.message}")
    }
  }
}
