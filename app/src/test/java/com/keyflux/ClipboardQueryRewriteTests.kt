package com.keyflux

import org.junit.Assert.*
import org.junit.Test

/* query rewrite: retention bound in selectionArgs, limit in sortOrder */
class ClipboardQueryRewriteTests {

    private val now = 1_700_000_000_000L
    private val threeDays = 3L * 24 * 60 * 60 * 1000

    private fun rewrite(
        selection: String?,
        args: Array<String>?,
        sortOrder: String?,
        clipSize: Int = 10,
        clipTimeMillis: Long = threeDays
    ): ClipboardHooker.QueryRewrite =
        ClipboardHooker.rewriteQuery(selection, args, sortOrder, clipSize, clipTimeMillis, now)

    @Test
    fun `rewrites timestamp predicate selection args`() {
        val r = rewrite("timestamp >= ? AND type = ?", arrayOf("0", "text"), null)
        assertEquals((now - threeDays).toString(), r.selectionArgs!![0])
        assertEquals("text", r.selectionArgs!![1])
        assertEquals("timestamp >= ? AND type = ?", r.selection)
        assertNull(r.sortOrder)
    }

    @Test
    fun `handles uppercase TIMESTAMP case-insensitively`() {
        val r = rewrite("TIMESTAMP >= ?", arrayOf("0"), null)
        assertEquals((now - threeDays).toString(), r.selectionArgs!![0])
    }

    @Test
    fun `handles extra whitespace around operator`() {
        val r = rewrite("timestamp  >=  ?", arrayOf("0"), null)
        assertEquals((now - threeDays).toString(), r.selectionArgs!![0])
    }

    @Test
    fun `rewrites limit clause in sort order`() {
        val r = rewrite(null, null, "timestamp DESC limit 20", clipSize = 10)
        assertEquals("timestamp DESC limit 10", r.sortOrder)
    }

    @Test
    fun `rewrites limit with ascending order`() {
        val r = rewrite(null, null, "timestamp asc limit 100", clipSize = 5)
        assertEquals("timestamp asc limit 5", r.sortOrder)
    }

    @Test
    fun `forever mode sets timestamp to 0`() {
        val r = rewrite("timestamp >= ?", arrayOf("12345"), null, clipTimeMillis = -1L)
        assertEquals("0", r.selectionArgs!![0])
    }

    @Test
    fun `selection without timestamp is left untouched`() {
        val r = rewrite("type = ?", arrayOf("text"), null)
        assertEquals(listOf("text"), r.selectionArgs!!.toList())
    }

    @Test
    fun `missing selection args leaves args unchanged`() {
        val r = rewrite("timestamp >= ?", null, null)
        assertNull(r.selectionArgs)
    }

    @Test
    fun `null selection and sort order stay null`() {
        val r = rewrite(null, null, null)
        assertNull(r.selection)
        assertNull(r.selectionArgs)
        assertNull(r.sortOrder)
    }

    @Test
    fun `sort order without limit is left untouched`() {
        val r = rewrite(null, null, "timestamp DESC")
        assertEquals("timestamp DESC", r.sortOrder)
    }

    @Test
    fun `query rewrite keeps original references when nothing matches`() {
        val args = arrayOf("text")
        val r = rewrite("type = ?", args, "timestamp DESC")
        assertSame(args, r.selectionArgs)
    }
}
