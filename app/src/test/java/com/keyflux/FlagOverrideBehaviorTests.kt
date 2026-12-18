package com.keyflux

import com.keyflux.config.FlagCatalog
import com.keyflux.hooks.gboard.FlagsOverrideManager
import org.junit.Assert.*
import org.junit.Test

/* name extraction from obfuscated objects + override evaluation */
class FlagOverrideBehaviorTests {

    /* stand-ins for obfuscated Gboard flags */

    private data class ObfuscatedFlag(val a: String)

    private class FlagWithCustomField {
        val customName: String = "enable_multilingual_typing"
    }

    private open class BaseFlag
    private class NestedFlag : BaseFlag() {
        val flagName: String = "enable_grammar_checker"
    }

    private class EmptyFlag

    private class NullAField {
        @JvmField var a: String? = null
    }

    private class MultiStringFlag {
        val alpha: String = ""
        val beta: String = "enable_emojify"
        val gamma: String = "should_not_be_reached"
    }

    /* name extraction */

    @Test fun `extractFlagName from standard obfuscated object`() {
        val flag = ObfuscatedFlag("enable_ai_core_llm")
        assertEquals("enable_ai_core_llm", FlagsOverrideManager.extractFlagName(flag))
    }

    @Test fun `extractFlagName from object with custom field`() {
        val flag = FlagWithCustomField()
        assertEquals("enable_multilingual_typing", FlagsOverrideManager.extractFlagName(flag))
    }

    @Test fun `extractFlagName from deeply nested class`() {
        val flag = NestedFlag()
        assertEquals("enable_grammar_checker", FlagsOverrideManager.extractFlagName(flag))
    }

    @Test fun `extractFlagName returns null for empty string field`() {
        val flag = ObfuscatedFlag("")
        assertNull(FlagsOverrideManager.extractFlagName(flag))
    }

    @Test fun `extractFlagName returns null for object with no String fields`() {
        val flag = EmptyFlag()
        assertNull(FlagsOverrideManager.extractFlagName(flag))
    }

    @Test fun `extractFlagName returns null when field a is null and no other String field exists`() {
        assertNull(FlagsOverrideManager.extractFlagName(NullAField()))
    }

    @Test fun `extractFlagName skips empty fields and finds first non-empty`() {
        val flag = MultiStringFlag()
        assertEquals("enable_emojify", FlagsOverrideManager.extractFlagName(flag))
    }

    @Test fun `extractFlagName from data class with empty field then real name`() {
        data class Flag(val a: String, val b: String)
        val flag = Flag("", "enable_emoji_kitchen_browse")
        // After failing on "a" (empty), falls back to reflection finding first non-empty String
        assertEquals("enable_emoji_kitchen_browse", FlagsOverrideManager.extractFlagName(flag))
    }

    @Test fun `extractFlagName from simple String wrapper`() {
        data class SimpleFlag(val name: String)
        val flag = SimpleFlag("enable_split_keyboard")
        assertEquals("enable_split_keyboard", FlagsOverrideManager.extractFlagName(flag))
    }

    @Test fun `extractFlagName caches fields across repeated calls and ignores non-String field a`() {
        class NonStringA(@Suppress("unused") val a: Int, val realName: String)
        val first = NonStringA(1, "enable_ai_core_llm")
        val second = NonStringA(2, "enable_grammar_checker")
        assertEquals("enable_ai_core_llm", FlagsOverrideManager.extractFlagName(first))
        assertEquals("enable_grammar_checker", FlagsOverrideManager.extractFlagName(second))
        assertEquals("plain_string_flag", FlagsOverrideManager.extractFlagName("plain_string_flag"))
        assertNull(FlagsOverrideManager.extractFlagName(""))
    }

    /* override evaluation */

    @Test fun `unknown flag returns null (no override needed)`() {
        val prefs = mapOf<String, Any>()
        assertNull(FlagsOverrideManager.evaluateFlagOverride("some_random_unknown_flag", prefs))
    }

    @Test fun `empty flag name returns null`() {
        assertNull(FlagsOverrideManager.evaluateFlagOverride("", emptyMap()))
    }

    @Test fun `AI flags enabled returns true for all AI flags`() {
        val prefs = mapOf("keyflux_enable_ai" to true)
        val aiFlags = listOf(
            "enable_ai_core_llm",
            "enable_emojify_settings_option", "enable_custom_sticker_tab",
            "enable_animated_emoji_content_suggestions",
            "show_animated_emoji_in_expression_moment"
        )
        for (flag in aiFlags) {
            assertEquals("Flag $flag should be overridden to true", true, FlagsOverrideManager.evaluateFlagOverride(flag, prefs))
        }
    }

