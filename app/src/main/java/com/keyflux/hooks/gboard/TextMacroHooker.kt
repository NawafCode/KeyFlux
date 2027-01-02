package com.keyflux.hooks.gboard

import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.InputContentInfo
import android.view.inputmethod.TextAttribute
import com.keyflux.PluginEntry
import com.keyflux.util.MacroEngine
import com.keyflux.util.PasteSanitizer
import com.keyflux.util.UndoStack
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Committed text: the one seam where paste sanitizing, macros, undo/redo, and
// the .date shortcut intercept before the field sees the text.
//
// Uses the framework InputConnectionWrapper instead of java.lang.reflect.Proxy
// so every keystroke delegates natively with zero reflection or varargs boxing,
// while still matching the exact Android API surface of the host device.
object TextMacroHooker {

    const val PREF_DATE_MACRO = "keyflux_enable_date_macro"
    const val TRIGGER = ".date"
    private const val MAX_EXPANSION = 4096
    private const val WRAPPER_SUFFIX = "KeyFluxInputConnection"

    private class Wrapped(
        val original: InputConnection,
        val wrapper: KeyFluxInputConnection
    )

    @Volatile
    private var cached: Wrapped? = null

    // Set on the calling thread while commitContent runs, so the hook below
    // returns the framework's own connection.
    private val committingContent = ThreadLocal<Boolean>()

    internal fun clearUndo() {
        cached?.wrapper?.clearUndo()
    }

    internal fun clearCachedProxy() {
        cached = null
    }

    private fun unwrapIfPreviousGeneration(conn: InputConnection): InputConnection {
        if (conn !is InputConnectionWrapper) return conn
        val name = conn.javaClass.name
        if (!name.endsWith(WRAPPER_SUFFIX)) return conn
        return try {
            val m = conn.javaClass.getMethod("unwrapKeyFluxTarget")
            (m.invoke(conn) as? InputConnection) ?: conn
        } catch (_: Throwable) {
            conn
        }
    }

