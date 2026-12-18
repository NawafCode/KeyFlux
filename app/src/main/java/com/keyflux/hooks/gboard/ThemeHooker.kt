package com.keyflux.hooks.gboard

import android.content.res.ColorStateList
import android.content.res.Configuration
import android.content.res.Resources
import android.content.res.TypedArray
import com.keyflux.PluginEntry
import com.keyflux.util.Reflect
import io.github.libxposed.api.XposedInterface
import java.util.concurrent.ConcurrentHashMap

// AMOLED mode: hand back black instead of Gboard's dark surfaces and system
// colours.
//
// getColor runs on nearly every frame, so the decision per resource id is
// cached (NO_OVERRIDE = leave it) and the resource name is looked up once per
// id instead of once per call.
object ThemeHooker {

    private const val NO_OVERRIDE = Int.MIN_VALUE
    private const val MAX_CACHE_ENTRIES = 2048

    // dark surfaces Gboard itself uses, matched by value because resource names
    // are obfuscated and change between builds
    val DARK_GBOARD_SURFACE_COLORS: Set<Int> = setOf(
        0xFF202124.toInt(), 0xFF131314.toInt(), 0xFF1F1F1F.toInt(),
        0xFF1C1B1F.toInt(), 0xFF171717.toInt(), 0xFF2C2C2C.toInt(),
        0xFF303030.toInt(), 0xFF18191A.toInt(), 0xFF282A2D.toInt()
    )

    // Keyed by (resource id, original color) so theme switches never serve stale
    // decisions for a reused resource id.
    private val colorCache = ConcurrentHashMap<Long, Int>()

    // separate cache: the same id is also read as a state list
    private val stateListCache = ConcurrentHashMap<Long, Boolean>()

    private val activeHandles = ArrayList<XposedInterface.HookHandle>()
    private var loggedCslMissing = false

    // Pure black while keeping the original alpha channel so semi-transparent
    // dark overlays stay translucent instead of turning solid opaque black.
    internal fun darkenKeepingAlpha(original: Int): Int = original and 0xFF000000.toInt()

    internal fun overrideColor(plugin: PluginEntry, res: Resources, id: Int, original: Int): Int? {
        val name = runCatching { res.getResourceEntryName(id) }.getOrNull() ?: return null
        val pkg = runCatching { res.getResourcePackageName(id) }.getOrNull().orEmpty()

        if (plugin.prefs.logSwitch) plugin.log("color $pkg/$name = 0x${Integer.toHexString(original)}")

        if (pkg == "android") {
            val black = name == "colorBackground" || name == "background_dark" ||
                (name.startsWith("system_surface_container") && !name.contains("high"))
            if (black) return darkenKeepingAlpha(original)
        }

        if (pkg == PluginEntry.PACKAGE_NAME && original in DARK_GBOARD_SURFACE_COLORS) {
            return darkenKeepingAlpha(original)
        }
        return null
    }

    @Suppress("DiscouragedPrivateApi")
    private val cslColorsField: java.lang.reflect.Field? by lazy {
        runCatching {
            ColorStateList::class.java.getDeclaredField("mColors").apply { isAccessible = true }
        }.getOrNull()
    }

    @Suppress("DiscouragedPrivateApi")
    private val cslStatesField: java.lang.reflect.Field? by lazy {
        runCatching {
            ColorStateList::class.java.getDeclaredField("mStateSpecs").apply { isAccessible = true }
        }.getOrNull()
    }

    private fun cacheKey(id: Int, value: Int): Long =
        (id.toLong() shl 32) or (value.toLong() and 0xFFFFFFFFL)

    private class Read(
        val className: String,
        val method: String,
        val fromTypedArray: Boolean,
        val params: Array<Class<*>>,
        val minSdk: Int = 21
    ) {
        val stateList get() = method == "getColorStateList"
        val tag get() = "$className#$method/${params.size}"
    }

    private val int = Int::class.javaPrimitiveType!!

    private val reads = listOf(
        Read("android.content.res.Resources", "getColor", false, arrayOf<Class<*>>(int)),
        Read("android.content.res.Resources", "getColor", false, arrayOf<Class<*>>(int, Resources.Theme::class.java), 23),
        Read("android.content.res.TypedArray", "getColor", true, arrayOf<Class<*>>(int, int)),
        Read("android.content.res.Resources", "getColorStateList", false, arrayOf<Class<*>>(int)),
        Read("android.content.res.Resources", "getColorStateList", false, arrayOf<Class<*>>(int, Resources.Theme::class.java), 23),
        Read("android.content.res.TypedArray", "getColorStateList", true, arrayOf<Class<*>>(int))
    )

    internal val hookTags: Set<String> = reads.map { it.tag }.toSet()

