package com.keyflux

import com.keyflux.util.MacroEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MacroEngineTests {

    @Test fun `trigger after prefix at start`() {
        assertEquals("addr", MacroEngine.trigger(";addr"))
    }

    @Test fun `trigger after text with a leading space`() {
        assertEquals("dt", MacroEngine.trigger("hi ;dt"))
    }

    @Test fun `prefix mid word is not a trigger`() {
        assertNull(MacroEngine.trigger("x;dt"))
    }

    @Test fun `no prefix means no trigger`() {
        assertNull(MacroEngine.trigger("hello"))
    }

    @Test fun `bare prefix means no trigger`() {
        assertNull(MacroEngine.trigger(";"))
    }

    @Test fun `space inside the name means no trigger`() {
        assertNull(MacroEngine.trigger(";a b"))
    }

    @Test fun `user macro wins over the resolver`() {
        assertEquals("123 Main St", MacroEngine.expansion("addr", mapOf("addr" to "123 Main St")) { null })
    }

    @Test fun `resolver answers when no user macro`() {
        assertEquals("2026-12-09", MacroEngine.expansion("dt", emptyMap()) { "2026-12-09" })
    }

    @Test fun `unknown trigger resolves to null`() {
        assertNull(MacroEngine.expansion("zzz", emptyMap()) { null })
    }

    @Test fun `normalizeName strips leading prefix and trims`() {
        assertEquals("addr", MacroEngine.normalizeName(" ;addr "))
        assertEquals("email", MacroEngine.normalizeName("email"))
    }

    @Test fun `normalizeName rejects blank, spaces, and reserved triggers`() {
        assertNull(MacroEngine.normalizeName(""))
        assertNull(MacroEngine.normalizeName(";"))
        assertNull(MacroEngine.normalizeName("my macro"))
        assertNull(MacroEngine.normalizeName("undo"))
        assertNull(MacroEngine.normalizeName(";REDO"))
    }
}
