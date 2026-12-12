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

// Airplane mode: block Java sockets, NIO channels, URL connections, and Cronet
// requests inside the keyboard process while leaving loopback open.
//
// Cronet uses native sockets inside libintegrated_shared_object.so, so Java
// socket hooks alone miss it. Rewriting Cronet request URLs to a dead loopback
// port lets Cronet fail cleanly through the caller's own error callback.
object NetworkBlocker {

    const val PREF_KEY = "keyflux_airplane_mode"
    const val BLOCKED_URL = "http://127.0.0.1:1/"

    fun isLocalhost(host: String?): Boolean {
        if (host.isNullOrEmpty()) return false
        return host == "localhost" || host == "127.0.0.1" || host == "::1" ||
            host == "0.0.0.0" || host.endsWith(".localhost")
    }

    fun shouldBlock(host: String?): Boolean = !isLocalhost(host)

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

        plugin.tryHook("AirplaneMode#URL.openConnection") {
            XposedHelpers.findAndHookMethod("java.net.URL", classLoader, "openConnection",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) =
                        block((param.thisObject as? URL)?.host)
                })
        }

        plugin.tryHook("AirplaneMode#URL.openConnection(Proxy)") {
            XposedHelpers.findAndHookMethod("java.net.URL", classLoader, "openConnection",
                Proxy::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) =
                        block((param.thisObject as? URL)?.host)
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
        // Optional because SocketChannel itself is abstract and the impl name is internal.
        try {
            val impl = XposedHelpers.findClass("sun.nio.ch.SocketChannelImpl", classLoader)
            val connect = impl.getDeclaredMethod("connect", SocketAddress::class.java)
            if (!Modifier.isAbstract(connect.modifiers)) {
                XposedBridge.hookMethod(connect, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) =
                        block(hostOf(param.args.firstOrNull()))
                })
            }
        } catch (t: Throwable) {
            plugin.log("SocketChannelImpl hook skipped: ${t.message}")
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
            if (clazz.isInterface) continue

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
                                    val host = (param.args.firstOrNull() as? URL)?.host
                                    if (!shouldBlock(host)) return
                                    plugin.log("airplane: blocked cronet openConnection $host")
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
        }
        if (hooked > 0) plugin.log("cronet hooked: $hooked methods")
    }
}
