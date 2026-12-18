package com.keyflux.config

import android.content.SharedPreferences
import com.keyflux.PluginEntry
import com.keyflux.util.MacroEngine
import io.github.libxposed.service.HookedTarget
import io.github.libxposed.service.HotReloadResult
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

// Settings store for the com.keyflux app process, backed by libxposed API 102
// XposedService#getRemotePreferences. SettingsActivity is the only writer;
// Gboard reads the same group read-only through XposedModule.
internal object RemotePrefsStore {

    const val PREFS_GROUP = "keyflux_prefs"
    const val KEY_MIGRATED_V2 = "_keyflux_migrated_v2"

    data class HotReloadSummary(
        val total: Int,
        val succeeded: Int,
        val inProgress: Int,
        val unsupported: Int,
        val failed: Int,
        val lastMessage: String?
    )

    private val toggleKeys: Set<String> =
        (PreferenceSpecs.items.filterIsInstance<PreferenceSpecs.Toggle>() +
            PreferenceSpecs.experimentalToggles).map { it.key }.toHashSet()

    private val numberKeys: Set<String> =
        PreferenceSpecs.items.filterIsInstance<PreferenceSpecs.Number>().map { it.key }.toHashSet()

    @Volatile
    private var service: XposedService? = null

    private val boundRegistered = AtomicBoolean(false)
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    // --- pure validation and conversion ---

    // Parses a raw string (legacy migration payload) into a typed, in-range
    // value. Unknown keys and invalid values return null.
    fun validateWrite(key: String?, rawValue: String?): Any? {
        if (key.isNullOrEmpty() || rawValue == null) return null
        return when {
            key in toggleKeys -> rawValue.toBooleanStrictOrNull()
            key in numberKeys -> PreferencesManager.sanitizeNumericInput(key, rawValue)
            key == PerAppProfiles.PREF_KEY -> normalizeJson(rawValue, PerAppProfiles::parse, PerAppProfiles::serialize)
            key == MacroEngine.PREF_USER_MACROS -> normalizeJson(rawValue, MacroEngine::parse, MacroEngine::serialize)
            else -> null
        }
    }

    private fun <T : Map<*, *>> normalizeJson(raw: String, parse: (String) -> T, serialize: (T) -> String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "{}"
        val parsed = parse(trimmed)
        return if (parsed.isEmpty() && trimmed != "{}") null else serialize(parsed)
    }

    // Reads native SharedPreferences values (Boolean/Int/Long/Float/String) or
    // v1.1.3 string-encoded values with a sibling "<key>_type" entry.
    fun readMap(all: Map<String, *>): MutableMap<String, Any> {
        val out = LinkedHashMap<String, Any>()
        for ((key, raw) in all) {
            if (key == KEY_MIGRATED_V2 || key.endsWith("_type") || raw == null) continue
            if (raw !is String) {
                out[key] = raw
                continue
            }
            val type = all[key + "_type"] as? String
                ?: when {
                    key in numberKeys -> "int"
                    key in toggleKeys -> "boolean"
                    else -> "string"
                }
            out[key] = when (type) {
                "boolean" -> raw.toBoolean()
                "int" -> raw.toIntOrNull() ?: 0
                "long" -> raw.toLongOrNull() ?: 0L
                "float" -> raw.toFloatOrNull() ?: 0f
                else -> raw
            }
        }
        return out
    }

    fun writeEntry(editor: SharedPreferences.Editor, key: String, value: Any) {
        when (value) {
            is Boolean -> editor.putBoolean(key, value)
            is Int -> editor.putInt(key, value)
            is Long -> editor.putLong(key, value)
            is Float -> editor.putFloat(key, value)
            else -> editor.putString(key, value.toString())
        }
        editor.remove(key + "_type")
    }

    // --- XposedService lifecycle (module app process only) ---

