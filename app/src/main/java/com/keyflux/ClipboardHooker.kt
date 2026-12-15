package com.keyflux

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.CancellationSignal
import io.github.libxposed.api.XposedInterface
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.wrap.DexMethod
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean

// Clipboard: rewrite Gboard's own query (history size and retention window) and
// keep secrets out of it.
//
// The provider path is the only one that can set the retention window, since
// that limit lives inside Gboard's SQL. If the provider is not found, the
// generic ContentResolver path is used instead. Sensitive content is also
// blocked at the framework ClipboardManager, which is independent of the
// Gboard version.
object ClipboardHooker {

    private const val PROVIDER_SUPER = "android.content.ContentProvider"
    private const val RETENTION_MARKER = "getUnpinnedItemTimeLimitInMilliSeconds"
    private const val CLIPBOARD_KEYBOARD = "com.google.android.apps.inputmethod.libs.clipboard.ClipboardKeyboard"

    // last resort when dex discovery fails
    private val knownProviders = listOf(
        "com.google.android.apps.inputmethod.libs.clipboard.ClipboardContentProvider",
        "com.google.android.inputmethod.latin.clipboard.ClipboardContentProvider",
        "com.google.android.apps.inputmethod.latin.clipboard.ClipboardContentProvider"
    )

    @Volatile
    private var providerName: String? = null

    private val retentionHookedFlag = AtomicBoolean(false)
    internal val retentionHooked: Boolean get() = retentionHookedFlag.get()

    private val listHookedFlag = AtomicBoolean(false)
    internal val listHooked: Boolean get() = listHookedFlag.get()

    private class ClipItemMeta(
        val recentHeader: Any,
        val pinnedHeader: Any,
        val promoHeader: Any,
        val instantField: Field?
    ) {
        fun timestampOf(item: Any?): Any? =
            if (item == null || instantField == null) null else try {
                instantField.get(item)
            } catch (t: Throwable) {
                null
            }
    }

    @Volatile
    private var clipItemMeta: ClipItemMeta? = null

    data class QueryRewrite(
        val selection: String?,
        val selectionArgs: Array<String>?,
        val sortOrder: String?
    )

    private val TIMESTAMP = Regex("(?i)timestamp\\s*>=\\s*\\?")
    private val TIMESTAMP_LT = Regex("(?i)timestamp\\s*<=?\\s*\\?")
    private val LIMIT = Regex("(?i)\\blimit\\s+\\d+")

    // Duration passed back to Gboard's retention helper: returning nowMillis for
    // "forever" makes both Instant.now().minusMillis(limit) and (now - limit)
    // land on epoch 0 without negative-timestamp underflow.
    fun resolveRetentionLimitMillis(clipTimeMillis: Long, nowMillis: Long): Long =
        if (clipTimeMillis < 0L) nowMillis else minOf(clipTimeMillis, nowMillis)

    // Keeps items from up to maxGroups distinct copy timestamps (multi-entity
    // extracts from one copy share the same Instant). Items with a null key
    // each count as their own group.
    internal fun <T> takeUpToDistinctGroups(
        items: List<T>,
        maxGroups: Int,
        groupKey: (T) -> Any?
    ): List<T> {
        val cap = maxGroups.coerceAtLeast(1)
        val out = ArrayList<T>(minOf(items.size, cap))
        val seen = HashSet<Any>()
        var groups = 0
        for (item in items) {
            val key = groupKey(item)
            if (key == null) {
                if (groups >= cap) break
                groups++
            } else if (key !in seen) {
                if (groups >= cap) break
                seen.add(key)
                groups++
            }
            out.add(item)
        }
        return out
    }

