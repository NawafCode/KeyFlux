package com.keyflux

import com.keyflux.config.FeatureStatus
import com.keyflux.config.PreferenceSpecs
import com.keyflux.config.VersionCatalog
import com.keyflux.hooks.gboard.ThemeHooker
import com.keyflux.ui.Strings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// Pure logic tests for FeatureStatus, VersionCatalog, and ThemeHooker helpers.
class ReportTests {

    private val noHooks = emptySet<String>()

    private fun state(toggle: String, enabled: Boolean, failed: Set<String> = noHooks) =
        FeatureStatus.stateOf(toggle, enabled, failed, emptySet(), 176125038L)

    @Test
    fun `enabled toggle with every flag this build has is on`() {
        // tflite kept one flag the build dropped, everything else survives
        assertEquals(FeatureStatus.State.PARTIAL, state("keyflux_enable_tflite_engine", true))
        assertEquals(FeatureStatus.State.ON, state("keyflux_enable_ai", true))
        assertEquals(FeatureStatus.State.ON, state("keyflux_enable_grammar", true))
    }

    @Test
    fun `disabled toggle is off`() {
        assertEquals(FeatureStatus.State.OFF, state("keyflux_enable_ai", false))
    }

    @Test
    fun `failed flags hook marks every flag toggle as broken`() {
        assertEquals(FeatureStatus.State.NO_HOOK, state("keyflux_enable_ai", true, setOf("FlagsManager")))
    }

    @Test
    fun `failed clipboard hook marks the retention rows as broken`() {
        for (key in listOf("keyflux_clip_days", "keyflux_clip_size")) {
            assertEquals(key, FeatureStatus.State.NO_HOOK, state(key, true, setOf("ClipboardHooker")))
        }
        assertEquals(
            FeatureStatus.State.NO_HOOK,
            state("keyflux_secure_clipboard", true, setOf("ClipboardManager#getPrimaryClip"))
        )
    }

    @Test
    fun `a clipboard manager failure leaves flag rows alone`() {
        assertEquals(FeatureStatus.State.ON, state("keyflux_enable_ai", true, setOf("ClipboardManager#getPrimaryClip")))
    }

    @Test
    fun `missing flags are listed per feature`() {
        val items = FeatureStatus.items(
            prefs = mapOf("keyflux_enable_tflite_engine" to true),
            failedHooks = noHooks,
            unavailable = emptySet(),
            versionCode = 176125038L
        ) { key -> if (key == "status_missing_prefix") "missing: " else key }
        val tf = items.first { it.toggle == "keyflux_enable_tflite_engine" }
        assertEquals(FeatureStatus.State.PARTIAL, tf.state)
        assertTrue(tf.present.isNotEmpty())
        assertTrue(tf.note!!.contains("enable_emoji_predictor_tflite_engine"))
    }

    @Test
    fun `secure clipboard and force incognito carry caveats backed by valid Strings keys`() {
        val items = FeatureStatus.items(emptyMap(), noHooks, emptySet(), 176125038L) { it }
        val secure = items.first { it.toggle == "keyflux_secure_clipboard" }
        assertEquals("status_note_keyboard_only", secure.caveat)
        assertTrue(secure.caveat in Strings.keys)

        val incognito = items.first { it.toggle == "keyflux_force_incognito" }
        assertEquals("status_note_incognito_voice", incognito.caveat)
        assertTrue(incognito.caveat in Strings.keys)

        val ai = items.first { it.toggle == "keyflux_enable_ai" }
        assertNull(ai.caveat)
    }

    @Test
    fun `report covers every toggle plus the retention numbers with valid title keys`() {
        val items = FeatureStatus.items(emptyMap(), noHooks, emptySet(), 176125038L) { it }
        val keys = items.map { it.toggle }.toSet()
        assertTrue(keys.containsAll(PreferenceSpecs.switchKeys))
        assertTrue(keys.containsAll(PreferenceSpecs.experimentalKeys))
        assertTrue(keys.containsAll(PreferenceSpecs.inputKeys))
        for (item in items) {
            assertTrue("Title key '${item.title}' missing from Strings", item.title in Strings.keys)
        }
    }

    @Test
    fun `supported versions lists the measured builds`() {
        val known = VersionCatalog.known.values.sortedByDescending { it.versionCode }
        assertEquals(6, known.size)
        assertEquals("18.8.4.1022711984", known[0].versionName)
        assertEquals("lite_release", known[0].kind)
        assertEquals("18.8.4.1022711984", known[1].versionName)
        assertEquals("release", known[1].kind)
        assertEquals("18.8.3.1022711984", known[2].versionName)
        assertEquals("release", known[2].kind)
        assertEquals("18.6.10.1002251336", known[3].versionName)
        assertEquals("release", known[3].kind)
        assertEquals("18.6.9.1002251336", known[4].versionName)
        assertEquals("release", known[4].kind)
        assertEquals("18.6.8.1002251336", known[5].versionName)
        assertEquals("release", known[5].kind)
    }

    @Test
    fun `retention numbers and default-on date macro report ON when hooked`() {
        val items = FeatureStatus.items(emptyMap(), noHooks, emptySet(), 176125038L) { it }
        assertEquals(FeatureStatus.State.ON, items.first { it.toggle == "keyflux_clip_days" }.state)
        assertEquals(FeatureStatus.State.ON, items.first { it.toggle == "keyflux_clip_size" }.state)
        assertEquals(FeatureStatus.State.ON, items.first { it.toggle == "keyflux_enable_date_macro" }.state)

        val disabled = FeatureStatus.items(
            mapOf("keyflux_enable_date_macro" to false), noHooks, emptySet(), 176125038L
        ) { it }
        assertEquals(FeatureStatus.State.OFF, disabled.first { it.toggle == "keyflux_enable_date_macro" }.state)
    }

