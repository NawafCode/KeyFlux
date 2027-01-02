package com.keyflux.config

import com.keyflux.hooks.gboard.ThemeHooker

// Per-toggle account of why a row is or is not doing anything, from the same
// signals the settings screen uses: failed hooks, the build profile, and the
// dex scan. Pure: callers supply the localized text lookup.
internal object FeatureStatus {

    enum class State {
        ON,         // hooked, every flag this build has is overridden
        PARTIAL,    // hooked, but some flags are gone or a limit of Gboard still applies
        OFF,        // hooked but the toggle is off
        MISSING,    // every flag of this feature is gone from this build
        NO_HOOK     // the hooker that backs it failed
    }

    // One line of the status report: what the user would read in Gboard settings.
    data class Item(
        val toggle: String,
        val title: String,
        val state: State,
        val present: List<String>,
        val absent: List<String>,
        val note: String?,
        // set when the feature works but less than the title suggests
        val caveat: String? = null
    )

    // Hooks a row depends on. An empty set means the flag table alone decides.
    private val dependentHooks: Map<String, Set<String>> = mapOf(
        "keyflux_clip_days" to setOf("ClipboardHooker", "ContentResolver#query"),
        "keyflux_clip_size" to setOf("ClipboardHooker", "ContentResolver#query"),
        "keyflux_secure_clipboard" to setOf("ClipboardManager#getPrimaryClip"),
        "keyflux_force_incognito" to setOf("InputMethodService#onStartInput"),
        "keyflux_enable_amoled" to (setOf("ThemeHooker") + ThemeHooker.hookTags),
        "keyflux_enable_date_macro" to setOf("InputConnection"),
        "keyflux_enable_macros" to setOf("InputConnection"),
        "keyflux_paste_sanitize" to setOf("InputConnection"),
        "keyflux_enable_undo" to setOf("InputConnection"),
        "keyflux_airplane_mode" to setOf(
            "AirplaneMode",
            "NetworkBlocker",
            "AirplaneMode#URL.openConnection",
            "AirplaneMode#URL.openConnection(Proxy)",
            "AirplaneMode#Socket.connect",
            "AirplaneMode#Socket.connect(timeout)"
        ),
        "keyflux_block_telemetry" to setOf("TelemetryHooker")
    )

    // Rows whose hook is real but whose reach or side effects need explaining.
    // Secure clipboard covers this process only; Disable Personalized Learning
    // sets IME_FLAG_NO_PERSONALIZED_LEARNING, which makes Gboard disable voice
    // typing on affected fields.
    private val limitedReach: Map<String, String> = mapOf(
        "keyflux_secure_clipboard" to "status_note_keyboard_only",
        "keyflux_force_incognito" to "status_note_incognito_voice"
    )

    // Gboard shows no more recent copies than this unless its list is hooked.
    private const val GBOARD_CLIP_CAP = 5

    // Key of the note for a clipboard row that a limit built into Gboard still
    // affects, or null when the setting applies in full.
    fun clipLimitNote(toggle: String, clipSize: Int, failedHooks: Set<String>): String? = when {
        toggle == "keyflux_clip_size" && clipSize > GBOARD_CLIP_CAP &&
            ("ClipboardListLoader" in failedHooks || "ClipboardAdapterTrim" in failedHooks) ->
            "status_note_clip_size"
        // Gboard's cleanup deletes old rows by id, out of reach of the query hooks.
        toggle == "keyflux_clip_days" && "ClipboardRetentionLimit" in failedHooks ->
            "status_note_clip_days"
        else -> null
    }

    private fun flagsFor(toggle: String): List<String> = when (toggle) {
        "keyflux_enable_privacy" -> FlagCatalog.privacyTrueFlags + FlagCatalog.privacyFalseFlags
        else -> FlagCatalog.featureFlags[toggle].orEmpty()
    }

    // The strings table is keyed without the keyflux_ prefix; callers pass a
    // raw key here, so the prefix is stripped before a lookup.
    fun reachNote(key: String, text: (String) -> String): String? =
        limitedReach[key]?.let { text(it.removePrefix("keyflux_")) }

