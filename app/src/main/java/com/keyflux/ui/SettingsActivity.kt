package com.keyflux.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.keyflux.BuildConfig
import com.keyflux.PluginEntry
import com.keyflux.config.FeatureStatus
import com.keyflux.config.PerAppProfiles
import com.keyflux.config.PreferenceSpecs
import com.keyflux.config.PreferencesManager
import com.keyflux.config.RemotePrefsStore
import com.keyflux.config.VersionCatalog
import com.keyflux.util.HookHealthTracker
import com.keyflux.util.MacroEngine
import com.keyflux.util.UpdateChecker
import java.util.concurrent.Executors

// Standalone KeyFlux settings screen with modern Material-style card UI built
// purely on Android framework views (zero external dependencies).
//
// Backed solely by libxposed API 102 XposedService#getRemotePreferences via
// RemotePrefsStore (unidirectional: SettingsActivity writes, Gboard reads).
// SettingsBridge is queried asynchronously only for read-only live diagnostics
// (hook health, version info, last focused app, and one-time v1.1.3 migration).
class SettingsActivity : Activity() {

    private companion object {
        const val UPDATE_CACHE_PREFS = "keyflux_update_cache"
        const val CHECK_INTERVAL_MS = 60L * 1000
    }

    private val bgExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "KeyFlux-settings-bg").apply { isDaemon = true }
    }

    private lateinit var p: SettingsTheme.Palette
    private lateinit var contentColumn: LinearLayout

    // Live diagnostics state from SettingsBridge
    private var liveConnected = false
    private var liveFailedHooks: Set<String> = emptySet()
    private var liveUnavailableFlags: Set<String> = emptySet()
    private var liveHookStats: List<HookHealthTracker.HookStat> = emptyList()
    private var liveVersionCode: Long = -1L
    private var liveVersionName: String = ""
    private var liveLastPackage: String? = null
    private var liveLegacyPrefs: Map<String, Any>? = null
    private var searchQuery: String = ""

    // View references refreshed on state changes
    private lateinit var serviceBadge: TextView
    private lateinit var serviceBanner: LinearLayout
    private lateinit var heroSubtitle: TextView
    private lateinit var heroCounter: TextView
    private lateinit var heroHotReloadBtn: TextView
    private var updateSummaryView: TextView? = null
    private var statusSummaryView: TextView? = null
    private var hotReloadSummaryView: TextView? = null
    private var hotReloadRowView: LinearLayout? = null
    private var macroRowView: LinearLayout? = null
    private var profileRowView: LinearLayout? = null

    private data class SwitchHolder(
        val key: String,
        val container: LinearLayout,
        val titleText: String,
        val summaryView: TextView,
        val badgeView: TextView,
        val toggle: Switch
    )

    private data class NumberHolder(
        val key: String,
        val container: LinearLayout,
        val titleText: String,
        val summaryView: TextView,
        val badgeView: TextView,
        var currentValue: String
    )

    private data class ActionHolder(
        val key: String,
        val container: LinearLayout,
        val titleText: String
    )

    private class Row(val view: View, val searchText: String, val divider: View?)

    private data class SectionHolder(
        val header: TextView,
        val card: LinearLayout,
        val rows: MutableList<Row> = ArrayList()
    )

    private val switchHolders = LinkedHashMap<String, SwitchHolder>()
    private val numberHolders = LinkedHashMap<String, NumberHolder>()
    private val actionHolders = ArrayList<ActionHolder>()
    private val sections = ArrayList<SectionHolder>()
    private var updatingSwitches = false

    private val serviceListener: () -> Unit = {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            maybeMigrateLegacy()
            refreshFromStore()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            setTheme(android.R.style.Theme_DeviceDefault_DayNight)
        }
        super.onCreate(null)
        RemotePrefsStore.ensureBound()
        p = SettingsTheme.palette(this)

        window.statusBarColor = p.background
        window.navigationBarColor = p.background
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
        }

        val scroll = ScrollView(this).apply {
            setBackgroundColor(p.background)
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }

        contentColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val side = dp(16)
            setPadding(side, dp(16), side, dp(28))
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            scroll.setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        } else {
            scroll.fitsSystemWindows = true
        }

        buildHeader()
        buildServiceBanner()
        buildHeroCard()
        buildSearchBar()
        buildSections()

        scroll.addView(contentColumn)
        setContentView(scroll)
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

    private fun dp(v: Int): Int = SettingsTheme.dp(this, v)

    // --- UI builders ---

    private fun buildHeader() {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "KeyFlux"
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
        })
        titleCol.addView(TextView(this).apply {
            text = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · Gboard"
            textSize = 12.5f
            setTextColor(p.textSecondary)
        })
        row.addView(titleCol)

        serviceBadge = TextView(this).apply {
            text = "…"
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = SettingsTheme.rounded(p.surfaceElevated, dp(16).toFloat())
            setTextColor(p.textSecondary)
        }
        row.addView(serviceBadge)
        contentColumn.addView(row)
    }

    private fun buildServiceBanner() {
        serviceBanner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = SettingsTheme.rounded(p.errBg, dp(16).toFloat())
            setPadding(dp(14), dp(12), dp(14), dp(12))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        serviceBanner.addView(TextView(this).apply {
            text = Strings.get(this@SettingsActivity, "service_inactive_title")
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.errFg)
        })
        serviceBanner.addView(TextView(this).apply {
            text = Strings.get(this@SettingsActivity, "service_inactive_summary")
            textSize = 12.5f
            setTextColor(p.errFg)
            setPadding(0, dp(2), 0, 0)
        })
        contentColumn.addView(serviceBanner)
    }

    private fun buildHeroCard() {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = SettingsTheme.rounded(p.accentContainer, dp(20).toFloat())
            setPadding(dp(16), dp(16), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(this).apply {
            text = Strings.get(this@SettingsActivity, "status_title")
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.onAccentContainer)
        })
        heroSubtitle = TextView(this).apply {
            text = Strings.get(this@SettingsActivity, "status_gboard_inactive")
            textSize = 12.5f
            setTextColor(p.onAccentContainer)
            alpha = 0.85f
            setPadding(0, dp(2), 0, 0)
        }
        textCol.addView(heroSubtitle)
        topRow.addView(textCol)

        heroCounter = TextView(this).apply {
            text = "—"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.onAccentContainer)
            background = SettingsTheme.rounded(if (p.isDark) 0x33FFFFFF else 0x1A000000, dp(14).toFloat())
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        topRow.addView(heroCounter)
        card.addView(topRow)

        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }

        heroHotReloadBtn = pillButton(Strings.get(this, "hot_reload_title")) {
            triggerHotReload()
        }
        val diagBtn = pillButton(Strings.get(this, "status_title")) {
            openDiagnostics()
        }
        val infoBtn = pillButton(Strings.get(this, "force_stop_title")) {
            openGboardAppInfo()
        }

        actionsRow.addView(heroHotReloadBtn, pillParams(endMargin = dp(8)))
        actionsRow.addView(diagBtn, pillParams(endMargin = dp(8)))
        actionsRow.addView(infoBtn, pillParams(endMargin = 0))
        card.addView(actionsRow)

        contentColumn.addView(card)
    }

    private fun pillParams(endMargin: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = endMargin
        }

    private fun pillButton(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 11.5f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        maxLines = 1
        setTextColor(p.textPrimary)
        background = SettingsTheme.ripple(this@SettingsActivity, p, p.surface, 14)
        setPadding(dp(8), dp(9), dp(8), dp(9))
        setOnClickListener { onClick() }
    }

    private fun buildSearchBar() {
        val search = EditText(this).apply {
            hint = Strings.get(this@SettingsActivity, "settings_header_main_title") + " …"
            textSize = 14f
            isSingleLine = true
            setTextColor(p.textPrimary)
            setHintTextColor(p.textSecondary)
            background = SettingsTheme.rounded(p.surface, dp(16).toFloat(), p.outline, dp(1))
            setPadding(dp(16), dp(11), dp(16), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    searchQuery = s?.toString()?.trim()?.lowercase().orEmpty()
                    applyFilter()
                }
            })
        }
        contentColumn.addView(search)
    }

    private fun buildSections() {
        val mainSection = createSection("settings_header_main_title")
        for (item in PreferenceSpecs.items) {
            when (item) {
                is PreferenceSpecs.Toggle -> {
                    val holder = buildSwitchRow(item.key)
                    switchHolders[item.key] = holder
                    addRow(mainSection, holder.container, holder.titleText + " " + item.key)
                }
                is PreferenceSpecs.Number -> {
                    val holder = buildNumberRow(item.key)
                    numberHolders[item.key] = holder
                    addRow(mainSection, holder.container, holder.titleText + " " + item.key)
                }
                is PreferenceSpecs.Action -> {
                    if (item.key == PreferenceSpecs.KEY_FORCE_STOP) {
                        val hr = buildHotReloadRow()
                        hotReloadRowView = hr.container
                        actionHolders.add(hr)
                        addRow(mainSection, hr.container, hr.titleText + " hot reload")
                    }
                    buildActionRow(item.key)?.let { holder ->
                        actionHolders.add(holder)
                        addRow(mainSection, holder.container, holder.titleText + " " + item.key)
                    }
                }
            }
        }

        val expSection = createSection("settings_header_experimental_title")
        for (item in PreferenceSpecs.experimentalToggles) {
            val holder = buildSwitchRow(item.key)
            switchHolders[item.key] = holder
            addRow(expSection, holder.container, holder.titleText + " " + item.key)
        }
    }

    private fun createSection(titleKey: String): SectionHolder {
        val header = TextView(this).apply {
            text = Strings.get(this@SettingsActivity, titleKey)
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.accent)
            setPadding(dp(6), dp(12), dp(6), dp(6))
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = SettingsTheme.rounded(p.surface, dp(18).toFloat(), p.outline, dp(1))
            clipToPadding = false
        }
        contentColumn.addView(header)
        contentColumn.addView(card)
        return SectionHolder(header, card).also { sections.add(it) }
    }

    private fun addRow(section: SectionHolder, view: View, searchText: String) {
        val divider = if (section.rows.isEmpty()) null else View(this).apply {
            setBackgroundColor(p.outline)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(1)
            ).apply {
                marginStart = dp(16)
                marginEnd = dp(16)
            }
        }
        if (divider != null) section.card.addView(divider)
        section.card.addView(view)
        section.rows.add(Row(view, searchText.lowercase(), divider))
    }

    private fun makeRowContainer(onClick: (() -> Unit)? = null): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16), dp(13), dp(16), dp(13))
        if (onClick != null) {
            background = SettingsTheme.ripple(this@SettingsActivity, p, Color.TRANSPARENT, 16)
            setOnClickListener { onClick() }
        }
    }

    private fun makeTextColumn(title: String, summary: String): Triple<LinearLayout, TextView, TextView> {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(12)
            }
        }
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleView = TextView(this).apply {
            text = title
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val badgeView = TextView(this).apply {
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(7), dp(2), dp(7), dp(2))
            visibility = View.GONE
        }
        titleRow.addView(titleView)
        titleRow.addView(badgeView)

        val summaryView = TextView(this).apply {
            text = summary
            textSize = 12.5f
            setTextColor(p.textSecondary)
            setPadding(0, dp(2), 0, 0)
        }
        col.addView(titleRow)
        col.addView(summaryView)
        return Triple(col, summaryView, badgeView)
    }

    private fun buildSwitchRow(key: String): SwitchHolder {
        val title = Strings.get(this, key + "_title")
        val summary = Strings.get(this, key + "_summary")
        val (col, summaryView, badgeView) = makeTextColumn(title, summary)
        val toggle = Switch(this)
        val container = makeRowContainer {
            if (toggle.isEnabled) toggle.toggle()
        }
        toggle.setOnCheckedChangeListener { _, checked ->
            if (updatingSwitches) return@setOnCheckedChangeListener
            if (RemotePrefsStore.save(key, checked)) {
                applyBadge(badgeView, key, checked)
            } else {
                updatingSwitches = true
                toggle.isChecked = !checked
                updatingSwitches = false
            }
        }
        container.addView(col)
        container.addView(toggle)
        return SwitchHolder(key, container, title, summaryView, badgeView, toggle)
    }

    private fun buildNumberRow(key: String): NumberHolder {
        val title = Strings.get(this, key + "_title")
        val (col, summaryView, badgeView) = makeTextColumn(title, "")
        val holder = NumberHolder(key, makeRowContainer(), title, summaryView, badgeView, "")
        holder.container.background = SettingsTheme.ripple(this, p, Color.TRANSPARENT, 16)
        holder.container.setOnClickListener { showNumberDialog(holder) }
        holder.container.addView(col)
        holder.container.addView(TextView(this).apply {
            text = "›"
            textSize = 20f
            setTextColor(p.textSecondary)
        })
        return holder
    }

    private fun showNumberDialog(holder: NumberHolder) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(holder.currentValue)
            setSelection(text.length)
        }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle(holder.titleText)
            .setView(wrap)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val parsed = PreferencesManager.sanitizeNumericInput(holder.key, input.text.toString())
                if (parsed == null) {
                    Toast.makeText(this, Strings.get(this, "invalid_number"), Toast.LENGTH_SHORT).show()
                } else if (RemotePrefsStore.save(holder.key, parsed)) {
                    holder.currentValue = parsed.toString()
                    showNumber(holder)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun buildActionRow(key: String): ActionHolder? {
        val resKey = when (key) {
            PreferenceSpecs.KEY_MACRO_MANAGER -> "macro_manager"
            PreferenceSpecs.KEY_PROFILE_MANAGER -> "profile_manager"
            PreferenceSpecs.KEY_UPDATE -> "update"
            PreferenceSpecs.KEY_SUPPORTED -> "supported"
            PreferenceSpecs.KEY_STATUS -> "status"
            PreferenceSpecs.KEY_FORCE_STOP -> "force_stop"
            else -> return null
        }
        val title = Strings.get(this, resKey + "_title")
        val initialSummary = when (key) {
            PreferenceSpecs.KEY_UPDATE -> Strings.get(this, "update_summary_unknown")
            PreferenceSpecs.KEY_SUPPORTED -> {
                val newest = VersionCatalog.newestKnown()?.versionName ?: "-"
                runCatching { Strings.get(this, "supported_summary").format(newest) }
                    .getOrDefault(Strings.get(this, "supported_summary"))
            }
            PreferenceSpecs.KEY_STATUS -> Strings.get(this, "status_gboard_inactive")
            else -> Strings.get(this, resKey + "_summary")
        }

        val (col, summaryView, _) = makeTextColumn(title, initialSummary)
        val container = makeRowContainer {
            when (key) {
                PreferenceSpecs.KEY_MACRO_MANAGER -> SettingsDialogs.showMacroManager(
                    activity = this,
                    currentMacros = {
                        MacroEngine.parse(RemotePrefsStore.readAll()[MacroEngine.PREF_USER_MACROS] as? String)
                    },
                    onSave = { next ->
                        RemotePrefsStore.save(MacroEngine.PREF_USER_MACROS, MacroEngine.serialize(next))
                    }
                )
                PreferenceSpecs.KEY_PROFILE_MANAGER -> {
                    val all = RemotePrefsStore.readAll()
                    val profiles = PerAppProfiles.parse(all[PerAppProfiles.PREF_KEY] as? String)
                    SettingsDialogs.showProfilePicker(
                        activity = this,
                        lastFocusedPackage = liveLastPackage,
                        currentProfiles = profiles,
                        globalPrefs = all,
                        versionCode = liveVersionCode,
                        onSave = { next ->
                            RemotePrefsStore.save(PerAppProfiles.PREF_KEY, PerAppProfiles.serialize(next))
                        }
                    )
                }
                PreferenceSpecs.KEY_UPDATE -> {
                    val cachePrefs = getSharedPreferences(UPDATE_CACHE_PREFS, Context.MODE_PRIVATE)
                    val page = cachePrefs.getString(UpdateChecker.KEY_UPDATE_PAGE, null)
                        ?.takeIf(UpdateChecker::isSafeUrl)
                        ?: UpdateChecker.RELEASES_PAGE
                    SettingsDialogs.openUrl(this, page)
                }
                PreferenceSpecs.KEY_SUPPORTED -> SettingsDialogs.showTextReport(
                    this, Strings.get(this, "supported_title"), SettingsDialogs.supportedVersionsText(this)
                )
                PreferenceSpecs.KEY_STATUS -> openDiagnostics()
                PreferenceSpecs.KEY_FORCE_STOP -> openGboardAppInfo()
            }
        }
        container.addView(col)
        container.addView(TextView(this).apply {
            text = "›"
            textSize = 20f
            setTextColor(p.textSecondary)
        })

        when (key) {
            PreferenceSpecs.KEY_UPDATE -> updateSummaryView = summaryView
            PreferenceSpecs.KEY_STATUS -> statusSummaryView = summaryView
            PreferenceSpecs.KEY_MACRO_MANAGER -> macroRowView = container
            PreferenceSpecs.KEY_PROFILE_MANAGER -> profileRowView = container
        }
        return ActionHolder(key, container, title)
    }

    private fun buildHotReloadRow(): ActionHolder {
        val title = Strings.get(this, "hot_reload_title")
        val (col, summaryView, _) = makeTextColumn(title, Strings.get(this, "hot_reload_summary"))
        val container = makeRowContainer { triggerHotReload() }
        container.addView(col)
        container.addView(TextView(this).apply {
            text = "↻"
            textSize = 18f
            setTextColor(p.accent)
        })
        hotReloadSummaryView = summaryView
        return ActionHolder("hot_reload", container, title)
    }

    // --- Actions ---

    private fun openGboardAppInfo() {
        startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.parse("package:${PluginEntry.PACKAGE_NAME}"))
        )
    }

    private fun openDiagnostics() {
        val title = Strings.get(this, "status_title")
        if (!liveConnected) {
            SettingsDialogs.showTextReport(this, title, Strings.get(this, "status_gboard_inactive"))
            return
        }
        val header = runCatching {
            Strings.get(this, "status_body").format(liveVersionName)
        }.getOrDefault("Gboard $liveVersionName")
        val fallback = buildStatusReport(RemotePrefsStore.readAll())
        SettingsDialogs.showDiagnosticsDialog(this, title, header, liveHookStats, fallback)
    }

    private fun triggerHotReload() {
        heroHotReloadBtn.isEnabled = false
        hotReloadRowView?.isEnabled = false
        RemotePrefsStore.hotReloadGboard { summary ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val msg = when {
                    summary.total == 0 -> Strings.get(this, "hot_reload_no_target")
                    summary.succeeded > 0 && summary.failed == 0 -> Strings.get(this, "hot_reload_ok")
                    summary.inProgress > 0 -> Strings.get(this, "hot_reload_in_progress")
                    summary.unsupported > 0 -> Strings.get(this, "hot_reload_unsupported")
                    else -> Strings.get(this, "hot_reload_failed").format(summary.lastMessage ?: "?")
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                refreshHotReloadState()
                queryGboardStatusAsync()
            }
        }
    }

    private fun applyFilter() {
        for (section in sections) {
            val states = filterRows(section.rows.map { it.searchText }, searchQuery)
            for ((row, state) in section.rows.zip(states)) {
                row.view.visibility = if (state.visible) View.VISIBLE else View.GONE
                row.divider?.visibility = if (state.divider) View.VISIBLE else View.GONE
            }
            val showSection = states.any { it.visible }
            section.header.visibility = if (showSection) View.VISIBLE else View.GONE
            section.card.visibility = if (showSection) View.VISIBLE else View.GONE
        }
    }

    private fun refreshHotReloadState() {
        if (!RemotePrefsStore.isRemoteAvailable()) {
            heroHotReloadBtn.isEnabled = false
            hotReloadRowView?.isEnabled = false
            hotReloadSummaryView?.text = Strings.get(this, "service_inactive_title")
            return
        }
        val first = RemotePrefsStore.runningGboardTargets().firstOrNull()
        if (first != null) {
            heroHotReloadBtn.isEnabled = true
            hotReloadRowView?.isEnabled = true
            hotReloadSummaryView?.text = runCatching {
                Strings.get(this, "hot_reload_target_active").format(first.pid, first.state.name)
            }.getOrDefault(Strings.get(this, "hot_reload_summary"))
        } else {
            heroHotReloadBtn.isEnabled = false
            hotReloadRowView?.isEnabled = false
            hotReloadSummaryView?.text = Strings.get(this, "hot_reload_no_target")
        }
    }

    private fun refreshFromStore() {
        val remoteUp = RemotePrefsStore.isRemoteAvailable()
        serviceBanner.visibility = if (remoteUp) View.GONE else View.VISIBLE
        if (remoteUp) {
            serviceBadge.text = if (liveConnected) "Gboard ON" else "LSPosed ON"
            serviceBadge.setTextColor(if (liveConnected) p.okFg else p.onAccentContainer)
            serviceBadge.background = SettingsTheme.rounded(
                if (liveConnected) p.okBg else p.accentContainer, dp(16).toFloat()
            )
        } else {
            serviceBadge.text = "Offline"
            serviceBadge.setTextColor(p.errFg)
            serviceBadge.background = SettingsTheme.rounded(p.errBg, dp(16).toFloat())
        }

        refreshHotReloadState()
        macroRowView?.isEnabled = remoteUp
        profileRowView?.isEnabled = remoteUp

        val stored = RemotePrefsStore.readAll()
        val values = PreferenceSpecs.valuesWithDefaults(stored)

        updatingSwitches = true
        try {
            for ((key, holder) in switchHolders) {
                val value = values[key] ?: continue
                val reason = if (liveConnected) {
                    FeatureStatus.unavailableReasonKey(key, liveFailedHooks, liveUnavailableFlags, liveVersionCode)
                } else {
                    null
                }
                val enabled = remoteUp && reason == null
                holder.toggle.isEnabled = enabled
                holder.container.alpha = if (enabled) 1f else 0.55f
                holder.toggle.isChecked = value.toBoolean()
                holder.summaryView.text = Strings.get(this, reason ?: (key + "_summary"))
                applyBadge(holder.badgeView, key, value.toBoolean())
            }
        } finally {
            updatingSwitches = false
        }

        for ((key, holder) in numberHolders) {
            val value = values[key] ?: continue
            val reason = if (liveConnected) {
                FeatureStatus.unavailableReasonKey(key, liveFailedHooks, liveUnavailableFlags, liveVersionCode)
            } else {
                null
            }
            val enabled = remoteUp && reason == null
            holder.container.isEnabled = enabled
            holder.container.alpha = if (enabled) 1f else 0.55f
            holder.currentValue = value
            showNumber(holder)
            if (reason != null) holder.summaryView.text = Strings.get(this, reason)
        }

        if (liveConnected) {
            val healthy = liveHookStats.count {
                it.stage == HookHealthTracker.HookStage.VERIFIED ||
                    it.stage == HookHealthTracker.HookStage.INSTALLED
            }
            val total = liveHookStats.count { it.stage != HookHealthTracker.HookStage.PENDING }
            heroCounter.text = if (total > 0) "$healthy/$total" else "OK"
            heroSubtitle.text = "Gboard $liveVersionName ($liveVersionCode)"
            statusSummaryView?.text = Strings.get(this, "status_summary").format(
                PreferenceSpecs.switchKeys.size +
                    PreferenceSpecs.experimentalKeys.size +
                    PreferenceSpecs.inputKeys.size
            )
        } else {
            heroCounter.text = "—"
            heroSubtitle.text = Strings.get(this, "status_gboard_inactive")
            statusSummaryView?.text = Strings.get(this, "status_gboard_inactive")
        }
    }

    // The saved value, and below it the limit Gboard still puts on it, if any.
    private fun showNumber(holder: NumberHolder) {
        val number = holder.currentValue.toIntOrNull() ?: 0
        val limit = if (liveConnected) FeatureStatus.clipLimitNote(holder.key, number, liveFailedHooks) else null
        val summary = numberSummary(holder.key, holder.currentValue)
        holder.summaryView.text = if (limit == null) summary else "$summary\n${Strings.get(this, limit)}"
        applyBadge(holder.badgeView, holder.key, true, number)
    }

    private fun applyBadge(badge: TextView, key: String, enabled: Boolean, clipSize: Int = 0) {
        if (!liveConnected) {
            badge.visibility = View.GONE
            return
        }
        val state = FeatureStatus.stateOf(
            key, enabled, liveFailedHooks, liveUnavailableFlags, liveVersionCode, clipSize
        )
        val (bg, fg) = when (state) {
            FeatureStatus.State.ON -> p.okBg to p.okFg
            FeatureStatus.State.PARTIAL -> p.warnBg to p.warnFg
            FeatureStatus.State.MISSING, FeatureStatus.State.NO_HOOK -> p.errBg to p.errFg
            FeatureStatus.State.OFF -> {
                badge.visibility = View.GONE
                return
            }
        }
        badge.text = Strings.get(this, stateKey(state))
        badge.setTextColor(fg)
        badge.background = SettingsTheme.rounded(bg, dp(8).toFloat())
        badge.visibility = View.VISIBLE
    }

    private fun checkUpdatesQuietly() {
        val localVersion = BuildConfig.VERSION_NAME
        val cachePrefs = getSharedPreferences(UPDATE_CACHE_PREFS, Context.MODE_PRIVATE)
        val lastTag = cachePrefs.getString(UpdateChecker.KEY_LAST_TAG, null)
        val checkedAt = cachePrefs.getLong(UpdateChecker.KEY_LAST_CHECK, 0L)
        if (!lastTag.isNullOrEmpty()) {
            updateSummaryView?.text = SettingsDialogs.updateSummaryText(this, localVersion, lastTag)
            if (System.currentTimeMillis() - checkedAt < CHECK_INTERVAL_MS) return
        } else {
            updateSummaryView?.text = Strings.get(this, "update_checking")
        }
        if (bgExecutor.isShutdown) return
        bgExecutor.execute {
            val res = UpdateChecker.syncWithCache(cachePrefs, minIntervalMs = CHECK_INTERVAL_MS)
            val summary = res.fold(
                onSuccess = { latest ->
                    if (latest != null) SettingsDialogs.updateSummaryText(this, localVersion, latest.tag)
                    else Strings.get(this, "update_no_releases")
                },
                onFailure = { e -> Strings.get(this, "update_failed").format(e.message ?: "?") }
            )
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    updateSummaryView?.text = summary
                }
            }
        }
    }

    private fun queryGboardStatusAsync() {
        val request = Intent(SettingsBridge.ACTION)
            .setPackage(PluginEntry.PACKAGE_NAME)
            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        val reply = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (isFinishing || isDestroyed) return
                val state = if (resultCode == Activity.RESULT_OK) getResultExtras(false) else null
                if (state != null) {
                    liveConnected = true
                    liveFailedHooks = state.getStringArrayList(SettingsBridge.EXTRA_FAILED_HOOKS).orEmpty().toSet()
                    liveUnavailableFlags =
                        state.getStringArrayList(SettingsBridge.EXTRA_UNAVAILABLE_FLAGS).orEmpty().toSet()
                    liveHookStats = HookHealthTracker.parseBundle(state.getBundle(SettingsBridge.EXTRA_HOOK_STATS))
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
            sendOrderedBroadcast(request, null, reply, null, Activity.RESULT_CANCELED, null, null)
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

    private fun buildStatusReport(prefs: Map<String, Any>): String {
        val items = FeatureStatus.items(
            prefs = prefs,
            failedHooks = liveFailedHooks,
            unavailable = liveUnavailableFlags,
            versionCode = liveVersionCode
        ) { Strings.get(this, it) }
        val header = runCatching {
            Strings.get(this, "status_body").format(liveVersionName)
        }.getOrDefault("Gboard $liveVersionName")
        val body = items.joinToString("\n\n") { item ->
            val stateText = Strings.get(this, stateKey(item.state))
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

    private fun numberSummary(key: String, value: String): String {
        val text = when {
            key != "keyflux_clip_days" -> value
            value == "0" -> Strings.get(this, "forever")
            else -> "$value " + Strings.get(this, "days")
        }
        return Strings.get(this, key + "_summary").format(text)
    }
}

internal data class RowState(val visible: Boolean, val divider: Boolean)

// Rows a search leaves on screen. A divider sits above its row, so it only shows
// when another visible row comes before that one.
internal fun filterRows(searchTexts: List<String>, query: String): List<RowState> {
    var shown = 0
    return searchTexts.map { text ->
        val visible = query.isEmpty() || query in text
        RowState(visible, divider = visible && shown++ > 0)
    }
}
