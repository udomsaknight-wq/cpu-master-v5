package com.cpumaster.monitor

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.webkit.JavascriptInterface

class NativeBridge(
    private val activity: MainActivity,
    private val monitor: HardwareMonitor
) {
    private val prefs = activity.getSharedPreferences("cpu_master_prefs", Context.MODE_PRIVATE)

    @JavascriptInterface
    fun getSnapshot(): String {
        return try {
            monitor.collectTelemetry().toString()
        } catch (_: Throwable) {
            "{}"
        }
    }

    @JavascriptInterface
    fun boostMemory(): String {
        return try {
            monitor.cleanBackgroundMemory().toString()
        } catch (_: Throwable) {
            "{\"freedMb\":0,\"attemptedApps\":0,\"availGbAfter\":0}"
        }
    }

    @JavascriptInterface
    fun boostMemoryAsync() {
        activity.runBoostAsync()
    }

    @JavascriptInterface
    fun openUsageAccessSettings() {
        monitor.invalidateAppsCache()
        launchSafe(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS), Intent(Settings.ACTION_SETTINGS))
    }

    @JavascriptInterface
    fun openAppDetails(packageName: String) {
        if (packageName.isBlank()) return
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:$packageName")
        }
        launchSafe(intent, null)
    }

    @JavascriptInterface
    fun openBatterySaverSettings() {
        launchSafe(Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS), Intent(Settings.ACTION_SETTINGS))
    }

    private fun launchSafe(primary: Intent, fallback: Intent?) {
        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
            try {
                activity.startActivity(primary)
            } catch (_: Throwable) {
                if (fallback != null) {
                    try {
                        activity.startActivity(fallback)
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    @JavascriptInterface
    fun getAlertThreshold(): Int {
        return prefs.getInt("bat_temp_threshold", 45)
    }

    @JavascriptInterface
    fun setAlertThreshold(tempC: Int) {
        prefs.edit().putInt("bat_temp_threshold", tempC.coerceIn(38, 55)).apply()
    }

    @JavascriptInterface
    fun getBatteryAlertThreshold(): Int {
        return prefs.getInt("bat_temp_threshold", 45)
    }

    @JavascriptInterface
    fun setBatteryAlertThreshold(tempC: Int) {
        prefs.edit().putInt("bat_temp_threshold", tempC.coerceIn(38, 55)).apply()
    }

    @JavascriptInterface
    fun getCpuAlertThreshold(): Int {
        return prefs.getInt("cpu_temp_threshold", 75)
    }

    @JavascriptInterface
    fun setCpuAlertThreshold(tempC: Int) {
        prefs.edit().putInt("cpu_temp_threshold", tempC.coerceIn(55, 95)).apply()
    }

    @JavascriptInterface
    fun isVibrateAlertEnabled(): Boolean {
        return prefs.getBoolean("vibrate_enabled", false)
    }

    @JavascriptInterface
    fun setVibrateAlertEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("vibrate_enabled", enabled).apply()
    }

    @JavascriptInterface
    fun setThemeBars(isDark: Boolean) {
        activity.runOnUiThread {
            if (!activity.isFinishing && !activity.isDestroyed) {
                activity.applySystemBars(isDark)
            }
        }
    }

    @JavascriptInterface
    fun vibrateAlert() {
        if (!prefs.getBoolean("vibrate_enabled", false)) return
        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val vm = activity.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                    vm?.defaultVibrator?.vibrate(
                        VibrationEffect.createOneShot(140, VibrationEffect.DEFAULT_AMPLITUDE)
                    )
                } else {
                    @Suppress("DEPRECATION")
                    val v = activity.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        v?.vibrate(VibrationEffect.createOneShot(140, VibrationEffect.DEFAULT_AMPLITUDE))
                    } else {
                        @Suppress("DEPRECATION")
                        v?.vibrate(140)
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }
}
