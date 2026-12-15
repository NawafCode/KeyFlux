package com.keyflux

import android.content.ClipboardManager
import android.content.Context
import android.view.KeyEvent
import android.view.inputmethod.InputConnection
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Committed text: the one seam where paste sanitizing, macros and the date
// shortcut intercept before the field sees the text.
//
// The connection is wrapped in a proxy. getCurrentInputConnection() runs on
// every keystroke, so the last wrapper is cached per real connection instead of
// allocating a new proxy each time.
object TextMacroHooker {

    const val PREF_DATE_MACRO = "keyflux_enable_date_macro"
    const val TRIGGER = ".date"
    private const val MAX_EXPANSION = 4096

    private class Wrapped(val original: InputConnection, val proxy: InputConnection, val handler: Handler)

    @Volatile
    private var cached: Wrapped? = null

    internal fun clearUndo() {
        cached?.handler?.clearUndo()
    }

    fun initGboard(plugin: PluginEntry, classLoader: ClassLoader) {
        try {
            XposedHelpers.findAndHookMethod(
                "android.inputmethodservice.InputMethodService",
                classLoader,
                "getCurrentInputConnection",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        try {
                            val real = param.result as? InputConnection ?: return

                            // never wrap a wrapper
                            if (Proxy.isProxyClass(real.javaClass) &&
                                Proxy.getInvocationHandler(real) is Handler
                            ) return

                            val current = cached
                            if (current != null && current.original === real) {
                                param.result = current.proxy
                                return
                            }

                            val handler = Handler(plugin, real)
                            val proxy = Proxy.newProxyInstance(
                                classLoader,
                                arrayOf(InputConnection::class.java),
                                handler
                            ) as InputConnection
                            // two threads can build one at once, both are usable
                            cached = Wrapped(real, proxy, handler)
                            param.result = proxy
                        } catch (t: Throwable) {
                            plugin.log("InputConnection wrap failed: ${t.message}")
                        }
                    }
                }
            )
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

    class Handler(
        private val plugin: PluginEntry,
        private val original: InputConnection
    ) : InvocationHandler {

        private val undoStack = UndoStack()

        internal fun clearUndo() {
            undoStack.clear()
        }

        // equals/hashCode/toString describe the proxy itself, otherwise Gboard
        // treats it as a duplicate of the real connection inside collections
        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
            when (method.name) {
                "equals" -> if (args?.size == 1) return proxy === args[0]
                "hashCode" -> if (args.isNullOrEmpty()) return System.identityHashCode(proxy)
                "toString" -> if (args.isNullOrEmpty()) return "KeyFluxInputConnection"
            }

            if (method.name == "commitText" && args != null && args.size >= 2) {
                val text = args[0] as? CharSequence
                val cursor = args[1] as? Int ?: 1
                sanitizePaste(text)?.let { cleaned ->
                    return try {
                        val ok = original.commitText(cleaned, cursor)
                        if (ok) recordCommit(cleaned)
                        ok
                    } catch (e: Exception) {
                        false
                    }
                }
                tryActionMacro(text)?.let { return it }
                tryExpandMacro(text)?.let { return it }
                tryExpand(text, cursor)?.let { return it }
                recordCommit(text)
            } else if (method.name == "deleteSurroundingText" && args != null && args.size >= 2) {
                recordDelete(args, inCodePoints = false)
            } else if (method.name == "deleteSurroundingTextInCodePoints" && args != null && args.size >= 2) {
                recordDelete(args, inCodePoints = true)
            } else if (method.name == "sendKeyEvent" && args != null && args.isNotEmpty()) {
                recordKeyDelete(args[0] as? KeyEvent)
            }

            return try {
                if (args != null) method.invoke(original, *args) else method.invoke(original)
            } catch (e: InvocationTargetException) {
                throw e.targetException ?: e
            }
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
        private fun tryActionMacro(text: CharSequence?): Boolean? {
            if (text == null || text.toString() != " ") return null
            if (!plugin.prefs.enableUndo) return null
            if (plugin.isCurrentFieldSecure) return null

            val before = try {
                original.getTextBeforeCursor(16, 0)?.toString()
            } catch (t: Throwable) {
                null
            } ?: return null
            val isUndo = when {
                before.endsWith("${MacroEngine.DEFAULT_PREFIX}undo", ignoreCase = true) -> true
                before.endsWith("${MacroEngine.DEFAULT_PREFIX}redo", ignoreCase = true) -> false
                else -> return null
            }
            val name = if (isUndo) "undo" else "redo"
            val peeked = (if (isUndo) undoStack.peekUndo() else undoStack.peekRedo()) ?: return null
            val effect = UndoStack.effect(peeked, isUndo)
            val triggerLen = name.length + 1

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
                } catch (t: Throwable) {
                    null
                } ?: return false
                if (rawBefore.length < triggerLen + delete.text.length) return false
                val target = rawBefore.substring(0, rawBefore.length - triggerLen)
                if (!target.endsWith(delete.text)) return false
            }
            if (delete.after.isNotEmpty()) {
                val rawAfter = try {
                    original.getTextAfterCursor(delete.after.length, 0)?.toString()
                } catch (t: Throwable) {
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

        private fun recordDelete(args: Array<out Any?>?, inCodePoints: Boolean) {
            if (args == null || !plugin.prefs.enableUndo || plugin.isCurrentFieldSecure) return
            val before = args.getOrNull(0) as? Int ?: 0
            val after = args.getOrNull(1) as? Int ?: 0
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
            } catch (t: Throwable) {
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
            } catch (t: Throwable) {
                // ignore broken connection
            }
        }

        // commitText result when a macro trigger fired, null to continue normally
        private fun tryExpandMacro(text: CharSequence?): Boolean? {
            if (text == null || text.toString() != " ") return null
            if (!plugin.prefs.enableMacros) return null
            if (plugin.isCurrentFieldSecure) return null

            val before = try {
                original.getTextBeforeCursor(64, 0)?.toString()
            } catch (t: Throwable) {
                null
            } ?: return null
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
            } catch (t: Throwable) {
                null
            }
        }

        // commitText result when the date macro fired, null to continue normally
        private fun tryExpand(text: CharSequence?, cursor: Int): Boolean? {
            if (text == null || text.length != 1) return null
            if (!plugin.prefs.enableDateMacro) return null
            if (plugin.isCurrentFieldSecure) return null

            try {
                val before = original.getTextBeforeCursor(TRIGGER.length, 0)?.toString() ?: return null
                if (!shouldExpandDateMacro(text.toString(), before)) return null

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
}
