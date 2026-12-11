package com.sabet.cleaner.data

import android.content.Context
import android.content.SharedPreferences

enum class Order { OLDEST_FIRST, LARGEST_FIRST }

/** Simple settings store backed by SharedPreferences. */
class Prefs(context: Context) {
    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences("cleaner", Context.MODE_PRIVATE)

    /** Target used space in GB (decimal, like Android Settings shows). */
    var targetUsedGb: Int
        get() = sp.getInt("target_used_gb", 90)
        set(v) = sp.edit().putInt("target_used_gb", v).apply()

    var includeImages: Boolean
        get() = sp.getBoolean("inc_images", true)
        set(v) = sp.edit().putBoolean("inc_images", v).apply()

    var includeVideos: Boolean
        get() = sp.getBoolean("inc_videos", true)
        set(v) = sp.edit().putBoolean("inc_videos", v).apply()

    var includeAudio: Boolean
        get() = sp.getBoolean("inc_audio", true)
        set(v) = sp.edit().putBoolean("inc_audio", v).apply()

    /** Files newer than this many days are never offloaded. */
    var keepRecentDays: Int
        get() = sp.getInt("keep_recent_days", 30)
        set(v) = sp.edit().putInt("keep_recent_days", v).apply()

    var skipFavorites: Boolean
        get() = sp.getBoolean("skip_favorites", true)
        set(v) = sp.edit().putBoolean("skip_favorites", v).apply()

    var order: Order
        get() = runCatching { Order.valueOf(sp.getString("order", null) ?: "") }
            .getOrDefault(Order.OLDEST_FIRST)
        set(v) = sp.edit().putString("order", v.name).apply()

    var wifiOnly: Boolean
        get() = sp.getBoolean("wifi_only", true)
        set(v) = sp.edit().putBoolean("wifi_only", v).apply()

    var chargingOnly: Boolean
        get() = sp.getBoolean("charging_only", false)
        set(v) = sp.edit().putBoolean("charging_only", v).apply()

    var autoDaily: Boolean
        get() = sp.getBoolean("auto_daily", false)
        set(v) = sp.edit().putBoolean("auto_daily", v).apply()

    var accountEmail: String?
        get() = sp.getString("account_email", null)
        set(v) = sp.edit().putString("account_email", v).apply()

    var lastResult: String?
        get() = sp.getString("last_result", null)
        set(v) = sp.edit().putString("last_result", v).apply()

    fun cachedFolderId(key: String): String? = sp.getString("folder_$key", null)
    fun cacheFolderId(key: String, id: String?) =
        sp.edit().putString("folder_$key", id).apply()

    fun clearFolderCache() {
        val e = sp.edit()
        sp.all.keys.filter { it.startsWith("folder_") }.forEach { e.remove(it) }
        e.apply()
    }
}
