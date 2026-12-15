package com.keyflux

import de.robv.android.xposed.XposedHelpers
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.wrap.DexMethod

// Flag override logic: find Gboard's config reader and answer with the value the
// user's settings ask for.
internal class FlagsOverrideManager(private val plugin: PluginEntry) {

    companion object {

        // A flag string lives in at least one class. Zero matches is the only
        // outcome that says "gone"; a scan error is never treated as zero.
        fun isMissing(classHits: Int): Boolean = classHits == 0

        // Flag name inside an obfuscated flag object. "a" is the usual field,
        // then any string field in the class or its parents. A plain string
        // (static reader callers) is returned as is.
        fun extractFlagName(obj: Any): String? {
            if (obj is String) return obj.ifEmpty { null }

            val direct = try {
                XposedHelpers.getObjectField(obj, "a")
            } catch (t: Throwable) {
                null
            }
            if (direct is String && direct.isNotEmpty()) return direct

            var clazz: Class<*>? = obj.javaClass
            while (clazz != null && clazz != Any::class.java) {
                for (field in clazz.declaredFields) {
                    if (field.type != String::class.java) continue
                    field.isAccessible = true
                    (field.get(obj) as? String)?.let { if (it.isNotEmpty()) return it }
                }
                clazz = clazz.superclass
            }
            return null
        }

        // Value to force, or null when KeyFlux has no say in this flag. Language
        // tag flags take a string ("*" or empty) instead of a boolean.
        // versionCode lets a known build skip flags it no longer ships. A per-app
        // profile, when it answers, wins over every global toggle.
        fun evaluateFlagOverride(
            name: String,
            prefs: Map<String, Any>,
            versionCode: Long = -1L,
            perApp: ((String) -> Boolean?)? = null,
            clipboardListHooked: Boolean = false
        ): Any? {
            val profile = if (versionCode > 0) VersionCatalog.forVersion(versionCode) else null
            if (profile != null && !profile.present(name)) return null

            val listFlag = name.endsWith("_language_tags") ||
                name.endsWith("_locales") || name.endsWith("_countries")
            val on: Any = if (listFlag) "*" else true
            val off: Any = if (listFlag) "" else false

            // Route clipboard loading through the unified loader when hooked;
            // otherwise keep the legacy SQLite limit path.
            if (name in FlagCatalog.clipboardDefaultDisabledFlags) {
                return if (clipboardListHooked) on else off
            }

            // privacy wins over every feature toggle and per-app profile
            if (prefs["keyflux_enable_privacy"] == true) {
                if (name in FlagCatalog.privacyTrueFlags) return on
                if (name in FlagCatalog.privacyFalseFlags) return off
            }

            perApp?.invoke(name)?.let { forced -> return if (forced) on else off }

            for ((key, flags) in FlagCatalog.featureFlags) {
                if (prefs[key] == true && name in flags) return on
            }
            return null
        }
    }

    private fun log(msg: String) = plugin.log(msg)

    // Candidates for ReadConfig, most specific first. Newer Gboard builds use a
    // 0-arg instance reader on the flag object itself (Lomn;->g()Object), while
    // older ones take the flag/name as a single argument.
    private val probes = listOf(
        Probe("Invalid flag: ", "java.lang.Object", 0),
        Probe("Invalid flag: ", "java.lang.Object", 1),
        Probe("Invalid flag:", "java.lang.Object", 0),
        Probe("Invalid flag:", "java.lang.Object", 1),
        Probe("HermeticFileOverrides", "java.lang.Object", 0),
        Probe("PhenotypeFlag", "java.lang.Object", 0)
    )

    private data class Probe(val text: String, val returns: String, val params: Int?)

    // Look for the method that logs "Invalid flag: " or reads phenotype. The
    // reader takes the flag (or its name) and returns Object; probes are
    // ordered and the first candidate that matches the shape wins, so a logger
    // with the same string but void return is skipped.
    internal fun findReadConfigMethod(bridge: DexKitBridge): DexMethod? {
        for (probe in probes) {
            val candidates = try {
                bridge.findMethod {
                    matcher {
                        usingStrings(probe.text)
                        returnType(probe.returns)
                        if (probe.params != null) paramCount(probe.params)
                    }
                }
            } catch (t: Throwable) {
                log("readconfig probe '${probe.text}' failed: ${t.message}")
                continue
            }
            val hit = candidates.mapNotNull { method ->
                try {
                    method.toDexMethod()
                } catch (t: Throwable) {
                    log("readconfig candidate skipped: ${t.message}")
                    null
                }
            }.firstOrNull { fits(probe, it) }
            if (hit != null) {
                log("readconfig: '${probe.text}' -> ${hit.serialize()}")
                return hit
            }
        }
        log("readconfig method not found")
        return null
    }

    // Shape check on the resolved signature: the reader returns Object and, for
    // the "Invalid flag" family, takes exactly one argument (the flag object or
    // its name). Extra arity means it is a caller, not the reader.
    private fun fits(probe: Probe, method: DexMethod): Boolean {
        val arityOk = probe.params == null || method.paramTypeNames.size == probe.params
        return method.returnTypeName == probe.returns && arityOk
    }

    // Returns the flag names missing from this dex. A failing probe counts as
    // present, not missing: a scan error must not disable a working toggle.
    internal fun scanFlagExistence(bridge: DexKitBridge, names: Collection<String>): Set<String> {
        val missing = HashSet<String>()
        for (name in names) {
            try {
                val classes = bridge.findClass { matcher { addUsingString(name) } }
                if (isMissing(classes.size)) missing.add(name)
            } catch (t: Throwable) {
                plugin.log("existence probe failed for $name: ${t.message}")
            }
        }
        log("flag scan: ${names.size - missing.size}/${names.size} present")
        return missing
    }

    internal fun getFlagName(obj: Any): String? =
        extractFlagName(obj).also { if (it == null) log("no flag name on ${obj.javaClass.name}") }

    internal fun evaluateFlagOverride(name: String): Any? =
        evaluateFlagOverride(
            name,
            plugin.prefs.prefsMap,
            plugin.versionCode,
            perApp = { flag -> PerAppProfiles.overrideFor(plugin.profiles, plugin.currentPackage, flag) },
            clipboardListHooked = ClipboardHooker.listHooked
        )

    // Records what this build lacks. Complements the catalog table: the dex
    // scan still catches names no profile knows about.
    internal fun refreshUnavailable(scanned: Set<String>) {
        plugin.unavailableFlags = VersionCatalog.missingFor(plugin.versionCode, scanned)
    }
}
