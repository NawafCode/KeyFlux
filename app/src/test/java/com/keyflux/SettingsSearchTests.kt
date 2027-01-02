package com.keyflux

import com.keyflux.ui.filterRows
import org.junit.Assert.assertEquals
import org.junit.Test

// Rows and the lines between them while the settings list is searched.
class SettingsSearchTests {

    private val rows = listOf("clipboard history size", "paste sanitizer", "clipboard protection", "undo")

    private fun search(query: String) = filterRows(rows, query).map {
        if (!it.visible) "hidden" else if (it.divider) "line above" else "no line"
    }

    @Test
    fun `without a search every row but the first has a line above`() {
        assertEquals(listOf("no line", "line above", "line above", "line above"), search(""))
    }

    @Test
    fun `hidden rows leave no lines behind`() {
        assertEquals(listOf("no line", "hidden", "line above", "hidden"), search("clipboard"))
        assertEquals(listOf("hidden", "hidden", "hidden", "no line"), search("undo"))
    }
}
