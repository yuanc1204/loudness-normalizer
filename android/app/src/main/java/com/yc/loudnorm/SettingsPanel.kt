package com.yc.loudnorm

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.documentfile.provider.DocumentFile
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.materialswitch.MaterialSwitch

/** 封装底部「设置」Tab 的绑定与状态刷新逻辑。 */
class SettingsPanel(private val context: Context) {
    private val settings by lazy {
        context.getSharedPreferences("user_settings", Context.MODE_PRIVATE)
    }

    private lateinit var tvSaveLocation: TextView
    private lateinit var tvHideVideosTitle: TextView
    private lateinit var swHideVideos: MaterialSwitch
    private lateinit var tvThreadsValue: TextView
    private lateinit var btnThreadsMinus: Button
    private lateinit var btnThreadsPlus: Button
    private lateinit var btnBackgroundSpeed: Button
    private lateinit var swProgressIsland: MaterialSwitch
    private lateinit var langToggle: MaterialButtonToggleGroup
    private lateinit var swAutoUpdate: MaterialSwitch
    private lateinit var btnCheckUpdate: Button

    companion object {
        const val KEY_PARALLEL_JOBS = "parallel_jobs"
        const val DEFAULT_PARALLEL_JOBS = 3
        const val MIN_PARALLEL_JOBS = 1
        const val MAX_PARALLEL_JOBS = 8
    }

    fun bind(
        root: View,
        onLanguageChanged: () -> Unit,
        onChooseFolder: () -> Unit,
        onCheckUpdate: () -> Unit,
    ) {
        tvSaveLocation = root.findViewById(R.id.tvSaveLocation)
        tvHideVideosTitle = root.findViewById(R.id.tvHideVideosTitle)
        swHideVideos = root.findViewById(R.id.swHideVideos)
        tvThreadsValue = root.findViewById(R.id.tvThreadsValue)
        btnThreadsMinus = root.findViewById(R.id.btnThreadsMinus)
        btnThreadsPlus = root.findViewById(R.id.btnThreadsPlus)
        btnBackgroundSpeed = root.findViewById(R.id.btnBackgroundSpeed)
        swProgressIsland = root.findViewById(R.id.swProgressIsland)
        langToggle = root.findViewById(R.id.langToggle)
        swAutoUpdate = root.findViewById(R.id.swAutoUpdate)
        btnCheckUpdate = root.findViewById(R.id.btnCheckUpdate)

        swProgressIsland.setOnClickListener {
            settings.edit().putBoolean("live_progress", swProgressIsland.isChecked).apply()
        }
        root.findViewById<Button>(R.id.btnLiveProgressSettings).setOnClickListener {
            openLiveProgressSettings()
        }

        val swFast: MaterialSwitch = root.findViewById(R.id.swFast)
        root.findViewById<Button>(R.id.btnChooseFolder).setOnClickListener { onChooseFolder() }
        root.findViewById<Button>(R.id.btnDefaultFolder).setOnClickListener {
            settings.edit().remove("output_tree_uri").apply()
            updateSaveLocation()
        }
        btnBackgroundSpeed.setOnClickListener { requestUnrestrictedBackground() }

        btnThreadsMinus.setOnClickListener { updateParallelJobs(currentParallelJobs() - 1) }
        btnThreadsPlus.setOnClickListener { updateParallelJobs(currentParallelJobs() + 1) }

        swFast.isChecked = settings.getBoolean("fast_mode", true)
        swFast.setOnCheckedChangeListener { _, checked ->
            settings.edit().putBoolean("fast_mode", checked).apply()
        }

        swHideVideos.isChecked = settings.getBoolean("hide_videos", false)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            swHideVideos.isChecked = false
            swHideVideos.isEnabled = false
            tvHideVideosTitle.text = context.getString(R.string.settings_hide_unsupported)
        }
        swHideVideos.setOnCheckedChangeListener { _, checked ->
            settings.edit().putBoolean("hide_videos", checked).apply()
            updateSaveLocation()
        }

