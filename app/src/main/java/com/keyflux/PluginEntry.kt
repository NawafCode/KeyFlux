package com.keyflux

import android.app.Application
import android.content.Context
import android.util.Log
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.wrap.DexMethod
import java.io.File
import java.lang.reflect.Executable
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile

// Entry point (libxposed API 102): grab a Gboard context and start everything
// else, with full support for API 102 hot reload and atomic hook replacement.
//
// Nothing is initialized in the constructor: libxposed attaches the framework
// before onModuleLoaded / onHotReloaded. Every hooker failure is recorded in
// failedHooks and disables just its own feature instead of taking Gboard down.
class PluginEntry : XposedModule() {

    companion object {
        const val TAG = "xposed-KeyFlux-hook-"
        private const val LOG_TAG = "KeyFlux"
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

        // Classloader-neutral hot-reload state map: only JDK/Android framework
        // objects may cross generations so the old module classloader can be GC'd.
        internal fun packReloadState(
            appContext: Context?,
            classLoader: ClassLoader?,
            versionCode: Long,
            isCurrentFieldSecure: Boolean,
            currentPackage: String?,
            lastFocusedPackage: String?
        ): HashMap<String, Any?> = HashMap<String, Any?>(8).apply {
            put("appContext", appContext)
            put("classLoader", classLoader)
            put("versionCode", versionCode)
            put("isCurrentFieldSecure", isCurrentFieldSecure)
            put("currentPackage", currentPackage)
            put("lastFocusedPackage", lastFocusedPackage)
        }
    }

    @Volatile
    private var frameworkReady = false

    @Volatile
    private var dexkitReady = false

    @Volatile
    private var shuttingDown = false

    @Volatile
    private var targetClassLoader: ClassLoader? = null

    private val dexkitActive = AtomicInteger(0)

    // Owned daemon pool explicitly shut down during onHotReloading so no module
    // threads survive into a retired generation.
    private val workers: ExecutorService = Executors.newCachedThreadPool { task ->
        Thread(task, "KeyFlux-worker").apply { isDaemon = true }
    }

    // (executable, hookId) installed by this generation; used during
    // onHotReloaded to unhook any obsolete handle that was not atomically replaced.
    private val installedHookKeys = ConcurrentHashMap.newKeySet<Pair<Executable, String?>>()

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

    // Build the module is running under. -1 until a context arrived, which is
    // also when the version profile becomes meaningful.
    @Volatile
    internal var versionCode: Long = -1L

    internal fun log(str: String) {
        if (prefs.logSwitch && frameworkReady) {
            log(Log.DEBUG, LOG_TAG, "$TAG$str")
        }
    }

    internal fun logAlways(str: String) {
        if (frameworkReady) {
            log(Log.INFO, LOG_TAG, "$TAG$str")
        }
    }

    // --- DexKit native loader ---

    // System.loadLibrary fails when the framework keeps libs inside the APK or
    // after a hot reload when an earlier ClassLoader already opened the same
    // path; fall back to extracting a generation-unique copy into codeCacheDir.
    @android.annotation.SuppressLint("UnsafeDynamicallyLoadedCode")
    private fun loadDexkit(context: Context): Boolean {
        if (dexkitReady) return true
        try {
            System.loadLibrary("dexkit")
            dexkitReady = true
            return true
        } catch (_: Throwable) {
            // fall through to apk extraction
        }

        val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull {
            it.startsWith("arm") || it.startsWith("x86")
        } ?: return false

        val entry = "lib/$abi/libdexkit.so"
        val out = File(context.codeCacheDir, "libdexkit-$abi-${BuildConfig.VERSION_CODE}-${System.nanoTime()}.so")
        val extracted = extractModuleEntry(entry, out)
        if (!extracted) {
            logAlways("no $entry in the module apk")
            return false
        }
        return try {
            System.load(out.absolutePath)
            dexkitReady = true
            pruneOldDexkitLibs(context.codeCacheDir, abi, out.name)
            true
        } catch (t: Throwable) {
            out.delete()
            logAlways("dexkit load failed: ${t.message}")
            false
        }
    }

    private fun extractModuleEntry(entry: String, dest: File): Boolean {
        val apk = try {
            if (frameworkReady) moduleApplicationInfo.sourceDir else null
        } catch (_: Throwable) {
            null
        }
        if (!apk.isNullOrEmpty()) {
            try {
                ZipFile(apk).use { zip ->
                    val ze = zip.getEntry(entry)
                    if (ze != null) {
                        zip.getInputStream(ze).use { input ->
                            dest.outputStream().use { output -> input.copyTo(output) }
                        }
                        return true
                    }
                }
            } catch (t: Throwable) {
                log("zip read failed: ${t.message}")
            }
        }
        val stream = javaClass.classLoader?.getResourceAsStream(entry) ?: return false
        return try {
            stream.use { input -> dest.outputStream().use { output -> input.copyTo(output) } }
            true
        } catch (t: Throwable) {
            log("resource extract failed: ${t.message}")
            false
        }
    }