    @Test fun `invented custom sticker lol fix flag is not in the catalog`() {
        val prefs = mapOf("keyflux_enable_ai" to true)
        // enable_custom_sticker_lol_fix was a fabricated flag name: it must not
        // be overridden by any KeyFlux toggle.
        assertNull(FlagsOverrideManager.evaluateFlagOverride("enable_custom_sticker_lol_fix", prefs))
        assertFalse(FlagCatalog.allFlagNames().contains("enable_custom_sticker_lol_fix"))
    }

    @Test fun `AI language tag flags return wildcard string when enabled`() {
        val prefs = mapOf("keyflux_enable_ai" to true)
        val langTagFlags = listOf(
            "enable_emojify_language_tags", "enable_emojify_model_language_tags",
            "enable_dynamic_art_language_tags",
            "enable_tenor_trending_term_v2_for_language_tags"
        )
        for (flag in langTagFlags) {
            assertEquals("Flag $flag should be '*' when enabled", "*", FlagsOverrideManager.evaluateFlagOverride(flag, prefs))
        }
    }

    @Test fun `AI flags disabled returns null`() {
        val prefs = mapOf("keyflux_enable_ai" to false)
        assertNull(FlagsOverrideManager.evaluateFlagOverride("enable_ai_core_llm", prefs))
    }

    // --- Grammar flags ---

    @Test fun `Grammar flags enabled returns true`() {
        val prefs = mapOf("keyflux_enable_grammar" to true)
        val grammarFlags = listOf(
            "enable_grammar_checker", "enable_on_device_proofread",
            "enable_llm_based_grammar_checker", "enable_writing_tools_cooperative_mode",
            "enable_text_conversion", "enable_highlight_voice_reconversion_composing_text",
            "nga_enable_undo_delete"
        )
        for (flag in grammarFlags) {
            assertEquals("Flag $flag should be true", true, FlagsOverrideManager.evaluateFlagOverride(flag, prefs))
        }
    }

    @Test fun `Grammar locale flag returns wildcard instead of boolean`() {
        val prefs = mapOf("keyflux_enable_grammar" to true)
        assertEquals("*", FlagsOverrideManager.evaluateFlagOverride("enable_pk_auto_correction_locales", prefs))
    }

    // --- Privacy flags ---

    @Test fun `Privacy flags disable telemetry tracking`() {
        val prefs = mapOf("keyflux_enable_privacy" to true)
        val disabledFlags = listOf(
            "always_log_speed_stats", "enable_logging_for_emoji_search_query",
            "enable_internal_speech_enhancement_pii_logging",
            "enable_report_from_training_cache",
            "enable_spell_checker_training_cache", "enable_training_cache_metrics_processors",
            "enable_conversation_id_in_training_cache", "enable_auto_correction_stats",
            "enable_spatial_stats",
            "enable_spell_checker_stats", "enable_typo_stats",
            "enable_writing_tools_log_with_proofread"
        )
        for (flag in disabledFlags) {
            assertEquals("Flag $flag should be false", false, FlagsOverrideManager.evaluateFlagOverride(flag, prefs))
        }
    }

    @Test fun `Privacy flags enable disable_correction_storage`() {
        val prefs = mapOf("keyflux_enable_privacy" to true)
        val enabledFlags = listOf(
            "disable_correction_storage",
            "deprecate_native_log_event"
        )
        for (flag in enabledFlags) {
            assertEquals("Flag $flag should be true", true, FlagsOverrideManager.evaluateFlagOverride(flag, prefs))
        }
    }

    // --- Clipboard query refactoring ---

    @Test fun `clipboard query refactoring is forced off without a toggle`() {
        assertEquals(false, FlagsOverrideManager.evaluateFlagOverride("enable_clipboard_query_refactoring", emptyMap()))
        assertEquals(
            true,
            FlagsOverrideManager.evaluateFlagOverride(
                "enable_clipboard_query_refactoring", emptyMap(), clipboardListHooked = true
            )
        )
    }

    // --- Language tags special handling ---
    // The suffix-based wildcard/empty-string logic only applies when a flag also matches
    // a feature condition. These tests verify the behavior using real flags from feature lists.

