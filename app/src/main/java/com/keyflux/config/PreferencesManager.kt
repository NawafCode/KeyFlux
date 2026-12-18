package com.keyflux.config

import android.content.Context
import android.content.SharedPreferences
import com.keyflux.PluginEntry
import com.keyflux.util.MacroEngine
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

// Read-only preference store inside the hooked Gboard process.
//
// Authoritative source: libxposed API 102 XposedModule#getRemotePreferences
// ("keyflux_prefs"), written only by SettingsActivity in com.keyflux. A live
// OnSharedPreferenceChangeListener applies changes without restarting Gboard.
//
// Direct Boot resilience: every remote snapshot is mirrored to Gboard's
// DeviceProtectedStorage ("keyflux_prefs_mirror"). Before first unlock (when
// remote preferences may be unavailable), KeyFlux reads from the mirror.
//
// Backwards compatibility: v1.1.3 kept settings in Gboard's "keyflux_prefs"
// file. They are used until remote preferences hold data, and SettingsActivity
// pulls them once through SettingsBridge to migrate them.
internal class PreferencesManager(private val plugin: PluginEntry) {

    companion object {
        const val DEFAULT_NUM = 10
        const val DEFAULT_CLIP_DAYS = 3
        const val MAX_CLIP_SIZE = 1000
        const val MAX_CLIP_DAYS = 36500

        private const val LEGACY_SP_NAME = "keyflux_prefs"
        private const val MIRROR_SP_NAME = "keyflux_prefs_mirror"
        private const val DAY_MS = 24 * 60 * 60 * 1000L

        fun resolveClipboardTextSize(prefs: Map<String, Any>): Int =
            (prefs["keyflux_clip_size"] as? Int ?: DEFAULT_NUM).coerceIn(1, MAX_CLIP_SIZE)

        fun resolveClipboardTextTime(prefs: Map<String, Any>): Long {
            val days = prefs["keyflux_clip_days"] as? Int ?: DEFAULT_CLIP_DAYS
            return if (days <= 0) -1L else days.coerceAtMost(MAX_CLIP_DAYS) * DAY_MS
        }

        // Value from the input dialog, or null when rejected. Size refuses 0
        // (it would empty the list view), retention accepts 0 as "forever".
        fun sanitizeNumericInput(key: String, text: String): Int? {
            val value = text.trim().toIntOrNull() ?: return null
            return when (key) {
                "keyflux_clip_size" -> value.takeIf { it in 1..MAX_CLIP_SIZE }
                "keyflux_clip_days" -> value.takeIf { it in 0..MAX_CLIP_DAYS }
                else -> value
            }
        }

        private val SEPARATORS = Regex("[\\s-]")

        // word boundaries, otherwise "opinion" matches "pin"
        private val LATIN_WORDS = Regex(
            "\\b(otp|password|passcode|passwd|pin|token|secret|2fa|mfa|verification|" +
                "authentication|authenticator|auth code)\\b",
            RegexOption.IGNORE_CASE
        )

        // Arabic glues prefixes (al, wa, bi) onto words, so match whole phrases
        private val ARABIC_WORDS = listOf(
            "رمز التحقق", "رمز تحقق", "رمز التفعيل", "رمز تفعيل", "رمز الدخول",
            "رمز التوثيق", "كود التحقق", "كود التفعيل", "كود الدخول",
            "كلمة المرور", "كلمة السر", "رقم سري", "الرقم السري"
        )

        fun detectSensitiveText(text: String): Boolean {
            val trimmed = text.trim()
            if (trimmed.length in 4..8 && trimmed.all { it.isDigit() }) return true

            val digits = trimmed.replace(SEPARATORS, "")
            if (digits.length in 12..19 && digits.all { it.isDigit() }) return true

            if (LATIN_WORDS.containsMatchIn(trimmed)) return true
            return ARABIC_WORDS.any { trimmed.contains(it) }
        }

        // Only string columns: the 13-digit timestamp column would otherwise
        // match the card-number rule and block every clip.
        fun containsSensitiveClip(values: Map<String, Any?>): Boolean =
            values.values.any { it is String && detectSensitiveText(it) }
    }

    // written from settings / remote listener, read from Gboard worker threads
    @Volatile
    internal var prefsMap: MutableMap<String, Any> = ConcurrentHashMap()

    private val migrated = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    @Volatile
    private var remotePrefsRef: SharedPreferences? = null

    @Volatile
    private var remoteListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    internal fun getSafeSharedPreferences(context: Context, name: String): SharedPreferences {
        // device protected storage keeps the file readable before unlock
        val storage = context.createDeviceProtectedStorageContext()
        if (migrated.add(name)) {
            try {
                storage.moveSharedPreferencesFrom(context, name)
            } catch (e: Exception) {
                plugin.log("migration failed: ${e.message}")
            }
        }
        return storage.getSharedPreferences(name, Context.MODE_PRIVATE)
    }

