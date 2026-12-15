package com.keyflux

// Settings sections KeyFlux injects into, as resource names.
//
// Gboard keeps these names in its resources, so they survive R8 and only the
// section id changes per build. The old anchor list guessed pref_key_* keys;
// none of the multilingual/preferences/theme ones exist in 18.8.3.
internal object SectionProfile {

    // first present name wins, same behaviour the old anchor list had
    private val names: Map<String, List<String>> = mapOf(
        "language" to listOf("settings_header_language", "pref_key_languages"),
        "preferences" to listOf("settings_header_preferences", "pref_key_preferences", "pref_key_advanced"),
        "theme" to listOf("settings_header_theme", "pref_key_theme"),
        "correction" to listOf("settings_header_correction", "pref_key_text_correction"),
        "clipboard" to listOf("settings_header_clipboard", "pref_key_clipboard"),
        "expression" to listOf("settings_header_expression", "pref_key_emojis_and_gifs", "pref_key_emoji"),
        "privacy" to listOf("settings_header_privacy", "pref_key_privacy"),
        "help" to listOf("settings_header_help_and_feedback", "settings_header_about", "settings_header_rate_us",
            "pref_key_help_and_feedback", "pref_key_about")
    )

    // The main settings list is recognisable by any of these. The language row
    // alone was enough on every build seen so far.
    val MAIN_MARKERS: List<String> = listOf("settings_header_language", "settings_header_theme")

    val sections: Set<String> = names.keys

    fun names(section: String): List<String> = names[section].orEmpty()

    // A header key proves this is the main settings screen. Prefix match, not
    // equality: the marker list is the language/theme headers and those are
    // the only ones shipped on every build.
    fun isMarker(key: String): Boolean =
        MAIN_MARKERS.any { key == it || key.startsWith(it + "_") }

    // Resource names are not locale text; the package argument only scopes the
    // lookup. 0 means the build does not have this section.
    interface Lookup {
        fun id(name: String): Int
    }

    // Header resource ids as the build's resources hold them. Measured from
    // 18.8.3.1022711984 and 18.8.4.1022711984 (aapt2 dump resources; identical
    // resources.arsc). Not derived at runtime: on some devices getIdentifier
    // answers 0 for every name, and the fallback has to exist before that.
    private class Measured(
        val versionCode: Long,
        val versionName: String,
        val ids: Map<String, Int>
    )

    private val headers188 = mapOf(
        "settings_header_language" to 0x7f140a6d,
        "settings_header_preferences" to 0x7f140a71,
        "settings_header_theme" to 0x7f140a76,
        "settings_header_correction" to 0x7f140a65,
        "settings_header_clipboard" to 0x7f140a64,
        "settings_header_expression" to 0x7f140a68,
        "settings_header_privacy" to 0x7f140a72,
        "settings_header_help_and_feedback" to 0x7f140a6b,
        "settings_header_about" to 0x7f140a61,
        "settings_header_rate_us" to 0x7f140a73
    )

    private val measured = listOf(
        Measured(176125038L, "18.8.3.1022711984", headers188),
        Measured(176125094L, "18.8.4.1022711984", headers188)
    )

    fun measuredIds(versionCode: Long): Map<String, Int> =
        measured.firstOrNull { it.versionCode == versionCode }?.ids.orEmpty()

    fun resolve(section: String, lookup: Lookup): Pair<String, Int>? {
        for (name in names(section)) {
            val id = lookup.id(name)
            if (id != 0) return name to id
        }
        return null
    }

    // Row keys present on the main screen, used to tell it apart from a
    // sub-screen. Pure so the decision stays testable off-device.
    fun hasMainMarker(presentKeys: Collection<String>): Boolean =
        MAIN_MARKERS.any { it in presentKeys }
}