    @Test fun `AI language_tags flag returns wildcard instead of boolean`() {
        val prefs = mapOf("keyflux_enable_ai" to true)
        // enable_emojify_language_tags ends with _language_tags and is in the AI list
        assertEquals("*", FlagsOverrideManager.evaluateFlagOverride("enable_emojify_language_tags", prefs))
    }

    @Test fun `AI locales flag returns wildcard instead of boolean`() {
        val prefs = mapOf("keyflux_enable_ai" to true)
        // enable_tenor_trending_term_v2_for_language_tags ends with _language_tags
        assertEquals("*", FlagsOverrideManager.evaluateFlagOverride("enable_tenor_trending_term_v2_for_language_tags", prefs))
    }

    @Test fun `non-matching flag with language_tags suffix returns null`() {
        // Flag not in any feature list, so suffix logic doesn't apply — returns null
        val prefs = mapOf("keyflux_enable_ai" to true)
        assertNull(FlagsOverrideManager.evaluateFlagOverride("unknown_flag_language_tags", prefs))
    }

    @Test fun `non-matching flag with locales suffix returns null`() {
        val prefs = mapOf("keyflux_enable_grammar" to true)
        assertNull(FlagsOverrideManager.evaluateFlagOverride("unknown_flag_locales", prefs))
    }

    @Test fun `non-matching flag with countries suffix returns null`() {
        val prefs = mapOf("keyflux_enable_grammar" to true)
        assertNull(FlagsOverrideManager.evaluateFlagOverride("unknown_flag_countries", prefs))
    }

    // --- Multilingual flags ---

    @Test fun `Multilingual flags enabled returns true`() {
        val prefs = mapOf("keyflux_enable_multilingual" to true)
        val mlFlags = listOf(
            "enable_crank_for_first_supported_locale_in_multilingual",
            "enable_crank_for_primary_locale_in_multilingual",
            "enable_speech_enhancement_for_multilang_users"
        )
        for (flag in mlFlags) {
            assertEquals("Flag $flag should be true", true, FlagsOverrideManager.evaluateFlagOverride(flag, prefs))
        }
    }

    // --- Floating keyboard flags ---

    @Test fun `Floating flags enabled returns true`() {
        val prefs = mapOf("keyflux_enable_floating" to true)
        val floatFlags = listOf(
            "enable_auto_float_keyboard_in_landscape",
            "enable_auto_float_keyboard_in_multi_window",
            "enable_auto_float_keyboard_in_freeform",
            "enable_split_keyboard_on_tablet_large"
        )
        for (flag in floatFlags) {
            assertEquals("Flag $flag should be true", true, FlagsOverrideManager.evaluateFlagOverride(flag, prefs))
        }
    }

    @Test fun `Emoji Kitchen flags enabled returns true`() {
        val prefs = mapOf("keyflux_enable_emoji_kitchen" to true)
        val emojiFlags = listOf(
            "enable_emoji_kitchen_browse_entry_point_v2",
            "enable_emoji_kitchen_for_zero_state_emojis", "enable_embedded_photo_picker",
            "enable_play_emoji_kitchen_mix_animation"
        )
        for (flag in emojiFlags) {
            assertEquals("Flag $flag should be true", true, FlagsOverrideManager.evaluateFlagOverride(flag, prefs))
        }
    }

    @Test fun `Access point flags enabled returns true`() {
        val prefs = mapOf("keyflux_enable_access_point" to true)
        val apFlags = listOf(
            "enable_access_points_menu_redesign", "enable_access_point_keyboard"
        )
        for (flag in apFlags) {
            assertEquals("Flag $flag should be true", true, FlagsOverrideManager.evaluateFlagOverride(flag, prefs))
        }
    }

    @Test fun `Metered downloads flags enabled returns true`() {
        val prefs = mapOf("keyflux_metered_downloads" to true)
        val meteredFlags = listOf(
            "allow_language_pack_downloads_on_metered_connections",
            "allow_metered_small_speech_pack_downloads",
            "force_speech_language_pack_updates"
        )
        for (flag in meteredFlags) {
            assertEquals("Flag $flag should be true", true, FlagsOverrideManager.evaluateFlagOverride(flag, prefs))
        }
    }

    @Test fun `Inline suggestions flags enabled returns true`() {
        val prefs = mapOf("keyflux_enable_inline_suggestions" to true)
        assertEquals(true, FlagsOverrideManager.evaluateFlagOverride("enable_inline_suggestions_on_decoder_side", prefs))
        assertEquals(true, FlagsOverrideManager.evaluateFlagOverride("enable_multiword_predictions_as_inline_from_crank_cifg", prefs))
    }

