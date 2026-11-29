package com.example.flashlight

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.Looper

class FlashlightController(private val context: Context) {

  private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
  private val mainHandler = Handler(Looper.getMainLooper())
  @Volatile private var cachedRearCameraId: String? = null

  fun hasFlashHardware(): Boolean {
    return context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH) ||
      getRearFlashCameraId() != null
  }

  fun setTorchEnabled(enable: Boolean): Result<Boolean> = runCatching {
    val camId = getRearFlashCameraId()
      ?: error("No camera flash unit found on this device")
    cameraManager.setTorchMode(camId, enable)
    enable
  }

  fun registerTorchCallback(callback: CameraManager.TorchCallback) {
    runCatching {
      cameraManager.registerTorchCallback(callback, mainHandler)
    }
  }

  fun unregisterTorchCallback(callback: CameraManager.TorchCallback) {
    runCatching {
      cameraManager.unregisterTorchCallback(callback)
    }
  }

  private fun getRearFlashCameraId(): String? {
    cachedRearCameraId?.let { return it }
    return runCatching {
      for (id in cameraManager.cameraIdList) {
        val chars = cameraManager.getCameraCharacteristics(id)
        val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        val facing = chars.get(CameraCharacteristics.LENS_FACING)
        if (hasFlash && facing == CameraCharacteristics.LENS_FACING_BACK) {
          cachedRearCameraId = id
          return@runCatching id
        }
      }
      cameraManager.cameraIdList.firstOrNull { id ->
        cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
      }?.also { cachedRearCameraId = it }
    }.getOrNull()
  }
}
