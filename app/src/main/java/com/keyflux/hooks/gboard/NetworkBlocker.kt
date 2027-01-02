package com.keyflux.hooks.gboard

import com.keyflux.PluginEntry
import com.keyflux.util.HookHealthTracker.DiscoverySource
import com.keyflux.util.Reflect
import io.github.libxposed.api.XposedInterface
import org.luckypray.dexkit.DexKitBridge
import java.io.IOException
import java.lang.reflect.Modifier
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketAddress
import java.net.URI
import java.net.URL
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

// Airplane mode: block Java sockets, NIO channels, URL connections, and Cronet
// requests inside the keyboard process while leaving loopback open.
//
// Throwing hooks use ExceptionMode.PASSTHROUGH so libxposed propagates our
// IOException instead of swallowing it under protective mode. Cronet uses
// native sockets, so its request URLs are rewritten to a dead loopback port.
object NetworkBlocker {

    const val PREF_KEY = "keyflux_airplane_mode"
    const val BLOCKED_URL = "http://127.0.0.1:1/"

    private val LOCAL_PROTOCOLS = setOf("file", "jar", "data", "content", "android.resource")

    // Tracks runtime engine classes already hooked (including GMS CronetDynamite
    // and Android 14+ Mainline HttpEngine loaded outside Gboard's APK).
    private val hookedEngines: MutableSet<Class<*>> =
        Collections.newSetFromMap(ConcurrentHashMap<Class<*>, Boolean>())

    // Engine methods hooked so far. hookedEngines also holds classes that had
    // nothing to hook, so it cannot answer whether Cronet is covered.
    private val hookedEngineMethods = AtomicInteger(0)

    fun isLocalhost(host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        val h = host.trim().trimStart('[').trimEnd(']').trimEnd('.').lowercase()
        if (h == "localhost" || h.endsWith(".localhost")) return true
        if (h == "::1" || h == "0:0:0:0:0:0:0:1") return true
        return isIpv4Loopback(h)
    }

