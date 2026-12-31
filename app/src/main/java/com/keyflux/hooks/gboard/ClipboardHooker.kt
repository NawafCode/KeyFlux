package com.keyflux.hooks.gboard

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import android.os.CancellationSignal
import com.keyflux.PluginEntry
import com.keyflux.config.PreferencesManager
import com.keyflux.util.CompatibilityManager
import com.keyflux.util.Reflect
import io.github.libxposed.api.XposedInterface
import org.luckypray.dexkit.DexKitBridge
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

// Clipboard hooks: protect sensitive clipboard reads inside Gboard (including
// Android 12+ toast-free metadata checks and Samsung SemClipboardManager),
// rewrite Gboard's clipboard ContentProvider/ContentResolver queries/deletes,
// and track current field security + focused package in InputMethodService.
object ClipboardHooker {

    private const val PROVIDER_SUPER = "android.content.ContentProvider"
    internal const val EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"

    private val NO_METHOD = Any()
    private val semClipDataMethodCache = ConcurrentHashMap<Class<*>, Any>()

    // Timestamp (ClipDescription.getTimestamp()) of the most recent clip
    // blocked by getPrimaryClip(). Lets hasPrimaryClip() return false on later
    // polls via getPrimaryClipDescription() without invoking getPrimaryClip().
    @Volatile
    internal var lastBlockedClipTimestamp: Long = -1L

    private val knownProviders = listOf(
        "com.google.android.apps.inputmethod.libs.clipboard.ClipboardContentProvider",
        "com.google.android.inputmethod.latin.clipboard.ClipboardContentProvider",
        "com.google.android.apps.inputmethod.latin.clipboard.ClipboardContentProvider"
    )

    @Volatile
    private var providerName: String? = null

    private val retentionHookedFlag = AtomicBoolean(false)
    internal val retentionHooked: Boolean get() = retentionHookedFlag.get()

    internal val listHooked: Boolean get() = ClipboardListHooks.listHooked

    // Forwarding helpers to pure logic in ClipboardQueryRewriter.
    fun resolveRetentionLimitMillis(clipTimeMillis: Long, nowMillis: Long): Long =
        ClipboardQueryRewriter.resolveRetentionLimitMillis(clipTimeMillis, nowMillis)

