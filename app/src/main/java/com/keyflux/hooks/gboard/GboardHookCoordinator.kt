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
import com.keyflux.util.Reflect
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.wrap.DexMethod

// Coordinates Gboard hook setup, bootstrap Context capture, schema-versioned
// discovery caching, and the single background DexKit pass.
internal class GboardHookCoordinator(private val plugin: PluginEntry) {

    private companion object {
        const val SP_KEY_MODULE_VERSION = "SP_KEY_MODULE_VERSION"
        const val SP_KEY_CACHE_SCHEMA = "SP_KEY_CACHE_SCHEMA"
        const val CACHE_SCHEMA = 5
        const val SP_KEY_CLIP_PROVIDER = "SP_KEY_CLIP_PROVIDER"
        const val SP_KEY_CLIP_RETENTION = "SP_KEY_CLIP_RETENTION"
        const val SP_KEY_CLIP_TRIM = "SP_KEY_CLIP_TRIM"
        const val SP_KEY_TELEMETRY_METHODS = "SP_KEY_TELEMETRY_METHODS"
        const val SP_KEY_CRONET_CLASSES = "SP_KEY_CRONET_CLASSES"
    }

    fun installCoreHooks(classLoader: ClassLoader) {
        TextMacroHooker.initGboard(plugin, classLoader)

        val steps = listOf<Pair<String, () -> Unit>>(
            "ClipboardHooker" to { ClipboardHooker.hook(plugin, classLoader) },
            "NetworkBlocker" to { NetworkBlocker.hook(plugin, classLoader) }
        )
        for ((name, step) in steps) {
            try {
                step()
                plugin.logAlways("$name ok")
            } catch (t: Throwable) {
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
                sp.edit().remove(PluginEntry.SP_KEY_FLAG_MISSING).apply()
                plugin.unavailableFlags = emptySet()
                plugin.logAlways("flag scan cache dropped after module update")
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
                    ClipboardListHooks.hookRetentionLimit(plugin, classLoader, sp.getString(SP_KEY_CLIP_RETENTION, null))
                    hasClipRetentionCache = true
                }

                if (sp.contains(SP_KEY_CLIP_TRIM)) {
                    ClipboardListHooks.hookAdapterTrim(plugin, classLoader, sp.getString(SP_KEY_CLIP_TRIM, null))
                    hasClipTrimCache = true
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
                }

                if (sp.contains(SP_KEY_TELEMETRY_METHODS)) {
                    val cachedTelemetry = sp.getStringSet(SP_KEY_TELEMETRY_METHODS, null)?.toSet() ?: emptySet()
                    if (cachedTelemetry.isEmpty()) {
                        plugin.failedHooks.add("TelemetryHooker")
                        hasTelemetryCache = true
                    } else {
                        hasTelemetryCache = TelemetryHooker.hookMethods(plugin, classLoader, cachedTelemetry)
                    }
                }

                if (sp.contains(SP_KEY_CRONET_CLASSES)) {
                    val cachedCronet = sp.getStringSet(SP_KEY_CRONET_CLASSES, null)?.toSet() ?: emptySet()
                    if (cachedCronet.isNotEmpty()) NetworkBlocker.hookCronet(plugin, classLoader, cachedCronet)
                    hasCronetCache = true
                }
            }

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
                    if (needClip) ClipboardHooker.finishRetention(plugin, classLoader, null)
                    if (needTelemetry) plugin.failedHooks.add("TelemetryHooker")
                    return@submitBackground
                }
                plugin.dexkitActive.incrementAndGet()
                var bridge: DexKitBridge? = null
                try {
                    bridge = try {
                        DexKitBridge.create(classLoader, true)
                    } catch (t: Throwable) {
                        plugin.logAlways("dexkit bridge failed: ${t.message}")
                        plugin.failedHooks.add("DexKitBridge")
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
                        editor.putString(SP_KEY_CLIP_RETENTION, retentionMethod.orEmpty())
                        ClipboardListHooks.hookRetentionLimit(plugin, classLoader, retentionMethod)
                    }

                    if (needClipTrim) {
                        val trimMethod = ClipboardListHooks.findAdapterTrimMethodInDex(bridge) { plugin.log(it) }
                        editor.putString(SP_KEY_CLIP_TRIM, trimMethod.orEmpty())
                        ClipboardListHooks.hookAdapterTrim(plugin, classLoader, trimMethod)
                    }

                    if (needReadConfig) {
                        val method = plugin.flagsOverride.findReadConfigMethod(bridge)
                        if (method == null || !FlagsManager.hook(plugin, classLoader, method)) {
                            plugin.failedHooks.add("FlagsManager")
                        } else {
                            editor.putString("SP_KEY_METHOD_READ_CONFIG", method.serialize())
                        }
                    }

                    if (needFlags) {
                        val missing = plugin.flagsOverride.scanFlagExistence(bridge, FlagCatalog.allFlagNames())
                        plugin.flagsOverride.refreshUnavailable(missing)
                        editor.putStringSet(PluginEntry.SP_KEY_FLAG_MISSING, missing)
                    }

                    if (needTelemetry) {
                        val methods = TelemetryHooker.discover(bridge) { plugin.log(it) }
                        editor.putStringSet(SP_KEY_TELEMETRY_METHODS, methods)
                        TelemetryHooker.hookMethods(plugin, classLoader, methods)
                    }

                    if (needCronet) {
                        val cronet = NetworkBlocker.discoverCronet(bridge) { plugin.log(it) }
                        editor.putStringSet(SP_KEY_CRONET_CLASSES, cronet)
                        if (cronet.isNotEmpty()) NetworkBlocker.hookCronet(plugin, classLoader, cronet)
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
