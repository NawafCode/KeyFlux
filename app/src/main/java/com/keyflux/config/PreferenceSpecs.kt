package com.keyflux.config

// Every KeyFlux setting shown in SettingsActivity, in on-screen order.
//
// The settings screen, the status report, and the tests all read from here, so
// adding a key means it gets shown, validated, and tested.
internal object PreferenceSpecs {

    sealed class Item {
        abstract val key: String
    }

    data class Toggle(
        override val key: String,
        val default: Boolean
    ) : Item()

    data class Number(
        override val key: String,
        val default: String
    ) : Item()

    data class Action(
        override val key: String
    ) : Item()

    const val KEY_FORCE_STOP = "keyflux_force_stop_btn"
    const val KEY_STATUS = "keyflux_status_report"
    const val KEY_SUPPORTED = "keyflux_supported_versions"
    const val KEY_UPDATE = "keyflux_check_updates"
    const val KEY_PROFILE_MANAGER = "keyflux_profile_manager"
    const val KEY_MACRO_MANAGER = "keyflux_macro_manager"
    const val KEY_LOG_SWITCH = "keyflux_log_switch"

    val items: List<Item> = listOf(
        Toggle("keyflux_enable_multilingual", false),
        Toggle("keyflux_metered_downloads", false),
        Toggle("keyflux_enable_floating", false),
        Toggle("keyflux_enable_access_point", false),
        Toggle("keyflux_enable_amoled", false),
        Toggle("keyflux_enable_grammar", false),
        Toggle("keyflux_enable_ai", false),
        Number("keyflux_clip_days", "3"),
        Number("keyflux_clip_size", "10"),
        Toggle("keyflux_secure_clipboard", false),
        Toggle("keyflux_paste_sanitize", false),
        Toggle("keyflux_enable_emoji_kitchen", false),
        Toggle("keyflux_force_incognito", false),
        Toggle("keyflux_airplane_mode", false),
        Toggle("keyflux_block_telemetry", false),
        Toggle("keyflux_enable_privacy", false),
        Toggle("keyflux_enable_date_macro", true),
        Toggle("keyflux_enable_macros", false),
        Action(KEY_MACRO_MANAGER),
        Toggle("keyflux_enable_undo", false),
        Action(KEY_PROFILE_MANAGER),
        Action(KEY_FORCE_STOP),
        Action(KEY_UPDATE),
        Action(KEY_STATUS),
        Action(KEY_SUPPORTED),
        Toggle(KEY_LOG_SWITCH, false)
    )

    // separate category at the bottom of the screen
    val experimentalToggles: List<Toggle> = listOf(
        Toggle("keyflux_enable_inline_suggestions", false),
        Toggle("keyflux_enable_proactive_emoji", false),
        Toggle("keyflux_enable_tflite_engine", false),
        Toggle("keyflux_enable_fast_access", false)
    )

    val switchKeys: List<String> = items.filterIsInstance<Toggle>().map { it.key }
    val inputKeys: List<String> = items.filterIsInstance<Number>().map { it.key }
    val experimentalKeys: List<String> = experimentalToggles.map { it.key }
    val actionKeys: List<String> = items.filterIsInstance<Action>().map { it.key }

    // Display value for every toggle and number row, falling back to its default.
    // Macros and profiles hold JSON and are edited through their own dialogs.
    fun valuesWithDefaults(prefs: Map<String, Any>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (item in items.filterIsInstance<Toggle>() + experimentalToggles) {
            out[item.key] = (prefs[item.key] as? Boolean ?: item.default).toString()
        }
        for (item in items.filterIsInstance<Number>()) {
            out[item.key] = (prefs[item.key] ?: item.default).toString()
        }
        return out
    }
}
