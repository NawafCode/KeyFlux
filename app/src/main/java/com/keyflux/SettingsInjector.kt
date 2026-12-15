package com.keyflux

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy

// Injects the KeyFlux rows into Gboard's settings screen.
//
// The methods that inflate preferences from XML are obfuscated (bb, bc, ...), so
// they are matched by signature: (int) and (int, PreferenceGroup). After every
// inflate the screen is checked and the main one gets the rows.
internal class SettingsInjector(private val plugin: PluginEntry) {

    private val prefUI get() = plugin.prefUI

    private companion object {
        // ETag conditional requests return 304 for free on GitHub, so a short
        // cooldown lets new releases show up quickly without burning quota.
        const val CHECK_INTERVAL_MS = 60L * 1000
    }

    private fun log(str: String) = plugin.log(str)

    // --- hook ---

    private fun loadersOf(clazz: Class<*>, groupClass: Class<*>?): List<java.lang.reflect.Method> {
        val out = ArrayList<java.lang.reflect.Method>()
        for (method in clazz.declaredMethods) {
            if (Modifier.isAbstract(method.modifiers) || Modifier.isPrivate(method.modifiers)) continue
            if (method.returnType != Void.TYPE) continue
            val params = method.parameterTypes
            val fromResource = params.size == 1 && params[0] == Int::class.javaPrimitiveType &&
                method.name != "addPreferencesFromResource"
            val intoGroup = params.size == 2 && params[0] == Int::class.javaPrimitiveType &&
                groupClass != null && groupClass.isAssignableFrom(params[1])
            if (fromResource || intoGroup) {
                out.add(method)
                log("loader found: ${clazz.name}#${method.name}")
            }
        }
        return out
    }

