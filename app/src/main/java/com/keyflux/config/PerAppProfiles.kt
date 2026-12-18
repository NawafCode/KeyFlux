package com.keyflux.config

import org.json.JSONObject

// Per-app flag overrides: a JSON object of package -> { flag -> boolean }.
//
// The map functions are pure and unit tested; the JSON wrapper runs only inside
// Gboard. A profile forces a flag for whatever app is focused, and wins over
// the global toggle because it is checked first in the flag evaluator.

object PerAppProfiles {

    const val PREF_KEY = "keyflux_profile_overrides"

    // Live hook-backed toggles that take effect immediately on app switch
    // (unlike Gboard flags that Gboard may cache at startup).
    val liveToggleKeys: List<String> = listOf(
        "keyflux_force_incognito",
        "keyflux_secure_clipboard",
        "keyflux_paste_sanitize",
        "keyflux_enable_macros",
        "keyflux_enable_undo",
        "keyflux_enable_date_macro"
    )

    // the value a profile forces for a flag or live toggle in a package, or null when unset
    fun overrideFor(profiles: Map<String, Map<String, Any>>, pkg: String?, flag: String): Boolean? =
        pkg?.let { profiles[it]?.get(flag) as? Boolean }

    // flat override map from toggle states: live toggles are stored under their
    // own key, flag toggles expand to every flag they control
    fun buildProfile(toggleStates: Map<String, Boolean>): Map<String, Boolean> {
        val out = HashMap<String, Boolean>()
        for ((toggle, on) in toggleStates) {
            if (toggle in liveToggleKeys) out[toggle] = on
            for (flag in FlagCatalog.featureFlags[toggle].orEmpty()) out[flag] = on
        }
        return out
    }

    fun parse(json: String?): Map<String, Map<String, Any>> {
        if (json.isNullOrBlank()) return emptyMap()
        val root = try {
            JSONObject(json)
        } catch (t: Throwable) {
            return emptyMap()
        }
        val out = HashMap<String, Map<String, Any>>()
        for (pkg in root.keys()) {
            val flags = root.optJSONObject(pkg) ?: continue
            val map = HashMap<String, Any>()
            for (flag in flags.keys()) {
                (flags.get(flag) as? Boolean)?.let { map[flag] = it }
            }
            if (map.isNotEmpty()) out[pkg] = map
        }
        return out
    }

    fun serialize(profiles: Map<String, Map<String, Any>>): String {
        val root = JSONObject()
        for ((pkg, flags) in profiles) {
            val obj = JSONObject()
            for ((flag, value) in flags) if (value is Boolean) obj.put(flag, value)
            root.put(pkg, obj)
        }
        return root.toString()
    }
}
