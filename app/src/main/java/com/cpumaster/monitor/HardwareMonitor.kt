package com.cpumaster.monitor

import android.app.ActivityManager
import android.app.AppOpsManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class HardwareMonitor(private val context: Context) {

    private val cpuLock = Any()
    private var prevCpuTotal: Long = -1L
    private var prevCpuIdle: Long = -1L

    private val cacheLock = Any()
    private var lastAppsFetchMs: Long = 0L
    private var cachedApps: JSONObject? = null
    private var lastStorageFetchMs: Long = 0L
    private var cachedStorage: JSONObject? = null
    private var cachedStaticBrand: String? = null
    private var cachedStaticModel: String? = null
    private var cachedStaticSoc: String? = null
    private var cachedStaticAbi: String? = null

    private fun round1(v: Double): Double = (v * 10.0).roundToInt() / 10.0
    private fun round2(v: Double): Double = (v * 100.0).roundToInt() / 100.0

    fun collectTelemetry(): JSONObject {
        val root = JSONObject()
        val nowMs = SystemClock.elapsedRealtime()
        root.put("timestamp", System.currentTimeMillis())
        root.put("cpu", safeSection { readCpuInfo() })
        root.put("battery", safeSection { readBatteryInfo() })
        root.put("memory", safeSection { readMemoryInfo() })
        root.put("storage", safeSection { readStorageInfoCached(nowMs) })
        root.put("apps", safeSection { readRecentAppsCached(nowMs) })
        root.put("device", safeSection { readDeviceInfo() })
        return root
    }

    private fun safeSection(block: () -> JSONObject): JSONObject {
        return try {
            block()
        } catch (_: Throwable) {
            JSONObject()
        }
    }

    fun invalidateAppsCache() {
        synchronized(cacheLock) {
            lastAppsFetchMs = 0L
        }
    }

    private fun readCpuInfo(): JSONObject {
        val obj = JSONObject()
        val coreCount = max(1, min(32, Runtime.getRuntime().availableProcessors()))
        obj.put("coreCount", coreCount)

        val coresArr = JSONArray()
        var freqSumMHz = 0.0
        var activeFreqCount = 0
        var ratioSum = 0.0
        var ratioCount = 0

        for (i in 0 until coreCount) {
            val curKhz = readLongFile("/sys/devices/system/cpu/cpu$i/cpufreq/scaling_cur_freq")
            val maxKhz = readLongFile("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq")
                ?: readLongFile("/sys/devices/system/cpu/cpu$i/cpufreq/scaling_max_freq")
            val minKhz = readLongFile("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_min_freq")
                ?: readLongFile("/sys/devices/system/cpu/cpu$i/cpufreq/scaling_min_freq")
                ?: 0L
            val online = readLongFile("/sys/devices/system/cpu/cpu$i/online")

            val c = JSONObject()
            c.put("index", i + 1)
            c.put("online", online == null || online == 1L)

            if (curKhz != null && curKhz > 0L) {
                val curMhz = (curKhz / 1000.0).roundToInt()
                val maxMhz = if (maxKhz != null && maxKhz > 0L) (maxKhz / 1000.0).roundToInt() else curMhz
                val minMhz = (minKhz / 1000.0).roundToInt()
                val pct = if (maxMhz > minMhz) {
                    min(100.0, max(3.0, ((curMhz - minMhz).toDouble() / max(1, maxMhz - minMhz)) * 100.0))
                } else {
                    min(100.0, max(0.0, (curMhz.toDouble() / max(1, maxMhz)) * 100.0))
                }

                c.put("curMhz", curMhz)
                c.put("maxMhz", maxMhz)
                c.put("usagePct", pct.roundToInt())
                c.put("readable", true)

                freqSumMHz += curMhz
                activeFreqCount++
                ratioSum += pct
                ratioCount++
            } else {
                c.put("curMhz", JSONObject.NULL)
                c.put("maxMhz", if (maxKhz != null && maxKhz > 0L) (maxKhz / 1000.0).roundToInt() else JSONObject.NULL)
                c.put("usagePct", JSONObject.NULL)
                c.put("readable", false)
            }
            coresArr.put(c)
        }

        val procUsage = synchronized(cpuLock) { readProcStatUsageLocked() }
        val usagePct: Int?
        val usageSource: String
        when {
            procUsage != null -> {
                usagePct = procUsage.roundToInt().coerceIn(0, 100)
                usageSource = "/proc/stat"
            }
            ratioCount > 0 -> {
                usagePct = (ratioSum / ratioCount).roundToInt().coerceIn(0, 100)
                usageSource = "ความถี่แกน CPU จริง"
            }
            else -> {
                usagePct = null
                usageSource = "ระบบจำกัดสิทธิ์อ่าน CPU"
            }
        }

        obj.put("usagePct", usagePct ?: JSONObject.NULL)
        obj.put("usageSource", usageSource)
        obj.put(
            "avgGhz",
            if (activeFreqCount > 0) round2((freqSumMHz / activeFreqCount) / 1000.0)
            else JSONObject.NULL
        )
        obj.put("cores", coresArr)

        val (cpuTemp, tempSrc) = readCpuThermalTemp()
        obj.put("tempC", cpuTemp ?: JSONObject.NULL)
        obj.put("tempSource", tempSrc)

        try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val status = pm.currentThermalStatus
                obj.put("thermalStatusCode", status)
                obj.put("thermalStatusText", thermalStatusLabel(status))
            } else {
                obj.put("thermalStatusCode", -1)
                obj.put("thermalStatusText", "ปกติ")
            }
        } catch (_: Throwable) {
            obj.put("thermalStatusCode", -1)
            obj.put("thermalStatusText", "ปกติ")
        }

        return obj
    }

    private fun readProcStatUsageLocked(): Double? {
        return try {
            val line = File("/proc/stat").bufferedReader().use { it.readLine() } ?: return null
            if (!line.startsWith("cpu ")) return null
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size < 5) return null
            val user = parts[1].toLongOrNull() ?: return null
            val nice = parts[2].toLongOrNull() ?: return null
            val system = parts[3].toLongOrNull() ?: return null
            val idle = parts[4].toLongOrNull() ?: return null
            val iowait = parts.getOrNull(5)?.toLongOrNull() ?: 0L
            val irq = parts.getOrNull(6)?.toLongOrNull() ?: 0L
            val softirq = parts.getOrNull(7)?.toLongOrNull() ?: 0L
            val steal = parts.getOrNull(8)?.toLongOrNull() ?: 0L

            val total = user + nice + system + idle + iowait + irq + softirq + steal
            val idleAll = idle + iowait

            val result = if (prevCpuTotal >= 0L && total > prevCpuTotal && idleAll >= prevCpuIdle) {
                val deltaTotal = total - prevCpuTotal
                val deltaIdle = idleAll - prevCpuIdle
                if (deltaTotal > 0L) {
                    min(100.0, max(0.0, ((deltaTotal - deltaIdle).toDouble() / deltaTotal) * 100.0))
                } else null
            } else {
                null
            }
            prevCpuTotal = total
            prevCpuIdle = idleAll
            result
        } catch (_: Throwable) {
            null
        }
    }

    private fun readCpuThermalTemp(): Pair<Double?, String> {
        val preferredKeywords = listOf("cpu", "mtktscpu", "exynos", "ap_therm", "soc", "tsens", "big", "little", "core")
        val excludedKeywords = listOf("battery", "bms", "chg", "charger", "usb", "pmic", "pa_therm", "quiet", "wireless", "flash", "led")
        val cpuCandidates = mutableListOf<Double>()
        val fallbackCandidates = mutableListOf<Double>()

        try {
            val thermalDir = File("/sys/class/thermal")
            val zones = thermalDir.listFiles { f -> f.name.startsWith("thermal_zone") } ?: return Pair(null, "none")
            for (zone in zones) {
                val typeStr = try {
                    File(zone, "type").readText().trim().lowercase()
                } catch (_: Throwable) {
                    ""
                }
                if (excludedKeywords.any { typeStr.contains(it) }) continue

                val raw = readLongFile(File(zone, "temp").absolutePath) ?: continue
                if (raw <= 0L) continue

                val tempC = when {
                    raw >= 1000L -> raw / 1000.0
                    raw >= 150L -> raw / 10.0
                    else -> raw.toDouble()
                }
                if (tempC < 18.0 || tempC > 105.0) continue

                if (preferredKeywords.any { typeStr.contains(it) }) {
                    cpuCandidates.add(tempC)
                } else if (typeStr.isNotEmpty()) {
                    fallbackCandidates.add(tempC)
                }
            }
        } catch (_: Throwable) {
            return Pair(null, "none")
        }

        val chosen = when {
            cpuCandidates.isNotEmpty() -> Pair(median(cpuCandidates), "cpu")
            fallbackCandidates.isNotEmpty() -> Pair(median(fallbackCandidates), "sensor")
            else -> Pair(null, "none")
        }
        return if (chosen.first != null) Pair(round1(chosen.first!!), chosen.second) else Pair(null, "none")
    }

    private fun median(values: List<Double>): Double {
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2.0
    }

    private fun thermalStatusLabel(code: Int): String = when (code) {
        PowerManager.THERMAL_STATUS_NONE -> "ปกติ"
        PowerManager.THERMAL_STATUS_LIGHT -> "อุ่นเล็กน้อย"
        PowerManager.THERMAL_STATUS_MODERATE -> "อุ่นปานกลาง"
        PowerManager.THERMAL_STATUS_SEVERE -> "ร้อน (เริ่มลดความเร็ว)"
        PowerManager.THERMAL_STATUS_CRITICAL -> "ร้อนจัด"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "วิกฤต"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "เสี่ยงดับเครื่อง"
        else -> "ปกติ"
    }

    private fun readBatteryInfo(): JSONObject {
        val obj = JSONObject()
        val intent = try {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        } catch (_: Throwable) {
            null
        }
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager

        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) ((level * 100.0) / scale).roundToInt().coerceIn(0, 100) else 0

        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
            ?: BatteryManager.BATTERY_STATUS_UNKNOWN
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val plugText = when {
            status == BatteryManager.BATTERY_STATUS_FULL -> "ชาร์จเต็มแล้ว"
            plugged == BatteryManager.BATTERY_PLUGGED_AC -> "ชาร์จไฟบ้าน (AC)"
            plugged == BatteryManager.BATTERY_PLUGGED_USB -> "ชาร์จผ่าน USB"
            plugged == BatteryManager.BATTERY_PLUGGED_WIRELESS -> "ชาร์จไร้สาย"
            else -> "ใช้พลังงานแบตเตอรี่"
        }

        val tempRaw = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val tempCandidate = if (tempRaw != Int.MIN_VALUE) round1(tempRaw / 10.0) else null
        val tempC = if (tempCandidate != null && tempCandidate in 5.0..75.0) tempCandidate else null

        val voltRaw = intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1) ?: -1
        val voltCandidate = when {
            voltRaw > 100 -> round2(voltRaw / 1000.0)
            voltRaw > 0 -> round2(voltRaw.toDouble())
            else -> null
        }
        val voltageV = if (voltCandidate != null && voltCandidate in 2.0..6.0) voltCandidate else null

        val healthCode = intent?.getIntExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_UNKNOWN)
            ?: BatteryManager.BATTERY_HEALTH_UNKNOWN
        val healthText = when (healthCode) {
            BatteryManager.BATTERY_HEALTH_GOOD -> "ดี (ปกติ)"
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> "ร้อนเกินไป"
            BatteryManager.BATTERY_HEALTH_DEAD -> "แบตเตอรี่เสื่อม"
            BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "แรงดันเกิน"
            BatteryManager.BATTERY_HEALTH_COLD -> "เย็นเกินไป"
            BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "ผิดปกติ"
            else -> "ไม่ระบุ"
        }

        val technology = intent?.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY)?.takeIf { it.isNotBlank() } ?: "—"

        val rawCurrent = try {
            bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: Int.MIN_VALUE
        } catch (_: Throwable) {
            Int.MIN_VALUE
        }
        val currentMa: Int? = if (rawCurrent != Int.MIN_VALUE && rawCurrent != 0) {
            if (abs(rawCurrent) > 15000) rawCurrent / 1000 else rawCurrent
        } else {
            null
        }

        val chargeCounterUah = try {
            bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER) ?: Int.MIN_VALUE
        } catch (_: Throwable) {
            Int.MIN_VALUE
        }
        val remainingMah: Int? = if (chargeCounterUah != Int.MIN_VALUE && chargeCounterUah > 0) {
            chargeCounterUah / 1000
        } else {
            null
        }

        val powerW: Double? = if (voltageV != null && currentMa != null && abs(currentMa) > 0) {
            round2((abs(currentMa) / 1000.0) * voltageV)
        } else {
            null
        }

        var estMinutes: Long? = null
        try {
            if (isCharging && bm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val ms = bm.computeChargeTimeRemaining()
                if (ms in 60_000L..86_400_000L) estMinutes = ms / 60_000L
            } else if (!isCharging && remainingMah != null && currentMa != null && abs(currentMa) >= 20) {
                val hours = remainingMah.toDouble() / abs(currentMa).toDouble()
                if (hours in 0.05..200.0) estMinutes = (hours * 60.0).toLong()
            }
        } catch (_: Throwable) {
        }

        obj.put("levelPct", pct)
        obj.put("isCharging", isCharging)
        obj.put("plugText", plugText)
        obj.put("tempC", tempC ?: JSONObject.NULL)
        obj.put("voltageV", voltageV ?: JSONObject.NULL)
        obj.put("currentMa", currentMa ?: JSONObject.NULL)
        obj.put("powerW", powerW ?: JSONObject.NULL)
        obj.put("remainingMah", remainingMah ?: JSONObject.NULL)
        obj.put("healthText", healthText)
        obj.put("healthGood", healthCode == BatteryManager.BATTERY_HEALTH_GOOD)
        obj.put("technology", technology)
        obj.put("estMinutes", estMinutes ?: JSONObject.NULL)
        return obj
    }

    private fun readMemoryInfo(): JSONObject {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)

        val gb = 1024.0 * 1024.0 * 1024.0
        val totalGb = max(0.0, mi.totalMem / gb)
        val availGb = max(0.0, mi.availMem / gb)
        val usedGb = max(0.0, totalGb - availGb)
        val usedPct = if (mi.totalMem > 0L) ((usedGb / max(0.01, totalGb)) * 100.0).roundToInt().coerceIn(0, 100) else 0

        return JSONObject().apply {
            put("totalGb", round2(totalGb))
            put("usedGb", round2(usedGb))
            put("availGb", round2(availGb))
            put("usedPct", usedPct)
            put("lowMemory", mi.lowMemory)
            put("availBytes", mi.availMem)
        }
    }

    private fun readStorageInfoCached(nowMs: Long): JSONObject {
        synchronized(cacheLock) {
            val prev = cachedStorage
            if (prev != null && (nowMs - lastStorageFetchMs) < 10_000L) {
                return prev
            }
        }
        val fresh = readStorageInfo()
        synchronized(cacheLock) {
            cachedStorage = fresh
            lastStorageFetchMs = nowMs
        }
        return fresh
    }

    private fun readStorageInfo(): JSONObject {
        val stat = StatFs(Environment.getDataDirectory().path)
        val totalBytes = max(0L, stat.totalBytes)
        val availBytes = max(0L, stat.availableBytes)
        val usedBytes = max(0L, totalBytes - availBytes)

        val gb = 1000.0 * 1000.0 * 1000.0
        val totalGb = totalBytes / gb
        val usedGb = usedBytes / gb
        val availGb = availBytes / gb
        val usedPct = if (totalBytes > 0L) ((usedBytes.toDouble() / totalBytes.toDouble()) * 100.0).roundToInt().coerceIn(0, 100) else 0

        return JSONObject().apply {
            put("totalGb", round1(totalGb))
            put("usedGb", round1(usedGb))
            put("availGb", round1(availGb))
            put("usedPct", usedPct)
        }
    }

    fun hasUsageStatsPermission(): Boolean {
        return try {
            val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    context.packageName
                )
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    context.packageName
                )
            }
            mode == AppOpsManager.MODE_ALLOWED
        } catch (_: Throwable) {
            false
        }
    }

    private fun readRecentAppsCached(nowMs: Long): JSONObject {
        val granted = hasUsageStatsPermission()
        synchronized(cacheLock) {
            val prev = cachedApps
            if (prev != null && prev.optBoolean("permissionGranted") == granted && (nowMs - lastAppsFetchMs) < 15_000L) {
                return prev
            }
        }
        val fresh = readRecentApps(granted)
        synchronized(cacheLock) {
            cachedApps = fresh
            lastAppsFetchMs = nowMs
        }
        return fresh
    }

    private fun readRecentApps(granted: Boolean): JSONObject {
        val res = JSONObject()
        res.put("permissionGranted", granted)
        val list = JSONArray()

        if (granted) {
            try {
                val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
                val endTime = System.currentTimeMillis()
                val startTime = endTime - 1000L * 60L * 60L * 24L
                val stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, startTime, endTime)
                val pm = context.packageManager

                val merged = LinkedHashMap<String, Pair<Long, Long>>()
                stats?.forEach { u ->
                    val pkg = u.packageName ?: return@forEach
                    if (pkg == context.packageName) return@forEach
                    if (u.totalTimeInForeground <= 0L && u.lastTimeUsed <= 0L) return@forEach
                    val prev = merged[pkg]
                    if (prev == null) {
                        merged[pkg] = Pair(u.lastTimeUsed, u.totalTimeInForeground)
                    } else {
                        merged[pkg] = Pair(
                            max(prev.first, u.lastTimeUsed),
                            prev.second + u.totalTimeInForeground
                        )
                    }
                }

                val sorted = merged.entries
                    .filter { it.value.first > startTime }
                    .sortedByDescending { it.value.first }

                var count = 0
                for ((pkg, pair) in sorted) {
                    if (count >= 12) break
                    val appInfo = try {
                        pm.getApplicationInfo(pkg, 0)
                    } catch (_: Throwable) {
                        continue
                    }
                    val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                    val hasLauncher = try {
                        pm.getLaunchIntentForPackage(pkg) != null
                    } catch (_: Throwable) {
                        false
                    }
                    if (isSystem && !hasLauncher) continue

                    val label = try {
                        pm.getApplicationLabel(appInfo).toString()
                    } catch (_: Throwable) {
                        pkg
                    }
                    val item = JSONObject().apply {
                        put("name", label)
                        put("packageName", pkg)
                        put("foregroundMin", round1(pair.second / 60000.0))
                        put("lastUsedAgoMin", max(0L, (endTime - pair.first) / 60000L))
                    }
                    list.put(item)
                    count++
                }
            } catch (_: Throwable) {
            }
        }

        res.put("items", list)
        return res
    }

    private fun readDeviceInfo(): JSONObject {
        synchronized(cacheLock) {
            if (cachedStaticBrand == null) {
                cachedStaticBrand = (Build.MANUFACTURER ?: "").replaceFirstChar { it.uppercase() }
                cachedStaticModel = Build.MODEL ?: ""
                cachedStaticSoc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    Build.SOC_MODEL.ifBlank { Build.HARDWARE ?: "—" }
                } else {
                    Build.HARDWARE ?: "—"
                }
                cachedStaticAbi = Build.SUPPORTED_ABIS.firstOrNull() ?: "—"
            }
        }
        val powerSaveMode = try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.isPowerSaveMode
        } catch (_: Throwable) {
            false
        }
        val uptimeSec = max(0L, SystemClock.elapsedRealtime() / 1000L)

        return JSONObject().apply {
            put("brand", cachedStaticBrand)
            put("model", cachedStaticModel)
            put("androidVersion", Build.VERSION.RELEASE ?: "—")
            put("sdkInt", Build.VERSION.SDK_INT)
            put("soc", cachedStaticSoc)
            put("abi", cachedStaticAbi)
            put("powerSaveMode", powerSaveMode)
            put("uptimeSec", uptimeSec)
            put("appVersion", "3.0-stable")
            put("bridgeVersion", 3)
        }
    }

    @Suppress("DEPRECATION")
    fun cleanBackgroundMemory(): JSONObject {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val before = ActivityManager.MemoryInfo()
        am.getMemoryInfo(before)

        var attempted = 0
        try {
            val pm = context.packageManager
            val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val launchables = pm.queryIntentActivities(mainIntent, 0)
            val seen = HashSet<String>()
            for (ri in launchables) {
                val pkg = ri.activityInfo?.packageName ?: continue
                if (pkg == context.packageName || !seen.add(pkg)) continue
                val flags = ri.activityInfo?.applicationInfo?.flags ?: 0
                val isSystem = (flags and ApplicationInfo.FLAG_SYSTEM) != 0
                if (!isSystem) {
                    try {
                        am.killBackgroundProcesses(pkg)
                        attempted++
                    } catch (_: Throwable) {
                    }
                }
            }
        } catch (_: Throwable) {
        }

        val after = ActivityManager.MemoryInfo()
        am.getMemoryInfo(after)

        val freedBytes = max(0L, after.availMem - before.availMem)
        val freedMb = (freedBytes / (1024.0 * 1024.0)).roundToInt()

        return JSONObject().apply {
            put("freedMb", freedMb)
            put("attemptedApps", attempted)
            put("availGbAfter", round2(after.availMem / (1024.0 * 1024.0 * 1024.0)))
        }
    }

    private fun readLongFile(path: String): Long? {
        return try {
            File(path).readText().trim().toLongOrNull()
        } catch (_: Throwable) {
            null
        }
    }
}
