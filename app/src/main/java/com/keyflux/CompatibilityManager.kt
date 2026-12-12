package com.keyflux

import android.content.Context
import android.os.Build
import java.util.Locale

// Version/device info. Only used for logging, nothing depends on it.
internal object CompatibilityManager {

    private val heavyOem = setOf(
        "samsung", "xiaomi", "redmi", "poco", "huawei", "honor", "oppo", "realme", "vivo", "iqoo"
    )

    val sdkInt: Int get() = Build.VERSION.SDK_INT

    val androidVersion: String get() = Build.VERSION.RELEASE

    // ROOT locale: a Turkish device would turn "samsung" into a dotless mess
    val manufacturer: String get() = Build.MANUFACTURER.lowercase(Locale.ROOT)

    val hasAggressiveOem: Boolean get() = heavyOem.any { manufacturer.contains(it) }

    // Samsung has its own clipboard service next to the AOSP manager
    val isSamsung: Boolean get() = manufacturer.contains("samsung")

    fun getVersionCode(context: Context): Long = try {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
        else @Suppress("DEPRECATION") info.versionCode.toLong()
    } catch (e: Exception) {
        -1L
    }

    fun getVersionName(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"
    } catch (e: Exception) {
        "unknown"
    }
}