    private fun pruneOldDexkitLibs(dir: File, abi: String, keepName: String) {
        val prefix = "libdexkit-$abi-"
        dir.listFiles()?.forEach { file ->
            if (file.name.startsWith(prefix) && file.name != keepName) {
                runCatching { file.delete() }
            }
        }
    }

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
            if (!prefs.airplaneMode && !shuttingDown) {
                submitBackground {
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
            if (shuttingDown) return

            val dexReady = loadDexkit(context)

            // Single DexKit pass for every uncached discovery so startup opens
            // at most one native bridge per build update.
            submitBackground {
                if (shuttingDown) return@submitBackground
                if (!dexReady) {
                    failedHooks.add("DexKitBridge")
                    if (needClip) ClipboardHooker.finishRetention(this@PluginEntry, classLoader, null)
                    if (needTelemetry) failedHooks.add("TelemetryHooker")
                    return@submitBackground
                }
                dexkitActive.incrementAndGet()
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
                    } ?: return@submitBackground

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
                    dexkitActive.decrementAndGet()
                }
            }
        } catch (t: Throwable) {
            logAlways("initializeKeyFlux failed: ${t.message}")
            failedHooks.add("Init")
        }
    }

    private fun submitBackground(task: () -> Unit) {
        if (shuttingDown) return
        try {
            workers.execute(task)
        } catch (_: Throwable) {
            // pool already shutting down during hot reload
        }
    }

    // --- libxposed API 102 lifecycle ---

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        frameworkReady = true
        if (param.isSystemServer || param.processName != PACKAGE_NAME) {
            detach()
            return
        }
        logAlways(
            "loaded ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) on " +
                "$frameworkName $frameworkVersion (API $apiVersion), " +
                "${CompatibilityManager.manufacturer} ${android.os.Build.MODEL}, " +
                "Android ${CompatibilityManager.androidVersion}"
        )
        if (CompatibilityManager.hasAggressiveOem) logAlways("OEM: ${CompatibilityManager.manufacturer}")
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        frameworkReady = true
        if (!param.isFirstPackage || param.packageName != PACKAGE_NAME) return

        val classLoader = param.classLoader
        targetClassLoader = classLoader
        try {
            installCoreHooks(classLoader)
            hookContext(classLoader)
        } catch (t: Throwable) {
            logAlways("onPackageReady failed: ${t.stackTraceToString()}")
        }
    }

    override fun onHotReloading(param: XposedModuleInterface.HotReloadingParam): Boolean {
        // Defer reload if a native DexKit pass is mid-flight so native code
        // never runs after this generation retires.
        if (dexkitActive.get() > 0) {
            logAlways("hot reload deferred: DexKit pass active")
            return false
        }
        shuttingDown = true
        workers.shutdownNow()
        runCatching { workers.awaitTermination(500, TimeUnit.MILLISECONDS) }

        param.setSavedInstanceState(
            packReloadState(
                appContext = appContext,
                classLoader = targetClassLoader,
                versionCode = versionCode,
                isCurrentFieldSecure = isCurrentFieldSecure,
                currentPackage = currentPackage,
                lastFocusedPackage = lastFocusedPackage
            )
        )
        injectedScreens.clear()
        TextMacroHooker.clearCachedProxy()
        logAlways("hot reloading ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        return true
    }

    override fun onHotReloaded(param: XposedModuleInterface.HotReloadedParam) {
        frameworkReady = true
        if (param.isSystemServer || param.processName != PACKAGE_NAME) {
            param.oldHookHandles.forEach { runCatching { it.unhook() } }
            detach()
            return
        }

        val state = param.savedInstanceState as? Map<*, *>
        val restoredContext = (state?.get("appContext") as? Context) ?: Reflect.currentApplication()
        val restoredLoader = (state?.get("classLoader") as? ClassLoader) ?: restoredContext?.classLoader
        isCurrentFieldSecure = state?.get("isCurrentFieldSecure") as? Boolean ?: false
        currentPackage = state?.get("currentPackage") as? String
        lastFocusedPackage = state?.get("lastFocusedPackage") as? String
        versionCode = state?.get("versionCode") as? Long ?: -1L

        logAlways(
            "hot reloaded ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) on " +
                "$frameworkName $frameworkVersion (API $apiVersion), oldHooks=${param.oldHookHandles.size}"
        )

        if (restoredLoader == null) {
            param.oldHookHandles.forEach { runCatching { it.unhook() } }
            return
        }
        targetClassLoader = restoredLoader

        try {
            installCoreHooks(restoredLoader)
            hookContext(restoredLoader)

            // Atomically replace runtime Cronet/HttpEngine hooks whose builders
            // already executed before this hot reload.
            for (old in param.oldHookHandles) {
                if (old.id?.startsWith("Cronet#") == true) {
                    NetworkBlocker.hookEngineHierarchy(this, old.executable.declaringClass)
                }
            }

            if (restoredContext != null && isInitialized.compareAndSet(false, true)) {
                initializeKeyFlux(restoredContext, restoredLoader)
            }
        } catch (t: Throwable) {
            logAlways("onHotReloaded failed: ${t.stackTraceToString()}")
        } finally {
            var removed = 0
            for (old in param.oldHookHandles) {
                if ((old.executable to old.id) !in installedHookKeys) {
                    runCatching { old.unhook() }
                    removed++
                }
            }
            logAlways("hot reload complete: active=${installedHookKeys.size} unhooked=$removed")
        }
    }

    private fun installCoreHooks(classLoader: ClassLoader) {
        TextMacroHooker.initGboard(this, classLoader)

        val steps = listOf<Pair<String, () -> Unit>>(
            "ClipboardHooker" to { ClipboardHooker.hook(this, classLoader) },
            "PreferenceHooker" to { settingsInjector.hookPreferenceFragments(classLoader) },
            "ThemeHooker" to { ThemeHooker.hook(this, classLoader) },
            "NetworkBlocker" to { NetworkBlocker.hook(this, classLoader) }
        )
        for ((name, step) in steps) {
            try {
                step()
                logAlways("$name ok")
            } catch (t: Throwable) {
                logAlways("$name failed: ${t.message}")
                failedHooks.add(name)
            }
        }
    }

    // Two context sources: attachBaseContext is the main one, Application#attach
    // the backup. The guard makes initialization run once.
    private fun hookContext(classLoader: ClassLoader) {
        fun install(className: String, methodName: String, label: String) {
            try {
                hookMethod(label, className, classLoader, methodName, Context::class.java) { chain ->
                    val result = chain.proceed()
                    try {
                        val context = (chain.thisObject as? Application)
                            ?: Reflect.currentApplication()
                            ?: chain.getArg(0) as? Context
                        if (context != null && isInitialized.compareAndSet(false, true)) {
                            logAlways("context from $label")
                            initializeKeyFlux(context, classLoader)
                        }
                    } catch (t: Throwable) {
                        logAlways("$label hook: ${t.message}")
                    }
                    result
                }
            } catch (t: Throwable) {
                logAlways("$label hook failed: ${t.message}")
            }
        }

        install("android.content.ContextWrapper", "attachBaseContext", "ContextWrapper#attachBaseContext")
        install("android.app.Application", "attach", "Application#attach")
    }

    // --- hook helpers ---

    internal fun hookMethod(
        id: String,
        executable: Executable,
        mode: XposedInterface.ExceptionMode = XposedInterface.ExceptionMode.DEFAULT,
        hooker: XposedInterface.Hooker
    ): XposedInterface.HookHandle {
        val handle = hook(executable)
            .setId(id)
            .setExceptionMode(mode)
            .intercept(hooker)
        installedHookKeys.add(executable to id)
        return handle
    }

    internal fun hookMethod(
        id: String,
        clazz: Class<*>,
        methodName: String,
        vararg paramTypes: Class<*>,
        mode: XposedInterface.ExceptionMode = XposedInterface.ExceptionMode.DEFAULT,
        hooker: XposedInterface.Hooker
    ): XposedInterface.HookHandle =
        hookMethod(id, Reflect.findMethod(clazz, methodName, *paramTypes), mode, hooker)

    internal fun hookMethod(
        id: String,
        className: String,
        classLoader: ClassLoader,
        methodName: String,
        vararg paramTypes: Class<*>,
        mode: XposedInterface.ExceptionMode = XposedInterface.ExceptionMode.DEFAULT,
        hooker: XposedInterface.Hooker
    ): XposedInterface.HookHandle =
        hookMethod(id, Reflect.findMethod(className, classLoader, methodName, *paramTypes), mode, hooker)

    internal fun tryHook(tag: String, block: () -> Unit) {
        try {
            block()
        } catch (e: NoSuchMethodException) {
            logAlways("missing method: $tag")
            failedHooks.add(tag)
        } catch (e: NoSuchMethodError) {
            logAlways("missing method: $tag")
            failedHooks.add(tag)
        } catch (e: ClassNotFoundException) {
            logAlways("missing class: $tag")
            failedHooks.add(tag)
        } catch (t: Throwable) {
            logAlways("hook setup failed: $tag: ${t.message}")
            failedHooks.add(tag)
        }
    }
}
