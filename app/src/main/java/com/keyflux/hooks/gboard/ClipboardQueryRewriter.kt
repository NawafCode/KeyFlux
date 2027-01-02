package com.keyflux.hooks.gboard

// Pure clipboard SQL rewrite, retention clamping, list assembly, and metadata
// blocking helpers. Kept free of Android framework state so every rule stays
// unit tested on the JVM.
object ClipboardQueryRewriter {

    data class QueryRewrite(
        val selection: String?,
        val selectionArgs: Array<String>?,
        val sortOrder: String?
    )

    private val TIMESTAMP = Regex("(?i)timestamp\\s*>=\\s*\\?")
    private val TIMESTAMP_LT = Regex("(?i)timestamp\\s*<=?\\s*\\?")
    private val LIMIT = Regex("(?i)\\blimit\\s+(\\d+)")

    // Duration passed back to Gboard's retention helper: returning nowMillis for
    // "forever" makes both Instant.now().minusMillis(limit) and (now - limit)
    // land on epoch 0 without negative-timestamp underflow.
    fun resolveRetentionLimitMillis(clipTimeMillis: Long, nowMillis: Long): Long =
        if (clipTimeMillis < 0L) nowMillis else minOf(clipTimeMillis, nowMillis)

    // Keeps items from up to maxGroups distinct copy timestamps (multi-entity
    // extracts from one copy share the same Instant). Items with a null key
    // each count as their own group.
    fun <T> takeUpToDistinctGroups(
        items: List<T>,
        maxGroups: Int,
        groupKey: (T) -> Any?
    ): List<T> {
        val cap = maxGroups.coerceAtLeast(1)
        val out = ArrayList<T>(minOf(items.size, cap))
        val seen = HashSet<Any>()
        var groups = 0
        for (item in items) {
            val key = groupKey(item)
            if (key == null) {
                if (groups >= cap) break
                groups++
            } else if (key !in seen) {
                if (groups >= cap) break
                seen.add(key)
                groups++
            }
            out.add(item)
        }
        return out
    }

    // Rebuilds Gboard's clipboard list without its hardcoded 5-unpinned /
    // 100-total caps or clipboard_unpinned_item_threshold_time cutoff.
    fun <T> buildClipList(
        unpinned: List<T>,
        pinned: List<T>,
        promo: List<T>,
        clipSize: Int,
        includeHeaders: Boolean,
        recentHeader: T,
        pinnedHeader: T,
        promoHeader: T,
        timestampOf: (T) -> Any?
    ): List<T> {
        val keptUnpinned = takeUpToDistinctGroups(unpinned, clipSize, timestampOf)
        val keptPinned = pinned.take(maxOf(100, clipSize.coerceAtLeast(1)))
        val out = ArrayList<T>(keptUnpinned.size + keptPinned.size + promo.size + 3)
        if (includeHeaders) out.add(recentHeader)
        out.addAll(keptUnpinned)
        if (includeHeaders) out.add(pinnedHeader)
        out.addAll(keptPinned)
        if (includeHeaders) out.add(promoHeader)
        out.addAll(promo)
        return out
    }

    // Index range of unpinned items sitting before the pinned section header,
    // or null when the adapter list does not contain the pinned header yet.
    fun unpinnedRange(items: List<*>, recentHeader: Any, pinnedHeader: Any): IntRange? {
        val pinnedIdx = items.indexOf(pinnedHeader)
        if (pinnedIdx < 0) return null
        val recentIdx = items.indexOf(recentHeader)
        val start = if (recentIdx in 0 until pinnedIdx) recentIdx + 1 else 0
        return if (start < pinnedIdx) start until pinnedIdx else null
    }

    // Rewrites expiration deletes (timestamp < ?) to honour KeyFlux retention
    // while leaving manual deletes by _id or group_id untouched.
    fun rewriteDelete(
        selection: String?,
        selectionArgs: Array<String>?,
        clipTimeMillis: Long,
        nowMillis: Long
    ): Array<String>? {
        val timeMatch = selection?.let { TIMESTAMP_LT.find(it) } ?: return null
        if (selectionArgs == null) return null
        val slot = selection.substring(0, timeMatch.range.first).count { it == '?' }
        if (slot >= selectionArgs.size) return null
        val args = selectionArgs.copyOf()
        args[slot] = if (clipTimeMillis < 0L) "0" else maxOf(0L, nowMillis - clipTimeMillis).toString()
        return args
    }

    // Replaces the timestamp bound in selectionArgs and the limit in sortOrder.
    // Matching is by pattern, not literal text: Gboard changes its SQL between
    // versions.
    fun rewriteQuery(
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?,
        clipSize: Int,
        clipTimeMillis: Long,
        nowMillis: Long
    ): QueryRewrite {
        var args = selectionArgs
        var order = sortOrder

        val timeMatch = selection?.let { TIMESTAMP.find(it) }
        if (timeMatch != null && selectionArgs != null) {
            val slot = selection.substring(0, timeMatch.range.first).count { it == '?' }
            if (slot < selectionArgs.size) {
                args = selectionArgs.copyOf()
                args[slot] = if (clipTimeMillis < 0L) "0" else maxOf(0L, nowMillis - clipTimeMillis).toString()
            }
        }

        // The size is for recent copies, the only query bound by time. Pinned items
        // come through here too, and a lower limit would hide some of them.
        val recent = selection == null || timeMatch != null
        sortOrder?.let { LIMIT.find(it) }?.let {
            val asked = it.groupValues[1].toIntOrNull() ?: Int.MAX_VALUE
            if (recent || clipSize > asked) order = sortOrder.replaceRange(it.range, "limit $clipSize")
        }

        return QueryRewrite(selection, args, order)
    }

    // Pure metadata-only blocking rule used by hasPrimaryClip /
    // getPrimaryClipDescription to avoid Android 12+ paste toast spam.
    fun shouldBlockByMetadata(
        secureClipboard: Boolean,
        isCurrentFieldSecure: Boolean,
        isMarkedSensitive: Boolean,
        clipTimestamp: Long,
        blockedTimestamp: Long
    ): Boolean {
        if (!secureClipboard) return false
        if (isCurrentFieldSecure) return true
        if (isMarkedSensitive) return true
        return clipTimestamp > 0L && clipTimestamp == blockedTimestamp
    }
}
