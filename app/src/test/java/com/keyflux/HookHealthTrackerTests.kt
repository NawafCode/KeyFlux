package com.keyflux

import com.keyflux.config.FeatureStatus
import com.keyflux.util.HookHealthTracker
import com.keyflux.util.HookHealthTracker.DiscoverySource
import com.keyflux.util.HookHealthTracker.HookStage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HookHealthTrackerTests {

    @Test
    fun `hook lifecycle progresses from installed to verified`() {
        val tracker = HookHealthTracker()
        tracker.markInstalled("ReadConfig", DiscoverySource.DEXKIT, "structural discovery")

        var stat = tracker.snapshot().single { it.id == "ReadConfig" }
        assertEquals(DiscoverySource.DEXKIT, stat.source)
        assertEquals(HookStage.INSTALLED, stat.stage)
        assertEquals(0L, stat.hits)
        assertEquals(0L, stat.effects)

        tracker.recordHit("ReadConfig", nowMs = 1000L)
        tracker.recordEffect("ReadConfig", nowMs = 1005L)

        stat = tracker.snapshot().single { it.id == "ReadConfig" }
        assertEquals(HookStage.VERIFIED, stat.stage)
        assertEquals(1L, stat.hits)
        assertEquals(1L, stat.effects)
        assertEquals(1005L, stat.lastHitMs)
    }

    @Test
    fun `summaryCounts tracks verified over total non-pending hooks`() {
        val tracker = HookHealthTracker()
        tracker.markInstalled("ReadConfig", DiscoverySource.CACHE)
        tracker.markInstalled("TelemetryHooker", DiscoverySource.DEXKIT)
        tracker.markFailed("Cronet", DiscoverySource.DEXKIT, "missing")
        tracker.recordHit("ReadConfig", nowMs = 50L)

        val (verified, total) = tracker.summaryCounts()
        assertEquals(1, verified)
        assertEquals(3, total)
    }

    @Test
    fun `an effect does not hide a partly failed step`() {
        val tracker = HookHealthTracker()
        tracker.markFailed("NetworkBlocker", DiscoverySource.API, "AirplaneMode#Socket.connect")
        tracker.recordHit("NetworkBlocker", nowMs = 1L)
        tracker.recordEffect("NetworkBlocker", nowMs = 2L)

        val stat = tracker.snapshot().single()
        assertEquals(HookStage.FAILED, stat.stage)
        assertEquals(1L, stat.effects)
    }

    @Test
    fun `dexkit failure alone keeps flag toggles usable`() {
        val toggle = "keyflux_enable_floating"
        assertEquals(
            FeatureStatus.State.ON,
            FeatureStatus.stateOf(toggle, true, setOf("DexKitBridge"), emptySet(), -1L)
        )
        assertEquals(
            FeatureStatus.State.NO_HOOK,
            FeatureStatus.stateOf(toggle, true, setOf("DexKitBridge", "FlagsManager"), emptySet(), -1L)
        )
    }

    @Test
    fun `snapshotMap exposes only primitive-safe values`() {
        val tracker = HookHealthTracker()
        tracker.markMissing("ClipboardAdapterTrim", DiscoverySource.DEXKIT, "not found")

        val map = tracker.snapshotMap()["ClipboardAdapterTrim"]!!
        assertEquals("DEXKIT", map["source"])
        assertEquals("MISSING", map["stage"])
        assertEquals(0L, map["hits"])
        assertEquals(0L, map["effects"])
        assertEquals("not found", map["detail"])
        assertTrue(map.values.all { it is String || it is Long })
    }
}
