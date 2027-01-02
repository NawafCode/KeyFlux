package com.keyflux.hooks.gboard

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import com.keyflux.BuildConfig
import com.keyflux.PluginEntry
import com.keyflux.config.FlagCatalog
import com.keyflux.config.VersionCatalog
import com.keyflux.util.CompatibilityManager
import com.keyflux.util.HookHealthTracker.DiscoverySource
import com.keyflux.util.Reflect
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.wrap.DexMethod

// Coordinates Gboard hook setup, bootstrap Context capture, schema-versioned
// discovery caching, and the single background DexKit pass.
internal class GboardHookCoordinator(private val plugin: PluginEntry) {

    companion object {
        const val SP_KEY_MODULE_VERSION = "SP_KEY_MODULE_VERSION"
        const val SP_KEY_CACHE_SCHEMA = "SP_KEY_CACHE_SCHEMA"
        const val CACHE_SCHEMA = 6
        const val SP_KEY_CLIP_PROVIDER = "SP_KEY_CLIP_PROVIDER"
        const val SP_KEY_CLIP_RETENTION = "SP_KEY_CLIP_RETENTION"
        const val SP_KEY_CLIP_TRIM = "SP_KEY_CLIP_TRIM"
        const val SP_KEY_TELEMETRY_METHODS = "SP_KEY_TELEMETRY_METHODS"
        const val SP_KEY_CRONET_CLASSES = "SP_KEY_CRONET_CLASSES"

        // Searches stored as empty when they find nothing, so that they do not
        // run again on every start.
        val SEARCH_KEYS = listOf(
            SP_KEY_CLIP_PROVIDER, SP_KEY_CLIP_RETENTION, SP_KEY_CLIP_TRIM,
            SP_KEY_TELEMETRY_METHODS, SP_KEY_CRONET_CLASSES
        )
    }

    fun installCoreHooks(classLoader: ClassLoader) {
        TextMacroHooker.initGboard(plugin, classLoader)
        if (plugin.failedHooks.contains("InputConnection")) {
            plugin.health.markFailed("InputConnection", DiscoverySource.API)
        } else {
            plugin.health.markInstalled("InputConnection", DiscoverySource.API, "InputMethodService#getCurrentInputConnection")
        }

        val steps = listOf<Pair<String, () -> Unit>>(
            "ClipboardHooker" to { ClipboardHooker.hook(plugin, classLoader) },
            "NetworkBlocker" to { NetworkBlocker.hook(plugin, classLoader) }
        )
        for ((name, step) in steps) {
            try {
                // tryHook swallows inner failures, so compare what the step added.
                val before = plugin.failedHooks.toSet()
                step()
                val failed = plugin.failedHooks - before
                if (failed.isEmpty()) {
                    plugin.health.markInstalled(name, DiscoverySource.API)
                    plugin.logAlways("$name ok")
                } else {
                    plugin.health.markFailed(name, DiscoverySource.API, failed.sorted().joinToString(", "))
                    plugin.logAlways("$name partial: ${failed.size} failed")
                }
            } catch (t: Throwable) {
                plugin.health.markFailed(name, DiscoverySource.API, t.message.orEmpty())
                plugin.logAlways("$name failed: ${t.message}")
                plugin.failedHooks.add(name)
            }
        }
    }

    // Two context sources: attachBaseContext is the main one, Application#attach
    // the backup. Both are unhooked as soon as initialization runs once.
    fun hookContext(classLoader: ClassLoader) {
        fun install(className: String, methodName: String, label: String) {
            try {
                val handle = plugin.hookMethod(label, className, classLoader, methodName, Context::class.java) { chain ->
                    val result = chain.proceed()
                    if (PluginEntry.isInitialized.get()) return@hookMethod result
                    try {
                        val context = (chain.thisObject as? Application)
                            ?: Reflect.currentApplication()
                            ?: chain.getArg(0) as? Context
                        if (context != null && PluginEntry.isInitialized.compareAndSet(false, true)) {
                            plugin.logAlways("context from $label")
                            plugin.unhookInitHooks()
                            initializeKeyFlux(context, classLoader)
                        }
                    } catch (t: Throwable) {
                        plugin.logAlways("$label hook: ${t.message}")
                    }
                    result
                }
                plugin.registerInitHook(handle)
            } catch (t: Throwable) {
                plugin.logAlways("$label hook failed: ${t.message}")
            }
        }

        install("android.content.ContextWrapper", "attachBaseContext", "ContextWrapper#attachBaseContext")
        install("android.app.Application", "attach", "Application#attach")
    }

