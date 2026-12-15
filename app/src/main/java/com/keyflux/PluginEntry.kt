package com.keyflux

import android.app.AndroidAppHelper
import android.content.Context
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.XposedHelpers.ClassNotFoundError
import de.robv.android.xposed.callbacks.XC_LoadPackage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.wrap.DexMethod
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

// Entry point: grab a Gboard context and start everything else.
//
// The order matters. Nothing is hooked before a context exists, because the
// preferences are read from it. Every hooker failure is recorded in failedHooks
// and disables just its own feature instead of taking the process down.
class PluginEntry : IXposedHookLoadPackage {

    companion object {
        const val TAG = "xposed-KeyFlux-hook-"
        const val PACKAGE_NAME = "com.google.android.inputmethod.latin"

        val isInitialized = AtomicBoolean(false)

        // keys that only exist on the main screen (5.9.50 uses the header line)
        val MAIN_SETTINGS_MARKERS = SectionProfile.MAIN_MARKERS

        val INJECTED_SWITCH_KEYS = PreferenceSpecs.switchKeys
        val INJECTED_INPUT_KEYS = PreferenceSpecs.inputKeys
        val INJECTED_EXPERIMENTAL_KEYS = PreferenceSpecs.experimentalKeys
        val BOTTOM_KEYS = PreferenceSpecs.bottomKeys

        const val SP_KEY_FLAG_MISSING = "SP_KEY_FLAG_MISSING"
        private const val SP_KEY_MODULE_VERSION = "SP_KEY_MODULE_VERSION"
        private const val SP_KEY_CACHE_SCHEMA = "SP_KEY_CACHE_SCHEMA"
        private const val CACHE_SCHEMA = 4
        private const val SP_KEY_CLIP_PROVIDER = "SP_KEY_CLIP_PROVIDER"
        private const val SP_KEY_CLIP_RETENTION = "SP_KEY_CLIP_RETENTION"
        private const val SP_KEY_CLIP_TRIM = "SP_KEY_CLIP_TRIM"
        private const val SP_KEY_TELEMETRY_METHODS = "SP_KEY_TELEMETRY_METHODS"
        private const val SP_KEY_CRONET_CLASSES = "SP_KEY_CRONET_CLASSES"

        val SECTION_ANCHORS: Map<String, List<String>> = SectionProfile.sections.associateWith { section ->
            SectionProfile.names(section)
        }

        // Markers only. The old class-name list matched
        // com.google.android.inputmethod.latin.SettingsActivity, which Gboard
        // does not ship (the real one is ...inputmethod.latin.preference), so it
        // could not tell the main screen apart from a sub-screen.
        fun shouldInjectSettings(
            hasMainSettingsMarker: Boolean,
            alreadyInjected: Boolean
        ): Boolean {
            if (alreadyInjected) return false
            return hasMainSettingsMarker
        }
    }

    init {
        loadDexkit(null)
    }

    @Volatile
    private var dexkitReady = false

    // System.loadLibrary only sees extracted libs; some loaders hand the module
    // back from inside the apk, so fall back to pulling the .so out of the zip.
    // Everything here is local on purpose: init runs before the companion
    // fields exist.
    @android.annotation.SuppressLint("UnsafeDynamicallyLoadedCode")
    private fun loadDexkit(context: Context?): Boolean {
        if (dexkitReady) return true
        try {
            System.loadLibrary("dexkit")
            dexkitReady = true
            return true
        } catch (t: Throwable) {
            // try the apk entry below
        }

        val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull {
            it.startsWith("arm") || it.startsWith("x86")
        } ?: return false
        if (context == null) return false

        val entry = "lib/$abi/libdexkit.so"
        val stream = openModuleEntry(entry) ?: run {
            logAlways("no $entry in the module apk")
            return false
        }
        return try {
            val out = java.io.File(context.codeCacheDir, "libdexkit-$abi.so")
            stream.use { input -> out.outputStream().use { output -> input.copyTo(output) } }
            System.load(out.absolutePath)
            dexkitReady = true
            true
        } catch (t: Throwable) {
            logAlways("dexkit load failed: ${t.message}")
            false
        }
    }

