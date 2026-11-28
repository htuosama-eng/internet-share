package com.osama.netshare

import android.content.Context
import android.content.SharedPreferences

/**
 * حصص الأجهزة واستهلاكها، محفوظة حسب عنوان MAC حتى تبقى بعد إعادة التشغيل.
 * الحصة 0 تعني بلا حد.
 */
class DeviceStore(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("netshare", Context.MODE_PRIVATE)

    @Synchronized
    fun getQuotaMb(mac: String): Long = prefs.getLong("quota_$mac", 0L)

    @Synchronized
    fun setQuotaMb(mac: String, mb: Long) {
        rememberMac(mac)
        prefs.edit().putLong("quota_$mac", mb.coerceAtLeast(0L)).apply()
    }

    @Synchronized
    fun isBlocked(mac: String): Boolean = prefs.getBoolean("blocked_$mac", false)

    @Synchronized
    fun setBlocked(mac: String, blocked: Boolean) {
        rememberMac(mac)
        prefs.edit().putBoolean("blocked_$mac", blocked).apply()
    }

    @Synchronized
    fun getUsedBytes(mac: String): Long = prefs.getLong("used_$mac", 0L)

    @Synchronized
    fun addUsedBytes(mac: String, bytes: Long) {
        if (bytes <= 0) return
        rememberMac(mac)
        val cur = prefs.getLong("used_$mac", 0L)
        prefs.edit().putLong("used_$mac", cur + bytes).apply()
    }

    @Synchronized
    fun resetUsed(mac: String) {
        prefs.edit().putLong("used_$mac", 0L).apply()
    }

    @Synchronized
    fun knownMacs(): Set<String> =
        prefs.getStringSet("macs", emptySet())?.toSet() ?: emptySet()

    private fun rememberMac(mac: String) {
        val set = prefs.getStringSet("macs", emptySet())?.toMutableSet() ?: mutableSetOf()
        if (set.add(mac)) {
            prefs.edit().putStringSet("macs", set).apply()
        }
    }

    companion object {
        fun formatBytes(bytes: Long): String {
            return when {
                bytes < 1024L -> "$bytes ب"
                bytes < 1024L * 1024L -> "%.1f ك.ب".format(bytes / 1024.0)
                bytes < 1024L * 1024L * 1024L -> "%.1f م.ب".format(bytes / (1024.0 * 1024.0))
                else -> "%.2f غ.ب".format(bytes / (1024.0 * 1024.0 * 1024.0))
            }
        }
    }
}
