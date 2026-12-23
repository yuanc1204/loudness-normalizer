package com.yc.loudnorm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** 持有整批音视频任务，让切换 App、返回桌面或锁屏后仍能可靠处理和通知。 */
class ProcessingService : Service() {

    data class TaskResult(
        val success: Boolean,
        val notificationText: String,
        val cancelled: Boolean = false,
        val outputs: List<ProcessedOutput> = emptyList(),
        val failedUriTexts: List<String> = emptyList(),
    )

    data class ProcessingState(
        val runId: Long = 0L,
        val running: Boolean = false,
        val cancelRequested: Boolean = false,
        val progress: Int = 0,
        val stage: String = "",
        val etaText: String = "",
        val jobs: List<JobProgress> = emptyList(),
        val log: String = "",
        val result: TaskResult? = null,
    )

    companion object {
        private const val CHANNEL_ID = "video_processing"
        private const val COMPLETE_CHANNEL_ID = "video_processing_complete_v1"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_START = "com.yc.loudnorm.START"
        private const val ACTION_CANCEL = "com.yc.loudnorm.CANCEL"
        private const val EXTRA_REQUEST = "processing_request"
        private const val UPDATE_INTERVAL_MS = 1000L

        private val mutableState = MutableStateFlow(ProcessingState())
        val state: StateFlow<ProcessingState> = mutableState.asStateFlow()

        @Volatile
        private var instance: ProcessingService? = null

        @Volatile
        private var cancelBeforeStart = false

        @Volatile
        var isRunning = false
            private set

        /** 只传递可序列化任务数据；服务自行创建处理器，不保存 Activity 或界面回调。 */
        fun start(context: Context, request: ProcessingRequest) {
            check(!mutableState.value.running && !isRunning) { "已有音视频处理任务正在运行" }
            cancelBeforeStart = false
            mutableState.value = ProcessingState(
                runId = request.runId,
                running = true,
                stage = "准备处理…",
            )
            try {
                val intent = Intent(context, ProcessingService::class.java)
                    .setAction(ACTION_START)
                    .putExtra(EXTRA_REQUEST, request.toJson())
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                mutableState.value = ProcessingState(
                    runId = request.runId,
                    result = TaskResult(false, "任务启动失败：${e.message ?: "未知错误"}"),
                )
                throw e
            }
        }

        fun cancel() {
            val running = instance
            if (running != null && isRunning) {
                running.requestCancel()
            } else if (mutableState.value.running) {
                cancelBeforeStart = true
                mutableState.update {
                    it.copy(cancelRequested = true, stage = "正在取消并清理…")
                }
            }
        }

        fun acknowledgeResult(runId: Long) {
            mutableState.update { current ->
                if (!current.running && current.runId == runId) ProcessingState() else current
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var processor: VideoProcessor? = null
    private var currentRunId = 0L
    private var lastNotificationAt = 0L
    private var pendingProgress = 0
    private var pendingText = "准备处理…"
    private var updateScheduled = false
    private var etaStage = ""
    private var etaStageStartedAt = 0L
    private var etaStageStartProgress = 0
    private var etaSampleAt = 0L
    private var etaSampleProgress = 0
    private var etaProgressPerMs = 0.0
    private var etaRemainingMs: Long? = null
    private var etaUpdatedAt = 0L

    private val flushProgress = Runnable {
        updateScheduled = false
        if (!isRunning) return@Runnable
        lastNotificationAt = SystemClock.elapsedRealtime()
        getSystemService(NotificationManager::class.java).notify(
            NOTIFICATION_ID,
            buildProgressNotification(pendingProgress, pendingText),
        )
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        val progressChannel = NotificationChannel(
            CHANNEL_ID, getString(R.string.notif_channel_progress), NotificationManager.IMPORTANCE_LOW
        ).apply { description = getString(R.string.notif_channel_progress_desc) }
        getSystemService(NotificationManager::class.java).createNotificationChannel(progressChannel)

        val completeChannel = NotificationChannel(
            COMPLETE_CHANNEL_ID, getString(R.string.notif_channel_complete), NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = getString(R.string.notif_channel_complete_desc)
            enableVibration(true)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(completeChannel)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            requestCancel()
            return START_NOT_STICKY
        }
        if (intent?.action != ACTION_START || isRunning) return START_NOT_STICKY

        val request = ProcessingRequest.fromJson(intent.getStringExtra(EXTRA_REQUEST))
        currentRunId = request?.runId ?: mutableState.value.runId
        isRunning = true
        pendingProgress = 0
        pendingText = getString(R.string.stage_preparing_ellipsis)
        etaStage = ""
        etaRemainingMs = null
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Loudnorm:Processing")
            .apply {
                setReferenceCounted(false)
                acquire()
            }
        startForeground(NOTIFICATION_ID, buildProgressNotification(0, getString(R.string.stage_preparing_ellipsis)))

        if (request == null || request.files.isEmpty()) {
            complete(TaskResult(false, "任务数据无效"))
            return START_NOT_STICKY
        }

        processor = VideoProcessor(AppLocale.wrap(applicationContext), object : ProcessingCallbacks {
            override fun jobs(jobs: List<JobProgress>) {
                mutableState.update { if (it.runId == currentRunId) it.copy(jobs = jobs) else it }
                if (jobs.size > 1) {
                    stage(getString(R.string.summary_batch, jobs.size, jobs.count { it.finished && it.success }))
                }
            }

            override fun log(text: String) {
                mutableState.update { current ->
                    if (current.runId != currentRunId) current
                    else current.copy(log = if (current.log.isEmpty()) text else "${current.log}\n$text")
                }
            }

            override fun stage(text: String) {
                mutableState.update { current ->
                    if (current.runId == currentRunId) current.copy(stage = text) else current
                }
                enqueueProgress(mutableState.value.progress, text)
            }

            override fun progress(percent: Int) {
                enqueueProgress(percent, mutableState.value.stage.ifBlank { "处理中…" })
            }

            override fun resetEta() {
                mainHandler.post {
                    if (!isRunning) return@post
                    val cleanText = mutableState.value.stage.substringBefore(" (预估剩余")
                    resetEtaSampling(cleanText, SystemClock.elapsedRealtime(), pendingProgress)
                    pendingText = cleanText
                    mutableState.update { current ->
                        if (current.runId == currentRunId) current.copy(stage = cleanText) else current
                    }
                }
            }
        })

        if (cancelBeforeStart || mutableState.value.cancelRequested) processor?.cancel()
        serviceScope.launch {
            val threadId = Process.myTid()
            val originalPriority = Process.getThreadPriority(threadId)
            try {
                // 前台服务的工作线程也保持前台优先级，避免切后台后被普通后台线程调度。
                Process.setThreadPriority(Process.THREAD_PRIORITY_FOREGROUND)
                val result = try {
                    processor!!.process(request).let {
                        TaskResult(it.success, it.notificationText, it.cancelled, it.outputs, it.failedUriTexts)
                    }
                } catch (e: Exception) {
                    TaskResult(false, "处理异常：${e.message ?: "未知错误"}")
                }
                complete(result)
            } finally {
                Process.setThreadPriority(originalPriority)
            }
        }
        return START_NOT_STICKY
    }

    private fun requestCancel() {
        if (!isRunning) return
        mutableState.update { current ->
            if (current.runId == currentRunId) {
                current.copy(cancelRequested = true, stage = "正在取消并清理…")
            } else current
        }
        processor?.cancel()
        enqueueProgress(mutableState.value.progress, "正在取消并清理…")
    }

    /** 合并高频进度，只向系统通知栏每秒提交一次最新值，避免系统丢弃更新。 */
    private fun resetEtaSampling(stage: String, now: Long, progress: Int) {
        etaStage = stage
        etaStageStartedAt = now
        etaStageStartProgress = progress
        etaSampleAt = now
        etaSampleProgress = progress
        etaProgressPerMs = 0.0
        etaRemainingMs = null
        etaUpdatedAt = now
    }

    private fun enqueueProgress(progress: Int, text: String) {
        mainHandler.post {
            if (!isRunning) return@post
            pendingProgress = maxOf(pendingProgress, progress.coerceIn(0, 99))

            val cleanText = if (text.contains(" (预估剩余")) text.substringBefore(" (预估剩余") else text
            val now = SystemClock.elapsedRealtime()
            if (cleanText != etaStage) {
                resetEtaSampling(cleanText, now, pendingProgress)
            }

            val sampleElapsedMs = now - etaSampleAt
            val sampleProgress = pendingProgress - etaSampleProgress
            if (sampleElapsedMs >= 1000L && sampleProgress > 0) {
                val measuredRate = sampleProgress.toDouble() / sampleElapsedMs
                etaProgressPerMs = if (etaProgressPerMs == 0.0) measuredRate
                else etaProgressPerMs * 0.7 + measuredRate * 0.3
                etaSampleAt = now
                etaSampleProgress = pendingProgress
            }

            val stageElapsedMs = now - etaStageStartedAt
            val stageProgress = pendingProgress - etaStageStartProgress
            val canEstimate = pendingProgress in 1..98 && stageElapsedMs >= 5000L &&
                stageProgress >= 3 && etaProgressPerMs > 0.0 && !cleanText.contains("取消")
            if (canEstimate) {
                // 首次按稳定阶段速率保守估算；同一阶段内只倒计，不反向增长。
                val measuredRemainingMs = ((100 - pendingProgress) / etaProgressPerMs * 1.25)
                    .toLong()
                    .coerceAtMost(24L * 60L * 60L * 1000L)
                val countedDownMs = etaRemainingMs?.let {
                    (it - (now - etaUpdatedAt)).coerceAtLeast(0L)
                }
                etaRemainingMs = if (countedDownMs == null) measuredRemainingMs
                else minOf(countedDownMs, measuredRemainingMs)
                etaUpdatedAt = now
            }
            val estimateExpired = etaRemainingMs?.let { it <= 0L && pendingProgress < 99 } == true
            if (estimateExpired) {
                // 并行任务的旧倒计已耗尽但仍未完成，丢弃旧样本后重新估算。
                resetEtaSampling(cleanText, now, pendingProgress)
            }
            val etaStr = etaRemainingMs?.takeIf { canEstimate && !estimateExpired }?.let { remainingMs ->
                val remSec = ((remainingMs + 999L) / 1000L).coerceAtLeast(1L)
                if (remSec >= 60) " (预估剩余 ${remSec / 60}分${remSec % 60}秒)"
                else " (预估剩余 ${remSec}秒)"
            } ?: ""
            val etaOnly = etaRemainingMs?.takeIf { canEstimate && !estimateExpired }?.let { remainingMs ->
                val remSec = ((remainingMs + 999L) / 1000L).coerceAtLeast(1L)
                if (remSec >= 60) getString(R.string.eta_min_sec, remSec / 60, remSec % 60)
                else getString(R.string.eta_sec, remSec)
            } ?: ""
            pendingText = if (etaOnly.isNotEmpty() && !cleanText.contains("取消") && !cleanText.contains("Cancel", ignoreCase = true))
                "$cleanText (${getString(R.string.eta_remaining_prefix, etaOnly)})"
            else cleanText

            mutableState.update { current ->
                if (current.runId == currentRunId) {
                    current.copy(progress = maxOf(current.progress, pendingProgress), stage = pendingText, etaText = etaOnly)
                } else current
            }
            val elapsed = SystemClock.elapsedRealtime() - lastNotificationAt
            if (elapsed >= UPDATE_INTERVAL_MS) {
                mainHandler.removeCallbacks(flushProgress)
                flushProgress.run()
            } else if (!updateScheduled) {
                updateScheduled = true
                mainHandler.postDelayed(flushProgress, UPDATE_INTERVAL_MS - elapsed)
            }
        }
    }

    private fun complete(result: TaskResult) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { complete(result) }
            return
        }
        if (!isRunning) return
        isRunning = false
        processor = null
        cancelBeforeStart = false
        mainHandler.removeCallbacks(flushProgress)
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        mutableState.update { current ->
            if (current.runId == currentRunId) {
                current.copy(running = false, cancelRequested = false, result = result)
            } else current
        }

        if (!result.cancelled) {
            val completionId = (System.currentTimeMillis() and 0x7fffffff).toInt()
            getSystemService(NotificationManager::class.java).notify(
                completionId,
                buildCompletionNotification(result.success, result.notificationText),
            )
        }
        stopSelf()
    }

    private fun buildProgressNotification(progress: Int, text: String) =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setColor(0xFF1DB954.toInt())
            .setContentTitle(getString(R.string.notif_title_progress, progress.coerceIn(0, 99)))
            .setSubText(mutableState.value.jobs.singleOrNull()?.let { job ->
                val index = job.steps.indexOf(job.phase)
                if (index >= 0) getString(R.string.notif_step_subtext, index + 1, job.steps.size) else getString(R.string.stage_preparing)
            })
            .setContentText(text)
            .setProgress(100, progress, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory("progress")
            .addExtras(Bundle().apply {
                // Android 16 原生实时通知字段；低版本系统会忽略，不需要悬浮窗。
                // 使用官方 extras 协议，保留现有 SDK 和 AndroidX 版本兼容性。
                val enabled = getSharedPreferences("user_settings", MODE_PRIVATE)
                    .getBoolean("live_progress", true)
                putBoolean("android.requestPromotedOngoing", enabled)
                if (enabled) putString("android.shortCriticalText", "${progress.coerceIn(0, 100)}%")
            })
            .setContentIntent(contentIntent())
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.notif_action_cancel),
                cancelIntent(),
            )
            .build()

    private fun buildCompletionNotification(success: Boolean, text: String) =
        NotificationCompat.Builder(this, COMPLETE_CHANNEL_ID)
            .setSmallIcon(
                if (success) android.R.drawable.stat_sys_upload_done
                else android.R.drawable.stat_notify_error
            )
            .setContentTitle(getString(if (success) R.string.notif_complete_ok else R.string.notif_complete_fail))
            .setContentText(text.ifBlank { getString(if (success) R.string.notif_complete_ok_text else R.string.notif_complete_fail_text) })
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setDefaults(Notification.DEFAULT_ALL)
            .setAutoCancel(true)
            .setContentIntent(contentIntent())
            .build()

    private fun contentIntent() = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun cancelIntent() = PendingIntent.getService(
        this,
        1,
        Intent(this, ProcessingService::class.java).setAction(ACTION_CANCEL),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    override fun onDestroy() {
        mainHandler.removeCallbacks(flushProgress)
        if (isRunning) processor?.cancel()
        processor = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        serviceScope.cancel()
        if (instance === this) instance = null
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
