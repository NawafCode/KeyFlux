package com.keyflux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/* guards the injected list: sections, prefix, duplicates, translations */
class PreferenceSpecsTests {

    private val english = Localization.translations["en"]!!

    @Test
    fun `every section is a known anchor section`() {
        for (item in PreferenceSpecs.items) {
            assertTrue(
                "Item '${item.key}' uses unknown section '${item.section}'",
                PluginEntry.SECTION_ANCHORS.containsKey(item.section)
            )
        }
    }

    @Test
    fun `every key is keyflux-prefixed`() {
        val all = PreferenceSpecs.switchKeys +
            PreferenceSpecs.inputKeys +
            PreferenceSpecs.experimentalKeys +
            PreferenceSpecs.bottomKeys
        assertTrue(all.isNotEmpty())
        for (key in all) {
            assertTrue("Key '$key' must start with keyflux_", key.startsWith("keyflux_"))
        }
    }

    @Test
    fun `keys are unique across all specs`() {
        val all = PreferenceSpecs.switchKeys +
            PreferenceSpecs.inputKeys +
            PreferenceSpecs.experimentalKeys +
            PreferenceSpecs.bottomKeys
        assertEquals("Duplicate keys in PreferenceSpecs", all.size, all.toSet().size)
    }

    @Test
    fun `derived lists mirror the item list`() {
        assertEquals(PreferenceSpecs.items.size,
            PreferenceSpecs.switchKeys.size + PreferenceSpecs.inputKeys.size + PreferenceSpecs.bottomKeys.size)
        assertEquals(
            PreferenceSpecs.items.filterIsInstance<PreferenceSpecs.Toggle>().map { it.key },
            PreferenceSpecs.switchKeys
        )
        assertEquals(
            PreferenceSpecs.items.filterIsInstance<PreferenceSpecs.Number>().map { it.key },
            PreferenceSpecs.inputKeys
        )
        assertEquals(
            PreferenceSpecs.items.filterIsInstance<PreferenceSpecs.Action>().map { it.key },
            PreferenceSpecs.bottomKeys
        )
    }

    @Test
    fun `PluginEntry lists are the specs (no duplicated copy)`() {
        assertEquals(PreferenceSpecs.switchKeys, PluginEntry.INJECTED_SWITCH_KEYS)
        assertEquals(PreferenceSpecs.inputKeys, PluginEntry.INJECTED_INPUT_KEYS)
        assertEquals(PreferenceSpecs.experimentalKeys, PluginEntry.INJECTED_EXPERIMENTAL_KEYS)
        assertEquals(PreferenceSpecs.bottomKeys, PluginEntry.BOTTOM_KEYS)
    }

    @Test
    fun `every toggle and number key has English title and summary`() {
        val keys = PreferenceSpecs.switchKeys + PreferenceSpecs.inputKeys + PreferenceSpecs.experimentalKeys
        for (key in keys) {
            assertNotNull("Missing '$key" + "_title'", english[key.removePrefix("keyflux_") + "_title"])
            assertNotNull("Missing '$key" + "_summary'", english[key.removePrefix("keyflux_") + "_summary"])
        }
    }

    @Test
    fun `force stop action has localized text`() {
        assertNotNull(english["force_stop_title"])
        assertNotNull(english["force_stop_summary"])
        assertTrue(PluginEntry.BOTTOM_KEYS.contains(PreferenceSpecs.KEY_FORCE_STOP))
    }

    @Test
    fun `feature toggles are described in the flag catalog`() {
        // flag toggles must be in FlagCatalog so the "missing in this build"
        // logic can disable them; the rest runs through its own hooker.
        val special = setOf(
            "keyflux_enable_amoled",          // ThemeHooker
            "keyflux_secure_clipboard",       // ClipboardHooker
            "keyflux_force_incognito",        // ClipboardHooker
            "keyflux_enable_privacy",         // privacy flag set
            "keyflux_enable_date_macro",      // TextMacroHooker
            "keyflux_enable_macros",          // TextMacroHooker
            "keyflux_paste_sanitize",         // TextMacroHooker
            "keyflux_enable_undo",            // TextMacroHooker
            "keyflux_airplane_mode",          // NetworkBlocker
            "keyflux_block_telemetry",        // TelemetryHooker
            "keyflux_clip_days",              // clipboard retention
            "keyflux_clip_size",              // clipboard retention
            PreferenceSpecs.KEY_LOG_SWITCH    // module logging
        )
        for (key in PreferenceSpecs.switchKeys + PreferenceSpecs.inputKeys) {
            if (key in special) continue
            assertTrue(
                "Toggle '$key' is neither in FlagCatalog nor in the special set",
                FlagCatalog.featureFlags.containsKey(key)
            )
        }
    }

    @Test
    fun `experimental toggles map to the flag catalog`() {
        for (key in PreferenceSpecs.experimentalKeys) {
            assertTrue(
                "Experimental toggle '$key' has no FlagCatalog entry",
                FlagCatalog.featureFlags.containsKey(key)
            )
        }
    }

    @Test
    fun `every spec key is localized in all supported languages`() {
        val keys = PreferenceSpecs.switchKeys + PreferenceSpecs.inputKeys + PreferenceSpecs.experimentalKeys
        for ((lang, map) in Localization.translations) {
            for (key in keys) {
                assertNotNull("[$lang] missing " + key + "_title", map[key.removePrefix("keyflux_") + "_title"])
                assertNotNull("[$lang] missing " + key + "_summary", map[key.removePrefix("keyflux_") + "_summary"])
            }
            for (key in listOf("macro_manager", "profile_manager", "force_stop", "status", "supported")) {
                assertNotNull("[$lang] missing ${key}_title", map["${key}_title"])
                assertNotNull("[$lang] missing ${key}_summary", map["${key}_summary"])
            }
        }
        // sanity: locale pinning must not affect dictionary contents
        Locale.setDefault(Locale.ENGLISH)
    }
}