    // Localization key explaining why a row should be disabled in settings, or
    // null when the row is usable.
    fun unavailableReasonKey(
        toggle: String,
        failedHooks: Set<String>,
        unavailable: Set<String>,
        versionCode: Long
    ): String? {
        val retention = toggle == "keyflux_clip_days" || toggle == "keyflux_clip_size"
        val flags = flagsFor(toggle)
        return when {
            retention && dependentHooks[toggle].orEmpty().any { it in failedHooks } ->
                "feature_unavailable_clipboard"
            toggle == "keyflux_secure_clipboard" && "ClipboardManager#getPrimaryClip" in failedHooks ->
                "feature_unavailable_clipboard"
            toggle == "keyflux_enable_amoled" && dependentHooks[toggle].orEmpty().any { it in failedHooks } ->
                "feature_unavailable_theme"
            "Init" in failedHooks ->
                "state_nohook"
            flags.isNotEmpty() && "FlagsManager" in failedHooks ->
                "feature_unavailable_flags"
            flags.isNotEmpty() && !VersionCatalog.toggleAvailable(toggle, versionCode) ->
                "feature_unavailable_version"
            flags.isNotEmpty() && flags.all { it in unavailable } ->
                "feature_unavailable_version"
            dependentHooks[toggle].orEmpty().any { it in failedHooks } ->
                "state_nohook"
            else -> null
        }
    }

    // Toggles whose flags all come from the catalog and whose hook is either
    // FlagCatalog's absence scan or the per-feature hook above.
    fun stateOf(
        toggle: String,
        enabled: Boolean,
        failedHooks: Set<String>,
        unavailable: Set<String>,
        versionCode: Long,
        clipSize: Int = 0
    ): State {
        if ("Init" in failedHooks) return State.NO_HOOK
        val flags = flagsFor(toggle)
        if (flags.isNotEmpty()) {
            if ("FlagsManager" in failedHooks) return State.NO_HOOK
            if (!VersionCatalog.toggleAvailable(toggle, versionCode)) return State.MISSING
        }
        if (dependentHooks[toggle].orEmpty().any { it in failedHooks }) return State.NO_HOOK
        if (!enabled) return State.OFF
        if (flags.isNotEmpty() && flags.all { it in unavailable }) return State.MISSING
        // A build profile that has already lost some of the flags is enough to
        // call it partial, even before the scan finishes.
        val gone = VersionCatalog.absentFlags(toggle, versionCode)
        if (gone.isNotEmpty() || flags.any { it in unavailable }) return State.PARTIAL
        if (clipLimitNote(toggle, clipSize, failedHooks) != null) return State.PARTIAL
        return State.ON
    }

    // Every row KeyFlux can show, in spec order. text resolves a string key
    // ("<toggle>_title", "status_missing_prefix", caveat keys) to display text.
    fun items(
        prefs: Map<String, Any>,
        failedHooks: Set<String>,
        unavailable: Set<String>,
        versionCode: Long,
        text: (String) -> String
    ): List<Item> {
        val toggleSpecs = PreferenceSpecs.items.filterIsInstance<PreferenceSpecs.Toggle>() +
            PreferenceSpecs.experimentalToggles
        val defaults = toggleSpecs.associate { it.key to it.default }
        val toggles = toggleSpecs.map { it.key }
        val extra = PreferenceSpecs.items.filterIsInstance<PreferenceSpecs.Number>().map { it.key }
        val numberKeys = extra.toSet()
        val clipSize = PreferencesManager.resolveClipboardTextSize(prefs)

        return (toggles + extra).map { key ->
            // Number settings (retention days/size) apply their defaults whenever hooked.
            val enabled = if (key in numberKeys) true else (prefs[key] as? Boolean ?: defaults[key] ?: false)
            val flags = flagsFor(key)
            val absent = (VersionCatalog.absentFlags(key, versionCode) + flags.filter { it in unavailable }).distinct()
            Item(
                toggle = key,
                title = text(key.removePrefix("keyflux_") + "_title"),
                state = stateOf(key, enabled, failedHooks, unavailable, versionCode, clipSize),
                present = flags - absent.toSet(),
                absent = absent,
                note = if (absent.isEmpty()) null else text("status_missing_prefix") + absent.joinToString(", "),
                caveat = reachNote(key, text) ?: clipLimitNote(key, clipSize, failedHooks)?.let(text)
            )
        }
    }
}
