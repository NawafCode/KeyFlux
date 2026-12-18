package com.keyflux

import com.keyflux.config.PerAppProfiles
import com.keyflux.config.RemotePrefsStore
import com.keyflux.util.MacroEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/* validation and mixed legacy/native SharedPreferences decoding for RemotePrefsStore */
class RemotePrefsStoreTests {

    @Test
    fun `validateWrite accepts valid toggles and rejects non-booleans`() {
        assertEquals(true, RemotePrefsStore.validateWrite("keyflux_airplane_mode", "true"))
        assertEquals(false, RemotePrefsStore.validateWrite("keyflux_enable_amoled", "false"))
        assertEquals(true, RemotePrefsStore.validateWrite("keyflux_enable_fast_access", "true"))
        assertNull(RemotePrefsStore.validateWrite("keyflux_airplane_mode", "1"))
        assertNull(RemotePrefsStore.validateWrite("keyflux_airplane_mode", ""))
    }

    @Test
    fun `validateWrite enforces numeric bounds`() {
        assertEquals(25, RemotePrefsStore.validateWrite("keyflux_clip_size", "25"))
        assertNull(RemotePrefsStore.validateWrite("keyflux_clip_size", "0"))
        assertNull(RemotePrefsStore.validateWrite("keyflux_clip_size", "99999"))
        assertEquals(0, RemotePrefsStore.validateWrite("keyflux_clip_days", "0"))
        assertEquals(36500, RemotePrefsStore.validateWrite("keyflux_clip_days", "36500"))
        assertNull(RemotePrefsStore.validateWrite("keyflux_clip_days", "-1"))
    }

    @Test
    fun `validateWrite accepts empty macro and profile clears and rejects unknown keys`() {
        assertEquals("{}", RemotePrefsStore.validateWrite(MacroEngine.PREF_USER_MACROS, ""))
        assertEquals("{}", RemotePrefsStore.validateWrite(PerAppProfiles.PREF_KEY, ""))
        assertNull(RemotePrefsStore.validateWrite("keyflux_nonexistent", "true"))
        assertNull(RemotePrefsStore.validateWrite(RemotePrefsStore.KEY_MIGRATED_V2, "true"))
        assertNull(RemotePrefsStore.validateWrite(null, "true"))
        assertNull(RemotePrefsStore.validateWrite("keyflux_airplane_mode", null))
    }

    @Test
    fun `readMap decodes both native typed entries and legacy string-plus-type entries`() {
        val raw = mapOf<String, Any?>(
            "keyflux_airplane_mode" to true,
            "keyflux_clip_size" to 42,
            "keyflux_enable_amoled" to "true",
            "keyflux_enable_amoled_type" to "boolean",
            "keyflux_clip_days" to "7",
            "keyflux_clip_days_type" to "int",
            MacroEngine.PREF_USER_MACROS to "{\"hi\":\"hello\"}",
            RemotePrefsStore.KEY_MIGRATED_V2 to true,
            "null_entry" to null
        )
        val decoded = RemotePrefsStore.readMap(raw)
        assertEquals(true, decoded["keyflux_airplane_mode"])
        assertEquals(42, decoded["keyflux_clip_size"])
        assertEquals(true, decoded["keyflux_enable_amoled"])
        assertEquals(7, decoded["keyflux_clip_days"])
        assertEquals("{\"hi\":\"hello\"}", decoded[MacroEngine.PREF_USER_MACROS])
        assertFalse(decoded.containsKey(RemotePrefsStore.KEY_MIGRATED_V2))
        assertFalse(decoded.containsKey("keyflux_enable_amoled_type"))
        assertTrue(!decoded.containsKey("null_entry"))
    }
}