    private fun wrap(plugin: PluginEntry, original: InputConnection): KeyFluxInputConnection =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Api33KeyFluxInputConnection(plugin, original)
        } else {
            KeyFluxInputConnection(plugin, original)
        }

    fun initGboard(plugin: PluginEntry, classLoader: ClassLoader) {
        try {
            plugin.hookMethod(
                "InputConnection",
                "android.inputmethodservice.InputMethodService",
                classLoader,
                "getCurrentInputConnection"
            ) { chain ->
                val result = chain.proceed()
                val raw = result as? InputConnection ?: return@hookMethod result
                if (committingContent.get() == true) return@hookMethod result
                plugin.health.recordHit("InputConnection")
                try {
                    // Never double-wrap our own wrapper from this generation.
                    if (raw is KeyFluxInputConnection) return@hookMethod raw

                    // Unwrap a leftover wrapper from an earlier hot-reload
                    // generation so its old ClassLoader can be collected.
                    val real = unwrapIfPreviousGeneration(raw)

                    val current = cached
                    if (current != null && current.original === real) {
                        return@hookMethod current.wrapper
                    }

                    val wrapper = wrap(plugin, real)
                    cached = Wrapped(real, wrapper)
                    wrapper
                } catch (t: Throwable) {
                    plugin.log("InputConnection wrap failed: ${t.message}")
                    result
                }
            }
            plugin.log("InputConnection wrapped")
        } catch (t: Throwable) {
            plugin.logAlways("InputConnection hook failed: ${t.message}")
            plugin.failedHooks.add("InputConnection")
        }
    }

    // plain trigger check, unit tested
    fun shouldExpandDateMacro(committed: String, before: String): Boolean =
        committed == " " && before.endsWith(TRIGGER)

    internal fun takeLastCodePoints(text: String, count: Int): String {
        if (count <= 0 || text.isEmpty()) return ""
        var i = text.length
        var left = count
        while (i > 0 && left > 0) {
            i = Character.offsetByCodePoints(text, i, -1)
            left--
        }
        return text.substring(i)
    }

    internal fun takeFirstCodePoints(text: String, count: Int): String {
        if (count <= 0 || text.isEmpty()) return ""
        var i = 0
        var left = count
        while (i < text.length && left > 0) {
            i = Character.offsetByCodePoints(text, i, 1)
            left--
        }
        return text.substring(0, i)
    }

    open class KeyFluxInputConnection(
        private val plugin: PluginEntry,
        private val original: InputConnection
    ) : InputConnectionWrapper(original, false) {

        private val undoStack = UndoStack()

        // Cross-classloader unwrap entry point used once after hot reload.
        @Suppress("unused")
        fun unwrapKeyFluxTarget(): InputConnection = original

        internal fun clearUndo() {
            undoStack.clear()
        }

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean =
            handleCommitText(text, newCursorPosition) { t, pos ->
                original.commitText(t, pos)
            }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            recordDelete(beforeLength, afterLength, inCodePoints = false)
            return original.deleteSurroundingText(beforeLength, afterLength)
        }

        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
            recordDelete(beforeLength, afterLength, inCodePoints = true)
            return original.deleteSurroundingTextInCodePoints(beforeLength, afterLength)
        }

        override fun sendKeyEvent(event: KeyEvent?): Boolean {
            recordKeyDelete(event)
            return original.sendKeyEvent(event)
        }

        // Before sending an image the framework grants the app read access to
        // it, but only if getCurrentInputConnection() is the same object as the
        // connection committing it. Our wrapper fails that check and the app
        // then cannot open the image, so step aside for the call.
        override fun commitContent(inputContentInfo: InputContentInfo, flags: Int, opts: Bundle?): Boolean {
            committingContent.set(true)
            return try {
                original.commitContent(inputContentInfo, flags, opts)
            } finally {
                committingContent.remove()
            }
        }

        protected fun handleCommitText(
            text: CharSequence?,
            cursor: Int,
            delegate: (CharSequence?, Int) -> Boolean
        ): Boolean {
            sanitizePaste(text)?.let { cleaned ->
                return try {
                    val ok = delegate(cleaned, cursor)
                    if (ok) recordCommit(cleaned)
                    ok
                } catch (_: Exception) {
                    false
                }
            }
            // Share one Binder round-trip across undo, macros, and .date on space.
            if (text != null && text.length == 1 && text[0] == ' ' && !plugin.isCurrentFieldSecure &&
                (plugin.prefs.enableUndo || plugin.prefs.enableMacros || plugin.prefs.enableDateMacro)
            ) {
                val before = try {
                    original.getTextBeforeCursor(64, 0)?.toString()
                } catch (_: Throwable) {
                    null
                }
                if (before != null) {
                    tryActionMacro(before)?.let { return it }
                    tryExpandMacro(before)?.let { return it }
                    tryExpand(before, cursor)?.let { return it }
                }
            }
            val committed = delegate(text, cursor)
            if (committed) recordCommit(text)
            return committed
        }

        // cleaned text when the paste sanitizer changed it, null to leave alone
        private fun sanitizePaste(text: CharSequence?): CharSequence? {
            if (text == null) return null
            if (!plugin.prefs.pasteSanitize) return null
            if (plugin.isCurrentFieldSecure) return null
            val cleaned = PasteSanitizer.sanitize(text)
            return if (cleaned.toString() == text.toString()) null else cleaned
        }

        // ;undo / ;redo replay the last action, null to continue normally
        private fun tryActionMacro(before: String): Boolean? {
            if (!plugin.prefs.enableUndo) return null
            val isUndo = when {
                before.endsWith("${MacroEngine.DEFAULT_PREFIX}undo", ignoreCase = true) -> true
                before.endsWith("${MacroEngine.DEFAULT_PREFIX}redo", ignoreCase = true) -> false
                else -> return null
            }
            val name = if (isUndo) "undo" else "redo"
            val triggerLen = name.length + 1
            if (isUndo) undoStack.joinTypedWord(before.dropLast(triggerLen))
            val peeked = (if (isUndo) undoStack.peekUndo() else undoStack.peekRedo()) ?: return null
            val effect = UndoStack.effect(peeked, isUndo)

            // Verify surrounding text still matches before deleting so moving the
            // cursor elsewhere never erases unrelated text.
            if (effect is UndoStack.Action.Delete && !matchesSurrounding(triggerLen, effect)) {
                plugin.log("$name skipped: cursor moved")
                return null
            }

            val action = (if (isUndo) undoStack.undo() else undoStack.redo()) ?: return null
            val applied = UndoStack.effect(action, isUndo)
            val verb = if (applied is UndoStack.Action.Delete) "delete" else "commit"

            plugin.log("$name: $verb (${actionLen(applied)} chars)")
            var inBatch = false
            try {
                inBatch = original.beginBatchEdit()
                original.deleteSurroundingText(triggerLen, 0) // drop the trigger
                when {
                    applied is UndoStack.Action.Delete ->
                        original.deleteSurroundingText(applied.text.length, applied.after.length)
                    isUndo && action is UndoStack.Action.Delete -> {
                        if (action.text.isNotEmpty()) original.commitText(action.text, 1)
                        if (action.after.isNotEmpty()) original.commitText(action.after, 0)
                    }
                    applied is UndoStack.Action.Commit ->
                        original.commitText(applied.text, 1)
                }
                return true
            } catch (t: Throwable) {
                plugin.log("$name failed: ${t.message}")
                return null
            } finally {
                if (inBatch) try {
                    original.endBatchEdit()
                } catch (t: Throwable) {
                    plugin.log("$name endBatchEdit failed: ${t.message}")
                }
            }
        }

        private fun matchesSurrounding(triggerLen: Int, delete: UndoStack.Action.Delete): Boolean {
            if (delete.text.isNotEmpty()) {
                val rawBefore = try {
                    original.getTextBeforeCursor(triggerLen + delete.text.length, 0)?.toString()
                } catch (_: Throwable) {
                    null
                } ?: return false
                if (rawBefore.length < triggerLen + delete.text.length) return false
                val target = rawBefore.substring(0, rawBefore.length - triggerLen)
                if (!target.endsWith(delete.text)) return false
            }
            if (delete.after.isNotEmpty()) {
                val rawAfter = try {
                    original.getTextAfterCursor(delete.after.length, 0)?.toString()
                } catch (_: Throwable) {
                    null
                } ?: return false
                if (!rawAfter.startsWith(delete.after)) return false
            }
            return true
        }

        private fun actionLen(action: UndoStack.Action): Int = when (action) {
            is UndoStack.Action.Commit -> action.text.length
            is UndoStack.Action.Delete -> action.text.length + action.after.length
        }

        private fun recordCommit(text: CharSequence?) {
            if (text == null || !plugin.prefs.enableUndo || plugin.isCurrentFieldSecure) return
            val s = text.toString()
            if (s.isNotEmpty() && s.length <= UndoStack.MAX_COMMIT) undoStack.recordCommit(s)
        }

        private fun recordDelete(before: Int, after: Int, inCodePoints: Boolean) {
            if (!plugin.prefs.enableUndo || plugin.isCurrentFieldSecure) return
            if (before <= 0 && after <= 0) return
            val leftChars = if (inCodePoints) minOf(before * 2, UndoStack.MAX_COMMIT) else before
            val rightChars = if (inCodePoints) minOf(after * 2, UndoStack.MAX_COMMIT) else after
            val (b, a) = try {
                val rawLeft = if (leftChars > 0) original.getTextBeforeCursor(leftChars, 0)?.toString() ?: "" else ""
                val rawRight = if (rightChars > 0) original.getTextAfterCursor(rightChars, 0)?.toString() ?: "" else ""
                if (inCodePoints) {
                    takeLastCodePoints(rawLeft, before) to takeFirstCodePoints(rawRight, after)
                } else {
                    rawLeft to rawRight
                }
            } catch (_: Throwable) {
                "" to ""
            }
            if (b.isNotEmpty() || a.isNotEmpty()) undoStack.recordDelete(b, a)
        }

        // Gboard sends KEYCODE_DEL / KEYCODE_FORWARD_DEL for single-tap backspace
        // in both WebViews and EditTexts rather than deleteSurroundingText.
        private fun recordKeyDelete(event: KeyEvent?) {
            if (event == null || event.action != KeyEvent.ACTION_DOWN) return
            if (!plugin.prefs.enableUndo || plugin.isCurrentFieldSecure) return
            val forward = when (event.keyCode) {
                KeyEvent.KEYCODE_DEL -> false
                KeyEvent.KEYCODE_FORWARD_DEL -> true
                else -> return
            }
            try {
                val selected = original.getSelectedText(0)?.toString().orEmpty()
                if (selected.isNotEmpty()) {
                    if (selected.length <= UndoStack.MAX_COMMIT) undoStack.recordDelete(selected, "")
                    return
                }
                if (forward) {
                    val right = takeFirstCodePoints(original.getTextAfterCursor(2, 0)?.toString().orEmpty(), 1)
                    if (right.isNotEmpty()) undoStack.recordDelete("", right)
                } else {
                    val left = takeLastCodePoints(original.getTextBeforeCursor(2, 0)?.toString().orEmpty(), 1)
                    if (left.isNotEmpty()) undoStack.recordDelete(left, "")
                }
            } catch (_: Throwable) {
                // ignore broken connection
            }
        }

        // commitText result when a macro trigger fired, null to continue normally
        private fun tryExpandMacro(before: String): Boolean? {
            if (!plugin.prefs.enableMacros) return null
            val name = MacroEngine.trigger(before) ?: return null
            var expansion = MacroEngine.expansion(name, plugin.userMacros) { resolveDynamic(it) } ?: return null
            if (name.equals("clip", ignoreCase = true) && plugin.prefs.pasteSanitize) {
                expansion = PasteSanitizer.sanitize(expansion).toString()
            }
            if (expansion.length > MAX_EXPANSION) expansion = expansion.take(MAX_EXPANSION)

            // Never log expansion contents: ;clip or a user macro may hold private text.
            plugin.log("macro $name (${expansion.length} chars)")
            val trigger = "${MacroEngine.DEFAULT_PREFIX}$name"
            var inBatch = false
            try {
                inBatch = original.beginBatchEdit()
                original.deleteSurroundingText(trigger.length, 0) // trigger plus prefix
                val ok = original.commitText(expansion, 1)
                if (ok && plugin.prefs.enableUndo) undoStack.recordExpansion(trigger, expansion)
                return ok
            } catch (t: Throwable) {
                plugin.log("macro failed: ${t.message}")
                return null
            } finally {
                if (inBatch) try {
                    original.endBatchEdit()
                } catch (t: Throwable) {
                    plugin.log("macro endBatchEdit failed: ${t.message}")
                }
            }
        }

        private fun resolveDynamic(name: String): String? = when (name.lowercase()) {
            "dt" -> SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
            "dtt" -> SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
            "time" -> SimpleDateFormat("HH:mm", Locale.US).format(Date())
            "clip" -> readClipboard()
            else -> null
        }

        private fun readClipboard(): String? {
            val context = plugin.appContext ?: return null
            return try {
                val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
                manager.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
            } catch (_: Throwable) {
                null
            }
        }

        // commitText result when the date macro fired, null to continue normally
        private fun tryExpand(before: String, cursor: Int): Boolean? {
            if (!plugin.prefs.enableDateMacro) return null
            if (!shouldExpandDateMacro(" ", before)) return null
            try {
                val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
                plugin.log("macro expanded to $stamp")
                val expansion = "$stamp "
                var inBatch = false
                try {
                    inBatch = original.beginBatchEdit()
                    original.deleteSurroundingText(TRIGGER.length, 0)
                    val ok = original.commitText(expansion, cursor)
                    if (ok && plugin.prefs.enableUndo) undoStack.recordExpansion(TRIGGER, expansion)
                    return ok
                } finally {
                    if (inBatch) try {
                        original.endBatchEdit()
                    } catch (t: Throwable) {
                        plugin.log("date endBatchEdit failed: ${t.message}")
                    }
                }
            } catch (t: Throwable) {
                plugin.log("macro failed: ${t.message}")
                return null
            }
        }
    }

    // Separate subclass loaded only on API 33+ so API 26-32 ART never sees
    // TextAttribute in KeyFluxInputConnection's method table.
    private class Api33KeyFluxInputConnection(
        plugin: PluginEntry,
        private val originalTarget: InputConnection
    ) : KeyFluxInputConnection(plugin, originalTarget) {

        @android.annotation.SuppressLint("NewApi")
        override fun commitText(
            text: CharSequence,
            newCursorPosition: Int,
            textAttribute: TextAttribute?
        ): Boolean = handleCommitText(text, newCursorPosition) { t, pos ->
            originalTarget.commitText(t ?: "", pos, textAttribute)
        }
    }
}