    private fun isIpv4Loopback(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4 || parts[0] != "127") return false
        return parts.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true }
    }

    fun shouldBlock(host: String?): Boolean = !isLocalhost(host)

    // Non-network URL schemes (file:, jar:, content:) have an empty host and
    // must stay open even while Airplane Mode is enabled.
    fun shouldBlockUrl(url: URL?): Boolean {
        val protocol = url?.protocol?.lowercase()
        if (protocol != null && protocol in LOCAL_PROTOCOLS) return false
        return shouldBlock(url?.host)
    }

    fun hostOfUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return try {
            URI(url).host
        } catch (t: Throwable) {
            null
        }
    }

    private fun hostOf(address: Any?): String? = (address as? InetSocketAddress)?.hostString

    fun hook(plugin: PluginEntry, classLoader: ClassLoader) {
        val passthrough = XposedInterface.ExceptionMode.PASSTHROUGH

        fun checkBlockHost(address: Any?) {
            plugin.health.recordHit("NetworkBlocker")
            val blocked = try {
                val host = hostOf(address)
                if (plugin.prefs.airplaneMode && shouldBlock(host)) host else null
            } catch (t: Throwable) {
                plugin.log("airplane check failed: ${t.message}")
                null
            }
            if (blocked != null) {
                plugin.health.recordEffect("NetworkBlocker")
                plugin.log("airplane: blocked $blocked")
                throw IOException("KeyFlux airplane mode")
            }
        }

        fun checkBlockUrl(url: URL?) {
            plugin.health.recordHit("NetworkBlocker")
            val blocked = try {
                plugin.prefs.airplaneMode && shouldBlockUrl(url)
            } catch (t: Throwable) {
                plugin.log("airplane url check failed: ${t.message}")
                false
            }
            if (blocked) {
                plugin.health.recordEffect("NetworkBlocker")
                plugin.log("airplane: blocked ${url?.host}")
                throw IOException("KeyFlux airplane mode")
            }
        }

        plugin.tryHook("AirplaneMode#URL.openConnection") {
            plugin.hookMethod(
                "AirplaneMode#URL.openConnection",
                "java.net.URL",
                classLoader,
                "openConnection",
                mode = passthrough
            ) { chain ->
                checkBlockUrl(chain.thisObject as? URL)
                chain.proceed()
            }
        }

        plugin.tryHook("AirplaneMode#URL.openConnection(Proxy)") {
            plugin.hookMethod(
                "AirplaneMode#URL.openConnection(Proxy)",
                "java.net.URL",
                classLoader,
                "openConnection",
                Proxy::class.java,
                mode = passthrough
            ) { chain ->
                checkBlockUrl(chain.thisObject as? URL)
                chain.proceed()
            }
        }

        plugin.tryHook("AirplaneMode#Socket.connect") {
            plugin.hookMethod(
                "AirplaneMode#Socket.connect",
                "java.net.Socket",
                classLoader,
                "connect",
                SocketAddress::class.java,
                mode = passthrough
            ) { chain ->
                checkBlockHost(chain.args.firstOrNull())
                chain.proceed()
            }
        }

        plugin.tryHook("AirplaneMode#Socket.connect(timeout)") {
            plugin.hookMethod(
                "AirplaneMode#Socket.connect(timeout)",
                "java.net.Socket",
                classLoader,
                "connect",
                SocketAddress::class.java,
                Int::class.javaPrimitiveType!!,
                mode = passthrough
            ) { chain ->
                checkBlockHost(chain.args.firstOrNull())
                chain.proceed()
            }
        }

        // OkHttp / gRPC NIO paths use SocketChannelImpl rather than plain Sockets.
        // Android 7+ uses sun.nio.ch.SocketChannelImpl, older builds use java.nio.
        for (implName in listOf("sun.nio.ch.SocketChannelImpl", "java.nio.SocketChannelImpl")) {
            try {
                val impl = Reflect.findClass(implName, classLoader)
                val connect = impl.getDeclaredMethod("connect", SocketAddress::class.java)
                if (!Modifier.isAbstract(connect.modifiers)) {
                    plugin.hookMethod(
                        "AirplaneMode#SocketChannelImpl.connect",
                        connect,
                        mode = passthrough
                    ) { chain ->
                        checkBlockHost(chain.args.firstOrNull())
                        chain.proceed()
                    }
                    break
                }
            } catch (t: Throwable) {
                plugin.log("$implName hook skipped: ${t.message}")
            }
        }

        // Hook Cronet and Android 14+ HttpEngine builders so engines loaded from
        // GMS Dynamite APKs or /apex/com.android.tethering are hooked as soon as
        // they are constructed, regardless of which ClassLoader loaded them.
        hookEngineBuilders(plugin, classLoader)
    }

    private fun hookEngineBuilders(plugin: PluginEntry, classLoader: ClassLoader) {
        val builders = listOf(
            "org.chromium.net.CronetEngine\$Builder" to listOf("build", "buildExperimental"),
            "org.chromium.net.ExperimentalCronetEngine\$Builder" to listOf("build"),
            "android.net.http.HttpEngine\$Builder" to listOf("build")
        )
        for ((builderName, methods) in builders) {
            val clazz = try {
                Reflect.findClass(builderName, classLoader)
            } catch (t: Throwable) {
                continue
            }
            for (method in clazz.declaredMethods) {
                if (method.name !in methods || method.parameterTypes.isNotEmpty()) continue
                if (Modifier.isAbstract(method.modifiers)) continue
                try {
                    plugin.hookMethod("CronetBuilder#$builderName#${method.name}", method) { chain ->
                        val engine = chain.proceed()
                        if (engine != null) {
                            try {
                                if (hookEngineHierarchy(plugin, engine.javaClass) > 0) {
                                    plugin.health.markInstalled("Cronet", DiscoverySource.API, engine.javaClass.name)
                                }
                            } catch (t: Throwable) {
                                plugin.log("cronet runtime hook failed: ${t.message}")
                            }
                        }
                        engine
                    }
                } catch (t: Throwable) {
                    plugin.log("builder hook $builderName#${method.name}: ${t.message}")
                }
            }
        }
    }

    // Finds concrete CronetEngine subclasses in the shared DexKit pass so
    // native Cronet traffic is blocked alongside Java sockets.
    internal fun discoverCronet(bridge: DexKitBridge, log: (String) -> Unit): Set<String> {
        val classes = LinkedHashSet<String>()
        for (methodName in listOf("newUrlRequestBuilder", "newBidirectionalStreamBuilder")) {
            val found = try {
                bridge.findMethod { matcher { name(methodName) } }
            } catch (t: Throwable) {
                log("cronet discovery ($methodName) failed: ${t.message}")
                emptyList()
            }
            for (m in found) classes.add(m.className)
        }
        if (classes.isNotEmpty()) log("cronet engines found: ${classes.size}")
        return classes
    }

    // Hooks what a search found and reports whether Cronet is covered. An empty or
    // outdated search is no failure once a builder hook has covered the engine.
    internal fun hookFoundEngines(
        plugin: PluginEntry,
        classLoader: ClassLoader,
        classNames: Set<String>,
        source: DiscoverySource
    ) {
        val detail = classNames.joinToString(",")
        when {
            hookCronet(plugin, classLoader, classNames) -> plugin.health.markInstalled("Cronet", source, detail)
            classNames.isEmpty() -> plugin.health.markMissing("Cronet", source)
            else -> plugin.health.markFailed("Cronet", source, detail)
        }
    }

    // True when Cronet is covered, including engines a builder hook got to first.
    internal fun hookCronet(plugin: PluginEntry, classLoader: ClassLoader, classNames: Set<String>): Boolean {
        var hooked = 0
        for (name in classNames) {
            val clazz = try {
                Reflect.findClass(name, classLoader)
            } catch (t: Throwable) {
                continue
            }
            hooked += hookEngineHierarchy(plugin, clazz)
        }
        if (hooked > 0) plugin.log("cronet hooked: $hooked methods")
        return hookedEngineMethods.get() > 0
    }

    internal fun hookEngineHierarchy(plugin: PluginEntry, startClass: Class<*>): Int {
        var hooked = 0
        var clazz: Class<*>? = startClass
        while (clazz != null && clazz != Any::class.java) {
            if (!clazz.isInterface && hookedEngines.add(clazz)) {
                val added = hookEngineClass(plugin, clazz)
                hooked += added
                if (added > 0) plugin.log("cronet runtime hooked: ${clazz.name} ($added methods)")
            }
            clazz = clazz.superclass
        }
        hookedEngineMethods.addAndGet(hooked)
        return hooked
    }

    private fun hookEngineClass(plugin: PluginEntry, clazz: Class<*>): Int {
        var hooked = 0
        val passthrough = XposedInterface.ExceptionMode.PASSTHROUGH
        for (method in clazz.declaredMethods) {
            if (Modifier.isAbstract(method.modifiers)) continue
            val params = method.parameterTypes
            val id = "Cronet#${clazz.name}#${method.name}/${params.size}"
            when (method.name) {
                "newUrlRequestBuilder", "newBidirectionalStreamBuilder" -> {
                    if (params.isEmpty() || params[0] != String::class.java) continue
                    try {
                        plugin.hookMethod(id, method) { chain ->
                            plugin.health.recordHit("Cronet")
                            if (plugin.prefs.airplaneMode) {
                                val url = chain.args.firstOrNull() as? String
                                val host = hostOfUrl(url)
                                if (url != null && shouldBlock(host)) {
                                    plugin.health.recordEffect("Cronet")
                                    plugin.log("airplane: blocked cronet ${host ?: "unknown"}")
                                    val rewritten = chain.args.toTypedArray()
                                    rewritten[0] = BLOCKED_URL
                                    return@hookMethod chain.proceed(rewritten)
                                }
                            }
                            chain.proceed()
                        }
                        hooked++
                    } catch (t: Throwable) {
                        plugin.log("cronet hook ${clazz.name}#${method.name}: ${t.message}")
                    }
                }
                "openConnection" -> {
                    if (params.isEmpty() || params[0] != URL::class.java) continue
                    try {
                        plugin.hookMethod(id, method, mode = passthrough) { chain ->
                            plugin.health.recordHit("Cronet")
                            val target = chain.args.firstOrNull() as? URL
                            val blocked = try {
                                plugin.prefs.airplaneMode && shouldBlockUrl(target)
                            } catch (t: Throwable) {
                                plugin.log("cronet openConnection check: ${t.message}")
                                false
                            }
                            if (blocked) {
                                plugin.health.recordEffect("Cronet")
                                plugin.log("airplane: blocked cronet openConnection ${target?.host}")
                                throw IOException("KeyFlux airplane mode")
                            }
                            chain.proceed()
                        }
                        hooked++
                    } catch (t: Throwable) {
                        plugin.log("cronet openConnection hook ${clazz.name}: ${t.message}")
                    }
                }
            }
        }
        return hooked
    }
}
