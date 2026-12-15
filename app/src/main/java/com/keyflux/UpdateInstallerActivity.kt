package com.keyflux

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.atomic.AtomicBoolean

// Floating translucent helper inside com.keyflux that downloads a verified
// KeyFlux GitHub release APK and hands it to Android's PackageInstaller so
// updates happen directly from Gboard settings without leaving to a browser.
class UpdateInstallerActivity : Activity() {

    companion object {
        const val EXTRA_APK_URL = "extra_apk_url"
        const val EXTRA_TAG = "extra_tag"
        private const val ACTION_INSTALL_RESULT = "com.keyflux.UPDATE_INSTALL_RESULT"
    }

    private val cancelled = AtomicBoolean(false)
    private var dialog: AlertDialog? = null
    private var statusView: TextView? = null
    private var progressBar: ProgressBar? = null
    private var downloadedApk: File? = null
    private var waitingForInstallPermission = false
    private var receiverRegistered = false
    @Volatile private var installStarted = false

    private val installReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (isFinishing || isDestroyed) return
            val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
            when (status) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    val confirm = extractConfirmIntent(intent)
                    if (confirm != null) {
                        statusView?.text = Localization.getString("update_installing")
                        progressBar?.isIndeterminate = true
                        try {
                            startActivity(confirm)
                        } catch (t: Throwable) {
                            showFailure(t.message ?: "?")
                        }
                    } else {
                        showFailure("missing confirm intent")
                    }
                }
                PackageInstaller.STATUS_SUCCESS -> {
                    cleanupApk()
                    Toast.makeText(
                        applicationContext,
                        Localization.getString("update_install_done"),
                        Toast.LENGTH_LONG
                    ).show()
                    finish()
                }
                PackageInstaller.STATUS_FAILURE_ABORTED -> {
                    cleanupApk()
                    finish()
                }
                else -> {
                    val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "code $status"
                    cleanupApk()
                    showFailure(msg)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val apkUrl = intent?.getStringExtra(EXTRA_APK_URL)
        val tag = intent?.getStringExtra(EXTRA_TAG).orEmpty()
        if (!UpdateChecker.isAllowedApkUrl(apkUrl)) {
            finish()
            return
        }

        registerInstallReceiver()
        showProgressDialog(tag)
        startDownload(apkUrl!!)
    }

    override fun onResume() {
        super.onResume()
        if (!waitingForInstallPermission) return
        if (Build.VERSION.SDK_INT >= 26 && packageManager.canRequestPackageInstalls()) {
            waitingForInstallPermission = false
            val apk = downloadedApk
            if (apk != null && apk.exists()) {
                setPositiveVisible(false)
                commitInstallSession(apk)
            }
        }
    }

    override fun onDestroy() {
        cancelled.set(true)
        if (receiverRegistered) {
            try {
                unregisterReceiver(installReceiver)
            } catch (_: Throwable) {
            }
            receiverRegistered = false
        }
        try {
            dialog?.dismiss()
        } catch (_: Throwable) {
        }
        dialog = null
        super.onDestroy()
    }

    private fun registerInstallReceiver() {
        val filter = IntentFilter(ACTION_INSTALL_RESULT)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(installReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(installReceiver, filter)
        }
        receiverRegistered = true
    }

    private fun showProgressDialog(tag: String) {
        val density = resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (12 * density).toInt(), pad, (8 * density).toInt())
        }
        val status = TextView(this).apply {
            textSize = 14f
            text = Localization.getString("update_downloading").format(0)
        }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = 100
        }
        layout.addView(status)
        layout.addView(
            bar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (12 * density).toInt() }
        )
        statusView = status
        progressBar = bar

        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val themeId = if (night) android.R.style.Theme_DeviceDefault_Dialog_Alert
        else android.R.style.Theme_DeviceDefault_Light_Dialog_Alert

        val title = if (tag.isNotEmpty()) {
            "${Localization.getString("update_dialog_title")} ($tag)"
        } else {
            Localization.getString("update_dialog_title")
        }

        val built = AlertDialog.Builder(this, themeId)
            .setTitle(title)
            .setView(layout)
            .setCancelable(false)
            .setPositiveButton(Localization.getString("update_open_settings"), null)
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                cancelled.set(true)
                cleanupApk()
                finish()
            }
            .create()
        dialog = built
        built.show()
        setPositiveVisible(false)
    }

    private fun startDownload(apkUrl: String) {
        val dir = File(cacheDir, "updates")
        dir.listFiles()?.forEach { it.delete() }
        val target = File(dir, "keyflux_update.apk")

        Thread {
            var lastUiMs = 0L
            val result = UpdateChecker.downloadApk(
                apkUrl = apkUrl,
                destFile = target,
                isCancelled = { cancelled.get() },
                onProgress = { done, total ->
                    val now = System.currentTimeMillis()
                    if (now - lastUiMs < 60 && done != total) return@downloadApk
                    lastUiMs = now
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        if (total > 0L) {
                            val pct = ((done * 100L) / total).toInt().coerceIn(0, 100)
                            progressBar?.isIndeterminate = false
                            progressBar?.progress = pct
                            statusView?.text = formatProgress(pct, done, total)
                        } else {
                            progressBar?.isIndeterminate = true
                            statusView?.text = formatProgress(0, done, -1L)
                        }
                    }
                }
            )
            if (cancelled.get()) return@Thread
            result.fold(
                onSuccess = { apk ->
                    if (!verifyApkPackage(apk)) {
                        apk.delete()
                        runOnUiThread { showFailure(Localization.getString("update_verify_failed")) }
                        return@Thread
                    }
                    downloadedApk = apk
                    runOnUiThread { proceedToInstall(apk) }
                },
                onFailure = { err ->
                    runOnUiThread { showFailure(err.message ?: "?") }
                }
            )
        }.start()
    }

    private fun verifyApkPackage(apkFile: File): Boolean {
        val info = try {
            if (Build.VERSION.SDK_INT >= 33) {
                packageManager.getPackageArchiveInfo(apkFile.path, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageArchiveInfo(apkFile.path, 0)
            }
        } catch (_: Throwable) {
            null
        }
        return info != null && info.packageName == BuildConfig.APPLICATION_ID
    }

    private fun proceedToInstall(apkFile: File) {
        if (isFinishing || isDestroyed) return
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            waitingForInstallPermission = true
            progressBar?.visibility = View.GONE
            statusView?.text = Localization.getString("update_install_permission")
            setPositiveVisible(true)
            dialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
                text = Localization.getString("update_open_settings")
                setOnClickListener {
                    try {
                        startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:$packageName")
                            )
                        )
                    } catch (t: Throwable) {
                        showFailure(t.message ?: "?")
                    }
                }
            }
            return
        }
        commitInstallSession(apkFile)
    }

    private fun commitInstallSession(apkFile: File) {
        if (installStarted) return
        installStarted = true
        progressBar?.visibility = View.VISIBLE
        progressBar?.isIndeterminate = true
        statusView?.text = Localization.getString("update_installing")

        Thread {
            try {
                val installer = packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                params.setAppPackageName(BuildConfig.APPLICATION_ID)
                val sessionId = installer.createSession(params)
                val active = installer.openSession(sessionId)
                try {
                    FileInputStream(apkFile).use { input ->
                        active.openWrite("keyflux.apk", 0, apkFile.length()).use { output ->
                            val buf = ByteArray(16 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                output.write(buf, 0, n)
                            }
                            active.fsync(output)
                        }
                    }
                    val callback = Intent(ACTION_INSTALL_RESULT).setPackage(packageName)
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                        if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                    val pi = PendingIntent.getBroadcast(this, sessionId, callback, flags)
                    active.commit(pi.intentSender)
                } catch (t: Throwable) {
                    try {
                        active.abandon()
                    } catch (_: Throwable) {
                    }
                    throw t
                } finally {
                    try {
                        active.close()
                    } catch (_: Throwable) {
                    }
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    installStarted = false
                    showFailure(t.message ?: "?")
                }
            }
        }.start()
    }

    private fun formatProgress(pct: Int, done: Long, total: Long): String {
        val base = Localization.getString("update_downloading").format(pct)
        return if (total > 0L) "$base (${done / 1024} KB / ${total / 1024} KB)"
        else "$base (${done / 1024} KB)"
    }

    private fun extractConfirmIntent(intent: Intent): Intent? =
        if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_INTENT)
        }

    private fun showFailure(reason: String) {
        if (isFinishing || isDestroyed) return
        progressBar?.visibility = View.GONE
        setPositiveVisible(false)
        dialog?.getButton(AlertDialog.BUTTON_NEGATIVE)?.setText(android.R.string.ok)
        statusView?.text = try {
            Localization.getString("update_install_failed").format(reason)
        } catch (_: Exception) {
            reason
        }
    }

    private fun setPositiveVisible(visible: Boolean) {
        val btn = dialog?.getButton(AlertDialog.BUTTON_POSITIVE) ?: return
        val vis = if (visible) View.VISIBLE else View.GONE
        btn.visibility = vis
        val bar = btn.parent as? ViewGroup ?: return
        for (i in 0 until bar.childCount) {
            val child = bar.getChildAt(i)
            if (child.javaClass == View::class.java) child.visibility = vis
        }
    }

    private fun cleanupApk() {
        try {
            downloadedApk?.delete()
        } catch (_: Throwable) {
        }
        downloadedApk = null
    }
}
