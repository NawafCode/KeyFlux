package com.keyflux.hooks.gboard

import com.keyflux.PluginEntry
import org.luckypray.dexkit.wrap.DexMethod

// Hooks Gboard's config reader. Every flag lookup that belongs to a KeyFlux
// toggle gets its value replaced before the method returns.
//
// The method is hooked by its full DexKit signature; some builds take
// parameters for ReadConfig, so name-only lookup is not enough.
object FlagsManager {

    fun hook(plugin: PluginEntry, classLoader: ClassLoader, dexMethod: DexMethod): Boolean {
        val tag = "${dexMethod.className}#${dexMethod.name}"
        plugin.log("hooking ReadConfig: $tag")

        return try {
            val method = dexMethod.getMethodInstance(classLoader)
            plugin.hookMethod("ReadConfig", method) { chain ->
                plugin.health.recordHit("ReadConfig")
                val forced = try {
                    // instance calls carry the flag in `this`, static ones as arg 0
                    val source = chain.thisObject ?: chain.args.firstOrNull()
                    val name = source?.let { plugin.flagsOverride.getFlagName(it) }
                    if (name != null) {
                        plugin.flagsOverride.evaluateFlagOverride(name)?.also {
                            plugin.health.recordEffect("ReadConfig")
                            plugin.log("flag $name -> $it")
                        }
                    } else null
                } catch (t: Throwable) {
                    plugin.log("flag override failed: ${t.message}")
                    null
                }
                forced ?: chain.proceed()
            }
            true
        } catch (t: Throwable) {
            plugin.logAlways("ReadConfig hook failed ($tag): ${t.message}")
            plugin.health.markFailed("ReadConfig", reason = t.message.orEmpty())
            false
        }
    }
}