    private fun isNight(res: Resources): Boolean =
        (res.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun decide(plugin: PluginEntry, res: Resources, id: Int, color: Int): Int? {
        val key = cacheKey(id, color)
        val cached = colorCache[key]
        if (cached != null) return if (cached == NO_OVERRIDE) null else cached
        if (colorCache.size >= MAX_CACHE_ENTRIES) colorCache.clear()
        return overrideColor(plugin, res, id, color).also { colorCache[key] = it ?: NO_OVERRIDE }
    }

    // Common selector states for the public API ColorStateList fallback.
    // IntArray(0) matches android.util.StateSet.WILD_CARD without touching
    // Android stub fields during JVM unit test class initialization.
    private val fallbackStateSpecs: Array<IntArray> by lazy {
        arrayOf(
            intArrayOf(-android.R.attr.state_enabled),
            intArrayOf(android.R.attr.state_pressed),
            intArrayOf(android.R.attr.state_selected),
            intArrayOf(android.R.attr.state_focused),
            IntArray(0)
        )
    }

    // A resource read as a state list (selector): rebuild it with the same
    // states and rewritten colours, or null when nothing changed.
    @Suppress("UNCHECKED_CAST")
    private fun rewriteStateList(plugin: PluginEntry, res: Resources, id: Int, csl: ColorStateList): ColorStateList? {
        // Public API fast-path for non-stateful ColorStateLists (works on all
        // Android versions regardless of hidden API restrictions).
        if (!csl.isStateful) {
            val orig = csl.defaultColor
            val replaced = decide(plugin, res, id, orig) ?: return null
            return ColorStateList.valueOf(replaced)
        }

        val colorsField = cslColorsField
        val statesField = cslStatesField
        if (colorsField == null || statesField == null) {
            if (!loggedCslMissing) {
                loggedCslMissing = true
                plugin.log("ColorStateList hidden fields unavailable; using public getColorForState fallback")
            }
            return rewriteStatefulPublicFallback(plugin, res, id, csl)
        }
        try {
            val colors = colorsField.get(csl) as? IntArray ?: return rewriteStatefulPublicFallback(plugin, res, id, csl)
            val states = statesField.get(csl) as? Array<IntArray> ?: return rewriteStatefulPublicFallback(plugin, res, id, csl)
            if (colors.isEmpty() || states.size != colors.size) return null

            val key = cacheKey(id, colors.contentHashCode())
            if (stateListCache[key] == false) return null

            val rewritten = colors.copyOf()
            var changed = false
            for (i in colors.indices) {
                val replaced = decide(plugin, res, id, colors[i]) ?: continue
                rewritten[i] = replaced
                changed = true
            }
            if (!changed) {
                if (stateListCache.size >= MAX_CACHE_ENTRIES) stateListCache.clear()
                stateListCache[key] = false
                return null
            }
            return ColorStateList(states, rewritten)
        } catch (t: Throwable) {
            plugin.log("state list rewrite skipped for $id: ${t.message}")
            return rewriteStatefulPublicFallback(plugin, res, id, csl)
        }
    }

    // Public API fallback for stateful ColorStateLists when hidden API access
    // to mColors / mStateSpecs is blocked on Android 9+.
    private fun rewriteStatefulPublicFallback(
        plugin: PluginEntry,
        res: Resources,
        id: Int,
        csl: ColorStateList
    ): ColorStateList? {
        return try {
            val defaultColor = csl.defaultColor
            val colors = IntArray(fallbackStateSpecs.size) { idx ->
                csl.getColorForState(fallbackStateSpecs[idx], defaultColor)
            }
            val key = cacheKey(id, colors.contentHashCode())
            if (stateListCache[key] == false) return null

            var changed = false
            for (i in colors.indices) {
                val replaced = decide(plugin, res, id, colors[i]) ?: continue
                colors[i] = replaced
                changed = true
            }
            if (!changed) {
                if (stateListCache.size >= MAX_CACHE_ENTRIES) stateListCache.clear()
                stateListCache[key] = false
                return null
            }
            ColorStateList(fallbackStateSpecs, colors)
        } catch (_: Throwable) {
            null
        }
    }

    private fun apply(plugin: PluginEntry, read: Read, chain: XposedInterface.Chain, result: Any?): Any? {
        if (!plugin.prefs.enableAmoled) return null

        val res: Resources
        val id: Int
        if (read.fromTypedArray) {
            val array = chain.thisObject as? TypedArray ?: return null
            id = array.getResourceId(chain.getArg(0) as Int, 0)
            if (id == 0) return null
            res = array.resources ?: return null
        } else {
            res = chain.thisObject as? Resources ?: return null
            id = chain.getArg(0) as Int
        }
        if (!isNight(res)) return null

        return if (read.stateList) {
            val csl = result as? ColorStateList ?: return null
            rewriteStateList(plugin, res, id, csl)
        } else {
            val original = result as? Int ?: return null
            decide(plugin, res, id, original)
        }
    }

    // Only keep these hot framework hooks installed while AMOLED is enabled.
    @Synchronized
    fun syncHooks(plugin: PluginEntry, classLoader: ClassLoader) {
        if (plugin.prefs.enableAmoled) {
            if (activeHandles.isEmpty()) hook(plugin, classLoader)
        } else if (activeHandles.isNotEmpty()) {
            for (handle in activeHandles) plugin.unhookHandle(handle)
            activeHandles.clear()
            colorCache.clear()
            stateListCache.clear()
        }
    }

    @Synchronized
    fun hook(plugin: PluginEntry, classLoader: ClassLoader) {
        for (read in reads) {
            // a missing method here is normal on old platforms, not a failure
            if (android.os.Build.VERSION.SDK_INT < read.minSdk) continue
            plugin.tryHook(read.tag) {
                val method = Reflect.findMethod(read.className, classLoader, read.method, *read.params)
                val handle = plugin.hookMethod(read.tag, method) { chain ->
                    val result = chain.proceed()
                    // a throw here breaks resource loading, swallowing is intended
                    try {
                        apply(plugin, read, chain, result) ?: result
                    } catch (_: Throwable) {
                        result
                    }
                }
                activeHandles.add(handle)
            }
        }
    }
}
