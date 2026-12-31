package com.keyflux.hooks.gboard

import com.keyflux.PluginEntry
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.wrap.DexMethod

// Telemetry: drop clearcut log events before they leave Gboard.
//
// The adapter is obfuscated, but every log method funnels into a void
// (Runnable)->void dispatcher referencing the source-name string. Discovery
// runs inside the shared DexKit pass and is cached per Gboard version.
object TelemetryHooker {

    const val PREF_KEY = "keyflux_block_telemetry"

    private const val MARKER = "com/google/android/libraries/inputmethod/metrics/clearcut/BaseClearcutAdapter"

    internal fun discover(bridge: DexKitBridge, log: (String) -> Unit): Set<String> {
        val methods = try {
            bridge.findMethod {
                matcher {
                    usingStrings(MARKER)
                    paramTypes("java.lang.Runnable")
                    returnType("void")
                }
            }
        } catch (t: Throwable) {
            log("telemetry discovery failed: ${t.message}")
            emptyList()
        }
        val out = LinkedHashSet<String>()
        for (m in methods) {
            try {
                out.add(m.toDexMethod().serialize())
            } catch (t: Throwable) {
                log("telemetry toDexMethod failed: ${t.message}")
            }
        }
        return out
    }

    internal fun hookMethods(plugin: PluginEntry, classLoader: ClassLoader, serialized: Set<String>): Boolean {
        var hooked = 0
        for (sig in serialized) {
            val method = try {
                DexMethod(sig).getMethodInstance(classLoader)
            } catch (t: Throwable) {
                plugin.logAlways("telemetry resolve failed: ${t.message}")
                null
            } ?: continue
            if (method.returnType != Void.TYPE) continue

            val tag = "TelemetryHooker#${method.declaringClass.name}#${method.name}"
            plugin.tryHook(tag) {
                plugin.hookMethod(tag, method) { chain ->
                    plugin.health.recordHit("TelemetryHooker")
                    if (plugin.prefs.blockTelemetry) {
                        plugin.health.recordEffect("TelemetryHooker")
                        plugin.log("telemetry dropped")
                        null
                    } else {
                        chain.proceed()
                    }
                }
                hooked++
                plugin.log("telemetry hooked: ${method.declaringClass.name}#${method.name}")
            }
        }
        if (hooked == 0) {
            plugin.logAlways("telemetry: no dispatcher for $MARKER")
            plugin.failedHooks.add("TelemetryHooker")
            return false
        }
        plugin.failedHooks.remove("TelemetryHooker")
        return true
    }
}
