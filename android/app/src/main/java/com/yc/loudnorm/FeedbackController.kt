package com.yc.loudnorm

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import android.widget.CheckBox
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** 管理设置页底部的「反馈与建议」弹窗与提交状态。 */
class FeedbackController(
    private val activity: AppCompatActivity,
    private val uiContextProvider: () -> Context,
    private val recentLogProvider: () -> String,
) {
    private var activeDialog: AlertDialog? = null
    private var submitJob: Job? = null

    fun showDialog() {
        if (activity.isFinishing || activity.isDestroyed) return
        activeDialog?.dismiss()

        val ui = uiContextProvider()
        val view = LayoutInflater.from(ui).inflate(R.layout.dialog_feedback, null)
        val typeToggle = view.findViewById<MaterialButtonToggleGroup>(R.id.feedbackTypeToggle)
        val tilMessage = view.findViewById<TextInputLayout>(R.id.tilFeedbackMessage)
        val etMessage = view.findViewById<TextInputEditText>(R.id.etFeedbackMessage)
        val etContact = view.findViewById<TextInputEditText>(R.id.etFeedbackContact)
        val cbDiagnostics = view.findViewById<CheckBox>(R.id.cbAttachDiagnostics)
        val tvError = view.findViewById<TextView>(R.id.tvFeedbackError)

        fun buildPayload(): FeedbackClient.Payload {
            val category = when (typeToggle.checkedButtonId) {
                R.id.btnFeedbackFeature -> FeedbackClient.Category.FEATURE
                R.id.btnFeedbackOther -> FeedbackClient.Category.OTHER
                else -> FeedbackClient.Category.BUG
            }
            val attach = cbDiagnostics.isChecked
            return FeedbackClient.Payload(
                category = category,
                message = etMessage.text?.toString().orEmpty(),
                contact = etContact.text?.toString().orEmpty(),
                attachDiagnostics = attach,
                appVersion = FeedbackClient.currentAppVersion(activity),
                deviceInfo = FeedbackClient.currentDeviceInfo(),
                locale = if (AppLocale.isEnglish(ui)) "en" else "zh",
                recentLogs = if (attach) FeedbackClient.trimRecentLogs(recentLogProvider()) else "",
            )
        }

        val dialog = MaterialAlertDialogBuilder(ui)
            .setTitle(R.string.feedback_dialog_title)
            .setView(view)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setNeutralButton(R.string.feedback_open_github, null)
            .setPositiveButton(R.string.feedback_submit, null)
            .create()

        dialog.setOnShowListener {
            val btnSubmit = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            val btnCancel = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
            val btnGithub = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)

            fun setSubmitting(submitting: Boolean) {
                dialog.setCancelable(!submitting)
                btnSubmit.isEnabled = !submitting
                btnCancel.isEnabled = !submitting
                btnGithub.isEnabled = !submitting
                typeToggle.isEnabled = !submitting
                etMessage.isEnabled = !submitting
                etContact.isEnabled = !submitting
                cbDiagnostics.isEnabled = !submitting
                btnSubmit.text = ui.getString(
                    if (submitting) R.string.feedback_submitting else R.string.feedback_submit
                )
            }

            btnGithub.setOnClickListener {
                openInBrowser(FeedbackClient.buildGithubFallbackUrl(buildPayload()))
            }

            btnSubmit.setOnClickListener {
                tilMessage.error = null
                tvError.visibility = View.GONE

                val text = etMessage.text?.toString().orEmpty().trim()
                if (text.length < 5) {
                    tilMessage.error = ui.getString(R.string.feedback_err_too_short)
                    etMessage.requestFocus()
                    return@setOnClickListener
                }
                val cooldown = FeedbackClient.remainingCooldownSeconds(activity)
                if (cooldown > 0) {
                    tvError.text = ui.getString(R.string.feedback_err_cooldown, cooldown)
                    tvError.visibility = View.VISIBLE
                    return@setOnClickListener
                }

                val payload = buildPayload()
                setSubmitting(true)
                submitJob?.cancel()
                submitJob = activity.lifecycleScope.launch {
                    val result = FeedbackClient.submit(payload)
                    if (activity.isFinishing || activity.isDestroyed) return@launch
                    when (result) {
                        is FeedbackClient.SubmitResult.Success -> {
                            FeedbackClient.markSubmitted(activity)
                            dialog.dismiss()
                            val toastText = if (result.issueNumber != null) {
                                ui.getString(R.string.feedback_success_issue_toast, result.issueNumber)
                            } else {
                                ui.getString(R.string.feedback_success_toast)
                            }
                            Toast.makeText(ui, toastText, Toast.LENGTH_SHORT).show()
                        }
                        is FeedbackClient.SubmitResult.RateLimited -> {
                            setSubmitting(false)
                            tvError.text = ui.getString(R.string.feedback_failed_rate_limit)
                            tvError.visibility = View.VISIBLE
                        }
                        is FeedbackClient.SubmitResult.Failure -> {
                            setSubmitting(false)
                            tvError.text = ui.getString(R.string.feedback_failed_msg, result.reason)
                            tvError.visibility = View.VISIBLE
                        }
                    }
                }
            }
        }

        dialog.setOnDismissListener {
            submitJob?.cancel()
            if (activeDialog === dialog) activeDialog = null
        }
        activeDialog = dialog
        dialog.show()
    }

    fun dismiss() {
        submitJob?.cancel()
        activeDialog?.dismiss()
        activeDialog = null
    }

    private fun openInBrowser(url: String) {
        val ui = uiContextProvider()
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        try {
            activity.startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(ui, R.string.update_no_browser, Toast.LENGTH_SHORT).show()
        }
    }
}
