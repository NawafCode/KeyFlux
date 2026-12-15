package com.keyflux

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.Locale

/* lookup: locale, English fallback, unknown key */
class LocalizationTests {

    @Before
    fun setUp() {
        // Pin the locale so tests are deterministic regardless of host machine locale.
        Locale.setDefault(Locale.ENGLISH)
    }

    @Test
    fun `English key returns English string`() {
        // Prefix-less lookup must resolve the keyflux_-prefixed entry.
        assertEquals("Smart Typing Features", Localization.getString("enable_ai_title"))
    }

    @Test
    fun `English forever returns Forever`() {
        assertEquals("Forever", Localization.getString("forever"))
    }

    @Test
    fun `English days returns days`() {
        assertEquals("days", Localization.getString("days"))
    }

    @Test
    fun `unknown key returns the key itself`() {
        assertEquals("nonexistent_key", Localization.getString("nonexistent_key"))
    }

    @Test
    fun `unknown key under non-English locale still returns key`() {
        Locale.setDefault(Locale.forLanguageTag("ar"))
        assertEquals("random_thing", Localization.getString("random_thing"))
    }

    @Test
    fun `feature unavailable version message exists in English and Arabic`() {
        val en = Localization.translations["en"]!!["feature_unavailable_version"]
        val ar = Localization.translations["ar"]!!["feature_unavailable_version"]
        assertNotNull("English version-unavailable message should exist", en)
        assertNotNull("Arabic version-unavailable message should exist", ar)
        assertTrue(en!!.isNotBlank())
        assertTrue(ar!!.isNotBlank())
    }

    @Test
    fun `incognito toggle reflects disable personalized learning semantics`() {
        assertEquals("Disable Personalized Learning", Localization.getString("force_incognito_title"))
        val ar = Localization.translations["ar"]!!["force_incognito_title"]
        assertEquals("تعطيل التعلم الشخصي", ar)
    }

    /* language coverage */

    private val essentialKeys = listOf(
        "enable_ai_title", "enable_grammar_title",
        "enable_multilingual_title", "enable_floating_title",
        "enable_emoji_kitchen_title", "enable_access_point_title",
        "enable_amoled_title", "metered_downloads_title",
        "force_incognito_title", "enable_privacy_title",
        "secure_clipboard_title", "clip_size_title", "clip_days_title",
        "log_switch_title", "force_stop_title", "forever", "days"
    )

    private val supportedLanguages = listOf("ar", "fa", "ur", "es", "fr", "de", "ru", "tr", "en")

    @Test
    fun `all supported languages have essential translation keys`() {
        for (lang in supportedLanguages) {
            val translations = Localization.translations[lang]
            assertNotNull("Translations map for '$lang' should exist", translations)
            for (key in essentialKeys) {
                val value = translations!![key] ?: translations["keyflux_$key"]
                assertNotNull(
                    "Language '$lang' should have key '$key' or 'keyflux_$key'",
                    value
                )
            }
        }
    }

    @Test
    fun `all languages have experimental feature keys`() {
        val experimentalKeys = listOf(
            "settings_header_experimental_title",
            "enable_inline_suggestions_title",
            "enable_proactive_emoji_title",
            "enable_tflite_engine_title",
            "enable_fast_access_title"
        )
        for (lang in supportedLanguages) {
            val translations = Localization.translations[lang]
            for (key in experimentalKeys) {
                val value = translations!![key] ?: translations["keyflux_$key"]
                assertNotNull(
                    "Language '$lang' should have experimental key '$key' or 'keyflux_$key'",
                    value
                )
            }
        }
    }

    @Test
    fun `all languages have compatibility and error message keys`() {
        val messageKeys = listOf(
            "invalid_number",
            "warning_failed_hooks_title",
            "warning_failed_hooks_summary",
            "feature_unavailable_clipboard",
            "feature_unavailable_flags",
            "feature_unavailable_theme",
            "feature_unavailable_version",
            "enable_date_macro_title",
            "enable_date_macro_summary"
        )
        for (lang in supportedLanguages) {
            val translations = Localization.translations[lang]
            for (key in messageKeys) {
                val value = translations!![key] ?: translations["keyflux_$key"]
                assertNotNull(
                    "Language '$lang' should have key '$key' or 'keyflux_$key'",
                    value
                )
                assertTrue(
                    "Language '$lang' key '$key' should not be blank",
                    value!!.isNotBlank()
                )
            }
        }
    }

    @Test
    fun `all English strings are non-empty`() {
        val enTranslations = Localization.translations["en"]!!
        for ((key, value) in enTranslations) {
            assertTrue(
                "English string for '$key' should not be blank",
                value.isNotBlank()
            )
        }
    }

    @Test
    fun `all Arabic strings are non-empty`() {
        val arTranslations = Localization.translations["ar"]!!
        for ((key, value) in arTranslations) {
            assertTrue(
                "Arabic string for '$key' should not be blank",
                value.isNotBlank()
            )
        }
    }

    @Test
    fun `all 9 languages have identical key sets and non-blank values`() {
        val enKeys = Localization.translations["en"]!!.keys
        for ((lang, map) in Localization.translations) {
            assertEquals("[$lang] key set must match English", enKeys, map.keys)
            for ((key, value) in map) {
                assertTrue("[$lang] '$key' should not be blank", value.isNotBlank())
            }
        }
    }

    @Test
    fun `non-English languages translate status, update, macro, and profile strings`() {
        val en = Localization.translations["en"]!!
        val mustTranslate = listOf(
            "status_title", "state_on", "state_off", "update_title", "update_latest",
            "update_airplane", "update_banner_title", "update_dialog_title",
            "update_check_now", "update_download_apk", "macro_manager_title", "macro_add",
            "profile_pick_app", "status_note_incognito_voice", "status_missing_prefix",
            "profile_delete_confirm"
        )
        for ((lang, map) in Localization.translations) {
            if (lang == "en") continue
            for (key in mustTranslate) {
                val value = map[key]
                assertNotNull("[$lang] missing $key", value)
                assertNotEquals("[$lang] $key should be translated, not copied from English", en[key], value)
            }
        }
    }
}
