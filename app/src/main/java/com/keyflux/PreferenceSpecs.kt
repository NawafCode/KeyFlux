package com.keyflux

// Everything KeyFlux injects into Gboard's settings: keys and the section each
// one belongs to.
//
// The injector and the tests both read from here, so adding a key means it gets
// injected and tested. A section must exist in PluginEntry.SECTION_ANCHORS.
// Section names are plain strings on purpose, constants would create an init
// cycle between the two objects.
internal object PreferenceSpecs {

    sealed class Item {
        abstract val key: String
        abstract val section: String
    }

    data class Toggle(
        override val key: String,
        override val section: String,
        val default: Boolean
    ) : Item()

    data class Number(
        override val key: String,
        override val section: String,
        val default: String
    ) : Item()

    data class Action(
        override val key: String,
        override val section: String
    ) : Item()

    const val KEY_FORCE_STOP = "keyflux_force_stop_btn"
    const val KEY_STATUS = "keyflux_status_report"
    const val KEY_SUPPORTED = "keyflux_supported_versions"
    const val KEY_UPDATE = "keyflux_check_updates"
    const val KEY_PROFILE_MANAGER = "keyflux_profile_manager"
    const val KEY_MACRO_MANAGER = "keyflux_macro_manager"
    const val KEY_LOG_SWITCH = "keyflux_log_switch"
    const val KEY_FAILED_HOOKS_WARNING = "keyflux_failed_hooks_warning"
    const val KEY_UPDATE_BANNER = "keyflux_update_available"
    const val KEY_MAIN_HEADER = "keyflux_settings_header_main"
    const val KEY_EXPERIMENTAL_HEADER = "keyflux_settings_header_experimental"

    // order here is the on-screen order inside the section
    val items: List<Item> = listOf(
        Toggle("keyflux_enable_multilingual", "language", false),
        Toggle("keyflux_metered_downloads", "preferences", false),
        Toggle("keyflux_enable_floating", "preferences", false),
        Toggle("keyflux_enable_access_point", "theme", false),
        Toggle("keyflux_enable_amoled", "theme", false),
        Toggle("keyflux_enable_grammar", "correction", false),
        Toggle("keyflux_enable_ai", "correction", false),
        Number("keyflux_clip_days", "clipboard", "3"),
        Number("keyflux_clip_size", "clipboard", "10"),
        Toggle("keyflux_secure_clipboard", "clipboard", false),
        Toggle("keyflux_paste_sanitize", "clipboard", false),
        Toggle("keyflux_enable_emoji_kitchen", "expression", false),
        Toggle("keyflux_force_incognito", "privacy", false),
        Toggle("keyflux_airplane_mode", "privacy", false),
        Toggle("keyflux_block_telemetry", "privacy", false),
        Toggle("keyflux_enable_privacy", "privacy", false),
        Toggle("keyflux_enable_date_macro", "preferences", true),
        Toggle("keyflux_enable_macros", "preferences", false),
        Action(KEY_MACRO_MANAGER, "preferences"),
        Toggle("keyflux_enable_undo", "preferences", false),
        Action(KEY_PROFILE_MANAGER, "preferences"),
        Action(KEY_FORCE_STOP, "help"),
        Action(KEY_UPDATE, "help"),
        Action(KEY_STATUS, "help"),
        Action(KEY_SUPPORTED, "help"),
        Toggle(KEY_LOG_SWITCH, "help", false)
    )

    // separate section at the bottom of the list
    val experimentalToggles: List<Toggle> = listOf(
        Toggle("keyflux_enable_inline_suggestions", "experimental", false),
        Toggle("keyflux_enable_proactive_emoji", "experimental", false),
        Toggle("keyflux_enable_tflite_engine", "experimental", false),
        Toggle("keyflux_enable_fast_access", "experimental", false)
    )

    val switchKeys: List<String> = items.filterIsInstance<Toggle>().map { it.key }
    val inputKeys: List<String> = items.filterIsInstance<Number>().map { it.key }
    val actionKeys: List<String> = items.filterIsInstance<Action>().map { it.key }
    val experimentalKeys: List<String> = experimentalToggles.map { it.key }
    val bottomKeys: List<String> = items.filterIsInstance<Action>().map { it.key }
}
