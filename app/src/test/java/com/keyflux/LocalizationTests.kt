package com.keyflux

import com.keyflux.ui.Strings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

// Validates the 9 Android res/values*/strings.xml locale files and Strings.keys parity.
class LocalizationTests {

    private val supportedLocales = listOf("en", "ar", "fa", "ur", "es", "fr", "de", "ru", "tr")

    private val resDir: File = listOf(File("src/main/res"), File("app/src/main/res"))
        .first { it.isDirectory }

    private fun loadLocaleStrings(locale: String): Map<String, String> {
        val dirName = if (locale == "en") "values" else "values-$locale"
        val file = File(resDir, "$dirName/strings.xml")
        assertTrue("Missing resource file: ${file.path}", file.isFile)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val map = LinkedHashMap<String, String>()
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as org.w3c.dom.Element
            if (el.getAttribute("translatable") == "false") continue
            val name = el.getAttribute("name")
            map[name] = el.textContent
        }
        return map
    }

    private val allLocales: Map<String, Map<String, String>> by lazy {
        supportedLocales.associateWith(::loadLocaleStrings)
    }

    @Test
    fun `English spot-check strings match expected values`() {
        val en = allLocales["en"]!!
        assertEquals("Smart Typing Features", en["enable_ai_title"])
        assertEquals("Forever", en["forever"])
        assertEquals("days", en["days"])
        assertEquals("Disable Personalized Learning", en["force_incognito_title"])
        assertTrue(en["feature_unavailable_version"]!!.isNotBlank())
    }

    @Test
    fun `Arabic spot-check strings match expected values`() {
        val ar = allLocales["ar"]!!
        assertEquals("تعطيل التعلم الشخصي", ar["force_incognito_title"])
        assertTrue(ar["feature_unavailable_version"]!!.isNotBlank())
    }

    @Test
    fun `all 9 languages have identical key sets, non-blank values, and match Strings registry`() {
        val enKeys = allLocales["en"]!!.keys
        assertEquals("Strings.keys must match values/strings.xml translatable keys", enKeys, Strings.keys)
        for ((lang, map) in allLocales) {
            assertEquals("[$lang] key set must match English", enKeys, map.keys)
            for ((key, value) in map) {
                assertTrue("[$lang] '$key' should not be blank", value.isNotBlank())
            }
        }
    }

    @Test
    fun `all supported languages have essential, experimental, hot-reload, and error keys`() {
        val requiredKeys = listOf(
            "enable_ai_title", "enable_grammar_title",
            "enable_multilingual_title", "enable_floating_title",
            "enable_emoji_kitchen_title", "enable_access_point_title",
            "enable_amoled_title", "metered_downloads_title",
            "force_incognito_title", "enable_privacy_title",
            "secure_clipboard_title", "clip_size_title", "clip_days_title",
            "log_switch_title", "force_stop_title", "forever", "days",
            "settings_header_experimental_title",
            "enable_inline_suggestions_title", "enable_proactive_emoji_title",
            "enable_tflite_engine_title", "enable_fast_access_title",
            "invalid_number", "feature_unavailable_clipboard",
            "feature_unavailable_flags", "feature_unavailable_theme",
            "feature_unavailable_version", "enable_date_macro_title",
            "enable_date_macro_summary", "status_body", "state_on", "state_off",
            "update_failed", "hot_reload_title", "hot_reload_target_active", "hot_reload_ok"
        )
        for ((lang, map) in allLocales) {
            for (key in requiredKeys) {
                val value = map[key]
                assertNotNull("[$lang] missing key '$key'", value)
                assertTrue("[$lang] '$key' should not be blank", value!!.isNotBlank())
            }
        }
    }

    @Test
    fun `non-English languages translate status, update, macro, profile, and hot-reload strings`() {
        val en = allLocales["en"]!!
        val mustTranslate = listOf(
            "status_title", "state_on", "state_off", "update_title", "update_latest",
            "macro_manager_title", "macro_add", "profile_pick_app",
            "status_note_incognito_voice", "status_missing_prefix",
            "profile_delete_confirm", "hot_reload_title", "hot_reload_ok"
        )
        for ((lang, map) in allLocales) {
            if (lang == "en") continue
            for (key in mustTranslate) {
                val value = map[key]
                assertNotNull("[$lang] missing $key", value)
                assertNotEquals("[$lang] $key should be translated, not copied from English", en[key], value)
            }
        }
    }
}
