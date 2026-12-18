package com.keyflux

import com.keyflux.config.FlagCatalog
import com.keyflux.config.PreferenceSpecs
import com.keyflux.config.VersionCatalog
import com.keyflux.hooks.gboard.FlagsOverrideManager
import org.junit.Assert.*
import org.junit.Test

// Pure helpers for the build audit: which flag string counts as gone, which
// toggle may still be offered, and why a row is disabled.
class BuildAuditTests {

    enum class Why { HOOK_FAILED, VERSION, AVAILABLE }

    private fun why(hooked: Boolean, toggle: String, versionCode: Long): Why {
        if (!hooked && FlagCatalog.featureFlags.containsKey(toggle)) return Why.HOOK_FAILED
        return if (!VersionCatalog.toggleAvailable(toggle, versionCode)) Why.VERSION else Why.AVAILABLE
    }

    @Test
    fun `only zero class hits means the flag is gone`() {
        assertTrue(FlagsOverrideManager.isMissing(0))
        for (hits in 1..5) assertFalse(FlagsOverrideManager.isMissing(hits))
    }

    @Test
    fun `a toggle with one surviving flag stays available`() {
        // tflite kept the nwp engine, lost the emoji predictor
        for (code in listOf(176125038L, 176125094L)) {
            assertTrue(VersionCatalog.toggleAvailable("keyflux_enable_tflite_engine", code))
            assertEquals(1, VersionCatalog.absentFlags("keyflux_enable_tflite_engine", code).size)
        }
    }

    @Test
    fun `profile never marks a present flag as missing`() {
        for (code in listOf(176125038L, 176125094L)) {
            val missing = VersionCatalog.missingFor(code, emptySet())
            assertFalse(missing.contains("enable_writing_tools_v2"))
            assertTrue(missing.contains("enable_emoji_predictor_tflite_engine"))
        }
    }

    @Test
    fun `the log switch has no catalog entry so a profile cannot hide it`() {
        assertFalse(FlagCatalog.featureFlags.containsKey(PreferenceSpecs.KEY_LOG_SWITCH))
    }

    @Test
    fun `a failed hook is reported before a version mismatch`() {
        assertEquals(Why.HOOK_FAILED, why(hooked = false, "keyflux_enable_grammar", 176125038L))
    }

    @Test
    fun `a toggle with a surviving flag is available`() {
        assertEquals(Why.AVAILABLE, why(hooked = true, "keyflux_enable_access_point", 176125038L))
    }

    @Test
    fun `a toggle with no catalog entry only depends on its hook`() {
        assertEquals(Why.AVAILABLE, why(hooked = true, "keyflux_enable_amoled", 176125038L))
    }
}
