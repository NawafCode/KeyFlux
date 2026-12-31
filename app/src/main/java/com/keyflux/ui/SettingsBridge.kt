package com.keyflux.ui

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import com.keyflux.PluginEntry
import com.keyflux.util.CompatibilityManager

// Read-only diagnostics channel living in the Gboard process. SettingsActivity
// asks for live hook health; Gboard answers with raw data only (no text is
// formatted here) plus any v1.1.3 settings still waiting to be migrated.
// Settings are never written through this bridge.
internal class SettingsBridge(private val plugin: PluginEntry) : BroadcastReceiver() {

    companion object {
        const val ACTION = "com.keyflux.SETTINGS"

        // Signature permission from our manifest. Asking for the sender's package
        // instead does not work: Android hides KeyFlux from Gboard.
        const val PERMISSION = "com.keyflux.permission.SETTINGS"
        const val EXTRA_FAILED_HOOKS = "failed_hooks"
        const val EXTRA_UNAVAILABLE_FLAGS = "unavailable_flags"
        const val EXTRA_VERSION_CODE = "version_code"
        const val EXTRA_VERSION_NAME = "version_name"
        const val EXTRA_LAST_PACKAGE = "last_package"
        const val EXTRA_LEGACY_PREFS = "legacy_prefs"
        const val EXTRA_HOOK_STATS = "hook_stats"
    }

    private var registeredOn: Context? = null
    private var closed = false

    @Synchronized
    fun register(context: Context) {
        if (closed || registeredOn != null) return
        try {
            val filter = IntentFilter(ACTION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(this, filter, PERMISSION, null, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(this, filter, PERMISSION, null)
            }
            registeredOn = context
            plugin.logAlways("settings bridge ok")
        } catch (t: Throwable) {
            plugin.logAlways("settings bridge failed: ${t.message}")
        }
    }

    // a receiver left behind would keep the old module generation alive;
    // setting closed stops a posted register() from running after shutdown
    @Synchronized
    fun unregister() {
        closed = true
        try {
            registeredOn?.unregisterReceiver(this)
        } catch (t: Throwable) {
            plugin.log("settings bridge unregister: ${t.message}")
        }
        registeredOn = null
    }

    override fun onReceive(context: Context, intent: Intent) {
        try {
            if (!isOrderedBroadcast) return
            val legacy = plugin.prefs.readLegacyPreferences(context)
            val reply = Bundle().apply {
                putStringArrayList(EXTRA_FAILED_HOOKS, ArrayList(plugin.failedHooks))
                putStringArrayList(EXTRA_UNAVAILABLE_FLAGS, ArrayList(plugin.unavailableFlags))
                putLong(EXTRA_VERSION_CODE, plugin.versionCode)
                putString(EXTRA_VERSION_NAME, CompatibilityManager.getVersionName(context))
                putBundle(EXTRA_HOOK_STATS, plugin.health.snapshotBundle())
                plugin.lastFocusedPackage?.let { putString(EXTRA_LAST_PACKAGE, it) }
                if (legacy.isNotEmpty()) {
                    putBundle(EXTRA_LEGACY_PREFS, Bundle().apply {
                        for ((k, v) in legacy) putString(k, v.toString())
                    })
                }
            }
            setResult(Activity.RESULT_OK, null, reply)
        } catch (t: Throwable) {
            plugin.logAlways("settings bridge request failed: ${t.message}")
        }
    }
}
