package com.keyflux

import android.content.res.ColorStateList
import android.content.res.Configuration
import android.content.res.Resources
import android.content.res.TypedArray
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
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

    // A resource read as a state list (selector): rebuild it with the same
    // states and rewritten colours, or null when nothing changed.
    private fun rewriteStateList(plugin: PluginEntry, res: Resources, id: Int, csl: ColorStateList): ColorStateList? {
        val colorsField = cslColorsField ?: return null
        val statesField = cslStatesField ?: return null
        try {
            val colors = colorsField.get(csl) as? IntArray ?: return null
            val states = statesField.get(csl) as? Array<IntArray> ?: return null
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
            return null
        }
    }

    private fun apply(plugin: PluginEntry, read: Read, param: XC_MethodHook.MethodHookParam) {
        if (!plugin.prefs.enableAmoled) return

        val res: Resources
        val id: Int
        if (read.fromTypedArray) {
            val array = param.thisObject as? TypedArray ?: return
            id = array.getResourceId(param.args[0] as Int, 0)
            if (id == 0) return
            res = array.resources ?: return
        } else {
            res = param.thisObject as? Resources ?: return
            id = param.args[0] as Int
        }
        if (!isNight(res)) return

        if (read.stateList) {
            val csl = param.result as? ColorStateList ?: return
            rewriteStateList(plugin, res, id, csl)?.let { param.result = it }
        } else {
            val original = param.result as? Int ?: return
            decide(plugin, res, id, original)?.let { param.result = it }
        }
    }

    fun hook(plugin: PluginEntry, classLoader: ClassLoader) {
        for (read in reads) {
            // a missing method here is normal on old platforms, not a failure
            if (android.os.Build.VERSION.SDK_INT < read.minSdk) continue
            plugin.tryHook(read.tag) {
                val method = XposedHelpers.findMethodExact(read.className, classLoader, read.method, *read.params)
                XposedBridge.hookMethod(method, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        // a throw here breaks resource loading, swallowing is intended
                        try {
                            apply(plugin, read, param)
                        } catch (t: Throwable) {
                            // same
                        }
                    }
                })
            }
        }
    }
}
