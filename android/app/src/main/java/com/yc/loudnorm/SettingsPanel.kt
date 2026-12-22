package com.yc.loudnorm

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.TextView
import androidx.documentfile.provider.DocumentFile

/** 复用设置面板的绑定与状态刷新，供底部「设置」Tab 与 SettingsActivity 共用。 */
class SettingsPanel(private val context: Context) {
    private val settings by lazy {
        context.getSharedPreferences("user_settings", Context.MODE_PRIVATE)
    }

    private lateinit var tvSaveLocation: TextView
    private lateinit var cbHideVideos: CheckBox
    private lateinit var btnBackgroundSpeed: Button
    private lateinit var cbProgressIsland: CheckBox

    fun bind(root: View, onChooseFolder: () -> Unit) {
        tvSaveLocation = root.findViewById(R.id.tvSaveLocation)
        cbHideVideos = root.findViewById(R.id.cbHideVideos)
        btnBackgroundSpeed = root.findViewById(R.id.btnBackgroundSpeed)
        cbProgressIsland = root.findViewById(R.id.cbProgressIsland)

        cbProgressIsland.setOnClickListener {
            settings.edit().putBoolean("live_progress", cbProgressIsland.isChecked).apply()
        }
        root.findViewById<Button>(R.id.btnLiveProgressSettings).setOnClickListener {
            openLiveProgressSettings()
        }

        val cbFast: CheckBox = root.findViewById(R.id.cbFast)
        root.findViewById<Button>(R.id.btnChooseFolder).setOnClickListener { onChooseFolder() }
        root.findViewById<Button>(R.id.btnDefaultFolder).setOnClickListener {
            settings.edit().remove("output_tree_uri").apply()
            updateSaveLocation()
        }
        btnBackgroundSpeed.setOnClickListener { requestUnrestrictedBackground() }

        cbFast.isChecked = settings.getBoolean("fast_mode", true)
        cbFast.setOnCheckedChangeListener { _, checked ->
            settings.edit().putBoolean("fast_mode", checked).apply()
        }

        cbHideVideos.isChecked = settings.getBoolean("hide_videos", false)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            cbHideVideos.isChecked = false
            cbHideVideos.isEnabled = false
            cbHideVideos.text = "隐藏文件夹（需要 Android 11 或更高版本）"
        }
        cbHideVideos.setOnCheckedChangeListener { _, checked ->
            settings.edit().putBoolean("hide_videos", checked).apply()
            updateSaveLocation()
        }
        refresh()
    }

    fun onFolderPicked(uri: Uri) {
        try {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        } catch (_: Exception) {
        }
        settings.edit().putString("output_tree_uri", uri.toString()).apply()
        updateSaveLocation()
    }

    fun refresh() {
        updateSaveLocation()
        updateBackgroundSpeedButton()
        cbProgressIsland.isChecked = settings.getBoolean("live_progress", true)
    }

    private fun openLiveProgressSettings() {
        val packageName = context.packageName
        val notifications = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        val liveSettings = Intent("android.settings.MANAGE_APP_PROMOTED_NOTIFICATIONS")
            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        try {
            context.startActivity(if (Build.VERSION.SDK_INT >= 36) liveSettings else notifications)
        } catch (_: ActivityNotFoundException) {
            context.startActivity(notifications)
        }
    }

    private fun requestUnrestrictedBackground() {
        val powerManager = context.getSystemService(PowerManager::class.java)
        val packageName = context.packageName
        if (powerManager.isIgnoringBatteryOptimizations(packageName)) return
        try {
            context.startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName"),
                )
            )
        } catch (_: Exception) {
            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun updateBackgroundSpeedButton() {
        val allowed = context.getSystemService(PowerManager::class.java)
            .isIgnoringBatteryOptimizations(context.packageName)
        btnBackgroundSpeed.text = if (allowed) {
            "后台全速运行：已允许"
        } else {
            "允许后台全速运行"
        }
    }

    private fun updateSaveLocation() {
        val uriText = settings.getString("output_tree_uri", null)
        if (uriText != null) {
            val uri = Uri.parse(uriText)
            val name = DocumentFile.fromTreeUri(context, uri)?.name ?: displayName(uri) ?: "已选择的文件夹"
            tvSaveLocation.text = "自定义：$name"
            cbHideVideos.isEnabled = false
        } else {
            val hidden = settings.getBoolean("hide_videos", false) &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
            tvSaveLocation.text = if (hidden) {
                "隐藏位置：Movies/.响度均衡"
            } else {
                "默认：视频保存到 Movies/响度均衡，音频保存到 Music/响度均衡"
            }
            cbHideVideos.isEnabled = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        }
    }

    private fun displayName(uri: Uri): String? = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    } catch (_: Exception) {
        null
    }
}