    fun hookPreferenceFragments(classLoader: ClassLoader) {
        if (plugin.preferenceHooksApplied) return

        val groupClass = try {
            XposedHelpers.findClass("androidx.preference.PreferenceGroup", classLoader)
        } catch (t: Throwable) {
            null
        }

        var hookedAny = false
        for (className in listOf(
            "com.google.android.libraries.inputmethod.preferencewidgets.CommonPreferenceFragment",
            "androidx.preference.PreferenceFragmentCompat",
            "android.support.v7.preference.PreferenceFragmentCompat"
        )) {
            try {
                val clazz = XposedHelpers.findClass(className, classLoader)

                val methods = ArrayList<java.lang.reflect.Method>()
                try {
                    methods.add(
                        XposedHelpers.findMethodExact(clazz, "addPreferencesFromResource", Int::class.javaPrimitiveType)
                    )
                } catch (t: Throwable) {
                    log("no addPreferencesFromResource in $className")
                }
                methods.addAll(loadersOf(clazz, groupClass))
                if (methods.isEmpty()) continue

                val hook = object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        try {
                            onScreenLoaded(param, groupClass, classLoader)
                        } catch (t: Throwable) {
                            log("injection failed: ${t.message}")
                        }
                    }
                }
                for (method in methods) {
                    XposedBridge.hookMethod(method, hook)
                    hookedAny = true
                }
            } catch (t: Throwable) {
                log("hook $className failed: ${t.message}")
            }
        }
        if (hookedAny) plugin.preferenceHooksApplied = true
    }

    private fun onScreenLoaded(
        param: XC_MethodHook.MethodHookParam,
        groupClass: Class<*>?,
        classLoader: ClassLoader
    ) {
        val fragment = param.thisObject
        val screen = if (param.args.size >= 2 && groupClass?.isInstance(param.args[1]) == true) {
            param.args[1]
        } else {
            prefUI.getPreferenceScreen(fragment, classLoader)
        } ?: return

        val context = prefUI.getFragmentContext(fragment) ?: return

        if (plugin.prefs.logSwitch) dump(screen, "  ")

        // Heading rows keep their key in the resolved field, not in getKey, so
        // before this every findPreference on them returns null and a marker
        // check silently says "not the main screen".
        prefUI.resolveChildrenField(screen)
        prefUI.resolveHeaderKeyField(screen)

        val headers = prefUI.headerKeys(screen)
        val hasMarker = headers.any { SectionProfile.isMarker(it) }
        // the injector's own first row, not a findPreference by key
        val injected = headers.any { it.startsWith("keyflux_") }
        log("screen: headers=${headers.size} marker=$hasMarker injected=$injected " +
            "keyField=${prefUI.rowKeyFieldName}")
        if (!PluginEntry.shouldInjectSettings(hasMarker, injected)) return
        // When row keys are readable, `injected` already tells whether this screen
        // holds KeyFlux rows; re-inflating the same PreferenceScreen after returning
        // from a sub-screen wipes them out, so allow re-injection then.
        if (prefUI.rowKeyFieldName == null && screen in plugin.injectedScreens) return
        inject(screen, context, classLoader)
        plugin.injectedScreens.add(screen)
        if (plugin.prefs.logSwitch) log("after inject: ${prefUI.headerKeys(screen).size} keyed rows")
    }

    private fun dump(group: Any, indent: String, depth: Int = 0) {
        if (depth > 8 || !prefUI.isPreferenceGroup(group)) return
        for (i in 0 until prefUI.getPreferenceCount(group)) {
            val pref = prefUI.getPreference(group, i) ?: continue
            // Field names matter as much as the key here: a null key means the
            // key accessor was guessed wrong, not that the row is empty.
            val strings = prefUI.stringFields(pref).joinToString(",") { "${it.first}=${it.second}" }
            log("${indent}${pref.javaClass.name} key=${prefUI.getPreferenceKey(pref)} fields=[$strings]")
            if (prefUI.isPreferenceGroup(pref) && prefUI.getPreferenceCount(pref) > 0) {
                dump(pref, "$indent  ", depth + 1)
            }
        }
    }

    // --- injection ---

    private fun inject(screen: Any, context: Context, classLoader: ClassLoader) {
        val prefClass = XposedHelpers.findClass("androidx.preference.Preference", classLoader)
        val switchClass = try {
            XposedHelpers.findClass("androidx.preference.SwitchPreferenceCompat", classLoader)
        } catch (e: Throwable) {
            XposedHelpers.findClass("androidx.preference.SwitchPreference", classLoader)
        }

        try {
            prefUI.resolveChildrenField(screen)
            prefUI.resolveHeaderKeyField(screen)
        } catch (t: Throwable) {
            log("resolve headers failed: ${t.message}")
        }
        prefUI.resolveTextRoles(screen, prefClass, context)
        prefUI.resolveKeyAccessors(screen, prefClass, context)
        prefUI.resolveBoolRoles(screen, prefClass, context)
        prefUI.resolveListenerFields(prefClass)

        fun attachListener(pref: Any, click: Boolean, handle: (Array<out Any?>?) -> Boolean) {
            val iface = prefUI.listenerType(pref, click, classLoader)
            if (iface == null) {
                log("listener type unknown")
                return
            }
            val proxy = Proxy.newProxyInstance(classLoader, arrayOf(iface)) { self, method, args ->
                if (method.declaringClass != Any::class.java) {
                    handle(args)
                } else {
                    when (method.name) {
                        "toString" -> "KeyFlux listener"
                        "hashCode" -> System.identityHashCode(self)
                        "equals" -> self === args?.firstOrNull()
                        else -> null
                    }
                }
            }
            if (click) prefUI.setOnPreferenceClickListener(pref, proxy)
            else prefUI.setOnPreferenceChangeListener(pref, proxy)
        }

        // Info rows share the base layout, differ in what a tap does.
        fun actionRow(key: String, title: String, summary: String, onClick: () -> Boolean): Any {
            val pref = prefUI.newPreference(prefClass, context)
            prefUI.setPreferenceKey(pref, key)
            prefUI.setPreferenceTitle(pref, title)
            prefUI.setPreferenceSummary(pref, summary)
            prefUI.setPreferencePersistent(pref, false)
            attachListener(pref, click = true) { onClick() }
            return pref
        }

        fun unavailableReason(key: String): String? =
            FeatureStatus.unavailableReasonKey(
                key, plugin.failedHooks, plugin.unavailableFlags, plugin.versionCode
            )?.let { Localization.getString(it) }

        // base row: key, title, summary, no persistence (KeyFlux owns the values)
        fun newPref(key: String): Any {
            val pref = prefUI.newPreference(prefClass, context)
            prefUI.setPreferenceKey(pref, key)
            prefUI.setPreferenceTitle(pref, Localization.getString(key + "_title"))
            prefUI.setPreferencePersistent(pref, false)
            return pref
        }

        val initialChecked = ArrayList<Pair<Any, Boolean>>()

        fun createSwitch(key: String, fallback: Boolean): Any {
            val pref = prefUI.newPreference(switchClass, context)
            prefUI.setPreferenceKey(pref, key)
            prefUI.setPreferenceTitle(pref, Localization.getString(key + "_title"))
            prefUI.setPreferenceSummary(pref, Localization.getString(key + "_summary"))
            // Disable persistence before attaching so androidx never reads or writes
            // Gboard's default SharedPreferences; checked is applied after attach so
            // onSetInitialValue(null) cannot reset it to false.
            val checked = plugin.prefs.prefsMap[key] as? Boolean ?: fallback
            prefUI.setPreferencePersistent(pref, false)
            initialChecked.add(pref to checked)

            attachListener(pref, click = false) { args ->
                val value = if (args?.size == 1) args[0] else args?.getOrNull(1)
                val enabled = value as? Boolean ?: false
                plugin.prefs.savePreference(context, key, enabled)
                plugin.prefs.prefsMap[key] = enabled
                true
            }
            unavailableReason(key)?.let {
                prefUI.setPreferenceEnabled(pref, false)
                prefUI.setPreferenceSummary(pref, it)
            }
            return pref
        }

        fun createNumber(key: String, fallback: String): Any {
            val pref = newPref(key)
            val title = Localization.getString(key + "_title")
            val template = Localization.getString(key + "_summary")

            fun currentText(): String {
                val raw = plugin.prefs.prefsMap[key] ?: fallback
                if (key != "keyflux_clip_days") return raw.toString()
                val days = (raw as? Number)?.toInt() ?: raw.toString().toIntOrNull() ?: 0
                return if (days <= 0) Localization.getString("forever")
                else "$days " + Localization.getString("days")
            }

            fun refresh() {
                val text = try {
                    template.format(currentText())
                } catch (e: Exception) {
                    template
                }
                prefUI.setPreferenceSummary(pref, text)
            }
            val reason = unavailableReason(key)
            if (reason != null) {
                prefUI.setPreferenceEnabled(pref, false)
                prefUI.setPreferenceSummary(pref, reason)
            } else {
                refresh()
            }

            attachListener(pref, click = true) {
                val activity = context as? Activity
                if (activity == null) {
                    true
                } else {
                    val input = EditText(activity)
                    input.inputType = InputType.TYPE_CLASS_NUMBER
                    input.setText((plugin.prefs.prefsMap[key] ?: fallback).toString())

                    android.app.AlertDialog.Builder(activity)
                        .setTitle(title)
                        .setView(input)
                        .setPositiveButton(android.R.string.ok) { _, _ ->
                            val value = PreferencesManager.sanitizeNumericInput(key, input.text.toString())
                            if (value == null) {
                                Toast.makeText(
                                    activity, Localization.getString("invalid_number"), Toast.LENGTH_SHORT
                                ).show()
                            } else {
                                plugin.prefs.savePreference(context, key, value)
                                plugin.prefs.prefsMap[key] = value
                                refresh()
                            }
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                    true
                }
            }
            return pref
        }

        // opens Gboard's app info page so the user can force stop it
        fun createForceStop(): Any {
            val pref = prefUI.newPreference(prefClass, context)
            prefUI.setPreferenceKey(pref, PreferenceSpecs.KEY_FORCE_STOP)
            prefUI.setPreferenceTitle(pref, Localization.getString("force_stop_title"))
            prefUI.setPreferenceSummary(pref, Localization.getString("force_stop_summary"))
            attachListener(pref, click = true) {
                try {
                    context.startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                            .setData(Uri.parse("package:${PluginEntry.PACKAGE_NAME}"))
                    )
                } catch (e: Exception) {
                    log("open app settings failed: ${e.message}")
                }
                true
            }
            return pref
        }

        // per-app overrides: picker for last app, profiled apps, or all installed apps
        fun createProfileManager(): Any = actionRow(
            PreferenceSpecs.KEY_PROFILE_MANAGER,
            Localization.getString("profile_manager_title"),
            Localization.getString("profile_manager_summary")
        ) {
            val activity = context as? Activity
            if (activity != null) showProfilePicker(activity, context)
            true
        }

        // custom ;name text macro manager
        fun createMacroManager(): Any = actionRow(
            PreferenceSpecs.KEY_MACRO_MANAGER,
            Localization.getString("macro_manager_title"),
            Localization.getString("macro_manager_summary")
        ) {
            val activity = context as? Activity
            if (activity != null) showMacroManager(activity, context)
            true
        }

        fun createStatusReport(): Any {
            val items = FeatureStatus.items(
                prefs = plugin.prefs.prefsMap,
                failedHooks = plugin.failedHooks,
                unavailable = plugin.unavailableFlags,
                versionCode = plugin.versionCode,
                title = { key -> Localization.getString(key + "_title") }
            )
            val summary = try {
                Localization.getString("status_summary").format(items.size)
            } catch (e: Exception) {
                Localization.getString("status_summary")
            }
            return actionRow(
                PreferenceSpecs.KEY_STATUS,
                Localization.getString("status_title"),
                summary
            ) {
                showReport(context, Localization.getString("status_title"), statusText(context))
                true
            }
        }

        fun createSupportedVersions(): Any {
            val newest = VersionCatalog.newestKnown()
            val summary = try {
                Localization.getString("supported_summary").format(newest?.versionName ?: "-")
            } catch (e: Exception) {
                Localization.getString("supported_summary")
            }
            return actionRow(
                PreferenceSpecs.KEY_SUPPORTED,
                Localization.getString("supported_title"),
                summary
            ) {
                showReport(context, Localization.getString("supported_title"), supportedText())
                true
            }
        }

        // The row starts with the cached summary (or "not checked yet") and
        // updates on the main thread when the background fetch finishes. Tapping
        // it or the top update banner opens the in-settings releases dialog.
        var updateRowPref: Any? = null
        var hasTopUpdateBanner = false

        fun createUpdateBanner(): Any? {
            val sp = plugin.prefs.getSafeSharedPreferences(context, "keyflux_hook")
            val releases = UpdateChecker.parseCache(sp.getString(UpdateChecker.KEY_UPDATE_RELEASES, null))
            val latestTag = UpdateChecker.latestRelease(releases)?.tag
                ?: sp.getString(UpdateChecker.KEY_LAST_TAG, null)
                ?: return null
            val localVersion = BuildConfig.VERSION_NAME
            if (!UpdateChecker.newer(latestTag, localVersion)) return null

            val title = try {
                Localization.getString("update_banner_title").format(latestTag)
            } catch (e: Exception) {
                Localization.getString("update_banner_title")
            }
            val summary = try {
                Localization.getString("update_banner_summary").format("v$localVersion")
            } catch (e: Exception) {
                Localization.getString("update_banner_summary")
            }
            hasTopUpdateBanner = true
            return actionRow(PreferenceSpecs.KEY_UPDATE_BANNER, title, summary) {
                showUpdatesDialog(context, updateRowPref)
                true
            }
        }

        fun createUpdateRow(): Any {
            lateinit var pref: Any
            pref = actionRow(
                PreferenceSpecs.KEY_UPDATE,
                Localization.getString("update_title"),
                Localization.getString("update_summary_unknown")
            ) {
                showUpdatesDialog(context, pref)
                true
            }
            updateRowPref = pref
            if (plugin.prefs.airplaneMode) {
                prefUI.setPreferenceSummary(pref, Localization.getString("update_airplane"))
                return pref
            }
            // KeyFlux's own version, not Gboard's: this compares module releases
            val localVersion = BuildConfig.VERSION_NAME
            val cached = plugin.prefs.getSafeSharedPreferences(context, "keyflux_hook")
            val checkedAt = cached.getLong(UpdateChecker.KEY_LAST_CHECK, 0L)
            val lastTag = cached.getString(UpdateChecker.KEY_LAST_TAG, null)
            val hasCachedList = cached.contains(UpdateChecker.KEY_UPDATE_RELEASES)
            if (lastTag != null && hasCachedList) {
                prefUI.setPreferenceSummary(pref, updateText(localVersion, lastTag))
                if (System.currentTimeMillis() - checkedAt < CHECK_INTERVAL_MS) return pref
            } else {
                prefUI.setPreferenceSummary(pref, Localization.getString("update_checking"))
            }
            Thread {
                val res = UpdateChecker.syncWithCache(cached, minIntervalMs = CHECK_INTERVAL_MS)
                val summary = res.fold(
                    onSuccess = { releases ->
                        val latest = UpdateChecker.latestRelease(releases)
                        if (latest != null) updateText(localVersion, latest.tag)
                        else Localization.getString("update_no_releases")
                    },
                    onFailure = { e ->
                        // a failed check is not cached, the next open retries
                        Localization.getString("update_failed").format(e.message ?: "?")
                    }
                )
                val discoveredNew = res.getOrNull()?.let(UpdateChecker::latestRelease)
                    ?.takeIf { UpdateChecker.newer(it.tag, localVersion) }
                val looper = Looper.getMainLooper()
                if (looper != null) Handler(looper).post {
                    prefUI.setPreferenceSummary(pref, summary)
                    if (discoveredNew != null && !hasTopUpdateBanner) {
                        Toast.makeText(context, updateText(localVersion, discoveredNew.tag), Toast.LENGTH_LONG).show()
                    }
                }
            }.start()
            return pref
        }

        val categoryClass = try {
            XposedHelpers.findClass("androidx.preference.PreferenceCategory", classLoader)
        } catch (e: Throwable) {
            try {
                XposedHelpers.findClass("android.support.v7.preference.PreferenceCategory", classLoader)
            } catch (e2: Throwable) {
                null
            }
        }

        val mainRows = ArrayList<Any>()
        val expRows = ArrayList<Any>()

        if (plugin.failedHooks.isNotEmpty()) {
            val warn = prefUI.newPreference(prefClass, context)
            prefUI.setPreferenceKey(warn, PreferenceSpecs.KEY_FAILED_HOOKS_WARNING)
            prefUI.setPreferenceTitle(warn, Localization.getString("warning_failed_hooks_title"))
            val template = Localization.getString("warning_failed_hooks_summary")
            val text = try {
                template.format(plugin.failedHooks.joinToString(", "))
            } catch (e: Exception) {
                template
            }
            prefUI.setPreferenceSummary(warn, text)
            prefUI.setPreferenceEnabled(warn, false)
            mainRows.add(warn)
        }

        createUpdateBanner()?.let { mainRows.add(it) }

        for (item in PreferenceSpecs.items) {
            // A toggle whose flags are all gone is a dead switch: showing it
            // disabled under the section that fed it only adds noise. The log
            // switch stays whatever happens, it is the way out of a bad state.
            if (item is PreferenceSpecs.Toggle && item.key != PreferenceSpecs.KEY_LOG_SWITCH &&
                FlagCatalog.featureFlags[item.key].orEmpty().isNotEmpty() &&
                !VersionCatalog.toggleAvailable(item.key, plugin.versionCode)
            ) {
                log("hiding ${item.key}: all flags gone from this build")
                continue
            }
            val pref = when (item) {
                is PreferenceSpecs.Toggle -> createSwitch(item.key, item.default)
                is PreferenceSpecs.Number -> createNumber(item.key, item.default)
                is PreferenceSpecs.Action -> when (item.key) {
                    PreferenceSpecs.KEY_STATUS -> createStatusReport()
                    PreferenceSpecs.KEY_SUPPORTED -> createSupportedVersions()
                    PreferenceSpecs.KEY_UPDATE -> createUpdateRow()
                    PreferenceSpecs.KEY_PROFILE_MANAGER -> createProfileManager()
                    PreferenceSpecs.KEY_MACRO_MANAGER -> createMacroManager()
                    PreferenceSpecs.KEY_FORCE_STOP -> createForceStop()
                    else -> {
                        log("unknown action key: ${item.key}")
                        continue
                    }
                }
            }
            mainRows.add(pref)
        }

        for (toggle in PreferenceSpecs.experimentalToggles) {
            if (!VersionCatalog.toggleAvailable(toggle.key, plugin.versionCode)) {
                log("hiding ${toggle.key}: all flags gone from this build")
                continue
            }
            expRows.add(createSwitch(toggle.key, toggle.default))
        }

        // Attach rows inside PreferenceCategory groups so Gboard renders the
        // section titles (empty categories are hidden); fall back to screen
        // directly if category attachment fails on a build.
        fun attachGroup(key: String, titleKey: String, rows: List<Any>) {
            if (rows.isEmpty()) return
            val category = if (categoryClass != null) {
                try {
                    val cat = prefUI.newPreference(categoryClass, context)
                    prefUI.setPreferenceKey(cat, key)
                    prefUI.setPreferenceTitle(cat, Localization.getString(titleKey))
                    if (prefUI.addPreference(screen, cat)) cat else null
                } catch (t: Throwable) {
                    log("category $key failed: ${t.message}")
                    null
                }
            } else {
                null
            }
            val target = category ?: screen
            for (row in rows) {
                if (!prefUI.addPreference(target, row) && target !== screen) {
                    prefUI.addPreference(screen, row)
                }
            }
        }

        attachGroup(PreferenceSpecs.KEY_MAIN_HEADER, "settings_header_main_title", mainRows)
        attachGroup(PreferenceSpecs.KEY_EXPERIMENTAL_HEADER, "settings_header_experimental_title", expRows)
        for ((row, checked) in initialChecked) prefUI.setPreferenceChecked(row, checked)
    }

    // --- per-app profiles & custom macros dialogs ---

    private fun appLabel(activity: Activity, pkg: String): String = try {
        activity.packageManager.getApplicationLabel(
            activity.packageManager.getApplicationInfo(pkg, 0)
        ).toString()
    } catch (t: Throwable) {
        pkg
    }

    private fun showProfilePicker(activity: Activity, prefsContext: Context) {
        val entries = ArrayList<Pair<String, String>>()
        val seen = HashSet<String>()

        val focused = plugin.lastFocusedPackage ?: plugin.currentPackage
        if (!focused.isNullOrEmpty() && focused != PluginEntry.PACKAGE_NAME) {
            seen.add(focused)
            val count = plugin.profiles[focused]?.size ?: 0
            val suffix = if (count > 0) " ($count)" else ""
            entries.add(focused to "${appLabel(activity, focused)}$suffix")
        }

        for (pkg in plugin.profiles.keys.sorted()) {
            if (!seen.add(pkg)) continue
            val count = plugin.profiles[pkg]?.size ?: 0
            entries.add(pkg to "${appLabel(activity, pkg)} ($count)")
        }

        val labels = entries.map { it.second }.toMutableList()
        labels.add(Localization.getString("profile_all_apps"))

        android.app.AlertDialog.Builder(activity)
            .setTitle(Localization.getString("profile_pick_app"))
            .setItems(labels.toTypedArray()) { _, which ->
                if (which < entries.size) {
                    showProfileEditor(activity, prefsContext, entries[which].first)
                } else {
                    showAllAppsPicker(activity, prefsContext)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // Runs inside the host keyboard's process, which owns package visibility.
    @android.annotation.SuppressLint("QueryPermissionsNeeded")
    private fun showAllAppsPicker(activity: Activity, prefsContext: Context) {
        val pm = activity.packageManager
        val launchIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = try {
            pm.queryIntentActivities(launchIntent, 0)
                .mapNotNull { it.activityInfo?.packageName }
                .distinct()
                .filter { it != PluginEntry.PACKAGE_NAME }
                .map { pkg -> pkg to appLabel(activity, pkg) }
                .sortedBy { it.second.lowercase() }
        } catch (t: Throwable) {
            emptyList()
        }

        if (apps.isEmpty()) {
            android.app.AlertDialog.Builder(activity)
                .setTitle(Localization.getString("profile_manager_title"))
                .setMessage(Localization.getString("profile_no_app"))
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }

        android.app.AlertDialog.Builder(activity)
            .setTitle(Localization.getString("profile_pick_app"))
            .setItems(apps.map { it.second }.toTypedArray()) { _, which ->
                showProfileEditor(activity, prefsContext, apps[which].first)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // checkbox editor for one app's live toggle + flag overrides
    private fun showProfileEditor(activity: Activity, prefsContext: Context, pkg: String) {
        val current = plugin.profiles[pkg].orEmpty()
        val scroll = ScrollView(activity)
        val list = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val boxes = ArrayList<Pair<String, CheckBox>>()

        val defaults = (PreferenceSpecs.items + PreferenceSpecs.experimentalToggles)
            .filterIsInstance<PreferenceSpecs.Toggle>()
            .associate { it.key to it.default }

        val editable = PerAppProfiles.liveToggleKeys + FlagCatalog.featureFlags.keys.sorted()

        for (toggle in editable) {
            val override = if (toggle in PerAppProfiles.liveToggleKeys) {
                current[toggle] as? Boolean
            } else {
                val firstFlag = FlagCatalog.featureFlags[toggle]?.firstOrNull()
                current[firstFlag] as? Boolean
            }
            val global = plugin.prefs.prefsMap[toggle] as? Boolean ?: defaults[toggle] ?: false
            val box = CheckBox(activity)
            box.text = Localization.getString(toggle + "_title")
            box.isChecked = override ?: global
            list.addView(box)
            boxes.add(toggle to box)
        }
        scroll.addView(list)

        android.app.AlertDialog.Builder(activity)
            .setTitle(appLabel(activity, pkg))
            .setView(scroll)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val differing = boxes.mapNotNull { (toggle, box) ->
                    val global = plugin.prefs.prefsMap[toggle] as? Boolean ?: defaults[toggle] ?: false
                    if (box.isChecked != global) toggle to box.isChecked else null
                }.toMap()
                val profile = PerAppProfiles.buildProfile(differing)
                val next = plugin.profiles.toMutableMap()
                if (profile.isEmpty()) next.remove(pkg) else next[pkg] = profile
                plugin.profiles = next
                plugin.prefs.savePreference(prefsContext, PerAppProfiles.PREF_KEY, PerAppProfiles.serialize(next))
            }
            .setNeutralButton(Localization.getString("profile_remove")) { _, _ ->
                android.app.AlertDialog.Builder(activity)
                    .setTitle(appLabel(activity, pkg))
                    .setMessage(Localization.getString("profile_delete_confirm"))
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        val next = plugin.profiles.toMutableMap()
                        next.remove(pkg)
                        plugin.profiles = next
                        plugin.prefs.savePreference(
                            prefsContext, PerAppProfiles.PREF_KEY, PerAppProfiles.serialize(next)
                        )
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showMacroManager(activity: Activity, prefsContext: Context) {
        val entries = plugin.userMacros.entries.sortedBy { it.key }
        val builder = android.app.AlertDialog.Builder(activity)
            .setTitle(Localization.getString("macro_manager_title"))
            .setPositiveButton(Localization.getString("macro_add")) { _, _ ->
                showAddMacroDialog(activity, prefsContext)
            }
            .setNegativeButton(android.R.string.cancel, null)

        if (entries.isEmpty()) {
            builder.setMessage(Localization.getString("macro_empty"))
        } else {
            val labels = entries.map { (name, value) ->
                val preview = if (value.length > 40) value.take(40) + "..." else value
                "${MacroEngine.DEFAULT_PREFIX}$name -> $preview"
            }.toTypedArray()
            builder.setItems(labels) { _, which ->
                val key = entries[which].key
                android.app.AlertDialog.Builder(activity)
                    .setTitle("${MacroEngine.DEFAULT_PREFIX}$key")
                    .setMessage(Localization.getString("macro_delete_confirm"))
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        val next = plugin.userMacros.toMutableMap()
                        next.remove(key)
                        plugin.userMacros = next
                        plugin.prefs.savePreference(
                            prefsContext, MacroEngine.PREF_USER_MACROS, MacroEngine.serialize(next)
                        )
                        showMacroManager(activity, prefsContext)
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
        builder.show()
    }

    private fun showAddMacroDialog(activity: Activity, prefsContext: Context) {
        val container = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val nameInput = EditText(activity).apply {
            hint = Localization.getString("macro_name_hint")
            isSingleLine = true
        }
        val valueInput = EditText(activity).apply {
            hint = Localization.getString("macro_value_hint")
        }
        container.addView(nameInput)
        container.addView(valueInput)

        android.app.AlertDialog.Builder(activity)
            .setTitle(Localization.getString("macro_add"))
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val name = MacroEngine.normalizeName(nameInput.text.toString())
                val value = valueInput.text.toString()
                if (name == null || value.isEmpty()) {
                    Toast.makeText(activity, Localization.getString("macro_invalid"), Toast.LENGTH_SHORT).show()
                } else {
                    val next = plugin.userMacros.toMutableMap()
                    next[name] = value
                    plugin.userMacros = next
                    plugin.prefs.savePreference(
                        prefsContext, MacroEngine.PREF_USER_MACROS, MacroEngine.serialize(next)
                    )
                    showMacroManager(activity, prefsContext)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // --- info and update rows ---

    // What the user reads before trusting a toggle: derived from the same
    // FeatureStatus the injector uses to disable rows.
    private fun statusText(context: Context): String {
        val items = FeatureStatus.items(
            prefs = plugin.prefs.prefsMap,
            failedHooks = plugin.failedHooks,
            unavailable = plugin.unavailableFlags,
            versionCode = plugin.versionCode,
            title = { key -> Localization.getString(key + "_title") }
        )
        val stateName = mapOf(
            FeatureStatus.State.ON to Localization.getString("state_on"),
            FeatureStatus.State.PARTIAL to Localization.getString("state_partial"),
            FeatureStatus.State.OFF to Localization.getString("state_off"),
            FeatureStatus.State.MISSING to Localization.getString("state_missing"),
            FeatureStatus.State.NO_HOOK to Localization.getString("state_nohook")
        )
        val body = items.joinToString("\n\n") { item ->
            val lines = arrayListOf(
                Localization.getString(item.toggle + "_title"),
                stateName[item.state].orEmpty()
            )
            item.note?.let { lines.add(it) }
            item.caveat?.let { lines.add("! " + it) }
            lines.joinToString("\n")
        }
        val versionInfo = CompatibilityManager.getVersionName(context) + " (" +
            VersionCatalog.profileName(plugin.versionCode) + ")"
        val head = try {
            Localization.getString("status_body").format(versionInfo)
        } catch (e: Exception) {
            "Gboard $versionInfo"
        }
        return "$head\n\n$body"
    }

    private fun supportedText(): String {
        val lines = VersionCatalog.known.values.sortedByDescending { it.versionCode }
            .joinToString("\n") { "${it.versionName}  (${it.kind})" }
        return try {
            Localization.getString("supported_body").format(lines)
        } catch (e: Exception) {
            lines
        }
    }

    private fun updateText(localVersion: String, tag: String): String =
        if (tag.isNotEmpty() && UpdateChecker.newer(tag, localVersion)) {
            Localization.getString("update_new").format(tag)
        } else {
            Localization.getString("update_latest")
        }

    private fun showUpdatesDialog(context: Context, updatePref: Any?) {
        val sp = plugin.prefs.getSafeSharedPreferences(context, "keyflux_hook")
        val localVersion = BuildConfig.VERSION_NAME
        val activity = context as? Activity
        if (activity == null) {
            val url = sp.getString(UpdateChecker.KEY_UPDATE_APK, null)
                ?: sp.getString(UpdateChecker.KEY_UPDATE_PAGE, null)
                ?: UpdateChecker.RELEASES_PAGE
            openUrl(context, url)
            return
        }

        val density = activity.resources.displayMetrics.density
        val pad = (18 * density).toInt()
        val bodyView = TextView(activity).apply {
            textSize = 14f
            setTextIsSelectable(true)
        }
        val openPageBtn = Button(activity).apply {
            text = Localization.getString("update_open_github")
            isAllCaps = false
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (10 * density).toInt(), pad, (6 * density).toInt())
            addView(bodyView)
            addView(
                openPageBtn,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (12 * density).toInt() }
            )
        }
        val container = ScrollView(activity).apply { addView(content) }

        var currentReleases = UpdateChecker.parseCache(sp.getString(UpdateChecker.KEY_UPDATE_RELEASES, null))
        var latestApkUrl: String? = null
        var latestTag = ""
        var pageUrl = sp.getString(UpdateChecker.KEY_UPDATE_PAGE, null)?.takeIf(UpdateChecker::isSafeUrl)
            ?: UpdateChecker.RELEASES_PAGE

        fun installedLine(): String = try {
            Localization.getString("update_installed_line").format("v$localVersion")
        } catch (e: Exception) {
            "v$localVersion"
        }

        var dialog: android.app.AlertDialog? = null

        fun render(releases: List<UpdateChecker.Release>, statusOverride: String? = null) {
            currentReleases = releases
            val latest = UpdateChecker.latestRelease(releases)
            latestTag = latest?.tag ?: sp.getString(UpdateChecker.KEY_LAST_TAG, null).orEmpty()
            pageUrl = latest?.pageUrl ?: sp.getString(UpdateChecker.KEY_UPDATE_PAGE, null) ?: UpdateChecker.RELEASES_PAGE
            val apkUrl = (latest?.apkUrl ?: sp.getString(UpdateChecker.KEY_UPDATE_APK, null))
                ?.takeIf(UpdateChecker::isAllowedApkUrl)
            latestApkUrl = apkUrl

            val statusLine = statusOverride ?: when {
                plugin.prefs.airplaneMode && latest == null -> Localization.getString("update_airplane")
                latest != null -> updateText(localVersion, latest.tag)
                else -> Localization.getString("update_summary_unknown")
            }
            bodyView.text = UpdateChecker.formatReleasesDialog(
                releases = releases,
                installedLine = installedLine(),
                statusLine = statusLine,
                emptyReleasesText = Localization.getString("update_no_releases"),
                emptyNotesText = Localization.getString("update_no_notes")
            )
            openPageBtn.visibility = if (apkUrl != null) android.view.View.VISIBLE else android.view.View.GONE
            dialog?.getButton(android.app.AlertDialog.BUTTON_POSITIVE)?.text =
                Localization.getString(if (apkUrl != null) "update_download_apk" else "update_open_github")
        }

        openPageBtn.setOnClickListener { openUrl(activity, pageUrl) }

        val built = android.app.AlertDialog.Builder(activity)
            .setTitle(Localization.getString("update_dialog_title"))
            .setView(container)
            .setPositiveButton(Localization.getString("update_open_github")) { _, _ ->
                val apk = latestApkUrl
                if (apk != null && UpdateChecker.isAllowedApkUrl(apk)) {
                    launchInAppUpdate(activity, apk, latestTag)
                } else {
                    openUrl(activity, pageUrl)
                }
            }
            .setNeutralButton(Localization.getString("update_check_now"), null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog = built

        fun refreshFromGithub() {
            if (plugin.prefs.airplaneMode) {
                Toast.makeText(activity, Localization.getString("update_airplane"), Toast.LENGTH_SHORT).show()
                return
            }
            render(currentReleases, Localization.getString("update_checking"))
            Thread {
                val res = UpdateChecker.syncWithCache(sp, minIntervalMs = 0L)
                val looper = Looper.getMainLooper() ?: return@Thread
                Handler(looper).post {
                    res.fold(
                        onSuccess = { fetched ->
                            val latest = UpdateChecker.latestRelease(fetched)
                            val rowSummary = if (latest != null) updateText(localVersion, latest.tag)
                            else Localization.getString("update_no_releases")
                            updatePref?.let { prefUI.setPreferenceSummary(it, rowSummary) }
                            if (built.isShowing && !activity.isFinishing) render(fetched)
                        },
                        onFailure = { e ->
                            val err = Localization.getString("update_failed").format(e.message ?: "?")
                            updatePref?.let { prefUI.setPreferenceSummary(it, err) }
                            if (built.isShowing && !activity.isFinishing) render(currentReleases, err)
                        }
                    )
                }
            }.start()
        }

        built.show()
        render(currentReleases)
        built.getButton(android.app.AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
            refreshFromGithub()
        }
        if (currentReleases.isEmpty() && !plugin.prefs.airplaneMode) {
            refreshFromGithub()
        }
    }

    private fun launchInAppUpdate(context: Context, apkUrl: String, tag: String) {
        if (plugin.prefs.airplaneMode) {
            Toast.makeText(context, Localization.getString("update_airplane"), Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent()
            .setClassName(BuildConfig.APPLICATION_ID, "${BuildConfig.APPLICATION_ID}.UpdateInstallerActivity")
            .putExtra(UpdateInstallerActivity.EXTRA_APK_URL, apkUrl)
            .putExtra(UpdateInstallerActivity.EXTRA_TAG, tag)
        if (context !is android.app.Activity) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(intent)
        } catch (t: Throwable) {
            log("in-app updater launch failed: ${t.message}")
            openUrl(context, apkUrl)
        }
    }

    private fun openUrl(context: Context, url: String): Boolean {
        if (!UpdateChecker.isSafeUrl(url)) {
            log("blocked non-https url")
            return false
        }
        return try {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        } catch (t: Throwable) {
            log("open $url failed: ${t.message}")
            false
        }
    }

    private fun showReport(context: Context, title: String, text: String) {
        val activity = context as? Activity
        if (activity != null) {
            android.app.AlertDialog.Builder(activity)
                .setTitle(title)
                .setMessage(text)
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }
        // no activity, so the user copies it from the log instead
        log("$title\n$text")
        Toast.makeText(context, title, Toast.LENGTH_LONG).show()
    }
}