    fun ensureBound() {
        if (!boundRegistered.compareAndSet(false, true)) return
        try {
            XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
                override fun onServiceBind(bound: XposedService) {
                    service = bound
                    notifyListeners()
                }

                override fun onServiceDied(died: XposedService) {
                    if (service === died) service = null
                    notifyListeners()
                }
            })
        } catch (_: Throwable) {
            boundRegistered.set(false)
        }
    }

    fun addServiceListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeServiceListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyListeners() {
        for (l in listeners) runCatching { l() }
    }

    fun remotePreferences(): SharedPreferences? {
        val s = service ?: return null
        return try {
            if ((s.frameworkProperties and XposedService.PROP_CAP_REMOTE) == 0L) null
            else s.getRemotePreferences(PREFS_GROUP)
        } catch (_: Throwable) {
            null
        }
    }

    fun isRemoteAvailable(): Boolean = remotePreferences() != null

    fun readAll(): Map<String, Any> = try {
        remotePreferences()?.let { readMap(it.all) } ?: emptyMap()
    } catch (_: Throwable) {
        emptyMap()
    }

    fun save(key: String, value: Any): Boolean {
        val remote = remotePreferences() ?: return false
        return try {
            val editor = remote.edit()
            writeEntry(editor, key, value)
            editor.apply()
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun isMigrated(): Boolean = try {
        remotePreferences()?.getBoolean(KEY_MIGRATED_V2, false) == true
    } catch (_: Throwable) {
        false
    }

    // One-time import of v1.1.3 settings pulled from Gboard through
    // SettingsBridge. Never overwrites keys the user already set here.
    fun migrateOnce(entries: Map<String, Any>): Boolean {
        val remote = remotePreferences() ?: return false
        return try {
            if (remote.getBoolean(KEY_MIGRATED_V2, false)) return true
            val existing = remote.all
            val editor = remote.edit()
            for ((k, v) in entries) {
                if (!existing.containsKey(k)) writeEntry(editor, k, v)
            }
            editor.putBoolean(KEY_MIGRATED_V2, true)
            editor.apply()
            true
        } catch (_: Throwable) {
            false
        }
    }

    // --- libxposed API 102 running targets & live hot reload ---

    fun runningGboardTargets(): List<HookedTarget> {
        val s = service ?: return emptyList()
        return try {
            s.runningTargets.filter { it.processName == PluginEntry.PACKAGE_NAME }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun hotReloadGboard(onFinished: (HotReloadSummary) -> Unit) {
        val s = service
        val targets = if (s == null) emptyList() else runningGboardTargets()
        if (s == null || targets.isEmpty()) {
            onFinished(HotReloadSummary(0, 0, 0, 0, 0, null))
            return
        }

        val remaining = AtomicInteger(targets.size)
        val succeeded = AtomicInteger(0)
        val inProgress = AtomicInteger(0)
        val unsupported = AtomicInteger(0)
        val failed = AtomicInteger(0)
        val lastMessage = AtomicReference<String?>(null)

        fun finishIfDone() {
            if (remaining.decrementAndGet() == 0) {
                onFinished(
                    HotReloadSummary(
                        targets.size, succeeded.get(), inProgress.get(),
                        unsupported.get(), failed.get(), lastMessage.get()
                    )
                )
            }
        }

        for (target in targets) {
            try {
                s.hotReloadModule(target, null) { _, result ->
                    when (result.status()) {
                        HotReloadResult.Status.SUCCEEDED -> succeeded.incrementAndGet()
                        HotReloadResult.Status.IN_PROGRESS -> inProgress.incrementAndGet()
                        HotReloadResult.Status.UNSUPPORTED -> unsupported.incrementAndGet()
                        HotReloadResult.Status.FAILED,
                        HotReloadResult.Status.PROCESS_DIED -> {
                            failed.incrementAndGet()
                            result.message()?.takeIf { it.isNotBlank() }?.let { lastMessage.set(it) }
                        }
                    }
                    finishIfDone()
                }
            } catch (t: Throwable) {
                failed.incrementAndGet()
                t.message?.let { lastMessage.set(it) }
                finishIfDone()
            }
        }
    }
}
