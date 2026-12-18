package com.keyflux.ui

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.preference.EditTextPreference
import android.preference.Preference
import android.preference.PreferenceCategory
import android.preference.PreferenceFragment
import android.preference.SwitchPreference
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.Toast
import com.keyflux.BuildConfig
import com.keyflux.PluginEntry
import com.keyflux.config.FeatureStatus
import com.keyflux.config.PerAppProfiles
import com.keyflux.config.PreferenceSpecs
import com.keyflux.config.PreferencesManager
import com.keyflux.config.RemotePrefsStore
import com.keyflux.config.VersionCatalog
import com.keyflux.util.MacroEngine
import com.keyflux.util.UpdateChecker
import java.util.concurrent.Executors

// Standalone KeyFlux settings screen, opened from the Xposed manager or the
// "Additional settings" row in App Info.
//
// Backed solely by libxposed API 102 XposedService#getRemotePreferences via
// RemotePrefsStore (unidirectional: SettingsActivity writes, Gboard reads).
// SettingsBridge is queried asynchronously only for read-only live diagnostics
// (hook health, version info, last focused app, and one-time v1.1.3 migration).
class SettingsActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            setTheme(android.R.style.Theme_DeviceDefault_DayNight)
        }
        super.onCreate(null)
        @Suppress("DEPRECATION")
        fragmentManager.beginTransaction().replace(android.R.id.content, SettingsFragment()).commit()
    }
}

