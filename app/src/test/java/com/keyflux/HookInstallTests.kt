package com.keyflux

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.keyflux.config.FeatureStatus
import com.keyflux.hooks.gboard.ClipboardListHooks
import com.keyflux.hooks.gboard.GboardHookCoordinator
import com.keyflux.hooks.gboard.NetworkBlocker
import com.keyflux.hooks.gboard.TelemetryHooker
import com.keyflux.util.HookHealthTracker.DiscoverySource
import com.keyflux.util.HookHealthTracker.HookStage
import io.github.libxposed.api.XposedInterface
import org.chromium.net.CronetEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Executable
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy

// Runs the real hookers against a fake framework: what each one reports back
// decides whether its cache entry is kept and whether its row is disabled.
class HookInstallTests {

    // Shape of the clipboard helper in lite_release: retention method, no
    // (Context, boolean) list loader.
    class LiteClipboardUtils {
        companion object {
            @JvmStatic fun a(context: Context?): Long = if (context == null) 1L else 2L
        }
    }

    class WrongShape {
        companion object {
            @JvmStatic fun a(context: Context?): String = context.toString()
        }
    }

    class Dispatcher {
        fun l(task: Runnable) = task.run()
    }

    class EmptyEngine

    class Engine {
        fun newUrlRequestBuilder(url: String): String = url
    }

    private val loader = javaClass.classLoader!!
    private val hookers = HashMap<String, XposedInterface.Hooker>()
    private var refuseHooks = false

    private inline fun <reified T> fake(handler: InvocationHandler): T =
        Proxy.newProxyInstance(loader, arrayOf(T::class.java), handler) as T

    private fun plugin(): PluginEntry {
        val framework = fake<XposedInterface> { _, method, args ->
            when (method.name) {
                "hook" -> builder(args[0] as Executable)
                "getApiVersion" -> 102
                else -> null
            }
        }
        return PluginEntry().apply { attachFramework(framework) {} }
    }

    private fun builder(executable: Executable): XposedInterface.HookBuilder {
        var id = ""
        return fake { proxy, method, args ->
            when (method.name) {
                "setId" -> proxy.also { id = args[0] as String }
                "intercept" -> {
                    if (refuseHooks) throw IllegalStateException("refused")
                    hookers[id] = args[0] as XposedInterface.Hooker
                    fake<XposedInterface.HookHandle> { _, m, _ ->
                        when (m.name) {
                            "getExecutable" -> executable
                            "getId" -> id
                            else -> null
                        }
                    }
                }
                else -> proxy
            }
        }
    }

