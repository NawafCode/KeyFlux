package com.keyflux

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Base64
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

// Preference read/write.
//
// Values are stored as strings with the type kept in a "<key>_type" entry.
// Values written by releases before 1.1.0 were obfuscated with a fixed key; they
// are decrypted once and rewritten as plain text.
internal class PreferencesManager(private val plugin: PluginEntry) {

    companion object {
        const val DEFAULT_NUM = 10
        const val DEFAULT_CLIP_DAYS = 3
        const val MAX_CLIP_SIZE = 1000
        const val MAX_CLIP_DAYS = 36500

        private const val SP_NAME = "keyflux_prefs"
        private const val DAY_MS = 24 * 60 * 60 * 1000L

        private val legacyKey = SecretKeySpec("K3yFluxSecur3Slt".toByteArray(), "AES")
        private val legacyIv = IvParameterSpec("IvFluxParamsSalt".toByteArray())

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

        private val BASE64_SHAPE = Regex("^[A-Za-z0-9+/]+=*$")

        private fun decryptLegacy(value: String): String {
            // AES-CBC ciphertext is at least 16 bytes (>= 24 Base64 chars).
            if (value.length < 24 || value.length % 4 != 0 || !BASE64_SHAPE.matches(value)) return value
            return try {
                val raw = Base64.decode(value, Base64.NO_WRAP)
                if (raw.isEmpty() || raw.size % 16 != 0) return value
                val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                cipher.init(Cipher.DECRYPT_MODE, legacyKey, legacyIv)
                val out = String(cipher.doFinal(raw), Charsets.UTF_8)
                val valid = out.isNotEmpty() && out.none {
                    it == '\uFFFD' || (it.code < 0x20 && it != '\n' && it != '\r' && it != '\t')
                }
                if (valid) out else value
            } catch (e: Exception) {
                value
            }
        }
    }

    // written from the settings screen, read from Gboard worker threads
    @Volatile
    internal var prefsMap: MutableMap<String, Any> = ConcurrentHashMap()

    // newKeySet() needs API 24, this form works everywhere
    private val migrated = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    internal fun getSafeSharedPreferences(context: Context, name: String): SharedPreferences {
        // device protected storage keeps the file readable before unlock; it
        // only exists from API 24
        if (Build.VERSION.SDK_INT >= 24) {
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
        return context.getSharedPreferences(name, Context.MODE_PRIVATE)
    }

    internal fun loadPreferences(context: Context) {
        try {
            val sp = getSafeSharedPreferences(context, SP_NAME)
            val map = ConcurrentHashMap<String, Any>()

            for ((key, raw) in sp.all) {
                if (key.endsWith("_type") || raw == null) continue
                if (raw !is String) {
                    map[key] = raw
                    continue
                }
                val plain = decryptLegacy(raw)
                if (plain != raw) sp.edit().putString(key, plain).apply()

                val type = sp.getString(key + "_type", null)
                    ?: if (key.startsWith("keyflux_clip_")) "int" else "boolean"
                map[key] = when (type) {
                    "boolean" -> plain.toBoolean()
                    "int" -> plain.toIntOrNull() ?: 0
                    "long" -> plain.toLongOrNull() ?: 0L
                    "float" -> plain.toFloatOrNull() ?: 0f
                    else -> plain
                }
            }
            prefsMap = map
            plugin.log("prefs loaded: ${map.size}")
        } catch (t: Throwable) {
            plugin.logAlways("prefs load failed: ${t.message}")
        }
    }

    internal fun savePreference(context: Context, key: String, value: Any) {
        try {
            val type = when (value) {
                is Boolean -> "boolean"
                is Int -> "int"
                is Long -> "long"
                is Float -> "float"
                else -> "string"
            }
            val raw = value.toString()
            getSafeSharedPreferences(context, SP_NAME).edit()
                .putString(key, raw)
                .putString(key + "_type", type)
                .apply()
            prefsMap[key] = value
            // Never log preference values: custom macros or profiles may hold private text.
            plugin.log("pref saved: $key ($type, len=${raw.length})")
        } catch (t: Throwable) {
            plugin.logAlways("pref save failed: ${t.message}")
        }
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
