package com.keyflux

import com.keyflux.config.PreferencesManager
import org.junit.Assert.*
import org.junit.Test

/* clipboard values from the map + rejecting bad input */
class ClipboardPreferencesTests {

    /* size */

    @Test fun `size defaults to 10 when empty map`() { assertEquals(10, PreferencesManager.resolveClipboardTextSize(emptyMap())) }

    @Test fun `size reads keyflux_clip_size`() { assertEquals(25, PreferencesManager.resolveClipboardTextSize(mapOf("keyflux_clip_size" to 25))) }

    @Test fun `size defaults when key is missing`() { assertEquals(10, PreferencesManager.resolveClipboardTextSize(mapOf("other_key" to 99))) }

    @Test fun `size handles non-Int value gracefully`() { assertEquals(10, PreferencesManager.resolveClipboardTextSize(mapOf("keyflux_clip_size" to "not_a_number"))) }

    @Test fun `size of 0 is clamped to 1`() { assertEquals(1, PreferencesManager.resolveClipboardTextSize(mapOf("keyflux_clip_size" to 0))) }

    @Test fun `negative size is clamped to 1`() { assertEquals(1, PreferencesManager.resolveClipboardTextSize(mapOf("keyflux_clip_size" to -5))) }

    @Test fun `huge size is clamped to max`() { assertEquals(PreferencesManager.MAX_CLIP_SIZE, PreferencesManager.resolveClipboardTextSize(mapOf("keyflux_clip_size" to 999999))) }

    @Test fun `size of 100 returns 100`() { assertEquals(100, PreferencesManager.resolveClipboardTextSize(mapOf("keyflux_clip_size" to 100))) }

    /* retention, zero means forever */

    private val threeDaysMillis = 3L * 1000 * 60 * 60 * 24

    @Test fun `time defaults to 3 days`() { assertEquals(threeDaysMillis, PreferencesManager.resolveClipboardTextTime(emptyMap())) }

    @Test fun `time reads keyflux_clip_days`() { assertEquals(7L * 86400000, PreferencesManager.resolveClipboardTextTime(mapOf("keyflux_clip_days" to 7))) }

    @Test fun `time returns -1 when days is 0 (forever)`() { assertEquals(-1L, PreferencesManager.resolveClipboardTextTime(mapOf("keyflux_clip_days" to 0))) }

    @Test fun `time returns -1 when days is negative`() { assertEquals(-1L, PreferencesManager.resolveClipboardTextTime(mapOf("keyflux_clip_days" to -5))) }

    @Test fun `time defaults when key is missing`() { assertEquals(threeDaysMillis, PreferencesManager.resolveClipboardTextTime(mapOf("other_key" to 99))) }

    @Test fun `time of 1 day`() { assertEquals(1L * 86400000, PreferencesManager.resolveClipboardTextTime(mapOf("keyflux_clip_days" to 1))) }

    /* input validation */

    @Test fun `valid clip size is accepted`() { assertEquals(50, PreferencesManager.sanitizeNumericInput("keyflux_clip_size", "50")) }

    @Test fun `clip size input is trimmed`() { assertEquals(20, PreferencesManager.sanitizeNumericInput("keyflux_clip_size", " 20 ")) }

    @Test fun `clip size 0 is rejected`() { assertNull(PreferencesManager.sanitizeNumericInput("keyflux_clip_size", "0")) }

    @Test fun `negative clip size is rejected`() { assertNull(PreferencesManager.sanitizeNumericInput("keyflux_clip_size", "-3")) }

    @Test fun `clip size above max is rejected`() { assertNull(PreferencesManager.sanitizeNumericInput("keyflux_clip_size", "100000")) }

    @Test fun `clip days 0 (forever) is accepted`() { assertEquals(0, PreferencesManager.sanitizeNumericInput("keyflux_clip_days", "0")) }

    @Test fun `clip days above max is rejected and runtime value is clamped`() {
        assertNull(PreferencesManager.sanitizeNumericInput("keyflux_clip_days", "999999"))
        assertEquals(
            PreferencesManager.MAX_CLIP_DAYS.toLong() * 86400000L,
            PreferencesManager.resolveClipboardTextTime(mapOf("keyflux_clip_days" to Int.MAX_VALUE))
        )
    }

    @Test fun `negative clip days is rejected`() { assertNull(PreferencesManager.sanitizeNumericInput("keyflux_clip_days", "-1")) }

    @Test fun `non-numeric input is rejected`() { assertNull(PreferencesManager.sanitizeNumericInput("keyflux_clip_days", "abc")) }

    @Test fun `empty input is rejected`() { assertNull(PreferencesManager.sanitizeNumericInput("keyflux_clip_size", "")) }
}
