package com.example.voice

import com.example.preferences.VoicePreset
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Allocation-free real-time PCM16 DSP processor:
 * 1) Dual-tap crossfaded granular pitch shifter
 * 2) Optional cyber/robot ring modulation
 * 3) Bass warmth low-shelf filter + soft echo delay line
 * 4) Dual-source audio mixer combining Voice + Background Video/Media PCM
 */
class VoiceDspProcessor(
  private val sampleRate: Int = 24_000,
) {

  private val ringSize = 4096
  private val ringMask = ringSize - 1
  private val pitchRing = FloatArray(ringSize)
  private var writeIdx = 0
  private val grainSamples = 1024f
  private var readPhaseA = 0f
  private var readPhaseB = grainSamples * 0.5f

  private val echoSize = 16_384
  private val echoMask = echoSize - 1
  private val echoRing = FloatArray(echoSize)
  private var echoIdx = 0
  private val echoDelaySamples = (sampleRate * 0.17f).toInt().coerceIn(256, echoSize - 1)

  private var lowPassState = 0f
  private var modPhase = 0.0

  fun reset() {
    pitchRing.fill(0f)
    echoRing.fill(0f)
    writeIdx = 0
    readPhaseA = 0f
    readPhaseB = grainSamples * 0.5f
    echoIdx = 0
    lowPassState = 0f
    modPhase = 0.0
  }

  /**
   * Processes [sampleCount] mono PCM16 samples from [micIn], optionally mixes [mediaIn]
   * (internal background video/media audio), and writes final PCM16 frames to [outPcm].
   * Returns packed peak levels: (micPeak01, mediaPeak01, mixedPeak01).
   */
  fun processFrame(
    micIn: ShortArray,
    mediaIn: ShortArray?,
    sampleCount: Int,
    outPcm: ShortArray,
    preset: VoicePreset,
    pitchFactor: Float,
    micGain: Float,
    mediaMixVolume: Float,
    echoAmount: Float,
    mixBackgroundAudio: Boolean,
  ): Triple<Float, Float, Float> {
    val effPitch = pitchFactor.coerceIn(0.5f, 2.0f)
    val effEcho = maxOf(echoAmount, preset.echoMix).coerceIn(0f, 0.85f)
    val modHz = preset.robotHz
    val warmth = preset.warmth
    val modStep = if (modHz > 0f) (2.0 * PI * modHz / sampleRate) else 0.0

    var micPeak = 0f
    var mediaPeak = 0f
    var outPeak = 0f

    val skipShift = abs(effPitch - 1.0f) < 0.02f

    for (i in 0 until sampleCount) {
      val rawMic = micIn[i] / 32768f
      val absMic = abs(rawMic)
      if (absMic > micPeak) micPeak = absMic

      // 1. Pitch Shift via dual crossfaded ring-buffer taps
      pitchRing[writeIdx] = rawMic
      var voice = if (skipShift) {
        rawMic
      } else {
        val posA = (writeIdx - readPhaseA + ringSize)
        val posB = (writeIdx - readPhaseB + ringSize)

        val sA = readInterpolated(posA)
        val sB = readInterpolated(posB)

        val fracA = (readPhaseA / grainSamples).coerceIn(0f, 1f)
        // Smooth raised-cosine crossfade between the two grain heads
        val wA = 0.5f * (1f - cos((2f * PI.toFloat()) * fracA))
        val wB = 1f - wA

        val delta = 1.0f - effPitch
        readPhaseA += delta
        readPhaseB += delta
        if (readPhaseA < 0f) readPhaseA += grainSamples
        if (readPhaseA >= grainSamples) readPhaseA -= grainSamples
        if (readPhaseB < 0f) readPhaseB += grainSamples
        if (readPhaseB >= grainSamples) readPhaseB -= grainSamples

        sA * wA + sB * wB
      }
      writeIdx = (writeIdx + 1) and ringMask

      // 2. Robot / Cyber ring modulation
      if (modStep > 0.0) {
        val carrier = sin(modPhase).toFloat()
        modPhase += modStep
        if (modPhase >= 2.0 * PI) modPhase -= 2.0 * PI
        voice = voice * (0.45f + 0.65f * carrier)
      }

      // 3. Bass warmth shelf
      if (warmth > 0.01f) {
        lowPassState += 0.14f * (voice - lowPassState)
        voice += lowPassState * warmth
      }

      // 4. Echo / Reverb
      if (effEcho > 0.01f) {
        val delayedIdx = (echoIdx - echoDelaySamples + echoSize) and echoMask
        val delayed = echoRing[delayedIdx]
        val wet = voice + delayed * (effEcho * 0.55f)
        echoRing[echoIdx] = wet
        echoIdx = (echoIdx + 1) and echoMask
        voice = voice * (1f - effEcho * 0.25f) + delayed * effEcho
      }

      val scaledVoice = voice * micGain

      // 5. Dual Audio Mix (Mic Voice + Internal Background Video Audio)
      val mediaSample = if (mixBackgroundAudio && mediaIn != null) {
        val rawMedia = mediaIn[i] / 32768f
        val absMedia = abs(rawMedia)
        if (absMedia > mediaPeak) mediaPeak = absMedia
        rawMedia * mediaMixVolume
      } else {
        0f
      }

      // Soft-saturation limiter so combined Mic + Video never clips harshly
      val combined = softLimit(scaledVoice + mediaSample)
      val absOut = abs(combined)
      if (absOut > outPeak) outPeak = absOut

      outPcm[i] = (combined * 32767f).toInt().coerceIn(-32768, 32767).toShort()
    }

    return Triple(
      micPeak.coerceIn(0f, 1f),
      mediaPeak.coerceIn(0f, 1f),
      outPeak.coerceIn(0f, 1f),
    )
  }

  private fun readInterpolated(pos: Float): Float {
    val i0 = pos.toInt() and ringMask
    val i1 = (i0 + 1) and ringMask
    val frac = pos - pos.toInt()
    return pitchRing[i0] + (pitchRing[i1] - pitchRing[i0]) * frac
  }

  private fun softLimit(x: Float): Float {
    return when {
      x > 0.92f -> 0.92f + (x - 0.92f) / (1f + abs(x - 0.92f) * 3f) * 0.08f
      x < -0.92f -> -0.92f + (x + 0.92f) / (1f + abs(x + 0.92f) * 3f) * 0.08f
      else -> x
    }.coerceIn(-1f, 1f)
  }
}
