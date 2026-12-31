package com.keyflux

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.keyflux.config.PreferencesManager
import com.keyflux.hooks.gboard.FlagsOverrideManager
import com.keyflux.hooks.gboard.GboardHookCoordinator
import com.keyflux.hooks.gboard.NetworkBlocker
import com.keyflux.hooks.gboard.TextMacroHooker
import com.keyflux.ui.SettingsBridge
import com.keyflux.util.CompatibilityManager
import com.keyflux.util.DexKitLoader
import com.keyflux.util.HookHealthTracker
import com.keyflux.util.HookRegistry
import com.keyflux.util.Reflect
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.lang.reflect.Executable
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

// Entry point (libxposed API 102): lifecycle registration and delegation only.
// Hook orchestration lives in hooks/gboard/GboardHookCoordinator; hook handle
// tracking and DexKit loading live in util/HookRegistry and util/DexKitLoader.
class PluginEntry : XposedModule() {

    companion object {
        const val TAG = "xposed-KeyFlux-hook-"
        private const val LOG_TAG = "KeyFlux"
        const val PACKAGE_NAME = "com.google.android.inputmethod.latin"

        val isInitialized = AtomicBoolean(false)

        const val SP_KEY_FLAG_MISSING = "SP_KEY_FLAG_MISSING"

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

        internal fun pickAbi(
            is64Bit: Boolean,
            abis64: Array<String>,
            abis32: Array<String>
        ): String? = DexKitLoader.pickAbi(is64Bit, abis64, abis32)
    }

    @Volatile
    private var frameworkReady = false

    @Volatile
    internal var shuttingDown = false

    @Volatile
    internal var targetClassLoader: ClassLoader? = null

    internal val dexkitActive = AtomicInteger(0)

    // Owned daemon pool explicitly shut down during onHotReloading so no module
    // threads survive into a retired generation.
    private val workers: ExecutorService = Executors.newCachedThreadPool { task ->
        Thread(task, "KeyFlux-worker").apply { isDaemon = true }
    }

    internal val hookRegistry = HookRegistry(
        install = { executable, id, mode, hooker ->
            hook(executable).setId(id).setExceptionMode(mode).intercept(hooker)
        },
        log = ::log
    )

    internal val dexKitLoader = DexKitLoader(
        moduleApkPath = { if (frameworkReady) moduleApplicationInfo.sourceDir else null },
        log = ::log,
        logAlways = ::logAlways
    )

    internal val prefs = PreferencesManager(this)
    internal val flagsOverride = FlagsOverrideManager(this)
    internal val settingsBridge = SettingsBridge(this)
    internal val health = HookHealthTracker()
    internal val coordinator = GboardHookCoordinator(this)

    @Volatile
    internal var isCurrentFieldSecure: Boolean = false

    @Volatile
    internal var currentPackage: String? = null

    @Volatile
    internal var lastFocusedPackage: String? = null

    @Volatile
    internal var profiles: Map<String, Map<String, Any>> = emptyMap()

    @Volatile
    internal var userMacros: Map<String, String> = emptyMap()

    @Volatile
    internal var appContext: Context? = null

    val failedHooks = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    @Volatile
    internal var unavailableFlags: Set<String> = emptySet()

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

    internal fun isUserUnlocked(context: Context): Boolean = try {
        val um = context.getSystemService(Context.USER_SERVICE) as? android.os.UserManager
        um?.isUserUnlocked != false
    } catch (_: Throwable) {
        true
    }

    internal fun safeRemotePreferences(group: String): SharedPreferences? {
        if (!frameworkReady) return null
        return try {
            getRemotePreferences(group)
        } catch (t: Throwable) {
            log("remote prefs unavailable: ${t.message}")
            null
        }
    }

    internal fun syncAmoledHooks() = coordinator.syncAmoledHooks()

    internal fun registerInitHook(handle: XposedInterface.HookHandle) =
        hookRegistry.registerInitHook(handle, isInitialized.get())

    internal fun unhookInitHooks() = hookRegistry.unhookInitHooks()

    internal fun unhookHandle(handle: XposedInterface.HookHandle) =
        hookRegistry.unhookHandle(handle)

    internal fun submitBackground(task: () -> Unit) {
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
            coordinator.installCoreHooks(classLoader)
            coordinator.hookContext(classLoader)
        } catch (t: Throwable) {
            logAlways("onPackageReady failed: ${t.stackTraceToString()}")
        }
    }

    override fun onHotReloading(param: XposedModuleInterface.HotReloadingParam): Boolean {
        if (dexkitActive.get() > 0) {
            logAlways("hot reload deferred: DexKit pass active")
            return false
        }
        shuttingDown = true
        prefs.unregisterRemoteListener()
        settingsBridge.unregister()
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
        hookRegistry.registerOldHandles(param.oldHookHandles)

        try {
            coordinator.installCoreHooks(restoredLoader)
            if (restoredContext == null) coordinator.hookContext(restoredLoader)

            for (old in param.oldHookHandles) {
                if (old.id?.startsWith("Cronet#") == true) {
                    NetworkBlocker.hookEngineHierarchy(this, old.executable.declaringClass)
                }
            }

            if (restoredContext != null && isInitialized.compareAndSet(false, true)) {
                coordinator.initializeKeyFlux(restoredContext, restoredLoader)
            }
        } catch (t: Throwable) {
            logAlways("onHotReloaded failed: ${t.stackTraceToString()}")
        } finally {
            val removed = hookRegistry.drainUnclaimedOldHandles()
            logAlways("hot reload complete: active=${hookRegistry.activeCount} unhooked=$removed")
        }
    }

    // --- hook helpers delegated to HookRegistry ---

    internal fun hookMethod(
        id: String,
        executable: Executable,
        mode: XposedInterface.ExceptionMode = XposedInterface.ExceptionMode.DEFAULT,
        hooker: XposedInterface.Hooker
    ): XposedInterface.HookHandle = hookRegistry.hookMethod(id, executable, mode, hooker)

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

    // True when the hook is in place. A later success clears an earlier failure
    // of the same tag, so a retry that works does not leave its row disabled.
    internal fun tryHook(tag: String, block: () -> Unit): Boolean {
        try {
            block()
            failedHooks.remove(tag)
            return true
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
        return false
    }
}