        // 先设置当前选中项再绑定监听，避免初始化时触发语言重建循环
        langToggle.check(if (AppLocale.isEnglish(context)) R.id.btnLangEn else R.id.btnLangZh)
        langToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val target = if (checkedId == R.id.btnLangEn) AppLocale.LANG_EN else AppLocale.LANG_ZH
            if (target != AppLocale.getLanguage(context)) {
                AppLocale.setLanguage(context, target)
                onLanguageChanged()
            }
        }

        swAutoUpdate.isChecked = AppUpdater.isAutoCheckEnabled(context)
        swAutoUpdate.setOnCheckedChangeListener { _, checked ->
            AppUpdater.setAutoCheckEnabled(context, checked)
        }
        btnCheckUpdate.setOnClickListener { onCheckUpdate() }

        root.findViewById<TextView>(R.id.tvAppVersion).text = versionLabel()
        refresh()
    }

    fun setCheckingUpdate(checking: Boolean) {
        if (!::btnCheckUpdate.isInitialized) return
        btnCheckUpdate.isEnabled = !checking
        btnCheckUpdate.text = context.getString(
            if (checking) R.string.settings_checking_update_btn else R.string.settings_check_update_btn
        )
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
        updateParallelJobsUi(currentParallelJobs())
        updateBackgroundSpeedButton()
        swProgressIsland.isChecked = settings.getBoolean("live_progress", true)
        swAutoUpdate.isChecked = AppUpdater.isAutoCheckEnabled(context)
    }

    private fun currentParallelJobs(): Int =
        settings.getInt(KEY_PARALLEL_JOBS, DEFAULT_PARALLEL_JOBS)
            .coerceIn(MIN_PARALLEL_JOBS, MAX_PARALLEL_JOBS)

    private fun updateParallelJobs(value: Int) {
        val clamped = value.coerceIn(MIN_PARALLEL_JOBS, MAX_PARALLEL_JOBS)
        settings.edit().putInt(KEY_PARALLEL_JOBS, clamped).apply()
        updateParallelJobsUi(clamped)
    }

    private fun updateParallelJobsUi(value: Int) {
        tvThreadsValue.text = value.toString()
        btnThreadsMinus.isEnabled = value > MIN_PARALLEL_JOBS
        btnThreadsPlus.isEnabled = value < MAX_PARALLEL_JOBS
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
        btnBackgroundSpeed.text = context.getString(
            if (allowed) R.string.settings_bg_allowed else R.string.settings_bg_enable
        )
        btnBackgroundSpeed.isEnabled = !allowed
    }

    private fun updateSaveLocation() {
        val uriText = settings.getString("output_tree_uri", null)
        if (uriText != null) {
            val uri = Uri.parse(uriText)
            val fallback = context.getString(R.string.settings_loc_custom_fallback)
            val name = DocumentFile.fromTreeUri(context, uri)?.name ?: displayName(uri) ?: fallback
            tvSaveLocation.text = context.getString(R.string.settings_loc_custom, name)
            swHideVideos.isEnabled = false
        } else {
            val hidden = settings.getBoolean("hide_videos", false) &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
            tvSaveLocation.text = context.getString(
                if (hidden) R.string.settings_loc_hidden else R.string.settings_loc_default
            )
            swHideVideos.isEnabled = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        }
    }

    @Suppress("DEPRECATION")
    private fun versionLabel(): String = try {
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            pm.getPackageInfo(context.packageName, 0)
        }
        val appLabel = context.applicationInfo.loadLabel(pm)
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
        else info.versionCode.toLong()
        "$appLabel v${info.versionName} ($code)"
    } catch (_: Exception) {
        ""
    }

    private fun displayName(uri: Uri): String? = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    } catch (_: Exception) {
        null
    }
}
