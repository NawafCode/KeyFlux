package com.keyflux.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.view.Gravity
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.keyflux.BuildConfig
import com.keyflux.PluginEntry
import com.keyflux.config.FlagCatalog
import com.keyflux.config.PerAppProfiles
import com.keyflux.config.PreferenceSpecs
import com.keyflux.config.VersionCatalog
import com.keyflux.util.HookHealthTracker
import com.keyflux.util.MacroEngine
import com.keyflux.util.UpdateChecker

// Dialog builders used by SettingsActivity for custom macros, per-app profiles,
// supported versions, status reports, and opening release links.
internal object SettingsDialogs {

    fun supportedVersionsText(context: Context): String {
        val lines = VersionCatalog.known.values.sortedByDescending { it.versionCode }
            .joinToString("\n") { "${it.versionName}  (${it.kind})" }
        return try {
            Strings.get(context, "supported_body").format(lines)
        } catch (_: Exception) {
            lines
        }
    }

    fun updateSummaryText(context: Context, localVersion: String, tag: String): String =
        if (tag.isNotEmpty() && UpdateChecker.newer(tag, localVersion)) {
            Strings.get(context, "update_new").format(tag)
        } else {
            Strings.get(context, "update_latest")
        }

    fun showTextReport(activity: Activity, title: String, text: String) {
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(text)
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton(android.R.string.copy) { _, _ ->
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText(title, text))
                Toast.makeText(activity, android.R.string.copy, Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    fun showDiagnosticsDialog(
        activity: Activity,
        title: String,
        headerText: String,
        hookStats: List<HookHealthTracker.HookStat>,
        fallbackText: String
    ) {
        val p = SettingsTheme.palette(activity)
        val dp = { v: Int -> SettingsTheme.dp(activity, v) }
        val scroll = ScrollView(activity)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(12))
        }

        root.addView(TextView(activity).apply {
            text = headerText
            textSize = 13f
            setTextColor(p.textSecondary)
            setPadding(0, 0, 0, dp(10))
        })

        val copyLines = StringBuilder(headerText).append("\n\n")
        if (hookStats.isEmpty()) {
            root.addView(TextView(activity).apply {
                text = fallbackText
                textSize = 13f
                setTextColor(p.textPrimary)
            })
            copyLines.append(fallbackText)
        } else {
            for (stat in hookStats) {
                val (badgeBg, badgeFg) = when (stat.stage) {
                    HookHealthTracker.HookStage.VERIFIED -> p.okBg to p.okFg
                    HookHealthTracker.HookStage.INSTALLED -> p.accentContainer to p.onAccentContainer
                    HookHealthTracker.HookStage.FAILED,
                    HookHealthTracker.HookStage.MISSING -> p.errBg to p.errFg
                    HookHealthTracker.HookStage.PENDING -> p.warnBg to p.warnFg
                }

                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = SettingsTheme.rounded(p.surfaceElevated, dp(14).toFloat(), p.outline, dp(1))
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(8) }
                }

                val topRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                topRow.addView(TextView(activity).apply {
                    text = stat.id
                    textSize = 13.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(p.textPrimary)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                topRow.addView(TextView(activity).apply {
                    text = "${stat.stage.name} · ${stat.source.name}"
                    textSize = 10.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(badgeFg)
                    background = SettingsTheme.rounded(badgeBg, dp(10).toFloat())
                    setPadding(dp(8), dp(3), dp(8), dp(3))
                })
                card.addView(topRow)

                val metaLine = "hits=${stat.hits}  effects=${stat.effects}" +
                    if (stat.detail.isNotEmpty()) "\n${stat.detail}" else ""
                card.addView(TextView(activity).apply {
                    text = metaLine
                    textSize = 11.5f
                    setTextColor(p.textSecondary)
                    setPadding(0, dp(4), 0, 0)
                })
                root.addView(card)

                copyLines.append("${stat.id} [${stat.stage.name}/${stat.source.name}] ")
                    .append("hits=${stat.hits} effects=${stat.effects}")
                if (stat.detail.isNotEmpty()) copyLines.append(" (${stat.detail})")
                copyLines.append("\n")
            }
            copyLines.append("\n").append(fallbackText)
        }

        scroll.addView(root)
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(scroll)
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton(android.R.string.copy) { _, _ ->
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText(title, copyLines.toString()))
                Toast.makeText(activity, android.R.string.copy, Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun appLabel(activity: Activity, pkg: String): String = try {
        activity.packageManager.getApplicationLabel(
            activity.packageManager.getApplicationInfo(pkg, 0)
        ).toString()
    } catch (_: Throwable) {
        pkg
    }

    // --- Per-app profile picker & editor ---

    fun showProfilePicker(
        activity: Activity,
        lastFocusedPackage: String?,
        currentProfiles: Map<String, Map<String, Any>>,
        globalPrefs: Map<String, Any>,
        versionCode: Long,
        onSave: (Map<String, Map<String, Any>>) -> Unit
    ) {
        val entries = ArrayList<Pair<String, String>>()
        val seen = HashSet<String>()

        if (!lastFocusedPackage.isNullOrEmpty() && lastFocusedPackage != PluginEntry.PACKAGE_NAME) {
            seen.add(lastFocusedPackage)
            val count = currentProfiles[lastFocusedPackage]?.size ?: 0
            val suffix = if (count > 0) " ($count)" else ""
            entries.add(lastFocusedPackage to "${appLabel(activity, lastFocusedPackage)}$suffix")
        }

        for (pkg in currentProfiles.keys.sorted()) {
            if (!seen.add(pkg)) continue
            val count = currentProfiles[pkg]?.size ?: 0
            entries.add(pkg to "${appLabel(activity, pkg)} ($count)")
        }

        val labels = entries.map { it.second }.toMutableList()
        labels.add(Strings.get(activity, "profile_all_apps"))

        AlertDialog.Builder(activity)
            .setTitle(Strings.get(activity, "profile_pick_app"))
            .setItems(labels.toTypedArray()) { _, which ->
                if (which < entries.size) {
                    showProfileEditor(
                        activity, entries[which].first, currentProfiles, globalPrefs, versionCode, onSave
                    )
                } else {
                    showAllAppsPicker(activity, currentProfiles, globalPrefs, versionCode, onSave)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    @android.annotation.SuppressLint("QueryPermissionsNeeded")
    private fun showAllAppsPicker(
        activity: Activity,
        currentProfiles: Map<String, Map<String, Any>>,
        globalPrefs: Map<String, Any>,
        versionCode: Long,
        onSave: (Map<String, Map<String, Any>>) -> Unit
    ) {
        val pm = activity.packageManager
        val launchIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = try {
            pm.queryIntentActivities(launchIntent, 0)
                .mapNotNull { it.activityInfo?.packageName }
                .distinct()
                .filter { it != PluginEntry.PACKAGE_NAME && it != BuildConfig.APPLICATION_ID }
                .map { pkg -> pkg to appLabel(activity, pkg) }
                .sortedBy { it.second.lowercase() }
        } catch (_: Throwable) {
            emptyList()
        }

        if (apps.isEmpty()) {
            AlertDialog.Builder(activity)
                .setTitle(Strings.get(activity, "profile_manager_title"))
                .setMessage(Strings.get(activity, "profile_no_app"))
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }

        AlertDialog.Builder(activity)
            .setTitle(Strings.get(activity, "profile_pick_app"))
            .setItems(apps.map { it.second }.toTypedArray()) { _, which ->
                showProfileEditor(activity, apps[which].first, currentProfiles, globalPrefs, versionCode, onSave)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showProfileEditor(
        activity: Activity,
        pkg: String,
        currentProfiles: Map<String, Map<String, Any>>,
        globalPrefs: Map<String, Any>,
        versionCode: Long,
        onSave: (Map<String, Map<String, Any>>) -> Unit
    ) {
        val current = currentProfiles[pkg].orEmpty()
        val scroll = ScrollView(activity)
        val list = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val boxes = ArrayList<Pair<String, CheckBox>>()

        val defaults = (PreferenceSpecs.items + PreferenceSpecs.experimentalToggles)
            .filterIsInstance<PreferenceSpecs.Toggle>()
            .associate { it.key to it.default }

        val availableFlagToggles = FlagCatalog.featureFlags.keys.sorted().filter {
            VersionCatalog.toggleAvailable(it, versionCode)
        }
        val editable = PerAppProfiles.liveToggleKeys + availableFlagToggles

        for (toggle in editable) {
            val override = if (toggle in PerAppProfiles.liveToggleKeys) {
                current[toggle] as? Boolean
            } else {
                FlagCatalog.featureFlags[toggle].orEmpty().firstNotNullOfOrNull { current[it] as? Boolean }
            }
            val global = globalPrefs[toggle] as? Boolean ?: defaults[toggle] ?: false
            val box = CheckBox(activity)
            box.text = Strings.get(activity, toggle + "_title")
            box.isChecked = override ?: global
            list.addView(box)
            boxes.add(toggle to box)
        }
        scroll.addView(list)

        AlertDialog.Builder(activity)
            .setTitle(appLabel(activity, pkg))
            .setView(scroll)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val differing = boxes.mapNotNull { (toggle, box) ->
                    val global = globalPrefs[toggle] as? Boolean ?: defaults[toggle] ?: false
                    if (box.isChecked != global) toggle to box.isChecked else null
                }.toMap()
                val profile = PerAppProfiles.buildProfile(differing)
                val next = currentProfiles.toMutableMap()
                if (profile.isEmpty()) next.remove(pkg) else next[pkg] = profile
                onSave(next)
            }
            .setNeutralButton(Strings.get(activity, "profile_remove")) { _, _ ->
                AlertDialog.Builder(activity)
                    .setTitle(appLabel(activity, pkg))
                    .setMessage(Strings.get(activity, "profile_delete_confirm"))
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        val next = currentProfiles.toMutableMap()
                        next.remove(pkg)
                        onSave(next)
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // --- Custom text macro manager ---

    fun showMacroManager(
        activity: Activity,
        currentMacros: () -> Map<String, String>,
        onSave: (Map<String, String>) -> Unit
    ) {
        val entries = currentMacros().entries.sortedBy { it.key }
        val builder = AlertDialog.Builder(activity)
            .setTitle(Strings.get(activity, "macro_manager_title"))
            .setPositiveButton(Strings.get(activity, "macro_add")) { _, _ ->
                showAddMacroDialog(activity, currentMacros, onSave)
            }
            .setNegativeButton(android.R.string.cancel, null)

        if (entries.isEmpty()) {
            builder.setMessage(Strings.get(activity, "macro_empty"))
        } else {
            val labels = entries.map { (name, value) ->
                val preview = if (value.length > 40) value.take(40) + "..." else value
                "${MacroEngine.DEFAULT_PREFIX}$name -> $preview"
            }.toTypedArray()
            builder.setItems(labels) { _, which ->
                val key = entries[which].key
                AlertDialog.Builder(activity)
                    .setTitle("${MacroEngine.DEFAULT_PREFIX}$key")
                    .setMessage(Strings.get(activity, "macro_delete_confirm"))
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        val next = currentMacros().toMutableMap()
                        next.remove(key)
                        onSave(next)
                        showMacroManager(activity, currentMacros, onSave)
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
        builder.show()
    }

    private fun showAddMacroDialog(
        activity: Activity,
        currentMacros: () -> Map<String, String>,
        onSave: (Map<String, String>) -> Unit
    ) {
        val container = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val nameInput = EditText(activity).apply {
            hint = Strings.get(activity, "macro_name_hint")
            isSingleLine = true
        }
        val valueInput = EditText(activity).apply {
            hint = Strings.get(activity, "macro_value_hint")
        }
        container.addView(nameInput)
        container.addView(valueInput)

        AlertDialog.Builder(activity)
            .setTitle(Strings.get(activity, "macro_add"))
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val name = MacroEngine.normalizeName(nameInput.text.toString())
                val value = valueInput.text.toString()
                if (name == null || value.isEmpty()) {
                    Toast.makeText(activity, Strings.get(activity, "macro_invalid"), Toast.LENGTH_SHORT).show()
                } else {
                    val next = currentMacros().toMutableMap()
                    next[name] = value
                    onSave(next)
                    showMacroManager(activity, currentMacros, onSave)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    fun openUrl(context: Context, url: String): Boolean {
        if (!UpdateChecker.isSafeUrl(url)) return false
        return try {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        } catch (_: Throwable) {
            false
        }
    }
}