    // The module is handed to the target by a zip-path class loader, so the
    // class loader already knows where its apk is: .../base.apk!/lib/arm64-v8a.
    // Reading the entry from that apk avoids guessing the install path.
    private fun openModuleEntry(entry: String): java.io.InputStream? {
        val nativeDirs = try {
            val pathList = XposedHelpers.getObjectField(javaClass.classLoader, "pathList")
            XposedHelpers.getObjectField(pathList, "nativeLibraryDirectories") as? List<*>
        } catch (t: Throwable) {
            null
        }

        val apk = nativeDirs?.firstOrNull { it is java.io.File && it.path.contains("!/lib/") }
            ?.let { it as java.io.File }?.path?.substringBefore("!/lib/")

        if (apk != null) {
            try {
                val zip = java.util.zip.ZipFile(apk)
                zip.getInputStream(zip.getEntry(entry))?.let { return it }
            } catch (t: Throwable) {
                log("zip read failed: ${t.message}")
            }
        }
        return javaClass.classLoader?.getResourceAsStream(entry)
    }

    internal val prefs = PreferencesManager(this)
    internal val flagsOverride = FlagsOverrideManager(this)
    internal val prefUI = PreferenceUIHelper(this)
    internal val settingsInjector = SettingsInjector(this)

    @Volatile
    internal var isCurrentFieldSecure: Boolean = false

    // package of the app whose field is currently focused; cleared in onFinishInput
    @Volatile
    internal var currentPackage: String? = null

    // most recent non-Gboard app focused, kept for the per-app profile picker
    @Volatile
    internal var lastFocusedPackage: String? = null

    // per-app overrides, parsed from the JSON pref at startup
    @Volatile
    internal var profiles: Map<String, Map<String, Any>> = emptyMap()

    // custom text macros, parsed from the JSON pref at startup
    @Volatile
    internal var userMacros: Map<String, String> = emptyMap()

    @Volatile
    internal var appContext: Context? = null

    internal var preferenceHooksApplied = false