    fun syncAmoledHooks() {
        val cl = plugin.targetClassLoader ?: return
        try {
            ThemeHooker.syncHooks(plugin, cl)
            plugin.failedHooks.remove("ThemeHooker")
        } catch (t: Throwable) {
            plugin.logAlways("ThemeHooker failed: ${t.message}")
            plugin.failedHooks.add("ThemeHooker")
        }
    }

    fun initializeKeyFlux(context: Context, classLoader: ClassLoader) {
        plugin.appContext = context.applicationContext ?: context
        val versionName = CompatibilityManager.getVersionName(context)
        val code = CompatibilityManager.getVersionCode(context)
        plugin.versionCode = code
        plugin.logAlways("Gboard $versionName ($code), profile ${VersionCatalog.profileName(code)}")

        try {
            // Gboard's own clipboard limits apply until each hook is in place;
            // tryHook clears its tag then.
            plugin.failedHooks.addAll(ClipboardListHooks.hookTags)
            plugin.prefs.loadPreferences(context)
            // Posted: inside attach() the context still has no outer Application,
            // and a receiver registered that early can never be unregistered.
            val app = plugin.appContext ?: context
            Handler(Looper.getMainLooper()).post {
                if (!plugin.shuttingDown) plugin.settingsBridge.register(app)
            }
            plugin.logAlways(
                "prefs: log=${plugin.prefs.logSwitch} secure=${plugin.prefs.secureClipboard} " +
                    "size=${plugin.prefs.clipboardTextSize}"
            )

            val sp = plugin.prefs.getSafeSharedPreferences(context, "keyflux_hook")
            val cachedVersion = sp.getLong("SP_KEY_VERSION", -1L)
            val cachedModule = sp.getInt(SP_KEY_MODULE_VERSION, -1)
            val cachedSchema = sp.getInt(SP_KEY_CACHE_SCHEMA, -1)
            // Gboard method/class discoveries only go stale when Gboard or the
            // cache schema changes; keeping them across KeyFlux hot reloads lets
            // onHotReloaded swap hooks atomically without waiting on DexKit.
            val gboardCacheValid = cachedVersion == code && cachedSchema == CACHE_SCHEMA
            val flagCacheValid = gboardCacheValid && cachedModule == BuildConfig.VERSION_CODE

            if (!gboardCacheValid) {
                sp.edit()
                    .remove("SP_KEY_METHOD_READ_CONFIG")
                    .remove(PluginEntry.SP_KEY_FLAG_MISSING)
                    .remove(SP_KEY_CLIP_PROVIDER)
                    .remove(SP_KEY_CLIP_RETENTION)
                    .remove(SP_KEY_CLIP_TRIM)
                    .remove(SP_KEY_TELEMETRY_METHODS)
                    .remove(SP_KEY_CRONET_CLASSES)
                    .apply()
                plugin.unavailableFlags = emptySet()
                plugin.logAlways("cache from another build dropped")
            } else if (!flagCacheValid) {
                val editor = sp.edit().remove(PluginEntry.SP_KEY_FLAG_MISSING)
                // A newer KeyFlux may find what the previous one could not.
                val cached = sp.all
                for (key in SEARCH_KEYS) {
                    val found = cached[key]
                    if (found == "" || (found as? Set<*>)?.isEmpty() == true) editor.remove(key)
                }
                editor.apply()
                plugin.unavailableFlags = emptySet()
                plugin.logAlways("flag scan and empty searches dropped after module update")
            }

            var readConfigHooked = false
            var hasTelemetryCache = false
            var hasFlagCache = false
            var hasCronetCache = false
            var hasClipRetentionCache = false
            var hasClipTrimCache = false

            if (flagCacheValid && sp.contains(PluginEntry.SP_KEY_FLAG_MISSING)) {
                val scanned = sp.getStringSet(PluginEntry.SP_KEY_FLAG_MISSING, null)?.toSet() ?: emptySet()
                plugin.flagsOverride.refreshUnavailable(scanned)
                hasFlagCache = true
            }

            if (gboardCacheValid) {
                // Hook clipboard retention and unified list loader BEFORE
                // ReadConfig so ClipboardHooker.listHooked is already true when
                // Gboard first reads enable_clipboard_query_refactoring.
                if (!ClipboardHooker.retentionHooked && sp.contains(SP_KEY_CLIP_PROVIDER)) {
                    ClipboardHooker.finishRetention(plugin, classLoader, sp.getString(SP_KEY_CLIP_PROVIDER, null))
                }

                if (sp.contains(SP_KEY_CLIP_RETENTION)) {
                    val cachedRet = sp.getString(SP_KEY_CLIP_RETENTION, null)
                    if (cachedRet.isNullOrEmpty()) {
                        plugin.health.markMissing("ClipboardRetentionLimit", DiscoverySource.CACHE, "empty cache")
                        hasClipRetentionCache = true
                    } else if (ClipboardListHooks.hookRetentionLimit(plugin, classLoader, cachedRet)) {
                        plugin.health.markInstalled("ClipboardRetentionLimit", DiscoverySource.CACHE, cachedRet)
                        hasClipRetentionCache = true
                    } else {
                        // Selective self-healing: drop only this stale entry so DexKit re-discovers it.
                        sp.edit().remove(SP_KEY_CLIP_RETENTION).apply()
                        plugin.health.markFailed("ClipboardRetentionLimit", DiscoverySource.CACHE, "stale cache")
                    }
                }

                if (sp.contains(SP_KEY_CLIP_TRIM)) {
                    val cachedTrim = sp.getString(SP_KEY_CLIP_TRIM, null)
                    if (!cachedTrim.isNullOrEmpty()) {
                        if (ClipboardListHooks.hookAdapterTrim(plugin, classLoader, cachedTrim)) {
                            plugin.health.markInstalled("ClipboardAdapterTrim", DiscoverySource.CACHE, cachedTrim)
                            hasClipTrimCache = true
                        } else {
                            sp.edit().remove(SP_KEY_CLIP_TRIM).apply()
                            plugin.health.markFailed("ClipboardAdapterTrim", DiscoverySource.CACHE, "stale cache")
                        }
                    } else {
                        plugin.health.markMissing("ClipboardAdapterTrim", DiscoverySource.CACHE, "empty cache")
                        hasClipTrimCache = true
                    }
                }

                val cachedMethod = sp.getString("SP_KEY_METHOD_READ_CONFIG", null)
                val dexMethod = cachedMethod?.let {
                    try {
                        DexMethod(it)
                    } catch (_: Exception) {
                        plugin.log("bad cached DexMethod: $it")
                        null
                    }
                }
                if (dexMethod != null) {
                    plugin.log("ReadConfig from cache: ${dexMethod.serialize()}")
                    readConfigHooked = FlagsManager.hook(plugin, classLoader, dexMethod)
                    if (readConfigHooked) {
                        plugin.health.markInstalled("ReadConfig", DiscoverySource.CACHE, dexMethod.serialize())
                    } else {
                        sp.edit().remove("SP_KEY_METHOD_READ_CONFIG").apply()
                        plugin.health.markFailed("ReadConfig", DiscoverySource.CACHE, "stale cache")
                    }
                }

                if (sp.contains(SP_KEY_TELEMETRY_METHODS)) {
                    val cachedTelemetry = sp.getStringSet(SP_KEY_TELEMETRY_METHODS, null)?.toSet() ?: emptySet()
                    if (cachedTelemetry.isEmpty()) {
                        plugin.failedHooks.add("TelemetryHooker")
                        plugin.health.markMissing("TelemetryHooker", DiscoverySource.CACHE, "empty cache")
                        hasTelemetryCache = true
                    } else {
                        hasTelemetryCache = TelemetryHooker.hookMethods(plugin, classLoader, cachedTelemetry)
                        if (hasTelemetryCache) {
                            plugin.health.markInstalled("TelemetryHooker", DiscoverySource.CACHE, cachedTelemetry.joinToString(","))
                        } else {
                            sp.edit().remove(SP_KEY_TELEMETRY_METHODS).apply()
                            plugin.health.markFailed("TelemetryHooker", DiscoverySource.CACHE, "stale cache")
                        }
                    }
                }

                if (sp.contains(SP_KEY_CRONET_CLASSES)) {
                    val cachedCronet = sp.getStringSet(SP_KEY_CRONET_CLASSES, null)?.toSet() ?: emptySet()
                    NetworkBlocker.hookFoundEngines(plugin, classLoader, cachedCronet, DiscoverySource.CACHE)
                    hasCronetCache = true
                }
            }

            // All Gboard method/class discovery is structural (DexKit markers,
            // preserved class names and log tags) and cached per build version;
            // no obfuscated names are pinned to a specific version.

            val needReadConfig = !readConfigHooked
            val needFlags = !hasFlagCache
            val needClip = !ClipboardHooker.retentionHooked
            val needClipRetention = !hasClipRetentionCache
            val needClipTrim = !hasClipTrimCache
            val needTelemetry = !hasTelemetryCache
            val needCronet = !hasCronetCache
            if (!needReadConfig && !needFlags && !needClip && !needClipRetention &&
                !needClipTrim && !needTelemetry && !needCronet
            ) return
            if (plugin.shuttingDown) return

            val dexReady = plugin.dexKitLoader.load(context)

            // Single DexKit pass for every uncached discovery so startup opens
            // at most one native bridge per build update.
            plugin.submitBackground {
                if (plugin.shuttingDown) return@submitBackground
                if (!dexReady) {
                    plugin.failedHooks.add("DexKitBridge")
                    if (needReadConfig) plugin.failedHooks.add("FlagsManager")
                    if (needClip) ClipboardHooker.finishRetention(plugin, classLoader, null)
                    if (needTelemetry) plugin.failedHooks.add("TelemetryHooker")
                    return@submitBackground
                }
                plugin.dexkitActive.incrementAndGet()
                var bridge: DexKitBridge? = null
                var readConfigPending = needReadConfig
                try {
                    bridge = try {
                        DexKitBridge.create(classLoader, true)
                    } catch (t: Throwable) {
                        plugin.logAlways("dexkit bridge failed: ${t.message}")
                        plugin.failedHooks.add("DexKitBridge")
                        if (needReadConfig) plugin.failedHooks.add("FlagsManager")
                        if (needClip) ClipboardHooker.finishRetention(plugin, classLoader, null)
                        if (needTelemetry) plugin.failedHooks.add("TelemetryHooker")
                        null
                    } ?: return@submitBackground

                    val editor = sp.edit()

                    if (needClip) {
                        val provider = ClipboardHooker.findProviderInDex(bridge) { plugin.log(it) }
                        editor.putString(SP_KEY_CLIP_PROVIDER, provider.orEmpty())
                        ClipboardHooker.finishRetention(plugin, classLoader, provider)
                    }

                    if (needClipRetention) {
                        val retentionMethod = ClipboardListHooks.findRetentionMethodInDex(bridge) { plugin.log(it) }
                        val ok = ClipboardListHooks.hookRetentionLimit(plugin, classLoader, retentionMethod)
                        // Cache only what hooks: a found but unusable method would
                        // look stale and trigger a full scan on every start.
                        editor.putString(SP_KEY_CLIP_RETENTION, if (ok) retentionMethod else "")
                        if (retentionMethod.isNullOrEmpty()) {
                            plugin.health.markMissing("ClipboardRetentionLimit", DiscoverySource.DEXKIT)
                        } else if (ok) {
                            plugin.health.markInstalled("ClipboardRetentionLimit", DiscoverySource.DEXKIT, retentionMethod)
                        } else {
                            plugin.health.markFailed("ClipboardRetentionLimit", DiscoverySource.DEXKIT, retentionMethod)
                        }
                    }

                    if (needClipTrim) {
                        val trimMethod = ClipboardListHooks.findAdapterTrimMethodInDex(bridge) { plugin.log(it) }
                        val ok = ClipboardListHooks.hookAdapterTrim(plugin, classLoader, trimMethod)
                        editor.putString(SP_KEY_CLIP_TRIM, if (ok) trimMethod else "")
                        if (trimMethod.isNullOrEmpty()) {
                            plugin.health.markMissing("ClipboardAdapterTrim", DiscoverySource.DEXKIT)
                        } else if (ok) {
                            plugin.health.markInstalled("ClipboardAdapterTrim", DiscoverySource.DEXKIT, trimMethod)
                        } else {
                            plugin.health.markFailed("ClipboardAdapterTrim", DiscoverySource.DEXKIT, trimMethod)
                        }
                    }

                    if (needReadConfig) {
                        val method = plugin.flagsOverride.findReadConfigMethod(bridge)
                        if (method == null || !FlagsManager.hook(plugin, classLoader, method)) {
                            plugin.failedHooks.add("FlagsManager")
                            plugin.health.markFailed("ReadConfig", DiscoverySource.DEXKIT, method?.serialize() ?: "not found")
                        } else {
                            val sig = method.serialize()
                            editor.putString("SP_KEY_METHOD_READ_CONFIG", sig)
                            plugin.health.markInstalled("ReadConfig", DiscoverySource.DEXKIT, sig)
                            readConfigPending = false
                        }
                    }

                    if (needFlags) {
                        val missing = plugin.flagsOverride.scanFlagExistence(bridge, FlagCatalog.allFlagNames())
                        plugin.flagsOverride.refreshUnavailable(missing)
                        editor.putStringSet(PluginEntry.SP_KEY_FLAG_MISSING, missing)
                    }

                    if (needTelemetry) {
                        val methods = TelemetryHooker.discover(bridge) { plugin.log(it) }
                        val ok = TelemetryHooker.hookMethods(plugin, classLoader, methods)
                        editor.putStringSet(SP_KEY_TELEMETRY_METHODS, if (ok) methods else emptySet())
                        if (methods.isEmpty()) {
                            plugin.health.markMissing("TelemetryHooker", DiscoverySource.DEXKIT)
                        } else if (ok) {
                            plugin.health.markInstalled("TelemetryHooker", DiscoverySource.DEXKIT, methods.joinToString(","))
                        } else {
                            plugin.health.markFailed("TelemetryHooker", DiscoverySource.DEXKIT, methods.joinToString(","))
                        }
                    }

                    if (needCronet) {
                        val cronet = NetworkBlocker.discoverCronet(bridge) { plugin.log(it) }
                        editor.putStringSet(SP_KEY_CRONET_CLASSES, cronet)
                        NetworkBlocker.hookFoundEngines(plugin, classLoader, cronet, DiscoverySource.DEXKIT)
                    }

                    // Write version stamps only after every stage finishes so a
                    // mid-pass failure never marks a partial cache as valid.
                    editor
                        .putLong("SP_KEY_VERSION", code)
                        .putInt(SP_KEY_MODULE_VERSION, BuildConfig.VERSION_CODE)
                        .putInt(SP_KEY_CACHE_SCHEMA, CACHE_SCHEMA)
                        .apply()
                } catch (t: Throwable) {
                    plugin.logAlways("dexkit stage failed: ${t.message}")
                    plugin.failedHooks.add("DexKitBridge")
                    if (readConfigPending) plugin.failedHooks.add("FlagsManager")
                } finally {
                    try {
                        bridge?.close()
                    } catch (t: Throwable) {
                        plugin.log("bridge close failed: ${t.message}")
                    }
                    plugin.dexkitActive.decrementAndGet()
                }
            }
        } catch (t: Throwable) {
            plugin.logAlways("initializeKeyFlux failed: ${t.message}")
            plugin.failedHooks.add("Init")
        }
    }
}
