package com.keyflux.util

import org.json.JSONObject

// Text macros: ";name" typed before a space expands to a stored value.
//
// The trigger and expansion are pure so they are unit tested; the resolver
// supplies the dynamic built-ins (dates, clipboard) from the hooker's context.

object MacroEngine {

    const val PREF_KEY = "keyflux_enable_macros"
    const val PREF_USER_MACROS = "keyflux_user_macros"
    const val DEFAULT_PREFIX = ';'

    private val RESERVED = setOf("undo", "redo")

    // The name after the prefix when `before` ends with "<prefix><name>" and the
    // prefix sits at a word boundary, or null when it is not a trigger.
    fun trigger(before: String, prefix: Char = DEFAULT_PREFIX): String? {
        val i = before.lastIndexOf(prefix)
        if (i < 0) return null
        if (i > 0 && !before[i - 1].isWhitespace()) return null
        val name = before.substring(i + 1)
        if (name.isEmpty() || name.any { it.isWhitespace() }) return null
        return name
    }

    // A user macro wins over the resolver; null means the trigger is unknown.
    fun expansion(name: String, userMacros: Map<String, String>, resolveDynamic: (String) -> String?): String? =
        userMacros[name] ?: resolveDynamic(name)

    fun normalizeName(raw: String): String? {
        val cleaned = raw.trim().removePrefix(DEFAULT_PREFIX.toString())
        if (cleaned.isEmpty() || cleaned.length > 32) return null
        if (cleaned.any { it.isWhitespace() }) return null
        if (cleaned.lowercase() in RESERVED) return null
        return cleaned
    }

    fun parse(json: String?): Map<String, String> {
        if (json.isNullOrBlank()) return emptyMap()
        val root = try {
            JSONObject(json)
        } catch (t: Throwable) {
            return emptyMap()
        }
        val out = LinkedHashMap<String, String>()
        for (rawKey in root.keys()) {
            val name = normalizeName(rawKey) ?: continue
            val value = root.optString(rawKey, "")
            if (value.isNotEmpty()) out[name] = value
        }
        return out
    }

    fun serialize(macros: Map<String, String>): String {
        val root = JSONObject()
        for ((name, value) in macros) {
            val key = normalizeName(name) ?: continue
            if (value.isNotEmpty()) root.put(key, value)
        }
        return root.toString()
    }
}
