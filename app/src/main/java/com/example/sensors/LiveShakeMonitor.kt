package com.example.sensors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.sqrt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class LiveSensorTelemetry(
  val currentG: Float = 0f,
  val peakG: Float = 0f,
  val hasAccelerometer: Boolean = true,
)

/**
 * Lightweight, allocation-free live G-force meter active ONLY while the
 * calibration tab is visible.
 */
class LiveShakeMonitor(context: Context) : SensorEventListener {

  private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
  private val accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

  private val _telemetry = MutableStateFlow(
    LiveSensorTelemetry(hasAccelerometer = accelerometer != null),
  )
  val telemetry: StateFlow<LiveSensorTelemetry> = _telemetry.asStateFlow()

  private val gravity = FloatArray(3)
  private var gravityInit = false
  private var isRegistered = false
  private var lastEmitElapsedMs = 0L
  private var lastEmittedG = -1f

  fun setActive(active: Boolean) {
    if (active && !isRegistered) {
      val sensor = accelerometer ?: return
      gravityInit = false
      sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_UI)
      isRegistered = true
    } else if (!active && isRegistered) {
      sensorManager.unregisterListener(this)
      isRegistered = false
    }
  }

  fun resetPeak() {
    _telemetry.update { it.copy(peakG = 0f) }
  }

  override fun onSensorChanged(event: SensorEvent) {
    if (event.sensor.type != Sensor.TYPE_ACCELEROMETER) return
    val now = SystemClock.elapsedRealtime()
    if (now - lastEmitElapsedMs < 80L) return

    val x = event.values[0]
    val y = event.values[1]
    val z = event.values[2]

    if (!gravityInit) {
      gravity[0] = x
      gravity[1] = y
      gravity[2] = z
      gravityInit = true
      return
    }

    val alpha = 0.80f
    gravity[0] = alpha * gravity[0] + (1f - alpha) * x
    gravity[1] = alpha * gravity[1] + (1f - alpha) * y
    gravity[2] = alpha * gravity[2] + (1f - alpha) * z

    val lx = x - gravity[0]
    val ly = y - gravity[1]
    val lz = z - gravity[2]
    val linearSq = lx * lx + ly * ly + lz * lz
    val g = if (linearSq < 0.15f) {
      0f
    } else {
      sqrt(linearSq) / SensorManager.GRAVITY_EARTH
    }

    if (abs(g - lastEmittedG) < 0.04f && g <= _telemetry.value.peakG) return
    lastEmitElapsedMs = now
    lastEmittedG = g

    _telemetry.update { state ->
      state.copy(
        currentG = g,
        peakG = maxOf(state.peakG, g),
      )
    }
  }

  override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