    // Gboard as far as startup needs it: storage and nothing else. Without a
    // package manager its version code reads as -1.
    private class GboardContext(
        private val cache: SharedPreferences,
        private val settings: SharedPreferences
    ) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun createDeviceProtectedStorageContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            if (name == "keyflux_hook") cache else settings
    }

    private fun preferences(values: MutableMap<String, Any?>): SharedPreferences = fake { _, method, args ->
        when (method.name) {
            "getAll" -> values
            "contains" -> args[0] in values
            "edit" -> fake<SharedPreferences.Editor> { editor, call, entry ->
                when (call.name) {
                    "apply" -> null
                    "remove" -> editor.also { values.remove(entry[0]) }
                    else -> editor.also { values[entry[0] as String] = entry[1] }
                }
            }
            else -> values.getOrDefault(args[0] as String, args[1])
        }
    }

    // Runs the real startup on a stored cache, up to the native DexKit pass.
    private fun start(cache: MutableMap<String, Any?>): PluginEntry {
        val plugin = plugin().apply { shuttingDown = true }
        plugin.coordinator.initializeKeyFlux(
            GboardContext(preferences(cache), preferences(HashMap())), loader
        )
        return plugin
    }

    private fun cacheOf(module: Int, schema: Int = GboardHookCoordinator.CACHE_SCHEMA) = hashMapOf<String, Any?>(
        "SP_KEY_VERSION" to -1L,
        "SP_KEY_MODULE_VERSION" to module,
        "SP_KEY_CACHE_SCHEMA" to schema,
        "SP_KEY_CLIP_RETENTION" to retention,
        "SP_KEY_CLIP_TRIM" to "",
        "SP_KEY_TELEMETRY_METHODS" to setOf(dispatcher),
        "SP_KEY_CRONET_CLASSES" to emptySet<String>()
    )

    private fun descriptor(type: Class<*>) = "L" + type.name.replace('.', '/') + ";"

    private val retention = descriptor(LiteClipboardUtils::class.java) + "->a(Landroid/content/Context;)J"
    private val dispatcher = descriptor(Dispatcher::class.java) + "->l(Ljava/lang/Runnable;)V"

    @Test
    fun `retention hook counts as installed on a build without the list loader`() {
        val plugin = plugin()
        assertTrue(ClipboardListHooks.hookRetentionLimit(plugin, loader, retention))
        assertFalse(ClipboardListHooks.listHooked)
        assertTrue("ClipboardRetentionLimit" in hookers)
    }

    @Test
    fun `retention hook reports failure when nothing was hooked`() {
        val plugin = plugin()
        assertFalse(ClipboardListHooks.hookRetentionLimit(plugin, loader, null))
        assertFalse(ClipboardListHooks.hookRetentionLimit(plugin, loader, "Lgone/Away;->a(Landroid/content/Context;)J"))
        val wrong = descriptor(WrongShape::class.java) + "->a(Landroid/content/Context;)Ljava/lang/String;"
        assertFalse(ClipboardListHooks.hookRetentionLimit(plugin, loader, wrong))
        refuseHooks = true
        assertFalse(ClipboardListHooks.hookRetentionLimit(plugin, loader, retention))
        assertTrue("ClipboardRetentionLimit" in plugin.failedHooks)
    }

    @Test
    fun `tryHook clears its own failure on a later success`() {
        val plugin = plugin()
        assertFalse(plugin.tryHook("X") { throw NoSuchMethodException() })
        plugin.failedHooks.add("Y")
        assertTrue(plugin.tryHook("X") {})
        assertEquals(setOf("Y"), plugin.failedHooks.toSet())
    }

    @Test
    fun `telemetry row recovers when discovery succeeds after a stale entry`() {
        val plugin = plugin()
        fun state() = FeatureStatus.stateOf(
            "keyflux_block_telemetry", true, plugin.failedHooks, emptySet(), -1L
        )

        assertFalse(TelemetryHooker.hookMethods(plugin, loader, setOf("Lgone/Away;->l(Ljava/lang/Runnable;)V")))
        assertEquals(FeatureStatus.State.NO_HOOK, state())

        assertTrue(TelemetryHooker.hookMethods(plugin, loader, setOf(dispatcher)))
        assertEquals(FeatureStatus.State.ON, state())
    }

    @Test
    fun `a KeyFlux update repeats only the searches that found nothing`() {
        val cache = cacheOf(module = BuildConfig.VERSION_CODE - 1)
        start(cache)
        assertFalse("SP_KEY_CLIP_TRIM" in cache)
        assertFalse("SP_KEY_CRONET_CLASSES" in cache)
        assertEquals(retention, cache["SP_KEY_CLIP_RETENTION"])
        assertEquals(setOf(dispatcher), cache["SP_KEY_TELEMETRY_METHODS"])
    }

    @Test
    fun `without an update an empty search is not repeated on every start`() {
        val cache = cacheOf(module = BuildConfig.VERSION_CODE)
        start(cache)
        assertEquals("", cache["SP_KEY_CLIP_TRIM"])
        assertEquals(emptySet<String>(), cache["SP_KEY_CRONET_CLASSES"])
    }

    // 1.2.1 kept what 1.2.0 had not found, under its own version code.
    @Test
    fun `caches written up to 1 dot 2 dot 1 are searched again in full`() {
        for (module in listOf(12, 13)) {
            val cache = cacheOf(module, schema = 5)
            start(cache)
            assertEquals(
                setOf("SP_KEY_VERSION", "SP_KEY_MODULE_VERSION", "SP_KEY_CACHE_SCHEMA"),
                cache.keys
            )
        }
    }

    @Test
    fun `clipboard rows follow the hooks that startup put in place`() {
        fun PluginEntry.row(key: String) =
            FeatureStatus.stateOf(key, true, failedHooks, emptySet(), -1L, clipSize = 10)

        // Like lite_release: the time limit is there, the list loader is not.
        val lite = start(cacheOf(module = BuildConfig.VERSION_CODE))
        assertEquals(FeatureStatus.State.PARTIAL, lite.row("keyflux_clip_size"))
        assertEquals(FeatureStatus.State.ON, lite.row("keyflux_clip_days"))

        val noLimit = start(cacheOf(module = BuildConfig.VERSION_CODE).apply { put("SP_KEY_CLIP_RETENTION", "") })
        assertEquals(FeatureStatus.State.PARTIAL, noLimit.row("keyflux_clip_days"))
    }

    // One test, in order: NetworkBlocker keeps its engine count per process.
    @Test
    fun `cronet reports coverage only once a method is hooked and counts blocks`() {
        val plugin = plugin()
        assertFalse(NetworkBlocker.hookCronet(plugin, loader, emptySet()))
        assertFalse(NetworkBlocker.hookCronet(plugin, loader, setOf("gone.Away", EmptyEngine::class.java.name)))

        // An engine the search missed is covered once its builder returns it, and
        // a later search that finds nothing does not change that.
        fun stage() = plugin.health.snapshot().single { it.id == "Cronet" }.stage
        NetworkBlocker.hookFoundEngines(plugin, loader, emptySet(), DiscoverySource.DEXKIT)
        assertEquals(HookStage.MISSING, stage())
        NetworkBlocker.hookFoundEngines(plugin, loader, setOf("gone.Away"), DiscoverySource.CACHE)
        assertEquals(HookStage.FAILED, stage())
        NetworkBlocker.hook(plugin, loader)
        hookers.getValue("CronetBuilder#${CronetEngine.Builder::class.java.name}#build")
            .intercept(fake<XposedInterface.Chain> { _, method, _ ->
                if (method.name == "proceed") CronetEngine() else null
            })
        assertEquals(HookStage.INSTALLED, stage())
        NetworkBlocker.hookFoundEngines(plugin, loader, emptySet(), DiscoverySource.DEXKIT)
        assertEquals(HookStage.INSTALLED, stage())

        val engine = setOf(Engine::class.java.name)
        assertTrue(NetworkBlocker.hookCronet(plugin, loader, engine))
        // Already hooked, for example by a builder hook: still covered.
        assertTrue(NetworkBlocker.hookCronet(plugin, loader, engine))

        plugin.prefs.prefsMap["keyflux_airplane_mode"] = true
        val hooker = hookers.entries.single { it.key.startsWith("Cronet#${Engine::class.java.name}#") }.value
        var requested: Any? = null
        fun request(url: String) = hooker.intercept(fake<XposedInterface.Chain> { _, method, args ->
            when (method.name) {
                "getArgs" -> listOf(url)
                "proceed" -> { requested = (args?.get(0) as? Array<*>)?.get(0) ?: url; requested }
                else -> null
            }
        })

        request("http://127.0.0.1:8080/")
        assertEquals("http://127.0.0.1:8080/", requested)
        assertEquals(0L, plugin.health.snapshot().single { it.id == "Cronet" }.effects)

        request("https://example.com/")
        assertEquals(NetworkBlocker.BLOCKED_URL, requested)
        val stat = plugin.health.snapshot().single { it.id == "Cronet" }
        assertEquals(2L, stat.hits)
        assertEquals(1L, stat.effects)
        assertEquals(HookStage.VERIFIED, stat.stage)
    }
}
