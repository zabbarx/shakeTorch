package com.example.voice

import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.example.diagnostics.DiagnosticsLogger
import com.example.lsposed.ModuleBridge
import com.example.preferences.ShakePreferencesStore
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class VoiceMixerService : Service() {

  private val running = AtomicBoolean(false)
  private val previewActive = AtomicBoolean(false)

  private var telemetryThread: Thread? = null
  private var tapReceiverThread: Thread? = null
  private var monitorThread: Thread? = null
  private var previewThread: Thread? = null

  // Circular buffer receiving background YouTube / Video audio tapped via LSPosed (zero foreground / zero screen share)
  private val tapRingSize = 16_384
  private val tapRingMask = tapRingSize - 1
  private val tapRing = ShortArray(tapRingSize)
  private val tapWriteIdx = AtomicInteger(0)
  private var tapReadIdx = 0
  @Volatile private var lastTapReceivedMs = 0L

  @Volatile private var lastTargetTelemetryMs = 0L
  @Volatile private var lastTargetPkg = ""
  @Volatile private var lastTargetMic = 0f
  @Volatile private var lastTargetMedia = 0f
  @Volatile private var lastTargetMixed = 0f

  private lateinit var prefsStore: ShakePreferencesStore
  private lateinit var logger: DiagnosticsLogger

  override fun onCreate() {
    super.onCreate()
    prefsStore = ShakePreferencesStore(applicationContext)
    logger = DiagnosticsLogger(applicationContext)
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_STOP -> {
        stopPreviewOnly()
        stopMixer()
        stopSelf()
        return START_NOT_STICKY
      }
      ACTION_PREVIEW_RECORD_PLAY -> {
        val hasMic = ContextCompat.checkSelfPermission(
          this,
          android.Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
          VoiceEngineBus.update { it.copy(activeStatusLabel = "Mic permission required for preview") }
          return START_NOT_STICKY
        }
        if (previewActive.get()) {
          stopPreviewOnly()
        } else {
          startPreviewRecordAndPlay()
        }
        return START_NOT_STICKY
      }
      ACTION_PREVIEW_STOP -> {
        stopPreviewOnly()
        return START_NOT_STICKY
      }
      ACTION_UPDATE_FOREGROUND_APP -> {
        val pkg = intent.getStringExtra(EXTRA_PACKAGE_NAME).orEmpty()
        VoiceEngineBus.update { st ->
          val cfg = prefsStore.loadConfig()
          val matched = cfg.selectedAppPackages.contains(pkg)
          st.copy(
            currentForegroundPackage = pkg,
            isSelectedAppActive = matched,
          )
        }
        return START_STICKY
      }
    }

    if (!running.get()) {
      startArmedBridge()
    }

    return START_STICKY
  }

  private fun startArmedBridge() {
    if (!running.compareAndSet(false, true)) return

    tapReceiverThread = Thread(
      { runMediaTapListener() },
      "ShakeTorchMediaTap",
    ).apply { start() }

    telemetryThread = Thread(
      { runTelemetryAndStatusLoop() },
      "ShakeTorchVoiceBridge",
    ).apply { start() }

    monitorThread = Thread(
      {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        runOptionalLocalMonitorLoop()
      },
      "ShakeTorchLocalMonitor",
    ).apply { start() }

    logger.appendEvent("Voice + Video Dual Mix armed silently (in-app LSPosed bridge, zero mic conflict)")
  }

  private fun runMediaTapListener() {
    var sock: DatagramSocket? = null
    try {
      sock = DatagramSocket(null).apply {
        reuseAddress = true
        bind(InetSocketAddress(ModuleBridge.MEDIA_TAP_PORT))
        soTimeout = 300
      }
      val pktBuf = ByteArray(4 + 4096)
      val pkt = DatagramPacket(pktBuf, pktBuf.size)
      while (running.get() || previewActive.get()) {
        runCatching {
          sock.receive(pkt)
          val hasHeader = pkt.length > 4 &&
            pktBuf[0] == 'S'.code.toByte() &&
            pktBuf[1] == 'T'.code.toByte() &&
            pktBuf[2] == 'M'.code.toByte() &&
            pktBuf[3] == 'D'.code.toByte()
          val startOff = if (hasHeader) 4 else 0
          val samples = (pkt.length - startOff) / 2
          var w = tapWriteIdx.get()
          for (i in 0 until samples) {
            val idx = startOff + i * 2
            val lo = pktBuf[idx].toInt() and 0xFF
            val hi = pktBuf[idx + 1].toInt()
            tapRing[w and tapRingMask] = ((hi shl 8) or lo).toShort()
            w++
          }
          tapWriteIdx.set(w)
          lastTapReceivedMs = SystemClock.elapsedRealtime()
        }
      }
    } catch (_: Throwable) {
    } finally {
      runCatching { sock?.close() }
    }
  }

  private fun runTelemetryAndStatusLoop() {
    var sock: DatagramSocket? = null
    try {
      sock = DatagramSocket(null).apply {
        reuseAddress = true
        bind(InetSocketAddress(ModuleBridge.TELEMETRY_PORT))
        soTimeout = 180
      }
      val buf = ByteArray(512)
      val pkt = DatagramPacket(buf, buf.size)
      while (running.get()) {
        runCatching {
          sock.receive(pkt)
          val msg = String(buf, 0, pkt.length, Charsets.UTF_8)
          if (msg.startsWith("STTM|")) {
            val parts = msg.split('|')
            if (parts.size >= 6) {
              lastTargetPkg = parts[1]
              lastTargetMic = parts[2].toFloatOrNull() ?: 0f
              lastTargetMedia = parts[3].toFloatOrNull() ?: 0f
              lastTargetMixed = parts[4].toFloatOrNull() ?: 0f
              lastTargetTelemetryMs = SystemClock.elapsedRealtime()
            }
          }
        }

        if (previewActive.get()) continue

        val now = SystemClock.elapsedRealtime()
        val cfg = prefsStore.loadConfig()
        val targetLive = (now - lastTargetTelemetryMs) < 1200L
        val tapLive = (now - lastTapReceivedMs) < 1200L
        val localMonitoring = cfg.monitorAudioLocally

        if (!localMonitoring) {
          val label = when {
            targetLive -> {
              val shortApp = lastTargetPkg.substringAfterLast('.').ifBlank { lastTargetPkg }
              if (tapLive && cfg.mixBackgroundAudio) {
                "Live Mixing: $shortApp (${cfg.voicePreset.label} + Video)"
              } else {
                "Live Voice: $shortApp (${cfg.voicePreset.label})"
              }
            }
            cfg.onlyInSelectedApps && cfg.selectedAppPackages.isNotEmpty() -> {
              val n = cfg.selectedAppPackages.size
              if (tapLive) {
                "Armed • Video Tap Ready • Open $n Selected App${if (n > 1) "s" else ""}"
              } else {
                "Armed • Open Selected App Mic to Mix ($n)"
              }
            }
            else -> {
              if (tapLive) {
                "Armed (All Apps) • Video Tap Live (${cfg.voicePreset.label})"
              } else {
                "Armed (All Apps) • ${cfg.voicePreset.label}"
              }
            }
          }

          VoiceEngineBus.update { st ->
            st.copy(
              isRunning = true,
              isMediaCaptureActive = tapLive,
              micLevel = if (targetLive) lastTargetMic else 0f,
              mediaLevel = if (targetLive) lastTargetMedia else if (tapLive) 0.35f else 0f,
              mixedLevel = if (targetLive) lastTargetMixed else 0f,
              activeTargetPackage = if (targetLive) lastTargetPkg else "",
              activeStatusLabel = label,
            )
          }
        }
      }
    } catch (_: Throwable) {
    } finally {
      runCatching { sock?.close() }
      if (!previewActive.get()) {
        VoiceEngineBus.update {
          it.copy(
            isRunning = false,
            isMediaCaptureActive = false,
            micLevel = 0f,
            mediaLevel = 0f,
            mixedLevel = 0f,
            activeTargetPackage = "",
            activeStatusLabel = "Standby",
          )
        }
      }
    }
  }

  /**
   * Only opens AudioRecord when the user explicitly turns on Headset Monitor inside ShakeTorch,
   * and immediately releases it when turned off so target apps (e.g. Free Fire) never lose mic access.
   */
  @SuppressLint("MissingPermission")
  private fun runOptionalLocalMonitorLoop() {
    val sampleRate = 24_000
    val frameSamples = 480
    val micBuf = ShortArray(frameSamples)
    val mediaBuf = ShortArray(frameSamples)
    val outBuf = ShortArray(frameSamples)
    val dsp = VoiceDspProcessor(sampleRate)

    var micRecord: AudioRecord? = null
    var monitorTrack: AudioTrack? = null

    fun releaseAudioHandles() {
      runCatching { micRecord?.stop(); micRecord?.release() }
      micRecord = null
      runCatching { monitorTrack?.stop(); monitorTrack?.release() }
      monitorTrack = null
    }

    try {
      while (running.get()) {
        val cfg = prefsStore.loadConfig()
        val hasMic = ContextCompat.checkSelfPermission(
          this,
          android.Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        val shouldMonitor = cfg.monitorAudioLocally && hasMic && !previewActive.get()

        if (!shouldMonitor) {
          releaseAudioHandles()
          Thread.sleep(160L)
          continue
        }

        if (micRecord == null) {
          val minMicBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
          ).coerceAtLeast(frameSamples * 4)
          val rec = runCatching {
            AudioRecord(
              MediaRecorder.AudioSource.MIC,
              sampleRate,
              AudioFormat.CHANNEL_IN_MONO,
              AudioFormat.ENCODING_PCM_16BIT,
              minMicBuf,
            )
          }.getOrNull()
          if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { rec?.release() }
            Thread.sleep(250L)
            continue
          }
          micRecord = rec
          runCatching { rec.startRecording() }
        }

        if (monitorTrack == null) {
          monitorTrack = buildOutputTrack(sampleRate, frameSamples)
          runCatching { monitorTrack?.play() }
        }

        val rec = micRecord ?: continue
        val read = rec.read(micBuf, 0, frameSamples)
        if (read <= 0) continue

        val now = SystemClock.elapsedRealtime()
        val tapLive = cfg.mixBackgroundAudio && (now - lastTapReceivedMs) < 1200L
        if (tapLive) {
          pullTapSamples(mediaBuf, read)
        }

        val peaks = dsp.processFrame(
          micIn = micBuf,
          mediaIn = if (tapLive) mediaBuf else null,
          sampleCount = read,
          outPcm = outBuf,
          preset = cfg.voicePreset,
          pitchFactor = cfg.pitchFactor,
          micGain = cfg.micGain,
          mediaMixVolume = cfg.mediaMixVolume,
          echoAmount = cfg.echoAmount,
          mixBackgroundAudio = tapLive,
        )

        monitorTrack?.write(outBuf, 0, read)
        VoiceEngineBus.update {
          it.copy(
            isRunning = true,
            isMediaCaptureActive = tapLive,
            micLevel = peaks.first,
            mediaLevel = peaks.second,
            mixedLevel = peaks.third,
            activeStatusLabel = "Headset Preview (${cfg.voicePreset.label})",
          )
        }
      }
    } catch (_: InterruptedException) {
    } finally {
      releaseAudioHandles()
    }
  }

  /**
   * 4-second Record & Instant Playback Preview so users can test Voice Changer + Background
   * Video Mix cleanly even on device speakers without feedback squeal.
   */
  @SuppressLint("MissingPermission")
  private fun startPreviewRecordAndPlay() {
    if (!previewActive.compareAndSet(false, true)) return

    if (tapReceiverThread == null || tapReceiverThread?.isAlive != true) {
      tapReceiverThread = Thread(
        { runMediaTapListener() },
        "ShakeTorchPreviewMediaTap",
      ).apply { start() }
    }

    previewThread = Thread(
      {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val sampleRate = 24_000
        val frameSamples = 480
        val totalFrames = (sampleRate * 4) / frameSamples // 4 seconds
        val recordedMic = ShortArray(totalFrames * frameSamples)
        val recordedMedia = ShortArray(totalFrames * frameSamples)
        var capturedFrames = 0

        val minMicBuf = AudioRecord.getMinBufferSize(
          sampleRate,
          AudioFormat.CHANNEL_IN_MONO,
          AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(frameSamples * 4)

        val micRecord = runCatching {
          AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minMicBuf,
          )
        }.getOrNull()

        if (micRecord == null || micRecord.state != AudioRecord.STATE_INITIALIZED) {
          runCatching { micRecord?.release() }
          previewActive.set(false)
          VoiceEngineBus.update {
            it.copy(
              isPreviewRecording = false,
              isPreviewPlaying = false,
              previewProgress = 0f,
              activeStatusLabel = "Mic unavailable for preview",
            )
          }
          return@Thread
        }

        val tempMic = ShortArray(frameSamples)
        val tempMedia = ShortArray(frameSamples)
        val outBuf = ShortArray(frameSamples)
        val dsp = VoiceDspProcessor(sampleRate)

        try {
          micRecord.startRecording()
          VoiceEngineBus.update {
            it.copy(
              isPreviewRecording = true,
              isPreviewPlaying = false,
              previewProgress = 0f,
              activeStatusLabel = "Recording 4s Preview — Speak now...",
            )
          }

          for (f in 0 until totalFrames) {
            if (!previewActive.get()) break
            val read = micRecord.read(tempMic, 0, frameSamples)
            if (read <= 0) continue

            val dstOffset = capturedFrames * frameSamples
            System.arraycopy(tempMic, 0, recordedMic, dstOffset, read)

            val now = SystemClock.elapsedRealtime()
            val tapLive = (now - lastTapReceivedMs) < 1200L
            if (tapLive) {
              pullTapSamples(tempMedia, read)
              System.arraycopy(tempMedia, 0, recordedMedia, dstOffset, read)
            }

            var peak = 0f
            for (i in 0 until read) {
              val v = kotlin.math.abs(tempMic[i] / 32768f)
              if (v > peak) peak = v
            }
            capturedFrames++
            val prog = (f + 1).toFloat() / totalFrames.toFloat()
            VoiceEngineBus.update {
              it.copy(
                isPreviewRecording = true,
                previewProgress = prog,
                micLevel = peak,
                mediaLevel = if (tapLive) 0.4f else 0f,
                mixedLevel = peak,
                activeStatusLabel = "Recording Preview (${((1f - prog) * 4f).coerceAtLeast(0.1f).let { s -> String.format(java.util.Locale.US, "%.1fs", s) }})",
              )
            }
          }
        } finally {
          runCatching { micRecord.stop(); micRecord.release() }
        }

        if (!previewActive.get() || capturedFrames <= 0) {
          previewActive.set(false)
          VoiceEngineBus.update {
            it.copy(
              isPreviewRecording = false,
              isPreviewPlaying = false,
              previewProgress = 0f,
              micLevel = 0f,
              mediaLevel = 0f,
              mixedLevel = 0f,
            )
          }
          return@Thread
        }

        // Play back processed recording using latest Voice Changer preset & sliders!
        val playTrack = buildOutputTrack(sampleRate, frameSamples)
        try {
          playTrack?.play()
          dsp.reset()
          for (f in 0 until capturedFrames) {
            if (!previewActive.get()) break
            val cfg = prefsStore.loadConfig()
            val srcOff = f * frameSamples
            System.arraycopy(recordedMic, srcOff, tempMic, 0, frameSamples)
            System.arraycopy(recordedMedia, srcOff, tempMedia, 0, frameSamples)
            val hasMediaInChunk = cfg.mixBackgroundAudio && tempMedia.any { it.toInt() != 0 }

            val peaks = dsp.processFrame(
              micIn = tempMic,
              mediaIn = if (hasMediaInChunk) tempMedia else null,
              sampleCount = frameSamples,
              outPcm = outBuf,
              preset = cfg.voicePreset,
              pitchFactor = cfg.pitchFactor,
              micGain = cfg.micGain,
              mediaMixVolume = cfg.mediaMixVolume,
              echoAmount = cfg.echoAmount,
              mixBackgroundAudio = hasMediaInChunk,
            )

            playTrack?.write(outBuf, 0, frameSamples)
            val prog = (f + 1).toFloat() / capturedFrames.toFloat()
            VoiceEngineBus.update {
              it.copy(
                isPreviewRecording = false,
                isPreviewPlaying = true,
                previewProgress = prog,
                micLevel = peaks.first,
                mediaLevel = peaks.second,
                mixedLevel = peaks.third,
                activeStatusLabel = "Playing Preview (${cfg.voicePreset.label})",
              )
            }
          }
        } finally {
          runCatching { playTrack?.stop(); playTrack?.release() }
          previewActive.set(false)
          VoiceEngineBus.update {
            it.copy(
              isPreviewRecording = false,
              isPreviewPlaying = false,
              previewProgress = 0f,
              micLevel = 0f,
              mediaLevel = 0f,
              mixedLevel = 0f,
              activeStatusLabel = if (running.get()) "Armed • Ready" else "Standby",
            )
          }
        }
      },
      "ShakeTorchVoicePreview",
    ).apply { start() }
  }

  private fun pullTapSamples(dst: ShortArray, count: Int) {
    val w = tapWriteIdx.get()
    val avail = (w - tapReadIdx).coerceAtLeast(0)
    if (avail > tapRingSize / 2) {
      tapReadIdx = w - count
    }
    val toRead = minOf(count, (w - tapReadIdx).coerceAtLeast(0))
    for (i in 0 until toRead) {
      dst[i] = tapRing[(tapReadIdx + i) and tapRingMask]
    }
    tapReadIdx += toRead
    if (toRead < count) {
      dst.fill(0, toRead, count)
    }
  }

  private fun buildOutputTrack(sampleRate: Int, frameSamples: Int): AudioTrack? {
    return runCatching {
      val minOutBuf = AudioTrack.getMinBufferSize(
        sampleRate,
        AudioFormat.CHANNEL_OUT_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
      ).coerceAtLeast(frameSamples * 4)
      AudioTrack.Builder()
        .setAudioAttributes(
          AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build(),
        )
        .setAudioFormat(
          AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build(),
        )
        .setBufferSizeInBytes(minOutBuf)
        .setTransferMode(AudioTrack.MODE_STREAM)
        .build()
    }.getOrNull()
  }

  private fun stopPreviewOnly() {
    previewActive.set(false)
    previewThread?.interrupt()
    previewThread = null
    VoiceEngineBus.update {
      it.copy(
        isPreviewRecording = false,
        isPreviewPlaying = false,
        previewProgress = 0f,
      )
    }
  }

  private fun stopMixer() {
    running.set(false)
    telemetryThread?.interrupt()
    telemetryThread = null
    tapReceiverThread?.interrupt()
    tapReceiverThread = null
    monitorThread?.interrupt()
    monitorThread = null
  }

  override fun onDestroy() {
    stopPreviewOnly()
    stopMixer()
    super.onDestroy()
  }

  override fun onBind(intent: Intent?): IBinder? = null

  companion object {
    const val ACTION_START = "com.example.voice.ACTION_START"
    const val ACTION_STOP = "com.example.voice.ACTION_STOP"
    const val ACTION_PREVIEW_RECORD_PLAY = "com.example.voice.ACTION_PREVIEW_RECORD_PLAY"
    const val ACTION_PREVIEW_STOP = "com.example.voice.ACTION_PREVIEW_STOP"
    const val ACTION_UPDATE_FOREGROUND_APP = "com.example.voice.ACTION_UPDATE_FOREGROUND_APP"
    const val EXTRA_PACKAGE_NAME = "package_name"
  }
}
