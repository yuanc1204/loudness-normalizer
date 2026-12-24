package com.yc.loudnorm

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/** 协调检查更新、更新说明弹窗、应用内下载进度与拉起系统安装器的完整流程。 */
class UpdateController(
    private val activity: AppCompatActivity,
    private val uiContextProvider: () -> Context,
    private val onCheckingStateChanged: (Boolean) -> Unit,
    private val onRequestInstallPermission: (Intent) -> Unit,
) {
    private var checking = false
    private var checkJob: Job? = null
    private var downloadJob: Job? = null
    private var activeDialog: AlertDialog? = null
    private var pendingInstallApk: File? = null

    fun isChecking(): Boolean = checking

    fun cleanupCacheAsync() {
        activity.lifecycleScope.launch(Dispatchers.IO) {
            AppUpdater.cleanupOldUpdates(activity)
        }
    }

    fun checkForUpdates(manual: Boolean) {
        if (checking || downloadJob?.isActive == true) return
        if (!manual && !AppUpdater.shouldAutoCheck(activity)) return

        checking = true
        if (manual) onCheckingStateChanged(true)

        checkJob = activity.lifecycleScope.launch {
            val result = AppUpdater.fetchLatestRelease()
            checking = false
            if (manual) onCheckingStateChanged(false)
            if (activity.isFinishing || activity.isDestroyed) return@launch

            val release = result.getOrNull()
            if (release == null) {
                if (manual) showCheckFailedDialog()
                return@launch
            }

            AppUpdater.markChecked(activity)
            val currentVersion = AppUpdater.currentVersionName(activity)
            if (!AppUpdater.isNewerVersion(release.version, currentVersion)) {
                if (manual) {
                    val ui = uiContextProvider()
                    val display = AppUpdater.normalizeVersion(currentVersion).ifEmpty { currentVersion }
                    Toast.makeText(
                        ui,
                        ui.getString(R.string.update_latest_toast, display),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                return@launch
            }

            if (!manual && AppUpdater.isVersionIgnored(activity, release.version)) {
                return@launch
            }
            showUpdateAvailableDialog(release, currentVersion)
        }
    }

    fun onInstallPermissionResult() {
        val apk = pendingInstallApk ?: return
        if (!apk.exists()) {
            pendingInstallApk = null
            return
        }
        if (activity.packageManager.canRequestPackageInstalls()) {
            pendingInstallApk = null
            launchSystemInstaller(apk)
        }
    }

    fun dismiss() {
        checkJob?.cancel()
        downloadJob?.cancel()
        activeDialog?.dismiss()
        activeDialog = null
    }

    private fun showUpdateAvailableDialog(release: AppUpdater.ReleaseInfo, currentVersion: String) {
        val ui = uiContextProvider()
        val english = AppLocale.isEnglish(ui)
        val notes = AppUpdater.formatReleaseNotes(release.body, english)
        val currentNormalized = AppUpdater.normalizeVersion(currentVersion).ifEmpty { currentVersion }
        val isDebugBuild = activity.packageName.endsWith(".debug")

        val message = buildString {
            append(ui.getString(R.string.update_version_compare, currentNormalized, release.version))
            if (release.apkSizeBytes > 0L) {
                append(" · ")
                append(formatSize(release.apkSizeBytes))
            }
            if (isDebugBuild) {
                append("\n")
                append(ui.getString(R.string.update_debug_note))
            }
            if (notes.isNotBlank()) {
                append("\n\n")
                append(notes)
            }
        }

        activeDialog?.dismiss()
        activeDialog = MaterialAlertDialogBuilder(ui)
            .setTitle(ui.getString(R.string.update_available_title, release.version))
            .setMessage(message)
            .setPositiveButton(R.string.update_action_now) { _, _ ->
                if (release.downloadUrls.isNotEmpty()) {
                    startDownload(release)
                } else {
                    openBrowser(release.htmlUrl)
                }
            }
            .setNegativeButton(R.string.update_action_later, null)
            .setNeutralButton(R.string.update_action_skip) { _, _ ->
                AppUpdater.ignoreVersion(activity, release.version)
            }
            .show()
    }

    private fun startDownload(release: AppUpdater.ReleaseInfo) {
        val ui = uiContextProvider()
        val density = ui.resources.displayMetrics.density
        val padH = (24 * density + 0.5f).toInt()
        val padTop = (16 * density + 0.5f).toInt()
        val padBottom = (8 * density + 0.5f).toInt()
        val gap = (10 * density + 0.5f).toInt()

        val container = LinearLayout(ui).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padTop, padH, padBottom)
        }
        val tvStatus = TextView(ui).apply {
            text = ui.getString(R.string.update_downloading_prepare)
            textSize = 14f
        }
        val progressBar = ProgressBar(ui, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = 100
        }
        container.addView(tvStatus)
        container.addView(
            progressBar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = gap },
        )

        activeDialog?.dismiss()
        val dialog = MaterialAlertDialogBuilder(ui)
            .setTitle(ui.getString(R.string.update_downloading_title, release.version))
            .setView(container)
            .setCancelable(false)
            .setNegativeButton(R.string.dialog_cancel) { _, _ ->
                downloadJob?.cancel()
            }
            .create()
        activeDialog = dialog
        dialog.show()

        downloadJob?.cancel()
        downloadJob = activity.lifecycleScope.launch {
            val result = try {
                AppUpdater.downloadApk(activity, release) { downloaded, total ->
                    activity.runOnUiThread {
                        if (!dialog.isShowing) return@runOnUiThread
                        if (total > 0L) {
                            val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                            progressBar.isIndeterminate = false
                            progressBar.progress = pct
                            tvStatus.text = ui.getString(
                                R.string.update_downloading_progress,
                                formatSize(downloaded),
                                formatSize(total),
                                pct,
                            )
                        } else {
                            progressBar.isIndeterminate = true
                            tvStatus.text = ui.getString(
                                R.string.update_downloading_unknown_total,
                                formatSize(downloaded),
                            )
                        }
                    }
                }
            } catch (_: CancellationException) {
                return@launch
            }

            if (dialog.isShowing) dialog.dismiss()
            if (activity.isFinishing || activity.isDestroyed) return@launch

            val apkFile = result.getOrNull()
            if (apkFile != null) {
                installApk(apkFile)
            } else {
                showDownloadFailedDialog(release)
            }
        }
    }

    private fun installApk(apkFile: File) {
        if (!activity.packageManager.canRequestPackageInstalls()) {
            pendingInstallApk = apkFile
            val ui = uiContextProvider()
            activeDialog?.dismiss()
            activeDialog = MaterialAlertDialogBuilder(ui)
                .setTitle(R.string.update_install_perm_title)
                .setMessage(R.string.update_install_perm_msg)
                .setNegativeButton(R.string.dialog_cancel) { _, _ ->
                    pendingInstallApk = null
                }
                .setPositiveButton(R.string.update_install_perm_go) { _, _ ->
                    val intent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${activity.packageName}"),
                    )
                    onRequestInstallPermission(intent)
                }
                .show()
            return
        }
        launchSystemInstaller(apkFile)
    }

    private fun launchSystemInstaller(apkFile: File) {
        val ui = uiContextProvider()
        try {
            val uri = FileProvider.getUriForFile(
                activity,
                "${activity.packageName}.fileprovider",
                apkFile,
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(ui, R.string.update_install_failed, Toast.LENGTH_LONG).show()
        }
    }

    private fun showCheckFailedDialog() {
        val ui = uiContextProvider()
        activeDialog?.dismiss()
        activeDialog = MaterialAlertDialogBuilder(ui)
            .setTitle(R.string.update_check_failed_title)
            .setMessage(R.string.update_check_failed_msg)
            .setPositiveButton(R.string.update_action_retry) { _, _ ->
                checkForUpdates(manual = true)
            }
            .setNeutralButton(R.string.update_action_browser) { _, _ ->
                openBrowser(AppUpdater.RELEASES_PAGE_URL)
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    private fun showDownloadFailedDialog(release: AppUpdater.ReleaseInfo) {
        val ui = uiContextProvider()
        activeDialog?.dismiss()
        activeDialog = MaterialAlertDialogBuilder(ui)
            .setTitle(R.string.update_download_failed_title)
            .setMessage(R.string.update_download_failed_msg)
            .setPositiveButton(R.string.update_action_retry) { _, _ ->
                startDownload(release)
            }
            .setNeutralButton(R.string.update_action_browser) { _, _ ->
                openBrowser(release.downloadUrls.firstOrNull() ?: release.htmlUrl)
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    private fun openBrowser(url: String) {
        val ui = uiContextProvider()
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            Toast.makeText(ui, R.string.update_no_browser, Toast.LENGTH_SHORT).show()
        }
    }

    private fun formatSize(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        if (mb >= 1.0) return String.format(Locale.US, "%.1f MB", mb)
        val kb = (bytes / 1024.0).coerceAtLeast(1.0)
        return String.format(Locale.US, "%.0f KB", kb)
    }
}
