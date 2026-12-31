package com.keyflux.hooks.gboard

import com.keyflux.PluginEntry
import com.keyflux.config.FlagCatalog
import com.keyflux.config.VersionCatalog
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.query.enums.StringMatchType
import org.luckypray.dexkit.wrap.DexMethod
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

// Flag override logic: find Gboard's config reader and answer with the value the
// user's settings ask for.
internal class FlagsOverrideManager(private val plugin: PluginEntry) {

    companion object {

        // A flag string lives in at least one class. Zero matches is the only
        // outcome that says "gone"; a scan error is never treated as zero.
        fun isMissing(classHits: Int): Boolean = classHits == 0

        // Ordered String fields cached per flag class (field "a" first, then
        // remaining instance String fields walking up the superclass chain).
        // Avoids per-call reflection on the ReadConfig hot path.
        private val stringFieldsCache = ConcurrentHashMap<Class<*>, Array<Field>>()

        private fun resolveStringFields(start: Class<*>): Array<Field> {
            val fields = ArrayList<Field>(2)
            var aField: Field? = null
            var clazz: Class<*>? = start
            while (clazz != null && clazz != Any::class.java) {
                for (field in clazz.declaredFields) {
                    if (Modifier.isStatic(field.modifiers) || field.type != String::class.java) continue
                    field.isAccessible = true
                    if (aField == null && field.name == "a") {
                        aField = field
                    } else {
                        fields.add(field)
                    }
                }
                clazz = clazz.superclass
            }
            if (aField != null) fields.add(0, aField)
            return fields.toTypedArray()
        }

        // Flag name inside an obfuscated flag object. "a" is tried first, then
        // any non-static String field in the class or its parents. A plain
        // String (static reader callers) is returned as is.
        fun extractFlagName(obj: Any): String? {
            if (obj is String) return obj.ifEmpty { null }
            val fields = stringFieldsCache.computeIfAbsent(obj.javaClass, ::resolveStringFields)
            for (field in fields) {
                val value = try {
                    field.get(obj) as? String
                } catch (_: Throwable) {
                    null
                }
                if (!value.isNullOrEmpty()) return value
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
            if (name.isEmpty()) return null

            // Fast O(1) reject for ~99% of Gboard flags that KeyFlux does not manage.
            val managed = name in FlagCatalog.allManagedFlags
            if (!managed && perApp == null) return null

            val profile = if (versionCode > 0) VersionCatalog.forVersion(versionCode) else null
            if (profile != null && !profile.present(name)) return null

            val listFlag = name.endsWith("_language_tags") ||
                name.endsWith("_locales") || name.endsWith("_countries")
            val on: Any = if (listFlag) "*" else true
            val off: Any = if (listFlag) "" else false

            // Route clipboard loading through the unified loader when hooked;
            // otherwise keep the legacy SQLite limit path.
            if (name in FlagCatalog.clipboardDefaultDisabledSet) {
                return if (clipboardListHooked) on else off
            }

            // privacy wins over every feature toggle and per-app profile
            if (prefs["keyflux_enable_privacy"] == true) {
                if (name in FlagCatalog.privacyTrueSet) return on
                if (name in FlagCatalog.privacyFalseSet) return off
            }

            perApp?.invoke(name)?.let { forced -> return if (forced) on else off }

            val toggleKey = FlagCatalog.flagToToggle[name]
            if (toggleKey != null && prefs[toggleKey] == true) return on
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
        findReadConfigByFlagClass(bridge)?.let {
            log("readconfig: flag-class fallback -> ${it.serialize()}")
            return it
        }
        log("readconfig method not found")
        return null
    }

    // Stable fallback: the flag reader is the no-arg Object method of the
    // class that owns the "Invalid flag: " message. The obfuscated class and
    // method names change every build; the message and method shape do not.
    private fun findReadConfigByFlagClass(bridge: DexKitBridge): DexMethod? {
        return try {
            val classes = bridge.findClass {
                matcher {
                    addUsingString("Invalid flag: ", StringMatchType.Equals)
                }
            }
            for (clazz in classes) {
                val methods = bridge.findMethod {
                    matcher {
                        declaredClass(clazz.name)
                        returnType("java.lang.Object")
                        paramCount(0)
                    }
                }
                val hit = methods.firstOrNull {
                    it.name != "toString" && !Modifier.isStatic(it.modifiers)
                }
                if (hit != null) return hit.toDexMethod()
            }
            null
        } catch (t: Throwable) {
            log("readconfig flag-class fallback failed: ${t.message}")
            null
        }
    }

    // Shape check on the resolved signature: the reader returns Object and, for
    // the "Invalid flag" family, takes 0 or 1 argument (the flag object or its
    // name). Extra arity means it is a caller, not the reader.
    private fun fits(probe: Probe, method: DexMethod): Boolean {
        if (method.name == "toString") return false
        val arityOk = probe.params == null || method.paramTypeNames.size == probe.params
        return method.returnTypeName == probe.returns && arityOk
    }

    // Returns the flag names missing from this dex. Uses a single batch scan
    // over the string pool and falls back to per-name probes on error so a scan
    // failure never disables a working toggle.
    // DexKit matches substrings by default, which lets a dropped flag pass on
    // the back of a longer name (enable_x inside enable_x_on_tablet).
    internal fun scanFlagExistence(bridge: DexKitBridge, names: Collection<String>): Set<String> {
        if (names.isEmpty()) return emptySet()
        val missing = HashSet<String>()
        val batchHits = try {
            val groupMap = names.associateWith { listOf(it) }
            bridge.batchFindClassUsingStrings {
                groups(groupMap, StringMatchType.Equals, false)
            }
        } catch (t: Throwable) {
            plugin.log("batch flag scan failed, falling back: ${t.message}")
            null
        }
        if (batchHits != null) {
            for (name in names) {
                if (isMissing(batchHits[name]?.size ?: 0)) missing.add(name)
            }
        } else {
            for (name in names) {
                try {
                    val classes = bridge.findClass { matcher { addUsingString(name, StringMatchType.Equals) } }
                    if (isMissing(classes.size)) missing.add(name)
                } catch (t: Throwable) {
                    plugin.log("existence probe failed for $name: ${t.message}")
                }
            }
        }
        log("flag scan: ${names.size - missing.size}/${names.size} present")
        return missing
    }

    internal fun getFlagName(obj: Any): String? =
        extractFlagName(obj).also { if (it == null) log("no flag name on ${obj.javaClass.name}") }

    internal fun evaluateFlagOverride(name: String): Any? {
        val pkg = plugin.currentPackage
        val pkgProfile = if (pkg != null) plugin.profiles[pkg] else null
        val perApp: ((String) -> Boolean?)? = if (pkgProfile != null) {
            { flag -> pkgProfile[flag] as? Boolean }
        } else {
            null
        }
        return evaluateFlagOverride(
            name,
            plugin.prefs.prefsMap,
            plugin.versionCode,
            perApp = perApp,
            clipboardListHooked = ClipboardHooker.listHooked
        )
    }

    // Records what this build lacks. Complements the catalog table: the dex
    // scan still catches names no profile knows about.
    internal fun refreshUnavailable(scanned: Set<String>) {
        plugin.unavailableFlags = VersionCatalog.missingFor(plugin.versionCode, scanned)
    }
}
