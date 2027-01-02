package com.keyflux.config

// Builds KeyFlux has been measured against. Flags are not one list frozen in
// time: Gboard drops and renames them, and a toggle whose flags are all gone
// does nothing. The catalog keeps the full set, this table says what a build
// still has, and the UI disables the rest.
//
// Only builds that were actually scanned belong here. An unknown version has no
// profile and relies on the dex scan alone.
internal object VersionCatalog {

    // 18.6.8.1002251336 (176072046), 18.6.9.1002251336 (176072102) and
    // 18.6.10.1002251336 (176072158).
    private val absentIn186: Set<String> = setOf(
        "writing_tools_v2_enable_smart_reply_panel"
    )

    // 18.8.3.1022711984 (176125038) and 18.8.4.1022711984 (176125094). From a
    // byte scan of classes*.dex (see .opencode/plan/flag-audit-18.8.3.txt).
    // Every other flag dropped in 18.8.x was removed from the catalog; this
    // one survives there because 18.6.x still ships it.
    private val absentIn188: Set<String> = setOf(
        "enable_emoji_predictor_tflite_engine"
    )

    // 18.8.4.1022711984 lite_release (176125098).
    private val absentIn188Lite: Set<String> = absentIn188 + setOf(
        "enable_auto_correction_stats",
        "enable_conversation_id_in_training_cache",
        "enable_custom_sticker_tab",
        "enable_highlight_voice_reconversion_composing_text",
        "enable_report_from_training_cache",
        "enable_spatial_stats",
        "enable_spell_checker_stats",
        "enable_training_cache_metrics_processors",
        "enable_typo_stats"
    )

    data class Profile(
        val versionCode: Long,
        val versionName: String,
        val kind: String,
        val absent: Set<String>
    ) {
        fun present(flag: String): Boolean = flag !in absent
    }

    // Every build that was scanned. Flags come from this table; method/class
    // discovery is always structural in DexKit and never pinned to obfuscated
    // names, so a new build only needs its scanned absent-flag profile added.
    val known: Map<Long, Profile> = listOf(
        Profile(176072046L, "18.6.8.1002251336", "release", absentIn186),
        Profile(176072102L, "18.6.9.1002251336", "release", absentIn186),
        Profile(176072158L, "18.6.10.1002251336", "release", absentIn186),
        Profile(176125038L, "18.8.3.1022711984", "release", absentIn188),
        Profile(176125094L, "18.8.4.1022711984", "release", absentIn188),
        Profile(176125098L, "18.8.4.1022711984", "lite_release", absentIn188Lite)
    ).associateBy { it.versionCode }

    // Above the newest known build the table stops being evidence: a later
    // Gboard may have dropped flags this one still has, and a wrong "present"
    // overrides a flag that does not exist. Unknown builds get no table at all
    // and fall back to the dex scan, which is what actually knows.
    private val newest: Profile? = known.values.maxByOrNull { it.versionCode }

    fun forVersion(versionCode: Long): Profile? = known[versionCode]

    // True when the table knows more than the scan: the gap to a newer build is
    // where the scan cannot be trusted to see dropped flags.
    fun isExact(versionCode: Long): Boolean = known.containsKey(versionCode)

    fun profileName(versionCode: Long): String =
        known[versionCode]?.versionName ?: "unlisted"

    private fun flagsOf(toggle: String): List<String> = FlagCatalog.featureFlags[toggle].orEmpty()

    // Flags of a toggle that this build no longer has. Unknown builds only know
    // what the scan said, so they report nothing here.
    fun absentFlags(toggle: String, versionCode: Long): List<String> {
        val profile = forVersion(versionCode) ?: return emptyList()
        return flagsOf(toggle).filterNot(profile::present)
    }

    // A toggle is offered when at least one of its flags still exists. All of
    // them gone means the feature itself is gone in this build.
    fun toggleAvailable(toggle: String, versionCode: Long): Boolean {
        val flags = flagsOf(toggle)
        val profile = forVersion(versionCode) ?: return true
        return flags.isEmpty() || flags.any(profile::present)
    }

    // What to hand the UI as "missing". The scan always wins for names it
    // marked; the profile only adds its own absent set on a known build.
    fun missingFor(versionCode: Long, scanned: Set<String>): Set<String> {
        val profile = forVersion(versionCode) ?: return scanned
        return scanned + FlagCatalog.allFlagNames().filterNot(profile::present)
    }

    // Newest known build; used by the supported-versions row for the summary.
    fun newestKnown(): Profile? = newest
}
