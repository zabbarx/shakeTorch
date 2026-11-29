package com.example.root

import com.example.lsposed.ModuleBridge
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class RootStatus {
  UNKNOWN,
  CHECKING,
  GRANTED,
  DENIED,
}

data class RootDiagnostics(
  val isRootGranted: Boolean = false,
  val suVersion: String = "Unknown",
  val isDozeWhitelisted: Boolean = false,
  val isRunInBackgroundAllowed: Boolean = false,
  val isStandbyActive: Boolean = false,
  val isFreeformEnabled: Boolean = false,
  val rawSummary: String = "",
)

data class RootCommandResult(
  val success: Boolean,
  val exitCode: Int,
  val output: String,
)

class RootManager {

  suspend fun runSuCommand(command: String, timeoutSeconds: Long = 8L): RootCommandResult =
    withContext(Dispatchers.IO) {
      runCatching {
        val process = ProcessBuilder("su", "-c", command)
          .redirectErrorStream(true)
          .start()

        val outputBuilder = StringBuilder()
        BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
          var line = reader.readLine()
          while (line != null) {
            if (outputBuilder.isNotEmpty()) outputBuilder.append('\n')
            outputBuilder.append(line)
            line = reader.readLine()
          }
        }

        val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) {
          process.destroyForcibly()
          return@withContext RootCommandResult(
            success = false,
            exitCode = -1,
            output = "Timed out after ${timeoutSeconds}s",
          )
        }
        val code = process.exitValue()
        RootCommandResult(
          success = code == 0,
          exitCode = code,
          output = outputBuilder.toString().trim(),
        )
      }.getOrElse { err ->
        RootCommandResult(
          success = false,
          exitCode = -1,
          output = err.message ?: "su binary not found",
        )
      }
    }

  suspend fun checkDiagnostics(packageName: String): RootDiagnostics = withContext(Dispatchers.IO) {
    val batchCmd = """
      id
      echo "__SEP__"
      su -v 2>/dev/null || echo "Rooted"
      echo "__SEP__"
      dumpsys deviceidle whitelist | grep "$packageName" || true
      echo "__SEP__"
      cmd appops get "$packageName" 2>/dev/null || true
      echo "__SEP__"
      am get-standby-bucket "$packageName" 2>/dev/null || true
      echo "__SEP__"
      settings get global enable_freeform_support 2>/dev/null || echo "0"
    """.trimIndent()

    val res = runSuCommand(batchCmd)
    val parts = res.output.split("__SEP__")
    val idOut = parts.getOrNull(0).orEmpty()
    if (!res.success || !idOut.contains("uid=0")) {
      return@withContext RootDiagnostics(
        isRootGranted = false,
        suVersion = "Not granted",
        rawSummary = res.output.ifBlank { "Root access unavailable or denied" },
      )
    }

    val suVer = parts.getOrNull(1)?.trim().orEmpty().ifBlank { "Rooted (uid=0)" }
    val whitelistOut = parts.getOrNull(2).orEmpty()
    val appOpsOut = parts.getOrNull(3).orEmpty()
    val bucketOut = parts.getOrNull(4)?.trim().orEmpty()
    val freeformOut = parts.getOrNull(5)?.trim().orEmpty()

    val isWhitelisted = whitelistOut.contains(packageName)
    val bgAllowed =
      appOpsOut.contains("RUN_IN_BACKGROUND: allow") ||
        appOpsOut.contains("RUN_ANY_IN_BACKGROUND: allow") ||
        !appOpsOut.contains("RUN_ANY_IN_BACKGROUND: ignore")
    val bucketActive = bucketOut in setOf("10", "5", "active", "ACTIVE", "exempted", "EXEMPTED")
    val freeformEnabled = freeformOut == "1"

    RootDiagnostics(
      isRootGranted = true,
      suVersion = suVer,
      isDozeWhitelisted = isWhitelisted,
      isRunInBackgroundAllowed = bgAllowed,
      isStandbyActive = bucketActive,
      isFreeformEnabled = freeformEnabled,
      rawSummary = "su=$suVer | whitelist=$isWhitelisted | freeform=$freeformEnabled | bucket=$bucketOut",
    )
  }

  suspend fun applyHardening(packageName: String, configJson: String): Pair<Boolean, List<String>> =
    withContext(Dispatchers.IO) {
      val logs = mutableListOf<String>()
      val escapedJson = configJson.replace("'", "'\"'\"'")
      val script = """
        id | grep -q "uid=0" || exit 10
        dumpsys deviceidle whitelist +$packageName && echo "[OK] Whitelist Doze" || echo "[WARN] Whitelist Doze"
        cmd appops set $packageName RUN_IN_BACKGROUND allow && echo "[OK] Allow Background Ops" || echo "[WARN] Allow Background Ops"
        cmd appops set $packageName RUN_ANY_IN_BACKGROUND allow && echo "[OK] Allow Any Background" || echo "[WARN] Allow Any Background"
        cmd appops set $packageName WAKE_LOCK allow && echo "[OK] Allow WakeLock Op" || echo "[WARN] Allow WakeLock Op"
        cmd appops set $packageName SYSTEM_ALERT_WINDOW allow && echo "[OK] Allow Smart Bar Overlay" || echo "[WARN] Allow Smart Bar Overlay"
        cmd appops set $packageName PROJECT_MEDIA allow && echo "[OK] Allow Media Capture" || echo "[WARN] Allow Media Capture"
        am set-standby-bucket $packageName active && echo "[OK] Set Active Standby Bucket" || echo "[WARN] Set Active Standby Bucket"
        settings put global enable_freeform_support 1 && echo "[OK] Enable Freeform Windows" || echo "[WARN] Enable Freeform Windows"
        settings put global force_resizable_activities 1 && echo "[OK] Force Resizable Windows" || echo "[WARN] Force Resizable Windows"
        printf '%s' '$escapedJson' > ${ModuleBridge.TMP_CONFIG_PATH} && chmod 0644 ${ModuleBridge.TMP_CONFIG_PATH} && echo "[OK] Sync Boot Config" || echo "[WARN] Sync Boot Config"
      """.trimIndent()

      val res = runSuCommand(script)
      if (!res.success && res.exitCode == 10) {
        logs += "Root check failed: su denied or unavailable"
        return@withContext false to logs
      }
      if (!res.success && res.output.isBlank()) {
        logs += "Root check failed: ${res.exitCode}"
        return@withContext false to logs
      }

      val lines = res.output.lines().filter { it.isNotBlank() }
      logs.addAll(lines)
      val allOk = lines.none { it.startsWith("[WARN]") }
      allOk to logs
    }

  suspend fun syncConfigFile(configJson: String): Boolean = withContext(Dispatchers.IO) {
    val escapedJson = configJson.replace("'", "'\"'\"'")
    val res = runSuCommand(
      "printf '%s' '$escapedJson' > ${ModuleBridge.TMP_CONFIG_PATH} && chmod 0644 ${ModuleBridge.TMP_CONFIG_PATH}",
    )
    res.success
  }

  suspend fun rebootDevice(): RootCommandResult = runSuCommand("svc power reboot || reboot")
}
