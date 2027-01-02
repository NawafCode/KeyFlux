package com.keyflux

import com.keyflux.hooks.gboard.ClipboardHooker
import com.keyflux.hooks.gboard.ClipboardQueryRewriter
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
    ): ClipboardQueryRewriter.QueryRewrite =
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

    // Selections as Gboard builds them: 18.8 by comparing item_type, lite by
    // binding the wanted type and its mask.
    @Test
    fun `clipboard size limits recent copies and never the pinned ones`() {
        val order = "timestamp DESC limit 100"
        val recent = rewrite("(item_type & 1) = 0 AND (item_type & 2) = 0 AND timestamp >= ?", arrayOf("7"), order)
        assertEquals("timestamp DESC limit 10", recent.sortOrder)
        assertEquals(order, rewrite("(item_type & 1) != 0", null, order).sortOrder)

        val byType = "((item_type | ?) - (item_type & ?)) & ? = 0"
        val recentLite = rewrite("$byType and timestamp >= ?", arrayOf("0", "0", "3", "7"), order)
        assertEquals("timestamp DESC limit 10", recentLite.sortOrder)
        assertEquals(listOf("0", "0", "3", (now - threeDays).toString()), recentLite.selectionArgs!!.toList())
        assertEquals(order, rewrite(byType, arrayOf("1", "1", "1"), order).sortOrder)
    }

    @Test
    fun `a size above Gboard's pinned limit raises it`() {
        val r = rewrite("(item_type & 1) != 0", null, "timestamp DESC limit 100", clipSize = 250)
        assertEquals("timestamp DESC limit 250", r.sortOrder)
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

    @Test
    fun `retention limit helper returns now for forever and clamps positive spans`() {
        assertEquals(now, ClipboardHooker.resolveRetentionLimitMillis(-1L, now))
        assertEquals(threeDays, ClipboardHooker.resolveRetentionLimitMillis(threeDays, now))
        assertEquals(now, ClipboardHooker.resolveRetentionLimitMillis(now + 10_000L, now))
    }

    @Test
    fun `delete rewrite updates timestamp cutoff for expiration deletes only`() {
        val forever = ClipboardHooker.rewriteDelete("item_type = ? AND timestamp < ?", arrayOf("0", "999"), -1L, now)
        assertEquals(listOf("0", "0"), forever!!.toList())

        val bounded = ClipboardHooker.rewriteDelete("timestamp <= ?", arrayOf("999"), threeDays, now)
        assertEquals(listOf((now - threeDays).toString()), bounded!!.toList())

        // manual delete by _id must never be touched
        assertNull(ClipboardHooker.rewriteDelete("_id = ?", arrayOf("42"), -1L, now))
    }

    @Test
    fun `takeUpToDistinctGroups keeps more than five items and groups shared timestamps`() {
        val items = listOf(
            "a1" to 100L, "a2" to 100L, // same copy event (multi-entity)
            "b" to 90L, "c" to 80L, "d" to 70L, "e" to 60L, "f" to 50L, "g" to 40L
        )
        val kept = ClipboardHooker.takeUpToDistinctGroups(items, 6) { it.second }
        assertEquals(listOf("a1", "a2", "b", "c", "d", "e", "f"), kept.map { it.first })

        val capped3 = ClipboardHooker.takeUpToDistinctGroups(items, 3) { it.second }
        assertEquals(listOf("a1", "a2", "b", "c"), capped3.map { it.first })

        // null timestamps count individually instead of collapsing into one group
        val nulls = listOf("n1" to null, "n2" to null, "n3" to null)
        assertEquals(2, ClipboardHooker.takeUpToDistinctGroups(nulls, 2) { it.second }.size)
    }

    @Test
    fun `buildClipList honours clipSize past 5 and preserves headers when requested`() {
        val unpinned = (1..12).map { "u$it" to it.toLong() }
        val pinned = listOf("p1" to 100L, "p2" to 200L)
        val promo = listOf("w1" to 1L)
        val hdrRecent = "HDR_RECENT" to -1L
        val hdrPinned = "HDR_PINNED" to -2L
        val hdrPromo = "HDR_PROMO" to -3L

        val withHeaders = ClipboardHooker.buildClipList(
            unpinned, pinned, promo,
            clipSize = 9, includeHeaders = true,
            hdrRecent, hdrPinned, hdrPromo
        ) { it.second }
        assertEquals(
            listOf("HDR_RECENT", "u1", "u2", "u3", "u4", "u5", "u6", "u7", "u8", "u9",
                "HDR_PINNED", "p1", "p2", "HDR_PROMO", "w1"),
            withHeaders.map { it.first }
        )

        val noHeaders = ClipboardHooker.buildClipList(
            unpinned, pinned, promo,
            clipSize = 100, includeHeaders = false,
            hdrRecent, hdrPinned, hdrPromo
        ) { it.second }
        assertEquals(15, noHeaders.size)
        assertFalse(noHeaders.contains(hdrRecent))
    }

    @Test
    fun `unpinnedRange locates items with or without a leading recent header`() {
        val recent = "HDR_RECENT"
        val pinned = "HDR_PINNED"
        assertEquals(1..2, ClipboardHooker.unpinnedRange(listOf(recent, "u1", "u2", pinned, "p1"), recent, pinned))
        assertEquals(0..1, ClipboardHooker.unpinnedRange(listOf("u1", "u2", pinned, "p1"), recent, pinned))
        assertNull(ClipboardHooker.unpinnedRange(listOf(recent, pinned, "p1"), recent, pinned))
        assertNull(ClipboardHooker.unpinnedRange(listOf(recent, "u1", "u2"), recent, pinned))
    }

    @Test
    fun `huge clip retention span never underflows below epoch zero`() {
        val hundredYears = 36500L * 24 * 60 * 60 * 1000
        val q = rewrite("timestamp >= ?", arrayOf("999"), null, clipTimeMillis = hundredYears)
        assertEquals("0", q.selectionArgs!![0])

        val d = ClipboardHooker.rewriteDelete("timestamp < ?", arrayOf("999"), hundredYears, now)
        assertEquals("0", d!![0])
    }

    @Test
    fun `shouldBlockByMetadata respects EXTRA_IS_SENSITIVE and blocked timestamp cache`() {
        assertFalse(ClipboardHooker.shouldBlockByMetadata(false, true, true, 100L, 100L))
        assertTrue(ClipboardHooker.shouldBlockByMetadata(true, true, false, 100L, -1L))
        assertTrue(ClipboardHooker.shouldBlockByMetadata(true, false, true, 100L, -1L))
        assertTrue(ClipboardHooker.shouldBlockByMetadata(true, false, false, 555L, 555L))
        assertFalse(ClipboardHooker.shouldBlockByMetadata(true, false, false, 556L, 555L))
        assertFalse(ClipboardHooker.shouldBlockByMetadata(true, false, false, 0L, 0L))
    }
}
