package com.example.smartbar

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager
import com.example.lsposed.ModuleBridge

object FloatingAppLauncher {

  // WindowConfiguration.WINDOWING_MODE_FREEFORM = 5
  private const val WINDOWING_MODE_FREEFORM = 5

  fun launchApp(
    context: Context,
    packageName: String,
    asFloatingWindow: Boolean,
  ): Boolean {
    val pm = context.packageManager
    val baseIntent = pm.getLaunchIntentForPackage(packageName) ?: return false
    val bounds = computeFloatingBounds(context)

    if (asFloatingWindow) {
      // 1. If LSPosed is active, delegate to system_server which owns MANAGE_ACTIVITY_TASKS
      //    so Android strictly honors WINDOWING_MODE_FREEFORM instead of Split Screen or Fullscreen.
      if (ModuleBridge.isModuleActive()) {
        val sysIntent = Intent(ModuleBridge.ACTION_LAUNCH_FLOATING_APP).apply {
          addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
          putExtra("packageName", packageName)
          putExtra("left", bounds.left)
          putExtra("top", bounds.top)
          putExtra("right", bounds.right)
          putExtra("bottom", bounds.bottom)
        }
        context.sendBroadcast(sysIntent)
        return true
      }

      // 2. Direct ActivityOptions freeform launch (NEVER use FLAG_ACTIVITY_LAUNCH_ADJACENT — that opens Split View!)
      val launchIntent = Intent(baseIntent).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        putExtra(ModuleBridge.EXTRA_FREEFORM_MAGIC, true)
      }

      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
        val freeformStarted = runCatching {
          val options = ActivityOptions.makeBasic()
          options.setLaunchBounds(bounds)
          val setModeMethod = ActivityOptions::class.java.getMethod(
            "setLaunchWindowingMode",
            Int::class.javaPrimitiveType,
          )
          setModeMethod.invoke(options, WINDOWING_MODE_FREEFORM)
          context.startActivity(launchIntent, options.toBundle())
          true
        }.getOrDefault(false)
        if (freeformStarted) return true
      }
    }

    val normalIntent = Intent(baseIntent).apply {
      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    return runCatching {
      context.startActivity(normalIntent)
      true
    }.getOrDefault(false)
  }

  @Suppress("DEPRECATION")
  fun computeFloatingBounds(context: Context): Rect {
    val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    val (width, height) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      val b = wm.currentWindowMetrics.bounds
      b.width() to b.height()
    } else {
      val dm = DisplayMetrics()
      wm.defaultDisplay.getMetrics(dm)
      dm.widthPixels to dm.heightPixels
    }

    val winW = (width * 0.80f).toInt().coerceAtLeast(480)
    val winH = (height * 0.62f).toInt().coerceAtLeast(640)
    val left = ((width - winW) / 2).coerceAtLeast(24)
    val top = ((height - winH) / 2).coerceAtLeast(84)
    return Rect(left, top, left + winW, top + winH)
  }
}