@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class SettingsFragment : PreferenceFragment() {

    private companion object {
        const val UPDATE_CACHE_PREFS = "keyflux_update_cache"
        const val CHECK_INTERVAL_MS = 60L * 1000
    }

    private val bgExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "KeyFlux-settings-bg").apply { isDaemon = true }
    }

    private val rows = HashMap<String, Preference>()
    private lateinit var serviceBanner: Preference
    private lateinit var statusRow: Preference
    private lateinit var hotReloadRow: Preference
    private var macroRow: Preference? = null
    private var profileRow: Preference? = null
    private var updateRow: Preference? = null

    private var liveConnected = false
    private var liveFailedHooks: Set<String> = emptySet()
    private var liveUnavailableFlags: Set<String> = emptySet()
    private var liveVersionCode: Long = -1L
    private var liveVersionName: String = ""
    private var liveLastPackage: String? = null
    private var liveLegacyPrefs: Map<String, Any>? = null

    private val serviceListener: () -> Unit = {
        activity?.runOnUiThread {
            if (!isAdded) return@runOnUiThread
            maybeMigrateLegacy()
            refreshFromStore()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RemotePrefsStore.ensureBound()

        val screen = preferenceManager.createPreferenceScreen(activity)
        preferenceScreen = screen

        serviceBanner = row("service_inactive")
        serviceBanner.isSelectable = false
        serviceBanner.order = -1

        val main = category("settings_header_main_title")
        hotReloadRow = buildHotReloadRow()
        for (item in PreferenceSpecs.items) {
            when (item) {
                is PreferenceSpecs.Toggle -> main.addPreference(switchRow(item.key))
                is PreferenceSpecs.Number -> main.addPreference(numberRow(item.key))
                is PreferenceSpecs.Action -> {
                    if (item.key == PreferenceSpecs.KEY_FORCE_STOP) {
                        main.addPreference(hotReloadRow)
                    }
                    buildActionRow(item.key)?.let { main.addPreference(it) }
                }
            }
        }

        val experimental = category("settings_header_experimental_title")
        for (item in PreferenceSpecs.experimentalToggles) {
            experimental.addPreference(switchRow(item.key))
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // target 35+ draws under the system bars unless the list makes room
        view.fitsSystemWindows = true
    }

    override fun onStart() {
        super.onStart()
        RemotePrefsStore.addServiceListener(serviceListener)
    }

    override fun onStop() {
        RemotePrefsStore.removeServiceListener(serviceListener)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        refreshFromStore()
        queryGboardStatusAsync()
        checkUpdatesQuietly()
    }

    override fun onDestroy() {
        bgExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun category(titleKey: String): PreferenceCategory {
        val group = PreferenceCategory(activity)
        group.title = Strings.get(activity, titleKey)
        preferenceScreen.addPreference(group)
        return group
    }

    private fun <T : Preference> fill(pref: T, key: String): T {
        pref.isPersistent = false
        pref.title = Strings.get(activity, key + "_title")
        pref.summary = Strings.get(activity, key + "_summary")
        return pref
    }

    private fun row(key: String) = fill(Preference(activity), key)

    private fun switchRow(key: String): Preference {
        val pref = fill(SwitchPreference(activity), key)
        pref.setOnPreferenceChangeListener { _, value ->
            val enabled = value as? Boolean ?: return@setOnPreferenceChangeListener false
            RemotePrefsStore.save(key, enabled)
        }
        rows[key] = pref
        return pref
    }

    private fun numberRow(key: String): Preference {
        val pref = fill(EditTextPreference(activity), key)
        pref.summary = null
        pref.dialogTitle = pref.title
        pref.editText.inputType = InputType.TYPE_CLASS_NUMBER
        pref.setOnPreferenceChangeListener { _, value ->
            val act = activity ?: return@setOnPreferenceChangeListener false
            val parsed = PreferencesManager.sanitizeNumericInput(key, value.toString())
            if (parsed == null) {
                Toast.makeText(act, Strings.get(act, "invalid_number"), Toast.LENGTH_SHORT).show()
                false
            } else {
                if (RemotePrefsStore.save(key, parsed)) {
                    pref.text = parsed.toString()
                    pref.summary = numberSummary(act, key, parsed.toString())
                }
                false
            }
        }
        rows[key] = pref
        return pref
    }

    private fun buildActionRow(key: String): Preference? = when (key) {
        PreferenceSpecs.KEY_MACRO_MANAGER -> row("macro_manager").apply {
            setOnPreferenceClickListener {
                val act = activity ?: return@setOnPreferenceClickListener true
                SettingsDialogs.showMacroManager(
                    activity = act,
                    currentMacros = {
                        MacroEngine.parse(RemotePrefsStore.readAll()[MacroEngine.PREF_USER_MACROS] as? String)
                    },
                    onSave = { next ->
                        RemotePrefsStore.save(MacroEngine.PREF_USER_MACROS, MacroEngine.serialize(next))
                    }
                )
                true
            }
            macroRow = this
        }
        PreferenceSpecs.KEY_PROFILE_MANAGER -> row("profile_manager").apply {
            setOnPreferenceClickListener {
                val act = activity ?: return@setOnPreferenceClickListener true
                val all = RemotePrefsStore.readAll()
                val profiles = PerAppProfiles.parse(all[PerAppProfiles.PREF_KEY] as? String)
                SettingsDialogs.showProfilePicker(
                    activity = act,
                    lastFocusedPackage = liveLastPackage,
                    currentProfiles = profiles,
                    globalPrefs = all,
                    versionCode = liveVersionCode,
                    onSave = { next ->
                        RemotePrefsStore.save(PerAppProfiles.PREF_KEY, PerAppProfiles.serialize(next))
                    }
                )
                true
            }
            profileRow = this
        }
        PreferenceSpecs.KEY_UPDATE -> row("update").apply {
            summary = Strings.get(activity, "update_summary_unknown")
            setOnPreferenceClickListener {
                val act = activity ?: return@setOnPreferenceClickListener true
                val cachePrefs = act.getSharedPreferences(UPDATE_CACHE_PREFS, Context.MODE_PRIVATE)
                val page = cachePrefs.getString(UpdateChecker.KEY_UPDATE_PAGE, null)
                    ?.takeIf(UpdateChecker::isSafeUrl)
                    ?: UpdateChecker.RELEASES_PAGE
                SettingsDialogs.openUrl(act, page)
                true
            }
            updateRow = this
        }
        PreferenceSpecs.KEY_SUPPORTED -> row("supported").apply {
            val newest = VersionCatalog.newestKnown()?.versionName ?: "-"
            summary = try {
                Strings.get(activity, "supported_summary").format(newest)
            } catch (_: Exception) {
                Strings.get(activity, "supported_summary")
            }
            setOnPreferenceClickListener {
                val act = activity ?: return@setOnPreferenceClickListener true
                SettingsDialogs.showTextReport(
                    act, Strings.get(act, "supported_title"), SettingsDialogs.supportedVersionsText(act)
                )
                true
            }
        }
        PreferenceSpecs.KEY_STATUS -> row("status").apply {
            summary = Strings.get(activity, "status_gboard_inactive")
            setOnPreferenceClickListener {
                val act = activity ?: return@setOnPreferenceClickListener true
                val message = if (liveConnected) {
                    buildStatusReport(act, RemotePrefsStore.readAll())
                } else {
                    Strings.get(act, "status_gboard_inactive")
                }
                SettingsDialogs.showTextReport(act, title.toString(), message)
                true
            }
            statusRow = this
        }
        PreferenceSpecs.KEY_FORCE_STOP -> row("force_stop").apply {
            setOnPreferenceClickListener {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                        .setData(Uri.parse("package:${PluginEntry.PACKAGE_NAME}"))
                )
                true
            }
        }
        else -> null
    }

    private fun buildHotReloadRow(): Preference = row("hot_reload").apply {
        setOnPreferenceClickListener {
            val act = activity ?: return@setOnPreferenceClickListener true
            isEnabled = false
            RemotePrefsStore.hotReloadGboard { summary ->
                act.runOnUiThread {
                    if (!isAdded || act.isFinishing || act.isDestroyed) return@runOnUiThread
                    val msg = when {
                        summary.total == 0 -> Strings.get(act, "hot_reload_no_target")
                        summary.succeeded > 0 && summary.failed == 0 -> Strings.get(act, "hot_reload_ok")
                        summary.inProgress > 0 -> Strings.get(act, "hot_reload_in_progress")
                        summary.unsupported > 0 -> Strings.get(act, "hot_reload_unsupported")
                        else -> Strings.get(act, "hot_reload_failed").format(summary.lastMessage ?: "?")
                    }
                    Toast.makeText(act, msg, Toast.LENGTH_SHORT).show()
                    refreshHotReloadRow(act)
                    queryGboardStatusAsync()
                }
            }
            true
        }
    }

    private fun refreshHotReloadRow(act: Activity) {
        if (!RemotePrefsStore.isRemoteAvailable()) {
            hotReloadRow.isEnabled = false
            hotReloadRow.summary = Strings.get(act, "service_inactive_title")
            return
        }
        val first = RemotePrefsStore.runningGboardTargets().firstOrNull()
        if (first != null) {
            hotReloadRow.isEnabled = true
            hotReloadRow.summary = try {
                Strings.get(act, "hot_reload_target_active").format(first.pid, first.state.name)
            } catch (_: Exception) {
                Strings.get(act, "hot_reload_summary")
            }
        } else {
            hotReloadRow.isEnabled = false
            hotReloadRow.summary = Strings.get(act, "hot_reload_no_target")
        }
    }

    private fun refreshFromStore() {
        val act = activity ?: return
        val remoteUp = RemotePrefsStore.isRemoteAvailable()
        if (!remoteUp) preferenceScreen.addPreference(serviceBanner)
        else preferenceScreen.removePreference(serviceBanner)
        refreshHotReloadRow(act)
        macroRow?.isEnabled = remoteUp
        profileRow?.isEnabled = remoteUp

        val stored = RemotePrefsStore.readAll()
        val values = PreferenceSpecs.valuesWithDefaults(stored)

        for ((key, pref) in rows) {
            val value = values[key] ?: continue
            val reason = if (liveConnected) {
                FeatureStatus.unavailableReasonKey(key, liveFailedHooks, liveUnavailableFlags, liveVersionCode)
            } else {
                null
            }
            pref.isEnabled = remoteUp && reason == null
            if (pref is SwitchPreference) {
                pref.isChecked = value.toBoolean()
                pref.summary = Strings.get(act, reason ?: (key + "_summary"))
            } else if (pref is EditTextPreference) {
                pref.text = value
                pref.summary = if (reason != null) Strings.get(act, reason) else numberSummary(act, key, value)
            }
        }

        statusRow.summary = if (liveConnected) {
            Strings.get(act, "status_summary").format(
                PreferenceSpecs.switchKeys.size +
                    PreferenceSpecs.experimentalKeys.size +
                    PreferenceSpecs.inputKeys.size
            )
        } else {
            Strings.get(act, "status_gboard_inactive")
        }
    }

    private fun checkUpdatesQuietly() {
        val act = activity ?: return
        val row = updateRow ?: return
        val localVersion = BuildConfig.VERSION_NAME
        val cachePrefs = act.getSharedPreferences(UPDATE_CACHE_PREFS, Context.MODE_PRIVATE)
        val lastTag = cachePrefs.getString(UpdateChecker.KEY_LAST_TAG, null)
        val checkedAt = cachePrefs.getLong(UpdateChecker.KEY_LAST_CHECK, 0L)
        if (!lastTag.isNullOrEmpty()) {
            row.summary = SettingsDialogs.updateSummaryText(act, localVersion, lastTag)
            if (System.currentTimeMillis() - checkedAt < CHECK_INTERVAL_MS) return
        } else {
            row.summary = Strings.get(act, "update_checking")
        }
        if (bgExecutor.isShutdown) return
        bgExecutor.execute {
            val res = UpdateChecker.syncWithCache(cachePrefs, minIntervalMs = CHECK_INTERVAL_MS)
            val summary = res.fold(
                onSuccess = { latest ->
                    if (latest != null) SettingsDialogs.updateSummaryText(act, localVersion, latest.tag)
                    else Strings.get(act, "update_no_releases")
                },
                onFailure = { e -> Strings.get(act, "update_failed").format(e.message ?: "?") }
            )
            act.runOnUiThread {
                if (isAdded && !act.isFinishing && !act.isDestroyed) {
                    updateRow?.summary = summary
                }
            }
        }
    }

    private fun queryGboardStatusAsync() {
        val ctx = activity ?: return
        val request = Intent(SettingsBridge.ACTION)
            .setPackage(PluginEntry.PACKAGE_NAME)
            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        val reply = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (!isAdded) return
                val state = if (resultCode == Activity.RESULT_OK) getResultExtras(false) else null
                if (state != null) {
                    liveConnected = true
                    liveFailedHooks = state.getStringArrayList(SettingsBridge.EXTRA_FAILED_HOOKS).orEmpty().toSet()
                    liveUnavailableFlags =
                        state.getStringArrayList(SettingsBridge.EXTRA_UNAVAILABLE_FLAGS).orEmpty().toSet()
                    liveVersionCode = state.getLong(SettingsBridge.EXTRA_VERSION_CODE, -1L)
                    liveVersionName = state.getString(SettingsBridge.EXTRA_VERSION_NAME).orEmpty()
                    liveLastPackage = state.getString(SettingsBridge.EXTRA_LAST_PACKAGE)

                    val rawLegacy = state.getBundle(SettingsBridge.EXTRA_LEGACY_PREFS)
                    if (rawLegacy != null && !RemotePrefsStore.isMigrated()) {
                        val validated = LinkedHashMap<String, Any>()
                        for (k in rawLegacy.keySet()) {
                            val parsed = RemotePrefsStore.validateWrite(k, rawLegacy.getString(k))
                            if (parsed != null) validated[k] = parsed
                        }
                        if (validated.isNotEmpty()) {
                            liveLegacyPrefs = validated
                            maybeMigrateLegacy()
                        }
                    }
                } else {
                    liveConnected = false
                }
                refreshFromStore()
            }
        }
        try {
            ctx.sendOrderedBroadcast(request, null, reply, null, Activity.RESULT_CANCELED, null, null)
        } catch (_: Throwable) {
            // Gboard may not be installed or running
        }
    }

    private fun maybeMigrateLegacy() {
        val legacy = liveLegacyPrefs ?: return
        if (!RemotePrefsStore.isRemoteAvailable() || RemotePrefsStore.isMigrated()) {
            liveLegacyPrefs = null
            return
        }
        if (RemotePrefsStore.migrateOnce(legacy)) {
            liveLegacyPrefs = null
        }
    }

    private fun buildStatusReport(act: Activity, prefs: Map<String, Any>): String {
        val items = FeatureStatus.items(
            prefs = prefs,
            failedHooks = liveFailedHooks,
            unavailable = liveUnavailableFlags,
            versionCode = liveVersionCode
        ) { Strings.get(act, it) }
        val header = try {
            Strings.get(act, "status_body").format(liveVersionName)
        } catch (_: Exception) {
            "Gboard $liveVersionName"
        }
        val body = items.joinToString("\n\n") { item ->
            val stateText = Strings.get(act, stateKey(item.state))
            val parts = listOfNotNull(item.note, item.caveat)
            val detail = if (parts.isEmpty()) stateText else "$stateText - ${parts.joinToString("; ")}"
            "${item.title}\n$detail"
        }
        return "$header\n\n$body"
    }

    private fun stateKey(state: FeatureStatus.State): String = when (state) {
        FeatureStatus.State.ON -> "state_on"
        FeatureStatus.State.PARTIAL -> "state_partial"
        FeatureStatus.State.OFF -> "state_off"
        FeatureStatus.State.MISSING -> "state_missing"
        FeatureStatus.State.NO_HOOK -> "state_nohook"
    }

    private fun numberSummary(act: Activity, key: String, value: String): String {
        val text = when {
            key != "keyflux_clip_days" -> value
            value == "0" -> Strings.get(act, "forever")
            else -> "$value " + Strings.get(act, "days")
        }
        return Strings.get(act, key + "_summary").format(text)
    }
}
