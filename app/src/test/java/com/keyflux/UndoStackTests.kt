package com.keyflux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UndoStackTests {

    @Test fun `commit is undone first`() {
        val stack = UndoStack()
        stack.recordCommit("hello ")
        stack.recordCommit("world")
        assertEquals(UndoStack.Action.Commit("world"), stack.undo())
        assertEquals(UndoStack.Action.Commit("hello "), stack.undo())
        assertNull(stack.undo())
    }

    @Test fun `redo replays the last undo`() {
        val stack = UndoStack()
        stack.recordCommit("a")
        stack.recordCommit("b")
        stack.undo()
        assertEquals(UndoStack.Action.Commit("b"), stack.redo())
        assertNull(stack.redo())
    }

    @Test fun `delete is undone by re-committing`() {
        val stack = UndoStack()
        stack.recordDelete("abc")
        assertEquals(UndoStack.Action.Delete("abc"), stack.undo())
    }

    @Test fun `a new commit clears redo`() {
        val stack = UndoStack()
        stack.recordCommit("a")
        stack.recordCommit("b")
        stack.undo()
        stack.recordCommit("c")
        assertNull(stack.redo())
        assertEquals(UndoStack.Action.Commit("c"), stack.undo())
    }

    @Test fun `empty commits and deletes are ignored`() {
        val stack = UndoStack()
        stack.recordCommit("")
        stack.recordDelete("")
        assertNull(stack.undo())
    }

    @Test fun `commits over the size limit are ignored`() {
        val stack = UndoStack()
        stack.recordCommit("x".repeat(UndoStack.MAX_COMMIT + 1))
        assertNull(stack.undo())
    }

    @Test fun `stack is bounded`() {
        val stack = UndoStack(maxSize = 2)
        stack.recordCommit("a")
        stack.recordCommit("b")
        stack.recordCommit("c")
        assertEquals(UndoStack.Action.Commit("c"), stack.undo())
        assertEquals(UndoStack.Action.Commit("b"), stack.undo())
        assertNull(stack.undo())
    }

    @Test fun `clear empties both stacks`() {
        val stack = UndoStack()
        stack.recordCommit("a")
        stack.undo()
        stack.clear()
        assertNull(stack.redo())
        assertNull(stack.undo())
    }

    @Test fun `typing semicolon-undo char by char undoes the real commit`() {
        val stack = UndoStack()
        stack.recordCommit("hello")
        for (ch in ";undo") stack.recordCommit(ch.toString())
        assertEquals(UndoStack.Action.Commit("hello"), stack.undo())
    }

    @Test fun `typing semicolon-redo char by char preserves and replays redo`() {
        val stack = UndoStack()
        stack.recordCommit("hello")
        for (ch in ";undo") stack.recordCommit(ch.toString())
        assertEquals(UndoStack.Action.Commit("hello"), stack.undo())
        for (ch in ";redo") stack.recordCommit(ch.toString())
        assertEquals(UndoStack.Action.Commit("hello"), stack.redo())
    }

    @Test fun `whole-word trigger commit does not pollute undo stack`() {
        val stack = UndoStack()
        stack.recordCommit("world")
        stack.recordCommit(";undo")
        assertEquals(UndoStack.Action.Commit("world"), stack.undo())
        stack.recordCommit(";redo")
        assertEquals(UndoStack.Action.Commit("world"), stack.redo())
    }

    @Test fun `diverging trigger flushes as normal typing`() {
        val stack = UndoStack()
        stack.recordCommit("a")
        stack.undo()
        stack.recordCommit(";")
        stack.recordCommit("u")
        stack.recordCommit("x")
        assertNull(stack.redo())
        assertEquals(UndoStack.Action.Commit("x"), stack.undo())
        assertEquals(UndoStack.Action.Commit(";u"), stack.undo())
    }

    @Test fun `backspace during trigger typing trims buffer without touching stacks`() {
        val stack = UndoStack()
        stack.recordCommit("hello")
        stack.undo()
        stack.recordCommit(";")
        stack.recordCommit("u")
        stack.recordDelete("u")
        for (ch in "redo") stack.recordCommit(ch.toString())
        assertEquals(UndoStack.Action.Commit("hello"), stack.redo())
    }

    @Test fun `trailing space folds into previous word commit`() {
        val stack = UndoStack()
        stack.recordCommit("test")
        stack.recordCommit(" ")
        assertEquals(UndoStack.Action.Commit("test "), stack.undo())
        assertNull(stack.undo())
    }

    @Test fun `effect inverts on undo and preserves on redo`() {
        val commit = UndoStack.Action.Commit("hi")
        val del = UndoStack.Action.Delete("bye")
        assertEquals(UndoStack.Action.Delete("hi"), UndoStack.effect(commit, isUndo = true))
        assertEquals(UndoStack.Action.Commit("bye"), UndoStack.effect(del, isUndo = true))
        assertEquals(UndoStack.Action.Commit("hi"), UndoStack.effect(commit, isUndo = false))
        assertEquals(UndoStack.Action.Delete("bye"), UndoStack.effect(del, isUndo = false))
    }
}
