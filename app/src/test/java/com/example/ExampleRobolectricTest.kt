package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.preferences.ShakeConfig
import com.example.preferences.ShakeDirection
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

  @Test
  fun `read string from context`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val appName = context.getString(R.string.app_name)
    assertEquals("ShakeTorch", appName)
  }

  @Test
  fun `shake config roundtrips through json and intent`() {
    val original = ShakeConfig(
      enabled = true,
      thresholdG = 2.8f,
      requiredShakes = 3,
      shakeDurationMs = 1500L,
      direction = ShakeDirection.LEFT_AND_RIGHT,
      cooldownMs = 950L,
      screenOffEnabled = true,
      zeroLagWakeLock = true,
      pocketGuard = true,
      vibrateEnabled = false,
      autoOffMinutes = 5,
      autoReviveEnabled = true,
    )
    val fromJson = ShakeConfig.fromJsonString(original.toJsonString())
    assertEquals(original, fromJson)

    val intent = original.putIntoIntent(android.content.Intent("test"))
    val fromIntent = ShakeConfig.fromIntent(intent)
    assertEquals(original, fromIntent)
  }
}
