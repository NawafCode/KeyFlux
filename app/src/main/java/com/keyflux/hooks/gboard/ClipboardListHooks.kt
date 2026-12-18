package com.keyflux.hooks.gboard

import android.content.Context
import android.database.Cursor
import com.keyflux.PluginEntry
import com.keyflux.util.Reflect
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.wrap.DexMethod
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean

// DexKit-discovered hooks for Gboard's internal clipboard retention helper,
// unified clip list loader (overriding hardcoded 5-unpinned / 100-total caps),
// and live ClipboardAdapter trim.
internal object ClipboardListHooks {

    private const val RETENTION_MARKER = "getUnpinnedItemTimeLimitInMilliSeconds"
    private const val CLIPBOARD_KEYBOARD = "com.google.android.apps.inputmethod.libs.clipboard.ClipboardKeyboard"

    private val listHookedFlag = AtomicBoolean(false)
    val listHooked: Boolean get() = listHookedFlag.get()

    private class ClipItemMeta(
        val recentHeader: Any,
        val pinnedHeader: Any,
        val promoHeader: Any,
        val instantField: Field?
    ) {
        fun timestampOf(item: Any?): Any? =
            if (item == null || instantField == null) null else try {
                instantField.get(item)
            } catch (_: Throwable) {
                null
            }
    }

    @Volatile
    private var clipItemMeta: ClipItemMeta? = null

    fun findRetentionMethodInDex(bridge: DexKitBridge, log: (String) -> Unit): String? {
        val found = try {
            bridge.findMethod {
                matcher {
                    usingStrings(RETENTION_MARKER)
                    returnType("long")
                }
            }
        } catch (t: Throwable) {
            log("retention method scan failed: ${t.message}")
            emptyList()
        }
        val hit = found.firstOrNull() ?: return null
        return try {
            hit.toDexMethod().serialize().also { log("retention limit method: $it") }
        } catch (_: Throwable) {
            null
        }
    }

    fun hookRetentionLimit(plugin: PluginEntry, classLoader: ClassLoader, serialized: String?) {
        if (serialized.isNullOrEmpty()) return
        val method = try {
            DexMethod(serialized).getMethodInstance(classLoader)
        } catch (t: Throwable) {
            plugin.log("retention limit resolve failed: ${t.message}")
            return
        }
        if (method.returnType != Long::class.javaPrimitiveType) return
        plugin.tryHook("ClipboardRetentionLimit") {
            plugin.hookMethod("ClipboardRetentionLimit", method) {
                ClipboardQueryRewriter.resolveRetentionLimitMillis(
                    plugin.prefs.clipboardTextTime,
                    System.currentTimeMillis()
                )
            }
            plugin.log("retention limit hooked: ${method.declaringClass.name}#${method.name}")
        }
        hookClipListLoader(plugin, method.declaringClass)
    }

    private fun resolveClipItemMeta(clipItemClass: Class<*>): ClipItemMeta? {
        val staticHeaders = clipItemClass.declaredFields.mapNotNull { f ->
            if (!Modifier.isStatic(f.modifiers) || f.type != clipItemClass) return@mapNotNull null
            f.isAccessible = true
            try {
                f.get(null)
            } catch (_: Throwable) {
                null
            }
        }
        if (staticHeaders.size < 3) return null

        var byType: Map<Int, Any>? = null
        for (m in clipItemClass.declaredMethods) {
            if (Modifier.isStatic(m.modifiers) || m.parameterTypes.isNotEmpty()) continue
            if (m.returnType != Int::class.javaPrimitiveType) continue
            m.isAccessible = true
            val mapped = HashMap<Int, Any>()
            for (hdr in staticHeaders) {
                val v = try {
                    m.invoke(hdr) as? Int
                } catch (_: Throwable) {
                    null
                } ?: continue
                if (v in 1..3) mapped[v] = hdr
            }
            if (mapped.size == 3) {
                byType = mapped
                break
            }
        }
        val headers = byType ?: return null

        val instantField = clipItemClass.declaredFields.firstOrNull { f ->
            !Modifier.isStatic(f.modifiers) && f.type.simpleName == "Instant"
        }?.apply { isAccessible = true }

        return ClipItemMeta(headers[1]!!, headers[2]!!, headers[3]!!, instantField)
    }