    @Test fun `Proactive emoji flags return wildcard`() {
        val prefs = mapOf("keyflux_enable_proactive_emoji" to true)
        for (flag in listOf(
            "enable_expression_moment_proactive_emoji_kitchen_language_tags",
            "enable_expression_moment_language_tags"
        )) {
            assertEquals("*", FlagsOverrideManager.evaluateFlagOverride(flag, prefs))
        }
    }

    @Test fun `TFLite engine flags enabled returns true`() {
        val prefs = mapOf("keyflux_enable_tflite_engine" to true)
        assertEquals(true, FlagsOverrideManager.evaluateFlagOverride("enable_nwp_tflite_engine", prefs))
        assertEquals(true, FlagsOverrideManager.evaluateFlagOverride("enable_emoji_predictor_tflite_engine", prefs))
    }

    @Test fun `Fast access flags enabled returns true`() {
        val prefs = mapOf("keyflux_enable_fast_access" to true)
        assertEquals(true, FlagsOverrideManager.evaluateFlagOverride("enable_fast_access_bar", prefs))
    }

    /* precedence */

    @Test fun `privacy telemetry disable takes precedence over AI flag`() {
        // When both privacy and AI are enabled, privacy telemetry flags should be disabled
        val prefs = mapOf("keyflux_enable_ai" to true, "keyflux_enable_privacy" to true)
        // enable_logging_for_emoji_search_query is in the privacy disabled list
        assertEquals(false, FlagsOverrideManager.evaluateFlagOverride("enable_logging_for_emoji_search_query", prefs))
    }

    @Test fun `grammar never turns on writing tools metrics`() {
        val flag = "enable_writing_tools_log_with_proofread"
        assertNull(FlagsOverrideManager.evaluateFlagOverride(flag, mapOf("keyflux_enable_grammar" to true)))
        val both = mapOf("keyflux_enable_grammar" to true, "keyflux_enable_privacy" to true)
        assertEquals(false, FlagsOverrideManager.evaluateFlagOverride(flag, both))
    }

    @Test fun `privacy flags win even over a per-app override`() {
        val prefs = mapOf("keyflux_enable_privacy" to true)
        val perApp: (String) -> Boolean? = { flag ->
            when (flag) {
                "always_log_speed_stats" -> true
                "disable_correction_storage" -> false
                "enable_ai_core_llm" -> true
                else -> null
            }
        }
        assertEquals(false, FlagsOverrideManager.evaluateFlagOverride("always_log_speed_stats", prefs, perApp = perApp))
        assertEquals(true, FlagsOverrideManager.evaluateFlagOverride("disable_correction_storage", prefs, perApp = perApp))
        assertEquals(true, FlagsOverrideManager.evaluateFlagOverride("enable_ai_core_llm", prefs, perApp = perApp))
    }

    @Test fun `flags outside all feature lists return null even when features enabled`() {
        val prefs = mapOf(
            "keyflux_enable_ai" to true,
            "keyflux_enable_grammar" to true,
            "keyflux_enable_privacy" to true
        )
        assertNull(FlagsOverrideManager.evaluateFlagOverride("completely_unknown_flag", prefs))
        assertNull(FlagsOverrideManager.evaluateFlagOverride("enable_unrelated_feature", prefs))
    }

    @Test fun `enabling one feature does not override another feature's flags`() {
        val prefs = mapOf("keyflux_enable_ai" to true)
        assertNull(FlagsOverrideManager.evaluateFlagOverride("enable_grammar_checker", prefs))
        assertNull(FlagsOverrideManager.evaluateFlagOverride("enable_crank_for_primary_locale_in_multilingual", prefs))
    }

    /* edge cases */

    @Test fun `missing prefs default to false`() {
        val prefs = emptyMap<String, Any>()
        assertNull(FlagsOverrideManager.evaluateFlagOverride("enable_ai_core_llm", prefs))
        assertNull(FlagsOverrideManager.evaluateFlagOverride("enable_grammar_checker", prefs))
    }

    @Test fun `non-boolean pref value defaults to false`() {
        val prefs = mapOf("keyflux_enable_ai" to "not_a_boolean")
        assertNull(FlagsOverrideManager.evaluateFlagOverride("enable_ai_core_llm", prefs))
    }

    @Test fun `null pref value defaults to false`() {
        val prefs = mapOf<String, Any>("keyflux_enable_ai" to Any())
        assertNull(FlagsOverrideManager.evaluateFlagOverride("enable_ai_core_llm", prefs))
    }
}
