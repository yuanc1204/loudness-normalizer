package com.yc.loudnorm

import android.content.Context
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView

/** 批量列表复用原有行，进度刷新时保留已展开的报告。 */
internal fun View.bindJob(
    job: JobProgress,
    stopping: Boolean,
    deletedOriginalUris: Set<String>,
    play: (ProcessedOutput) -> Unit,
    share: (List<ProcessedOutput>) -> Unit,
    deleteOriginal: (List<ProcessedOutput>) -> Unit,
) {
    val output = job.output
    val title = findViewById<TextView>(R.id.jobTitle)
    title.text = output?.name ?: job.title
    val active = job.phase != null && !job.finished
    val percent = findViewById<TextView>(R.id.jobPercent)
    percent.visibility = if (active || job.success) View.VISIBLE else View.GONE
    percent.text = "${job.percent}%"
    val bar = findViewById<ProgressBar>(R.id.jobBar)
    bar.visibility = if (active) View.VISIBLE else View.GONE
    bar.progress = job.percent
    val stage = findViewById<TextView>(R.id.jobStage)
    stage.visibility = if (job.success) View.GONE else View.VISIBLE
    stage.setText(when {
        job.cancelled -> R.string.status_cancelled
        job.finished -> R.string.status_failed
        stopping -> R.string.status_cancelling
        else -> job.phase?.labelRes ?: R.string.status_queued
    })
    if (output == null) return
    findViewById<View>(R.id.jobPlay).apply {
        visibility = View.VISIBLE
        contentDescription = context.getString(R.string.desc_play_item, output.name)
        setOnClickListener { play(output) }
    }
    findViewById<View>(R.id.jobShare).apply {
        visibility = View.VISIBLE
        contentDescription = context.getString(R.string.desc_share_item, output.name)
        setOnClickListener { share(listOf(output)) }
    }
    val allDeleted = output.inputUris.isNotEmpty() && output.inputUris.all { it in deletedOriginalUris }
    findViewById<View>(R.id.jobDelete).apply {
        visibility = if (output.inputUris.isEmpty()) View.GONE else View.VISIBLE
        isEnabled = !allDeleted
        alpha = if (allDeleted) 0.35f else 1f
        contentDescription = context.getString(R.string.desc_delete_original_item, output.name)
        setOnClickListener { if (!allDeleted) deleteOriginal(listOf(output)) }
    }
    bindReport(output, expanded = false)
}

internal fun View.bindReport(output: ProcessedOutput, expanded: Boolean) {
    val panel = findViewById<View>(R.id.reportPanel)
    panel.visibility = View.VISIBLE
    val heading = panel.findViewById<TextView>(R.id.reportHeading)
    val details = panel.findViewById<TextView>(R.id.reportDetails)
    val ms = output.report.elapsedMs
    val time = if (ms < 60_000) context.getString(R.string.proc_sec_fmt, ms / 1000.0)
        else context.getString(R.string.proc_min_sec_fmt, ms / 60000, ms / 1000 % 60)
    val label = context.getString(R.string.report_heading, time)
    details.text = context.describeReport(output)
    fun show(open: Boolean) {
        details.visibility = if (open) View.VISIBLE else View.GONE
        heading.text = context.getString(if (open) R.string.report_collapse else R.string.report_expand, label)
    }
    show(expanded)
    heading.setOnClickListener { show(details.visibility != View.VISIBLE) }
}

private fun Context.describeReport(output: ProcessedOutput): String = buildList<String> {
    val report = output.report
    val before = report.before
    val after = report.after
    if (before == null) {
        add(getString(if (report.mode == ProcessingMode.COMPRESS) R.string.report_compress else R.string.report_repair))
    } else {
        val label = if (report.pitchChanged) R.string.report_loudness_pitch else R.string.report_loudness
        add(when {
            after?.integrated == null -> getString(R.string.report_unknown)
            before.integrated == null -> getString(R.string.report_final, after.integrated)
            else -> getString(label, before.integrated, after.integrated)
        })
        if (before.range != null && after?.range != null) {
            add(getString(R.string.report_range, before.range, after.range))
        }
        if (report.pitchChanged) {
            val percent = report.shiftedPercent ?: 0
            add(if (percent == 0) getString(R.string.report_pitch_short)
                else getString(R.string.report_pitch, percent))
        }
    }
    if (report.compressed && report.originalBytes != null && report.outputBytes != null) {
        val origText = formatReadableBytes(report.originalBytes)
        val outText = formatReadableBytes(report.outputBytes)
        val saved = report.savedPercent
        add(
            if (saved != null && saved >= 1) getString(R.string.report_size_saved, origText, outText, saved)
            else getString(R.string.report_size_plain, origText, outText)
        )
    }
    add(when (report.location) {
        SaveLocation.CUSTOM -> getString(R.string.proc_saved_custom)
        SaveLocation.HIDDEN -> getString(R.string.proc_saved_hidden, ".响度均衡")
        SaveLocation.DEFAULT -> getString(if (output.isAudio) R.string.proc_saved_audio else R.string.proc_saved_video)
    })
}.joinToString("\n")

internal fun formatReadableBytes(bytes: Long): String {
    val gb = bytes / (1024.0 * 1024 * 1024)
    if (gb >= 1.0) return String.format(java.util.Locale.US, "%.1f GB", gb)
    val mb = bytes / (1024.0 * 1024)
    if (mb >= 10.0) return String.format(java.util.Locale.US, "%.0f MB", mb)
    if (mb >= 1.0) return String.format(java.util.Locale.US, "%.1f MB", mb)
    val kb = (bytes / 1024.0).coerceAtLeast(1.0)
    return String.format(java.util.Locale.US, "%.0f KB", kb)
}
