package com.yc.loudnorm

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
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
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.NestedScrollView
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
import com.google.android.material.chip.ChipGroup
import com.google.android.material.color.MaterialColors
import com.google.android.material.materialswitch.MaterialSwitch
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
    private lateinit var tabSettings: View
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
    private lateinit var btnModeRepair: MaterialButton
    private lateinit var groupLoudnormOptions: View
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

    private lateinit var actionBar: View
    private lateinit var btnStart: MaterialButton

    private lateinit var progressCard: View
    private lateinit var tvStage: TextView
    private lateinit var tvProgressSummary: TextView
    private lateinit var tvProgressPercent: TextView
    private lateinit var pbFile: ProgressBar
    private lateinit var tvProgressEta: TextView
    private lateinit var progressSteps: LinearLayout
    private lateinit var logSection: View
    private lateinit var tvLog: TextView
    private var renderedJobs: List<JobProgress> = emptyList()

    private val settingsPanel by lazy { SettingsPanel(this) }

    // inConcat：该视频是否被选入拼接组（勾选的视频合并成一个，按列表顺序）
    private class PickedFile(val uri: Uri, var name: String, val isAudio: Boolean) {
        var inConcat = false
        var thumbnail: Bitmap? = null
        var thumbnailRequested = false
        var durationMs = 0L
        var clipRanges: List<ClipRange>? = null
        var coverPositionMs: Long? = null
        var editRevision = 0
    }

    private val picked = mutableListOf<PickedFile>()
    private var busy = false
    private val settings by lazy { getSharedPreferences("user_settings", MODE_PRIVATE) }
    private var clipEditorLoading = false
    private val cancelRequested = AtomicBoolean(false)
    // 绕开部分系统串行生成视频封面的实现；最多并行三个轻量 FFmpeg 抽帧任务。
    private val thumbnailExecutor = Executors.newFixedThreadPool(
        Runtime.getRuntime().availableProcessors().coerceIn(1, 3)
    )

    // 防止总开关与每行勾选框、预设档位与滑块互相触发监听造成的循环
    private var syncingConcat = false
    private var syncingParams = false

    private val pickVideos =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNullOrEmpty()) return@registerForActivityResult
            for (u in uris) {
                if (picked.any { it.uri == u }) continue
                val name = displayName(u) ?: "媒体文件${picked.size + 1}"
                picked.add(PickedFile(u, name, isAudioUri(u, name)))
                try {
                    contentResolver.takePersistableUriPermission(
                        u,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                } catch (_: Exception) {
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
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val requestAllFilesAccess =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()) {
                startProcessing()
            } else {
                showHiddenStoragePermissionMessage()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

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
        btnModeRepair = findViewById(R.id.btnModeRepair)
        groupLoudnormOptions = findViewById(R.id.groupLoudnormOptions)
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

        actionBar = findViewById(R.id.actionBar)
        btnStart = findViewById(R.id.btnStart)

        progressCard = findViewById(R.id.progressCard)
        tvStage = findViewById(R.id.tvStage)
        tvProgressSummary = findViewById(R.id.tvProgressSummary)
        tvProgressPercent = findViewById(R.id.tvProgressPercent)
        pbFile = findViewById(R.id.pbFile)
        tvProgressEta = findViewById(R.id.tvProgressEta)
        progressSteps = findViewById(R.id.progressSteps)
        logSection = findViewById(R.id.logSection)
        tvLog = findViewById(R.id.tvLog)

        settingsPanel.bind(tabSettings) {
            chooseFolder.launch(null)
        }

        bottomNav.setOnItemSelectedListener { item ->
            showTab(item.itemId)
            true
        }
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

        findViewById<TextView>(R.id.toggleLog).setOnClickListener { view ->
            val show = tvLog.visibility != View.VISIBLE
            tvLog.visibility = if (show) View.VISIBLE else View.GONE
            (view as TextView).text = if (show) "处理详情 ▾" else "处理详情 ▸"
        }

        sbTarget.progress = settings.getInt("target_progress", 2).coerceIn(0, sbTarget.max)
        sbStrength.progress = settings.getInt("strength_progress", 35).coerceIn(0, sbStrength.max)
        updateParamTexts()
        syncPresetChipFromSliders()

        rowParamHeader.setOnClickListener {
            val expand = panelFineTune.visibility != View.VISIBLE
            panelFineTune.visibility = if (expand) View.VISIBLE else View.GONE
            tvToggleParams.text = if (expand) "收起" else "微调"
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

        modeToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val repair = checkedId == R.id.btnModeRepair
            if (repair) swGentlePitch.isChecked = false
            groupLoudnormOptions.visibility = if (repair) View.GONE else View.VISIBLE
            groupRepairHint.visibility = if (repair) View.VISIBLE else View.GONE
            swGentlePitch.isEnabled = !repair && !busy
            sbTarget.isEnabled = !repair && !busy
            sbStrength.isEnabled = !repair && !busy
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
            if (busy) return@setOnClickListener
            picked.forEach { it.thumbnail?.recycle() }
            picked.clear()
            refreshFileList()
        }

        setHelp(R.id.helpTarget, "目标响度", "成品的平均听感响度，默认 -18 LUFS。数值越接近 0，声音越响。")
        setHelp(R.id.helpGentlePitch, "柔和降调", "先自动降低偏高的人声音调，再均衡响度。尽量保留低音和语调起伏。音乐或多人同时说话时可能误判。开启后处理时间和临时存储用量会增加。")
        setHelp(R.id.helpStrength, "均衡力度", "控制小声音段向目标响度靠近的程度。85% 能明显改善忽大忽小，同时保留一些自然起伏；100% 更平整。")
        setHelp(R.id.helpConcat, "视频拼接", "仅对视频生效。勾选后，参与拼接的视频会按列表顺序合成一个文件；可拖动调整顺序。音频不会加入视频拼接。")
        setHelp(
            R.id.helpRepair,
            "仅修复播放卡顿",
            "可修复因封装或时间轴异常造成的拖动失败、音画不同步、局部卡顿；如果原始画面数据本身已经损坏，则无法修复。通常几秒完成且画质无损。选择纯音频时不可用。",
        )
        btnStart.setOnClickListener {
            if (busy) {
                ProcessingService.cancel()
                cancelRequested.set(true)
                tvStage.text = "正在取消并清理…"
                updateStartText()
            } else {
                startProcessingWithStorageCheck()
            }
        }

        observeProcessingState()
        handleShareIntent(intent)
        refreshFileList()
    }

    override fun onResume() {
        super.onResume()
        settingsPanel.refresh()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
    }

    override fun onDestroy() {
        thumbnailExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun showTab(itemId: Int) {
        val showSettings = itemId == R.id.nav_settings
        tabProcess.visibility = if (showSettings) View.GONE else View.VISIBLE
        tabSettings.visibility = if (showSettings) View.VISIBLE else View.GONE
        if (showSettings) settingsPanel.refresh()
    }

    private fun hidePreviousResult() {
        progressCard.visibility = View.GONE
        logSection.visibility = View.GONE
        tvLog.text = ""
        tvLog.visibility = View.GONE
        findViewById<TextView>(R.id.toggleLog).text = "处理详情 ▸"
        renderedJobs = emptyList()
    }

    private fun isRepairMode() = modeToggle.checkedButtonId == R.id.btnModeRepair

    private fun updateParamTexts() {
        val lufs = targetLufs().toInt()
        val pct = (strength() * 100).toInt()
        tvTarget.text = "目标响度：$lufs LUFS"
        tvStrength.text = "均衡力度：$pct%"
        tvParamSummary.text = "$lufs LUFS · 力度 $pct%"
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
                cancelRequested.set(state.cancelRequested)
                if (state.running) {
                    if (!busy) setUiBusy(true)
                    pbFile.progress = state.progress
                    renderProgress(state)
                    if (tvLog.text.toString() != state.log) {
                        tvLog.text = state.log
                    }
                    updateStartText()
                    return@collect
                }

                val result = state.result ?: return@collect
                if (tvLog.text.toString() != state.log) tvLog.text = state.log
                if (!result.cancelled) {
                    picked.forEach { it.thumbnail?.recycle() }
                    picked.clear()
                }
                setUiBusy(false)
                renderProgress(state)
                refreshFileList()
                ProcessingService.acknowledgeResult(state.runId)
            }
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun renderProgress(state: ProcessingService.ProcessingState) {
        progressCard.visibility = View.VISIBLE
        logSection.visibility = View.VISIBLE
        val result = state.result
        val percent = if (result?.success == true) 100 else state.progress.coerceAtMost(99)
        pbFile.progress = percent
        tvProgressPercent.text = "$percent%"
        val single = state.jobs.singleOrNull()
        val index = single?.steps?.indexOf(single.phase) ?: -1
        tvStage.text = when {
            result?.cancelled == true -> "已取消处理"
            result?.success == true -> "处理完成"
            result != null -> "处理结束，部分任务未完成"
            state.cancelRequested -> "正在取消并清理…"
            state.jobs.isEmpty() -> "准备处理"
            single != null -> single.phase?.label ?: "准备处理"
            else -> "正在批量处理"
        }
        tvProgressSummary.text = when {
            single != null -> single.title
            state.jobs.isNotEmpty() -> "共 ${state.jobs.size} 项 · 已完成 ${state.jobs.count { it.finished && it.success }} 项"
            else -> "正在读取任务信息…"
        }
        tvProgressEta.text = when {
            result != null -> result.notificationText
            state.cancelRequested -> "请稍等，正在停止任务并清理临时文件"
            else -> buildString {
                if (single != null && index >= 0) {
                    append("第 ${index + 1} / ${single.steps.size} 步")
                    val remaining = single.steps.size - index - 1
                    append(if (remaining > 0) " · 后续还有 $remaining 步" else " · 最后一步")
                }
                val eta = state.stage.substringAfter(" (预估剩余", "").removeSuffix(")")
                if (eta.isNotEmpty()) {
                    if (isNotEmpty()) append("\n")
                    append("预计剩余约$eta")
                }
            }
        }
        if (renderedJobs == state.jobs && result == null && !state.cancelRequested) return
        renderedJobs = state.jobs
        progressSteps.removeAllViews()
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
        if (single != null) {
            single.steps.forEachIndexed { stepIndex, phase ->
                val done = single.success || stepIndex < index
                val active = stepIndex == index && !single.finished
                val status = when {
                    done -> "已完成"
                    single.finished && stepIndex == index -> single.status
                    active && state.cancelRequested -> "取消中"
                    active -> "进行中"
                    else -> "待处理"
                }
                addRow(phase.label, status, done, active, stepIndex + 1)
            }
        } else {
            state.jobs.forEachIndexed { jobIndex, job ->
                val label = if (job.finished) job.title else
                    "${job.title}\n${job.phase?.label ?: "等待处理"}"
                addRow(
                    label,
                    if (job.finished) job.status else if (job.phase == null) "排队中" else "进行中",
                    job.success,
                    job.phase != null && !job.finished,
                    jobIndex + 1,
                )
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
        if (busy) {
            log("正在处理中，请稍后再分享新文件。")
            return
        }
        for (u in uris) {
            if (picked.any { it.uri == u }) continue
            val name = displayName(u) ?: "分享的媒体${picked.size + 1}"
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
            AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("知道了", null)
                .show()
        }
    }

    private fun updateStartText() {
        if (busy) {
            btnStart.text = if (cancelRequested.get()) "正在取消…" else "取消处理"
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
        val repair = isRepairMode()
        btnStart.text = when {
            willConcat() && repair -> "拼接并修复"
            willConcat() -> "拼接并均衡"
            repair -> "开始修复"
            else -> "开始处理"
        }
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

            val renameAction = View.OnClickListener {
                val current = picked.getOrNull(h.bindingAdapterPosition) ?: return@OnClickListener
                if (!busy) showRenameDialog(current)
            }
            h.name.isEnabled = !busy
            h.name.setOnClickListener(renameAction)
            h.btnRename.isEnabled = !busy
            h.btnRename.alpha = if (busy) 0.4f else 1f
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
            } else if (thumbnail != null) {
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

            h.cardPreview.isEnabled = !busy && !pf.isAudio
            h.cardPreview.alpha = if (busy) 0.5f else 1f
            h.cardPreview.contentDescription = if (pf.isAudio) "音频 ${pf.name}" else "裁剪 ${pf.name}"
            h.cardPreview.setOnClickListener {
                val current = picked.getOrNull(h.bindingAdapterPosition) ?: return@setOnClickListener
                if (!busy && !current.isAudio) showClipEditor(current)
            }

            h.handle.visibility = if (picked.size > 1) View.VISIBLE else View.GONE
            h.handle.setOnTouchListener { v, ev ->
                if (ev.actionMasked == MotionEvent.ACTION_DOWN && !busy) {
                    touchHelper.startDrag(h)
                    v.performClick()
                }
                false
            }
            // 拼接勾选框：单个视频时无意义，隐藏
            h.cbCat.visibility = if (!pf.isAudio && picked.count { !it.isAudio } > 1) View.VISIBLE else View.GONE
            h.cbCat.isEnabled = !busy
            h.cbCat.setOnCheckedChangeListener(null)
            h.cbCat.isChecked = pf.inConcat
            h.cbCat.setOnCheckedChangeListener { _, checked ->
                val p = picked.getOrNull(h.bindingAdapterPosition) ?: return@setOnCheckedChangeListener
                p.inConcat = checked
                syncMasterConcat()
                updateStartText()
            }
            h.del.isEnabled = !busy
            h.del.alpha = if (busy) 0.4f else 1f
            h.del.setOnClickListener {
                val pos = h.bindingAdapterPosition
                if (busy || pos == RecyclerView.NO_POSITION) return@setOnClickListener
                picked.removeAt(pos).thumbnail?.recycle()
                refreshFileList()
            }
        }
    }

    /** 用独立 FFmpeg 线程池并行抽取低分辨率关键帧，系统缩略图仅作为失败兜底。 */
    private fun requestThumbnail(pf: PickedFile) {
        if (pf.isAudio) return
        if (pf.thumbnailRequested) return
        pf.thumbnailRequested = true
        val revision = pf.editRevision
        val hasEdits = pf.clipRanges != null || pf.coverPositionMs != null
        val previewAtMs = pf.coverPositionMs ?: pf.clipRanges?.firstOrNull()?.startMs ?: 0L
        lifecycleScope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                loadFfmpegThumbnail(pf.uri, previewAtMs, pf.coverPositionMs != null)
            } ?: withContext(Dispatchers.IO) {
                if (hasEdits) loadThumbnailFrame(pf.uri, previewAtMs)
                else loadSystemThumbnail(pf.uri) ?: loadThumbnailFrame(pf.uri, -1L)
            }
            if (revision != pf.editRevision || picked.indexOf(pf) < 0) {
                bitmap?.recycle()
                return@launch
            }
            if (bitmap != null) {
                pf.thumbnail = bitmap
                val position = picked.indexOf(pf)
                if (position >= 0) fileAdapter.notifyItemChanged(position)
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
        if (pf.isAudio) return "音频 · 输出为 M4A"
        val coverHint = if (pf.coverPositionMs != null) " · 已选封面" else ""
        val ranges = pf.clipRanges ?: return "视频${coverHint.ifEmpty { " · 完整保留" }}"
        val kept = ranges.sumOf { it.durationMs }
        return "已裁剪 ${ranges.size} 段 · ${formatShortTime(kept)}$coverHint"
    }

    private fun showRenameDialog(pf: PickedFile) {
        if (busy || picked.indexOf(pf) < 0) return
        val extension = pf.name.substringAfterLast('.', "")
        val currentBase = pf.name.substringBeforeLast('.', pf.name)
        val padding = dp(20)
        val input = EditText(this).apply {
            setText(currentBase)
            selectAll()
            setSingleLine(true)
            hint = "成品名称"
            filters = arrayOf(android.text.InputFilter.LengthFilter(100))
            setPadding(padding, padding / 2, padding, padding / 2)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("修改成品名称")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存", null)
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
                    newBase.isEmpty() -> showNameError("名称不能为空")
                    forbiddenIndex >= 0 -> {
                        val invalid = rawBase[forbiddenIndex]
                        val label = when (invalid) {
                            '\t' -> "制表符"
                            '\n' -> "换行符"
                            '\r' -> "回车符"
                            else -> invalid.toString()
                        }
                        showNameError("不能包含符号「$label」", forbiddenIndex)
                    }
                    newBase.endsWith('.') ->
                        showNameError("名称不能以符号「.」结尾", rawBase.lastIndexOf('.'))
                    else -> {
                        pf.name = if (extension.isEmpty()) newBase else "$newBase.$extension"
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

    private fun showClipEditor(pf: PickedFile) {
        if (pf.isAudio) return
        if (clipEditorLoading) return
        clipEditorLoading = true
        lifecycleScope.launch {
            val duration = try {
                withContext(Dispatchers.IO) { sourceDurationMs(pf) }
            } finally {
                clipEditorLoading = false
            }
            if (busy || picked.indexOf(pf) < 0) return@launch
            if (duration < 500L) {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("无法裁剪")
                    .setMessage("没有读到有效的视频时长，或视频太短。")
                    .setPositiveButton("知道了", null)
                    .show()
                return@launch
            }
            val initial = pf.clipRanges ?: listOf(ClipRange(0L, duration))
            showClipEditorDialog(
                this@MainActivity,
                pf.uri,
                pf.name,
                duration,
                initial,
                pf.coverPositionMs,
            ) { ranges, coverPositionMs ->
                val normalized = normalizeClipRanges(ranges, duration)
                pf.clipRanges = if (isFullClip(normalized, duration)) null else normalized
                pf.coverPositionMs = coverPositionMs
                pf.editRevision++
                pf.thumbnail?.recycle()
                pf.thumbnail = null
                pf.thumbnailRequested = false
                val position = picked.indexOf(pf)
                if (position >= 0) fileAdapter.notifyItemChanged(position)
            }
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
            if (busy) return false
            val from = vh.bindingAdapterPosition
            val to = target.bindingAdapterPosition
            if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
            val t = picked[from]; picked[from] = picked[to]; picked[to] = t
            fileAdapter.notifyItemMoved(from, to)
            return true
        }

        override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) {}
        override fun isLongPressDragEnabled() = !busy
    })

    @Suppress("NotifyDataSetChanged")
    private fun refreshFileList() {
        picked.filterNot { it.isAudio }.forEach(::requestThumbnail)
        fileAdapter.notifyDataSetChanged()

        val hasFiles = picked.isNotEmpty()
        emptyFilesGroup.visibility = if (hasFiles) View.GONE else View.VISIBLE
        populatedFilesGroup.visibility = if (hasFiles) View.VISIBLE else View.GONE

        val videos = picked.count { !it.isAudio }
        val audios = picked.count { it.isAudio }
        tvSelected.text = when {
            !hasFiles -> "未选择文件"
            videos > 0 && audios > 0 -> "已选 $videos 个视频、$audios 个音频"
            videos > 0 -> "已选 $videos 个视频"
            else -> "已选 $audios 个音频"
        }
        tvFilesHint.visibility = if (videos > 0) View.VISIBLE else View.GONE
        concatRow.visibility = if (videos > 1) View.VISIBLE else View.GONE

        actionBar.visibility = if (busy || hasFiles) View.VISIBLE else View.GONE
        btnStart.isEnabled = if (busy) !cancelRequested.get() else hasFiles
        cbConcat.isEnabled = videos > 1 && !busy

        if (audios > 0 && isRepairMode()) {
            modeToggle.check(R.id.btnModeLoudnorm)
        }
        btnModeRepair.isEnabled = !busy && audios == 0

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

        btnPick.isEnabled = !b
        btnAddMore.isEnabled = !b
        btnClearFiles.isEnabled = !b
        btnStart.isEnabled = if (b) !cancelRequested.get() else picked.isNotEmpty()
        sbTarget.isEnabled = !b && !isRepairMode()
        sbStrength.isEnabled = !b && !isRepairMode()
        swGentlePitch.isEnabled = !b && !isRepairMode()
        btnModeLoudnorm.isEnabled = !b
        btnModeRepair.isEnabled = !b && picked.none { it.isAudio }
        cbConcat.isEnabled = !b && picked.count { !it.isAudio } > 1
        fileAdapter.notifyDataSetChanged()

        if (b) {
            progressCard.visibility = View.VISIBLE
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
        AlertDialog.Builder(this)
            .setTitle("允许写入隐藏文件夹")
            .setMessage("Android 不允许相册接口创建点号开头的文件夹。请开启“所有文件访问权限”，才能把成品直接保存到 Movies/.响度均衡。")
            .setNegativeButton("取消", null)
            .setPositiveButton("去开启") { _, _ ->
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
        AlertDialog.Builder(this)
            .setTitle("没有存储权限")
            .setMessage("未获得权限，无法写入真正的 Movies/.响度均衡 隐藏文件夹。你可以取消勾选“隐藏视频”后保存到普通文件夹。")
            .setPositiveButton("知道了", null)
            .show()
    }

    private fun startProcessing() {
        val required = requiredFreeBytes()
        val available = StatFs(cacheDir.absolutePath).availableBytes
        if (required > 0 && available < required) {
            AlertDialog.Builder(this)
                .setTitle("存储空间不足")
                .setMessage(
                    "本次处理预计至少需要 ${formatBytes(required)} 可用空间，" +
                        "当前约有 ${formatBytes(available)}。请清理空间后再试。"
                )
                .setPositiveButton("知道了", null)
                .show()
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        val target = targetLufs()
        val strength = strength()
        val repair = isRepairMode()
        val fastMode = settings.getBoolean("fast_mode", true)
        val hideVideos = settings.getBoolean("hide_videos", false)
        val customOutputTreeUri = settings.getString("output_tree_uri", null)
        val request = ProcessingRequest(
            runId = System.currentTimeMillis(),
            target = target,
            strength = strength,
            repair = repair,
            gentlePitch = swGentlePitch.isChecked && !repair,
            fastMode = fastMode,
            hideVideos = hideVideos,
            customOutputTreeUri = customOutputTreeUri,
            files = picked.map { file ->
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
        )
        cancelRequested.set(false)
        setUiBusy(true)
        tvLog.text = ""
        tvStage.text = "准备处理…"
        try {
            ProcessingService.start(this, request)
        } catch (e: Exception) {
            ProcessingService.acknowledgeResult(request.runId)
            log("任务启动失败：${e.message ?: "未知错误"}")
            setUiBusy(false)
            refreshFileList()
        }
    }

    /** 只查询文件大小和磁盘余量，不读取视频内容，通常可在瞬间完成。 */
    private fun requiredFreeBytes(): Long {
        val sizes = picked.associateWith { contentSize(it.uri) }
        val concatBytes = if (willConcat()) {
            picked.filter { it.inConcat }.sumOf { sizes[it] ?: 0L }
        } else 0L
        val singleBytes = picked.filter { !willConcat() || !it.inConcat }.sumOf { sizes[it] ?: 0L }
        if (concatBytes + singleBytes == 0L) return 0L

        // 裁剪过的单视频会先生成一个精确裁剪缓存；兼容拼接在最终封装时会同时保留
        // 输入副本、硬件合成画面和待发布成品，按三份源文件大小保守估算。
        val trimmedSingleBytes = picked.filter {
            (!willConcat() || !it.inConcat) && it.clipRanges != null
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
        return if (gb >= 1) String.format("%.1f GB", gb)
        else String.format("%.0f MB", bytes / (1024.0 * 1024))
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