    private fun hookClipListLoader(plugin: PluginEntry, utilsClass: Class<*>) {
        if (listHookedFlag.get()) return
        val methods = utilsClass.declaredMethods.filter { Modifier.isStatic(it.modifiers) }
        val loadMethod = methods.firstOrNull { m ->
            val p = m.parameterTypes
            p.size == 2 && p[0] == Context::class.java && p[1] == Boolean::class.javaPrimitiveType &&
                List::class.java.isAssignableFrom(m.returnType)
        } ?: return
        val queryMethod = methods.firstOrNull { m ->
            val p = m.parameterTypes
            p.size == 4 && p[0] == Context::class.java && p[1] == String::class.java &&
                p[2] == Array<String>::class.java && p[3] == String::class.java
        } ?: return
        val fromCursorMethod = methods.firstOrNull { m ->
            val p = m.parameterTypes
            p.size == 2 && p[0] == Context::class.java && p[1] == Cursor::class.java
        } ?: return
        val copyOfMethod = loadMethod.returnType.declaredMethods.firstOrNull { m ->
            Modifier.isStatic(m.modifiers) && m.parameterTypes.size == 1 &&
                m.parameterTypes[0] == Collection::class.java &&
                loadMethod.returnType.isAssignableFrom(m.returnType)
        } ?: return

        val meta = resolveClipItemMeta(fromCursorMethod.returnType) ?: return
        clipItemMeta = meta
        queryMethod.isAccessible = true
        copyOfMethod.isAccessible = true

        plugin.tryHook("ClipboardListLoader") {
            plugin.hookMethod("ClipboardListLoader", loadMethod) { chain ->
                val ctx = chain.args.getOrNull(0) as? Context
                val includeHeaders = chain.args.getOrNull(1) as? Boolean
                if (ctx != null && includeHeaders != null) {
                    try {
                        val now = System.currentTimeMillis()
                        val clipTime = plugin.prefs.clipboardTextTime
                        val minTime = if (clipTime < 0L) 0L else maxOf(0L, now - clipTime)
                        val unpinned = queryMethod.invoke(
                            null, ctx,
                            "(item_type & 1) = 0 AND (item_type & 2) = 0 AND timestamp >= ?",
                            arrayOf(minTime.toString()),
                            "timestamp DESC"
                        ) as? List<*>
                        val pinned = queryMethod.invoke(
                            null, ctx, "(item_type & 1) != 0", null, "timestamp DESC"
                        ) as? List<*>
                        val promo = queryMethod.invoke(
                            null, ctx, "(item_type & 1) = 0 AND (item_type & 2) != 0", null, "timestamp DESC"
                        ) as? List<*>

                        if (unpinned != null && pinned != null && promo != null) {
                            @Suppress("UNCHECKED_CAST")
                            val built = ClipboardQueryRewriter.buildClipList(
                                unpinned = unpinned as List<Any>,
                                pinned = pinned as List<Any>,
                                promo = promo as List<Any>,
                                clipSize = plugin.prefs.clipboardTextSize,
                                includeHeaders = includeHeaders,
                                recentHeader = meta.recentHeader,
                                pinnedHeader = meta.pinnedHeader,
                                promoHeader = meta.promoHeader,
                                timestampOf = meta::timestampOf
                            )
                            val copied = copyOfMethod.invoke(null, built)
                            if (copied != null) return@hookMethod copied
                        }
                    } catch (t: Throwable) {
                        plugin.log("clip list loader fallback: ${t.message}")
                    }
                }
                chain.proceed()
            }
            listHookedFlag.set(true)
            plugin.log("clip list loader hooked: ${utilsClass.name}#${loadMethod.name}")
        }
    }

