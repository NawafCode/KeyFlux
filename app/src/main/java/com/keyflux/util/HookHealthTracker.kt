package com.keyflux.util

import android.os.Bundle
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

// Lock-free per-hook runtime health tracker owned by PluginEntry.
// Records where each hook came from, whether it actually fired, and whether
// it applied its intended effect — with zero reflection, I/O, or Context refs.
internal class HookHealthTracker {

    enum class DiscoverySource { API, CACHE, DEXKIT }

    enum class HookStage { PENDING, INSTALLED, VERIFIED, FAILED, MISSING }

    data class HookStat(
        val id: String,
        val source: DiscoverySource,
        val stage: HookStage,
        val hits: Long,
        val effects: Long,
        val lastHitMs: Long,
        val detail: String
    )

    private class Entry(val id: String) {
        val source = AtomicReference(DiscoverySource.API)
        val stage = AtomicReference(HookStage.PENDING)
        val hits = AtomicLong(0L)
        val effects = AtomicLong(0L)
        val lastHitMs = AtomicLong(0L)
        val detail = AtomicReference("")

        fun toStat(): HookStat = HookStat(
            id = id,
            source = source.get(),
            stage = stage.get(),
            hits = hits.get(),
            effects = effects.get(),
            lastHitMs = lastHitMs.get(),
            detail = detail.get()
        )
    }

    private val entries = ConcurrentHashMap<String, Entry>()

    private fun entry(id: String): Entry = entries.computeIfAbsent(id) { Entry(it) }

    fun markInstalled(id: String, source: DiscoverySource, detail: String = "") {
        val e = entry(id)
        e.source.set(source)
        if (e.stage.get() != HookStage.VERIFIED) {
            e.stage.set(HookStage.INSTALLED)
        }
        if (detail.isNotEmpty()) e.detail.set(detail)
    }

    fun markFailed(id: String, source: DiscoverySource = DiscoverySource.DEXKIT, reason: String = "") {
        val e = entry(id)
        e.source.set(source)
        e.stage.set(HookStage.FAILED)
        if (reason.isNotEmpty()) e.detail.set(reason)
    }

    fun markMissing(id: String, source: DiscoverySource = DiscoverySource.DEXKIT, reason: String = "") {
        val e = entry(id)
        e.source.set(source)
        e.stage.set(HookStage.MISSING)
        if (reason.isNotEmpty()) e.detail.set(reason)
    }

    fun recordHit(id: String, nowMs: Long = System.currentTimeMillis()) {
        val e = entry(id)
        e.hits.incrementAndGet()
        e.lastHitMs.set(nowMs)
        val current = e.stage.get()
        if (current == HookStage.PENDING || current == HookStage.INSTALLED) {
            e.stage.set(HookStage.VERIFIED)
        }
    }

    fun recordEffect(id: String, nowMs: Long = System.currentTimeMillis()) {
        val e = entry(id)
        e.effects.incrementAndGet()
        e.lastHitMs.set(nowMs)
        // A partly failed step stays FAILED even if its surviving hooks work.
        if (e.stage.get() != HookStage.FAILED) e.stage.set(HookStage.VERIFIED)
    }

    fun snapshot(): List<HookStat> =
        entries.values.map { it.toStat() }.sortedBy { it.id }

    fun snapshotMap(): Map<String, Map<String, Any>> {
        val out = LinkedHashMap<String, Map<String, Any>>(entries.size)
        for (stat in snapshot()) {
            out[stat.id] = linkedMapOf(
                "source" to stat.source.name,
                "stage" to stat.stage.name,
                "hits" to stat.hits,
                "effects" to stat.effects,
                "last_hit_ms" to stat.lastHitMs,
                "detail" to stat.detail
            )
        }
        return out
    }

    fun snapshotBundle(): Bundle {
        val bundle = Bundle()
        for (stat in snapshot()) {
            bundle.putBundle(
                stat.id,
                Bundle().apply {
                    putString("source", stat.source.name)
                    putString("stage", stat.stage.name)
                    putLong("hits", stat.hits)
                    putLong("effects", stat.effects)
                    putLong("last_hit_ms", stat.lastHitMs)
                    putString("detail", stat.detail)
                }
            )
        }
        return bundle
    }

    fun summaryCounts(): Pair<Int, Int> {
        var verified = 0
        var total = 0
        for (e in entries.values) {
            val s = e.stage.get()
            if (s != HookStage.PENDING) total++
            if (s == HookStage.VERIFIED) verified++
        }
        return verified to total
    }

    companion object {
        fun parseBundle(bundle: Bundle?): List<HookStat> {
            if (bundle == null) return emptyList()
            val out = ArrayList<HookStat>(bundle.size())
            for (id in bundle.keySet().sorted()) {
                val b = bundle.getBundle(id) ?: continue
                val source = runCatching {
                    DiscoverySource.valueOf(b.getString("source") ?: DiscoverySource.API.name)
                }.getOrDefault(DiscoverySource.API)
                val stage = runCatching {
                    HookStage.valueOf(b.getString("stage") ?: HookStage.PENDING.name)
                }.getOrDefault(HookStage.PENDING)
                out.add(
                    HookStat(
                        id = id,
                        source = source,
                        stage = stage,
                        hits = b.getLong("hits", 0L),
                        effects = b.getLong("effects", 0L),
                        lastHitMs = b.getLong("last_hit_ms", 0L),
                        detail = b.getString("detail").orEmpty()
                    )
                )
            }
            return out
        }
    }
}