    // Rebuilds Gboard's clipboard list without its hardcoded 5-unpinned /
    // 100-total caps or clipboard_unpinned_item_threshold_time cutoff.
    internal fun <T> buildClipList(
        unpinned: List<T>,
        pinned: List<T>,
        promo: List<T>,
        clipSize: Int,
        includeHeaders: Boolean,
        recentHeader: T,
        pinnedHeader: T,
        promoHeader: T,
        timestampOf: (T) -> Any?
    ): List<T> {
        val keptUnpinned = takeUpToDistinctGroups(unpinned, clipSize, timestampOf)
        val keptPinned = pinned.take(maxOf(100, clipSize.coerceAtLeast(1)))
        val out = ArrayList<T>(keptUnpinned.size + keptPinned.size + promo.size + 3)
        if (includeHeaders) out.add(recentHeader)
        out.addAll(keptUnpinned)
        if (includeHeaders) out.add(pinnedHeader)
        out.addAll(keptPinned)
        if (includeHeaders) out.add(promoHeader)
        out.addAll(promo)
        return out
    }

    // Rewrites expiration deletes (timestamp < ?) to honour KeyFlux retention
    // while leaving manual deletes by _id or group_id untouched.
    fun rewriteDelete(
        selection: String?,
        selectionArgs: Array<String>?,
        clipTimeMillis: Long,
        nowMillis: Long
    ): Array<String>? {
        val timeMatch = selection?.let { TIMESTAMP_LT.find(it) } ?: return null
        if (selectionArgs == null) return null
        val slot = selection.substring(0, timeMatch.range.first).count { it == '?' }
        if (slot >= selectionArgs.size) return null
        val args = selectionArgs.copyOf()
        args[slot] = if (clipTimeMillis < 0L) "0" else (nowMillis - clipTimeMillis).toString()
        return args
    }

    // Replaces the timestamp bound in selectionArgs and the limit in sortOrder.
    // Matching is by pattern, not literal text: Gboard changes its SQL between
    // versions.
    fun rewriteQuery(
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?,
        clipSize: Int,
        clipTimeMillis: Long,
        nowMillis: Long
    ): QueryRewrite {
        var args = selectionArgs
        var order = sortOrder

        val timeMatch = selection?.let { TIMESTAMP.find(it) }
        if (timeMatch != null && selectionArgs != null) {
            // count of "?" before the clause is the index of its value
            val slot = selection.substring(0, timeMatch.range.first).count { it == '?' }
            if (slot < selectionArgs.size) {
                args = selectionArgs.copyOf()
                args[slot] = if (clipTimeMillis < 0L) "0" else (nowMillis - clipTimeMillis).toString()
            }
        }

        sortOrder?.let { LIMIT.find(it) }?.let { order = sortOrder.replaceRange(it.range, "limit $clipSize") }

        return QueryRewrite(selection, args, order)
    }

    // --- provider lookup ---

    private fun findKnownProvider(cl: ClassLoader, log: (String) -> Unit): Class<*>? {
        providerName?.let { cached ->
            try {
                return Reflect.findClass(cached, cl)
            } catch (t: Throwable) {
                providerName = null
            }
        }

        for (name in knownProviders) {
            try {
                val found = Reflect.findClass(name, cl)
                if (!isProvider(found)) {
                    log("$name is not a ContentProvider, skipped")
                    continue
                }
                providerName = name
                log("provider by known name: $name")
                return found
            } catch (t: Throwable) {
                // try the next one
            }
        }
        return null
    }

    internal fun findProviderInDex(bridge: DexKitBridge, log: (String) -> Unit): String? {
        for (hint in listOf("clip", "timestamp", "content://", "inputmethod")) {
            val matches = try {
                bridge.findClass {
                    matcher {
                        superClass(PROVIDER_SUPER)
                        addUsingString(hint)
                    }
                }
            } catch (t: Throwable) {
                continue
            }

            // "content://" matches a lot, only a clipboard-looking name is
            // accepted without any other hint
            val pick = matches.firstOrNull { isClipboardName(it.name) }
                ?: matches.firstOrNull().takeIf { hint != "content://" }
            if (pick == null) continue

            providerName = pick.name
            log("provider via '$hint': ${pick.name}")
            return pick.name
        }
        log("dex search found no provider")
        return null
    }