    internal fun <T> takeUpToDistinctGroups(items: List<T>, maxGroups: Int, groupKey: (T) -> Any?): List<T> =
        ClipboardQueryRewriter.takeUpToDistinctGroups(items, maxGroups, groupKey)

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
    ): List<T> = ClipboardQueryRewriter.buildClipList(
        unpinned, pinned, promo, clipSize, includeHeaders, recentHeader, pinnedHeader, promoHeader, timestampOf
    )

    internal fun unpinnedRange(items: List<*>, recentHeader: Any, pinnedHeader: Any): IntRange? =
        ClipboardQueryRewriter.unpinnedRange(items, recentHeader, pinnedHeader)

    fun rewriteDelete(
        selection: String?,
        selectionArgs: Array<String>?,
        clipTimeMillis: Long,
        nowMillis: Long
    ): Array<String>? = ClipboardQueryRewriter.rewriteDelete(selection, selectionArgs, clipTimeMillis, nowMillis)

    fun rewriteQuery(
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?,
        clipSize: Int,
        clipTimeMillis: Long,
        nowMillis: Long
    ): ClipboardQueryRewriter.QueryRewrite = ClipboardQueryRewriter.rewriteQuery(
        selection, selectionArgs, sortOrder, clipSize, clipTimeMillis, nowMillis
    )

    internal fun shouldBlockByMetadata(
        secureClipboard: Boolean,
        isCurrentFieldSecure: Boolean,
        isMarkedSensitive: Boolean,
        clipTimestamp: Long,
        blockedTimestamp: Long
    ): Boolean = ClipboardQueryRewriter.shouldBlockByMetadata(
        secureClipboard, isCurrentFieldSecure, isMarkedSensitive, clipTimestamp, blockedTimestamp
    )

    // --- provider lookup ---

    private fun findKnownProvider(cl: ClassLoader, log: (String) -> Unit): Class<*>? {
        providerName?.let { cached ->
            try {
                return Reflect.findClass(cached, cl)
            } catch (_: Throwable) {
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
            } catch (_: Throwable) {
                // try the next one
            }
        }
        return null
    }

    internal fun findProviderInDex(bridge: DexKitBridge, log: (String) -> Unit): String? {
        val schemaMatch = try {
            bridge.findClass {
                matcher {
                    superClass(PROVIDER_SUPER)
                    addUsingString("timestamp")
                    addUsingString("item_type")
                }
            }.firstOrNull()
        } catch (_: Throwable) {
            null
        }
        if (schemaMatch != null) {
            providerName = schemaMatch.name
            log("provider via schema: ${schemaMatch.name}")
            return schemaMatch.name
        }

        for (hint in listOf("clip", "timestamp", "content://", "inputmethod")) {
            val matches = try {
                bridge.findClass {
                    matcher {
                        superClass(PROVIDER_SUPER)
                        addUsingString(hint)
                    }
                }
            } catch (_: Throwable) {
                continue
            }

            // Manifest-preserved names contain "Clipboard"; only accept a
            // clipboard-looking provider so a loose hint cannot hook another
            // ContentProvider in the process.
            val pick = matches.firstOrNull { isClipboardName(it.name) }
            if (pick == null) continue

            providerName = pick.name
            log("provider via '$hint': ${pick.name}")
            return pick.name
        }
        log("dex search found no provider")
        return null
    }

    private fun isClipboardName(name: String): Boolean =
        name.lowercase().let { it.contains("clip") || it.contains("inputmethod") }

    // --- entry hooks ---

    fun hook(plugin: PluginEntry, classLoader: ClassLoader) {
        hookClipboardManager(plugin, classLoader)
        if (CompatibilityManager.isSamsung) hookSamsungClipboard(plugin, classLoader)
        hookInputMethodService(plugin, classLoader)

        val provider = findKnownProvider(classLoader) { plugin.log(it) }
        if (provider != null && retentionHookedFlag.compareAndSet(false, true)) {
            hookProvider(plugin, classLoader, provider)
            if (plugin.failedHooks.contains("ClipboardContentProvider#query")) {
                retentionHookedFlag.set(false)
            }
        }
    }

    internal fun finishRetention(plugin: PluginEntry, classLoader: ClassLoader, className: String?) {
        if (retentionHookedFlag.get()) return
        if (!className.isNullOrEmpty()) {
            val provider = try {
                Reflect.findClass(className, classLoader).takeIf(::isProvider)
            } catch (_: Throwable) {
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
        plugin.logAlways(
            "retention off (${CompatibilityManager.manufacturer} " +
                "${android.os.Build.MODEL}, Android ${CompatibilityManager.androidVersion})"
        )
        plugin.failedHooks.add("ClipboardHooker")
    }

    private fun isProvider(clazz: Class<*>): Boolean {
        var c: Class<*>? = clazz
        while (c != null) {
            if (c.name == PROVIDER_SUPER) return true
            c = c.superclass
        }
        return false
    }

    private fun declares(clazz: Class<*>, name: String, vararg types: Class<*>?): Boolean = try {
        clazz.getDeclaredMethod(name, *types)
        true
    } catch (_: Throwable) {
        false
    }

    // --- ClipboardManager & Samsung clipboard protection ---

    private fun isDescriptionBlocked(plugin: PluginEntry, desc: ClipDescription?): Boolean {
        val markedSensitive = try {
            desc?.extras?.getBoolean(EXTRA_IS_SENSITIVE, false) == true
        } catch (_: Throwable) {
            false
        }
        val ts = try {
            desc?.timestamp ?: -1L
        } catch (_: Throwable) {
            -1L
        }
        return shouldBlockByMetadata(
            secureClipboard = plugin.prefs.secureClipboard,
            isCurrentFieldSecure = plugin.isCurrentFieldSecure,
            isMarkedSensitive = markedSensitive,
            clipTimestamp = ts,
            blockedTimestamp = lastBlockedClipTimestamp
        )
    }

    private fun rememberBlockedClip(clip: ClipData?) {
        val ts = try {
            clip?.description?.timestamp ?: -1L
        } catch (_: Throwable) {
            -1L
        }
        if (ts > 0L) lastBlockedClipTimestamp = ts
    }

    private fun shouldBlock(plugin: PluginEntry, clip: ClipData?): Boolean {
        if (!plugin.prefs.secureClipboard) return false
        if (plugin.prefs.logSwitch) plugin.log("clipboard read seen (secure=${plugin.isCurrentFieldSecure})")
        if (plugin.isCurrentFieldSecure) return true
        if (clip == null) return false

        if (isDescriptionBlocked(plugin, clip.description)) {
            rememberBlockedClip(clip)
            plugin.log("blocked sensitive clip (metadata)")
            return true
        }

        val context = plugin.appContext ?: Reflect.currentApplication() ?: return false

        for (i in 0 until clip.itemCount) {
            val item = try {
                clip.getItemAt(i)
            } catch (_: Throwable) {
                null
            } ?: continue
            val text = try {
                item.coerceToText(context)?.toString()
            } catch (_: Throwable) {
                try {
                    item.text?.toString()
                } catch (_: Throwable) {
                    null
                }
            }
            if (!text.isNullOrEmpty() && PreferencesManager.detectSensitiveText(text)) {
                rememberBlockedClip(clip)
                plugin.log("blocked sensitive clip (${text.length} chars)")
                return true
            }
        }
        return false
    }

    private fun readClipDescription(chain: XposedInterface.Chain): ClipDescription? = try {
        (chain.thisObject as? ClipboardManager)?.primaryClipDescription
    } catch (_: Throwable) {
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
                    // Never call getPrimaryClip() here: on Android 12+ that
                    // triggers the system "Gboard pasted from your clipboard"
                    // toast and logs an AppOps read on every poll.
                    val desc = readClipDescription(chain)
                    if (desc == null || isDescriptionBlocked(plugin, desc)) {
                        plugin.log("blocked hasPrimaryClip (metadata)")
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
                try {
                    val desc = result as? ClipDescription
                    if (isDescriptionBlocked(plugin, desc)) return@hookMethod null
                } catch (t: Throwable) {
                    plugin.log("getPrimaryClipDescription hook: ${t.message}")
                }
                result
            }
        }
    }

    private fun hookSamsungClipboard(plugin: PluginEntry, cl: ClassLoader) {
        val className = "com.samsung.android.content.clipboard.SemClipboardManager"
        val type = try {
            Reflect.findClass(className, cl)
        } catch (_: Throwable) {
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

    private fun asClipData(value: Any?): ClipData? {
        if (value == null) return null
        val cached = semClipDataMethodCache.computeIfAbsent(value.javaClass) { clazz ->
            try {
                Reflect.findMethod(clazz, "getClipData")
            } catch (_: Throwable) {
                NO_METHOD
            }
        }
        val method = cached as? Method ?: return null
        return try {
            method.invoke(value) as? ClipData
        } catch (_: Throwable) {
            null
        }
    }

    // --- Provider / ContentResolver query & delete rewriting ---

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
            if (isClipUri(chain.args.firstOrNull() as? Uri)) proceedWithQueryRewrite(plugin, chain)
            else chain.proceed()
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
                ) null else chain.proceed()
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
                if (isClipUri(chain.args.firstOrNull() as? Uri)) proceedWithDeleteRewrite(plugin, chain)
                else chain.proceed()
            }
        }
    }

    private fun hookProvider(plugin: PluginEntry, cl: ClassLoader, provider: Class<*>) {
        if (!PluginEntry.isInitialized.get()) {
            plugin.tryHook("ClipboardContentProvider#onCreate") {
                val handle = plugin.hookMethod("ClipboardContentProvider#onCreate", provider, "onCreate") { chain ->
                    val result = chain.proceed()
                    if (PluginEntry.isInitialized.get()) return@hookMethod result
                    try {
                        val context = (chain.thisObject as? ContentProvider)?.context
                        if (context != null && PluginEntry.isInitialized.compareAndSet(false, true)) {
                            plugin.logAlways("context from provider#onCreate")
                            plugin.unhookInitHooks()
                            plugin.coordinator.initializeKeyFlux(context, cl)
                        }
                    } catch (t: Throwable) {
                        plugin.logAlways("provider#onCreate: ${t.message}")
                    }
                    result
                }
                plugin.registerInitHook(handle)
            }
        }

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

        if (declares(
                provider, "query",
                Uri::class.java, Array<String>::class.java, String::class.java,
                Array<String>::class.java, String::class.java, CancellationSignal::class.java
            )
        ) {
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
                if (shouldBlockInsert(plugin, chain.args.getOrNull(1) as? ContentValues)) null
                else chain.proceed()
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

    // --- InputMethodService field & package state ---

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
                plugin.health.recordHit("ClipboardHooker")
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
                plugin.isCurrentFieldSecure = false
                plugin.currentPackage = null
                TextMacroHooker.clearCachedProxy()
                chain.proceed()
            }
        }
    }
}
