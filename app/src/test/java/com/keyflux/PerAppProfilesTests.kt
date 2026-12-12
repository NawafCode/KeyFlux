package com.keyflux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PerAppProfilesTests {

    private val profiles = mapOf<String, Map<String, Any>>(
        "com.whatsapp" to mapOf("enable_grammar_checker" to true),
        "com.termux" to mapOf("enable_multilingual_typing" to false)
    )

    @Test fun `null package has no override`() {
        assertNull(PerAppProfiles.overrideFor(profiles, null, "enable_grammar_checker"))
    }

    @Test fun `unprofiled package has no override`() {
        assertNull(PerAppProfiles.overrideFor(profiles, "com.other", "enable_grammar_checker"))
    }

    @Test fun `profiled flag returns its value`() {
        assertEquals(true, PerAppProfiles.overrideFor(profiles, "com.whatsapp", "enable_grammar_checker"))
        assertEquals(false, PerAppProfiles.overrideFor(profiles, "com.termux", "enable_multilingual_typing"))
    }

    @Test fun `unset flag in a profiled package has no override`() {
        assertNull(PerAppProfiles.overrideFor(profiles, "com.whatsapp", "enable_multilingual_typing"))
    }

    @Test fun `buildProfile maps every flag of a toggle to its state`() {
        val flags = PerAppProfiles.buildProfile(mapOf("keyflux_enable_multilingual" to true))
        assertTrue(flags["enable_multilingual_typing"] == true)
        for (flag in FlagCatalog.featureFlags["keyflux_enable_multilingual"]!!) {
            assertEquals(true, flags[flag])
        }
    }

    @Test fun `buildProfile with no toggles is empty`() {
        assertTrue(PerAppProfiles.buildProfile(emptyMap()).isEmpty())
    }

    @Test fun `buildProfile keeps false states`() {
        val flags = PerAppProfiles.buildProfile(mapOf("keyflux_enable_grammar" to false))
        assertFalse(flags["enable_grammar_checker"]!!)
    }

    @Test fun `buildProfile stores live toggle overrides directly`() {
        val profile = PerAppProfiles.buildProfile(
            mapOf(
                "keyflux_paste_sanitize" to false,
                "keyflux_force_incognito" to true
            )
        )
        val all = mapOf("com.termux" to profile)
        assertEquals(false, PerAppProfiles.overrideFor(all, "com.termux", "keyflux_paste_sanitize"))
        assertEquals(true, PerAppProfiles.overrideFor(all, "com.termux", "keyflux_force_incognito"))
    }
}