    @Test
    fun `clipboard rows are partial while a limit of Gboard still applies`() {
        fun rows(size: Int, vararg failed: String) =
            FeatureStatus.items(mapOf("keyflux_clip_size" to size), failed.toSet(), emptySet(), 176125098L) { it }
                .filter { it.toggle == "keyflux_clip_size" || it.toggle == "keyflux_clip_days" }
                .associate { it.toggle.removePrefix("keyflux_clip_") to (it.state to it.caveat) }

        val works = FeatureStatus.State.ON to null
        for (hook in listOf("ClipboardListLoader", "ClipboardAdapterTrim")) {
            val capped = rows(10, hook)
            assertEquals(hook, FeatureStatus.State.PARTIAL to "status_note_clip_size", capped["size"])
            assertEquals(hook, works, capped["days"])
            // Gboard shows five copies on its own, so a size up to five is honoured.
            assertEquals(hook, works, rows(5, hook)["size"])
        }
        val cleaned = rows(10, "ClipboardRetentionLimit")
        assertEquals(FeatureStatus.State.PARTIAL to "status_note_clip_days", cleaned["days"])
        assertEquals(works, cleaned["size"])
        assertTrue("status_note_clip_size" in Strings.keys && "status_note_clip_days" in Strings.keys)
    }

    @Test
    fun `privacy flags, airplane mode, and telemetry report broken hooks`() {
        assertEquals(FeatureStatus.State.NO_HOOK, state("keyflux_enable_privacy", true, setOf("FlagsManager")))
        assertEquals(
            FeatureStatus.State.NO_HOOK,
            state("keyflux_airplane_mode", true, setOf("AirplaneMode#URL.openConnection"))
        )
        assertEquals(FeatureStatus.State.NO_HOOK, state("keyflux_block_telemetry", true, setOf("TelemetryHooker")))
        assertEquals(
            "state_nohook",
            FeatureStatus.unavailableReasonKey("keyflux_enable_macros", setOf("InputConnection"), emptySet(), 176125038L)
        )
        assertEquals(
            "feature_unavailable_flags",
            FeatureStatus.unavailableReasonKey("keyflux_enable_privacy", setOf("FlagsManager"), emptySet(), 176125038L)
        )
    }

    @Test
    fun `AMOLED, airplane overloads, and Init failure report NO_HOOK`() {
        val themeTag = ThemeHooker.hookTags.first()
        assertEquals(FeatureStatus.State.NO_HOOK, state("keyflux_enable_amoled", true, setOf(themeTag)))
        assertEquals(
            "feature_unavailable_theme",
            FeatureStatus.unavailableReasonKey("keyflux_enable_amoled", setOf(themeTag), emptySet(), 176125038L)
        )
        assertEquals(
            FeatureStatus.State.NO_HOOK,
            state("keyflux_airplane_mode", true, setOf("AirplaneMode#URL.openConnection(Proxy)"))
        )
        assertEquals(
            FeatureStatus.State.NO_HOOK,
            state("keyflux_airplane_mode", true, setOf("AirplaneMode#Socket.connect(timeout)"))
        )
        assertEquals(FeatureStatus.State.NO_HOOK, state("keyflux_enable_ai", true, setOf("Init")))
    }

    @Test
    fun `unlisted build includes dex-scanned missing flags in status items`() {
        val items = FeatureStatus.items(
            prefs = mapOf("keyflux_enable_tflite_engine" to true),
            failedHooks = noHooks,
            unavailable = setOf("enable_nwp_tflite_engine"),
            versionCode = 999L
        ) { key -> if (key == "status_missing_prefix") "missing: " else key }
        val tf = items.first { it.toggle == "keyflux_enable_tflite_engine" }
        assertEquals(FeatureStatus.State.PARTIAL, tf.state)
        assertEquals(listOf("enable_nwp_tflite_engine"), tf.absent)
        assertEquals(listOf("enable_emoji_predictor_tflite_engine"), tf.present)
        assertNotNull(tf.note)
        assertTrue(tf.note!!.startsWith("missing: "))
    }

    @Test
    fun `AMOLED darkenKeepingAlpha preserves alpha channel`() {
        assertEquals(0xFF000000.toInt(), ThemeHooker.darkenKeepingAlpha(0xFF202124.toInt()))
        assertEquals(0x80000000.toInt(), ThemeHooker.darkenKeepingAlpha(0x80202124.toInt()))
        assertEquals(0x00000000, ThemeHooker.darkenKeepingAlpha(0x00202124))
    }

    @Test
    fun `force incognito reports NO_HOOK when onStartInput fails`() {
        assertEquals(
            FeatureStatus.State.NO_HOOK,
            state("keyflux_force_incognito", true, setOf("InputMethodService#onStartInput"))
        )
        assertEquals(
            "state_nohook",
            FeatureStatus.unavailableReasonKey(
                "keyflux_force_incognito",
                setOf("InputMethodService#onStartInput"),
                emptySet(),
                176125038L
            )
        )
    }
}
