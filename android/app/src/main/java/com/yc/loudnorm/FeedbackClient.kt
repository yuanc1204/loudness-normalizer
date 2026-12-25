package com.yc.loudnorm

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * 通过现有 Cloudflare Worker 提交应用内反馈，由 Worker 转发至 GitHub Issues（Token 仅存服务端）。
 */
object FeedbackClient {
    const val FEEDBACK_URL = "https://update.yuanc.dpdns.org/feedback"
    const val GITHUB_NEW_ISSUE_URL =
        "https://github.com/yuanc1204/loudness-normalizer/issues/new"
    private const val USER_AGENT = "loudness-normalizer-android"
    private const val PREFS_NAME = "user_settings"
    private const val KEY_LAST_SUBMIT_MS = "last_feedback_submit_ms"
    private const val COOLDOWN_MS = 30_000L
    private const val MAX_MESSAGE_CHARS = 1500
    private const val MAX_CONTACT_CHARS = 100
    private const val MAX_LOG_CHARS = 4000

    enum class Category(val apiValue: String) {
        BUG("bug"),
        FEATURE("feature"),
        OTHER("other"),
    }

    data class Payload(
        val category: Category,
        val message: String,
        val contact: String,
        val attachDiagnostics: Boolean,
        val appVersion: String,
        val deviceInfo: String,
        val locale: String,
        val recentLogs: String,
    )

    sealed class SubmitResult {
        data class Success(val issueNumber: Int? = null) : SubmitResult()
        object RateLimited : SubmitResult()
        data class Failure(val reason: String) : SubmitResult()
    }

    fun remainingCooldownSeconds(context: Context, nowMs: Long = System.currentTimeMillis()): Int {
        val last = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_LAST_SUBMIT_MS, 0L)
        val remaining = COOLDOWN_MS - (nowMs - last)
        return if (remaining > 0L) ((remaining + 999L) / 1000L).toInt() else 0
    }

    fun markSubmitted(context: Context, nowMs: Long = System.currentTimeMillis()) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_SUBMIT_MS, nowMs)
            .apply()
    }

    @Suppress("DEPRECATION")
    fun currentAppVersion(context: Context): String = try {
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            pm.getPackageInfo(context.packageName, 0)
        }
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
        else info.versionCode.toLong()
        "v${info.versionName} ($code)"
    } catch (_: Exception) {
        "unknown"
    }

    fun currentDeviceInfo(): String {
        val brand = Build.MANUFACTURER.orEmpty().trim()
        val model = Build.MODEL.orEmpty().trim()
        val deviceName = if (model.startsWith(brand, ignoreCase = true)) model else "$brand $model".trim()
        return "$deviceName (Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT})"
    }

    fun trimRecentLogs(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.length <= MAX_LOG_CHARS) return trimmed
        return "…\n" + trimmed.takeLast(MAX_LOG_CHARS)
    }

    fun buildGithubFallbackUrl(payload: Payload): String {
        val body = buildString {
            append(payload.message.trim())
            if (payload.attachDiagnostics) {
                append("\n\n---\n")
                append("- App: ${payload.appVersion}\n")
                append("- Device: ${payload.deviceInfo}\n")
                if (payload.recentLogs.isNotBlank()) {
                    append("\n```\n")
                    append(payload.recentLogs.takeLast(1200))
                    append("\n```\n")
                }
            }
        }
        val label = when (payload.category) {
            Category.BUG -> "bug"
            Category.FEATURE -> "enhancement"
            Category.OTHER -> "question"
        }
        val encodedBody = URLEncoder.encode(body, "UTF-8").replace("+", "%20")
        return "$GITHUB_NEW_ISSUE_URL?labels=$label&body=$encodedBody"
    }

    suspend fun submit(payload: Payload): SubmitResult = withContext(Dispatchers.IO) {
        val json = JSONObject().apply {
            put("category", payload.category.apiValue)
            put("message", payload.message.trim().take(MAX_MESSAGE_CHARS))
            val contact = payload.contact.trim().take(MAX_CONTACT_CHARS)
            if (contact.isNotEmpty()) put("contact", contact)
            put("locale", payload.locale)
            if (payload.attachDiagnostics) {
                put("appVersion", payload.appVersion)
                put("device", payload.deviceInfo)
                if (payload.recentLogs.isNotBlank()) {
                    put("logs", trimRecentLogs(payload.recentLogs))
                }
            }
        }
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        val conn = (URL(FEEDBACK_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10_000
            readTimeout = 15_000
            doOutput = true
            setFixedLengthStreamingMode(bytes.size)
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
        }
        try {
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val bodyText = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code == 429) return@withContext SubmitResult.RateLimited
            val parsed = runCatching { JSONObject(bodyText) }.getOrNull()
            if (code in 200..299 && parsed?.optBoolean("ok", true) != false) {
                val issueNum = parsed?.optInt("issueNumber", -1)?.takeIf { it > 0 }
                return@withContext SubmitResult.Success(issueNum)
            }
            val serverErr = parsed?.optString("error", "").orEmpty().trim()
            SubmitResult.Failure(serverErr.ifEmpty { "HTTP $code" })
        } catch (e: IOException) {
            SubmitResult.Failure(e.message ?: e.javaClass.simpleName)
        } catch (e: Exception) {
            SubmitResult.Failure(e.message ?: e.javaClass.simpleName)
        } finally {
            conn.disconnect()
        }
    }
}
