package com.keyflux

import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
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
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    try {
                        // instance calls carry the flag in `this`, static ones as arg 0
                        val source = param.thisObject ?: param.args?.firstOrNull() ?: return
                        val name = plugin.flagsOverride.getFlagName(source) ?: return
                        val forced = plugin.flagsOverride.evaluateFlagOverride(name) ?: return

                        param.result = forced
                        plugin.log("flag $name -> $forced")
                    } catch (t: Throwable) {
                        plugin.log("flag override failed: ${t.message}")
                    }
                }
            })
            true
        } catch (t: Throwable) {
            plugin.logAlways("ReadConfig hook failed ($tag): ${t.message}")
            false
        }
    }
}
