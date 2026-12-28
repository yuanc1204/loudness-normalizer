package com.yc.loudnorm

import android.Manifest
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Size
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.doOnNextLayout
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.antonkarpenko.ffmpegkit.FFmpegKit
import com.antonkarpenko.ffmpegkit.FFmpegKitConfig
import com.antonkarpenko.ffmpegkit.ReturnCode
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.snackbar.Snackbar
import android.transition.TransitionManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {

    private lateinit var bottomNav: BottomNavigationView
    private lateinit var tabProcess: View
    private lateinit var tabSettings: ScrollView
    private lateinit var svMain: NestedScrollView

    private lateinit var cardFiles: View
    private lateinit var emptyFilesGroup: View
    private lateinit var populatedFilesGroup: View
    private lateinit var btnPick: MaterialButton
    private lateinit var btnAddMore: MaterialButton
    private lateinit var btnClearFiles: MaterialButton
    private lateinit var tvSelected: TextView
    private lateinit var tvFilesHint: TextView
    private lateinit var rvFiles: RecyclerView
    private lateinit var concatRow: View
    private lateinit var cbConcat: CheckBox

    private lateinit var cardOptions: View
    private lateinit var modeToggle: MaterialButtonToggleGroup
    private lateinit var btnModeLoudnorm: MaterialButton
    private lateinit var btnModeCompress: MaterialButton
    private lateinit var btnModeRepair: MaterialButton
    private lateinit var groupLoudnormOptions: View
    private lateinit var groupGentlePitch: View
    private lateinit var groupRepairHint: View
    private lateinit var rowParamHeader: View
    private lateinit var tvParamSummary: TextView
    private lateinit var tvToggleParams: TextView
    private lateinit var ivToggleParams: ImageView
    private lateinit var chipPresets: ChipGroup
    private lateinit var panelFineTune: View
    private lateinit var tvTarget: TextView
    private lateinit var tvStrength: TextView
    private lateinit var sbTarget: SeekBar
    private lateinit var sbStrength: SeekBar
    private lateinit var swGentlePitch: MaterialSwitch
    private lateinit var swCompress: MaterialSwitch
    private lateinit var panelCompressOptions: View
    private lateinit var cardCompressHigh: MaterialCardView
    private lateinit var cardCompressBalanced: MaterialCardView
    private lateinit var cardCompressSmall: MaterialCardView
    private lateinit var tvPresetHighTitle: TextView
    private lateinit var tvPresetHighDesc: TextView
    private lateinit var tvPresetBalancedTitle: TextView
    private lateinit var tvPresetBalancedDesc: TextView
    private lateinit var tvPresetSmallTitle: TextView
    private lateinit var tvPresetSmallDesc: TextView
    private lateinit var cardSizeEstimate: View
    private lateinit var tvEstimateLabel: TextView
    private lateinit var tvEstimateValue: TextView
    private lateinit var tvEstimateSaved: TextView
    private lateinit var rowCompressHeader: View
    private lateinit var tvCompressSummary: TextView
    private lateinit var tvToggleCompress: TextView
    private lateinit var ivToggleCompress: ImageView
    private lateinit var panelCompressFineTune: View
    private lateinit var groupClarity: View
    private lateinit var chipClarity: ChipGroup
    private lateinit var tvCompressQuality: TextView
    private lateinit var sbCompressQuality: SeekBar
    private lateinit var rowExtraSaving: View
    private lateinit var swExtraSaving: MaterialSwitch

    private lateinit var actionBar: View
    private lateinit var btnStart: MaterialButton

    private lateinit var progressCard: View
    private lateinit var tvStage: TextView
    private lateinit var tvProgressSummary: TextView
    private lateinit var tvProgressPercent: TextView
    private lateinit var pbFile: ProgressBar
    private lateinit var tvProgressEta: TextView
    private lateinit var progressSteps: LinearLayout
    private lateinit var outputActionsGroup: View
    private lateinit var btnOpenOutput: MaterialButton
    private lateinit var btnShareOutput: MaterialButton
    private lateinit var btnDeleteOriginal: MaterialButton
    private lateinit var logSection: View
    private lateinit var tvLog: TextView
    private var renderedJobs: List<JobProgress> = emptyList()
    private var lastRenderedState: ProcessingService.ProcessingState? = null
    private var stopDialog: androidx.appcompat.app.AlertDialog? = null
    private lateinit var uiContext: Context
    private var appliedEnglish = false

    private data class UiSnapshot(
        val selectedTab: Int,
        val modeId: Int,
        val gentlePitch: Boolean,
        val compressEnabled: Boolean,
        val fineTuneExpanded: Boolean,
        val compressFineTuneExpanded: Boolean,
        val logExpanded: Boolean,
        val logVisible: Boolean,
        val logText: String,
        val hadProgressCard: Boolean,
        val processScrollY: Int,
        val settingsScrollY: Int,
    )

    private lateinit var settingsPanel: SettingsPanel
    private lateinit var updateController: UpdateController
    private lateinit var feedbackController: FeedbackController
    private val viewModel by lazy { ViewModelProvider(this)[MainViewModel::class.java] }
    private val picked: MutableList<PickedFile> get() = viewModel.picked

    private var busy = false
    private var preparingStart = false
    private var pendingStartAfterNotification = false
    private val settings by lazy { getSharedPreferences("user_settings", MODE_PRIVATE) }
    private var clipEditorLoading = false
    private val cancelRequested = AtomicBoolean(false)
    private val inFlightThumbnails = mutableSetOf<PickedFile>()
    private val inFlightMetadata = mutableSetOf<PickedFile>()
    private var pendingUndoFile: PickedFile? = null
    // 绕开部分系统串行生成视频封面的实现；最多并行三个轻量 FFmpeg 抽帧任务。
    private val thumbnailExecutor = Executors.newFixedThreadPool(
        Runtime.getRuntime().availableProcessors().coerceIn(1, 3)
    )

    // 防止总开关与每行勾选框、预设档位与滑块互相触发监听造成的循环
    private var syncingConcat = false
    private var syncingParams = false
    private var syncingCompress = false
    private var compressionConfig = CompressionConfig()

    private val pickVideos =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNullOrEmpty()) return@registerForActivityResult
            for (u in uris) {
                if (picked.any { it.uri == u }) continue
                val name = displayName(u) ?: uiContext.getString(R.string.fallback_media_name, picked.size + 1)
                picked.add(PickedFile(u, name, isAudioUri(u, name)))
                try {
                    contentResolver.takePersistableUriPermission(
                        u,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                    )
                } catch (_: Exception) {
                    try {
                        contentResolver.takePersistableUriPermission(
                            u,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION,
                        )
                    } catch (_: Exception) {
                    }
                }
            }
            if (!busy && picked.isNotEmpty()) hidePreviousResult()
            refreshFileList()
        }

    private val chooseFolder =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            uri ?: return@registerForActivityResult
            settingsPanel.onFolderPicked(uri)
        }

    private val requestNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            if (pendingStartAfterNotification) {
                pendingStartAfterNotification = false
                launchProcessingAsync()
            }
        }

    private val requestAllFilesAccess =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()) {
                startProcessing()
            } else {
                showHiddenStoragePermissionMessage()
            }
        }

    private val requestInstallPackages =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (::updateController.isInitialized) {
                updateController.onInstallPermissionResult()
            }
        }

    private var pendingDeleteOriginalUris: List<String> = emptyList()
    private var pendingDeleteDeletedSoFar = 0
    private var pendingDeleteFailedSoFar = 0
    private var pendingDeleteOutputs: List<ProcessedOutput> = emptyList()
    private var pendingDeleteIsSingleRecoverable = false
    private var pendingDeleteRetryTarget: OriginalFileDeleter.ResolvedTarget? = null
    private var deletePermissionRetryOutputs: List<ProcessedOutput>? = null

    /** 相册视频属于相机等其他应用，需要媒体读取权限才能定位到可删除的媒体库条目。 */
    private val requestMediaReadPermission =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            val outputs = deletePermissionRetryOutputs ?: return@registerForActivityResult
            deletePermissionRetryOutputs = null
            startDeleteOriginals(outputs, permissionAsked = true)
        }

    private val requestDeletePermission =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            val pending = pendingDeleteOriginalUris
            val outputs = pendingDeleteOutputs
            val singleRecoverable = pendingDeleteIsSingleRecoverable
            val retryTarget = pendingDeleteRetryTarget
            pendingDeleteOriginalUris = emptyList()
            pendingDeleteOutputs = emptyList()
            pendingDeleteIsSingleRecoverable = false
            pendingDeleteRetryTarget = null
            if (pending.isEmpty()) return@registerForActivityResult
            if (result.resultCode == RESULT_OK) {
                if (singleRecoverable && retryTarget != null) {
                    lifecycleScope.launch {
                        val res = withContext(Dispatchers.IO) {
                            OriginalFileDeleter.deleteDirect(this@MainActivity, retryTarget)
                        }
                        if (res is OriginalFileDeleter.SingleResult.Deleted) {
                            viewModel.deletedOriginalUris.add(retryTarget.originalUriText)
                            pendingDeleteDeletedSoFar++
                        } else {
                            if (res is OriginalFileDeleter.SingleResult.Failed) {
                                log("[删除原文件失败] ${res.reason}")
                            }
                            pendingDeleteFailedSoFar++
                        }
                        finishDeleteReport(outputs)
                    }
                } else {
                    viewModel.deletedOriginalUris.addAll(pending)
                    pendingDeleteDeletedSoFar += pending.size
                    finishDeleteReport(outputs)
                }
            } else if (pendingDeleteDeletedSoFar > 0 || pendingDeleteFailedSoFar > 0) {
                finishDeleteReport(outputs)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (bottomNav.selectedItemId == R.id.nav_settings) {
                    bottomNav.selectedItemId = R.id.nav_process
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        compressionConfig = loadCompressionPrefs()
        val initialSnapshot = UiSnapshot(
            selectedTab = savedInstanceState?.getInt("selected_tab", R.id.nav_process) ?: R.id.nav_process,
            modeId = savedInstanceState?.getInt("mode_id", R.id.btnModeLoudnorm) ?: R.id.btnModeLoudnorm,
            gentlePitch = savedInstanceState?.getBoolean("gentle_pitch", false) ?: false,
            compressEnabled = savedInstanceState?.getBoolean(
                "compress_enabled",
                settings.getBoolean("compress_enabled", false),
            ) ?: settings.getBoolean("compress_enabled", false),
            fineTuneExpanded = savedInstanceState?.getBoolean("fine_tune_expanded", false) ?: false,
            compressFineTuneExpanded = savedInstanceState?.getBoolean("compress_fine_tune_expanded", false) ?: false,
            logExpanded = false,
            logVisible = viewModel.completed != null,
            logText = viewModel.completed?.log.orEmpty(),
            hadProgressCard = viewModel.completed != null,
            processScrollY = 0,
            settingsScrollY = 0,
        )
        updateController = UpdateController(
            activity = this,
            uiContextProvider = { uiContext },
            onCheckingStateChanged = { checking ->
                if (::settingsPanel.isInitialized) settingsPanel.setCheckingUpdate(checking)
            },
            onRequestInstallPermission = { intent ->
                requestInstallPackages.launch(intent)
            },
        )
        feedbackController = FeedbackController(
            activity = this,
            uiContextProvider = { uiContext },
            recentLogProvider = {
                if (::tvLog.isInitialized) tvLog.text.toString()
                else viewModel.completed?.log.orEmpty()
            },
        )
        bindContentView(initialSnapshot)

        observeProcessingState()
        if (savedInstanceState == null) {
            handleShareIntent(intent)
            updateController.cleanupCacheAsync()
        }
    }

    /** 切换语言时原地重建视图树，避免 Activity/Window 销毁带来的黑屏闪烁。 */
    private fun rebuildUiForLocaleChange() {
        val snapshot = UiSnapshot(
            selectedTab = bottomNav.selectedItemId,
            modeId = modeToggle.checkedButtonId,
            gentlePitch = swGentlePitch.isChecked,
            compressEnabled = swCompress.isChecked,
            fineTuneExpanded = panelFineTune.visibility == View.VISIBLE,
            compressFineTuneExpanded = panelCompressFineTune.visibility == View.VISIBLE,
            logExpanded = tvLog.visibility == View.VISIBLE,
            logVisible = logSection.visibility == View.VISIBLE,
            logText = tvLog.text.toString(),
            hadProgressCard = progressCard.visibility == View.VISIBLE,
            processScrollY = svMain.scrollY,
            settingsScrollY = tabSettings.scrollY,
        )

        touchHelper.attachToRecyclerView(null)
        rvFiles.adapter = null
        renderedJobs = emptyList()
        bindContentView(snapshot)
        picked.forEach { file ->
            if (file.failedHint != null) {
                file.failedHint = uiContext.getString(R.string.meta_last_failed)
            }
        }

        restoreScrollBeforeDraw(svMain, snapshot.processScrollY)
        restoreScrollBeforeDraw(tabSettings, snapshot.settingsScrollY)
    }

    private fun restoreScrollBeforeDraw(view: View, scrollY: Int) {
        if (scrollY <= 0) return
        view.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (view.viewTreeObserver.isAlive) {
                    view.viewTreeObserver.removeOnPreDrawListener(this)
                }
                view.scrollTo(0, scrollY)
                return true
            }
        })
    }

    private fun isGentlePitchVisibleSetting(): Boolean =
        settings.getBoolean(SettingsPanel.KEY_SHOW_GENTLE_PITCH, false)

    private fun applyModeUi(mode: ProcessingMode, animate: Boolean = false) {
        if (animate && ::cardOptions.isInitialized) {
            (cardOptions as? ViewGroup)?.let { TransitionManager.beginDelayedTransition(it) }
        }
        val isLoudnorm = mode == ProcessingMode.LOUDNORM
        val isCompress = mode == ProcessingMode.COMPRESS
        val isRepair = mode == ProcessingMode.REPAIR
        val showPitch = isLoudnorm && isGentlePitchVisibleSetting()
        if (!showPitch) swGentlePitch.isChecked = false
        groupLoudnormOptions.visibility = if (isLoudnorm) View.VISIBLE else View.GONE
        groupGentlePitch.visibility = if (showPitch) View.VISIBLE else View.GONE
        groupRepairHint.visibility = if (isRepair) View.VISIBLE else View.GONE
        val showCompressPanel = isCompress || (isLoudnorm && swCompress.isChecked)
        panelCompressOptions.visibility = if (showCompressPanel) View.VISIBLE else View.GONE
        val locked = busy || preparingStart
        swGentlePitch.isEnabled = showPitch && !locked
        swCompress.isEnabled = isLoudnorm && !locked
        sbTarget.isEnabled = isLoudnorm && !locked
        sbStrength.isEnabled = isLoudnorm && !locked
        setCompressionControlsEnabled(showCompressPanel && !locked)
        if (showCompressPanel) updateCompressionEstimate()
    }

    private fun bindContentView(snapshot: UiSnapshot) {
        uiContext = AppLocale.themed(this)
        appliedEnglish = AppLocale.isEnglish(this)
        settingsPanel = SettingsPanel(uiContext)
        // 在旧界面仍可见时创建新视图，完成后一次替换，不降低窗口或内容透明度。
        val root = LayoutInflater.from(uiContext).inflate(
            R.layout.activity_main, findViewById<ViewGroup>(android.R.id.content), false,
        )
        setContentView(root)

        bottomNav = findViewById(R.id.bottomNav)
        tabProcess = findViewById(R.id.tabProcess)
        tabSettings = findViewById(R.id.tabSettings)
        svMain = findViewById(R.id.svMain)

        cardFiles = findViewById(R.id.cardFiles)
        emptyFilesGroup = findViewById(R.id.emptyFilesGroup)
        populatedFilesGroup = findViewById(R.id.populatedFilesGroup)
        btnPick = findViewById(R.id.btnPick)
        btnAddMore = findViewById(R.id.btnAddMore)
        btnClearFiles = findViewById(R.id.btnClearFiles)
        tvSelected = findViewById(R.id.tvSelected)
        tvFilesHint = findViewById(R.id.tvFilesHint)
        rvFiles = findViewById(R.id.rvFiles)
        rvFiles.layoutManager = LinearLayoutManager(this)
        rvFiles.adapter = fileAdapter
        touchHelper.attachToRecyclerView(rvFiles)
        concatRow = findViewById(R.id.concatRow)
        cbConcat = findViewById(R.id.cbConcat)

        cardOptions = findViewById(R.id.cardOptions)
        modeToggle = findViewById(R.id.modeToggle)
        btnModeLoudnorm = findViewById(R.id.btnModeLoudnorm)
        btnModeCompress = findViewById(R.id.btnModeCompress)
        btnModeRepair = findViewById(R.id.btnModeRepair)
        groupLoudnormOptions = findViewById(R.id.groupLoudnormOptions)
        groupGentlePitch = findViewById(R.id.groupGentlePitch)
        groupRepairHint = findViewById(R.id.groupRepairHint)
        rowParamHeader = findViewById(R.id.rowParamHeader)
        tvParamSummary = findViewById(R.id.tvParamSummary)
        tvToggleParams = findViewById(R.id.tvToggleParams)
        ivToggleParams = findViewById(R.id.ivToggleParams)
        chipPresets = findViewById(R.id.chipPresets)
        panelFineTune = findViewById(R.id.panelFineTune)
        tvTarget = findViewById(R.id.tvTarget)
        tvStrength = findViewById(R.id.tvStrength)
        sbTarget = findViewById(R.id.sbTarget)
        sbStrength = findViewById(R.id.sbStrength)
        swGentlePitch = findViewById(R.id.swGentlePitch)
        swCompress = findViewById(R.id.swCompress)
        panelCompressOptions = findViewById(R.id.panelCompressOptions)
        cardCompressHigh = findViewById(R.id.cardCompressHigh)
        cardCompressBalanced = findViewById(R.id.cardCompressBalanced)
        cardCompressSmall = findViewById(R.id.cardCompressSmall)
        tvPresetHighTitle = findViewById(R.id.tvPresetHighTitle)
        tvPresetHighDesc = findViewById(R.id.tvPresetHighDesc)
        tvPresetBalancedTitle = findViewById(R.id.tvPresetBalancedTitle)
        tvPresetBalancedDesc = findViewById(R.id.tvPresetBalancedDesc)
        tvPresetSmallTitle = findViewById(R.id.tvPresetSmallTitle)
        tvPresetSmallDesc = findViewById(R.id.tvPresetSmallDesc)
        cardSizeEstimate = findViewById(R.id.cardSizeEstimate)
        tvEstimateLabel = findViewById(R.id.tvEstimateLabel)
        tvEstimateValue = findViewById(R.id.tvEstimateValue)
        tvEstimateSaved = findViewById(R.id.tvEstimateSaved)
        rowCompressHeader = findViewById(R.id.rowCompressHeader)
        tvCompressSummary = findViewById(R.id.tvCompressSummary)
        tvToggleCompress = findViewById(R.id.tvToggleCompress)
        ivToggleCompress = findViewById(R.id.ivToggleCompress)
        panelCompressFineTune = findViewById(R.id.panelCompressFineTune)
        groupClarity = findViewById(R.id.groupClarity)
        chipClarity = findViewById(R.id.chipClarity)
        tvCompressQuality = findViewById(R.id.tvCompressQuality)
        sbCompressQuality = findViewById(R.id.sbCompressQuality)
        rowExtraSaving = findViewById(R.id.rowExtraSaving)
        swExtraSaving = findViewById(R.id.swExtraSaving)

        actionBar = findViewById(R.id.actionBar)
        btnStart = findViewById(R.id.btnStart)

        progressCard = findViewById(R.id.progressCard)
        tvStage = findViewById(R.id.tvStage)
        tvProgressSummary = findViewById(R.id.tvProgressSummary)
        tvProgressPercent = findViewById(R.id.tvProgressPercent)
        pbFile = findViewById(R.id.pbFile)
        tvProgressEta = findViewById(R.id.tvProgressEta)
        progressSteps = findViewById(R.id.progressSteps)
        outputActionsGroup = findViewById(R.id.outputActionsGroup)
        btnOpenOutput = findViewById(R.id.btnOpenOutput)
        btnShareOutput = findViewById(R.id.btnShareOutput)
        btnDeleteOriginal = findViewById(R.id.btnDeleteOriginal)
        logSection = findViewById(R.id.logSection)
        tvLog = findViewById(R.id.tvLog)

        settingsPanel.bind(
            root = tabSettings,
            onLanguageChanged = ::rebuildUiForLocaleChange,
            onChooseFolder = { chooseFolder.launch(null) },
            onCheckUpdate = { updateController.checkForUpdates(manual = true) },
            onSendFeedback = { feedbackController.showDialog() },
            onShowGentlePitchChanged = { applyModeUi(currentMode()) },
        )
        settingsPanel.setCheckingUpdate(updateController.isChecking())

        val toggleLog = findViewById<TextView>(R.id.toggleLog)
        toggleLog.setOnClickListener { view ->
            val show = tvLog.visibility != View.VISIBLE
            tvLog.visibility = if (show) View.VISIBLE else View.GONE
            (view as TextView).text = uiContext.getString(if (show) R.string.log_toggle_expanded else R.string.log_toggle_collapsed)
        }

        sbTarget.progress = settings.getInt("target_progress", 2).coerceIn(0, sbTarget.max)
        sbStrength.progress = settings.getInt("strength_progress", 35).coerceIn(0, sbStrength.max)
        updateParamTexts()
        syncPresetChipFromSliders()

        panelFineTune.visibility = if (snapshot.fineTuneExpanded) View.VISIBLE else View.GONE
        tvToggleParams.text = uiContext.getString(if (snapshot.fineTuneExpanded) R.string.toggle_collapse else R.string.toggle_fine_tune)
        ivToggleParams.rotation = if (snapshot.fineTuneExpanded) 180f else 0f

        rowParamHeader.setOnClickListener {
            (cardOptions as? ViewGroup)?.let { TransitionManager.beginDelayedTransition(it) }
            val expand = panelFineTune.visibility != View.VISIBLE
            panelFineTune.visibility = if (expand) View.VISIBLE else View.GONE
            tvToggleParams.text = uiContext.getString(if (expand) R.string.toggle_collapse else R.string.toggle_fine_tune)
            ivToggleParams.animate().rotation(if (expand) 180f else 0f).setDuration(150).start()
        }

        chipPresets.setOnCheckedStateChangeListener { _, checkedIds ->
            if (syncingParams) return@setOnCheckedStateChangeListener
            val preset = when (checkedIds.firstOrNull()) {
                R.id.chipPresetSoft -> 0 to 25      // -20 LUFS, 75%
                R.id.chipPresetStandard -> 2 to 35  // -18 LUFS, 85%
                R.id.chipPresetLoud -> 6 to 45      // -14 LUFS, 95%
                else -> return@setOnCheckedStateChangeListener
            }
            syncingParams = true
            sbTarget.progress = preset.first
            sbStrength.progress = preset.second
            syncingParams = false
            settings.edit()
                .putInt("target_progress", preset.first)
                .putInt("strength_progress", preset.second)
                .apply()
            updateParamTexts()
        }

        sbTarget.setOnSeekBarChangeListener(simpleSeek {
            updateParamTexts()
            if (!syncingParams) {
                settings.edit().putInt("target_progress", sbTarget.progress).apply()
                syncPresetChipFromSliders()
            }
        })
        sbStrength.setOnSeekBarChangeListener(simpleSeek {
            updateParamTexts()
            if (!syncingParams) {
                settings.edit().putInt("strength_progress", sbStrength.progress).apply()
                syncPresetChipFromSliders()
            }
        })

        // 压缩配置与交互绑定
        panelCompressFineTune.visibility = if (snapshot.compressFineTuneExpanded) View.VISIBLE else View.GONE
        tvToggleCompress.text = uiContext.getString(
            if (snapshot.compressFineTuneExpanded) R.string.toggle_collapse else R.string.toggle_fine_tune
        )
        ivToggleCompress.rotation = if (snapshot.compressFineTuneExpanded) 180f else 0f
        rowCompressHeader.setOnClickListener {
            (cardOptions as? ViewGroup)?.let { TransitionManager.beginDelayedTransition(it) }
            val expand = panelCompressFineTune.visibility != View.VISIBLE
            panelCompressFineTune.visibility = if (expand) View.VISIBLE else View.GONE
            tvToggleCompress.text = uiContext.getString(if (expand) R.string.toggle_collapse else R.string.toggle_fine_tune)
            ivToggleCompress.animate().rotation(if (expand) 180f else 0f).setDuration(150).start()
        }

        swCompress.isChecked = snapshot.compressEnabled
        swCompress.setOnCheckedChangeListener { _, checked ->
            settings.edit().putBoolean("compress_enabled", checked).apply()
            applyModeUi(currentMode(), animate = true)
            updateStartText()
        }

        cardCompressHigh.setOnClickListener { applyCompressionPreset(CompressionPreset.HIGH) }
        cardCompressBalanced.setOnClickListener { applyCompressionPreset(CompressionPreset.BALANCED) }
        cardCompressSmall.setOnClickListener { applyCompressionPreset(CompressionPreset.SMALL) }

        chipClarity.setOnCheckedStateChangeListener { _, checkedIds ->
            if (syncingCompress) return@setOnCheckedStateChangeListener
            val shortSide = when (checkedIds.firstOrNull()) {
                R.id.chipClarityOriginal -> 0
                R.id.chipClarityFull -> 1080
                R.id.chipClarityHd -> 720
                R.id.chipClarityCompact -> 540
                else -> return@setOnCheckedStateChangeListener
            }
            compressionConfig = compressionConfig.copy(
                maxShortSide = shortSide,
                capFps30 = CompressionConfig.defaultCapFps30(shortSide, compressionConfig.qualityPercent),
            )
            saveCompressionPrefs()
            syncCompressionViews()
        }

        sbCompressQuality.setOnSeekBarChangeListener(simpleSeek {
            if (syncingCompress) return@simpleSeek
            val q = (CompressionConfig.MIN_QUALITY + sbCompressQuality.progress)
                .coerceIn(CompressionConfig.MIN_QUALITY, CompressionConfig.MAX_QUALITY)
            compressionConfig = compressionConfig.copy(
                qualityPercent = q,
                capFps30 = CompressionConfig.defaultCapFps30(compressionConfig.maxShortSide, q),
                audioBitrate = CompressionConfig.audioBitrateForQuality(q),
            )
            saveCompressionPrefs()
            syncCompressionViews()
        })

        val hevcSupported = CompressionConfig.supportsHardwareHevc()
        if (!hevcSupported && compressionConfig.useHevc) {
            compressionConfig = compressionConfig.copy(useHevc = false)
        }
        swExtraSaving.setOnCheckedChangeListener { _, checked ->
            if (syncingCompress) return@setOnCheckedChangeListener
            compressionConfig = compressionConfig.copy(useHevc = checked && hevcSupported)
            saveCompressionPrefs()
            syncCompressionViews()
        }
        syncCompressionViews()

        modeToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            applyModeUi(modeForButtonId(checkedId), animate = true)
            updateStartText()
        }

        // 「拼接」总开关：勾选=全选所有视频进拼接组，取消=全不选
        cbConcat.setOnCheckedChangeListener { _, checked ->
            if (syncingConcat) return@setOnCheckedChangeListener
            picked.filterNot { it.isAudio }.forEach { it.inConcat = checked }
            updateStartText()
            refreshFileList()
        }

        val launchPicker = View.OnClickListener {
            pickVideos.launch(arrayOf("video/*", "audio/*"))
        }
        btnPick.setOnClickListener(launchPicker)
        btnAddMore.setOnClickListener(launchPicker)
        btnClearFiles.setOnClickListener {
            if (busy || preparingStart || picked.isEmpty()) return@setOnClickListener
            confirmClearFiles()
        }

        setHelp(R.id.helpTarget, uiContext.getString(R.string.help_target_title), uiContext.getString(R.string.help_target_msg))
        setHelp(R.id.helpGentlePitch, uiContext.getString(R.string.help_pitch_title), uiContext.getString(R.string.help_pitch_msg))
        setHelp(R.id.helpStrength, uiContext.getString(R.string.help_strength_title), uiContext.getString(R.string.help_strength_msg))
        setHelp(R.id.helpCompress, uiContext.getString(R.string.help_compress_title), uiContext.getString(R.string.help_compress_msg))
        setHelp(R.id.helpExtraSaving, uiContext.getString(R.string.help_extra_saving_title), uiContext.getString(R.string.help_extra_saving_msg))
        setHelp(R.id.helpConcat, uiContext.getString(R.string.help_concat_title), uiContext.getString(R.string.help_concat_msg))
        setHelp(R.id.helpRepair, uiContext.getString(R.string.help_repair_title), uiContext.getString(R.string.help_repair_msg))
        btnStart.setOnClickListener {
            if (busy) {
                confirmStop()
            } else if (!preparingStart) {
                startProcessingWithStorageCheck()
            }
        }

        val modeId = when (snapshot.modeId) {
            R.id.btnModeCompress -> R.id.btnModeCompress
            R.id.btnModeRepair -> R.id.btnModeRepair
            else -> R.id.btnModeLoudnorm
        }
        modeToggle.check(modeId)
        applyModeUi(modeForButtonId(modeId))
        swGentlePitch.isChecked = snapshot.gentlePitch && currentMode() == ProcessingMode.LOUDNORM && isGentlePitchVisibleSetting()

        bottomNav.selectedItemId = snapshot.selectedTab
        bottomNav.setOnItemSelectedListener { item ->
            showTab(item.itemId)
            true
        }
        showTab(snapshot.selectedTab, refreshSettings = false)

        tvLog.text = snapshot.logText
        logSection.visibility = if (snapshot.logVisible || busy) View.VISIBLE else View.GONE
        tvLog.visibility = if (snapshot.logExpanded) View.VISIBLE else View.GONE
        toggleLog.text = uiContext.getString(if (snapshot.logExpanded) R.string.log_toggle_expanded else R.string.log_toggle_collapsed)

        if (busy) {
            cardFiles.visibility = View.GONE
            cardOptions.visibility = View.GONE
            progressCard.visibility = View.VISIBLE
            logSection.visibility = View.VISIBLE
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        refreshFileList()

        if (busy || snapshot.hadProgressCard) {
            val stateToRender = ProcessingService.state.value.takeIf { it.runId != 0L } ?: lastRenderedState ?: viewModel.completed
            if (stateToRender != null) {
                renderProgress(stateToRender)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("selected_tab", bottomNav.selectedItemId)
        outState.putInt("mode_id", modeToggle.checkedButtonId)
        outState.putBoolean("gentle_pitch", swGentlePitch.isChecked)
        outState.putBoolean("compress_enabled", swCompress.isChecked)
        outState.putBoolean("fine_tune_expanded", panelFineTune.visibility == View.VISIBLE)
        outState.putBoolean("compress_fine_tune_expanded", panelCompressFineTune.visibility == View.VISIBLE)
    }

    override fun onResume() {
        super.onResume()
        settingsPanel.refresh()
        if (AppLocale.getLanguage(this) == AppLocale.LANG_SYSTEM &&
            AppLocale.isEnglish(this) != appliedEnglish
        ) {
            rebuildUiForLocaleChange()
        }
        updateController.checkForUpdates(manual = false)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (AppLocale.getLanguage(this) == AppLocale.LANG_SYSTEM &&
            AppLocale.isEnglish(this) != appliedEnglish
        ) {
            rebuildUiForLocaleChange()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
    }

    override fun onDestroy() {
        stopDialog?.dismiss()
        if (::updateController.isInitialized) updateController.dismiss()
        if (::feedbackController.isInitialized) feedbackController.dismiss()
        pendingUndoFile?.let { file ->
            if (picked.indexOf(file) < 0) file.thumbnail?.recycle()
        }
        pendingUndoFile = null
        thumbnailExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun confirmStop() {
        val state = ProcessingService.state.value
        if (!state.running || state.cancelRequested || stopDialog?.isShowing == true) return
        stopDialog = MaterialAlertDialogBuilder(uiContext)
            .setTitle(R.string.stop_title)
            .setMessage(R.string.stop_body)
            .setNegativeButton(R.string.stop_dismiss, null)
            .setPositiveButton(R.string.stop_confirm) { _, _ ->
                if (ProcessingService.state.value.runId == state.runId) ProcessingService.cancel()
            }
            .show()
    }

    private fun confirmClearFiles() {
        val hasEdits = picked.any { it.clipRanges != null || it.coverPositionMs != null }
        val message = if (hasEdits) {
            uiContext.getString(R.string.clear_confirm_msg_edits, picked.size)
        } else {
            uiContext.getString(R.string.clear_confirm_msg, picked.size)
        }
        MaterialAlertDialogBuilder(uiContext)
            .setTitle(R.string.clear_confirm_title)
            .setMessage(message)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.btn_clear_files) { _, _ ->
                pendingUndoFile?.let { file ->
                    if (picked.indexOf(file) < 0) file.thumbnail?.recycle()
                }
                pendingUndoFile = null
                picked.forEach { it.thumbnail?.recycle() }
                picked.clear()
                refreshFileList()
            }
            .show()
    }

    private fun showTab(itemId: Int, refreshSettings: Boolean = true) {
        val showSettings = itemId == R.id.nav_settings
        tabProcess.visibility = if (showSettings) View.GONE else View.VISIBLE
        tabSettings.visibility = if (showSettings) View.VISIBLE else View.GONE
        if (showSettings && refreshSettings) settingsPanel.refresh()
    }

    private fun hidePreviousResult() {
        progressCard.visibility = View.GONE
        logSection.visibility = View.GONE
        tvLog.text = ""
        tvLog.visibility = View.GONE
        findViewById<TextView>(R.id.toggleLog).text = uiContext.getString(R.string.log_toggle_collapsed)
        renderedJobs = emptyList()
        lastRenderedState = null
        viewModel.completed = null
        viewModel.deletedOriginalUris.clear()
        outputActionsGroup.visibility = View.GONE
    }

    private fun modeForButtonId(buttonId: Int): ProcessingMode = when (buttonId) {
        R.id.btnModeCompress -> ProcessingMode.COMPRESS
        R.id.btnModeRepair -> ProcessingMode.REPAIR
        else -> ProcessingMode.LOUDNORM
    }

    private fun currentMode(): ProcessingMode = modeForButtonId(modeToggle.checkedButtonId)

    private fun isRepairMode() = currentMode() == ProcessingMode.REPAIR

    private fun isCompressionActive(): Boolean {
        val mode = currentMode()
        return mode == ProcessingMode.COMPRESS || (mode == ProcessingMode.LOUDNORM && swCompress.isChecked)
    }

    private fun loadCompressionPrefs(): CompressionConfig {
        val shortSide = settings.getInt("compress_max_short_side", CompressionPreset.BALANCED.maxShortSide)
            .coerceAtLeast(0)
        val quality = settings.getInt("compress_quality", CompressionPreset.BALANCED.qualityPercent)
            .coerceIn(CompressionConfig.MIN_QUALITY, CompressionConfig.MAX_QUALITY)
        val useHevc = settings.getBoolean("compress_use_hevc", false) && CompressionConfig.supportsHardwareHevc()
        val capFps30 = settings.getBoolean(
            "compress_cap_fps30",
            CompressionConfig.defaultCapFps30(shortSide, quality),
        )
        return CompressionConfig(
            maxShortSide = shortSide,
            qualityPercent = quality,
            useHevc = useHevc,
            capFps30 = capFps30,
            audioBitrate = CompressionConfig.audioBitrateForQuality(quality),
        )
    }

    private fun saveCompressionPrefs() {
        settings.edit()
            .putInt("compress_max_short_side", compressionConfig.maxShortSide)
            .putInt("compress_quality", compressionConfig.qualityPercent)
            .putBoolean("compress_use_hevc", compressionConfig.useHevc)
            .putBoolean("compress_cap_fps30", compressionConfig.capFps30)
            .apply()
    }

    private fun applyCompressionPreset(preset: CompressionPreset) {
        if (busy || preparingStart) return
        compressionConfig = preset.toConfig(useHevc = compressionConfig.useHevc)
        saveCompressionPrefs()
        syncCompressionViews()
    }

    private fun setCompressionControlsEnabled(enabled: Boolean) {
        val alpha = if (enabled) 1f else 0.5f
        cardCompressHigh.isEnabled = enabled
        cardCompressBalanced.isEnabled = enabled
        cardCompressSmall.isEnabled = enabled
        cardCompressHigh.alpha = alpha
        cardCompressBalanced.alpha = alpha
        cardCompressSmall.alpha = alpha
        sbCompressQuality.isEnabled = enabled
        swExtraSaving.isEnabled = enabled
        for (i in 0 until chipClarity.childCount) {
            chipClarity.getChildAt(i).isEnabled = enabled
        }
    }

    private fun syncCompressionViews() {
        syncingCompress = true
        val clarityId = when (compressionConfig.maxShortSide) {
            0 -> R.id.chipClarityOriginal
            1080 -> R.id.chipClarityFull
            540 -> R.id.chipClarityCompact
            else -> R.id.chipClarityHd
        }
        chipClarity.check(clarityId)
        sbCompressQuality.progress = (compressionConfig.qualityPercent - CompressionConfig.MIN_QUALITY)
            .coerceIn(0, sbCompressQuality.max)
        swExtraSaving.isChecked = compressionConfig.useHevc
        syncingCompress = false

        val audioOnly = picked.isNotEmpty() && picked.all { it.isAudio }
        groupClarity.visibility = if (audioOnly) View.GONE else View.VISIBLE
        rowExtraSaving.visibility = if (!audioOnly && CompressionConfig.supportsHardwareHevc()) {
            View.VISIBLE
        } else View.GONE

        val qualityLabel = qualityLevelText(compressionConfig.qualityPercent)
        tvCompressQuality.text = uiContext.getString(R.string.label_compress_quality, qualityLabel)

        val clarityLabel = when (compressionConfig.maxShortSide) {
            0 -> uiContext.getString(R.string.clarity_original)
            1080 -> uiContext.getString(R.string.clarity_full)
            540 -> uiContext.getString(R.string.clarity_compact)
            else -> uiContext.getString(R.string.clarity_hd)
        }
        tvCompressSummary.text = when {
            audioOnly -> qualityLabel
            compressionConfig.useHevc -> uiContext.getString(
                R.string.compress_summary_extra_fmt, clarityLabel, qualityLabel,
            )
            else -> uiContext.getString(R.string.compress_summary_fmt, clarityLabel, qualityLabel)
        }

        updateCompressionPresetCards()
        updateCompressionEstimate()
    }

    private fun qualityLevelText(qualityPercent: Int): String = uiContext.getString(
        when {
            qualityPercent <= 35 -> R.string.quality_level_smallest
            qualityPercent <= 55 -> R.string.quality_level_compact
            qualityPercent <= 74 -> R.string.quality_level_balanced
            qualityPercent <= 86 -> R.string.quality_level_high
            else -> R.string.quality_level_highest
        }
    )

    private fun updateCompressionPresetCards() {
        val selected = compressionConfig.matchingPreset()
        val selectedBg = MaterialColors.getColor(
            cardCompressBalanced, com.google.android.material.R.attr.colorSecondaryContainer,
        )
        val unselectedBg = MaterialColors.getColor(
            cardCompressBalanced, com.google.android.material.R.attr.colorSurface,
        )
        val selectedStroke = MaterialColors.getColor(
            cardCompressBalanced, androidx.appcompat.R.attr.colorPrimary,
        )
        val unselectedStroke = MaterialColors.getColor(
            cardCompressBalanced, com.google.android.material.R.attr.colorOutlineVariant,
        )
        val selectedTitle = MaterialColors.getColor(
            cardCompressBalanced, com.google.android.material.R.attr.colorOnSecondaryContainer,
        )
        val unselectedTitle = MaterialColors.getColor(
            cardCompressBalanced, com.google.android.material.R.attr.colorOnSurface,
        )
        val unselectedDesc = MaterialColors.getColor(
            cardCompressBalanced, com.google.android.material.R.attr.colorOnSurfaceVariant,
        )

        fun styleCard(card: MaterialCardView, title: TextView, desc: TextView, active: Boolean) {
            card.setCardBackgroundColor(if (active) selectedBg else unselectedBg)
            card.strokeColor = if (active) selectedStroke else unselectedStroke
            card.strokeWidth = dp(if (active) 2 else 1)
            title.setTextColor(if (active) selectedTitle else unselectedTitle)
            desc.setTextColor(if (active) selectedStroke else unselectedDesc)
        }

        styleCard(cardCompressHigh, tvPresetHighTitle, tvPresetHighDesc, selected == CompressionPreset.HIGH)
        styleCard(cardCompressBalanced, tvPresetBalancedTitle, tvPresetBalancedDesc, selected == CompressionPreset.BALANCED)
        styleCard(cardCompressSmall, tvPresetSmallTitle, tvPresetSmallDesc, selected == CompressionPreset.SMALL)
    }

    private fun updateCompressionEstimate() {
        if (!::cardSizeEstimate.isInitialized) return
        if (!isCompressionActive() || picked.isEmpty()) {
            cardSizeEstimate.visibility = View.GONE
            return
        }
        cardSizeEstimate.visibility = View.VISIBLE
        val specs = picked.map { pf ->
            val effMs = pf.clipRanges?.sumOf { it.durationMs } ?: pf.durationMs
            CompressionConfig.FileSpec(
                sizeBytes = pf.sizeBytes,
                durationMs = pf.durationMs,
                effectiveDurationMs = effMs,
                displayWidth = pf.displayWidth,
                displayHeight = pf.displayHeight,
                fps = pf.fps,
                isAudio = pf.isAudio,
            )
        }
        val estimate = CompressionConfig.estimateBatchSize(specs, compressionConfig)
        if (estimate == null) {
            tvEstimateLabel.visibility = View.GONE
            tvEstimateSaved.visibility = View.GONE
            tvEstimateValue.text = uiContext.getString(R.string.compress_estimate_loading)
            return
        }
        if (estimate.littleRoomToShrink) {
            tvEstimateLabel.visibility = View.GONE
            tvEstimateSaved.visibility = View.GONE
            tvEstimateValue.text = uiContext.getString(R.string.compress_estimate_already_small)
        } else {
            tvEstimateLabel.visibility = View.VISIBLE
            tvEstimateSaved.visibility = View.VISIBLE
            tvEstimateValue.text = uiContext.getString(
                R.string.compress_estimate_range,
                formatBytes(estimate.originalBytes),
                formatBytes(estimate.estimatedBytes),
            )
            tvEstimateSaved.text = uiContext.getString(R.string.compress_estimate_saved, estimate.savedPercent)
        }
    }

    private fun updateParamTexts() {
        val lufs = targetLufs().toInt()
        val pct = (strength() * 100).toInt()
        tvTarget.text = uiContext.getString(R.string.label_target_lufs, lufs)
        tvStrength.text = uiContext.getString(R.string.label_strength, pct)
        tvParamSummary.text = uiContext.getString(R.string.param_summary, lufs, pct)
    }

    private fun syncPresetChipFromSliders() {
        val targetId = when (sbTarget.progress to sbStrength.progress) {
            0 to 25 -> R.id.chipPresetSoft
            2 to 35 -> R.id.chipPresetStandard
            6 to 45 -> R.id.chipPresetLoud
            else -> View.NO_ID
        }
        syncingParams = true
        if (targetId == View.NO_ID) {
            chipPresets.clearCheck()
        } else {
            chipPresets.check(targetId)
        }
        syncingParams = false
    }

    /** 界面只观察服务状态；媒体任务不再持有 Activity 或调用它的方法。 */
    private fun observeProcessingState() {
        lifecycleScope.launch {
            ProcessingService.state.collect { state ->
                if (state.runId == 0L) return@collect
                if (!state.running || state.cancelRequested) stopDialog?.dismiss()
                cancelRequested.set(state.cancelRequested)
                if (state.running) {
                    preparingStart = false
                    val wasBusy = busy
                    val cancelChanged = lastRenderedState?.cancelRequested != state.cancelRequested
                    if (!wasBusy) setUiBusy(true)
                    renderProgress(state)
                    if (tvLog.text.toString() != state.log) {
                        tvLog.text = state.log
                    }
                    if (!wasBusy || cancelChanged) updateStartText()
                    return@collect
                }

                val result = state.result ?: return@collect
                preparingStart = false
                if (tvLog.text.toString() != state.log) tvLog.text = state.log
                viewModel.completed = state
                val saved = result.completedInputs()
                val iterator = picked.iterator()
                while (iterator.hasNext()) {
                    val file = iterator.next()
                    if (file.uri.toString() in saved) {
                        file.thumbnail?.recycle()
                        iterator.remove()
                    } else if (!result.cancelled) {
                        file.failedHint = uiContext.getString(R.string.meta_last_failed)
                    }
                }
                setUiBusy(false)
                renderProgress(state)
                refreshFileList()
                progressCard.doOnNextLayout {
                    if (viewModel.completed?.runId == state.runId) svMain.scrollTo(0, progressCard.top - dp(12))
                }
                ProcessingService.acknowledgeResult(state.runId)
            }
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun renderProgress(state: ProcessingService.ProcessingState) {
        val previous = lastRenderedState
        lastRenderedState = state
        if (progressCard.visibility != View.VISIBLE) progressCard.visibility = View.VISIBLE
        val logVis = if (state.log.isNotBlank()) View.VISIBLE else View.GONE
        if (logSection.visibility != logVis) logSection.visibility = logVis
        val result = state.result
        val allSucceeded = result?.success == true
        val percent = if (allSucceeded) 100 else state.progress.coerceAtMost(99)
        if (pbFile.progress != percent) pbFile.progress = percent
        val percentText = "$percent%"
        if (tvProgressPercent.text != percentText) tvProgressPercent.text = percentText
        val single = state.jobs.singleOrNull()
        val index = single?.steps?.indexOf(single.phase) ?: -1
        val stageText = when {
            result?.cancelled == true -> uiContext.getString(R.string.stage_cancelled)
            allSucceeded -> uiContext.getString(R.string.stage_done)
            result != null && result.outputs.isEmpty() -> uiContext.getString(R.string.status_failed)
            result != null -> uiContext.getString(R.string.stage_partial_fail)
            state.cancelRequested -> uiContext.getString(R.string.stage_cancelling)
            state.jobs.isEmpty() -> uiContext.getString(R.string.stage_preparing)
            single != null -> single.phase?.let { uiContext.getString(it.labelRes) } ?: uiContext.getString(R.string.stage_preparing)
            else -> uiContext.getString(R.string.stage_batch)
        }
        if (tvStage.text != stageText) tvStage.text = stageText
        val summaryText = when {
            single != null -> single.output?.name ?: single.title
            result?.cancelled == true -> uiContext.getString(R.string.proc_cancelled_summary, result.outputs.size, state.jobs.size - result.outputs.size)
            result != null && state.jobs.isNotEmpty() && !result.success -> uiContext.getString(R.string.proc_batch_summary, result.outputs.size, state.jobs.size - result.outputs.size)
            state.jobs.isNotEmpty() -> uiContext.getString(R.string.summary_batch, state.jobs.size, state.jobs.count { it.finished && it.success })
            else -> uiContext.getString(R.string.summary_loading)
        }
        if (tvProgressSummary.text != summaryText) tvProgressSummary.text = summaryText
        val stepText = when {
            result != null && state.jobs.isEmpty() -> result.notificationText
            result != null -> ""
            state.cancelRequested -> uiContext.getString(R.string.eta_cancelling)
            single != null && index >= 0 -> {
                val remaining = single.steps.size - index - 1
                if (remaining > 0) uiContext.getString(R.string.eta_step_remaining, index + 1, single.steps.size, remaining)
                else uiContext.getString(R.string.eta_step_last, index + 1, single.steps.size)
            }
            else -> ""
        }
        if (tvProgressEta.text != stepText) tvProgressEta.text = stepText
        val stepVis = if (stepText.isEmpty()) View.GONE else View.VISIBLE
        if (tvProgressEta.visibility != stepVis) tvProgressEta.visibility = stepVis
        val stoppingChanged = previous?.cancelRequested != state.cancelRequested
        if (renderedJobs == state.jobs && result == null && !stoppingChanged) return
        val oldJobs = renderedJobs
        renderedJobs = state.jobs
        val outputs = result?.outputs.orEmpty()
        if (single == null) {
            if (oldJobs.size != state.jobs.size || previous?.runId != state.runId) progressSteps.removeAllViews()
            state.jobs.forEachIndexed { i, job ->
                val existing = progressSteps.getChildAt(i)
                if (existing != null && oldJobs.getOrNull(i) == job && (!stoppingChanged || job.finished)) {
                    return@forEachIndexed
                }
                val row = existing ?: LayoutInflater.from(uiContext).inflate(R.layout.item_job_progress, progressSteps, false)
                    .also { progressSteps.addView(it) }
                row.bindJob(
                    job = job,
                    stopping = state.cancelRequested,
                    deletedOriginalUris = viewModel.deletedOriginalUris,
                    play = ::openOutput,
                    share = ::shareOutputs,
                    deleteOriginal = ::confirmDeleteOriginals,
                )
            }
            if (result != null && outputs.size > 1) {
                outputActionsGroup.visibility = View.VISIBLE
                outputActionsGroup.findViewById<View>(R.id.reportPanel).visibility = View.GONE
                btnOpenOutput.visibility = View.GONE
                btnShareOutput.text = uiContext.getString(R.string.btn_share_all, outputs.size)
                btnShareOutput.setOnClickListener { shareOutputs(outputs) }
                bindDeleteOriginalButton(outputs)
            }
            return
        }

        progressSteps.removeAllViews()
        if (result != null && outputs.size == 1) {
            val output = outputs.single()
            outputActionsGroup.visibility = View.VISIBLE
            outputActionsGroup.bindReport(output, expanded = true)
            btnOpenOutput.visibility = View.VISIBLE
            btnOpenOutput.setOnClickListener { openOutput(output) }
            btnShareOutput.text = uiContext.getString(R.string.btn_share_output)
            btnShareOutput.setOnClickListener { shareOutputs(outputs) }
            bindDeleteOriginalButton(outputs)
            return
        }
        val foreground = MaterialColors.getColor(
            progressSteps, com.google.android.material.R.attr.colorOnSurface,
        )
        val green = if (MaterialColors.isColorLight(foreground))
            0xFF43D77A.toInt() else 0xFF16883F.toInt()
        fun addRow(title: String, status: String, done: Boolean, active: Boolean, number: Int) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(9), 0, dp(9))
            }
            row.addView(TextView(this).apply {
                text = if (done) "✓" else number.toString()
                gravity = Gravity.CENTER
                textSize = 14f
                setTextColor(if (active) android.graphics.Color.WHITE else if (done) green else foreground)
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(
                        if (active) 0xFF16883F.toInt()
                        else androidx.core.graphics.ColorUtils.setAlphaComponent(if (done) green else foreground, 22)
                    )
                }
                alpha = if (done || active) 1f else 0.55f
            }, LinearLayout.LayoutParams(dp(28), dp(28)))
            row.addView(TextView(this).apply {
                text = title
                textSize = 14f
                setTextColor(foreground)
                alpha = if (done || active) 1f else 0.55f
                setPadding(dp(10), 0, dp(8), 0)
                if (active) setTypeface(typeface, android.graphics.Typeface.BOLD)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(TextView(this).apply {
                text = status
                textSize = 12f
                setTextColor(foreground)
                alpha = 0.65f
            }, LinearLayout.LayoutParams(dp(64), ViewGroup.LayoutParams.WRAP_CONTENT))
            progressSteps.addView(row)
        }
        single.steps.forEachIndexed { stepIndex, phase ->
            val done = single.success || stepIndex < index
            val active = stepIndex == index && !single.finished
            val status = when {
                done -> R.string.status_done
                single.cancelled -> R.string.status_cancelled
                single.finished && stepIndex == index -> R.string.status_failed
                active && state.cancelRequested -> R.string.status_cancelling
                active -> R.string.status_running
                else -> R.string.status_pending
            }
            addRow(uiContext.getString(phase.labelRes), uiContext.getString(status), done, active, stepIndex + 1)
        }
    }

    private fun openOutput(output: ProcessedOutput) {
        val uri = Uri.parse(output.uriText)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, output.mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(Intent.createChooser(intent, uiContext.getString(R.string.chooser_play_output)))
        } catch (_: Exception) {
            Toast.makeText(uiContext, R.string.toast_no_player, Toast.LENGTH_SHORT).show()
        }
    }

    private fun shareOutputs(outputs: List<ProcessedOutput>) {
        if (outputs.isEmpty()) return
        val uris = ArrayList(outputs.map { Uri.parse(it.uriText) })
        val mimeType = when {
            outputs.all { it.isAudio } -> "audio/*"
            outputs.none { it.isAudio } -> "video/*"
            else -> "*/*"
        }
        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = outputs.first().mimeType
                putExtra(Intent.EXTRA_STREAM, uris.first())
                clipData = ClipData.newRawUri(outputs.first().name, uris.first())
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = mimeType
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                val clip = ClipData.newRawUri(outputs.first().name, uris.first())
                for (i in 1 until uris.size) clip.addItem(ClipData.Item(uris[i]))
                clipData = clip
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        try {
            startActivity(Intent.createChooser(intent, uiContext.getString(R.string.chooser_share_output)))
        } catch (_: Exception) {
            Toast.makeText(uiContext, R.string.toast_no_share_app, Toast.LENGTH_SHORT).show()
        }
    }

    private fun bindDeleteOriginalButton(outputs: List<ProcessedOutput>) {
        val outputSet = outputs.map { it.uriText }.toSet()
        val allInputs = outputs.flatMap { it.inputUris }.distinct().filterNot { it in outputSet }
        if (allInputs.isEmpty()) {
            btnDeleteOriginal.visibility = View.GONE
            return
        }
        val remaining = allInputs.filterNot { it in viewModel.deletedOriginalUris }
        val errorColor = MaterialColors.getColor(btnDeleteOriginal, androidx.appcompat.R.attr.colorError)
        val mutedColor = MaterialColors.getColor(btnDeleteOriginal, com.google.android.material.R.attr.colorOnSurfaceVariant)
        btnDeleteOriginal.visibility = View.VISIBLE
        if (remaining.isEmpty()) {
            btnDeleteOriginal.isEnabled = false
            btnDeleteOriginal.text = uiContext.getString(R.string.btn_original_deleted)
            btnDeleteOriginal.setTextColor(mutedColor)
            btnDeleteOriginal.iconTint = ColorStateList.valueOf(mutedColor)
            btnDeleteOriginal.setOnClickListener(null)
        } else {
            btnDeleteOriginal.isEnabled = true
            btnDeleteOriginal.text = if (remaining.size == 1) {
                uiContext.getString(R.string.btn_delete_original)
            } else {
                uiContext.getString(R.string.btn_delete_originals, remaining.size)
            }
            btnDeleteOriginal.setTextColor(errorColor)
            btnDeleteOriginal.iconTint = ColorStateList.valueOf(errorColor)
            btnDeleteOriginal.setOnClickListener { confirmDeleteOriginals(outputs) }
        }
    }

    private fun confirmDeleteOriginals(outputs: List<ProcessedOutput>) =
        startDeleteOriginals(outputs, permissionAsked = false)

    /**
     * 先把每个原文件解析为本地路径与类型化媒体库条目；未命中且尚未授权时申请媒体读取权限后重试。
     * Android 11+ 优先走系统删除确认弹窗；弹窗不可用或非媒体库文件时，支持 SAF 删除与所有文件访问权限兜底。
     */
    private fun startDeleteOriginals(outputs: List<ProcessedOutput>, permissionAsked: Boolean) {
        val allOutputUris = (lastRenderedState?.result?.outputs.orEmpty() + outputs).map { it.uriText }.toSet()
        val rawTargets = buildList {
            val seen = mutableSetOf<String>()
            for (output in outputs) {
                for (uriText in output.inputUris) {
                    if (uriText !in allOutputUris && uriText !in viewModel.deletedOriginalUris && seen.add(uriText)) {
                        add(uriText to output.isAudio)
                    }
                }
            }
        }
        if (rawTargets.isEmpty()) return

        lifecycleScope.launch {
            val resolved = withContext(Dispatchers.IO) {
                rawTargets.map { (uriText, isAudio) ->
                    OriginalFileDeleter.resolveTarget(this@MainActivity, uriText, isAudio)
                }
            }
            val needsMediaLookup = resolved.filter {
                it.mediaUri == null && !OriginalFileDeleter.canUseDirectFileDelete(it)
            }
            if (needsMediaLookup.isNotEmpty() && !permissionAsked &&
                !OriginalFileDeleter.hasMediaReadPermission(this@MainActivity, needsMediaLookup)
            ) {
                deletePermissionRetryOutputs = outputs
                requestMediaReadPermission.launch(OriginalFileDeleter.mediaReadPermissions(needsMediaLookup))
                return@launch
            }
            val mediaTargets = resolved.filter { it.mediaUri != null }
            val directTargets = resolved.filter { it.mediaUri == null }
            pendingDeleteDeletedSoFar = 0
            pendingDeleteFailedSoFar = 0

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // 全部是类型化媒体库条目时，优先直接拉起系统确认弹窗，避免二次确认。
                if (directTargets.isEmpty() && mediaTargets.isNotEmpty()) {
                    val (sender, error) = OriginalFileDeleter.createMediaStoreDeleteIntent(
                        this@MainActivity,
                        mediaTargets.mapNotNull { it.mediaUri },
                    )
                    if (sender != null) {
                        pendingDeleteOriginalUris = mediaTargets.map { it.originalUriText }
                        pendingDeleteOutputs = outputs
                        pendingDeleteIsSingleRecoverable = false
                        requestDeletePermission.launch(IntentSenderRequest.Builder(sender).build())
                        return@launch
                    }
                    if (error != null) log("[删除原文件回退] $error")
                    // 系统弹窗不可用时回退到直接删除（含 SAF 与 MANAGE_EXTERNAL_STORAGE 兜底）
                    showDeleteConfirm(resolved.size) {
                        executeDeleteTargets(resolved, emptyList(), outputs)
                    }
                    return@launch
                }
                showDeleteConfirm(resolved.size) {
                    executeDeleteTargets(directTargets, mediaTargets, outputs)
                }
            } else {
                // Android 10 没有批量删除弹窗：全部走直接删除，必要时触发系统授权。
                showDeleteConfirm(resolved.size) {
                    executeDeleteTargets(resolved, emptyList(), outputs)
                }
            }
        }
    }

    private fun showDeleteConfirm(count: Int, onConfirm: () -> Unit) {
        MaterialAlertDialogBuilder(uiContext)
            .setTitle(R.string.delete_original_confirm_title)
            .setMessage(uiContext.getString(R.string.delete_original_confirm_msg, count))
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.delete_original_confirm_action) { _, _ -> onConfirm() }
            .show()
    }

    private fun executeDeleteTargets(
        directTargets: List<OriginalFileDeleter.ResolvedTarget>,
        mediaTargets: List<OriginalFileDeleter.ResolvedTarget>,
        outputs: List<ProcessedOutput>,
    ) {
        lifecycleScope.launch {
            var recoverableSender: android.content.IntentSender? = null
            var recoverable: OriginalFileDeleter.ResolvedTarget? = null
            val failedLogs = mutableListOf<String>()
            withContext(Dispatchers.IO) {
                for (target in directTargets) {
                    when (val res = OriginalFileDeleter.deleteDirect(this@MainActivity, target)) {
                        is OriginalFileDeleter.SingleResult.Deleted -> {
                            viewModel.deletedOriginalUris.add(target.originalUriText)
                            pendingDeleteDeletedSoFar++
                        }
                        is OriginalFileDeleter.SingleResult.NeedsConsent -> {
                            if (recoverableSender == null) {
                                recoverableSender = res.intentSender
                                recoverable = target
                            } else {
                                pendingDeleteFailedSoFar++
                            }
                        }
                        is OriginalFileDeleter.SingleResult.Failed -> {
                            failedLogs.add(res.reason)
                            pendingDeleteFailedSoFar++
                        }
                    }
                }
            }
            failedLogs.forEach { log("[删除原文件失败] $it") }
            val consent = recoverable
            if (recoverableSender != null && consent != null) {
                pendingDeleteOriginalUris = listOf(consent.originalUriText)
                pendingDeleteRetryTarget = consent
                pendingDeleteOutputs = outputs
                pendingDeleteIsSingleRecoverable = true
                requestDeletePermission.launch(IntentSenderRequest.Builder(recoverableSender!!).build())
                return@launch
            }
            if (mediaTargets.isNotEmpty()) {
                val (sender, error) = OriginalFileDeleter.createMediaStoreDeleteIntent(
                    this@MainActivity,
                    mediaTargets.mapNotNull { it.mediaUri },
                )
                if (sender != null) {
                    pendingDeleteOriginalUris = mediaTargets.map { it.originalUriText }
                    pendingDeleteOutputs = outputs
                    pendingDeleteIsSingleRecoverable = false
                    requestDeletePermission.launch(IntentSenderRequest.Builder(sender).build())
                    return@launch
                }
                if (error != null) log("[删除原文件回退] $error")
                val fallbackLogs = mutableListOf<String>()
                withContext(Dispatchers.IO) {
                    for (target in mediaTargets) {
                        when (val res = OriginalFileDeleter.deleteDirect(this@MainActivity, target)) {
                            is OriginalFileDeleter.SingleResult.Deleted -> {
                                viewModel.deletedOriginalUris.add(target.originalUriText)
                                pendingDeleteDeletedSoFar++
                            }
                            is OriginalFileDeleter.SingleResult.NeedsConsent -> {
                                pendingDeleteFailedSoFar++
                            }
                            is OriginalFileDeleter.SingleResult.Failed -> {
                                fallbackLogs.add(res.reason)
                                pendingDeleteFailedSoFar++
                            }
                        }
                    }
                }
                fallbackLogs.forEach { log("[删除原文件失败] $it") }
            }
            finishDeleteReport(outputs)
        }
    }

    private fun finishDeleteReport(contextOutputs: List<ProcessedOutput>) {
        val deleted = pendingDeleteDeletedSoFar
        val failed = pendingDeleteFailedSoFar
        pendingDeleteDeletedSoFar = 0
        pendingDeleteFailedSoFar = 0
        val message = when {
            deleted > 0 && failed == 0 -> uiContext.getString(R.string.toast_original_deleted, deleted)
            deleted > 0 && failed > 0 -> uiContext.getString(R.string.toast_original_delete_partial, deleted, failed)
            else -> uiContext.getString(R.string.toast_original_delete_failed)
        }
        Toast.makeText(uiContext, message, Toast.LENGTH_SHORT).show()

        val state = lastRenderedState
        val allOutputs = state?.result?.outputs.orEmpty().ifEmpty { contextOutputs }
        if (allOutputs.isNotEmpty()) {
            bindDeleteOriginalButton(allOutputs)
        }
        if (state != null && state.jobs.size > 1) {
            state.jobs.forEachIndexed { i, job ->
                val row = progressSteps.getChildAt(i) ?: return@forEachIndexed
                if (job.output != null) {
                    row.bindJob(
                        job = job,
                        stopping = state.cancelRequested,
                        deletedOriginalUris = viewModel.deletedOriginalUris,
                        play = ::openOutput,
                        share = ::shareOutputs,
                        deleteOriginal = ::confirmDeleteOriginals,
                    )
                }
            }
        }
    }

    /** 接收从 Telegram 等 App 分享过来的音视频，直接加进待处理列表。 */
    private fun handleShareIntent(intent: Intent?) {
        intent ?: return
        @Suppress("DEPRECATION")
        val uris: List<Uri> = when (intent.action) {
            Intent.ACTION_SEND ->
                listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri)
            Intent.ACTION_SEND_MULTIPLE ->
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                    ?.filterNotNull() ?: emptyList()
            else -> emptyList()
        }
        if (uris.isEmpty()) return
        bottomNav.selectedItemId = R.id.nav_process
        if (busy || preparingStart) {
            val msg = uiContext.getString(R.string.log_busy_share)
            log(msg)
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            return
        }
        for (u in uris) {
            if (picked.any { it.uri == u }) continue
            val name = displayName(u) ?: uiContext.getString(R.string.fallback_shared_name, picked.size + 1)
            picked.add(PickedFile(u, name, isAudioUri(u, name)))
        }
        hidePreviousResult()
        refreshFileList()
    }

    private fun targetLufs() = -20.0 + sbTarget.progress          // 0..8 → -20..-12
    private fun strength() = (50 + sbStrength.progress) / 100.0   // 0..50 → 0.5..1.0

    /** 拼接组有效需 2 个以上视频；不足按各自单独处理。 */
    private fun willConcat() = picked.count { it.inConcat && !it.isAudio } >= 2

    private fun setHelp(viewId: Int, title: String, message: String) {
        findViewById<View>(viewId).setOnClickListener {
            MaterialAlertDialogBuilder(uiContext)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton(R.string.dialog_got_it, null)
                .show()
        }
    }

    private fun updateStartText() {
        if (busy) {
            btnStart.text = uiContext.getString(if (cancelRequested.get()) R.string.btn_cancelling else R.string.btn_cancel_process)
            btnStart.isEnabled = !cancelRequested.get()
            btnStart.backgroundTintList = ColorStateList.valueOf(
                MaterialColors.getColor(btnStart, androidx.appcompat.R.attr.colorError)
            )
            btnStart.setTextColor(
                MaterialColors.getColor(btnStart, com.google.android.material.R.attr.colorOnError)
            )
            return
        }
        btnStart.backgroundTintList = ColorStateList.valueOf(
            MaterialColors.getColor(btnStart, androidx.appcompat.R.attr.colorPrimary)
        )
        btnStart.setTextColor(
            MaterialColors.getColor(btnStart, com.google.android.material.R.attr.colorOnPrimary)
        )
        if (preparingStart) {
            btnStart.isEnabled = false
            btnStart.text = uiContext.getString(R.string.stage_preparing_ellipsis)
            return
        }
        btnStart.isEnabled = picked.isNotEmpty()
        val mode = currentMode()
        val concat = willConcat()
        val compressing = isCompressionActive()
        btnStart.text = uiContext.getString(
            when {
                viewModel.completed?.result?.cancelled == true -> R.string.btn_resume_remaining
                concat && mode == ProcessingMode.REPAIR -> R.string.btn_concat_repair
                concat && mode == ProcessingMode.COMPRESS -> R.string.btn_concat_compress
                concat && compressing -> R.string.btn_concat_normalize_compress
                concat -> R.string.btn_concat_normalize
                mode == ProcessingMode.REPAIR -> R.string.btn_start_repair
                mode == ProcessingMode.COMPRESS -> R.string.btn_start_compress
                compressing -> R.string.btn_start_normalize_compress
                else -> R.string.btn_start_process
            }
        )
    }

    private fun simpleSeek(onChange: () -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) = onChange()
        override fun onStartTrackingTouch(sb: SeekBar?) {}
        override fun onStopTrackingTouch(sb: SeekBar?) {}
    }

    private class FileVH(
        row: View,
        val handle: ImageView,
        val cardPreview: View,
        val preview: ImageView,
        val trimBadge: View,
        val name: TextView,
        val meta: TextView,
        val btnRename: ImageButton,
        val cbCat: CheckBox,
        val del: ImageButton,
    ) : RecyclerView.ViewHolder(row)

    /** 已选文件列表：按住 ≡ 拖动排序（拼接顺序即列表顺序），缩略图裁剪，铅笔重命名，勾「拼接」入组，× 删除。 */
    private val fileAdapter: RecyclerView.Adapter<FileVH> = object : RecyclerView.Adapter<FileVH>() {
        override fun getItemCount() = picked.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FileVH {
            val row = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_picked_file, parent, false)
            return FileVH(
                row = row,
                handle = row.findViewById(R.id.ivDragHandle),
                cardPreview = row.findViewById(R.id.cardPreview),
                preview = row.findViewById(R.id.ivPreview),
                trimBadge = row.findViewById(R.id.tvTrimBadge),
                name = row.findViewById(R.id.tvFileName),
                meta = row.findViewById(R.id.tvFileMeta),
                btnRename = row.findViewById(R.id.btnRename),
                cbCat = row.findViewById(R.id.cbConcatItem),
                del = row.findViewById(R.id.btnRemove),
            )
        }

        override fun onBindViewHolder(h: FileVH, position: Int) {
            val pf = picked[position]
            h.name.text = pf.name
            h.meta.text = fileMetaText(pf)
            h.meta.setTextColor(
                MaterialColors.getColor(
                    h.meta,
                    if (pf.failedHint != null) androidx.appcompat.R.attr.colorError
                    else com.google.android.material.R.attr.colorOnSurfaceVariant,
                )
            )
            if (!pf.metaLoaded) requestMetadata(pf)

            val locked = busy || preparingStart
            val renameAction = View.OnClickListener {
                val current = picked.getOrNull(h.bindingAdapterPosition) ?: return@OnClickListener
                if (!locked) showRenameDialog(current)
            }
            h.name.isEnabled = !locked
            h.name.setOnClickListener(renameAction)
            h.btnRename.isEnabled = !locked
            h.btnRename.alpha = if (locked) 0.4f else 1f
            h.btnRename.setOnClickListener(renameAction)

            val iconTint = MaterialColors.getColor(
                h.preview, com.google.android.material.R.attr.colorOnSurfaceVariant
            )
            val thumbnail = pf.thumbnail
            if (pf.isAudio) {
                h.preview.scaleType = ImageView.ScaleType.CENTER_INSIDE
                val pad = dp(12)
                h.preview.setPadding(pad, pad, pad, pad)
                h.preview.setImageResource(R.drawable.ic_audio_file)
                h.preview.imageTintList = ColorStateList.valueOf(iconTint)
                h.trimBadge.visibility = View.GONE
            } else if (thumbnail != null && !thumbnail.isRecycled) {
                h.preview.setPadding(0, 0, 0, 0)
                h.preview.imageTintList = null
                h.preview.scaleType = ImageView.ScaleType.CENTER_CROP
                h.preview.setImageBitmap(thumbnail)
                h.trimBadge.visibility = View.VISIBLE
            } else {
                h.preview.scaleType = ImageView.ScaleType.CENTER_INSIDE
                val pad = dp(10)
                h.preview.setPadding(pad, pad, pad, pad)
                h.preview.setImageResource(android.R.drawable.ic_media_play)
                h.preview.imageTintList = ColorStateList.valueOf(iconTint)
                h.trimBadge.visibility = View.VISIBLE
                requestThumbnail(pf)
            }

            h.cardPreview.isEnabled = !locked && !pf.isAudio
            h.cardPreview.alpha = if (locked) 0.5f else 1f
            h.cardPreview.contentDescription = if (pf.isAudio) uiContext.getString(R.string.desc_audio_item, pf.name) else uiContext.getString(R.string.desc_trim_item, pf.name)
            h.cardPreview.setOnClickListener {
                val current = picked.getOrNull(h.bindingAdapterPosition) ?: return@setOnClickListener
                if (!locked && !current.isAudio) showClipEditor(current)
            }

            h.handle.visibility = if (picked.size > 1) View.VISIBLE else View.GONE
            h.handle.setOnTouchListener { v, ev ->
                if (ev.actionMasked == MotionEvent.ACTION_DOWN && !locked) {
                    touchHelper.startDrag(h)
                    v.performClick()
                }
                false
            }
            // 拼接勾选框：单个视频时无意义，隐藏
            h.cbCat.visibility = if (!pf.isAudio && picked.count { !it.isAudio } > 1) View.VISIBLE else View.GONE
            h.cbCat.isEnabled = !locked
            h.cbCat.setOnCheckedChangeListener(null)
            h.cbCat.isChecked = pf.inConcat
            h.cbCat.setOnCheckedChangeListener { _, checked ->
                val p = picked.getOrNull(h.bindingAdapterPosition) ?: return@setOnCheckedChangeListener
                p.inConcat = checked
                syncMasterConcat()
                updateStartText()
            }
            h.del.isEnabled = !locked
            h.del.alpha = if (locked) 0.4f else 1f
            h.del.setOnClickListener {
                val pos = h.bindingAdapterPosition
                if (locked || pos == RecyclerView.NO_POSITION) return@setOnClickListener
                removeFileWithUndo(pos)
            }
        }
    }

    /** 移除单个文件并提供撤销入口，避免误触丢失裁剪与封面设置。 */
    private fun removeFileWithUndo(position: Int) {
        if (position !in picked.indices) return
        pendingUndoFile?.let { previous ->
            if (picked.indexOf(previous) < 0) previous.thumbnail?.recycle()
        }
        val removed = picked.removeAt(position)
        pendingUndoFile = removed
        refreshFileList()

        val anchor = if (actionBar.visibility == View.VISIBLE) actionBar else bottomNav
        Snackbar.make(
            findViewById<View>(android.R.id.content),
            uiContext.getString(R.string.snackbar_removed, removed.name),
            Snackbar.LENGTH_LONG,
        )
            .setAnchorView(anchor)
            .setAction(uiContext.getString(R.string.action_undo)) {
                if (busy || preparingStart) return@setAction
                if (picked.indexOf(removed) < 0) {
                    val insertAt = position.coerceIn(0, picked.size)
                    picked.add(insertAt, removed)
                    if (pendingUndoFile === removed) pendingUndoFile = null
                    refreshFileList()
                }
            }
            .addCallback(object : Snackbar.Callback() {
                override fun onDismissed(transientBottomBar: Snackbar?, event: Int) {
                    if (event != DISMISS_EVENT_ACTION && picked.indexOf(removed) < 0) {
                        removed.thumbnail?.recycle()
                        if (pendingUndoFile === removed) pendingUndoFile = null
                    }
                }
            })
            .show()
    }

    private data class MediaMeta(
        val sizeBytes: Long,
        val durationMs: Long,
        val displayWidth: Int,
        val displayHeight: Int,
        val fps: Float,
    )

    private fun readMediaMeta(uri: Uri, isAudio: Boolean, existingSize: Long, existingDuration: Long): MediaMeta {
        val size = if (existingSize > 0L) existingSize else contentSize(uri)
        var duration = existingDuration
        var displayW = 0
        var displayH = 0
        var fps = 30f
        try {
            MediaMetadataRetriever().use { r ->
                r.setDataSource(this, uri)
                if (duration <= 0L) {
                    duration = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                }
                if (!isAudio) {
                    val rawW = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                    val rawH = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                    val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                    val quarterTurn = ((rot % 180) + 180) % 180 != 0
                    displayW = if (quarterTurn) rawH else rawW
                    displayH = if (quarterTurn) rawW else rawH
                    fps = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)
                        ?.toFloatOrNull()?.takeIf { it.isFinite() && it > 1f } ?: 30f
                }
            }
        } catch (_: Exception) {
        }
        return MediaMeta(size, duration, displayW, displayH, fps)
    }

    /** 导入后在后台预读时长、分辨率与文件大小，既展示在列表中，也让裁剪、体积估算与开始处理更跟手。 */
    private fun requestMetadata(pf: PickedFile) {
        if (pf.metaLoaded || !inFlightMetadata.add(pf)) return
        lifecycleScope.launch {
            try {
                val meta = withContext(Dispatchers.IO) {
                    readMediaMeta(pf.uri, pf.isAudio, pf.sizeBytes, pf.durationMs)
                }
                if (meta.sizeBytes > 0L) pf.sizeBytes = meta.sizeBytes
                if (meta.durationMs > 0L) pf.durationMs = meta.durationMs
                if (meta.displayWidth > 0) pf.displayWidth = meta.displayWidth
                if (meta.displayHeight > 0) pf.displayHeight = meta.displayHeight
                if (meta.fps > 1f) pf.fps = meta.fps
                pf.metaLoaded = true
                val position = picked.indexOf(pf)
                if (position >= 0) fileAdapter.notifyItemChanged(position)
                updateCompressionEstimate()
            } finally {
                inFlightMetadata.remove(pf)
            }
        }
    }

    /** 未裁剪视频优先读取系统相册缓存封面，缺失或已编辑时再由 FFmpeg 线程池并行抽帧。 */
    private fun requestThumbnail(pf: PickedFile) {
        if (pf.isAudio) return
        if (pf.thumbnail != null && !pf.thumbnail!!.isRecycled) return
        if (pf.thumbnailFailed || !inFlightThumbnails.add(pf)) return
        val revision = pf.editRevision
        val hasEdits = pf.clipRanges != null || pf.coverPositionMs != null
        val previewAtMs = pf.coverPositionMs ?: pf.clipRanges?.firstOrNull()?.startMs ?: 0L
        lifecycleScope.launch {
            try {
                val bitmap = withContext(Dispatchers.IO) {
                    if (hasEdits) {
                        loadFfmpegThumbnail(pf.uri, previewAtMs, pf.coverPositionMs != null)
                            ?: loadThumbnailFrame(pf.uri, previewAtMs)
                    } else {
                        loadSystemThumbnail(pf.uri)
                            ?: loadFfmpegThumbnail(pf.uri, 0L, false)
                            ?: loadThumbnailFrame(pf.uri, -1L)
                    }
                }
                if (revision != pf.editRevision || picked.indexOf(pf) < 0) {
                    bitmap?.recycle()
                    return@launch
                }
                if (bitmap != null) {
                    pf.thumbnail = bitmap
                    pf.thumbnailFailed = false
                    val position = picked.indexOf(pf)
                    if (position >= 0) fileAdapter.notifyItemChanged(position)
                } else {
                    pf.thumbnailFailed = true
                }
            } finally {
                inFlightThumbnails.remove(pf)
            }
        }
    }

    /** 默认只解码关键帧；用户指定封面时准确解码当前帧，避免显示成附近的黑场。 */
    private suspend fun loadFfmpegThumbnail(
        uri: Uri,
        positionMs: Long,
        exactFrame: Boolean,
    ): Bitmap? =
        suspendCancellableCoroutine { continuation ->
            val output = File(cacheDir, "thumb_${System.nanoTime()}.jpg")
            val seconds = String.format(
                java.util.Locale.US,
                "%.3f",
                positionMs.coerceAtLeast(0L) / 1000.0,
            )
            val args = buildList {
                addAll(listOf("-hide_banner", "-loglevel", "error", "-y", "-threads", "1"))
                if (!exactFrame) addAll(listOf("-skip_frame", "nokey"))
                addAll(listOf("-ss", seconds))
                if (exactFrame) add("-accurate_seek")
                addAll(
                    listOf(
                        "-i", FFmpegKitConfig.getSafParameterForRead(this@MainActivity, uri),
                        "-map", "0:v:0",
                        "-frames:v", "1",
                        "-an", "-sn",
                        "-vf", "scale=160:120:force_original_aspect_ratio=increase,crop=160:120",
                        "-c:v", "mjpeg", "-q:v", "5",
                        "-f", "image2", "-update", "1",
                        output.absolutePath,
                    )
                )
            }.toTypedArray()
            FFmpegKit.executeWithArgumentsAsync(args, { session ->
                val bitmap = if (ReturnCode.isSuccess(session.returnCode) && output.exists()) {
                    BitmapFactory.decodeFile(output.absolutePath)
                } else null
                output.delete()
                continuation.resume(bitmap) { bitmap?.recycle() }
            }, thumbnailExecutor)
        }

    /** 让文件提供器直接返回它为系统选择器生成并缓存的小尺寸封面。 */
    private fun loadSystemThumbnail(uri: Uri): Bitmap? = try {
        contentResolver.loadThumbnail(uri, Size(160, 120), null)
    } catch (_: Exception) {
        null
    }

    /** 第三方文件提供器没有封面，或裁剪后需要指定画面时才启动视频解码器。 */
    private fun loadThumbnailFrame(uri: Uri, positionMs: Long): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(this, uri)
            retriever.getScaledFrameAtTime(
                if (positionMs < 0L) -1L else positionMs * 1000L,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                160,
                120,
            )
        } catch (_: Exception) {
            null
        } finally {
            retriever.release()
        }
    }

    private fun fileMetaText(pf: PickedFile): String {
        val parts = ArrayList<String>(4)
        pf.failedHint?.let { parts.add(it) }
        val ranges = pf.clipRanges
        if (ranges != null) {
            val kept = formatShortTime(ranges.sumOf { it.durationMs })
            parts.add(uiContext.getString(R.string.meta_video_trimmed, ranges.size, kept))
            if (pf.coverPositionMs != null) parts.add(uiContext.getString(R.string.meta_cover_tag))
            if (pf.sizeBytes > 0L) parts.add(formatBytes(pf.sizeBytes))
            return parts.joinToString(" · ")
        }
        if (pf.durationMs > 0L) parts.add(formatShortTime(pf.durationMs))
        if (pf.sizeBytes > 0L) parts.add(formatBytes(pf.sizeBytes))
        if (pf.isAudio) {
            parts.add(
                if (parts.isEmpty()) uiContext.getString(R.string.meta_audio)
                else uiContext.getString(R.string.meta_audio_short)
            )
        } else {
            val hasCover = pf.coverPositionMs != null
            parts.add(
                when {
                    hasCover && parts.isNotEmpty() -> uiContext.getString(R.string.meta_cover_tag)
                    hasCover -> uiContext.getString(R.string.meta_video_cover)
                    parts.isNotEmpty() -> uiContext.getString(R.string.meta_video_full_short)
                    else -> uiContext.getString(R.string.meta_video_full)
                }
            )
        }
        return parts.joinToString(" · ")
    }

    private fun showRenameDialog(pf: PickedFile) {
        if (busy || preparingStart || picked.indexOf(pf) < 0) return
        val extension = pf.name.substringAfterLast('.', "")
        val currentBase = pf.name.substringBeforeLast('.', pf.name)
        val padding = dp(20)
        val input = EditText(uiContext).apply {
            setText(currentBase)
            selectAll()
            setSingleLine(true)
            hint = uiContext.getString(R.string.rename_hint)
            filters = arrayOf(android.text.InputFilter.LengthFilter(100))
            setPadding(padding, padding / 2, padding, padding / 2)
        }
        val dialog = MaterialAlertDialogBuilder(uiContext)
            .setTitle(R.string.rename_title)
            .setView(input)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.dialog_save, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val rawBase = input.text.toString()
                val newBase = rawBase.trim()
                val forbiddenIndex = rawBase.indexOfFirst { it < ' ' || it in "\\/:*?\"<>|" }
                fun showNameError(message: String, index: Int = 0) {
                    input.error = message
                    input.requestFocus()
                    val start = index.coerceIn(0, rawBase.length)
                    val end = (start + 1).coerceAtMost(rawBase.length)
                    input.setSelection(start, end)
                }
                when {
                    newBase.isEmpty() -> showNameError(uiContext.getString(R.string.rename_err_empty))
                    forbiddenIndex >= 0 -> {
                        val invalid = rawBase[forbiddenIndex]
                        val label = when (invalid) {
                            '\t' -> uiContext.getString(R.string.rename_err_tab)
                            '\n' -> uiContext.getString(R.string.rename_err_newline)
                            '\r' -> uiContext.getString(R.string.rename_err_cr)
                            else -> invalid.toString()
                        }
                        showNameError(uiContext.getString(R.string.rename_err_forbidden, label), forbiddenIndex)
                    }
                    newBase.endsWith('.') ->
                        showNameError(uiContext.getString(R.string.rename_err_trailing_dot), rawBase.lastIndexOf('.'))
                    else -> {
                        pf.name = if (extension.isEmpty()) newBase else "$newBase.$extension"
                        pf.failedHint = null
                        val position = picked.indexOf(pf)
                        if (position >= 0) fileAdapter.notifyItemChanged(position)
                        dialog.dismiss()
                    }
                }
            }
        }
        dialog.show()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
    }

    private fun openClipEditorWithDuration(pf: PickedFile, duration: Long) {
        if (busy || preparingStart || picked.indexOf(pf) < 0) return
        if (duration < 500L) {
            MaterialAlertDialogBuilder(uiContext)
                .setTitle(R.string.trim_error_title)
                .setMessage(R.string.trim_error_msg)
                .setPositiveButton(R.string.dialog_got_it, null)
                .show()
            return
        }
        val concatVideos = picked.filter { it.inConcat && !it.isAudio }
        val isSecondaryConcatItem = concatVideos.size >= 2 && pf.inConcat && concatVideos.firstOrNull() !== pf
        val initial = pf.clipRanges ?: listOf(ClipRange(0L, duration))
        showClipEditorDialog(
            context = uiContext,
            uri = pf.uri,
            fileName = pf.name,
            durationMs = duration,
            initialRanges = initial,
            initialCoverPositionMs = pf.coverPositionMs,
            isSecondaryConcatItem = isSecondaryConcatItem,
        ) { ranges, coverPositionMs ->
            val normalized = normalizeClipRanges(ranges, duration)
            pf.clipRanges = if (isFullClip(normalized, duration)) null else normalized
            pf.coverPositionMs = coverPositionMs
            pf.failedHint = null
            pf.editRevision++
            pf.thumbnail?.recycle()
            pf.thumbnail = null
            pf.thumbnailFailed = false
            val position = picked.indexOf(pf)
            if (position >= 0) fileAdapter.notifyItemChanged(position)
            updateCompressionEstimate()
        }
    }

    private fun showClipEditor(pf: PickedFile) {
        if (pf.isAudio || busy || preparingStart) return
        if (pf.durationMs > 0L) {
            openClipEditorWithDuration(pf, pf.durationMs)
            return
        }
        if (clipEditorLoading) return
        clipEditorLoading = true
        Toast.makeText(uiContext, R.string.clip_toast_reading_info, Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val duration = try {
                withContext(Dispatchers.IO) { sourceDurationMs(pf) }
            } finally {
                clipEditorLoading = false
            }
            openClipEditorWithDuration(pf, duration)
        }
    }

    /** 每行勾选变化后，把底部总开关同步为「是否全部已选」，且不反过来触发它的监听。 */
    private fun syncMasterConcat() {
        val videos = picked.filterNot { it.isAudio }
        val all = videos.size >= 2 && videos.all { it.inConcat }
        if (cbConcat.isChecked != all) {
            syncingConcat = true
            cbConcat.isChecked = all
            syncingConcat = false
        }
    }

    /** 拖动排序：长按整行或按住 ≡ 即可拖。 */
    private val touchHelper: ItemTouchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
        ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0
    ) {
        override fun onMove(
            rv: RecyclerView, vh: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder,
        ): Boolean {
            if (busy || preparingStart) return false
            val from = vh.bindingAdapterPosition
            val to = target.bindingAdapterPosition
            if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
            val t = picked[from]; picked[from] = picked[to]; picked[to] = t
            fileAdapter.notifyItemMoved(from, to)
            return true
        }

        override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) {}
        override fun isLongPressDragEnabled() = !busy && !preparingStart
    })

    @Suppress("NotifyDataSetChanged")
    private fun refreshFileList() {
        picked.forEach(::requestMetadata)
        picked.filterNot { it.isAudio }.forEach(::requestThumbnail)
        fileAdapter.notifyDataSetChanged()

        val hasFiles = picked.isNotEmpty()
        emptyFilesGroup.visibility = if (hasFiles) View.GONE else View.VISIBLE
        populatedFilesGroup.visibility = if (hasFiles) View.VISIBLE else View.GONE

        val videos = picked.count { !it.isAudio }
        val audios = picked.count { it.isAudio }
        tvSelected.text = when {
            !hasFiles -> uiContext.getString(R.string.selected_none)
            videos > 0 && audios > 0 -> uiContext.getString(R.string.selected_both, videos, audios)
            videos > 0 -> uiContext.getString(R.string.selected_videos, videos)
            else -> uiContext.getString(R.string.selected_audios, audios)
        }
        tvFilesHint.visibility = if (videos > 0) View.VISIBLE else View.GONE
        concatRow.visibility = if (videos > 1) View.VISIBLE else View.GONE

        val locked = busy || preparingStart
        btnPick.isEnabled = !locked
        btnAddMore.isEnabled = !locked
        btnClearFiles.isEnabled = !locked
        val isLoudnorm = currentMode() == ProcessingMode.LOUDNORM
        sbTarget.isEnabled = !locked && isLoudnorm
        sbStrength.isEnabled = !locked && isLoudnorm
        swGentlePitch.isEnabled = !locked && isLoudnorm && isGentlePitchVisibleSetting()
        swCompress.isEnabled = !locked && isLoudnorm
        setCompressionControlsEnabled(!locked && isCompressionActive())
        btnModeLoudnorm.isEnabled = !locked
        btnModeCompress.isEnabled = !locked
        actionBar.visibility = if (busy || hasFiles) View.VISIBLE else View.GONE
        btnStart.isEnabled = when {
            busy -> !cancelRequested.get()
            preparingStart -> false
            else -> hasFiles
        }
        cbConcat.isEnabled = videos > 1 && !locked

        if (audios > 0 && isRepairMode()) {
            modeToggle.check(R.id.btnModeLoudnorm)
        }
        btnModeRepair.isEnabled = !locked && audios == 0

        syncCompressionViews()
        syncMasterConcat()
        updateStartText()
    }

    private fun log(s: String) = runOnUiThread {
        logSection.visibility = View.VISIBLE
        tvLog.append(s + "\n")
        svMain.post { svMain.fullScroll(View.FOCUS_DOWN) }
    }

    private fun setUiBusy(b: Boolean) {
        busy = b
        if (!b) cancelRequested.set(false)
        cardFiles.visibility = if (b) View.GONE else View.VISIBLE
        cardOptions.visibility = if (b) View.GONE else View.VISIBLE
        actionBar.visibility = if (b || picked.isNotEmpty()) View.VISIBLE else View.GONE

        val locked = b || preparingStart
        val isLoudnorm = currentMode() == ProcessingMode.LOUDNORM
        btnPick.isEnabled = !locked
        btnAddMore.isEnabled = !locked
        btnClearFiles.isEnabled = !locked
        btnStart.isEnabled = if (b) !cancelRequested.get() else (!preparingStart && picked.isNotEmpty())
        sbTarget.isEnabled = !locked && isLoudnorm
        sbStrength.isEnabled = !locked && isLoudnorm
        swGentlePitch.isEnabled = !locked && isLoudnorm && isGentlePitchVisibleSetting()
        swCompress.isEnabled = !locked && isLoudnorm
        setCompressionControlsEnabled(!locked && isCompressionActive())
        btnModeLoudnorm.isEnabled = !locked
        btnModeCompress.isEnabled = !locked
        btnModeRepair.isEnabled = !locked && picked.none { it.isAudio }
        cbConcat.isEnabled = !locked && picked.count { !it.isAudio } > 1
        fileAdapter.notifyDataSetChanged()

        if (b) {
            viewModel.completed = null
            viewModel.deletedOriginalUris.clear()
            renderedJobs = emptyList()
            progressSteps.removeAllViews()
            progressCard.visibility = View.VISIBLE
            outputActionsGroup.visibility = View.GONE
            logSection.visibility = View.VISIBLE
            pbFile.progress = 0
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            svMain.post { svMain.smoothScrollTo(0, 0) }
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            tvStage.text = ""
        }
        updateStartText()
    }

    private fun startProcessingWithStorageCheck() {
        if (busy || preparingStart || picked.isEmpty()) return
        val customOutputTreeUri = settings.getString("output_tree_uri", null)
        val hideVideos = settings.getBoolean("hide_videos", false)
        if (customOutputTreeUri != null || !hideVideos) {
            startProcessing()
            return
        }
        if (Environment.isExternalStorageManager()) {
            startProcessing()
            return
        }
        MaterialAlertDialogBuilder(uiContext)
            .setTitle(R.string.perm_hidden_title)
            .setMessage(R.string.perm_hidden_msg)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.perm_hidden_go) { _, _ ->
                val intent = Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:$packageName"),
                )
                try {
                    requestAllFilesAccess.launch(intent)
                } catch (_: Exception) {
                    requestAllFilesAccess.launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                }
            }
            .show()
    }

    private fun showHiddenStoragePermissionMessage() {
        MaterialAlertDialogBuilder(uiContext)
            .setTitle(R.string.perm_hidden_denied_title)
            .setMessage(R.string.perm_hidden_denied_msg)
            .setPositiveButton(R.string.dialog_got_it, null)
            .show()
    }

    private fun startProcessing() {
        if (busy || preparingStart || picked.isEmpty()) return
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            pendingStartAfterNotification = true
            requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        launchProcessingAsync()
    }

    /** 在后台线程完成磁盘估算与未缓存时长的补读，点击「开始处理」瞬间不阻塞主线程。 */
    private fun launchProcessingAsync() {
        if (busy || preparingStart || picked.isEmpty()) return
        preparingStart = true
        updateStartText()
        btnPick.isEnabled = false
        btnAddMore.isEnabled = false
        btnClearFiles.isEnabled = false

        val snapshot = picked.toList()
        val doConcat = willConcat()
        val target = targetLufs()
        val strength = strength()
        val mode = currentMode()
        val repair = mode == ProcessingMode.REPAIR
        val activeCompression = if (isCompressionActive()) compressionConfig else null
        val gentlePitch = swGentlePitch.isChecked && mode == ProcessingMode.LOUDNORM && isGentlePitchVisibleSetting()
        val fastMode = settings.getBoolean("fast_mode", true)
        val hideVideos = settings.getBoolean("hide_videos", false)
        val customOutputTreeUri = settings.getString("output_tree_uri", null)
        val parallelJobs = settings.getInt(
            SettingsPanel.KEY_PARALLEL_JOBS,
            SettingsPanel.DEFAULT_PARALLEL_JOBS,
        ).coerceIn(SettingsPanel.MIN_PARALLEL_JOBS, SettingsPanel.MAX_PARALLEL_JOBS)

        lifecycleScope.launch {
            val prep = try {
                withContext(Dispatchers.IO) {
                    val required = requiredFreeBytes(snapshot, doConcat, activeCompression)
                    val available = StatFs(cacheDir.absolutePath).availableBytes
                    if (required > 0 && available < required) {
                        Triple<ProcessingRequest?, Long, Long>(null, required, available)
                    } else {
                        val request = ProcessingRequest(
                            runId = System.currentTimeMillis(),
                            target = target,
                            strength = strength,
                            repair = repair,
                            mode = mode,
                            compression = activeCompression,
                            gentlePitch = gentlePitch,
                            fastMode = fastMode,
                            hideVideos = hideVideos,
                            customOutputTreeUri = customOutputTreeUri,
                            files = snapshot.map { file ->
                                ProcessingInput(
                                    uriText = file.uri.toString(),
                                    name = file.name,
                                    durationMs = sourceDurationMs(file),
                                    clipRanges = file.clipRanges?.toList(),
                                    coverPositionMs = file.coverPositionMs,
                                    inConcat = file.inConcat,
                                    isAudio = file.isAudio,
                                )
                            },
                            parallelJobs = parallelJobs,
                        )
                        Triple(request, required, available)
                    }
                }
            } catch (e: Exception) {
                preparingStart = false
                log(uiContext.getString(R.string.log_start_failed, e.message ?: uiContext.getString(R.string.unknown_error)))
                refreshFileList()
                return@launch
            }

            preparingStart = false
            val request = prep.first
            if (request == null) {
                refreshFileList()
                MaterialAlertDialogBuilder(uiContext)
                    .setTitle(R.string.storage_low_title)
                    .setMessage(uiContext.getString(R.string.storage_low_msg, formatBytes(prep.second), formatBytes(prep.third)))
                    .setPositiveButton(R.string.dialog_got_it, null)
                    .show()
                return@launch
            }

            snapshot.forEach { it.failedHint = null }
            cancelRequested.set(false)
            setUiBusy(true)
            tvLog.text = ""
            tvStage.text = uiContext.getString(R.string.stage_preparing_ellipsis)
            try {
                ProcessingService.start(this@MainActivity, request)
            } catch (e: Exception) {
                ProcessingService.acknowledgeResult(request.runId)
                log(uiContext.getString(R.string.log_start_failed, e.message ?: uiContext.getString(R.string.unknown_error)))
                setUiBusy(false)
                refreshFileList()
            }
        }
    }

    /** 只查询文件大小和磁盘余量，不读取视频内容；开启压缩时按预估压缩体积放宽空间阈值。 */
    private fun requiredFreeBytes(
        files: List<PickedFile>,
        doConcat: Boolean,
        compression: CompressionConfig?,
    ): Long {
        val sizes = files.associateWith { file ->
            if (file.sizeBytes > 0L) file.sizeBytes
            else contentSize(file.uri).also { if (it > 0L) file.sizeBytes = it }
        }
        val concatBytes = if (doConcat) {
            files.filter { it.inConcat }.sumOf { sizes[it] ?: 0L }
        } else 0L
        val singleBytes = files.filter { !doConcat || !it.inConcat }.sumOf { sizes[it] ?: 0L }
        if (concatBytes + singleBytes == 0L) return 0L

        if (compression != null) {
            val specs = files.map { pf ->
                val dur = sourceDurationMs(pf)
                val effMs = pf.clipRanges?.sumOf { it.durationMs } ?: dur
                CompressionConfig.FileSpec(
                    sizeBytes = sizes[pf] ?: 0L,
                    durationMs = dur,
                    effectiveDurationMs = effMs,
                    displayWidth = pf.displayWidth,
                    displayHeight = pf.displayHeight,
                    fps = pf.fps,
                    isAudio = pf.isAudio,
                )
            }
            val estOut = CompressionConfig.estimateBatchSize(specs, compression)?.estimatedBytes
                ?: ((concatBytes + singleBytes) / 2L)
            // 拼接需要先复制源文件到缓存，单文件直接流式读取源文件。
            val peak = concatBytes + estOut * 2L
            return (peak * 1.25).toLong() + 100L * 1024 * 1024
        }

        // 裁剪过的单视频会先生成一个精确裁剪缓存；兼容拼接在最终封装时会同时保留
        // 输入副本、硬件合成画面和待发布成品，按三份源文件大小保守估算。
        val trimmedSingleBytes = files.filter {
            (!doConcat || !it.inConcat) && it.clipRanges != null
        }.sumOf { sizes[it] ?: 0L }
        val estimatedPeak = singleBytes + trimmedSingleBytes + concatBytes * 3
        return (estimatedPeak * 1.15).toLong() + 100L * 1024 * 1024
    }

    private fun contentSize(uri: Uri): Long = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L
        } ?: 0L
    } catch (_: Exception) {
        0L
    }

    private fun formatBytes(bytes: Long): String {
        val gb = bytes / (1024.0 * 1024 * 1024)
        if (gb >= 1.0) return String.format(java.util.Locale.US, "%.1f GB", gb)
        val mb = bytes / (1024.0 * 1024)
        if (mb >= 10.0) return String.format(java.util.Locale.US, "%.0f MB", mb)
        if (mb >= 1.0) return String.format(java.util.Locale.US, "%.1f MB", mb)
        val kb = (bytes / 1024.0).coerceAtLeast(1.0)
        return String.format(java.util.Locale.US, "%.0f KB", kb)
    }

    private fun displayName(uri: Uri): String? =
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }

    private fun durationMs(uri: Uri): Long = try {
        MediaMetadataRetriever().use { r ->
            r.setDataSource(this, uri)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0
        }
    } catch (e: Exception) {
        0
    }

    private fun sourceDurationMs(pf: PickedFile): Long {
        if (pf.durationMs > 0) return pf.durationMs
        return durationMs(pf.uri).also { if (it > 0) pf.durationMs = it }
    }

    private fun isAudioUri(uri: Uri, name: String): Boolean {
        val mime = contentResolver.getType(uri)
        if (mime?.startsWith("audio/") == true) return true
        if (mime?.startsWith("video/") == true) return false
        return name.substringAfterLast('.', "").lowercase() in setOf(
            "mp3", "m4a", "aac", "wav", "flac", "ogg", "opus", "wma", "amr",
        )
    }

    private fun formatShortTime(ms: Long): String {
        val totalSeconds = ms.coerceAtLeast(0L) / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds / 60L) % 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, seconds)
        else "%02d:%02d".format(minutes, seconds)
    }
}
