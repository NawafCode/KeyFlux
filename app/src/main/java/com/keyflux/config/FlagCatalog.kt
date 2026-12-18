package com.keyflux.config

// Gboard flags behind the KeyFlux toggles.
//
// Key = preference key, value = flags forced by it. At startup the dex is
// scanned: flags missing from the installed Gboard are recorded and their
// toggle is disabled, so the UI never offers a switch that does nothing.
//
// Only names Gboard registers as flags belong here. Preference keys look the
// same in the dex, pass the scan, and never reach ReadConfig.
object FlagCatalog {

    val featureFlags: Map<String, List<String>> = mapOf(
        "keyflux_enable_ai" to listOf(
            "enable_ai_core_llm",
            "enable_emojify_settings_option", "enable_custom_sticker_tab",
            "enable_animated_emoji_content_suggestions",
            "show_animated_emoji_in_expression_moment",
            "enable_emojify_language_tags", "enable_emojify_model_language_tags",
            "enable_dynamic_art_language_tags",
            "enable_tenor_trending_term_v2_for_language_tags",
            "enable_writing_tools_v2", "enable_writing_tools_v2_on_toolbar",
            "enable_writing_tools_replace_button", "enable_writing_tools_my_style",
            "enable_writing_tools_my_style_plus", "enable_writing_tools_suggest_style",
            "writing_tools_v2_enable_smart_reply_panel",
            "writing_tools_v2_enable_suggested_instructions",
            "writing_tools_v2_show_pi_label"
        ),
        "keyflux_enable_grammar" to listOf(
            "enable_grammar_checker", "enable_on_device_proofread",
            "enable_llm_based_grammar_checker", "enable_writing_tools_cooperative_mode",
            "enable_text_conversion", "enable_highlight_voice_reconversion_composing_text",
            "nga_enable_undo_delete",
            "enable_pk_auto_correction_locales",
            "writing_helper_enable_proofread_lock"
        ),
        "keyflux_enable_multilingual" to listOf(
            "enable_crank_for_first_supported_locale_in_multilingual",
            "enable_crank_for_primary_locale_in_multilingual",
            "enable_speech_enhancement_for_multilang_users"
        ),
        "keyflux_enable_floating" to listOf(
            "enable_auto_float_keyboard_in_landscape",
            "enable_auto_float_keyboard_in_multi_window",
            "enable_auto_float_keyboard_in_freeform",
            "enable_split_keyboard_on_tablet_large"
        ),
        "keyflux_enable_emoji_kitchen" to listOf(
            "enable_emoji_kitchen_browse_entry_point_v2",
            "enable_emoji_kitchen_for_zero_state_emojis", "enable_embedded_photo_picker",
            "enable_play_emoji_kitchen_mix_animation"
        ),
        "keyflux_enable_access_point" to listOf(
            "enable_access_points_menu_redesign", "enable_access_point_keyboard"
        ),
        "keyflux_metered_downloads" to listOf(
            "allow_language_pack_downloads_on_metered_connections",
            "allow_metered_small_speech_pack_downloads",
            "force_speech_language_pack_updates"
        ),
        "keyflux_enable_inline_suggestions" to listOf(
            "enable_inline_suggestions_on_decoder_side",
            "enable_multiword_predictions_as_inline_from_crank_cifg",
            "enable_inline_suggestions_on_client_side",
            "enable_inline_suggestions_space_animation_only",
            "enable_inline_suggestions_space_tooltip",
            "enable_inline_suggestions_with_ac_from_crank_cifg"
        ),
        "keyflux_enable_proactive_emoji" to listOf(
            "enable_expression_moment_proactive_emoji_kitchen_language_tags",
            "enable_expression_moment_language_tags"
        ),
        "keyflux_enable_tflite_engine" to listOf(
            "enable_nwp_tflite_engine", "enable_emoji_predictor_tflite_engine"
        ),
        "keyflux_enable_fast_access" to listOf(
            "enable_fast_access_bar"
        )
    )

    // forced true by privacy mode
    val privacyTrueFlags: List<String> = listOf(
        "disable_correction_storage",
        "deprecate_native_log_event"
    )

    // forced false by privacy mode
    val privacyFalseFlags: List<String> = listOf(
        "always_log_speed_stats",
        "enable_logging_for_emoji_search_query",
        "enable_internal_speech_enhancement_pii_logging",
        "enable_report_from_training_cache",
        "enable_spell_checker_training_cache",
        "enable_training_cache_metrics_processors",
        "enable_conversation_id_in_training_cache",
        "enable_auto_correction_stats",
        "enable_spatial_stats",
        "enable_spell_checker_stats",
        "enable_typo_stats",
        "enable_writing_tools_log_with_proofread"
    )

    // Forced on when ClipboardHooker hooks the unified clip list loader, and
    // forced off as a fallback so legacy SQLite limit rewriting stays active.
    val clipboardDefaultDisabledFlags: List<String> = listOf(
        "enable_clipboard_query_refactoring"
    )

    // Precomputed O(1) lookup tables for the ReadConfig hot path.
    val privacyTrueSet: Set<String> = privacyTrueFlags.toHashSet()
    val privacyFalseSet: Set<String> = privacyFalseFlags.toHashSet()
    val clipboardDefaultDisabledSet: Set<String> = clipboardDefaultDisabledFlags.toHashSet()

    val flagToToggle: Map<String, String> = LinkedHashMap<String, String>().apply {
        for ((toggleKey, flags) in featureFlags) {
            for (flag in flags) put(flag, toggleKey)
        }
    }

    val allManagedFlags: Set<String> =
        (flagToToggle.keys + privacyTrueSet + privacyFalseSet + clipboardDefaultDisabledSet).toHashSet()

    fun allFlagNames(): Set<String> = allManagedFlags
}