    internal fun loadPreferences(context: Context) {
        try {
            val appCtx = context.applicationContext ?: context
            val mirrorSp = getSafeSharedPreferences(appCtx, MIRROR_SP_NAME)
            val legacySp = getSafeSharedPreferences(appCtx, LEGACY_SP_NAME)
            val mirrorMap = RemotePrefsStore.readMap(mirrorSp.all)
            val legacyMap = RemotePrefsStore.readMap(legacySp.all)

            val remoteSp = plugin.safeRemotePreferences(RemotePrefsStore.PREFS_GROUP)
            var loaded: Map<String, Any>? = null

            if (remoteSp != null) {
                attachRemoteListener(appCtx, remoteSp)
                val remoteMap = try {
                    RemotePrefsStore.readMap(remoteSp.all)
                } catch (_: Throwable) {
                    emptyMap()
                }
                val remoteReady = remoteMap.isNotEmpty() ||
                    runCatching { remoteSp.getBoolean(RemotePrefsStore.KEY_MIGRATED_V2, false) }.getOrDefault(false)

                if (remoteReady) {
                    loaded = remoteMap
                    mirrorSnapshot(mirrorSp, remoteMap)
                    plugin.log("prefs loaded from remote: ${remoteMap.size}")
                } else if (legacyMap.isNotEmpty()) {
                    loaded = legacyMap
                    mirrorSnapshot(mirrorSp, legacyMap)
                    plugin.log("prefs loaded from legacy (${legacyMap.size} keys, awaiting migration)")
                } else {
                    loaded = mirrorMap
                    plugin.log("prefs loaded from remote (empty): 0")
                }
            }

            if (loaded == null) {
                loaded = if (mirrorMap.isNotEmpty()) mirrorMap else legacyMap
                plugin.log("prefs loaded from DE fallback: ${loaded.size}")
            }

            val map = ConcurrentHashMap<String, Any>()
            map.putAll(loaded)
            prefsMap = map
            applyDerivedState(map)
        } catch (t: Throwable) {
            plugin.logAlways("prefs load failed: ${t.message}")
        }
    }

    private fun attachRemoteListener(appCtx: Context, remoteSp: SharedPreferences) {
        if (remotePrefsRef === remoteSp && remoteListener != null) return
        unregisterRemoteListener()

        val mirrorSp = getSafeSharedPreferences(appCtx, MIRROR_SP_NAME)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { sp, changedKey ->
            try {
                if (changedKey == RemotePrefsStore.KEY_MIGRATED_V2) return@OnSharedPreferenceChangeListener
                val snapshot = RemotePrefsStore.readMap(sp.all)
                val next = ConcurrentHashMap<String, Any>()
                next.putAll(snapshot)
                prefsMap = next
                applyDerivedState(next)
                mirrorSnapshot(mirrorSp, snapshot)
                plugin.log("remote pref updated: ${changedKey ?: "*"} (${snapshot.size})")
            } catch (t: Throwable) {
                plugin.log("remote pref listener failed: ${t.message}")
            }
        }
        try {
            remoteSp.registerOnSharedPreferenceChangeListener(listener)
            remotePrefsRef = remoteSp
            remoteListener = listener
        } catch (t: Throwable) {
            plugin.log("remote listener register failed: ${t.message}")
        }
    }

    // Must be called in PluginEntry#onHotReloading so the retired module
    // generation's listener does not pin the old ClassLoader in memory.
    internal fun unregisterRemoteListener() {
        val sp = remotePrefsRef
        val listener = remoteListener
        remotePrefsRef = null
        remoteListener = null
        if (sp != null && listener != null) {
            runCatching { sp.unregisterOnSharedPreferenceChangeListener(listener) }
        }
    }

    private fun applyDerivedState(map: Map<String, Any>) {
        plugin.profiles = PerAppProfiles.parse(map[PerAppProfiles.PREF_KEY] as? String)
        plugin.userMacros = MacroEngine.parse(map[MacroEngine.PREF_USER_MACROS] as? String)
        plugin.syncAmoledHooks()
    }

    private fun mirrorSnapshot(mirrorSp: SharedPreferences, values: Map<String, Any>) {
        try {
            val editor = mirrorSp.edit().clear()
            for ((k, v) in values) RemotePrefsStore.writeEntry(editor, k, v)
            editor.apply()
        } catch (_: Throwable) {
            // best-effort DE cache
        }
    }

    // v1.1.3 settings still sitting in Gboard's own storage, handed to
    // SettingsActivity once through SettingsBridge so it can migrate them.
    internal fun readLegacyPreferences(context: Context): Map<String, Any> = try {
        val appCtx = context.applicationContext ?: context
        RemotePrefsStore.readMap(getSafeSharedPreferences(appCtx, LEGACY_SP_NAME).all)
    } catch (_: Throwable) {
        emptyMap()
    }

    private fun effective(key: String, default: Boolean = false): Boolean =
        PerAppProfiles.overrideFor(plugin.profiles, plugin.currentPackage, key)
            ?: (prefsMap[key] as? Boolean ?: default)

    internal val clipboardTextSize: Int get() = resolveClipboardTextSize(prefsMap)
    internal val clipboardTextTime: Long get() = resolveClipboardTextTime(prefsMap)
    internal val logSwitch: Boolean get() = prefsMap["keyflux_log_switch"] as? Boolean ?: false
    internal val enableAmoled: Boolean get() = prefsMap["keyflux_enable_amoled"] as? Boolean ?: false
    internal val forceIncognito: Boolean get() = effective("keyflux_force_incognito")
    internal val secureClipboard: Boolean get() = effective("keyflux_secure_clipboard")
    internal val pasteSanitize: Boolean get() = effective("keyflux_paste_sanitize")
    internal val enableMacros: Boolean get() = effective("keyflux_enable_macros")
    internal val enableDateMacro: Boolean get() = effective("keyflux_enable_date_macro", default = true)
    internal val airplaneMode: Boolean get() = prefsMap["keyflux_airplane_mode"] as? Boolean ?: false
    internal val enableUndo: Boolean get() = effective("keyflux_enable_undo")
    internal val blockTelemetry: Boolean get() = prefsMap["keyflux_block_telemetry"] as? Boolean ?: false
}
