package com.keyflux

import android.content.Context
import com.keyflux.config.FeatureStatus
import com.keyflux.hooks.gboard.ClipboardListHooks
import com.keyflux.hooks.gboard.NetworkBlocker
import com.keyflux.hooks.gboard.TelemetryHooker
import com.keyflux.util.HookHealthTracker.HookStage
import io.github.libxposed.api.XposedInterface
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

    // One test, in order: NetworkBlocker keeps its engine count per process.
    @Test
    fun `cronet reports coverage only once a method is hooked and counts blocks`() {
        val plugin = plugin()
        assertFalse(NetworkBlocker.hookCronet(plugin, loader, emptySet()))
        assertFalse(NetworkBlocker.hookCronet(plugin, loader, setOf("gone.Away", EmptyEngine::class.java.name)))

        val engine = setOf(Engine::class.java.name)
        assertTrue(NetworkBlocker.hookCronet(plugin, loader, engine))
        // Already hooked, for example by a builder hook: still covered.
        assertTrue(NetworkBlocker.hookCronet(plugin, loader, engine))

        plugin.prefs.prefsMap["keyflux_airplane_mode"] = true
        val hooker = hookers.entries.single { it.key.startsWith("Cronet#") }.value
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