    val failedHooks = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    // Screens already injected. Weak keys because androidx.Preference does not
    // override equals, so this is effectively an identity set; a recycled hash
    // can then never block injection into a fresh screen.
    internal val injectedScreens: MutableSet<Any> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<Any, Boolean>()))

    // flags confirmed absent from the installed Gboard
    @Volatile
    internal var unavailableFlags: Set<String> = emptySet()

    internal fun log(str: String) {
        if (prefs.logSwitch) XposedBridge.log("$TAG$str")
    }

    internal fun logAlways(str: String) {
        XposedBridge.log("$TAG$str")
    }

    // Build the module is running under. -1 until a context arrived, which is
    // also when the version profile becomes meaningful.
    @Volatile
    internal var versionCode: Long = -1L

    // --- initialization ---

    internal fun initializeKeyFlux(context: Context, classLoader: ClassLoader) {
        appContext = context.applicationContext ?: context
        val versionName = CompatibilityManager.getVersionName(context)
        val code = CompatibilityManager.getVersionCode(context)
        versionCode = code
        logAlways("Gboard $versionName ($code), profile ${VersionCatalog.profileName(code)}")

        try {
            prefs.loadPreferences(context)
            profiles = PerAppProfiles.parse(prefs.prefsMap[PerAppProfiles.PREF_KEY] as? String)
            userMacros = MacroEngine.parse(prefs.prefsMap[MacroEngine.PREF_USER_MACROS] as? String)
            logAlways("prefs: log=${prefs.logSwitch} secure=${prefs.secureClipboard} size=${prefs.clipboardTextSize}")

            val sp = prefs.getSafeSharedPreferences(context, "keyflux_hook")

            // Quietly refresh GitHub releases in the background (ETag-cached,
            // 15-min interval, skipped in Airplane Mode) so any new release on
            // NawafCode/KeyFlux shows the top banner on the first settings open.
            if (!prefs.airplaneMode) {
                CoroutineScope(Dispatchers.IO).launch {
                    UpdateChecker.syncWithCache(sp, minIntervalMs = 15L * 60 * 1000).onFailure { e ->
                        log("background update check: ${e.message}")
                    }
                }
            }
            val cachedVersion = sp.getLong("SP_KEY_VERSION", -1L)
            val cachedModule = sp.getInt(SP_KEY_MODULE_VERSION, -1)
            val cachedSchema = sp.getInt(SP_KEY_CACHE_SCHEMA, -1)
            val cacheValid = cachedVersion == code &&
                cachedModule == BuildConfig.VERSION_CODE &&
                cachedSchema == CACHE_SCHEMA

            if (!cacheValid) {
                sp.edit()
                    .remove("SP_KEY_METHOD_READ_CONFIG")
                    .remove(SP_KEY_FLAG_MISSING)
                    .remove(SP_KEY_CLIP_PROVIDER)
                    .remove(SP_KEY_CLIP_RETENTION)
                    .remove(SP_KEY_CLIP_TRIM)
                    .remove(SP_KEY_TELEMETRY_METHODS)
                    .remove(SP_KEY_CRONET_CLASSES)
                    .apply()
                unavailableFlags = emptySet()
                logAlways("cache from another build dropped")
            }

            var readConfigHooked = false
            var hasTelemetryCache = false
            var hasFlagCache = false
            var hasCronetCache = false
            var hasClipRetentionCache = false
            var hasClipTrimCache = false

            if (cacheValid) {
                if (sp.contains(SP_KEY_FLAG_MISSING)) {
                    val scanned = sp.getStringSet(SP_KEY_FLAG_MISSING, null)?.toSet() ?: emptySet()
                    flagsOverride.refreshUnavailable(scanned)
                    hasFlagCache = true
                }

                val cachedMethod = sp.getString("SP_KEY_METHOD_READ_CONFIG", null)
                val dexMethod = cachedMethod?.let {
                    try {
                        DexMethod(it)
                    } catch (e: Exception) {
                        log("bad cached DexMethod: $it")
                        null
                    }
                }
                if (dexMethod != null) {
                    log("ReadConfig from cache: ${dexMethod.serialize()}")
                    readConfigHooked = FlagsManager.hook(this, classLoader, dexMethod)
                }

                if (!ClipboardHooker.retentionHooked && sp.contains(SP_KEY_CLIP_PROVIDER)) {
                    ClipboardHooker.finishRetention(this, classLoader, sp.getString(SP_KEY_CLIP_PROVIDER, null))
                }

                if (sp.contains(SP_KEY_CLIP_RETENTION)) {
                    ClipboardHooker.hookRetentionLimit(this, classLoader, sp.getString(SP_KEY_CLIP_RETENTION, null))
                    hasClipRetentionCache = true
                }

                if (sp.contains(SP_KEY_CLIP_TRIM)) {
                    ClipboardHooker.hookAdapterTrim(this, classLoader, sp.getString(SP_KEY_CLIP_TRIM, null))
                    hasClipTrimCache = true
                }

                if (sp.contains(SP_KEY_TELEMETRY_METHODS)) {
                    val cachedTelemetry = sp.getStringSet(SP_KEY_TELEMETRY_METHODS, null)?.toSet() ?: emptySet()
                    if (cachedTelemetry.isEmpty()) {
                        failedHooks.add("TelemetryHooker")
                        hasTelemetryCache = true
                    } else {
                        hasTelemetryCache = TelemetryHooker.hookMethods(this, classLoader, cachedTelemetry)
                    }
                }

                if (sp.contains(SP_KEY_CRONET_CLASSES)) {
                    val cachedCronet = sp.getStringSet(SP_KEY_CRONET_CLASSES, null)?.toSet() ?: emptySet()
                    if (cachedCronet.isNotEmpty()) NetworkBlocker.hookCronet(this, classLoader, cachedCronet)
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
            if (!needReadConfig && !needFlags && !needClip && !needClipRetention && !needClipTrim && !needTelemetry && !needCronet) return

            val dexReady = loadDexkit(context)

            // Single DexKit pass for every uncached discovery so startup opens
            // at most one native bridge per build update.
            CoroutineScope(Dispatchers.Default).launch {
                if (!dexReady) {
                    failedHooks.add("DexKitBridge")
                    if (needClip) ClipboardHooker.finishRetention(this@PluginEntry, classLoader, null)
                    if (needTelemetry) failedHooks.add("TelemetryHooker")
                    return@launch
                }
                var bridge: DexKitBridge? = null
                try {
                    bridge = try {
                        DexKitBridge.create(classLoader, true)
                    } catch (t: Throwable) {
                        logAlways("dexkit bridge failed: ${t.message}")
                        failedHooks.add("DexKitBridge")
                        if (needClip) ClipboardHooker.finishRetention(this@PluginEntry, classLoader, null)
                        if (needTelemetry) failedHooks.add("TelemetryHooker")
                        null
                    } ?: return@launch

                    val editor = sp.edit()

                    if (needReadConfig) {
                        val method = flagsOverride.findReadConfigMethod(bridge)
                        if (method == null || !FlagsManager.hook(this@PluginEntry, classLoader, method)) {
                            failedHooks.add("FlagsManager")
                        } else {
                            editor.putString("SP_KEY_METHOD_READ_CONFIG", method.serialize())
                        }
                    }

                    if (needFlags) {
                        val missing = flagsOverride.scanFlagExistence(bridge, FlagCatalog.allFlagNames())
                        flagsOverride.refreshUnavailable(missing)
                        editor.putStringSet(SP_KEY_FLAG_MISSING, missing)
                    }

                    if (needClip) {
                        val provider = ClipboardHooker.findProviderInDex(bridge) { log(it) }
                        editor.putString(SP_KEY_CLIP_PROVIDER, provider.orEmpty())
                        ClipboardHooker.finishRetention(this@PluginEntry, classLoader, provider)
                    }

                    if (needClipRetention) {
                        val retentionMethod = ClipboardHooker.findRetentionMethodInDex(bridge) { log(it) }
                        editor.putString(SP_KEY_CLIP_RETENTION, retentionMethod.orEmpty())
                        ClipboardHooker.hookRetentionLimit(this@PluginEntry, classLoader, retentionMethod)
                    }

                    if (needClipTrim) {
                        val trimMethod = ClipboardHooker.findAdapterTrimMethodInDex(bridge) { log(it) }
                        editor.putString(SP_KEY_CLIP_TRIM, trimMethod.orEmpty())
                        ClipboardHooker.hookAdapterTrim(this@PluginEntry, classLoader, trimMethod)
                    }

                    if (needTelemetry) {
                        val methods = TelemetryHooker.discover(bridge) { log(it) }
                        editor.putStringSet(SP_KEY_TELEMETRY_METHODS, methods)
                        TelemetryHooker.hookMethods(this@PluginEntry, classLoader, methods)
                    }

                    if (needCronet) {
                        val cronet = NetworkBlocker.discoverCronet(bridge) { log(it) }
                        editor.putStringSet(SP_KEY_CRONET_CLASSES, cronet)
                        if (cronet.isNotEmpty()) NetworkBlocker.hookCronet(this@PluginEntry, classLoader, cronet)
                    }

                    // Write version stamps only after every stage finishes so a
                    // mid-pass failure never marks a partial cache as valid.
                    editor
                        .putLong("SP_KEY_VERSION", code)
                        .putInt(SP_KEY_MODULE_VERSION, BuildConfig.VERSION_CODE)
                        .putInt(SP_KEY_CACHE_SCHEMA, CACHE_SCHEMA)
                        .apply()
                } catch (t: Throwable) {
                    logAlways("dexkit stage failed: ${t.message}")
                    failedHooks.add("DexKitBridge")
                } finally {
                    try {
                        bridge?.close()
                    } catch (t: Throwable) {
                        log("bridge close failed: ${t.message}")
                    }
                }
            }
        } catch (t: Throwable) {
            logAlways("initializeKeyFlux failed: ${t.message}")
            failedHooks.add("Init")
        }
    }

    // --- entry ---

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != lpparam.processName) return
        if (lpparam.packageName != PACKAGE_NAME) return

        val classLoader = lpparam.classLoader
        try {
            TextMacroHooker.initGboard(this, classLoader)

            logAlways("loaded ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) into ${lpparam.packageName} on " +
                "${CompatibilityManager.manufacturer} ${android.os.Build.MODEL}, " +
                "Android ${CompatibilityManager.androidVersion}")
            if (CompatibilityManager.hasAggressiveOem) logAlways("OEM: ${CompatibilityManager.manufacturer}")

            hookContext(classLoader)

            val pool = Executors.newFixedThreadPool(3)
            val tasks = listOf<Pair<String, () -> Unit>>(
                "ClipboardHooker" to { ClipboardHooker.hook(this, classLoader) },
                "PreferenceHooker" to { settingsInjector.hookPreferenceFragments(classLoader) },
                "ThemeHooker" to { ThemeHooker.hook(this, classLoader) },
                "NetworkBlocker" to { NetworkBlocker.hook(this, classLoader) }
            )
            for ((name, task) in tasks) {
                pool.execute {
                    try {
                        task()
                        logAlways("$name ok")
                    } catch (t: Throwable) {
                        logAlways("$name failed: ${t.message}")
                        failedHooks.add(name)
                    }
                }
            }
            // not awaited: hookers are independent and settings are injected much
            // later, when the user opens the screen
            pool.shutdown()
        } catch (t: Throwable) {
            logAlways("handleLoadPackage failed: ${t.stackTraceToString()}")
        }
    }

    // Two context sources: attachBaseContext is the main one, Application#attach
    // the backup. The guard makes initialization run once.
    private fun hookContext(classLoader: ClassLoader) {
        fun install(className: String, methodName: String, label: String) {
            try {
                XposedHelpers.findAndHookMethod(className, classLoader, methodName, Context::class.java,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            try {
                                val context = try {
                                    AndroidAppHelper.currentApplication()
                                } catch (t: Throwable) {
                                    null
                                } ?: param.args[0] as? Context ?: return

                                if (!isInitialized.compareAndSet(false, true)) return

                                logAlways("context from $label")
                                initializeKeyFlux(context, classLoader)
                            } catch (t: Throwable) {
                                logAlways("$label hook: ${t.message}")
                            }
                        }
                    })
            } catch (t: Throwable) {
                logAlways("$label hook failed: ${t.message}")
            }
        }

        install("android.content.ContextWrapper", "attachBaseContext", "ContextWrapper#attachBaseContext")
        install("android.app.Application", "attach", "Application#attach")
    }

    // --- helpers ---

    internal fun tryHook(tag: String, block: () -> Unit) {
        try {
            block()
        } catch (e: NoSuchMethodError) {
            logAlways("missing method: $tag")
            failedHooks.add(tag)
        } catch (e: ClassNotFoundError) {
            logAlways("missing class: $tag")
            failedHooks.add(tag)
        } catch (t: Throwable) {
            logAlways("hook setup failed: $tag: ${t.message}")
            failedHooks.add(tag)
        }
    }
}
