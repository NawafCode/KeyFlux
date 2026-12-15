package com.keyflux

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.Locale

// The report, the supported-versions row and the update check are pure logic;
// this pins them without a device.
class ReportTests {

    private val noHooks = emptySet<String>()

    @Before
    fun pinLocale() {
        Locale.setDefault(Locale.ENGLISH)
    }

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
        ) { it }
        val tf = items.first { it.toggle == "keyflux_enable_tflite_engine" }
        assertEquals(FeatureStatus.State.PARTIAL, tf.state)
        assertTrue(tf.apresent())
        assertTrue(tf.note!!.contains("enable_emoji_predictor_tflite_engine"))
    }

    private fun FeatureStatus.Item.apresent() = present.isNotEmpty()

    @Test
    fun `the reach caveat resolves to a real string, not the raw key`() {
        val items = FeatureStatus.items(emptyMap(), noHooks, emptySet(), 176125038L) { it -> it }
        val secure = items.first { it.toggle == "keyflux_secure_clipboard" }
        // the caveat is looked up without the suffix the title lambda adds
        assertTrue(secure.caveat!!.startsWith("Clipboard protection") ||
            secure.caveat.contains("الكيبورد"))
    }

    @Test
    fun `secure clipboard and force incognito carry caveats, ordinary rows do not`() {
        val items = FeatureStatus.items(emptyMap(), noHooks, emptySet(), 176125038L) { it -> it }
        val secure = items.first { it.toggle == "keyflux_secure_clipboard" }
        assertNotNull(secure.caveat)
        val incognito = items.first { it.toggle == "keyflux_force_incognito" }
        assertNotNull(incognito.caveat)
        assertTrue(
            incognito.caveat!!.contains("voice typing") || incognito.caveat.contains("بالصوت")
        )
        val ai = items.first { it.toggle == "keyflux_enable_ai" }
        assertNull(ai.caveat)
    }

    @Test
    fun `report covers every toggle plus the retention numbers`() {
        val items = FeatureStatus.items(emptyMap(), noHooks, emptySet(), 176125038L) { it }
        val keys = items.map { it.toggle }.toSet()
        assertTrue(keys.containsAll(PreferenceSpecs.switchKeys))
        assertTrue(keys.containsAll(PreferenceSpecs.experimentalKeys))
        assertTrue(keys.containsAll(PreferenceSpecs.inputKeys))
    }

    @Test
    fun `every section of a toggle is also a preference section`() {
        for (key in PreferenceSpecs.switchKeys + PreferenceSpecs.experimentalKeys) {
            val section = FeatureStatus.sectionOf(key)
            assertTrue(section, section == "experimental" || section in SectionProfile.sections)
        }
    }

    @Test
    fun `supported versions lists the measured builds`() {
        val known = VersionCatalog.known.values.sortedByDescending { it.versionCode }
        assertEquals(2, known.size)
        assertEquals("18.8.4.1022711984", known[0].versionName)
        assertEquals("release", known[0].kind)
        assertEquals("18.8.3.1022711984", known[1].versionName)
        assertEquals("release", known[1].kind)
    }

    @Test
    fun `section ids are pinned for the measured builds`() {
        assertEquals(0x7f140a6d, SectionProfile.measuredIds(176125038L)["settings_header_language"])
        assertEquals(0x7f140a6d, SectionProfile.measuredIds(176125094L)["settings_header_language"])
        assertEquals(0x7f140a76, SectionProfile.measuredIds(176125094L)["settings_header_theme"])
    }

    @Test
    fun `status text has a body and a state name in every language`() {
        for ((lang, map) in Localization.translations) {
            Locale.setDefault(Locale.ENGLISH)
            for (key in listOf("status_body", "state_on", "state_off", "update_failed")) {
                assertNotNull("[$lang] $key", map[key])
            }
        }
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
        ) { it }
        val tf = items.first { it.toggle == "keyflux_enable_tflite_engine" }
        assertEquals(FeatureStatus.State.PARTIAL, tf.state)
        assertEquals(listOf("enable_nwp_tflite_engine"), tf.absent)
        assertEquals(listOf("enable_emoji_predictor_tflite_engine"), tf.present)
        assertTrue(tf.note!!.startsWith("missing: "))
    }

    @Test
    fun `AMOLED darkenKeepingAlpha preserves alpha channel`() {
        assertEquals(0xFF000000.toInt(), ThemeHooker.darkenKeepingAlpha(0xFF202124.toInt()))
        assertEquals(0x80000000.toInt(), ThemeHooker.darkenKeepingAlpha(0x80202124.toInt()))
        assertEquals(0x00000000, ThemeHooker.darkenKeepingAlpha(0x00202124))
    }
}
