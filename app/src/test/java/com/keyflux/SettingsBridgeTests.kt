package com.keyflux

import com.keyflux.config.PreferenceSpecs
import com.keyflux.ui.SettingsBridge
import com.keyflux.util.MacroEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/* verifies default-value hydration for SettingsActivity and read-only SettingsBridge contract */
class SettingsBridgeTests {

    @Test
    fun `valuesWithDefaults hydrates every toggle and number row and excludes private blobs`() {
        val values = PreferenceSpecs.valuesWithDefaults(
            mapOf(
                "keyflux_airplane_mode" to true,
                "keyflux_clip_size" to 200,
                MacroEngine.PREF_USER_MACROS to "{\"addr\":\"home\"}"
            )
        )
        val rows = PreferenceSpecs.switchKeys + PreferenceSpecs.inputKeys + PreferenceSpecs.experimentalKeys
        assertEquals(rows.toSet(), values.keys)
        assertEquals("true", values["keyflux_airplane_mode"])
        assertEquals("200", values["keyflux_clip_size"])
        assertEquals("3", values["keyflux_clip_days"])
        assertEquals("true", values["keyflux_enable_date_macro"])
        assertEquals("false", values["keyflux_enable_ai"])
        assertFalse(values.containsKey(MacroEngine.PREF_USER_MACROS))
    }

    @Test
    fun `bridge action and permission constants stay stable`() {
        assertEquals("com.keyflux.SETTINGS", SettingsBridge.ACTION)
        assertEquals("com.keyflux.permission.SETTINGS", SettingsBridge.PERMISSION)
    }
}
