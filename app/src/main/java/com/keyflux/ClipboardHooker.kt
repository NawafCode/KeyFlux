package com.keyflux

import android.app.AndroidAppHelper
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.XposedHelpers.findAndHookMethod
import org.luckypray.dexkit.DexKitBridge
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

    data class QueryRewrite(
        val selection: String?,
        val selectionArgs: Array<String>?,
        val sortOrder: String?
    )

    private val TIMESTAMP = Regex("(?i)timestamp\\s*>=\\s*\\?")
    private val LIMIT = Regex("(?i)\\blimit\\s+\\d+")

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
                return XposedHelpers.findClass(cached, cl)
            } catch (t: Throwable) {
                providerName = null
            }
        }

        for (name in knownProviders) {
            try {
                val found = XposedHelpers.findClass(name, cl)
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
                XposedHelpers.findClass(className, classLoader).takeIf(::isProvider)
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

        val context = try {
            AndroidAppHelper.currentApplication()
        } catch (t: Throwable) {
            null
        } ?: plugin.appContext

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

    private fun readCurrentClip(param: XC_MethodHook.MethodHookParam): ClipData? = try {
        XposedHelpers.callMethod(param.thisObject, "getPrimaryClip") as? ClipData
    } catch (t: Throwable) {
        null
    }

    private fun hookClipboardManager(plugin: PluginEntry, cl: ClassLoader) {
        plugin.tryHook("ClipboardManager#getPrimaryClip") {
            findAndHookMethod("android.content.ClipboardManager", cl, "getPrimaryClip",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        try {
                            if (shouldBlock(plugin, param.result as? ClipData)) {
                                plugin.log("blocked getPrimaryClip")
                                param.result = null
                            }
                        } catch (t: Throwable) {
                            plugin.log("getPrimaryClip hook: ${t.message}")
                        }
                    }
                })
        }

        plugin.tryHook("ClipboardManager#hasPrimaryClip") {
            findAndHookMethod("android.content.ClipboardManager", cl, "hasPrimaryClip",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        try {
                            if (param.result != true || !plugin.prefs.secureClipboard) return
                            if (plugin.isCurrentFieldSecure) {
                                plugin.log("blocked hasPrimaryClip")
                                param.result = false
                                return
                            }
                            // getPrimaryClip runs through our hook above; null means it
                            // blocked the clip (or nothing is readable).
                            if (readCurrentClip(param) == null) {
                                plugin.log("blocked hasPrimaryClip")
                                param.result = false
                            }
                        } catch (t: Throwable) {
                            plugin.log("hasPrimaryClip hook: ${t.message}")
                        }
                    }
                })
        }

        plugin.tryHook("ClipboardManager#getPrimaryClipDescription") {
            findAndHookMethod("android.content.ClipboardManager", cl, "getPrimaryClipDescription",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (plugin.isCurrentFieldSecure && plugin.prefs.secureClipboard) param.result = null
                    }
                })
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
            XposedHelpers.findClass(className, cl)
        } catch (t: Throwable) {
            plugin.log("no SemClipboardManager")
            return
        }

        if (declares(type, "getClip")) plugin.tryHook("SemClipboardManager#getClip") {
            XposedHelpers.findAndHookMethod(type, "getClip", singleClipHook(plugin, "getClip"))
        }

        if (declares(type, "getClip", String::class.java)) {
            plugin.tryHook("SemClipboardManager#getClip(String)") {
                XposedHelpers.findAndHookMethod(type, "getClip", String::class.java,
                    singleClipHook(plugin, "getClip"))
            }
        }

        if (declares(type, "getLatestClip", Int::class.javaPrimitiveType)) {
            plugin.tryHook("SemClipboardManager#getLatestClip") {
                XposedHelpers.findAndHookMethod(type, "getLatestClip", Int::class.javaPrimitiveType,
                    singleClipHook(plugin, "getLatestClip"))
            }
        }

        if (declares(type, "getClips")) plugin.tryHook("SemClipboardManager#getClips") {
            XposedHelpers.findAndHookMethod(type, "getClips", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        val clips = param.result as? List<*> ?: return
                        param.result = clips.filterNot { shouldBlock(plugin, asClipData(it)) }
                    } catch (t: Throwable) {
                        plugin.log("SemClipboardManager getClips hook: ${t.message}")
                    }
                }
            })
        }

        if (declares(type, "hasClip")) plugin.tryHook("SemClipboardManager#hasClip") {
            XposedHelpers.findAndHookMethod(type, "hasClip", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        if (param.result != true) return
                        if (plugin.isCurrentFieldSecure && plugin.prefs.secureClipboard) {
                            plugin.log("blocked SemClipboardManager.hasClip")
                            param.result = false
                        }
                    } catch (t: Throwable) {
                        plugin.log("SemClipboardManager hasClip hook: ${t.message}")
                    }
                }
            })
        }
    }

    private fun singleClipHook(plugin: PluginEntry, name: String) = object : XC_MethodHook() {
        override fun afterHookedMethod(param: MethodHookParam) {
            try {
                if (shouldBlock(plugin, asClipData(param.result))) {
                    plugin.log("blocked SemClipboardManager.$name")
                    param.result = null
                }
            } catch (t: Throwable) {
                plugin.log("SemClipboardManager $name hook: ${t.message}")
            }
        }
    }

    // SemClipData wraps the AOSP clip, so the sensitivity rules stay the same.
    private fun asClipData(value: Any?): ClipData? = try {
        if (value == null) null else XposedHelpers.callMethod(value, "getClipData") as? ClipData
    } catch (t: Throwable) {
        null
    }

    private fun rewriteArgs(plugin: PluginEntry, param: XC_MethodHook.MethodHookParam) {
        try {
            if (param.args.size < 5) return
            val rewrite = rewriteQuery(
                selection = param.args[2]?.toString(),
                selectionArgs = param.args[3] as? Array<String>,
                sortOrder = param.args[4]?.toString(),
                clipSize = plugin.prefs.clipboardTextSize,
                clipTimeMillis = plugin.prefs.clipboardTextTime,
                nowMillis = System.currentTimeMillis()
            )
            rewrite.selectionArgs?.let { param.args[3] = it }
            rewrite.sortOrder?.let { param.args[4] = it }
        } catch (t: Throwable) {
            plugin.log("query rewrite: ${t.message}")
        }
    }

    private fun rewriteHook(plugin: PluginEntry) = object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) = rewriteArgs(plugin, param)
    }

    private fun blockInsert(plugin: PluginEntry, param: XC_MethodHook.MethodHookParam, values: ContentValues?) {
        try {
            if (!plugin.prefs.secureClipboard || values == null) return
            if (plugin.isCurrentFieldSecure) {
                plugin.log("blocked insert: secure field")
                param.result = null
                return
            }
            // keep types: a stringified long timestamp would match the card rule
            if (PreferencesManager.containsSensitiveClip(values.keySet().associateWith { values.get(it) })) {
                plugin.log("blocked insert: sensitive text")
                param.result = null
            }
        } catch (t: Throwable) {
            plugin.log("insert hook: ${t.message}")
        }
    }

    private fun isClipUri(uri: Uri?): Boolean =
        uri?.toString()?.lowercase()?.contains("clipboard") == true

    private fun hookContentResolver(plugin: PluginEntry, cl: ClassLoader) {
        fun onQuery(param: XC_MethodHook.MethodHookParam) {
            if (isClipUri(param.args[0] as? Uri)) rewriteArgs(plugin, param)
        }

        plugin.tryHook("ContentResolver#query") {
            findAndHookMethod("android.content.ContentResolver", cl, "query",
                Uri::class.java, Array<String>::class.java, String::class.java,
                Array<String>::class.java, String::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) = onQuery(param)
                })
        }

        if (android.os.Build.VERSION.SDK_INT >= 26) plugin.tryHook("ContentResolver#query(CancellationSignal)") {
            findAndHookMethod("android.content.ContentResolver", cl, "query",
                Uri::class.java, Array<String>::class.java, String::class.java,
                Array<String>::class.java, String::class.java,
                CancellationSignal::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) = onQuery(param)
                })
        }

        plugin.tryHook("ContentResolver#insert") {
            findAndHookMethod("android.content.ContentResolver", cl, "insert",
                Uri::class.java, ContentValues::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (isClipUri(param.args[0] as? Uri)) {
                            blockInsert(plugin, param, param.args[1] as? ContentValues)
                        }
                    }
                })
        }
    }

    private fun hookProvider(plugin: PluginEntry, cl: ClassLoader, provider: Class<*>) {
        // fallback init path only; the guard stops a re-init on every provider
        // recreation
        plugin.tryHook("ClipboardContentProvider#onCreate") {
            findAndHookMethod(provider, "onCreate", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        val context = XposedHelpers.callMethod(param.thisObject, "getContext") as? Context ?: return
                        if (!PluginEntry.isInitialized.compareAndSet(false, true)) return
                        plugin.logAlways("context from provider#onCreate")
                        plugin.initializeKeyFlux(context, cl)
                    } catch (t: Throwable) {
                        plugin.logAlways("provider#onCreate: ${t.message}")
                    }
                }
            })
        }

        // both overloads: newer builds override the CancellationSignal one and
        // hooking a single one silently stops applying retention
        plugin.tryHook("ClipboardContentProvider#query") {
            findAndHookMethod(provider, "query",
                Uri::class.java, Array<String>::class.java, String::class.java,
                Array<String>::class.java, String::class.java,
                rewriteHook(plugin))
        }

        // the signal overload arrived with API 26, and only Gboard builds that
        // override it benefit: the framework one delegates to the five-arg call
        // above, which is hooked either way
        if (android.os.Build.VERSION.SDK_INT >= 26 &&
            declares(provider, "query", Uri::class.java, Array<String>::class.java, String::class.java,
                Array<String>::class.java, String::class.java, CancellationSignal::class.java)) {
            plugin.tryHook("ClipboardContentProvider#query(CancellationSignal)") {
                findAndHookMethod(provider, "query",
                    Uri::class.java, Array<String>::class.java, String::class.java,
                    Array<String>::class.java, String::class.java,
                    CancellationSignal::class.java,
                    rewriteHook(plugin))
            }
        }

        plugin.tryHook("ClipboardContentProvider#insert") {
            findAndHookMethod(provider, "insert",
                Uri::class.java, ContentValues::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) =
                        blockInsert(plugin, param, param.args[1] as? ContentValues)
                })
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
            findAndHookMethod("android.inputmethodservice.InputMethodService", cl, "onStartInput",
                android.view.inputmethod.EditorInfo::class.java, Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        try {
                            val info = param.args[0] as? android.view.inputmethod.EditorInfo ?: return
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

                            // the flag exists from API 26
                            if (plugin.prefs.forceIncognito && android.os.Build.VERSION.SDK_INT >= 26) {
                                info.imeOptions = info.imeOptions or
                                    android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                            }
                        } catch (t: Throwable) {
                            plugin.log("onStartInput hook: ${t.message}")
                        }
                    }
                })
        }

        plugin.tryHook("InputMethodService#onFinishInput") {
            findAndHookMethod("android.inputmethodservice.InputMethodService", cl, "onFinishInput",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        // otherwise the next field inherits "secure" or the previous app's profile
                        plugin.isCurrentFieldSecure = false
                        plugin.currentPackage = null
                    }
                })
        }
    }
}
