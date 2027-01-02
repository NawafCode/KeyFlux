package com.keyflux

import com.keyflux.config.FlagCatalog
import com.keyflux.config.VersionCatalog
import com.keyflux.hooks.gboard.FlagsOverrideManager
import org.junit.Assert.*
import org.junit.Test

// The catalog is allowed to carry flags a build no longer ships; the version
// profile is what decides which toggles still mean something.
class VersionCatalogTests {

    private val absent = VersionCatalog.known[176125038L]!!.absent

    @Test
    fun `18 dot 8 dot 3 and 18 dot 8 dot 4 profiles match their dex audits`() {
        assertEquals(176125038L, VersionCatalog.known[176125038L]!!.versionCode)
        assertEquals(176125094L, VersionCatalog.known[176125094L]!!.versionCode)
        assertEquals("18.8.4.1022711984", VersionCatalog.newestKnown()?.versionName)
        assertEquals(1, absent.size)
        assertEquals(absent, VersionCatalog.known[176125094L]!!.absent)
        assertTrue(VersionCatalog.isExact(176125094L))
        assertEquals("18.8.4.1022711984", VersionCatalog.profileName(176125094L))
    }

    @Test
    fun `every absent name is a real catalog flag`() {
        val catalog = FlagCatalog.allFlagNames()
        for ((code, profile) in VersionCatalog.known) {
            for (flag in profile.absent) {
                assertTrue("$flag ($code) is not in FlagCatalog", flag in catalog)
            }
        }
    }

    @Test
    fun `18 dot 6 and 18 dot 8 lite profiles match their dex audits`() {
        val v186 = VersionCatalog.known[176072046L]!!
        assertEquals(VersionCatalog.known[176072102L]!!.absent, v186.absent)
        assertEquals(VersionCatalog.known[176072158L]!!.absent, v186.absent)
        assertTrue(v186.absent.contains("writing_tools_v2_enable_smart_reply_panel"))
        assertFalse(v186.absent.contains("enable_emoji_predictor_tflite_engine"))

        val lite = VersionCatalog.known[176125098L]!!
        assertEquals("lite_release", lite.kind)
        assertEquals(10, lite.absent.size)
        assertTrue(lite.absent.contains("enable_emoji_predictor_tflite_engine"))
        assertTrue(lite.absent.contains("enable_custom_sticker_tab"))
        assertFalse(lite.absent.contains("writing_tools_v2_enable_smart_reply_panel"))
    }

    @Test
    fun `absent list matches the scan for the sample flags`() {
        assertTrue(absent.contains("enable_emoji_predictor_tflite_engine"))
        assertFalse(absent.contains("enable_writing_tools_v2"))
        assertFalse(absent.contains("enable_grammar_checker"))
        assertFalse(absent.contains("enable_nwp_tflite_engine"))
    }

    @Test
    fun `a toggle with some surviving flags stays available`() {
        // tflite lost the emoji predictor but kept the nwp engine
        assertTrue(VersionCatalog.toggleAvailable("keyflux_enable_tflite_engine", 176125038L))
        assertTrue(VersionCatalog.toggleAvailable("keyflux_enable_ai", 176125038L))
    }

    @Test
    fun `every non-empty toggle keeps at least one flag somewhere`() {
        for (toggle in FlagCatalog.featureFlags.keys) {
            assertTrue(
                "$toggle has no flags at all",
                FlagCatalog.featureFlags[toggle]!!.isNotEmpty()
            )
        }
    }

    @Test
    fun `unknown version has no profile`() {
        assertNull(VersionCatalog.forVersion(1L))
        assertFalse(VersionCatalog.isExact(2_000_000_000L))
        assertEquals("unlisted", VersionCatalog.profileName(2_000_000_000L))
    }

    @Test
    fun `unknown build is offered every toggle and is left to the scan`() {
        // the table is evidence for measured builds only
        assertTrue(VersionCatalog.toggleAvailable("keyflux_enable_grammar", 2_000_000_000L))
        assertTrue(VersionCatalog.absentFlags("keyflux_enable_grammar", 2_000_000_000L).isEmpty())
        assertEquals(setOf("runtime_only"), VersionCatalog.missingFor(2_000_000_000L, setOf("runtime_only")))
    }

    @Test
    fun `absent flags are listed per toggle`() {
        val gone = VersionCatalog.absentFlags("keyflux_enable_tflite_engine", 176125038L)
        assertEquals(listOf("enable_emoji_predictor_tflite_engine"), gone)
    }

    @Test
    fun `missingFor unions the scan with the profile`() {
        val missing = VersionCatalog.missingFor(176125038L, setOf("some_runtime_only_flag"))
        assertTrue(missing.contains("some_runtime_only_flag"))
        assertTrue(missing.contains("enable_emoji_predictor_tflite_engine"))
        assertFalse(missing.contains("enable_writing_tools_v2"))
    }

    @Test
    fun `profile flags are skipped by the override even when a toggle asks`() {
        val prefs = mapOf("keyflux_enable_tflite_engine" to true)
        assertNull(
            FlagsOverrideManager.evaluateFlagOverride("enable_emoji_predictor_tflite_engine", prefs, 176125038L)
        )
        // without a version the old behaviour is unchanged
        assertEquals(
            true,
            FlagsOverrideManager.evaluateFlagOverride("enable_emoji_predictor_tflite_engine", prefs)
        )
    }

    @Test
    fun `present flags still override on a known build`() {
        val prefs = mapOf("keyflux_enable_ai" to true)
        assertEquals(
            true,
            FlagsOverrideManager.evaluateFlagOverride("enable_writing_tools_v2", prefs, 176125038L)
        )
    }

    @Test
    fun `a flag string is missing only when no class uses it`() {
        assertTrue(FlagsOverrideManager.isMissing(0))
        assertFalse(FlagsOverrideManager.isMissing(1))
    }
}
