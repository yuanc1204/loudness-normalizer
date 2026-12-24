package com.yc.loudnorm

import android.content.Context
import android.content.DialogInterface
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import com.antonkarpenko.ffmpegkit.FFmpegKit
import com.antonkarpenko.ffmpegkit.FFmpegKitConfig
import com.antonkarpenko.ffmpegkit.ReturnCode
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** 原视频时间轴上的一段保留范围，左闭右开。 */
data class ClipRange(val startMs: Long, val endMs: Long) {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)
}

/**
 * 清理越界范围，并把重叠或首尾相接的片段合并。
 * 编辑器内部暂不合并相邻片段，因为用户还需要选中刚分割出来的某一段。
 */
fun normalizeClipRanges(ranges: List<ClipRange>, durationMs: Long): List<ClipRange> {
    if (durationMs <= 0) return emptyList()
    val sorted = ranges.mapNotNull {
        val start = it.startMs.coerceIn(0L, durationMs)
        val end = it.endMs.coerceIn(0L, durationMs)
        if (end > start) ClipRange(start, end) else null
    }.sortedBy { it.startMs }
    if (sorted.isEmpty()) return emptyList()

    val merged = ArrayList<ClipRange>()
    for (range in sorted) {
        val previous = merged.lastOrNull()
        if (previous != null && range.startMs <= previous.endMs) {
            merged[merged.lastIndex] = ClipRange(previous.startMs, maxOf(previous.endMs, range.endMs))
        } else {
            merged.add(range)
        }
    }
    return merged
}

fun isFullClip(ranges: List<ClipRange>, durationMs: Long): Boolean {
    val normalized = normalizeClipRanges(ranges, durationMs)
    return normalized.size == 1 && normalized[0].startMs == 0L &&
        normalized[0].endMs == durationMs
}

private data class EditorSnapshot(
    val ranges: List<ClipRange>,
    val coverPositionMs: Long?,
)