    fun findAdapterTrimMethodInDex(bridge: DexKitBridge, log: (String) -> Unit): String? {
        val found = try {
            bridge.findMethod {
                matcher {
                    declaredClass {
                        addFieldForType(CLIPBOARD_KEYBOARD)
                    }
                    returnType("void")
                    paramCount(0)
                    addInvoke {
                        declaredClass("java.util.HashSet")
                        name("<init>")
                    }
                    addInvoke {
                        declaredClass("java.util.List")
                        name("remove")
                        paramTypes("int")
                    }
                }
            }
        } catch (t: Throwable) {
            log("adapter trim scan failed: ${t.message}")
            emptyList()
        }
        val hit = found.firstOrNull() ?: return null
        return try {
            hit.toDexMethod().serialize().also { log("adapter trim method: $it") }
        } catch (_: Throwable) {
            null
        }
    }

    fun hookAdapterTrim(plugin: PluginEntry, classLoader: ClassLoader, serialized: String?) {
        if (serialized.isNullOrEmpty()) return
        val trimMethod = try {
            DexMethod(serialized).getMethodInstance(classLoader)
        } catch (t: Throwable) {
            plugin.log("adapter trim resolve failed: ${t.message}")
            return
        }
        val adapterClass = trimMethod.declaringClass
        val itemsField = adapterClass.declaredFields.firstOrNull { f ->
            !Modifier.isStatic(f.modifiers) && f.type == List::class.java
        }?.apply { isAccessible = true } ?: return
        val recountMethod: Method? = adapterClass.declaredMethods.singleOrNull { m ->
            !Modifier.isStatic(m.modifiers) && Modifier.isPrivate(m.modifiers) &&
                m.returnType == Void.TYPE && m.parameterTypes.isEmpty()
        }?.apply { isAccessible = true }
        val notifyChangedMethod: Method? = findNotifyDataSetChanged(adapterClass)

        plugin.tryHook("ClipboardAdapterTrim") {
            plugin.hookMethod("ClipboardAdapterTrim", trimMethod) { chain ->
                val adapter = chain.thisObject
                val meta = clipItemMeta
                if (adapter != null && meta != null) {
                    try {
                        @Suppress("UNCHECKED_CAST")
                        val items = itemsField.get(adapter) as? MutableList<Any?>
                        if (items != null && items.indexOf(meta.pinnedHeader) >= 0) {
                            val range = ClipboardQueryRewriter.unpinnedRange(items, meta.recentHeader, meta.pinnedHeader)
                            if (range != null) {
                                val unpinnedCount = range.last - range.first + 1
                                val unpinned = items.subList(range.first, range.last + 1)
                                val keep = ClipboardQueryRewriter.takeUpToDistinctGroups(
                                    unpinned, plugin.prefs.clipboardTextSize, meta::timestampOf
                                ).size
                                if (unpinnedCount > keep) {
                                    for (i in range.last downTo (range.first + keep)) {
                                        items.removeAt(i)
                                    }
                                    recountMethod?.invoke(adapter)
                                    notifyChangedMethod?.invoke(adapter)
                                }
                            }
                            return@hookMethod null
                        }
                    } catch (t: Throwable) {
                        plugin.log("adapter trim fallback: ${t.message}")
                    }
                }
                chain.proceed()
            }
            plugin.log("adapter trim hooked: ${adapterClass.name}#${trimMethod.name}")
        }
    }

    private fun findNotifyDataSetChanged(adapterClass: Class<*>): Method? {
        try {
            return Reflect.findMethod(adapterClass, "notifyDataSetChanged")
        } catch (_: Throwable) {
            // R8-obfuscated RecyclerView.Adapter
        }
        return adapterClass.superclass?.declaredMethods?.singleOrNull { m ->
            !Modifier.isStatic(m.modifiers) && Modifier.isPublic(m.modifiers) &&
                m.returnType == Void.TYPE && m.parameterTypes.isEmpty()
        }?.apply { isAccessible = true }
    }
}
