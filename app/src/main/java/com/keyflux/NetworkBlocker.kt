package com.keyflux

import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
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

// Airplane mode: block Java sockets, NIO channels, URL connections, and Cronet
// requests inside the keyboard process while leaving loopback open.
//
// Cronet uses native sockets inside libintegrated_shared_object.so, so Java
// socket hooks alone miss it. Rewriting Cronet request URLs to a dead loopback
// port lets Cronet fail cleanly through the caller's own error callback.
object NetworkBlocker {

    const val PREF_KEY = "keyflux_airplane_mode"
    const val BLOCKED_URL = "http://127.0.0.1:1/"

    private val LOCAL_PROTOCOLS = setOf("file", "jar", "data", "content", "android.resource")

    // Tracks runtime engine classes already hooked (including GMS CronetDynamite
    // and Android 14+ Mainline HttpEngine loaded outside Gboard's APK).
    private val hookedEngines: MutableSet<Class<*>> =
        Collections.newSetFromMap(ConcurrentHashMap<Class<*>, Boolean>())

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
        fun block(host: String?) {
            if (!plugin.prefs.airplaneMode) return
            if (!shouldBlock(host)) return
            plugin.log("airplane: blocked $host")
            throw IOException("KeyFlux airplane mode")
        }

        fun blockUrl(url: URL?) {
            if (!plugin.prefs.airplaneMode) return
            if (!shouldBlockUrl(url)) return
            plugin.log("airplane: blocked ${url?.host}")
            throw IOException("KeyFlux airplane mode")
        }

        plugin.tryHook("AirplaneMode#URL.openConnection") {
            XposedHelpers.findAndHookMethod("java.net.URL", classLoader, "openConnection",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) =
                        blockUrl(param.thisObject as? URL)
                })
        }

        plugin.tryHook("AirplaneMode#URL.openConnection(Proxy)") {
            XposedHelpers.findAndHookMethod("java.net.URL", classLoader, "openConnection",
                Proxy::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) =
                        blockUrl(param.thisObject as? URL)
                })
        }

        plugin.tryHook("AirplaneMode#Socket.connect") {
            XposedHelpers.findAndHookMethod("java.net.Socket", classLoader, "connect",
                SocketAddress::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) =
                        block(hostOf(param.args.firstOrNull()))
                })
        }

        plugin.tryHook("AirplaneMode#Socket.connect(timeout)") {
            XposedHelpers.findAndHookMethod("java.net.Socket", classLoader, "connect",
                SocketAddress::class.java, Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) =
                        block(hostOf(param.args.firstOrNull()))
                })
        }

        // OkHttp / gRPC NIO paths use SocketChannelImpl rather than plain Sockets.
        // Android 7+ uses sun.nio.ch.SocketChannelImpl, older builds use java.nio.
        for (implName in listOf("sun.nio.ch.SocketChannelImpl", "java.nio.SocketChannelImpl")) {
            try {
                val impl = XposedHelpers.findClass(implName, classLoader)
                val connect = impl.getDeclaredMethod("connect", SocketAddress::class.java)
                if (!Modifier.isAbstract(connect.modifiers)) {
                    XposedBridge.hookMethod(connect, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) =
                            block(hostOf(param.args.firstOrNull()))
                    })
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
                XposedHelpers.findClass(builderName, classLoader)
            } catch (t: Throwable) {
                continue
            }
            for (method in clazz.declaredMethods) {
                if (method.name !in methods || method.parameterTypes.isNotEmpty()) continue
                if (Modifier.isAbstract(method.modifiers)) continue
                try {
                    XposedBridge.hookMethod(method, object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val engine = param.result ?: return
                            hookEngineHierarchy(plugin, engine.javaClass)
                        }
                    })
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

    internal fun hookCronet(plugin: PluginEntry, classLoader: ClassLoader, classNames: Set<String>) {
        var hooked = 0
        for (name in classNames) {
            val clazz = try {
                XposedHelpers.findClass(name, classLoader)
            } catch (t: Throwable) {
                continue
            }
            hooked += hookEngineHierarchy(plugin, clazz)
        }
        if (hooked > 0) plugin.log("cronet hooked: $hooked methods")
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
        return hooked
    }

    private fun hookEngineClass(plugin: PluginEntry, clazz: Class<*>): Int {
        var hooked = 0
        for (method in clazz.declaredMethods) {
            if (Modifier.isAbstract(method.modifiers)) continue
            val params = method.parameterTypes
            when (method.name) {
                "newUrlRequestBuilder", "newBidirectionalStreamBuilder" -> {
                    if (params.isEmpty() || params[0] != String::class.java) continue
                    try {
                        XposedBridge.hookMethod(method, object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                if (!plugin.prefs.airplaneMode) return
                                val url = param.args.firstOrNull() as? String ?: return
                                val host = hostOfUrl(url)
                                if (!shouldBlock(host)) return
                                plugin.log("airplane: blocked cronet ${host ?: "unknown"}")
                                param.args[0] = BLOCKED_URL
                            }
                        })
                        hooked++
                    } catch (t: Throwable) {
                        plugin.log("cronet hook ${clazz.name}#${method.name}: ${t.message}")
                    }
                }
                "openConnection" -> {
                    if (params.isEmpty() || params[0] != URL::class.java) continue
                    try {
                        XposedBridge.hookMethod(method, object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                if (!plugin.prefs.airplaneMode) return
                                val target = param.args.firstOrNull() as? URL
                                if (!shouldBlockUrl(target)) return
                                plugin.log("airplane: blocked cronet openConnection ${target?.host}")
                                throw IOException("KeyFlux airplane mode")
                            }
                        })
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