/** 显示可播放、可分割、微调定位、选封面和删除片段的裁剪对话框。 */
fun showClipEditorDialog(
    context: Context,
    uri: Uri,
    fileName: String,
    durationMs: Long,
    initialRanges: List<ClipRange>,
    initialCoverPositionMs: Long?,
    isSecondaryConcatItem: Boolean = false,
    onApply: (List<ClipRange>, Long?) -> Unit,
) {
    val initialNormalized = normalizeClipRanges(initialRanges, durationMs)
        .ifEmpty { listOf(ClipRange(0L, durationMs)) }
    var ranges = initialNormalized.toMutableList()
    val history = ArrayDeque<EditorSnapshot>()
    var selectedIndex = 0
    var currentMs = ranges.first().startMs
    var coverPositionMs = initialCoverPositionMs
    var previewPlayer: MediaPlayer? = null
    val playback = ClipPlayback()
    var videoFailed = false

    val root = LayoutInflater.from(context).inflate(R.layout.dialog_clip_editor, null)
    val video: VideoView = root.findViewById(R.id.clipVideo)
    val stillFrame: ImageView = root.findViewById(R.id.clipStillFrame)
    val previewStatus: TextView = root.findViewById(R.id.clipPreviewStatus)
    val timeText: TextView = root.findViewById(R.id.clipTimeText)
    val btnBack1s: MaterialButton = root.findViewById(R.id.btnNudgeBack1s)
    val btnBackSmall: MaterialButton = root.findViewById(R.id.btnNudgeBackSmall)
    val btnFwdSmall: MaterialButton = root.findViewById(R.id.btnNudgeFwdSmall)
    val btnFwd1s: MaterialButton = root.findViewById(R.id.btnNudgeFwd1s)
    val timeline: SegmentTimelineView = root.findViewById(R.id.clipTimeline)
    val summary: TextView = root.findViewById(R.id.clipSummary)
    val play: MaterialButton = root.findViewById(R.id.btnClipPlay)
    val split: MaterialButton = root.findViewById(R.id.btnClipSplit)
    val delete: MaterialButton = root.findViewById(R.id.btnClipDelete)
    val undo: MaterialButton = root.findViewById(R.id.btnClipUndo)
    val reset: MaterialButton = root.findViewById(R.id.btnClipReset)
    val setCover: MaterialButton = root.findViewById(R.id.btnClipSetCover)
    val clearCover: MaterialButton = root.findViewById(R.id.btnClipClearCover)
    val coverStatus: TextView = root.findViewById(R.id.clipCoverStatus)

    val handler = Handler(Looper.getMainLooper())
    val frameExecutor = Executors.newSingleThreadExecutor()
    val frameGeneration = AtomicInteger()
    val frameClosed = AtomicBoolean(false)
    var displayedFrame: Bitmap? = null
    var pendingFrameRequest: Runnable? = null
    var pendingFramePositionMs: Long? = null
    var pendingFrameExact = true
    var frameInFlight = false
    var systemFrameExtractor: MediaMetadataRetriever? = null

    /**
     * 系统相册能播放但 FFmpeg 无法解码或跳转的视频（常见于聊天应用下载的视频）走此路径。
     * 优先走原生缩放解码避免 4K 全尺寸 Bitmap 分配；拖动中取关键帧保证跟手，松手或微调再精准解码。
     */
    fun loadSystemFrame(positionMs: Long, exact: Boolean): Bitmap? {
        val retriever = systemFrameExtractor ?: MediaMetadataRetriever().let { candidate ->
            try {
                candidate.setDataSource(context, uri)
                systemFrameExtractor = candidate
                candidate
            } catch (_: Exception) {
                candidate.release()
                return null
            }
        }
        val timeUs = positionMs.coerceAtLeast(0L).coerceAtMost(Long.MAX_VALUE / 1000L) * 1000L
        val option = if (exact) MediaMetadataRetriever.OPTION_CLOSEST
        else MediaMetadataRetriever.OPTION_CLOSEST_SYNC
        return try {
            retriever.getScaledFrameAtTime(
                timeUs,
                option,
                PREVIEW_MAX_DIMENSION,
                PREVIEW_MAX_DIMENSION,
            ) ?: retriever.getFrameAtTime(timeUs, option)?.let { full ->
                val maxDim = PREVIEW_MAX_DIMENSION
                val maxSrc = maxOf(full.width, full.height)
                if (maxSrc > maxDim) {
                    val scale = maxDim.toFloat() / maxSrc
                    val scaled = Bitmap.createScaledBitmap(
                        full,
                        (full.width * scale).toInt(),
                        (full.height * scale).toInt(),
                        true
                    )
                    full.recycle()
                    scaled
                } else full
            } ?: if (exact) {
                retriever.getScaledFrameAtTime(
                    timeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    PREVIEW_MAX_DIMENSION,
                    PREVIEW_MAX_DIMENSION,
                )
            } else null
        } catch (_: Exception) {
            systemFrameExtractor?.release()
            systemFrameExtractor = null
            null
        }
    }

    fun loadFfmpegFrame(positionMs: Long, exact: Boolean): Bitmap? {
        val output = File(context.cacheDir, "preview_${System.nanoTime()}.jpg")
        return try {
            val seconds = String.format(Locale.US, "%.3f", positionMs / 1000.0)
            val args = buildList {
                addAll(listOf("-hide_banner", "-loglevel", "error", "-y", "-threads", "1"))
                if (!exact) addAll(listOf("-skip_frame", "nokey"))
                addAll(listOf("-ss", seconds))
                if (exact) add("-accurate_seek")
                addAll(
                    listOf(
                        "-i", FFmpegKitConfig.getSafParameterForRead(context, uri),
                        "-map", "0:v:0",
                        "-frames:v", "1",
                        "-an",
                        "-vf", "scale=720:720:force_original_aspect_ratio=decrease",
                        "-c:v", "mjpeg", "-q:v", "3",
                        "-f", "image2",
                        output.absolutePath,
                    )
                )
            }.toTypedArray()
            val session = FFmpegKit.executeWithArguments(args)
            if (ReturnCode.isSuccess(session.returnCode) && output.exists()) {
                BitmapFactory.decodeFile(output.absolutePath)
            } else null
        } catch (_: Exception) {
            null
        } finally {
            output.delete()
        }
    }

    fun startNextFrameRequest() {
        if (frameClosed.get() || frameInFlight) return
        val requestedAt = pendingFramePositionMs ?: return
        val exact = pendingFrameExact
        pendingFramePositionMs = null
        val generation = frameGeneration.get()
        frameInFlight = true
        frameExecutor.execute {
            val bitmap = loadSystemFrame(requestedAt, exact) ?: loadFfmpegFrame(requestedAt, exact)
            handler.post {
                frameInFlight = false
                if (frameClosed.get() || generation != frameGeneration.get()) {
                    bitmap?.recycle()
                } else if (bitmap == null) {
                    if (displayedFrame == null) {
                        previewStatus.text = context.getString(R.string.clip_frame_unavailable)
                        previewStatus.visibility = View.VISIBLE
                    }
                } else {
                    val previous = displayedFrame
                    displayedFrame = bitmap
                    stillFrame.setImageBitmap(bitmap)
                    stillFrame.visibility = View.VISIBLE
                    previewStatus.visibility = View.GONE
                    if (previous !== bitmap) previous?.recycle()
                }
                if (!frameClosed.get() && pendingFramePositionMs != null) {
                    startNextFrameRequest()
                }
            }
        }
    }

    fun requestStillFrame(positionMs: Long, exact: Boolean = true) {
        val requestedAt = if (durationMs > 40L) {
            positionMs.coerceIn(0L, durationMs - 40L)
        } else 0L
        frameGeneration.incrementAndGet()
        pendingFramePositionMs = requestedAt
        pendingFrameExact = exact
        pendingFrameRequest?.let { handler.removeCallbacks(it) }
        if (displayedFrame == null) {
            previewStatus.text = context.getString(R.string.clip_generating_preview)
            previewStatus.visibility = View.VISIBLE
        }
        val request = Runnable {
            if (!frameClosed.get()) startNextFrameRequest()
        }
        pendingFrameRequest = request
        handler.postDelayed(request, if (exact) 20L else 16L)
    }

    fun findRangeAt(positionMs: Long): Int {
        val p = positionMs.coerceIn(0L, durationMs)
        return ranges.indexOfFirst { range ->
            p >= range.startMs && (p < range.endMs ||
                (p == durationMs && range.endMs == durationMs))
        }
    }

    fun isPositionKept(positionMs: Long, keptRanges: List<ClipRange> = ranges): Boolean {
        val position = positionMs.coerceIn(0L, durationMs)
        return keptRanges.any { range ->
            position >= range.startMs && (position < range.endMs ||
                (position == durationMs && range.endMs == durationMs))
        }
    }

    fun pushHistory() {
        if (history.size >= 30) history.removeFirst()
        history.addLast(EditorSnapshot(ranges.toList(), coverPositionMs))
    }

    fun seekPreview(positionMs: Long, exact: Boolean = true) {
        currentMs = positionMs.coerceIn(0L, durationMs)
        selectedIndex = findRangeAt(currentMs)
        // 编辑时只抽静帧，避免删除、拖动和随后点播放提交相互覆盖的 seek。
        requestStillFrame(currentMs, exact)
    }

    fun hasUnsavedChanges(): Boolean =
        normalizeClipRanges(ranges, durationMs) != initialNormalized ||
            coverPositionMs != initialCoverPositionMs

    fun refreshUi() {
        timeline.setState(durationMs, ranges, selectedIndex, currentMs, coverPositionMs)
        val keptMs = ranges.sumOf { it.durationMs }
        val selected = ranges.getOrNull(selectedIndex)
        timeText.text = "${formatClipTime(currentMs)} / ${formatClipTime(durationMs)}"
        summary.text = buildString {
            append(context.getString(R.string.clip_summary_kept, ranges.size, formatClipTime(keptMs)))
            if (selected != null) {
                append(context.getString(
                    R.string.clip_summary_current, selectedIndex + 1,
                    formatClipTime(selected.startMs), formatClipTime(selected.endMs),
                ))
            } else {
                append(context.getString(R.string.clip_summary_deleted))
            }
        }
        btnBack1s.isEnabled = currentMs > 0L
        btnBackSmall.isEnabled = currentMs > 0L
        btnFwdSmall.isEnabled = currentMs < durationMs
        btnFwd1s.isEnabled = currentMs < durationMs

        val canSplit = selected != null &&
            currentMs - selected.startMs >= MIN_CLIP_PART_MS &&
            selected.endMs - currentMs >= MIN_CLIP_PART_MS
        split.isEnabled = canSplit
        delete.isEnabled = selected != null && ranges.size > 1
        undo.isEnabled = history.isNotEmpty()
        reset.isEnabled = ranges.size != 1 || ranges[0] != ClipRange(0L, durationMs) || coverPositionMs != null
        play.isEnabled = !videoFailed
        setCover.isEnabled = selected != null
        clearCover.visibility = if (coverPositionMs != null) View.VISIBLE else View.GONE

        val activeCover = coverPositionMs
        val coverInDeleted = activeCover != null && !isPositionKept(activeCover)
        coverStatus.setTextColor(
            MaterialColors.getColor(
                coverStatus,
                if (coverInDeleted) androidx.appcompat.R.attr.colorError
                else com.google.android.material.R.attr.colorOnSurfaceVariant,
            )
        )
        coverStatus.text = when {
            activeCover == null -> context.getString(R.string.clip_cover_none)
            coverInDeleted -> context.getString(R.string.clip_cover_in_deleted, formatClipTime(activeCover))
            isSecondaryConcatItem -> "${context.getString(R.string.clip_cover_selected, formatClipTime(activeCover))}\n${context.getString(R.string.clip_cover_secondary_concat)}"
            else -> context.getString(R.string.clip_cover_selected, formatClipTime(activeCover))
        }
        play.text = when {
            videoFailed -> context.getString(R.string.clip_unplayable)
            playback.playing -> context.getString(R.string.clip_pause)
            else -> context.getString(R.string.clip_play)
        }
    }

    fun seekForPlayback(target: Long) {
        video.pause()
        previewPlayer?.seekTo(target, MediaPlayer.SEEK_CLOSEST)
    }

    fun showPlaybackEnd() {
        playback.pause()
        currentMs = ranges.last().endMs
        selectedIndex = ranges.lastIndex
        requestStillFrame((currentMs - 1L).coerceAtLeast(ranges.last().startMs))
        refreshUi()
    }

    val updater = object : Runnable {
        override fun run() {
            if (!playback.playing || frameClosed.get()) return
            val jump = playback.advance(ranges, video.currentPosition.toLong())
            if (!playback.playing) {
                video.pause()
                showPlaybackEnd()
                return
            }
            currentMs = playback.positionMs
            selectedIndex = findRangeAt(currentMs)
            refreshUi()
            if (jump != null) seekForPlayback(jump)
            else handler.postDelayed(this, 50L)
        }
    }

    fun pauseIfPlaying() {
        if (!playback.playing) return
        playback.pause()
        handler.removeCallbacks(updater)
        video.pause()
        requestStillFrame(currentMs)
    }

    fun nudgeBy(deltaMs: Long) {
        pauseIfPlaying()
        seekPreview((currentMs + deltaMs).coerceIn(0L, durationMs))
        refreshUi()
    }

    btnBack1s.setOnClickListener { nudgeBy(-1000L) }
    btnBackSmall.setOnClickListener { nudgeBy(-200L) }
    btnFwdSmall.setOnClickListener { nudgeBy(200L) }
    btnFwd1s.setOnClickListener { nudgeBy(1000L) }

    timeline.onPositionChanged = { position, dragging ->
        pauseIfPlaying()
        seekPreview(position, exact = !dragging)
        refreshUi()
    }

    play.setOnClickListener {
        if (previewPlayer == null) {
            Toast.makeText(context, R.string.clip_toast_loading, Toast.LENGTH_SHORT).show()
            return@setOnClickListener
        }
        if (playback.playing) {
            pauseIfPlaying()
        } else {
            val jump = playback.play(ranges, currentMs)
            currentMs = playback.positionMs
            selectedIndex = findRangeAt(currentMs)
            frameGeneration.incrementAndGet()
            pendingFramePositionMs = null
            pendingFrameRequest?.let { handler.removeCallbacks(it) }
            pendingFrameRequest = null
            jump?.let(::seekForPlayback)
        }
        refreshUi()
    }

    setCover.setOnClickListener {
        pauseIfPlaying()
        if (!isPositionKept(currentMs)) {
            Toast.makeText(context, R.string.clip_toast_cover_deleted, Toast.LENGTH_SHORT).show()
            return@setOnClickListener
        }
        val nextCover = currentMs.coerceAtMost(
            (durationMs - VIDEO_COVER_LEAD_MS).coerceAtLeast(0L)
        )
        if (nextCover != coverPositionMs) {
            pushHistory()
            coverPositionMs = nextCover
        }
        refreshUi()
        Toast.makeText(context, R.string.clip_toast_cover_ok, Toast.LENGTH_SHORT).show()
    }

    clearCover.setOnClickListener {
        if (coverPositionMs == null) return@setOnClickListener
        pushHistory()
        coverPositionMs = null
        refreshUi()
        Toast.makeText(context, R.string.clip_toast_cover_cleared, Toast.LENGTH_SHORT).show()
    }

    split.setOnClickListener {
        pauseIfPlaying()
        val index = findRangeAt(currentMs)
        val range = ranges.getOrNull(index)
        if (range == null || currentMs - range.startMs < MIN_CLIP_PART_MS ||
            range.endMs - currentMs < MIN_CLIP_PART_MS
        ) {
            Toast.makeText(context, R.string.clip_toast_split_inside, Toast.LENGTH_SHORT).show()
            return@setOnClickListener
        }
        pushHistory()
        ranges[index] = ClipRange(range.startMs, currentMs)
        ranges.add(index + 1, ClipRange(currentMs, range.endMs))
        // 默认选中分割点左侧，方便在第二次分割后直接删除中间段。
        selectedIndex = index
        refreshUi()
    }

    delete.setOnClickListener {
        pauseIfPlaying()
        if (selectedIndex !in ranges.indices) {
            Toast.makeText(context, R.string.clip_toast_select_segment, Toast.LENGTH_SHORT).show()
            return@setOnClickListener
        }
        if (ranges.size == 1) {
            Toast.makeText(context, R.string.clip_toast_keep_one, Toast.LENGTH_LONG).show()
            return@setOnClickListener
        }
        pushHistory()
        val removedAt = selectedIndex
        ranges.removeAt(removedAt)
        selectedIndex = removedAt.coerceAtMost(ranges.lastIndex)
        val nextPosition = ranges[selectedIndex].startMs
        seekPreview(nextPosition)
        refreshUi()
    }

    undo.setOnClickListener {
        pauseIfPlaying()
        if (history.isEmpty()) return@setOnClickListener
        val previous = history.removeLast()
        ranges = previous.ranges.toMutableList()
        coverPositionMs = previous.coverPositionMs
        selectedIndex = findRangeAt(currentMs)
        if (selectedIndex < 0) {
            selectedIndex = ranges.indexOfFirst { it.startMs > currentMs }
                .let { if (it >= 0) it else ranges.lastIndex }
            seekPreview(ranges[selectedIndex].startMs)
        }
        refreshUi()
    }

    reset.setOnClickListener {
        pauseIfPlaying()
        if (ranges.size == 1 && ranges[0] == ClipRange(0L, durationMs) && coverPositionMs == null) {
            return@setOnClickListener
        }
        pushHistory()
        ranges = mutableListOf(ClipRange(0L, durationMs))
        coverPositionMs = null
        selectedIndex = 0
        seekPreview(0L)
        refreshUi()
    }

    val title = TextView(context).apply {
        val density = resources.displayMetrics.density
        val inset = (24 * density).roundToInt()
        setPaddingRelative(inset, inset, inset, (8 * density).roundToInt())
        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleLarge)
        text = context.getString(R.string.clip_title, fileName)
        setSingleLine(true)
        ellipsize = TextUtils.TruncateAt.MIDDLE
    }
    val dialog = MaterialAlertDialogBuilder(context)
        .setCustomTitle(title)
        .setView(root)
        .setNegativeButton(R.string.dialog_cancel, null)
        .setPositiveButton(R.string.dialog_done, null)
        .create()
    dialog.setCancelable(false)
    dialog.setCanceledOnTouchOutside(false)

    fun requestCancel() {
        if (!hasUnsavedChanges()) {
            dialog.dismiss()
            return
        }
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.clip_discard_title)
            .setMessage(R.string.clip_discard_msg)
            .setNegativeButton(R.string.clip_keep_editing, null)
            .setPositiveButton(R.string.clip_discard_confirm) { _, _ -> dialog.dismiss() }
            .show()
    }

    fun detachPlayer() {
        handler.removeCallbacks(updater)
        playback.reset()
        previewPlayer = null
    }

    video.holder.addCallback(object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) = Unit
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
        override fun surfaceDestroyed(holder: SurfaceHolder) = detachPlayer()
    })
    video.setOnPreparedListener { player ->
        if (frameClosed.get()) return@setOnPreparedListener
        previewPlayer = player
        videoFailed = false
        player.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT)
        player.setOnSeekCompleteListener { ready ->
            if (ready !== previewPlayer || frameClosed.get()) return@setOnSeekCompleteListener
            val next = playback.seekCompleted()
            if (!playback.playing) return@setOnSeekCompleteListener
            if (next != null) {
                seekForPlayback(next)
                return@setOnSeekCompleteListener
            }
            video.start()
            stillFrame.visibility = View.GONE
            previewStatus.visibility = View.GONE
            handler.removeCallbacks(updater)
            handler.postDelayed(updater, 50L)
        }
        requestStillFrame(currentMs)
        refreshUi()
    }
    video.setOnCompletionListener { player ->
        if (player !== previewPlayer || !playback.playing) return@setOnCompletionListener
        handler.removeCallbacks(updater)
        showPlaybackEnd()
    }
    video.setOnErrorListener { _, _, _ ->
        if (frameClosed.get()) return@setOnErrorListener true
        detachPlayer()
        videoFailed = true
        stillFrame.visibility = View.VISIBLE
        requestStillFrame(currentMs)
        Toast.makeText(context, R.string.clip_toast_frame_fallback, Toast.LENGTH_LONG).show()
        refreshUi()
        true
    }
    dialog.setOnKeyListener { _, keyCode, event ->
        if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
            requestCancel()
            true
        } else {
            false
        }
    }
    dialog.setOnShowListener {
        dialog.getButton(DialogInterface.BUTTON_NEGATIVE).setOnClickListener {
            requestCancel()
        }
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val normalized = normalizeClipRanges(ranges, durationMs)
            if (normalized.isEmpty()) {
                Toast.makeText(context, R.string.clip_toast_keep_one_short, Toast.LENGTH_SHORT).show()
            } else {
                val retainedCover = coverPositionMs?.takeIf { isPositionKept(it, normalized) }
                onApply(normalized, retainedCover)
                dialog.dismiss()
            }
        }
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        video.setVideoURI(uri)
        video.requestFocus()
        requestStillFrame(currentMs)
        refreshUi()
    }
    dialog.setOnDismissListener {
        frameClosed.set(true)
        frameGeneration.incrementAndGet()
        detachPlayer()
        pendingFrameRequest?.let { handler.removeCallbacks(it) }
        video.stopPlayback()
        stillFrame.setImageDrawable(null)
        displayedFrame?.recycle()
        displayedFrame = null
        frameExecutor.execute {
            systemFrameExtractor?.release()
            systemFrameExtractor = null
        }
        frameExecutor.shutdown()
    }
    dialog.show()
}

