package com.keyflux

import com.keyflux.hooks.gboard.TextMacroHooker
import org.junit.Assert.*
import org.junit.Test

class DateMacroTests {

    private fun expand(committed: String, before: String) =
        TextMacroHooker.shouldExpandDateMacro(committed, before)

    @Test fun `space after dot-date triggers`() { assertTrue(expand(" ", ".date")) }
    @Test fun `space after text ending with dot-date triggers`() { assertTrue(expand(" ", "today .date")) }
    @Test fun `non-space commit does not trigger`() { assertFalse(expand("a", ".date")) }
    @Test fun `multi-char commit does not trigger`() { assertFalse(expand("  ", ".date")) }
    @Test fun `missing dot does not trigger`() { assertFalse(expand(" ", "date")) }
    @Test fun `partial trigger does not trigger`() { assertFalse(expand(" ", ".dat")) }
    @Test fun `empty text before cursor does not trigger`() { assertFalse(expand(" ", "")) }
}