    internal fun findRetentionMethodInDex(bridge: DexKitBridge, log: (String) -> Unit): String? {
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
        } catch (t: Throwable) {
            null
        }
    }

    // Newer Gboard builds run a background/startup cleanup using
    // getUnpinnedItemTimeLimitInMilliSeconds before querying clips; without this
    // hook, unpinned items older than 1 hour are deleted from SQLite even when
    // query() rewrites timestamp >= 0. The same utility class also owns the
    // unified list loader (k(Context, boolean)), which hardcodes 5 unpinned /
    // 100 total items and writes clipboard_unpinned_item_threshold_time.
    internal fun hookRetentionLimit(plugin: PluginEntry, classLoader: ClassLoader, serialized: String?) {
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
                resolveRetentionLimitMillis(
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
            } catch (t: Throwable) {
                null
            }
        }
        if (staticHeaders.size < 3) return null

        // The 3 static section headers are constructed with view types 1 (recent),
        // 2 (pinned), and 3 (promo/welcome); identify them via the unique ()I
        // getter that maps them to {1, 2, 3}.
        var byType: Map<Int, Any>? = null
        for (m in clipItemClass.declaredMethods) {
            if (Modifier.isStatic(m.modifiers) || m.parameterTypes.isNotEmpty()) continue
            if (m.returnType != Int::class.javaPrimitiveType) continue
            m.isAccessible = true
            val mapped = HashMap<Int, Any>()
            for (hdr in staticHeaders) {
                val v = try {
                    m.invoke(hdr) as? Int
                } catch (t: Throwable) {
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
                            val built = buildClipList(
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

    internal fun findAdapterTrimMethodInDex(bridge: DexKitBridge, log: (String) -> Unit): String? {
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
        } catch (t: Throwable) {
            null
        }
    }

    // ClipboardAdapter trims its in-memory list to 5 unpinned / 100 total when
    // new clips arrive while the panel is open. Replace that trim with KeyFlux's
    // configured clip size.
    internal fun hookAdapterTrim(plugin: PluginEntry, classLoader: ClassLoader, serialized: String?) {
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
        val recountMethod: Method? = adapterClass.declaredMethods.firstOrNull { m ->
            !Modifier.isStatic(m.modifiers) && Modifier.isPrivate(m.modifiers) &&
                m.returnType == Void.TYPE && m.parameterTypes.isEmpty()
        }?.apply { isAccessible = true }
        val notifyChangedMethod: Method? = adapterClass.superclass?.declaredMethods?.firstOrNull { m ->
            !Modifier.isStatic(m.modifiers) && Modifier.isPublic(m.modifiers) &&
                m.returnType == Void.TYPE && m.parameterTypes.isEmpty()
        }?.apply { isAccessible = true }

        plugin.tryHook("ClipboardAdapterTrim") {
            plugin.hookMethod("ClipboardAdapterTrim", trimMethod) { chain ->
                val adapter = chain.thisObject
                val meta = clipItemMeta
                if (adapter != null && meta != null) {
                    try {
                        @Suppress("UNCHECKED_CAST")
                        val items = itemsField.get(adapter) as? MutableList<Any?>
                        val pinnedIdx = items?.indexOf(meta.pinnedHeader) ?: -1
                        if (items != null && pinnedIdx >= 1) {
                            val unpinnedCount = pinnedIdx - 1
                            if (unpinnedCount > 0) {
                                val unpinned = items.subList(1, pinnedIdx)
                                val keep = takeUpToDistinctGroups(
                                    unpinned, plugin.prefs.clipboardTextSize, meta::timestampOf
                                ).size
                                if (unpinnedCount > keep) {
                                    for (i in unpinnedCount downTo (keep + 1)) {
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

    private fun isClipboardName(name: String): Boolean =
        name.lowercase().let { it.contains("clip") || it.contains("inputmethod") }

    // --- hooks ---

    fun hook(plugin: PluginEntry, classLoader: ClassLoader) {
        // Framework hooks never need DexKit; install them right away.
        hookClipboardManager(plugin, classLoader)
        if (CompatibilityManager.isSamsung) hookSamsungClipboard(plugin, classLoader)
        hookInputMethodService(plugin, classLoader)

        // Try the unobfuscated provider names first to avoid opening DexKit at all.
        val provider = findKnownProvider(classLoader) { plugin.log(it) }
        if (provider != null && retentionHookedFlag.compareAndSet(false, true)) {
            hookProvider(plugin, classLoader, provider)
            if (plugin.failedHooks.contains("ClipboardContentProvider#query")) {
                retentionHookedFlag.set(false)
            }
        }
    }

    // Called from PluginEntry once the cached or freshly scanned provider class
    // name is ready, only when the fast known-name path did not hook retention.
    internal fun finishRetention(plugin: PluginEntry, classLoader: ClassLoader, className: String?) {
        if (retentionHookedFlag.get()) return
        if (!className.isNullOrEmpty()) {
            val provider = try {
                Reflect.findClass(className, classLoader).takeIf(::isProvider)
            } catch (t: Throwable) {
                null
            }
            if (provider != null && retentionHookedFlag.compareAndSet(false, true)) {
                providerName = className
                hookProvider(plugin, classLoader, provider)
                if (!plugin.failedHooks.contains("ClipboardContentProvider#query")) return
                retentionHookedFlag.set(false)
            }
        }
        installFallbackRetention(plugin, classLoader)
    }

    private fun installFallbackRetention(plugin: PluginEntry, classLoader: ClassLoader) {
        if (!retentionHookedFlag.compareAndSet(false, true)) return
        plugin.logAlways("no provider, using ContentResolver hooks")
        hookContentResolver(plugin, classLoader)
        if (!plugin.failedHooks.contains("ContentResolver#query")) return
        retentionHookedFlag.set(false)
        plugin.logAlways("retention off (${CompatibilityManager.manufacturer} " +
            "${android.os.Build.MODEL}, Android ${CompatibilityManager.androidVersion})")
        plugin.failedHooks.add("ClipboardHooker")
    }

    // onCreate is only worth hooking on a real provider: a lookalike class
    // would report a context the module never really got.
    private fun isProvider(clazz: Class<*>): Boolean {
        var c: Class<*>? = clazz
        while (c != null) {
            if (c.name == PROVIDER_SUPER) return true
            c = c.superclass
        }
        return false
    }

    // Xposed's findMethodExact only asks the class itself, so an overload the
    // build does not override fails the hook instead of falling back to the
    // framework one. Probing first keeps that out of failedHooks.
    private fun declares(clazz: Class<*>, name: String, vararg types: Class<*>?): Boolean = try {
        clazz.getDeclaredMethod(name, *types)
        true
    } catch (t: Throwable) {
        false
    }

    private fun shouldBlock(plugin: PluginEntry, clip: ClipData?): Boolean {
        if (!plugin.prefs.secureClipboard) return false
        // the decision is worth a line even when nothing is blocked: without it
        // a working hook and a missing hook look the same in the log
        if (plugin.prefs.logSwitch) plugin.log("clipboard read seen (secure=${plugin.isCurrentFieldSecure})")
        if (plugin.isCurrentFieldSecure) return true
        if (clip == null) return false

        val context = plugin.appContext ?: Reflect.currentApplication()

        // No text can be read: blocking every app's clipboard read on a
        // context we do not own is worse than the leak, and it hid real reads
        // on the device. Only the secure-field rule above applies then.
        if (context == null) return false

        for (i in 0 until clip.itemCount) {
            val item = try {
                clip.getItemAt(i)
            } catch (t: Throwable) {
                null
            } ?: continue
            val text = try {
                item.coerceToText(context)?.toString()
            } catch (t: Throwable) {
                try {
                    item.text?.toString()
                } catch (t2: Throwable) {
                    null
                }
            }
            if (!text.isNullOrEmpty() && PreferencesManager.detectSensitiveText(text)) {
                plugin.log("blocked sensitive clip (${text.length} chars)")
                return true
            }
        }
        return false
    }

    private fun readCurrentClip(chain: XposedInterface.Chain): ClipData? = try {
        (chain.thisObject as? ClipboardManager)?.primaryClip
    } catch (t: Throwable) {
        null
    }

    private fun hookClipboardManager(plugin: PluginEntry, cl: ClassLoader) {
        plugin.tryHook("ClipboardManager#getPrimaryClip") {
            plugin.hookMethod(
                "ClipboardManager#getPrimaryClip",
                "android.content.ClipboardManager",
                cl,
                "getPrimaryClip"
            ) { chain ->
                val result = chain.proceed()
                try {
                    if (shouldBlock(plugin, result as? ClipData)) {
                        plugin.log("blocked getPrimaryClip")
                        return@hookMethod null
                    }
                } catch (t: Throwable) {
                    plugin.log("getPrimaryClip hook: ${t.message}")
                }
                result
            }
        }

        plugin.tryHook("ClipboardManager#hasPrimaryClip") {
            plugin.hookMethod(
                "ClipboardManager#hasPrimaryClip",
                "android.content.ClipboardManager",
                cl,
                "hasPrimaryClip"
            ) { chain ->
                val result = chain.proceed()
                try {
                    if (result != true || !plugin.prefs.secureClipboard) return@hookMethod result
                    if (plugin.isCurrentFieldSecure) {
                        plugin.log("blocked hasPrimaryClip")
                        return@hookMethod false
                    }
                    // getPrimaryClip runs through our hook above; null means it
                    // blocked the clip (or nothing is readable).
                    if (readCurrentClip(chain) == null) {
                        plugin.log("blocked hasPrimaryClip")
                        return@hookMethod false
                    }
                } catch (t: Throwable) {
                    plugin.log("hasPrimaryClip hook: ${t.message}")
                }
                result
            }
        }

        plugin.tryHook("ClipboardManager#getPrimaryClipDescription") {
            plugin.hookMethod(
                "ClipboardManager#getPrimaryClipDescription",
                "android.content.ClipboardManager",
                cl,
                "getPrimaryClipDescription"
            ) { chain ->
                val result = chain.proceed()
                if (plugin.isCurrentFieldSecure && plugin.prefs.secureClipboard) null else result
            }
        }
    }

    // Samsung ROMs ship SemClipboardManager and some framework paths read the
    // clipboard through it instead of the AOSP manager. The class does not exist
    // on other ROMs, so probe for it first.
    //
    // Its API changed over ROMs: older builds have getClip() and hasClip(),
    // Android 16 only getClip(String), getClips() and getLatestClip(int). Every
    // read path is probed before hooking, so a dropped overload is not reported
    // as a broken install.
    private fun hookSamsungClipboard(plugin: PluginEntry, cl: ClassLoader) {
        val className = "com.samsung.android.content.clipboard.SemClipboardManager"
        val type = try {
            Reflect.findClass(className, cl)
        } catch (t: Throwable) {
            plugin.log("no SemClipboardManager")
            return
        }

        if (declares(type, "getClip")) plugin.tryHook("SemClipboardManager#getClip") {
            plugin.hookMethod("SemClipboardManager#getClip", type, "getClip", hooker = singleClipHook(plugin, "getClip"))
        }

        if (declares(type, "getClip", String::class.java)) {
            plugin.tryHook("SemClipboardManager#getClip(String)") {
                plugin.hookMethod(
                    "SemClipboardManager#getClip(String)",
                    type,
                    "getClip",
                    String::class.java,
                    hooker = singleClipHook(plugin, "getClip")
                )
            }
        }

        if (declares(type, "getLatestClip", Int::class.javaPrimitiveType)) {
            plugin.tryHook("SemClipboardManager#getLatestClip") {
                plugin.hookMethod(
                    "SemClipboardManager#getLatestClip",
                    type,
                    "getLatestClip",
                    Int::class.javaPrimitiveType!!,
                    hooker = singleClipHook(plugin, "getLatestClip")
                )
            }
        }

        if (declares(type, "getClips")) plugin.tryHook("SemClipboardManager#getClips") {
            plugin.hookMethod("SemClipboardManager#getClips", type, "getClips") { chain ->
                val result = chain.proceed()
                try {
                    val clips = result as? List<*> ?: return@hookMethod result
                    clips.filterNot { shouldBlock(plugin, asClipData(it)) }
                } catch (t: Throwable) {
                    plugin.log("SemClipboardManager getClips hook: ${t.message}")
                    result
                }
            }
        }

        if (declares(type, "hasClip")) plugin.tryHook("SemClipboardManager#hasClip") {
            plugin.hookMethod("SemClipboardManager#hasClip", type, "hasClip") { chain ->
                val result = chain.proceed()
                try {
                    if (result != true) return@hookMethod result
                    if (plugin.isCurrentFieldSecure && plugin.prefs.secureClipboard) {
                        plugin.log("blocked SemClipboardManager.hasClip")
                        return@hookMethod false
                    }
                } catch (t: Throwable) {
                    plugin.log("SemClipboardManager hasClip hook: ${t.message}")
                }
                result
            }
        }
    }

    private fun singleClipHook(plugin: PluginEntry, name: String) = XposedInterface.Hooker { chain ->
        val result = chain.proceed()
        try {
            if (shouldBlock(plugin, asClipData(result))) {
                plugin.log("blocked SemClipboardManager.$name")
                return@Hooker null
            }
        } catch (t: Throwable) {
            plugin.log("SemClipboardManager $name hook: ${t.message}")
        }
        result
    }

    // SemClipData wraps the AOSP clip, so the sensitivity rules stay the same.
    private fun asClipData(value: Any?): ClipData? = try {
        if (value == null) null else Reflect.call(value, "getClipData") as? ClipData
    } catch (t: Throwable) {
        null
    }

    private fun proceedWithQueryRewrite(plugin: PluginEntry, chain: XposedInterface.Chain): Any? {
        val args = chain.args
        if (args.size < 5) return chain.proceed()
        val rewritten = try {
            @Suppress("UNCHECKED_CAST")
            val rewrite = rewriteQuery(
                selection = args[2]?.toString(),
                selectionArgs = args[3] as? Array<String>,
                sortOrder = args[4]?.toString(),
                clipSize = plugin.prefs.clipboardTextSize,
                clipTimeMillis = plugin.prefs.clipboardTextTime,
                nowMillis = System.currentTimeMillis()
            )
            if (rewrite.selectionArgs != null || rewrite.sortOrder != null) {
                args.toTypedArray().also { updated ->
                    rewrite.selectionArgs?.let { updated[3] = it }
                    rewrite.sortOrder?.let { updated[4] = it }
                }
            } else null
        } catch (t: Throwable) {
            plugin.log("query rewrite: ${t.message}")
            null
        }
        return if (rewritten != null) chain.proceed(rewritten) else chain.proceed()
    }

    private fun rewriteHook(plugin: PluginEntry) = XposedInterface.Hooker { chain ->
        proceedWithQueryRewrite(plugin, chain)
    }

    private fun proceedWithDeleteRewrite(plugin: PluginEntry, chain: XposedInterface.Chain): Any? {
        val args = chain.args
        if (args.size < 3) return chain.proceed()
        val rewritten = try {
            @Suppress("UNCHECKED_CAST")
            val updated = rewriteDelete(
                selection = args[1]?.toString(),
                selectionArgs = args[2] as? Array<String>,
                clipTimeMillis = plugin.prefs.clipboardTextTime,
                nowMillis = System.currentTimeMillis()
            )
            if (updated != null) args.toTypedArray().also { it[2] = updated } else null
        } catch (t: Throwable) {
            plugin.log("delete rewrite: ${t.message}")
            null
        }
        return if (rewritten != null) chain.proceed(rewritten) else chain.proceed()
    }

    private fun shouldBlockInsert(plugin: PluginEntry, values: ContentValues?): Boolean {
        return try {
            if (!plugin.prefs.secureClipboard || values == null) return false
            if (plugin.isCurrentFieldSecure) {
                plugin.log("blocked insert: secure field")
                return true
            }
            // keep types: a stringified long timestamp would match the card rule
            if (PreferencesManager.containsSensitiveClip(values.keySet().associateWith { values.get(it) })) {
                plugin.log("blocked insert: sensitive text")
                return true
            }
            false
        } catch (t: Throwable) {
            plugin.log("insert hook: ${t.message}")
            false
        }
    }

    private fun isClipUri(uri: Uri?): Boolean =
        uri?.toString()?.lowercase()?.contains("clipboard") == true

    private fun hookContentResolver(plugin: PluginEntry, cl: ClassLoader) {
        val onQuery = XposedInterface.Hooker { chain ->
            if (isClipUri(chain.args.firstOrNull() as? Uri)) {
                proceedWithQueryRewrite(plugin, chain)
            } else {
                chain.proceed()
            }
        }

        plugin.tryHook("ContentResolver#query") {
            plugin.hookMethod(
                "ContentResolver#query",
                "android.content.ContentResolver",
                cl,
                "query",
                Uri::class.java, Array<String>::class.java, String::class.java,
                Array<String>::class.java, String::class.java,
                hooker = onQuery
            )
        }

        plugin.tryHook("ContentResolver#query(CancellationSignal)") {
            plugin.hookMethod(
                "ContentResolver#query(CancellationSignal)",
                "android.content.ContentResolver",
                cl,
                "query",
                Uri::class.java, Array<String>::class.java, String::class.java,
                Array<String>::class.java, String::class.java,
                CancellationSignal::class.java,
                hooker = onQuery
            )
        }

        plugin.tryHook("ContentResolver#insert") {
            plugin.hookMethod(
                "ContentResolver#insert",
                "android.content.ContentResolver",
                cl,
                "insert",
                Uri::class.java, ContentValues::class.java
            ) { chain ->
                if (isClipUri(chain.args.firstOrNull() as? Uri) &&
                    shouldBlockInsert(plugin, chain.args.getOrNull(1) as? ContentValues)
                ) {
                    null
                } else {
                    chain.proceed()
                }
            }
        }

        plugin.tryHook("ContentResolver#delete") {
            plugin.hookMethod(
                "ContentResolver#delete",
                "android.content.ContentResolver",
                cl,
                "delete",
                Uri::class.java, String::class.java, Array<String>::class.java
            ) { chain ->
                if (isClipUri(chain.args.firstOrNull() as? Uri)) {
                    proceedWithDeleteRewrite(plugin, chain)
                } else {
                    chain.proceed()
                }
            }
        }
    }

    private fun hookProvider(plugin: PluginEntry, cl: ClassLoader, provider: Class<*>) {
        // fallback init path only; the guard stops a re-init on every provider
        // recreation
        plugin.tryHook("ClipboardContentProvider#onCreate") {
            plugin.hookMethod("ClipboardContentProvider#onCreate", provider, "onCreate") { chain ->
                val result = chain.proceed()
                try {
                    val context = (chain.thisObject as? ContentProvider)?.context
                    if (context != null && PluginEntry.isInitialized.compareAndSet(false, true)) {
                        plugin.logAlways("context from provider#onCreate")
                        plugin.initializeKeyFlux(context, cl)
                    }
                } catch (t: Throwable) {
                    plugin.logAlways("provider#onCreate: ${t.message}")
                }
                result
            }
        }

        // both overloads: newer builds override the CancellationSignal one and
        // hooking a single one silently stops applying retention
        plugin.tryHook("ClipboardContentProvider#query") {
            plugin.hookMethod(
                "ClipboardContentProvider#query",
                provider,
                "query",
                Uri::class.java, Array<String>::class.java, String::class.java,
                Array<String>::class.java, String::class.java,
                hooker = rewriteHook(plugin)
            )
        }

        // the signal overload arrived with API 26, and only Gboard builds that
        // override it benefit: the framework one delegates to the five-arg call
        // above, which is hooked either way
        if (declares(provider, "query", Uri::class.java, Array<String>::class.java, String::class.java,
                Array<String>::class.java, String::class.java, CancellationSignal::class.java)) {
            plugin.tryHook("ClipboardContentProvider#query(CancellationSignal)") {
                plugin.hookMethod(
                    "ClipboardContentProvider#query(CancellationSignal)",
                    provider,
                    "query",
                    Uri::class.java, Array<String>::class.java, String::class.java,
                    Array<String>::class.java, String::class.java,
                    CancellationSignal::class.java,
                    hooker = rewriteHook(plugin)
                )
            }
        }

        plugin.tryHook("ClipboardContentProvider#insert") {
            plugin.hookMethod(
                "ClipboardContentProvider#insert",
                provider,
                "insert",
                Uri::class.java, ContentValues::class.java
            ) { chain ->
                if (shouldBlockInsert(plugin, chain.args.getOrNull(1) as? ContentValues)) {
                    null
                } else {
                    chain.proceed()
                }
            }
        }

        if (declares(provider, "delete", Uri::class.java, String::class.java, Array<String>::class.java)) {
            plugin.tryHook("ClipboardContentProvider#delete") {
                plugin.hookMethod(
                    "ClipboardContentProvider#delete",
                    provider,
                    "delete",
                    Uri::class.java, String::class.java, Array<String>::class.java
                ) { chain ->
                    proceedWithDeleteRewrite(plugin, chain)
                }
            }
        }
    }

    // What the manager hooks above can and cannot do, measured on 18.8.3:
    // an app outside this process read a sensitive clip even while this hook
    // blocked it here, because the read happened in the app's own process.
    // They protect the keyboard process only; the README and the status row
    // say so. Keeping them is still right: Gboard's history and chips read
    // through this exact API.
    //
    // current field state + no-personalized-learning bit on EditorInfo
    private fun hookInputMethodService(plugin: PluginEntry, cl: ClassLoader) {
        plugin.tryHook("InputMethodService#onStartInput") {
            plugin.hookMethod(
                "InputMethodService#onStartInput",
                "android.inputmethodservice.InputMethodService",
                cl,
                "onStartInput",
                android.view.inputmethod.EditorInfo::class.java,
                Boolean::class.javaPrimitiveType!!
            ) { chain ->
                try {
                    val info = chain.args.firstOrNull() as? android.view.inputmethod.EditorInfo
                    if (info != null) {
                        plugin.currentPackage = info.packageName
                        if (!info.packageName.isNullOrEmpty() && info.packageName != PluginEntry.PACKAGE_NAME) {
                            plugin.lastFocusedPackage = info.packageName
                        }
                        TextMacroHooker.clearUndo()
                        val type = info.inputType
                        val cls = type and android.text.InputType.TYPE_MASK_CLASS
                        val variation = type and android.text.InputType.TYPE_MASK_VARIATION

                        plugin.isCurrentFieldSecure =
                            (cls == android.text.InputType.TYPE_CLASS_TEXT && (
                                variation == android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                                    variation == android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                                    variation == android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
                                )) ||
                                (cls == android.text.InputType.TYPE_CLASS_NUMBER &&
                                    variation == android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD)

                        if (plugin.prefs.forceIncognito) {
                            info.imeOptions = info.imeOptions or
                                android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                        }
                    }
                } catch (t: Throwable) {
                    plugin.log("onStartInput hook: ${t.message}")
                }
                chain.proceed()
            }
        }

        plugin.tryHook("InputMethodService#onFinishInput") {
            plugin.hookMethod(
                "InputMethodService#onFinishInput",
                "android.inputmethodservice.InputMethodService",
                cl,
                "onFinishInput"
            ) { chain ->
                // otherwise the next field inherits "secure" or the previous app's profile
                plugin.isCurrentFieldSecure = false
                plugin.currentPackage = null
                chain.proceed()
            }
        }
    }
}