private const val MIN_CLIP_PART_MS = 250L
private const val PREVIEW_MAX_DIMENSION = 720

private fun formatClipTime(ms: Long): String {
    val safe = ms.coerceAtLeast(0L)
    val hours = safe / 3_600_000L
    val minutes = (safe / 60_000L) % 60L
    val seconds = (safe / 1_000L) % 60L
    val tenth = ((safe % 1_000L) / 100.0).roundToLong().coerceAtMost(9L)
    return if (hours > 0) "%d:%02d:%02d.%d".format(hours, minutes, seconds, tenth)
    else "%02d:%02d.%d".format(minutes, seconds, tenth)
}

/** 白框标出选中段，黄线定位播放位置，底部菱形标出封面。 */
class SegmentTimelineView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {
    var onPositionChanged: ((Long, Boolean) -> Unit)? = null

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val coverPath = Path()
    private val selectionPath = Path()
    private val density = resources.displayMetrics.density
    // 给首尾片段的外框和播放头留空间。拖动和所有标记共用同一条时间刻度。
    private val inset get() = minOf(8f * density, width / 4f)
    private val trackWidth get() = width - 2f * inset
    private fun timeX(ms: Long) = inset + trackWidth * (ms.toDouble() / durationMs).toFloat()
    private var durationMs = 1L
    private var ranges: List<ClipRange> = emptyList()
    private var selectedIndex = -1
    private var positionMs = 0L
    private var coverPositionMs: Long? = null

