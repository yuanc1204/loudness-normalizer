package com.yc.loudnorm

import android.content.ContentValues
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaCodec
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.os.Process
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import com.antonkarpenko.ffmpegkit.FFmpegKit
import com.antonkarpenko.ffmpegkit.FFmpegKitConfig
import com.antonkarpenko.ffmpegkit.FFmpegSession
import com.antonkarpenko.ffmpegkit.ReturnCode
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal const val VIDEO_COVER_LEAD_MS = 120L

/** 不依赖 Activity 的单个输入快照，可安全交给前台服务持有。 */
data class ProcessingInput(
    val uriText: String,
    val name: String,
    val durationMs: Long,
    val clipRanges: List<ClipRange>?,
    val coverPositionMs: Long?,
    val inConcat: Boolean,
    val isAudio: Boolean,
) {
    val uri: Uri get() = Uri.parse(uriText)
}

/** 一批后台任务的完整参数。Intent 只携带这份轻量 JSON，不再携带 Activity 闭包。 */
data class ProcessingRequest(
    val runId: Long,
    val target: Double,
    val strength: Double,
    val repair: Boolean,
    val gentlePitch: Boolean,
    val fastMode: Boolean,
    val hideVideos: Boolean,
    val customOutputTreeUri: String?,
    val files: List<ProcessingInput>,
    val parallelJobs: Int = 3,
) {
    fun toJson(): String = JSONObject().apply {
        put("runId", runId)
        put("target", target)
        put("strength", strength)
        put("repair", repair)
        put("gentlePitch", gentlePitch)
        put("fastMode", fastMode)
        put("hideVideos", hideVideos)
        customOutputTreeUri?.let { put("customOutputTreeUri", it) }
        put("parallelJobs", parallelJobs.coerceIn(1, 8))
        put("files", JSONArray().apply {
            for (file in files) {
                put(JSONObject().apply {
                    put("uri", file.uriText)
                    put("name", file.name)
                    put("durationMs", file.durationMs)
                    put("inConcat", file.inConcat)
                    put("isAudio", file.isAudio)
                    file.clipRanges?.let { ranges ->
                        put("clipRanges", JSONArray().apply {
                            ranges.forEach { range ->
                                put(JSONArray().put(range.startMs).put(range.endMs))
                            }
                        })
                    }
                    file.coverPositionMs?.let { put("coverPositionMs", it) }
                })
            }
        })
    }.toString()

    companion object {
        fun fromJson(text: String?): ProcessingRequest? {
            if (text.isNullOrBlank()) return null
            return try {
                val root = JSONObject(text)
                val array = root.getJSONArray("files")
                val files = ArrayList<ProcessingInput>(array.length())
                for (i in 0 until array.length()) {
                    val item = array.getJSONObject(i)
                    val ranges = item.optJSONArray("clipRanges")?.let { encoded ->
                        buildList {
                            for (j in 0 until encoded.length()) {
                                val pair = encoded.getJSONArray(j)
                                add(ClipRange(pair.getLong(0), pair.getLong(1)))
                            }
                        }
                    }
                    files.add(
                        ProcessingInput(
                            uriText = item.getString("uri"),
                            name = item.getString("name"),
                            durationMs = item.optLong("durationMs", 0L),
                            clipRanges = ranges,
                            coverPositionMs = if (item.has("coverPositionMs")) {
                                item.getLong("coverPositionMs")
                            } else null,
                            inConcat = item.optBoolean("inConcat", false),
                            isAudio = item.optBoolean("isAudio", false),
                        )
                    )
                }
                ProcessingRequest(
                    runId = root.getLong("runId"),
                    target = root.getDouble("target"),
                    strength = root.getDouble("strength"),
                    repair = root.getBoolean("repair"),
                    gentlePitch = root.optBoolean("gentlePitch", false),
                    fastMode = root.optBoolean("fastMode", false),
                    hideVideos = root.optBoolean("hideVideos", false),
                    customOutputTreeUri = root.optString("customOutputTreeUri").ifBlank { null },
                    files = files,
                    parallelJobs = root.optInt("parallelJobs", 3).coerceIn(1, 8),
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}

data class ProcessedOutput(
    val name: String,
    val uriText: String,
    val mimeType: String,
    val isAudio: Boolean,
    val inputUris: List<String>,
    val report: ProcessingReport,
)

data class BatchResult(
    val success: Boolean,
    val notificationText: String,
    val cancelled: Boolean = false,
    val outputs: List<ProcessedOutput> = emptyList(),
) {
    fun completedInputs(): Set<String> = outputs.flatMapTo(mutableSetOf()) { it.inputUris }
}

enum class ProcessingPhase(val labelRes: Int) {
    PREPARE(R.string.phase_prepare),
    COMPOSE(R.string.phase_compose),
    JOIN(R.string.phase_join),
    PITCH(R.string.phase_pitch),
    SCAN(R.string.phase_scan),
    RENDER(R.string.phase_render),
    EXPORT(R.string.phase_export),
    SAVE(R.string.phase_save),
}

data class JobProgress(
    val title: String,
    val steps: List<ProcessingPhase>,
    val phase: ProcessingPhase? = null,
    val percent: Int = 0,
    val finished: Boolean = false,
    val cancelled: Boolean = false,
    val output: ProcessedOutput? = null,
) {
    val success get() = output != null

    fun advance(fraction: Double): JobProgress {
        val next = (fraction * 100).toInt().coerceIn(0, 99)
        return if (finished || next <= percent) this else copy(percent = next)
    }

    fun finish(saved: ProcessedOutput?, stopping: Boolean) = copy(
        finished = true, output = saved, cancelled = stopping && saved == null,
        percent = if (saved == null) percent else 100,
    )
}

interface ProcessingCallbacks {
    fun jobs(jobs: List<JobProgress>)
    fun log(text: String)
    fun stage(text: String)
    fun progress(percent: Int)
    fun resetEta()
}

/**
 * 只依赖 application Context 的媒体处理器。前台服务拥有它的生命周期，
 * Activity 退出或重建不会再让正在运行的任务持有旧界面。
 */
class VideoProcessor(context: Context, private val callbacks: ProcessingCallbacks) {
    private val appContext = context.applicationContext
    private val contentResolver = appContext.contentResolver
    private val cacheDir = appContext.cacheDir
    private val cancelRequested = AtomicBoolean(false)
    private val activeSessionIds = ConcurrentHashMap.newKeySet<Long>()
    private val preciseVideoEncodeLock = java.util.concurrent.Semaphore(1)
    private val durationCache = ConcurrentHashMap<String, Long>()
    private val fastVideoComposer = FastVideoComposer(appContext)
    private var outputFolderName = "响度均衡"
    private var customOutputTreeUri: Uri? = null
    private var gentlePitch = false

    private class ProcessingCanceledException : RuntimeException()

    private data class JobUi(
        val record: JobRecord,
        val log: (String) -> Unit,
        val stage: (ProcessingPhase, String) -> Unit,
        val plan: (List<ProcessingPhase>) -> Unit,
        val progress: (Double) -> Unit,
    ) {
        fun withProgress(callback: (Double) -> Unit) = copy(progress = callback)
    }

    private class Job(
        val title: String,
        val weightMs: Long,
        val inputUris: List<String>,
        val run: suspend (JobUi) -> Boolean,
    )

    fun cancel() {
        if (!cancelRequested.compareAndSet(false, true)) return
        callbacks.stage(appContext.getString(R.string.stage_cancelling))
        activeSessionIds.toList().forEach(FFmpegKit::cancel)
        fastVideoComposer.cancel()
    }

    suspend fun process(request: ProcessingRequest): BatchResult = coroutineScope {
        gentlePitch = request.gentlePitch && !request.repair
        outputFolderName = if (request.hideVideos) ".响度均衡" else "响度均衡"
        customOutputTreeUri = request.customOutputTreeUri?.let(Uri::parse)
        val location = when {
            customOutputTreeUri != null -> SaveLocation.CUSTOM
            request.hideVideos -> SaveLocation.HIDDEN
            else -> SaveLocation.DEFAULT
        }
        val t0 = System.currentTimeMillis()
        val doConcat = request.files.count { it.inConcat } >= 2
        val concatFiles = if (doConcat) request.files.filter { it.inConcat } else emptyList()
        val singleFiles = if (doConcat) request.files.filter { !it.inConcat } else request.files

        val jobs = ArrayList<Job>()
        if (doConcat) {
            val weight = concatFiles.sumOf { effectiveDurationMs(it).coerceAtLeast(1L) }
            jobs.add(Job(
                appContext.getString(R.string.proc_concat_job, concatFiles.size),
                weight,
                concatFiles.map { it.uriText },
            ) { ui ->
                concatOne(
                    concatFiles, request.repair, request.target, request.strength,
                    request.fastMode, ui,
                )
            })
        }
        for (file in singleFiles) {
            val weight = effectiveDurationMs(file).coerceAtLeast(1L)
            jobs.add(Job(file.name, weight, listOf(file.uriText)) { ui ->
                if (file.isAudio) processAudioOne(file, request.target, request.strength, request.fastMode, ui)
                else if (request.repair) repairOne(file, request.fastMode, ui)
                else processOne(file, request.target, request.strength, request.fastMode, ui)
            })
        }
        if (jobs.isEmpty()) return@coroutineScope BatchResult(false, appContext.getString(R.string.proc_no_media))

        val totalDuration = jobs.sumOf { it.weightMs }.coerceAtLeast(1L).toDouble()
        val fractions = DoubleArray(jobs.size)
        val progressLock = Any()
        val resultLogLock = Any()
        var resultBlocks = 0
        var highestOverall = 0
        fun updateOverall(index: Int, fraction: Double) {
            val percent = synchronized(progressLock) {
                fractions[index] = maxOf(fractions[index], fraction.coerceIn(0.0, 1.0))
                val calculated = (
                    jobs.indices.sumOf { fractions[it] * jobs[it].weightMs } / totalDuration * 100
                ).toInt()
                highestOverall = maxOf(highestOverall, calculated)
                highestOverall
            }
            callbacks.progress(percent)
        }

        val jobStates = jobs.map { JobProgress(it.title, listOf(ProcessingPhase.PREPARE)) }.toMutableList()
        val jobStateLock = Any()
        fun updateJob(index: Int, transform: (JobProgress) -> JobProgress) {
            synchronized(jobStateLock) {
                val next = transform(jobStates[index])
                if (next == jobStates[index]) return
                jobStates[index] = next
                callbacks.jobs(jobStates.toList())
            }
        }
        callbacks.jobs(jobStates.toList())
        val single = jobs.size == 1
        // 降调要暂存浮点音频，逐个处理以控制缓存与内存峰值。
        val parallelism = if (gentlePitch) 1 else request.parallelJobs.coerceIn(1, 8)
        if (!single) callbacks.stage(
            when {
                gentlePitch -> appContext.getString(R.string.proc_mode_pitch)
                parallelism == 1 -> appContext.getString(R.string.proc_mode_single)
                else -> appContext.getString(R.string.proc_mode_parallel, parallelism)
            }
        )
        val semaphore = Semaphore(parallelism)
        val results = jobs.mapIndexed { index, job ->
            async {
                semaphore.withPermit {
                    val buffer = StringBuilder()
                    val record = JobRecord(job.inputUris, location)
                    val ui = JobUi(
                        record = record,
                        log = if (single) callbacks::log
                        else { text -> synchronized(buffer) { buffer.appendLine(text); Unit } },
                        stage = { phase, text ->
                            updateJob(index) { it.copy(phase = phase) }
                            if (single) callbacks.stage(text)
                        },
                        plan = { steps -> updateJob(index) { it.copy(steps = steps) } },
                        progress = { fraction ->
                            if (!single) updateJob(index) { it.advance(fraction) }
                            updateOverall(index, fraction)
                        },
                    )
                    val file = singleFiles.getOrNull(index - if (doConcat) 1 else 0)
                    val phases = mutableListOf(ProcessingPhase.PREPARE)
                    if (file != null && (file.clipRanges != null || file.coverPositionMs != null)) phases.add(ProcessingPhase.COMPOSE)
                    if (gentlePitch) phases.add(ProcessingPhase.PITCH)
                    if (!request.repair || file?.isAudio == true) phases.add(ProcessingPhase.SCAN)
                    phases.add(ProcessingPhase.EXPORT)
                    ui.plan(phases)
                    ui.stage(ProcessingPhase.PREPARE, appContext.getString(R.string.stage_preparing_ellipsis))
                    if (single) callbacks.log("【${job.title}】")
                    val startedAt = System.currentTimeMillis()
                    try {
                        throwIfCancelled()
                        if (job.run(ui)) ui.log(appContext.getString(R.string.proc_cost_time, elapsed(startedAt)))
                    } catch (_: ProcessingCanceledException) {
                        // 只保留已经发布的成品。
                    } catch (e: Exception) {
                        ui.log(appContext.getString(R.string.proc_failed_prefix, e.message ?: appContext.getString(R.string.unknown_error)))
                    }
                    updateJob(index) { it.finish(record.output, cancelRequested.get()) }
                    if (!cancelRequested.get()) updateOverall(index, 1.0)
                    if (!single && !cancelRequested.get()) {
                        callbacks.resetEta()
                        synchronized(resultLogLock) {
                            if (resultBlocks > 0) callbacks.log("")
                            resultBlocks++
                            callbacks.log("【${job.title}】(${index + 1}/${jobs.size})")
                            callbacks.log(buffer.toString().trimEnd())
                        }
                    }
                    record.output
                }
            }
        }.awaitAll()

        val outputs = results.filterNotNull()
        val ok = outputs.size
        if (cancelRequested.get() && ok < jobs.size) {
            callbacks.log("")
            callbacks.log(appContext.getString(R.string.proc_cancelled_log))
            val summary = appContext.getString(R.string.proc_cancelled_summary, ok, jobs.size - ok)
            callbacks.log(summary)
            BatchResult(false, summary, cancelled = true, outputs = outputs)
        } else {
            callbacks.log("")
            callbacks.log(appContext.getString(R.string.proc_batch_done, ok, jobs.size - ok, elapsed(t0)))
            if (ok > 0) {
                callbacks.log(
                    when {
                        customOutputTreeUri != null -> appContext.getString(R.string.proc_saved_custom)
                        outputFolderName.startsWith('.') -> appContext.getString(R.string.proc_saved_hidden, outputFolderName)
                        request.files.all { it.isAudio } -> appContext.getString(R.string.proc_saved_audio)
                        request.files.none { it.isAudio } -> appContext.getString(R.string.proc_saved_video)
                        else -> appContext.getString(R.string.proc_saved_mixed)
                    }
                )
            }
            BatchResult(
                success = ok == jobs.size,
                notificationText = appContext.getString(R.string.proc_batch_summary, ok, jobs.size - ok),
                outputs = outputs,
            )
        }
    }

    private fun throwIfCancelled() {
        if (cancelRequested.get()) throw ProcessingCanceledException()
    }

    private fun copyWithCancellation(input: java.io.InputStream, output: java.io.OutputStream) {
        val buffer = ByteArray(1024 * 1024)
        while (true) {
            throwIfCancelled()
            val count = input.read(buffer)
            if (count < 0) return
            output.write(buffer, 0, count)
        }
    }

    private fun runFFmpeg(
        args: Array<String>,
        onLogLine: ((String) -> Unit)? = null,
        onTimeMs: ((Double) -> Unit)? = null,
    ): FFmpegSession {
        throwIfCancelled()
        val latch = CountDownLatch(1)
        // FFmpeg 使用自己的执行线程；只提升服务协程的优先级不会影响下一阶段的原生任务。
        val executor = Executors.newSingleThreadExecutor { work ->
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_FOREGROUND)
                work.run()
            }, "Loudnorm:FFmpeg")
        }
        try {
            val session = FFmpegKit.executeWithArgumentsAsync(
                args,
                { latch.countDown() },
                { log -> onLogLine?.invoke(log.message ?: "") },
                { statistics -> onTimeMs?.invoke(statistics.time.toDouble()) },
                executor,
            )
            activeSessionIds.add(session.sessionId)
            if (cancelRequested.get()) FFmpegKit.cancel(session.sessionId)
            try {
                latch.await()
            } finally {
                activeSessionIds.remove(session.sessionId)
            }
            throwIfCancelled()
            return session
        } finally {
            executor.shutdown()
        }
    }

    private fun contentSize(uri: Uri): Long = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else 0L
        } ?: 0L
    } catch (_: Exception) {
        0L
    }

    private fun durationMs(uri: Uri): Long = try {
        MediaMetadataRetriever().use { retriever ->
            retriever.setDataSource(appContext, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L
        }
    } catch (_: Exception) {
        0L
    }

    private fun sourceDurationMs(file: ProcessingInput): Long {
        if (file.durationMs > 0L) return file.durationMs
        return durationCache.getOrPut(file.uriText) { durationMs(file.uri) }
    }

    private fun clipRangesFor(file: ProcessingInput): List<ClipRange> {
        val duration = sourceDurationMs(file)
        return file.clipRanges ?: if (duration > 0L) listOf(ClipRange(0L, duration)) else emptyList()
    }

    private fun effectiveDurationMs(file: ProcessingInput): Long =
        file.clipRanges?.sumOf { it.durationMs } ?: sourceDurationMs(file)

    private fun elapsed(since: Long): String {
        val seconds = (System.currentTimeMillis() - since) / 1000L
        return if (seconds >= 60L) "${seconds / 60L} 分 ${seconds % 60L} 秒" else "$seconds 秒"
    }

    @Synchronized
    private fun reserveHiddenOutputFile(name: String): File {
        val directory = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
            ".响度均衡",
        )
        if (!directory.exists() && !directory.mkdirs()) {
            throw IllegalStateException("无法创建 Movies/.响度均衡，请检查所有文件访问权限")
        }
        val cleanName = name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        val base = cleanName.substringBeforeLast('.', cleanName)
        val extension = cleanName.substringAfterLast('.', "")
        var candidate = File(directory, cleanName)
        var number = 1
        while (!candidate.createNewFile()) {
            val suffix = if (extension.isEmpty()) "" else ".$extension"
            candidate = File(directory, "${base}_$number$suffix")
            number++
        }
        return candidate
    }

    @Synchronized
    private fun renameHiddenOutputFile(source: File, name: String): File {
        val target = reserveHiddenOutputFile(name)
        if (!target.delete() || !source.renameTo(target)) {
            target.delete()
            throw IllegalStateException("无法写入最终文件名")
        }
        return target
    }

    @Synchronized
    private fun createCustomOutput(name: String, mimeType: String): Pair<DocumentFile, Uri> {
        val treeUri = customOutputTreeUri ?: throw IllegalStateException("未设置自定义文件夹")
        val directory = DocumentFile.fromTreeUri(appContext, treeUri)
            ?: throw IllegalStateException("无法访问自定义保存文件夹，请在设置中重新选择")
        if (!directory.canWrite()) throw IllegalStateException("自定义保存文件夹没有写入权限")
        val cleanName = name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        val base = cleanName.substringBeforeLast('.', cleanName)
        val extension = cleanName.substringAfterLast('.', "")
        var candidate = cleanName
        var number = 1
        while (directory.findFile(candidate) != null) {
            val suffix = if (extension.isEmpty()) "" else ".$extension"
            candidate = "${base}_$number$suffix"
            number++
        }
        val document = directory.createFile(mimeType, candidate)
            ?: throw IllegalStateException("无法在自定义文件夹创建成品")
        return document to document.uri
    }

    @Synchronized
    private fun renameCustomOutput(document: DocumentFile, name: String): DocumentFile {
        val treeUri = customOutputTreeUri ?: throw IllegalStateException("未设置自定义文件夹")
        val directory = DocumentFile.fromTreeUri(appContext, treeUri)
            ?: throw IllegalStateException("无法访问自定义保存文件夹")
        val cleanName = name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        val base = cleanName.substringBeforeLast('.', cleanName)
        val extension = cleanName.substringAfterLast('.', "")
        var candidate = cleanName
        var number = 1
        while (directory.findFile(candidate) != null) {
            val suffix = if (extension.isEmpty()) "" else ".$extension"
            candidate = "${base}_$number$suffix"
            number++
        }
        val renamedUri = try {
            DocumentsContract.renameDocument(contentResolver, document.uri, candidate)
        } catch (_: Exception) {
            null
        }
        if (renamedUri != null) {
            return DocumentFile.fromSingleUri(appContext, renamedUri)
                ?: throw IllegalStateException("无法确认最终文件")
        }
        if (document.renameTo(candidate)) return document
        throw IllegalStateException("无法写入最终文件名")
    }

    private fun hiddenFileUri(file: File): Uri = FileProvider.getUriForFile(
        appContext, "${appContext.packageName}.fileprovider", file,
    )

    private fun encodeToCustomFolder(
        outName: String,
        mimeType: String,
        ui: JobUi,
        finalName: (() -> String?)?,
        encode: (String) -> FFmpegSession,
    ): Boolean {
        var document = createCustomOutput(outName, mimeType).first
        try {
            val output = FFmpegKitConfig.getSafParameterForWrite(appContext, document.uri)
            val session = encode(output)
            if (!ReturnCode.isSuccess(session.returnCode)) {
                ui.log("  失败：ffmpeg 处理出错：")
                ui.log("  " + session.getAllLogsAsString(2000).lines().takeLast(5).joinToString("\n  "))
                document.delete()
                return false
            }
            val resolvedName = finalName?.invoke()?.let {
                document = renameCustomOutput(document, it)
                it
            } ?: document.name ?: outName
            ui.record.publish(resolvedName, document.uri.toString(), mimeType)
            return true
        } catch (e: Exception) {
            document.delete()
            throw e
        }
    }

    private fun encodeToHiddenFolder(
        outName: String,
        mimeType: String,
        ui: JobUi,
        finalName: (() -> String?)?,
        encode: (String) -> FFmpegSession,
    ): Boolean {
        var output = reserveHiddenOutputFile(outName)
        try {
            val session = encode(output.absolutePath)
            if (!ReturnCode.isSuccess(session.returnCode)) {
                ui.log("  失败：ffmpeg 处理出错：")
                ui.log("  " + session.getAllLogsAsString(2000).lines().takeLast(5).joinToString("\n  "))
                output.delete()
                return false
            }
            val resolvedName = finalName?.invoke()?.let { name ->
                output = renameHiddenOutputFile(output, name)
                name
            } ?: output.name
            ui.record.publish(resolvedName, hiddenFileUri(output).toString(), mimeType)
            return true
        } catch (e: Exception) {
            output.delete()
            throw e
        }
    }

    private fun encodeToGallery(
        outName: String,
        ui: JobUi,
        finalName: (() -> String?)? = null,
        isAudio: Boolean = false,
        encode: (String) -> FFmpegSession,
    ): Boolean {
        val mimeType = if (isAudio) "audio/mp4" else "video/mp4"
        if (customOutputTreeUri != null) {
            return encodeToCustomFolder(outName, mimeType, ui, finalName, encode)
        }
        if (outputFolderName.startsWith('.')) {
            return encodeToHiddenFolder(outName, mimeType, ui, finalName, encode)
        }
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, outName)
            put(MediaStore.Video.Media.MIME_TYPE, mimeType)
            put(
                MediaStore.Video.Media.RELATIVE_PATH,
                if (isAudio) "Music/$outputFolderName" else "Movies/$outputFolderName",
            )
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val outUri = contentResolver.insert(
            if (isAudio) MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            values,
        )
        if (outUri == null) {
            ui.log("  失败：无法写入相册")
            return false
        }
        try {
            var session = encode(FFmpegKitConfig.getSafParameterForWrite(appContext, outUri))
            if (!ReturnCode.isSuccess(session.returnCode) &&
                session.getAllLogsAsString(2000).contains("non seekable")
            ) {
                val temp = File(cacheDir, "out_${System.nanoTime()}.mp4")
                try {
                    session = encode(temp.absolutePath)
                    if (ReturnCode.isSuccess(session.returnCode) && temp.exists()) {
                        contentResolver.openOutputStream(outUri)!!.use { output ->
                            temp.inputStream().use { copyWithCancellation(it, output) }
                        }
                    }
                } finally {
                    temp.delete()
                }
            }
            if (!ReturnCode.isSuccess(session.returnCode)) {
                ui.log("  失败：ffmpeg 处理出错：")
                ui.log("  " + session.getAllLogsAsString(2000).lines().takeLast(5).joinToString("\n  "))
                contentResolver.delete(outUri, null, null)
                return false
            }
            values.clear()
            val resolvedName = finalName?.invoke()?.also {
                values.put(MediaStore.Video.Media.DISPLAY_NAME, it)
            } ?: outName
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            check(contentResolver.update(outUri, values, null, null) > 0) { "无法发布成品" }
            ui.record.publish(resolvedName, outUri.toString(), mimeType)
            return true
        } catch (e: Exception) {
            contentResolver.delete(outUri, null, null)
            throw e
        }
    }

    /** 已经生成好的 MP4 直接复制进相册，不再启动一次 ffmpeg 重封装。 */
    private fun publishPreparedVideo(
        input: File,
        outName: String,
        ui: JobUi,
        finalName: (() -> String?)? = null,
        onFraction: ((Double) -> Unit)? = null,
    ): Boolean {
        if (customOutputTreeUri != null) {
            var document = createCustomOutput(outName, "video/mp4").first
            try {
                val total = input.length().coerceAtLeast(1L).toDouble()
                var copied = 0L
                contentResolver.openOutputStream(document.uri)!!.buffered().use { target ->
                    input.inputStream().buffered().use { source ->
                        val buffer = ByteArray(1024 * 1024)
                        while (true) {
                            throwIfCancelled()
                            val count = source.read(buffer)
                            if (count < 0) break
                            target.write(buffer, 0, count)
                            copied += count
                            onFraction?.invoke((copied / total).coerceIn(0.0, 1.0))
                        }
                    }
                }
                val resolvedName = finalName?.invoke()?.let {
                    document = renameCustomOutput(document, it)
                    it
                } ?: document.name ?: outName
                onFraction?.invoke(1.0)
                ui.record.publish(resolvedName, document.uri.toString(), "video/mp4")
                return true
            } catch (e: Exception) {
                document.delete()
                throw e
            }
        }
        if (outputFolderName.startsWith('.')) {
            var output = reserveHiddenOutputFile(outName)
            try {
                val total = input.length().coerceAtLeast(1L).toDouble()
                var copied = 0L
                output.outputStream().buffered().use { target ->
                    input.inputStream().buffered().use { source ->
                        val buffer = ByteArray(1024 * 1024)
                        while (true) {
                            throwIfCancelled()
                            val count = source.read(buffer)
                            if (count < 0) break
                            target.write(buffer, 0, count)
                            copied += count
                            onFraction?.invoke((copied / total).coerceIn(0.0, 1.0))
                        }
                    }
                }
                val resolvedName = finalName?.invoke()?.let { name ->
                    output = renameHiddenOutputFile(output, name)
                    name
                } ?: output.name
                onFraction?.invoke(1.0)
                ui.record.publish(resolvedName, hiddenFileUri(output).toString(), "video/mp4")
                return true
            } catch (e: Exception) {
                output.delete()
                throw e
            }
        }
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, outName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/$outputFolderName")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val outUri = contentResolver.insert(
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values
        )
        if (outUri == null) {
            ui.log("  失败：无法写入相册")
            return false
        }
        try {
            val total = input.length().coerceAtLeast(1L).toDouble()
            var copied = 0L
            contentResolver.openOutputStream(outUri)!!.buffered().use { output ->
                input.inputStream().buffered().use { source ->
                    val buffer = ByteArray(1024 * 1024)
                    while (true) {
                        throwIfCancelled()
                        val count = source.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        copied += count
                        onFraction?.invoke((copied / total).coerceIn(0.0, 1.0))
                    }
                }
            }
            values.clear()
            val resolvedName = finalName?.invoke()?.also {
                values.put(MediaStore.Video.Media.DISPLAY_NAME, it)
            } ?: outName
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            check(contentResolver.update(outUri, values, null, null) > 0) { "无法发布成品" }
            onFraction?.invoke(1.0)
            ui.record.publish(resolvedName, outUri.toString(), "video/mp4")
            return true
        } catch (e: Exception) {
            contentResolver.delete(outUri, null, null)
            throw e
        }
    }

    private data class CanvasSpec(val width: Int, val height: Int)

    private fun buildPreciseClipFilter(
        rangesByInput: List<List<ClipRange>>,
        audioByInput: List<Boolean>,
        pixelFormat: String,
        canvas: CanvasSpec?,
        normalizeAudio: Boolean,
        coverPositionMs: Long?,
    ): String {
        require(rangesByInput.size == audioByInput.size)
        val filters = ArrayList<String>()
        val concatInputs = StringBuilder()
        val outputHasAudio = audioByInput.any { it }
        var segment = 0
        if (coverPositionMs != null) {
            val start = String.format(
                java.util.Locale.US,
                "%.3f",
                coverPositionMs.coerceAtLeast(0L) / 1000.0,
            )
            val end = String.format(
                java.util.Locale.US,
                "%.3f",
                (coverPositionMs.coerceAtLeast(0L) + VIDEO_COVER_LEAD_MS) / 1000.0,
            )
            val coverFilter = buildString {
                append("[0:v:0]trim=start=$start:end=$end,setpts=PTS-STARTPTS")
                if (canvas != null) {
                    append(",scale=${canvas.width}:${canvas.height}:")
                    append("force_original_aspect_ratio=decrease:force_divisible_by=2")
                    append(",pad=${canvas.width}:${canvas.height}:")
                    append("(ow-iw)/2:(oh-ih)/2:color=black,setsar=1")
                }
                append(",format=$pixelFormat[v$segment]")
            }
            filters.add(coverFilter)
            concatInputs.append("[v$segment]")
            if (outputHasAudio) {
                val duration = String.format(
                    java.util.Locale.US,
                    "%.3f",
                    VIDEO_COVER_LEAD_MS / 1000.0,
                )
                filters.add(
                    "anullsrc=r=48000:cl=stereo,atrim=duration=$duration," +
                        "asetpts=PTS-STARTPTS[a$segment]"
                )
                concatInputs.append("[a$segment]")
            }
            segment++
        }
        for ((inputIndex, ranges) in rangesByInput.withIndex()) {
            for (range in ranges) {
                val start = String.format(java.util.Locale.US, "%.3f", range.startMs / 1000.0)
                val end = String.format(java.util.Locale.US, "%.3f", range.endMs / 1000.0)
                val videoFilter = buildString {
                    append("[$inputIndex:v:0]setpts=PTS-STARTPTS,trim=start=$start:end=$end,")
                    append("setpts=PTS-STARTPTS")
                    if (canvas != null) {
                        append(",scale=${canvas.width}:${canvas.height}:")
                        append("force_original_aspect_ratio=decrease:force_divisible_by=2")
                        append(",pad=${canvas.width}:${canvas.height}:")
                        append("(ow-iw)/2:(oh-ih)/2:color=black,setsar=1")
                    }
                    append(",format=$pixelFormat[v$segment]")
                }
                filters.add(videoFilter)
                concatInputs.append("[v$segment]")
                if (outputHasAudio) {
                    val audioFilter = if (audioByInput[inputIndex]) {
                        buildString {
                            append("[$inputIndex:a:0]asetpts=PTS-STARTPTS,")
                            append("atrim=start=$start:end=$end,asetpts=PTS-STARTPTS,")
                            if (normalizeAudio) {
                                append("aresample=48000:async=1:first_pts=0,")
                                append(
                                    "aformat=sample_fmts=fltp:sample_rates=48000:" +
                                        "channel_layouts=stereo"
                                )
                            } else {
                                append("aresample=async=1:first_pts=0")
                            }
                            append("[a$segment]")
                        }
                    } else {
                        val duration = String.format(
                            java.util.Locale.US, "%.3f", range.durationMs / 1000.0
                        )
                        "anullsrc=r=48000:cl=stereo,atrim=duration=$duration," +
                            "asetpts=PTS-STARTPTS[a$segment]"
                    }
                    filters.add(audioFilter)
                    concatInputs.append("[a$segment]")
                }
                segment++
            }
        }
        require(segment > 0) { "没有可保留的裁剪片段" }
        if (segment == 1) {
            filters.add("[v0]format=$pixelFormat[vout]")
            if (outputHasAudio) filters.add("[a0]anull[aout]")
        } else {
            if (outputHasAudio) {
                filters.add("${concatInputs}concat=n=$segment:v=1:a=1[vcat][aout]")
            } else {
                filters.add("${concatInputs}concat=n=$segment:v=1:a=0[vcat]")
            }
            filters.add("[vcat]format=$pixelFormat[vout]")
        }
        return filters.joinToString(";")
    }

    /** 只拼接时间线音频；画面可同时交给 Media3 在硬件管线中处理。 */
    private fun buildConcatAudioFilter(
        rangesByInput: List<List<ClipRange>>,
        audioByInput: List<Boolean>,
        inputOffset: Int,
        outputLabel: String,
        prependSilenceMs: Long = 0L,
    ): String {
        require(rangesByInput.size == audioByInput.size)
        require(audioByInput.any { it }) { "输入视频没有音轨" }
        val filters = ArrayList<String>()
        val concatInputs = StringBuilder()
        var segment = 0
        if (prependSilenceMs > 0L) {
            val duration = String.format(
                java.util.Locale.US,
                "%.3f",
                prependSilenceMs / 1000.0,
            )
            filters.add(
                "anullsrc=r=48000:cl=stereo,atrim=duration=$duration," +
                    "asetpts=PTS-STARTPTS[a$segment]"
            )
            concatInputs.append("[a$segment]")
            segment++
        }
        for ((inputIndex, ranges) in rangesByInput.withIndex()) {
            for (range in ranges) {
                val start = String.format(java.util.Locale.US, "%.3f", range.startMs / 1000.0)
                val end = String.format(java.util.Locale.US, "%.3f", range.endMs / 1000.0)
                if (audioByInput[inputIndex]) {
                    filters.add(
                        "[${inputIndex + inputOffset}:a:0]atrim=start=$start:end=$end," +
                            "asetpts=PTS-STARTPTS,aresample=48000:async=1:first_pts=0," +
                            "aformat=sample_fmts=fltp:sample_rates=48000:" +
                            "channel_layouts=stereo[a$segment]"
                    )
                } else {
                    val duration = String.format(
                        java.util.Locale.US, "%.3f", range.durationMs / 1000.0
                    )
                    filters.add(
                        "anullsrc=r=48000:cl=stereo,atrim=duration=$duration," +
                            "asetpts=PTS-STARTPTS[a$segment]"
                    )
                }
                concatInputs.append("[a$segment]")
                segment++
            }
        }
        require(segment > 0) { "没有可保留的音频片段" }
        if (segment == 1) filters.add("[a0]anull[$outputLabel]")
        else filters.add("${concatInputs}concat=n=$segment:v=0:a=1[$outputLabel]")
        return filters.joinToString(";")
    }

    private fun scanConcatAudio(
        record: JobRecord,
        inputProviders: List<() -> String>,
        rangesByInput: List<List<ClipRange>>,
        audioByInput: List<Boolean>,
        durationMs: Double,
        onProgress: (Double) -> Unit,
        logFn: (String) -> Unit,
        prependSilenceMs: Long = 0L,
    ): List<Engine.Pt>? {
        val metadataFile = File(cacheDir, "scan_join_${System.nanoTime()}.txt")
        val metadataPath = metadataFile.absolutePath.replace("\\", "/").replace(":", "\\:")
        return try {
            val args = ArrayList<String>()
            args.addAll(listOf("-hide_banner", "-nostats"))
            for (provider in inputProviders) args.addAll(listOf("-i", provider()))
            val filter = buildConcatAudioFilter(
                rangesByInput,
                audioByInput,
                inputOffset = 0,
                outputLabel = "ajoin",
                prependSilenceMs = prependSilenceMs,
            ) + ";[ajoin]ebur128=peak=true:metadata=1," +
                "ametadata=mode=print:file='$metadataPath'[ascan]"
            args.addAll(
                listOf(
                    "-filter_complex", filter,
                    "-map", "[ascan]",
                    "-f", "null", "-",
                )
            )
            val scan = runFFmpeg(
                args.toTypedArray(),
                onTimeMs = { ms -> onProgress((ms / durationMs).coerceIn(0.0, 1.0)) },
            )
            if (!ReturnCode.isSuccess(scan.returnCode)) {
                logFn("  失败：无法扫描拼接后的音频")
                logFn("  " + scan.getAllLogsAsString(2000).lines().takeLast(5).joinToString("\n  "))
                null
            } else if (!metadataFile.exists()) {
                emptyList()
            } else {
                record.readScan(metadataFile)
            }
        } finally {
            metadataFile.delete()
        }
    }

    private fun renderTimelineVideo(
        inputs: List<File>,
        rangesByInput: List<List<ClipRange>>,
        canvas: CanvasSpec,
        videoBitrate: Int,
        output: File,
        fastMode: Boolean,
        logFn: (String) -> Unit,
        onProgress: (Double) -> Unit,
        coverPositionMs: Long?,
    ): Boolean {
        preciseVideoEncodeLock.acquire()
        val media3Result = try {
            fastVideoComposer.render(
                inputs = inputs,
                rangesByInput = rangesByInput,
                width = canvas.width,
                height = canvas.height,
                videoBitrate = videoBitrate,
                coverPositionMs = coverPositionMs,
                output = output,
                isCancelled = cancelRequested::get,
                onProgress = onProgress,
            )
        } finally {
            preciseVideoEncodeLock.release()
        }
        throwIfCancelled()
        if (media3Result.success) return true
        logFn("  系统合成封装失败：${media3Result.error ?: "未知原因"}")
        logFn("  正在切换到兼容画面合成；分辨率和横竖屏会继续自动适配…")
        val compatible = runPreciseClip(
            inputProviders = inputs.map { input -> ({ input.absolutePath }) },
            rangesByInput = rangesByInput,
            // 此阶段只生成画面；音频仍在后续步骤统一均衡和封装。
            audioByInput = List(inputs.size) { false },
            videoBitrate = videoBitrate,
            output = output,
            fastMode = fastMode,
            logFn = logFn,
            onTimeMs = { ms -> onProgress((ms / rangesByInput.sumOf { ranges ->
                ranges.sumOf { it.durationMs }
            }.coerceAtLeast(1L)).coerceIn(0.0, 1.0)) },
            canvas = canvas,
            normalizeAudio = false,
            coverPositionMs = coverPositionMs,
        )
        throwIfCancelled()
        if (ReturnCode.isSuccess(compatible.returnCode) && output.exists() && output.length() > 0L) {
            logFn("  已使用兼容画面合成继续导出。")
            return true
        }
        logFn("  失败：兼容画面合成也不可用：")
        logFn("  " + compatible.getAllLogsAsString(2000).lines().takeLast(6).joinToString("\n  "))
        return false
    }

    private fun runFinalTimelineMux(
        video: File,
        inputProviders: List<() -> String>,
        rangesByInput: List<List<ClipRange>>,
        audioByInput: List<Boolean>,
        audioPostFilter: String?,
        output: File,
        fastMode: Boolean,
        onTimeMs: ((Double) -> Unit)?,
        prependSilenceMs: Long = 0L,
        preparedAudio: File? = null,
    ): FFmpegSession {
        val hasAudio = audioByInput.any { it }
        val args = ArrayList<String>()
        args.addAll(listOf("-hide_banner", "-y", "-i", video.absolutePath))
        if (preparedAudio != null) {
            args.addAll(pcmInput(preparedAudio))
            args.addAll(listOf(
                "-map", "0:v:0", "-map", "1:a:0", "-c:v", "copy",
                "-af", requireNotNull(audioPostFilter), "-ar", "44100",
            ))
            args.addAll(aacArgs(fastMode))
        } else if (hasAudio) {
            for (provider in inputProviders) args.addAll(listOf("-i", provider()))
            val audioFilter = buildConcatAudioFilter(
                rangesByInput,
                audioByInput,
                inputOffset = 1,
                outputLabel = "ajoin",
                prependSilenceMs = prependSilenceMs,
            ) + ";[ajoin]${audioPostFilter ?: "anull"}[aout]"
            args.addAll(
                listOf(
                    "-filter_complex", audioFilter,
                    "-map", "0:v:0",
                    "-map", "[aout]",
                    "-c:v", "copy",
                )
            )
            args.addAll(aacArgs(fastMode))
        } else {
            args.addAll(listOf("-map", "0:v:0", "-c:v", "copy", "-an"))
        }
        args.addAll(
            listOf(
                "-map_metadata", "-1",
                "-map_chapters", "-1",
                "-avoid_negative_ts", "make_zero",
                "-max_muxing_queue_size", "2048",
                "-movflags", "+faststart",
                "-f", "mp4",
                output.absolutePath,
            )
        )
        output.delete()
        return runFFmpeg(args.toTypedArray(), onTimeMs = onTimeMs)
    }

    private fun aacArgs(fastMode: Boolean, bitrate: Int = 192_000): List<String> {
        val safeBitrate = bitrate.coerceIn(32_000, 192_000)
        val args = mutableListOf("-c:a", "aac", "-b:a", safeBitrate.toString())
        if (fastMode) args.addAll(listOf("-aac_coder", "fast"))
        return args
    }

    /** 纯音频输出不盲目升到 192 kbps，优先沿用源音轨码率，避免课堂录音体积膨胀。 */
    private fun sourceAudioBitrate(file: ProcessingInput): Int {
        try {
            contentResolver.openFileDescriptor(file.uri, "r")?.use { descriptor ->
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(descriptor.fileDescriptor)
                    for (index in 0 until extractor.trackCount) {
                        val format = extractor.getTrackFormat(index)
                        val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                        if (!mime.startsWith("audio/")) continue
                        if (format.containsKey(MediaFormat.KEY_BIT_RATE)) {
                            val bitrate = format.getInteger(MediaFormat.KEY_BIT_RATE)
                            if (bitrate > 0) return bitrate.coerceIn(32_000, 192_000)
                        }
                    }
                } finally {
                    extractor.release()
                }
            }
        } catch (_: Exception) {
        }
        val duration = sourceDurationMs(file)
        val size = contentSize(file.uri)
        if (duration > 0L && size > 0L) {
            return (size * 8_000L / duration).toInt().coerceIn(32_000, 192_000)
        }
        return 64_000
    }

    private fun preciseClipArgs(
        inputProviders: List<() -> String>,
        rangesByInput: List<List<ClipRange>>,
        audioByInput: List<Boolean>,
        videoBitrate: Int,
        output: File,
        hardware: Boolean,
        fastMode: Boolean,
        canvas: CanvasSpec?,
        normalizeAudio: Boolean,
        coverPositionMs: Long?,
    ): Array<String> {
        val outputHasAudio = audioByInput.any { it }
        val pixelFormat = if (hardware) "nv12" else "yuv420p"
        val args = ArrayList<String>()
        args.addAll(listOf("-hide_banner", "-y"))
        for (provider in inputProviders) args.addAll(listOf("-i", provider()))
        args.addAll(
            listOf(
                "-filter_complex", buildPreciseClipFilter(
                    rangesByInput, audioByInput, pixelFormat, canvas, normalizeAudio,
                    coverPositionMs,
                ),
                "-map", "[vout]",
            )
        )
        if (outputHasAudio) args.addAll(listOf("-map", "[aout]"))
        if (hardware) {
            args.addAll(
                listOf(
                    "-c:v", "h264_mediacodec",
                    "-pix_fmt", "nv12",
                    "-b:v", videoBitrate.coerceIn(2_000_000, 30_000_000).toString(),
                    "-bitrate_mode", "vbr",
                    "-bf", "0",
                    "-g", "60",
                )
            )
        } else {
            args.addAll(
                listOf(
                    "-c:v", "mpeg4",
                    "-pix_fmt", "yuv420p",
                    "-b:v", videoBitrate.coerceIn(500_000, 30_000_000).toString(),
                    "-g", "60",
                )
            )
        }
        if (outputHasAudio) args.addAll(aacArgs(fastMode)) else args.add("-an")
        args.addAll(
            listOf(
                "-map_metadata", "-1",
                "-map_chapters", "-1",
                "-avoid_negative_ts", "make_zero",
                "-max_muxing_queue_size", "2048",
                "-movflags", "+faststart",
                "-f", "mp4",
                output.absolutePath,
            )
        )
        return args.toTypedArray()
    }

    private fun runPreciseClip(
        inputProviders: List<() -> String>,
        rangesByInput: List<List<ClipRange>>,
        audioByInput: List<Boolean>,
        videoBitrate: Int,
        output: File,
        fastMode: Boolean,
        logFn: (String) -> Unit,
        onTimeMs: ((Double) -> Unit)?,
        canvas: CanvasSpec? = null,
        normalizeAudio: Boolean = false,
        coverPositionMs: Long? = null,
    ): FFmpegSession {
        require(inputProviders.size == rangesByInput.size && inputProviders.size == audioByInput.size)
        preciseVideoEncodeLock.acquire()
        try {
            output.delete()
            val hardware = runFFmpeg(
                preciseClipArgs(
                    inputProviders, rangesByInput, audioByInput, videoBitrate, output,
                    hardware = true, fastMode = fastMode, canvas = canvas,
                    normalizeAudio = normalizeAudio, coverPositionMs = coverPositionMs,
                ),
                onTimeMs = onTimeMs,
            )
            if (ReturnCode.isSuccess(hardware.returnCode)) return hardware

            output.delete()
            logFn("  当前设备的硬件视频编码不可用，自动改用兼容模式…")
            return runFFmpeg(
                preciseClipArgs(
                    inputProviders, rangesByInput, audioByInput, videoBitrate, output,
                    hardware = false, fastMode = fastMode, canvas = canvas,
                    normalizeAudio = normalizeAudio, coverPositionMs = coverPositionMs,
                ),
                onTimeMs = onTimeMs,
            )
        } finally {
            preciseVideoEncodeLock.release()
        }
    }

    private fun createTrimmedInput(
        file: ProcessingInput,
        fastMode: Boolean,
        ui: JobUi,
        onFraction: (Double) -> Unit,
    ): File? {
        val ranges = file.clipRanges ?: return file.coverPositionMs?.let {
            createFastCoverInput(file, ui, onFraction)
        }
        ui.record.markRendered()
        val info = probeVideo(file.uri)
        if (info == null) {
            ui.log("  失败：无法识别视频编码参数，不能裁剪")
            return null
        }
        val keptDurationMs = ranges.sumOf { it.durationMs }.coerceAtLeast(1L)
        val coverLeadMs = if (file.coverPositionMs != null) VIDEO_COVER_LEAD_MS else 0L
        val totalDurationMs = keptDurationMs + coverLeadMs
        val canvas = canvasFor(info)
        val video = File(cacheDir, "trim_video_${System.nanoTime()}.mp4")
        val output = File(cacheDir, "trim_${System.nanoTime()}.mp4")
        var completed = false
        try {
            ui.stage(ProcessingPhase.COMPOSE, "快速裁剪：系统硬件合成画面…")
            preciseVideoEncodeLock.acquire()
            val rendered = try {
                fastVideoComposer.renderUris(
                    inputs = listOf(file.uri),
                    rangesByInput = listOf(ranges),
                    width = canvas.width,
                    height = canvas.height,
                    videoBitrate = info.bitrate,
                    coverPositionMs = file.coverPositionMs,
                    output = video,
                    isCancelled = cancelRequested::get,
                    onProgress = { fraction -> onFraction(0.9 * fraction) },
                )
            } finally {
                preciseVideoEncodeLock.release()
            }
            throwIfCancelled()
            if (!rendered.success) {
                ui.log("  失败：系统硬件裁剪不可用：${rendered.error ?: "未知原因"}")
                ui.log("  已停止，不会改用耗时的 CPU 重编码。")
                return null
            }

            ui.stage(ProcessingPhase.COMPOSE, "快速裁剪：写入音频并封装…")
            val mux = runFinalTimelineMux(
                video = video,
                inputProviders = listOf {
                    FFmpegKitConfig.getSafParameterForRead(appContext, file.uri)
                },
                rangesByInput = listOf(ranges),
                audioByInput = listOf(info.audioMime != null),
                audioPostFilter = null,
                output = output,
                fastMode = fastMode,
                onTimeMs = { ms ->
                    onFraction(0.9 + 0.1 * (ms / totalDurationMs).coerceIn(0.0, 1.0))
                },
                prependSilenceMs = coverLeadMs,
            )
            if (!ReturnCode.isSuccess(mux.returnCode) || !output.exists()) {
                ui.log("  失败：裁剪后的音视频封装出错：")
                ui.log("  " + mux.getAllLogsAsString(2000).lines().takeLast(6).joinToString("\n  "))
                return null
            }
            onFraction(1.0)
            completed = true
            return output
        } finally {
            video.delete()
            if (!completed) output.delete()
        }
    }

    /**
     * 把源视频中离选择位置最近的关键帧复制到轨道开头，其余音视频样本原样搬运。
     * 不解码、不重编码画面；首个视频样本与原音频之间留出极短间隔作为相册封面。
     */
    private fun createFastCoverInput(
        source: () -> MediaExtractor,
        coverPositionMs: Long,
        durationMs: Long,
        ui: JobUi,
        onFraction: (Double) -> Unit,
    ): File? {
        val output = File(cacheDir, "cover_${System.nanoTime()}.mp4")
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var completed = false
        try {
            val formatExtractor = source()
            val selectedTracks = ArrayList<Int>()
            var videoTrack = -1
            val formats = LinkedHashMap<Int, MediaFormat>()
            try {
                for (index in 0 until formatExtractor.trackCount) {
                    val format = formatExtractor.getTrackFormat(index)
                    val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("video/") && videoTrack < 0) {
                        videoTrack = index
                        selectedTracks.add(index)
                        formats[index] = format
                    } else if (mime.startsWith("audio/") &&
                        formats.values.none {
                            it.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                        }
                    ) {
                        selectedTracks.add(index)
                        formats[index] = format
                    }
                }
            } finally {
                formatExtractor.release()
            }
            if (videoTrack < 0 || selectedTracks.isEmpty()) {
                ui.log("  失败：没有找到可复制的视频轨道。")
                return null
            }
            val bufferSize = formats.values.maxOfOrNull { format ->
                if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                    format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
                } else 1024 * 1024
            }?.times(2)?.coerceIn(1024 * 1024, 32 * 1024 * 1024) ?: 4 * 1024 * 1024
            val sampleBuffer = ByteBuffer.allocateDirect(bufferSize)

            val coverExtractor = source()
            val coverInfo = MediaCodec.BufferInfo()
            try {
                coverExtractor.selectTrack(videoTrack)
                coverExtractor.seekTo(
                    coverPositionMs.coerceAtLeast(0L) * 1000L,
                    MediaExtractor.SEEK_TO_CLOSEST_SYNC,
                )
                val coverSize = coverExtractor.readSampleData(sampleBuffer, 0)
                if (coverSize <= 0 || coverExtractor.sampleTrackIndex != videoTrack) {
                    ui.log("  失败：所选位置附近没有可用的关键帧。")
                    return null
                }
                coverInfo.set(0, coverSize, 0L, coverExtractor.sampleFlags)
            } finally {
                coverExtractor.release()
            }

            val activeMuxer = MediaMuxer(
                output.absolutePath,
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
            )
            muxer = activeMuxer
            val muxTracks = LinkedHashMap<Int, Int>()
            for ((sourceTrack, format) in formats) {
                muxTracks[sourceTrack] = activeMuxer.addTrack(format)
            }
            formats[videoTrack]?.let { videoFormat ->
                if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                    activeMuxer.setOrientationHint(videoFormat.getInteger(MediaFormat.KEY_ROTATION))
                }
            }
            activeMuxer.start()
            muxerStarted = true
            sampleBuffer.position(0)
            sampleBuffer.limit(coverInfo.size)
            activeMuxer.writeSampleData(muxTracks.getValue(videoTrack), sampleBuffer, coverInfo)

            val copyExtractor = source()
            val copyInfo = MediaCodec.BufferInfo()
            try {
                selectedTracks.forEach(copyExtractor::selectTrack)
                while (true) {
                    throwIfCancelled()
                    val track = copyExtractor.sampleTrackIndex
                    if (track < 0) break
                    sampleBuffer.clear()
                    val size = copyExtractor.readSampleData(sampleBuffer, 0)
                    if (size < 0) break
                    copyInfo.set(
                        0,
                        size,
                        copyExtractor.sampleTime.coerceAtLeast(0L) +
                            VIDEO_COVER_LEAD_MS * 1000L,
                        copyExtractor.sampleFlags,
                    )
                    sampleBuffer.position(0)
                    sampleBuffer.limit(size)
                    muxTracks[track]?.let { muxTrack ->
                        activeMuxer.writeSampleData(muxTrack, sampleBuffer, copyInfo)
                    }
                    if (durationMs > 0L) {
                        onFraction(
                            (copyExtractor.sampleTime / 1000.0 / durationMs).coerceIn(0.0, 1.0)
                        )
                    }
                    copyExtractor.advance()
                }
            } finally {
                copyExtractor.release()
            }
            activeMuxer.stop()
            muxerStarted = false
            activeMuxer.release()
            muxer = null
            onFraction(1.0)
            completed = output.exists() && output.length() > 0L
            return output.takeIf { completed }
        } catch (e: Exception) {
            ui.log("  失败：此视频无法快速写入封面，不会改用慢速重编码：${e.message ?: "未知错误"}")
            return null
        } finally {
            if (muxerStarted) {
                try {
                    muxer?.stop()
                } catch (_: Exception) {
                }
            }
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
            if (!completed) output.delete()
        }
    }

    private fun createFastCoverInput(
        file: ProcessingInput,
        ui: JobUi,
        onFraction: (Double) -> Unit,
    ): File? {
        val coverPositionMs = file.coverPositionMs ?: return null
        return createFastCoverInput(
            source = {
                MediaExtractor().apply {
                    setDataSource(appContext, file.uri, null)
                }
            },
            coverPositionMs = coverPositionMs,
            durationMs = sourceDurationMs(file),
            ui = ui,
            onFraction = onFraction,
        )
    }

    private fun createFastCoverInput(
        sourceFile: File,
        coverPositionMs: Long,
        durationMs: Long,
        ui: JobUi,
        onFraction: (Double) -> Unit,
    ): File? = createFastCoverInput(
        source = { MediaExtractor().apply { setDataSource(sourceFile.absolutePath) } },
        coverPositionMs = coverPositionMs,
        durationMs = durationMs,
        ui = ui,
        onFraction = onFraction,
    )

    private fun savePreparedVideo(
        input: File,
        outName: String,
        durationMs: Long,
        ui: JobUi,
    ): Boolean {
        val duration = durationMs.coerceAtLeast(1L).toDouble()
        ui.stage(ProcessingPhase.EXPORT, "保存裁剪成品…")
        return encodeToGallery(outName, ui) { output ->
            runFFmpeg(
                arrayOf(
                    "-hide_banner", "-y",
                    "-i", input.absolutePath,
                    "-map", "0:v?", "-map", "0:a?",
                    "-c", "copy",
                    "-f", "mp4",
                    output,
                ),
                onTimeMs = { ms -> ui.progress(ms / duration) },
            )
        }
    }

    private fun repairOne(file: ProcessingInput, fastMode: Boolean, ui: JobUi): Boolean {
        val duration = effectiveDurationMs(file).coerceAtLeast(1L)
        val base = file.name.substringBeforeLast('.')
        if (file.clipRanges == null && file.coverPositionMs == null) {
            ui.stage(ProcessingPhase.EXPORT, "修复封装（无损，不重编码）…")
            return encodeToGallery("${base}_修复.mp4", ui) { output ->
                runFFmpeg(
                    arrayOf(
                        "-hide_banner", "-y",
                        "-i", FFmpegKitConfig.getSafParameterForRead(appContext, file.uri),
                        "-map", "0:v?", "-map", "0:a?",
                        "-c", "copy",
                        "-f", "mp4",
                        output,
                    ),
                    onTimeMs = { ms -> ui.progress(ms / duration) },
                )
            }
        }

        if (file.clipRanges == null && file.coverPositionMs != null) {
            ui.stage(ProcessingPhase.COMPOSE, "快速写入封面并修复封装（不重编码）…")
            val covered = createFastCoverInput(file, ui) { fraction ->
                ui.progress(0.8 * fraction)
            } ?: return false
            return try {
                val saveUi = ui.withProgress { fraction ->
                    ui.progress(0.8 + 0.2 * fraction)
                }
                savePreparedVideo(
                    covered,
                    "${base}_修复.mp4",
                    duration + VIDEO_COVER_LEAD_MS,
                    saveUi,
                )
            } finally {
                covered.delete()
            }
        }

        val trimmed = createTrimmedInput(file, fastMode, ui) { fraction -> ui.progress(0.8 * fraction) }
            ?: return false
        return try {
            val saveUi = ui.withProgress { fraction -> ui.progress(0.8 + 0.2 * fraction) }
            savePreparedVideo(trimmed, "${base}_修复.mp4", duration, saveUi)
        } finally {
            trimmed.delete()
        }
    }

    private fun runConcat(
        listPath: String,
        output: String,
        onTimeMs: ((Double) -> Unit)?,
    ): FFmpegSession = runFFmpeg(
        arrayOf(
            "-hide_banner", "-y",
            "-f", "concat", "-safe", "0",
            "-i", listPath,
            "-map", "0:v?", "-map", "0:a?",
            "-c", "copy",
            "-avoid_negative_ts", "make_zero",
            "-f", "mp4",
            output,
        ),
        onTimeMs = onTimeMs,
    )

    private class VidInfo(
        val mime: String,
        val width: Int,
        val height: Int,
        val rotation: Int,
        val codecData: ByteArray?,
        val bitrate: Int,
        val audioMime: String?,
        val audioRate: Int,
        val audioChannels: Int,
    ) {
        fun desc(): String {
            val video = "${mime.removePrefix("video/")} ${width}x$height" +
                if (rotation != 0) " 旋转${rotation}°" else ""
            val audio = audioMime?.let {
                "，音频 ${it.removePrefix("audio/")} ${audioRate}Hz ${audioChannels}声道"
            } ?: "，无音轨"
            return video + audio
        }
    }

    private fun probeVideo(uri: Uri): VidInfo? = try {
        contentResolver.openFileDescriptor(uri, "r")!!.use { descriptor ->
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(descriptor.fileDescriptor)
                var mime = ""
                var width = 0
                var height = 0
                var rotation = 0
                var bitrate = 8_000_000
                var codecData: ByteArray? = null
                var audioMime: String? = null
                var audioRate = 0
                var audioChannels = 0
                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    val trackMime = format.getString(MediaFormat.KEY_MIME) ?: continue
                    if (trackMime.startsWith("video/") && mime.isEmpty()) {
                        mime = trackMime
                        width = format.getInteger(MediaFormat.KEY_WIDTH)
                        height = format.getInteger(MediaFormat.KEY_HEIGHT)
                        rotation = try {
                            format.getInteger(MediaFormat.KEY_ROTATION)
                        } catch (_: Exception) {
                            0
                        }
                        bitrate = try {
                            format.getInteger(MediaFormat.KEY_BIT_RATE)
                        } catch (_: Exception) {
                            bitrate
                        }
                        codecData = try {
                            format.getByteBuffer("csd-0")?.let { buffer ->
                                ByteArray(buffer.remaining()).also { buffer.get(it) }
                            }
                        } catch (_: Exception) {
                            null
                        }
                    } else if (trackMime.startsWith("audio/") && audioMime == null) {
                        audioMime = trackMime
                        audioRate = try {
                            format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        } catch (_: Exception) {
                            0
                        }
                        audioChannels = try {
                            format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        } catch (_: Exception) {
                            0
                        }
                    }
                }
                if (mime.isEmpty()) null
                else VidInfo(
                    mime, width, height, rotation, codecData, bitrate,
                    audioMime, audioRate, audioChannels,
                )
            } finally {
                extractor.release()
            }
        }
    } catch (_: Exception) {
        null
    }

    private fun sameParams(first: VidInfo, second: VidInfo): Boolean =
        first.mime == second.mime &&
            first.width == second.width &&
            first.height == second.height &&
            first.rotation == second.rotation &&
            ((first.codecData == null && second.codecData == null) ||
                (first.codecData != null && second.codecData != null &&
                    first.codecData.contentEquals(second.codecData))) &&
            first.audioMime == second.audioMime &&
            first.audioRate == second.audioRate &&
            first.audioChannels == second.audioChannels

    /** 以第一个视频的显示方向作为项目画布，并确保编码器拿到偶数尺寸。 */
    private fun canvasFor(info: VidInfo): CanvasSpec {
        val quarterTurn = ((info.rotation % 180) + 180) % 180 != 0
        val displayWidth = if (quarterTurn) info.height else info.width
        val displayHeight = if (quarterTurn) info.width else info.height
        fun even(value: Int) = (value.coerceAtLeast(2) / 2) * 2
        return CanvasSpec(even(displayWidth), even(displayHeight))
    }

    /**
     * 按各保留片段的原视频码率加权；素材缩小到画布时按像素比例同步降码率，
     * 避免硬件编码器使用过高的默认值导致文件无意义膨胀。
     */
    private fun timelineVideoBitrate(
        infos: List<VidInfo>,
        rangesByInput: List<List<ClipRange>>,
        canvas: CanvasSpec,
    ): Int {
        val canvasPixels = canvas.width.toDouble() * canvas.height
        var weightedBitrate = 0.0
        var totalDuration = 0L
        for ((index, ranges) in rangesByInput.withIndex()) {
            val info = infos[index]
            val sourcePixels = (info.width.toDouble() * info.height).coerceAtLeast(1.0)
            val scaleRatio = (canvasPixels / sourcePixels).coerceAtMost(1.0)
            val adjustedBitrate = info.bitrate * scaleRatio
            val duration = ranges.sumOf { it.durationMs }
            weightedBitrate += adjustedBitrate * duration
            totalDuration += duration
        }
        if (totalDuration <= 0L) return 8_000_000
        return (weightedBitrate / totalDuration)
            .toInt()
            .coerceIn(500_000, 30_000_000)
    }

    /**
     * 编辑器式导出：音频分析与硬件画面合成并行，画面只编码一次，随后仅编码音频并封装。
     */
    private suspend fun processRenderedTimeline(
        tempCopies: List<File>,
        files: List<ProcessingInput>,
        infos: List<VidInfo>,
        canvas: CanvasSpec,
        outBase: String,
        repair: Boolean,
        target: Double,
        strength: Double,
        fastMode: Boolean,
        totalDuration: Double,
        copyWeight: Double,
        ui: JobUi,
    ): Boolean = coroutineScope {
        val rangesByInput = files.map(::clipRangesFor)
        val audioByInput = infos.map { it.audioMime != null }
        val coverPositionMs = files.firstOrNull()?.coverPositionMs
        val coverLeadMs = if (coverPositionMs != null) VIDEO_COVER_LEAD_MS else 0L
        val videoBitrate = timelineVideoBitrate(infos, rangesByInput, canvas)
        val hasAudio = audioByInput.any { it }
        if (!repair && !hasAudio) {
            ui.log("  失败：这些视频都没有音轨，无法进行响度均衡")
            return@coroutineScope false
        }

        val video = File(cacheDir, "timeline_video_${System.nanoTime()}.mp4")
        val finalOutput = File(cacheDir, "timeline_final_${System.nanoTime()}.mp4")
        val inputProviders = tempCopies.map { file -> ({ file.absolutePath }) }
        val prepWeight = if (repair) 0.75 else 0.70
        val renderShare = when {
            repair -> 1.0
            gentlePitch -> 0.55
            else -> 0.85
        }
        val progressLock = Any()
        var renderFraction = 0.0
        var scanFraction = if (repair) 1.0 else 0.0
        fun updatePreparation() {
            val fraction = synchronized(progressLock) {
                renderShare * renderFraction + (1.0 - renderShare) * scanFraction
            }
            ui.progress(copyWeight + prepWeight * fraction)
        }

        val pcm = if (gentlePitch) File.createTempFile("pitch_", ".pcm", cacheDir) else null
        try {
            ui.stage(ProcessingPhase.RENDER, when {
                repair -> "快速导出：硬件合成画面…"
                gentlePitch -> "合成画面、柔和降调并扫描响度…"
                else -> "快速导出：并行分析音频与合成画面…"
            })
            ui.log(
                String.format(
                    java.util.Locale.US,
                    "  输出：%dx%d，约 %.1f Mbps（等比适配，不拉伸）",
                    canvas.width,
                    canvas.height,
                    videoBitrate / 1_000_000.0,
                )
            )
            val renderTask = async {
                renderTimelineVideo(
                    inputs = tempCopies,
                    rangesByInput = rangesByInput,
                    canvas = canvas,
                    videoBitrate = videoBitrate,
                    output = video,
                    fastMode = fastMode,
                    logFn = ui.log,
                    coverPositionMs = coverPositionMs,
                    onProgress = { fraction ->
                        synchronized(progressLock) {
                            renderFraction = maxOf(renderFraction, fraction)
                        }
                        updatePreparation()
                    },
                )
            }
            val scanTask = if (!repair) async {
                fun updateScan(fraction: Double) {
                    synchronized(progressLock) {
                        scanFraction = maxOf(scanFraction, fraction)
                    }
                    updatePreparation()
                }
                if (pcm != null) {
                    // 按最终的裁剪顺序补齐无声片段和封面，避免扫描与封装的时间轴不同。
                    val source = inputProviders.flatMap { listOf("-i", it()) } + listOf(
                        "-filter_complex", buildConcatAudioFilter(
                            rangesByInput, audioByInput, 0, "ajoin", coverLeadMs,
                        ),
                        "-map", "[ajoin]",
                    )
                    val pitchSummary = preparePitch(pcm, source, totalDuration) { updateScan(.85 * it) }
                    ui.record.setPitch(pitchSummary)
                    ui.log(formatPitchSummary(pitchSummary, appContext.getString(R.string.proc_pitch_prefix_concat)))
                    return@async scanAudio(ui.record, pcmInput(pcm), totalDuration) { updateScan(.85 + .15 * it) }
                }
                scanConcatAudio(
                    record = ui.record,
                    inputProviders = inputProviders,
                    rangesByInput = rangesByInput,
                    audioByInput = audioByInput,
                    durationMs = totalDuration,
                    onProgress = ::updateScan,
                    logFn = ui.log,
                    prependSilenceMs = coverLeadMs,
                )
            } else null

            val rendered = renderTask.await()
            val points = scanTask?.await()
            if (!rendered) return@coroutineScope false

            synchronized(progressLock) {
                renderFraction = 1.0
                scanFraction = 1.0
            }
            updatePreparation()
            val finalBase = copyWeight + prepWeight
            val finalWeight = 1.0 - finalBase

            if (repair && !hasAudio) {
                ui.stage(ProcessingPhase.SAVE, appContext.getString(R.string.proc_saving))
                return@coroutineScope publishPreparedVideo(
                    video, "$outBase.mp4", ui,
                    onFraction = { fraction -> ui.progress(finalBase + finalWeight * fraction) },
                )
            }

            var audioFilter: String? = null
            var commandFile: File? = null
            var finalMetadata: File? = null
            var finalLoudness: Double? = null
            if (!repair) {
                if (points.isNullOrEmpty()) {
                    ui.log("  失败：未取得响度数据")
                    return@coroutineScope false
                }
                val segments = Engine.makeSegments(points, target, strength)
                val knots = Engine.makeKnots(segments)
                commandFile = File(cacheDir, "gain_join_${System.nanoTime()}.cmd")
                val volume = Engine.writeGainCmds(knots, commandFile)
                ui.record.setSegments(segments)
                ui.log(appContext.getString(R.string.proc_normalized_info, segments.size, ui.record.report.adjusted))
                val measured = Engine.computeMeasured(points, knots)
                finalMetadata = File(cacheDir, "final_join_${System.nanoTime()}.txt")
                val finalPath = finalMetadata.absolutePath
                    .replace("\\", "/").replace(":", "\\:")
                audioFilter = Engine.buildFilter(target, volume, measured) +
                    ",ebur128=metadata=1,ametadata=mode=print:file='$finalPath'"
            }

            try {
                ui.stage(ProcessingPhase.EXPORT,
                    if (repair) "一次封装音频并保存…"
                    else "一次导出：均衡音频并封装…"
                )
                val generatedAt = System.currentTimeMillis()
                val session = runFinalTimelineMux(
                    video = video,
                    inputProviders = inputProviders,
                    rangesByInput = rangesByInput,
                    audioByInput = audioByInput,
                    audioPostFilter = audioFilter,
                    preparedAudio = pcm,
                    output = finalOutput,
                    fastMode = fastMode,
                    prependSilenceMs = coverLeadMs,
                    onTimeMs = { ms ->
                        ui.progress(
                            finalBase + finalWeight * 0.85 *
                                (ms / totalDuration).coerceIn(0.0, 1.0)
                        )
                    },
                )
                if (!ReturnCode.isSuccess(session.returnCode) || !finalOutput.exists()) {
                    ui.log("  失败：导出成品时出错")
                    ui.log(
                        "  " + session.getAllLogsAsString(2000).lines()
                            .takeLast(6).joinToString("\n  ")
                    )
                    return@coroutineScope false
                }

                val base = cleanOutputBase("$outBase.mp4")
                ui.stage(ProcessingPhase.SAVE, appContext.getString(R.string.proc_saving))
                val published = publishPreparedVideo(
                    input = finalOutput,
                    outName = if (repair) "$outBase.mp4" else "${base}_处理中.mp4",
                    ui = ui,
                    finalName = if (repair) null else {
                        {
                            finalLoudness = finalMetadata?.let(ui.record::readFinal)
                            finalLoudness?.let {
                                String.format(java.util.Locale.US, "%s_%.2fLUFS.mp4", base, it)
                            } ?: "${base}_响度未知.mp4"
                        }
                    },
                    onFraction = { fraction ->
                        ui.progress(finalBase + finalWeight * (0.85 + 0.15 * fraction))
                    },
                )
                if (published) {
                    finalLoudness?.let {
                        ui.log(appContext.getString(R.string.proc_final_lufs, it))
                    }
                    ui.log(appContext.getString(R.string.proc_export_time, elapsed(generatedAt)))
                }
                return@coroutineScope published
            } finally {
                commandFile?.delete()
                finalMetadata?.delete()
            }
        } finally {
            pcm?.delete()
            video.delete()
            finalOutput.delete()
        }
    }

    private suspend fun concatOne(
        files: List<ProcessingInput>,
        repair: Boolean,
        target: Double,
        strength: Double,
        fastMode: Boolean,
        ui: JobUi,
    ): Boolean {
        val coverLeadMs = if (files.firstOrNull()?.coverPositionMs != null) {
            VIDEO_COVER_LEAD_MS
        } else 0L
        val totalDuration = (
            files.sumOf { effectiveDurationMs(it) } + coverLeadMs
        ).coerceAtLeast(1L).toDouble()
        val hasClipEdits = files.any { it.clipRanges != null }
        val hasCustomCover = files.firstOrNull()?.coverPositionMs != null
        val outBase = files.first().name.substringBeforeLast('.') + "_等${files.size}个拼接"
        val stamp = System.currentTimeMillis()
        val listFile = File(cacheDir, "concat_$stamp.txt")
        val tempCopies = mutableListOf<File>()
        try {
            val infos = files.map { probeVideo(it.uri) }
            if (infos.any { it == null }) {
                ui.log("  失败：无法识别视频编码参数")
                for ((index, file) in files.withIndex()) {
                    if (infos[index] == null) ui.log("    ${file.name}：无法识别")
                }
                return false
            }
            val resolvedInfos = infos.filterNotNull()
            val reference = resolvedInfos.first()
            val canLosslessConcat = resolvedInfos.all { sameParams(reference, it) }
            val needsRender = hasClipEdits || !canLosslessConcat
            val canvas = if (canLosslessConcat) null else canvasFor(reference)
            if (hasCustomCover) {
                ui.log("  将第一个视频选定的画面写入拼接成品封面。")
            }
            if (!canLosslessConcat) {
                ui.log("  检测到横竖屏或编码规格不同，正在自动适配。")
            }

            ui.plan(buildList {
                add(ProcessingPhase.PREPARE)
                if (hasCustomCover && !needsRender) add(ProcessingPhase.COMPOSE)
                if (needsRender) add(ProcessingPhase.RENDER) else add(ProcessingPhase.JOIN)
                if (gentlePitch && !needsRender) add(ProcessingPhase.PITCH)
                if (!repair && !needsRender) add(ProcessingPhase.SCAN)
                if (!repair || (needsRender && resolvedInfos.any { it.audioMime != null })) add(ProcessingPhase.EXPORT)
                if (needsRender) add(ProcessingPhase.SAVE)
            })
            ui.stage(ProcessingPhase.PREPARE, "准备中：复制视频到缓存…")
            val copyWeight = if (repair) 0.10 else 0.05
            val copyTotal = files.sumOf { contentSize(it.uri) }
            var copiedBytes = 0L
            val copyBuffer = ByteArray(1024 * 1024)
            for ((index, file) in files.withIndex()) {
                val temp = File(cacheDir, "cat_${stamp}_$index.mp4")
                tempCopies.add(temp)
                contentResolver.openInputStream(file.uri)!!.use { input ->
                    temp.outputStream().buffered().use { output ->
                        while (true) {
                            throwIfCancelled()
                            val count = input.read(copyBuffer)
                            if (count < 0) break
                            output.write(copyBuffer, 0, count)
                            copiedBytes += count
                            if (copyTotal > 0L) {
                                ui.progress(copyWeight * copiedBytes / copyTotal)
                            }
                        }
                    }
                }
            }

            if (hasCustomCover && !needsRender) {
                ui.stage(ProcessingPhase.COMPOSE, "快速写入拼接成品封面（不重编码）…")
                val firstFile = files.first()
                val covered = createFastCoverInput(
                    sourceFile = tempCopies.first(),
                    coverPositionMs = firstFile.coverPositionMs!!,
                    durationMs = sourceDurationMs(firstFile),
                    ui = ui,
                    onFraction = {},
                )
                if (covered != null) {
                    tempCopies[0].delete()
                    tempCopies[0] = covered
                } else {
                    ui.log("  失败：无法快速写入拼接封面，已停止；不会改用慢速重编码。")
                    return false
                }
            }

            if (needsRender) {
                ui.record.markRendered()
                return processRenderedTimeline(
                    tempCopies = tempCopies,
                    files = files,
                    infos = resolvedInfos,
                    canvas = canvas ?: canvasFor(reference),
                    outBase = outBase,
                    repair = repair,
                    target = target,
                    strength = strength,
                    fastMode = fastMode,
                    totalDuration = totalDuration,
                    copyWeight = copyWeight,
                    ui = ui,
                )
            }

            listFile.writeText(tempCopies.joinToString("") { "file '${it.absolutePath}'\n" })
            ui.stage(ProcessingPhase.JOIN, "拼接中（无损，不重新编码）…")
            if (repair) {
                return encodeToGallery("$outBase.mp4", ui) { output ->
                    runConcat(listFile.absolutePath, output) { ms ->
                        ui.progress(copyWeight + (1.0 - copyWeight) * ms / totalDuration)
                    }
                }
            }

            val merged = File(cacheDir, "merged_$stamp.mp4")
            try {
                val session = runConcat(listFile.absolutePath, merged.absolutePath) { ms ->
                    ui.progress(copyWeight + 0.15 * ms / totalDuration)
                }
                if (!ReturnCode.isSuccess(session.returnCode)) {
                    ui.log("  失败：拼接出错：")
                    ui.log("  " + session.getAllLogsAsString(2000).lines().takeLast(6).joinToString("\n  "))
                    return false
                }
                tempCopies.forEach { it.delete() }
                val processedBase = copyWeight + 0.15
                val subUi = ui.withProgress { fraction ->
                    ui.progress(processedBase + (1.0 - processedBase) * fraction)
                }
                return processInput(
                    { merged.absolutePath }, "$outBase.mp4", totalDuration.toLong(),
                    target, strength, fastMode, subUi,
                )
            } finally {
                merged.delete()
            }
        } finally {
            listFile.delete()
            tempCopies.forEach { it.delete() }
        }
    }

    private fun processOne(
        file: ProcessingInput,
        target: Double,
        strength: Double,
        fastMode: Boolean,
        ui: JobUi,
    ): Boolean {
        if (file.clipRanges == null && file.coverPositionMs == null) {
            return processInput(
                { FFmpegKitConfig.getSafParameterForRead(appContext, file.uri) },
                file.name,
                sourceDurationMs(file),
                target,
                strength,
                fastMode,
                ui,
            )
        }

        val trimWeight = 0.35
        val trimmed = if (file.clipRanges == null && file.coverPositionMs != null) {
            ui.stage(ProcessingPhase.COMPOSE, "快速写入封面（不重编码）…")
            createFastCoverInput(file, ui) { fraction ->
                ui.progress(trimWeight * fraction)
            }
        } else {
            createTrimmedInput(file, fastMode, ui) { fraction ->
                ui.progress(trimWeight * fraction)
            }
        } ?: return false
        return try {
            val subUi = ui.withProgress { fraction ->
                ui.progress(trimWeight + (1.0 - trimWeight) * fraction)
            }
            processInput(
                { trimmed.absolutePath },
                file.name,
                effectiveDurationMs(file) +
                    if (file.coverPositionMs != null) VIDEO_COVER_LEAD_MS else 0L,
                target,
                strength,
                fastMode,
                subUi,
            )
        } finally {
            trimmed.delete()
        }
    }

    private fun processAudioOne(
        file: ProcessingInput,
        target: Double,
        strength: Double,
        fastMode: Boolean,
        ui: JobUi,
    ): Boolean {
        val bitrate = sourceAudioBitrate(file)
        ui.log("  原音频约 ${bitrate / 1000} kbps，输出沿用该码率")
        return processInput(
            input = { FFmpegKitConfig.getSafParameterForRead(appContext, file.uri) },
            name = file.name,
            durationMs = sourceDurationMs(file),
            target = target,
            strength = strength,
            fastMode = fastMode,
            ui = ui,
            isAudio = true,
            audioBitrate = bitrate,
        )
    }

    private fun pcmInput(file: File) = listOf(
        "-f", "f32le", "-ar", "44100", "-ac", "2", "-i", file.absolutePath,
    )

    /** 解码一次，在同一份缓存内按块降调。扫描和导出都从这份音频读取。 */
    private fun preparePitch(
        file: File,
        sourceArgs: List<String>,
        duration: Double,
        progress: (Double) -> Unit,
    ): GentlePitch.Summary {
        val required = (duration * 44.1 * 8).toLong()
        val available = cacheDir.usableSpace
        check(available == 0L || available >= required) {
            "柔和降调需要约 ${required / 1_000_000 + 1} MB 临时空间，请清理存储后重试"
        }
        val decode = runFFmpeg(
            (listOf("-hide_banner", "-nostats", "-y") + sourceArgs + listOf(
                "-vn", "-ar", "44100", "-ac", "2", "-c:a", "pcm_f32le", "-f", "f32le", file.absolutePath,
            )).toTypedArray(),
            onTimeMs = { ms -> progress(.2 * (ms / duration).coerceIn(0.0, 1.0)) },
        )
        check(ReturnCode.isSuccess(decode.returnCode) && file.length() > 0) {
            "无法解码降调音频，请检查音轨和剩余存储空间"
        }
        return GentlePitch().process(file) { fraction ->
            throwIfCancelled()
            progress(.2 + .8 * fraction)
        }
    }

    private fun formatPitchSummary(summary: GentlePitch.Summary, prefix: String): String {
        if (summary.shiftedSeconds < 0.1 || summary.maxSemitones < 0.05) {
            return appContext.getString(R.string.proc_pitch_none, prefix)
        }
        val sec = summary.shiftedSeconds
        val durationText = if (sec >= 60.0) {
            val whole = sec.toLong()
            appContext.getString(R.string.proc_min_sec_fmt, whole / 60, whole % 60)
        } else {
            appContext.getString(R.string.proc_sec_fmt, sec)
        }
        val avgText = String.format(java.util.Locale.US, "%.1f", summary.avgSemitones)
        val maxText = String.format(java.util.Locale.US, "%.1f", summary.maxSemitones)
        val hzText = kotlin.math.round(summary.avgSourceHz).toInt()
        return appContext.getString(R.string.proc_pitch_stats, prefix, durationText, summary.shiftedPercent, avgText, maxText, hzText)
    }

    private fun processInput(
        input: () -> String,
        name: String,
        durationMs: Long,
        target: Double,
        strength: Double,
        fastMode: Boolean,
        ui: JobUi,
        isAudio: Boolean = false,
        audioBitrate: Int = 192_000,
    ): Boolean {
        val duration = durationMs.coerceAtLeast(1L).toDouble()
        val pcm = if (gentlePitch) File.createTempFile("pitch_", ".pcm", cacheDir) else null
        try {
            val remaining = if (pcm == null) ui else {
                ui.stage(ProcessingPhase.PITCH, appContext.getString(R.string.proc_pitching))
                // 补齐原音轨相对画面的起始延迟，裸 PCM 本身不携带时间戳。
                val pitchSummary = preparePitch(pcm, listOf(
                    "-i", input(), "-map", "0:a:0", "-af", "aresample=44100:async=1:first_pts=0",
                ), duration) { ui.progress(.55 * it) }
                ui.record.setPitch(pitchSummary)
                ui.log(formatPitchSummary(pitchSummary, appContext.getString(R.string.proc_pitch_prefix_single)))
                ui.withProgress { ui.progress(.55 + .45 * it) }
            }
            return normalizeInput(input, pcm, name, duration, target, strength, fastMode, remaining, isAudio, audioBitrate)
        } finally {
            pcm?.delete()
        }
    }

    private fun scanAudio(
        record: JobRecord,
        inputArgs: List<String>,
        duration: Double,
        progress: (Double) -> Unit,
    ): List<Engine.Pt> {
        val metadataFile = File(cacheDir, "scan_${System.nanoTime()}.txt")
        val metadataPath = metadataFile.absolutePath.replace("\\", "/").replace(":", "\\:")
        return try {
            val scan = runFFmpeg(
                arrayOf(
                    "-hide_banner", "-nostats",
                    *inputArgs.toTypedArray(),
                    "-map", "0:a:0",
                    "-af", "ebur128=peak=true:metadata=1,ametadata=mode=print:file='$metadataPath'",
                    "-f", "null", "-",
                ),
                onLogLine = { line ->
                    TIME_LINE_REGEX.find(line)?.let {
                        progress((it.groupValues[1].toDouble() * 1000.0 / duration).coerceIn(0.0, 1.0))
                    }
                },
            )
            check(ReturnCode.isSuccess(scan.returnCode)) { "无法读取音频（文件可能没有声音轨）" }
            if (!metadataFile.exists()) emptyList() else record.readScan(metadataFile)
        } finally {
            metadataFile.delete()
        }
    }

    private fun normalizeInput(
        input: () -> String,
        pcm: File?,
        name: String,
        duration: Double,
        target: Double,
        strength: Double,
        fastMode: Boolean,
        ui: JobUi,
        isAudio: Boolean,
        audioBitrate: Int,
    ): Boolean {
        ui.log(appContext.getString(R.string.proc_scanning))
        ui.stage(ProcessingPhase.SCAN, appContext.getString(R.string.proc_scanning_stage))
        val points = scanAudio(ui.record, pcm?.let(::pcmInput) ?: listOf("-i", input()), duration) {
            ui.progress(.2 * it)
        }
        if (points.isEmpty()) {
            ui.log("  失败：未取得响度数据")
            return false
        }

        val segments = Engine.makeSegments(points, target, strength)
        val knots = Engine.makeKnots(segments)
        val commandFile = File(cacheDir, "gain_${System.nanoTime()}.cmd")
        val volume = Engine.writeGainCmds(knots, commandFile)
        ui.record.setSegments(segments)
        ui.log(appContext.getString(R.string.proc_normalized_info, segments.size, ui.record.report.adjusted))
        val measured = Engine.computeMeasured(points, knots)

        val finalMetadata = File(cacheDir, "final_${System.nanoTime()}.txt")
        val finalPath = finalMetadata.absolutePath.replace("\\", "/").replace(":", "\\:")
        try {
            ui.stage(ProcessingPhase.EXPORT, appContext.getString(R.string.proc_exporting))
            val generatedAt = System.currentTimeMillis()
            val filter = Engine.buildFilter(target, volume, measured) +
                ",ebur128=metadata=1,ametadata=mode=print:file='$finalPath'"
            val base = cleanOutputBase(name)
            val extension = if (isAudio) "m4a" else "mp4"
            var finalLoudness: Double? = null
            val done = encodeToGallery(
                outName = "${base}_处理中.$extension",
                ui = ui,
                isAudio = isAudio,
                finalName = {
                    finalLoudness = ui.record.readFinal(finalMetadata)
                    finalLoudness?.let {
                        String.format(java.util.Locale.US, "%s_%.2fLUFS.%s", base, it, extension)
                    } ?: "${base}_响度未知.$extension"
                },
            ) { output ->
                val args = arrayListOf("-hide_banner", "-y")
                if (pcm == null || !isAudio) args.addAll(listOf("-i", input()))
                if (pcm != null) args.addAll(pcmInput(pcm))
                val audioIndex = if (pcm != null && !isAudio) 1 else 0
                args.addAll(listOf("-map", "$audioIndex:a:0", "-af", filter))
                if (!isAudio) args.addAll(listOf("-map", "0:v?", "-c:v", "copy"))
                if (pcm != null) args.addAll(listOf("-ar", "44100"))
                args.addAll(aacArgs(fastMode, audioBitrate))
                args.addAll(listOf("-f", "mp4", output))
                runFFmpeg(
                    args.toTypedArray(),
                    onTimeMs = { ms -> ui.progress(0.2 + 0.8 * ms / duration) },
                )
            }
            if (done) {
                finalLoudness?.let {
                    ui.log(appContext.getString(R.string.proc_final_lufs, it))
                }
                ui.log(appContext.getString(R.string.proc_gen_time, elapsed(generatedAt)))
            }
            return done
        } finally {
            commandFile.delete()
            finalMetadata.delete()
        }
    }

    private fun cleanOutputBase(name: String): String {
        val suffix = Regex(
            "_(?:均衡|[+-]?\\d+(?:\\.\\d+)?LUFS|响度未知)$",
            RegexOption.IGNORE_CASE,
        )
        var base = name.substringBeforeLast('.')
        while (true) {
            val cleaned = base.replace(suffix, "")
            if (cleaned == base) return base
            base = cleaned
        }
    }

    companion object {
        private val TIME_LINE_REGEX = Regex("""t:\s*([\d.]+)\s+TARGET""")
    }
}
