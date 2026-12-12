package com.keyflux

import org.junit.Assert.*
import org.junit.Test

/* when to inject + the injected key lists */
class InjectionLogicTests {

    /* injection decision */

    // The markers are the only signal now: the real activity is
    // com.google.android.apps.inputmethod.latin.preference.SettingsActivity, and
    // the old keyword list matched a class name that does not exist.
    @Test fun `main screen with the language marker is injected`() {
        assertTrue(PluginEntry.shouldInjectSettings(hasMainSettingsMarker = true, alreadyInjected = false))
    }

    @Test fun `should NOT inject when already injected`() {
        assertFalse(PluginEntry.shouldInjectSettings(hasMainSettingsMarker = true, alreadyInjected = true))
    }

    @Test fun `should NOT inject into a screen without the marker`() {
        assertFalse(PluginEntry.shouldInjectSettings(hasMainSettingsMarker = false, alreadyInjected = false))
    }

    @Test fun `should NOT inject when marker and already injected are both true`() {
        assertFalse(PluginEntry.shouldInjectSettings(hasMainSettingsMarker = true, alreadyInjected = true))
    }

    /* keys */

    @Test fun `all switch keys have keyflux prefix`() {
        for (key in PluginEntry.INJECTED_SWITCH_KEYS) {
            assertTrue("Switch key '$key' should start with 'keyflux_'", key.startsWith("keyflux_"))
        }
    }

    @Test fun `all input keys have keyflux prefix`() {
        for (key in PluginEntry.INJECTED_INPUT_KEYS) {
            assertTrue("Input key '$key' should start with 'keyflux_'", key.startsWith("keyflux_"))
        }
    }

    @Test fun `all experimental keys have keyflux prefix`() {
        for (key in PluginEntry.INJECTED_EXPERIMENTAL_KEYS) {
            assertTrue("Experimental key '$key' should start with 'keyflux_'", key.startsWith("keyflux_"))
        }
    }

    @Test fun `multilingual key is the first switch key (used as injection marker)`() {
        assertEquals("keyflux_enable_multilingual", PluginEntry.INJECTED_SWITCH_KEYS.first())
    }

    @Test fun `no duplicate keys across all injected lists`() {
        val allKeys = PluginEntry.INJECTED_SWITCH_KEYS +
                       PluginEntry.INJECTED_INPUT_KEYS +
                       PluginEntry.INJECTED_EXPERIMENTAL_KEYS +
                       PluginEntry.BOTTOM_KEYS
        assertEquals("Should have no duplicate keys across all injected lists", allKeys.size, allKeys.toSet().size)
    }

    @Test fun `all 18 switch preferences are covered`() {
        assertEquals("Should have exactly 18 switch preferences", 18, PluginEntry.INJECTED_SWITCH_KEYS.size)
    }

    @Test fun `all 2 input preferences are covered`() {
        assertEquals("Should have exactly 2 input preferences", 2, PluginEntry.INJECTED_INPUT_KEYS.size)
    }

    @Test fun `all 4 experimental preferences are covered`() {
        assertEquals("Should have exactly 4 experimental preferences", 4, PluginEntry.INJECTED_EXPERIMENTAL_KEYS.size)
    }

    @Test fun `force stop button is in bottom keys`() {
        assertTrue(PluginEntry.BOTTOM_KEYS.contains("keyflux_force_stop_btn"))
    }

    @Test fun `log switch is in switch keys`() {
        assertTrue(PluginEntry.INJECTED_SWITCH_KEYS.contains("keyflux_log_switch"))
    }

    @Test fun `clipboard input keys match preferences manager keys`() {
        // These keys must match what PreferencesManager.resolveClipboardTextSize/Time reads
        assertTrue(PluginEntry.INJECTED_INPUT_KEYS.contains("keyflux_clip_size"))
        assertTrue(PluginEntry.INJECTED_INPUT_KEYS.contains("keyflux_clip_days"))
    }

    @Test fun `injected switch keys contain all privacy-related preferences`() {
        assertTrue(PluginEntry.INJECTED_SWITCH_KEYS.contains("keyflux_enable_privacy"))
        assertTrue(PluginEntry.INJECTED_SWITCH_KEYS.contains("keyflux_secure_clipboard"))
        assertTrue(PluginEntry.INJECTED_SWITCH_KEYS.contains("keyflux_force_incognito"))
    }

    @Test fun `injected switch keys contain all AI-related preferences`() {
        assertTrue(PluginEntry.INJECTED_SWITCH_KEYS.contains("keyflux_enable_ai"))
        assertTrue(PluginEntry.INJECTED_SWITCH_KEYS.contains("keyflux_enable_grammar"))
    }

    @Test fun `injected switch keys contain all theme-related preferences`() {
        assertTrue(PluginEntry.INJECTED_SWITCH_KEYS.contains("keyflux_enable_access_point"))
        assertTrue(PluginEntry.INJECTED_SWITCH_KEYS.contains("keyflux_enable_amoled"))
    }

    @Test fun `experimental keys match flags override manager feature toggles`() {
        // These experimental keys should correspond to feature flags in FlagsOverrideManager
        val expectedExperimental = listOf(
            "keyflux_enable_inline_suggestions",
            "keyflux_enable_proactive_emoji",
            "keyflux_enable_tflite_engine",
            "keyflux_enable_fast_access"
        )
        assertEquals(expectedExperimental, PluginEntry.INJECTED_EXPERIMENTAL_KEYS)
    }
}
