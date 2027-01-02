package com.keyflux

import android.view.inputmethod.InputConnection
import com.keyflux.hooks.gboard.TextMacroHooker
import org.junit.Assert.assertEquals
import org.junit.Test
import java.lang.reflect.Proxy

// ;undo and ;redo through the real connection wrapper and a fake text field,
// with the commits Gboard sends: one per key, then the space on its own.
class UndoTypingTests {

    private class Field {
        var text = ""
        var cursor = 0
    }

    private val field = Field()

    private val keyboard = TextMacroHooker.KeyFluxInputConnection(
        PluginEntry().apply { prefs.prefsMap["keyflux_enable_undo"] = true },
        connection()
    )

    private fun connection(): InputConnection = Proxy.newProxyInstance(
        javaClass.classLoader, arrayOf(InputConnection::class.java)
    ) { _, method, args ->
        val before = field.text.substring(0, field.cursor)
        val after = field.text.substring(field.cursor)
        when (method.name) {
            "commitText" -> {
                field.text = before + args[0] + after
                field.cursor += (args[0] as CharSequence).length
                true
            }
            "deleteSurroundingText" -> {
                val kept = before.dropLast(args[0] as Int)
                field.text = kept + after.drop(args[1] as Int)
                field.cursor = kept.length
                true
            }
            "getTextBeforeCursor" -> before.takeLast(args[0] as Int)
            "getTextAfterCursor" -> after.take(args[0] as Int)
            "beginBatchEdit", "endBatchEdit" -> true
            else -> null
        }
    } as InputConnection

    private fun type(text: String): String {
        text.codePoints().forEach { keyboard.commitText(String(Character.toChars(it)), 1) }
        return field.text
    }

    private fun setField(text: String, cursor: Int = text.length) {
        field.text = text
        field.cursor = cursor
    }

    @Test
    fun `undo takes back the whole word and its space`() {
        assertEquals("", type("hello ;undo "))
    }

    @Test
    fun `undo works without a space before the trigger`() {
        assertEquals("go ", type("go home;undo "))
    }

    @Test
    fun `each undo goes one word back and redo returns it`() {
        assertEquals("go home ", type("go home now ;undo "))
        assertEquals("go ", type(";undo "))
        assertEquals("", type(";undo "))
        assertEquals("go ", type(";redo "))
        assertEquals("go home ", type(";redo "))
        // A word that came back is still one step.
        assertEquals("go ", type(";undo "))
    }

    @Test
    fun `words with punctuation, diacritics and other scripts are one step`() {
        for (word in listOf("don't", "well-known,", "\u0645\u0631\u062D\u0628\u064B\u0627", "\u043F\u0440\u0438\u0432\u0435\u0442", "12:30")) {
            setField("")
            assertEquals("ok ", type("ok $word ;undo "))
        }
    }

    @Test
    fun `a word picked from suggestions is still undone whole`() {
        type("say ")
        keyboard.commitText("hello", 1)
        assertEquals("say ", type(" ;undo "))
    }

    @Test
    fun `backspace splits the word so the correction is undone first`() {
        type("helo")
        keyboard.deleteSurroundingText(1, 0)
        assertEquals("hello ", type("lo "))
        assertEquals("hel", type(";undo "))
        assertEquals("helo", type(";undo "))
        assertEquals("", type(";undo "))
    }

    @Test
    fun `emoji is undone on its own`() {
        assertEquals("nice", type("nice\uD83D\uDE00;undo "))
    }

    // One undo must not take a whole unspaced sentence.
    @Test
    fun `scripts without spaces between words stay key by key`() {
        assertEquals("\u6211\u662F", type("\u6211\u662F\u4EBA;undo "))
        setField("")
        assertEquals("\u0E2A\u0E27", type("\u0E2A\u0E27\u0E22;undo "))
    }

    @Test
    fun `a field the app emptied does not glue two words together`() {
        type("ok")
        setField("")
        assertEquals("", type("hi ;undo "))
    }

    @Test
    fun `a word typed after the cursor moved is undone alone`() {
        type("hel")
        setField("start middle end", "start ".length)
        assertEquals("start middle end", type("new ;undo "))
    }

    // "el" is in front of the cursor in both places: it was not typed here.
    @Test
    fun `letters that were already in the field are never deleted`() {
        type("hel")
        setField("bel")
        assertEquals("bell", type("lo ;undo "))
        assertEquals("bel", type(";undo "))
    }
}
