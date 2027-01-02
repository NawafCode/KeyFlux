package com.keyflux.util

// Undo/redo history for text commits and deletes made through Gboard.
//
// Pure so the stack behaviour is unit tested; the InputConnection operations
// that feed it and replay it live in TextMacroHooker. The undo of a Commit is
// deleting that many chars before the cursor, the undo of a Delete is re-committing.

class UndoStack(maxSize: Int = 50) {

    private val limit = maxOf(1, maxSize)

    sealed class Action {
        data class Commit(val text: String) : Action()
        // text = deleted before cursor, after = deleted after cursor (forward delete)
        data class Delete(val text: String, val after: String = "") : Action()
    }

    private val undo = java.util.ArrayDeque<Action>()
    private val redo = java.util.ArrayDeque<Action>()
    // Commits that match the start of ";undo" or ";redo" sit here until the
    // trigger fires (discarded) or diverges into normal typing (flushed).
    private val pending = StringBuilder()

    @Synchronized
    fun recordCommit(text: String) {
        if (text.isEmpty() || text.length > MAX_COMMIT) return
        val candidate = if (pending.isEmpty()) text else pending.toString() + text
        if (isTriggerPrefix(candidate)) {
            pending.append(text)
            return
        }
        flushPending()
        // Gboard commits a word and its trailing space as two separate calls;
        // folding that space into the word lets one ;undo revert the whole word.
        if (text == " ") {
            val prev = undo.peekLast()
            if (prev is Action.Commit && !prev.text.endsWith(" ") && prev.text.length + 1 <= MAX_COMMIT) {
                undo.removeLast()
                undo.addLast(Action.Commit(prev.text + " "))
                redo.clear()
                return
            }
        }
        push(undo, Action.Commit(text))
        redo.clear()
    }

    @Synchronized
    fun recordDelete(text: String, after: String = "") {
        if (text.isEmpty() && after.isEmpty()) return
        if (pending.isNotEmpty() && after.isEmpty()) {
            val drop = minOf(pending.length, text.length)
            pending.setLength(pending.length - drop)
            val rest = text.substring(0, text.length - drop)
            if (rest.isEmpty()) return
            push(undo, Action.Delete(rest))
            redo.clear()
            return
        }
        if (pending.isNotEmpty()) flushPending()
        push(undo, Action.Delete(text, after))
        redo.clear()
    }

    // Replaces the trigger commits that were just deleted by a macro or .date
    // expansion with the expanded text so one ;undo reverts the expansion.
    @Synchronized
    fun recordExpansion(trigger: String, replacement: String) {
        if (pending.isNotEmpty()) flushPending()
        stripTrailingCommits(trigger)
        if (replacement.isNotEmpty() && replacement.length <= MAX_COMMIT) {
            push(undo, Action.Commit(replacement))
            redo.clear()
        }
    }

    // Gboard commits a typed word one key at a time. Joins those keys into one
    // step, so an undo takes back the word and not just its last letter. [before]
    // is the text in front of the trigger: keys typed elsewhere, before the cursor
    // moved or the app emptied the field, are not part of the word.
    @Synchronized
    fun joinTypedWord(before: String) {
        var word = ""
        var keys = 0
        for (action in undo.descendingIterator()) {
            val typed = (action as? Action.Commit)?.text ?: break
            // Only the newest key can carry the space that was folded into it.
            if (!isWordKey(if (keys == 0) typed.removeSuffix(" ") else typed)) break
            if (!before.endsWith(typed + word)) {
                // Mid-word there is no telling which of these keys were typed here.
                val start = before.length - word.length
                if (start > 0 && !before[start - 1].isWhitespace()) return
                break
            }
            word = typed + word
            keys++
        }
        if (keys < 2) return
        repeat(keys) { undo.removeLast() }
        undo.addLast(Action.Commit(word))
    }

    @Synchronized
    fun peekUndo(): Action? = undo.peekLast()

    @Synchronized
    fun peekRedo(): Action? = redo.peekLast()

    @Synchronized
    fun undo(): Action? {
        if (undo.isEmpty()) return null
        pending.setLength(0)
        return undo.pollLast()?.also { redo.addLast(it) }
    }

    @Synchronized
    fun redo(): Action? {
        if (redo.isEmpty()) return null
        pending.setLength(0)
        return redo.pollLast()?.also { undo.addLast(it) }
    }

    @Synchronized
    fun clear() {
        undo.clear()
        redo.clear()
        pending.setLength(0)
    }

    private fun stripTrailingCommits(trigger: String) {
        var remaining = trigger
        while (remaining.isNotEmpty()) {
            val last = undo.peekLast() as? Action.Commit ?: break
            when {
                remaining.endsWith(last.text) -> {
                    undo.removeLast()
                    remaining = remaining.substring(0, remaining.length - last.text.length)
                }
                last.text.endsWith(remaining) -> {
                    undo.removeLast()
                    val keep = last.text.substring(0, last.text.length - remaining.length)
                    if (keep.isNotEmpty()) undo.addLast(Action.Commit(keep))
                    remaining = ""
                }
                else -> break
            }
        }
    }

    private fun flushPending() {
        if (pending.isEmpty()) return
        val buffered = pending.toString()
        pending.setLength(0)
        if (buffered.length <= MAX_COMMIT) {
            push(undo, Action.Commit(buffered))
            redo.clear()
        }
    }

    private fun push(q: java.util.ArrayDeque<Action>, action: Action) {
        if (q.size >= limit) q.removeFirst()
        q.addLast(action)
    }

    companion object {
        // bigger than this is a paste, not typing
        const val MAX_COMMIT = 500

        // No spaces between words here, so a run of keys can be a whole sentence.
        private val UNSPACED_SCRIPTS = setOf(
            Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA,
            Character.UnicodeScript.THAI, Character.UnicodeScript.LAO, Character.UnicodeScript.KHMER,
            Character.UnicodeScript.MYANMAR
        )

        // A single key press that builds a word. An emoji is a step of its own.
        private fun isWordKey(text: String): Boolean {
            if (text.isEmpty()) return false
            val key = text.codePointAt(0)
            return Character.charCount(key) == text.length && !Character.isWhitespace(key) &&
                Character.getType(key) != Character.OTHER_SYMBOL.toInt() &&
                Character.UnicodeScript.of(key) !in UNSPACED_SCRIPTS
        }

        private fun isTriggerPrefix(text: String): Boolean {
            if (text.isEmpty() || text[0] != MacroEngine.DEFAULT_PREFIX) return false
            return ";undo".startsWith(text, ignoreCase = true) ||
                ";redo".startsWith(text, ignoreCase = true)
        }

        // What InputConnection operation to apply: undo inverts the recorded
        // action, redo replays it as originally performed.
        fun effect(action: Action, isUndo: Boolean): Action = when {
            isUndo && action is Action.Commit -> Action.Delete(action.text)
            isUndo && action is Action.Delete -> Action.Commit(action.text + action.after)
            else -> action
        }
    }
}
