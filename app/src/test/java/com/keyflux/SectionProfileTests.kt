package com.keyflux

import org.junit.Assert.*
import org.junit.Test

// Section anchors come from resource names, so a fake lookup is enough to pin
// the "first present wins" order and the main-screen marker test.
class SectionProfileTests {

    private class Fake(val ids: Map<String, Int>) : SectionProfile.Lookup {
        override fun id(name: String) = ids[name] ?: 0
    }

    @Test
    fun `every section in PreferenceSpecs is defined`() {
        for (item in PreferenceSpecs.items) {
            assertTrue("Unknown section '${item.section}'", item.section in SectionProfile.sections)
        }
        // experimental rows go under their own header, not an existing one
        for (toggle in PreferenceSpecs.experimentalToggles) {
            assertEquals("experimental", toggle.section)
        }
    }

    @Test
    fun `every section has at least one candidate name`() {
        for (section in SectionProfile.sections) {
            assertTrue("Section $section has no anchors", SectionProfile.names(section).isNotEmpty())
        }
    }

    @Test
    fun `every candidate name is a settings resource`() {
        for (section in SectionProfile.sections) {
            for (name in SectionProfile.names(section)) {
                assertTrue(
                    "$section/$name is not a settings resource",
                    name.startsWith("settings_header_") || name.startsWith("pref_key_")
                )
            }
        }
    }

    @Test
    fun `a missing first name falls back to the next one`() {
        val hit = SectionProfile.resolve("language", Fake(mapOf("pref_key_languages" to 0x7f01)))
        assertEquals("pref_key_languages" to 0x7f01, hit)
    }

    @Test
    fun `first present name wins`() {
        val hit = SectionProfile.resolve("language", Fake(
            mapOf("settings_header_language" to 0x7f02, "pref_key_languages" to 0x7f01)
        ))
        assertEquals("settings_header_language" to 0x7f02, hit)
    }

    @Test
    fun `unknown section resolves to null`() {
        assertNull(SectionProfile.resolve("nope", Fake(mapOf("settings_header_language" to 1))))
    }

    @Test
    fun `no section resolves when the build has none of its names`() {
        for (section in SectionProfile.sections) {
            assertNull(section, SectionProfile.resolve(section, Fake(emptyMap())))
        }
    }

    @Test
    fun `main marker list is not empty and starts with the language header`() {
        assertTrue(SectionProfile.MAIN_MARKERS.isNotEmpty())
        assertEquals("settings_header_language", SectionProfile.MAIN_MARKERS.first())
    }

    @Test
    fun `hasMainMarker needs one of the real keys`() {
        assertTrue(SectionProfile.hasMainMarker(listOf("settings_header_theme")))
        assertFalse(SectionProfile.hasMainMarker(listOf("keyflux_enable_multilingual")))
        assertFalse(SectionProfile.hasMainMarker(emptyList()))
    }

    @Test
    fun `help section also accepts the about and rate us headers`() {
        assertEquals(
            listOf(
                "settings_header_help_and_feedback", "settings_header_about", "settings_header_rate_us",
                "pref_key_help_and_feedback", "pref_key_about"
            ),
            SectionProfile.names("help")
        )
    }
}
