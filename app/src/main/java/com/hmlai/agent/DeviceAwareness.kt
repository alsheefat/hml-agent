package com.hmlai.agent

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.StatFs
import org.json.JSONObject

/**
 * Stage 21: lightweight device context for autonomous planning.
 * This is descriptive only; it never performs a risky action by itself.
 */
object DeviceAwareness {
    fun snapshot(context: Context): JSONObject {
        val battery = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val batteryPct = battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val charging = battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_STATUS)?.let {
            it == BatteryManager.BATTERY_STATUS_CHARGING || it == BatteryManager.BATTERY_STATUS_FULL
        } ?: false

        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val network = connectivity?.activeNetwork
        val caps = network?.let { connectivity.getNetworkCapabilities(it) }
        val online = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val transport = when {
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "wifi"
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "cellular"
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "ethernet"
            else -> "offline"
        }

        val stat = StatFs(context.filesDir.absolutePath)
        val freeMb = (stat.availableBytes / (1024L * 1024L)).coerceAtLeast(0L)

        val now = java.util.Calendar.getInstance()
        return JSONObject().apply {
            put("battery_percent", batteryPct)
            put("charging", charging)
            put("network_online", online)
            put("network_transport", transport)
            put("free_storage_mb", freeMb)
            put("local_hour", now.get(java.util.Calendar.HOUR_OF_DAY))
            put("local_minute", now.get(java.util.Calendar.MINUTE))
            put("day_of_week", now.get(java.util.Calendar.DAY_OF_WEEK))
            put("accessibility_running", HmlAccessibilityService.isRunning())
            put("sims", org.json.JSONArray(SimCallHelper.describeAvailableSims(context)))
            put("target_apps", installedTargetApps(context))
            put("installed_apps", org.json.JSONArray(listLaunchableAppLabels(context)))
        }
    }

    private fun listLaunchableAppLabels(context: Context): List<String> {
        return try {
            val pm = context.packageManager
            pm.getInstalledApplications(PackageManager.GET_META_DATA)
                .filter { pm.getLaunchIntentForPackage(it.packageName) != null }
                .map { pm.getApplicationLabel(it).toString().trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .sorted()
                .take(60)
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun installedTargetApps(context: Context): JSONObject {
        val pm = context.packageManager
        val apps = JSONObject()
        val targets = linkedMapOf(
            "youtube" to "com.google.android.youtube",
            "instagram" to "com.instagram.android",
            "whatsapp" to "com.whatsapp",
            "telegram" to "org.telegram.messenger",
            "facebook" to "com.facebook.katana",
            "messenger" to "com.facebook.orca",
            "maps" to "com.google.android.apps.maps",
            "chrome" to "com.android.chrome",
            "spotify" to "com.spotify.music",
            "clock" to "com.google.android.deskclock",
            "calendar" to "com.google.android.calendar",
            "camera" to "com.google.android.GoogleCamera",
            "phone" to "com.google.android.dialer",
            "contacts" to "com.google.android.contacts"
        )
        for ((name, pkg) in targets) {
            apps.put(name, try {
                pm.getApplicationInfo(pkg, 0)
                true
            } catch (_: PackageManager.NameNotFoundException) {
                false
            })
        }
        return apps
    }
}