    fun setState(
        durationMs: Long,
        ranges: List<ClipRange>,
        selectedIndex: Int,
        positionMs: Long,
        coverPositionMs: Long? = null,
    ) {
        this.durationMs = durationMs.coerceAtLeast(1L)
        this.ranges = ranges.toList()
        this.selectedIndex = selectedIndex
        this.positionMs = positionMs.coerceIn(0L, this.durationMs)
        this.coverPositionMs = coverPositionMs?.coerceIn(0L, this.durationMs)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val top = 12f * density
        val bottom = height - 14f * density
        val radius = 4f * density

        paint.style = Paint.Style.FILL
        paint.color = 0xFF6D2E2E.toInt()
        canvas.drawRoundRect(inset, top, width - inset, bottom, radius, radius, paint)

        for ((index, range) in ranges.withIndex()) {
            val left = timeX(range.startMs)
            val right = timeX(range.endMs)
            paint.color = if (index == selectedIndex) 0xFF08786A.toInt() else 0xFF486A64.toInt()
            canvas.drawRoundRect(left, top, right, bottom, radius, radius, paint)

            if (index > 0 && ranges[index - 1].endMs == range.startMs) {
                paint.style = Paint.Style.STROKE
                paint.color = 0xCC000000.toInt()
                paint.strokeWidth = 1.5f * density
                canvas.drawLine(left, top, left, bottom, paint)
                paint.style = Paint.Style.FILL
            }

            if (right - left >= 28f * density) {
                paint.color = Color.WHITE
                paint.textAlign = Paint.Align.CENTER
                paint.textSize = 12f * density
                paint.isFakeBoldText = index == selectedIndex
                val baseline = (top + bottom) / 2f - (paint.descent() + paint.ascent()) / 2f
                canvas.drawText("${index + 1}", (left + right) / 2f, baseline, paint)
            }
        }

        ranges.getOrNull(selectedIndex)?.let { selected ->
            drawSelection(canvas, timeX(selected.startMs), timeX(selected.endMs), top, bottom)
        }

        coverPositionMs?.let { coverMs ->
            val cx = timeX(coverMs)
            paint.style = Paint.Style.STROKE
            paint.color = 0xCCFFFFFF.toInt()
            paint.strokeWidth = 1.5f * density
            canvas.drawLine(cx, top, cx, bottom, paint)

            val pinR = 4.5f * density
            val cy = height - pinR - 0.5f * density
            coverPath.reset()
            coverPath.moveTo(cx, cy - pinR)
            coverPath.lineTo(cx + pinR, cy)
            coverPath.lineTo(cx, cy + pinR)
            coverPath.lineTo(cx - pinR, cy)
            coverPath.close()
            paint.style = Paint.Style.FILL
            paint.color = Color.WHITE
            canvas.drawPath(coverPath, paint)
            paint.style = Paint.Style.STROKE
            paint.color = 0x99000000.toInt()
            paint.strokeWidth = 1f * density
            canvas.drawPath(coverPath, paint)
        }

        val x = timeX(positionMs)
        paint.style = Paint.Style.STROKE
        paint.color = 0x99000000.toInt()
        paint.strokeWidth = 4f * density
        canvas.drawLine(x, 5f * density, x, bottom + 4f * density, paint)
        paint.color = 0xFFFFC107.toInt()
        paint.strokeWidth = 2f * density
        canvas.drawLine(x, 5f * density, x, bottom + 4f * density, paint)
        paint.style = Paint.Style.FILL
        canvas.drawCircle(x, 5f * density, 5f * density, paint)
    }

