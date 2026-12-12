package com.keyflux

import org.junit.Assert.*
import org.junit.Test

/* catalog: coverage, no duplicates, disjoint from privacy lists */
class FlagCatalogTests {

    @Test
    fun `every flag-based toggle exists in the catalog`() {
        val expected = setOf(
            "keyflux_enable_ai", "keyflux_enable_grammar", "keyflux_enable_multilingual",
            "keyflux_enable_floating", "keyflux_enable_emoji_kitchen", "keyflux_enable_access_point",
            "keyflux_metered_downloads", "keyflux_enable_inline_suggestions",
            "keyflux_enable_proactive_emoji",
            "keyflux_enable_tflite_engine", "keyflux_enable_fast_access"
        )
        for (key in expected) {
            assertTrue("$key should be in FlagCatalog.featureFlags", FlagCatalog.featureFlags.containsKey(key))
        }
    }

    @Test
    fun `all feature flag lists are non-empty and duplicate-free`() {
        for ((key, flags) in FlagCatalog.featureFlags) {
            assertTrue("$key should have at least one flag", flags.isNotEmpty())
            assertEquals("$key should not contain duplicates", flags.size, flags.toSet().size)
        }
    }

    @Test
    fun `privacy lists are non-empty and disjoint from feature lists`() {
        assertTrue(FlagCatalog.privacyTrueFlags.isNotEmpty())
        assertTrue(FlagCatalog.privacyFalseFlags.isNotEmpty())
        val featureSet = FlagCatalog.featureFlags.values.flatten().toSet()
        for (f in FlagCatalog.privacyTrueFlags + FlagCatalog.privacyFalseFlags) {
            assertFalse("Privacy flag $f should not double as a feature flag", featureSet.contains(f))
        }
    }

    @Test
    fun `allFlagNames covers every list exactly`() {
        val expected = (FlagCatalog.featureFlags.values.flatten() +
            FlagCatalog.privacyTrueFlags +
            FlagCatalog.privacyFalseFlags +
            FlagCatalog.clipboardDefaultDisabledFlags).toSet()
        assertEquals(expected, FlagCatalog.allFlagNames())
    }

    @Test
    fun `fabricated flag names are absent`() {
        assertFalse(FlagCatalog.allFlagNames().contains("enable_custom_sticker_lol_fix"))
    }

    @Test
    fun `every feature flag is overridable by its own toggle`() {
        for ((prefKey, flags) in FlagCatalog.featureFlags) {
            val prefs = mapOf(prefKey to true)
            for (flag in flags) {
                assertNotNull("$flag should be overridden when $prefKey is enabled", FlagsOverrideManager.evaluateFlagOverride(flag, prefs))
            }
        }
    }

    @Test
    fun `clipboard default disabled flags force false`() {
        for (flag in FlagCatalog.clipboardDefaultDisabledFlags) {
            assertEquals(false, FlagsOverrideManager.evaluateFlagOverride(flag, emptyMap()))
        }
    }
}
