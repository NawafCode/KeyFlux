package com.keyflux

import com.keyflux.config.FlagCatalog
import com.keyflux.config.PreferenceSpecs
import com.keyflux.ui.Strings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/* guards PreferenceSpecs: prefix, uniqueness, derived lists, flag catalog, and string keys */
class PreferenceSpecsTests {

    @Test
    fun `every key is keyflux-prefixed`() {
        val all = PreferenceSpecs.switchKeys +
            PreferenceSpecs.inputKeys +
            PreferenceSpecs.experimentalKeys +
            PreferenceSpecs.actionKeys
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
            PreferenceSpecs.actionKeys
        assertEquals("Duplicate keys in PreferenceSpecs", all.size, all.toSet().size)
    }

    @Test
    fun `derived lists mirror the item list`() {
        assertEquals(
            PreferenceSpecs.items.size,
            PreferenceSpecs.switchKeys.size + PreferenceSpecs.inputKeys.size + PreferenceSpecs.actionKeys.size
        )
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
            PreferenceSpecs.actionKeys
        )
    }

    @Test
    fun `every toggle, number, and action row has title and summary in Strings`() {
        val keys = PreferenceSpecs.switchKeys + PreferenceSpecs.inputKeys + PreferenceSpecs.experimentalKeys
        for (key in keys) {
            val base = key.removePrefix("keyflux_")
            assertTrue("Missing '${base}_title'", "${base}_title" in Strings.keys)
            assertTrue("Missing '${base}_summary'", "${base}_summary" in Strings.keys)
        }
        for (base in listOf("macro_manager", "profile_manager", "force_stop", "status", "supported", "hot_reload")) {
            assertTrue("Missing '${base}_title'", "${base}_title" in Strings.keys)
            assertTrue("Missing '${base}_summary'", "${base}_summary" in Strings.keys)
        }
        assertTrue(PreferenceSpecs.actionKeys.contains(PreferenceSpecs.KEY_FORCE_STOP))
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
}