    private fun drawSelection(canvas: Canvas, left: Float, right: Float, top: Float, bottom: Float) {
        // 短片段让两侧粗边向外延伸，避免两边挤在一起盖住片段。
        val inside = minOf(4f * density, (right - left) * 0.2f)
        val outside = 7f * density - inside
        val edge = 3f * density
        val radius = 5f * density
        selectionPath.rewind()
        selectionPath.fillType = Path.FillType.EVEN_ODD
        selectionPath.addRoundRect(
            left - outside, top - edge, right + outside, bottom + edge,
            radius, radius, Path.Direction.CW,
        )
        selectionPath.addRoundRect(
            left + inside, top, right - inside, bottom, edge, edge, Path.Direction.CW,
        )
        // 深色细描边让亮色主题下的白框同样清晰。
        paint.style = Paint.Style.STROKE
        paint.color = 0xB3223432.toInt()
        paint.strokeWidth = 2f * density
        canvas.drawPath(selectionPath, paint)
        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        canvas.drawPath(selectionPath, paint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || width <= 0) return false
        return when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                updatePosition(event.x, dragging = true)
                true
            }
            MotionEvent.ACTION_UP -> {
                updatePosition(event.x, dragging = false)
                parent?.requestDisallowInterceptTouchEvent(false)
                performClick()
                true
            }
            MotionEvent.ACTION_CANCEL -> {
                updatePosition(event.x, dragging = false)
                parent?.requestDisallowInterceptTouchEvent(false)
                true
            }
            else -> false
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun updatePosition(x: Float, dragging: Boolean) {
        val fraction = ((x - inset).toDouble() / trackWidth).coerceIn(0.0, 1.0)
        onPositionChanged?.invoke((fraction * durationMs).roundToLong(), dragging)
    }
}
