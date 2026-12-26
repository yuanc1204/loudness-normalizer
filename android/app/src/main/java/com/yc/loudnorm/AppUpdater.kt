package com.yc.loudnorm

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import kotlin.coroutines.coroutineContext

/**
 * 应用内检查更新与 APK 下载逻辑。
 * 主线路优先走自定义 Cloudflare Worker 域名（国内直连），失败后回退 GitHub Releases。
 */
object AppUpdater {
    const val PRIMARY_LATEST_URL = "https://update.yuanc.dpdns.org/latest"
    const val FALLBACK_LATEST_URL =
        "https://api.github.com/repos/yuanc1204/loudness-normalizer/releases/latest"
    const val RELEASES_PAGE_URL =
        "https://github.com/yuanc1204/loudness-normalizer/releases/latest"
    private const val GITHUB_DOWNLOAD_BASE =
        "https://github.com/yuanc1204/loudness-normalizer/releases/download"
    private const val USER_AGENT = "loudness-normalizer-android"

    private const val PREFS_NAME = "user_settings"
    const val KEY_AUTO_CHECK = "auto_check_update"
    private const val KEY_LAST_CHECK_MS = "last_update_check_ms"
    private const val KEY_IGNORED_VERSION = "ignored_update_version"
    private const val UPDATES_DIR = "updates"

    data class ReleaseInfo(
        val tagName: String,
        val version: String,
        val title: String,
        val body: String,
        val htmlUrl: String,
        val apkName: String?,
        val apkSizeBytes: Long,
        val apkSha256: String?,
        val downloadUrls: List<String>,
    )

    fun isAutoCheckEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_CHECK, true)

    fun setAutoCheckEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_CHECK, enabled)
            .apply()
    }

    fun shouldAutoCheck(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): Boolean {
        if (!isAutoCheckEnabled(context)) return false
        val last = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_LAST_CHECK_MS, 0L)
        return shouldAutoCheckForTimestamps(last, nowMs, zone)
    }

    /** 按本地时区自然日（0 点刷新）判断是否需要执行今日自动检查。 */
    internal fun shouldAutoCheckForTimestamps(
        lastCheckedMs: Long,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Boolean {
        if (lastCheckedMs <= 0L) return true
        val lastDate = Instant.ofEpochMilli(lastCheckedMs).atZone(zone).toLocalDate()
        val nowDate = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        return nowDate != lastDate
    }

    fun markChecked(context: Context, nowMs: Long = System.currentTimeMillis()) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_CHECK_MS, nowMs)
            .apply()
    }

    fun isVersionIgnored(context: Context, version: String): Boolean {
        val ignored = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_IGNORED_VERSION, null)
        return !ignored.isNullOrBlank() && normalizeVersion(ignored) == normalizeVersion(version)
    }

    fun ignoreVersion(context: Context, version: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_IGNORED_VERSION, normalizeVersion(version))
            .apply()
    }

    @Suppress("DEPRECATION")
    fun currentVersionName(context: Context): String = try {
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            pm.getPackageInfo(context.packageName, 0)
        }
        info.versionName.orEmpty()
    } catch (_: Exception) {
        ""
    }

    /** 清理缓存目录中的历史安装包和未完成临时文件。 */
    fun cleanupOldUpdates(context: Context) {
        val dir = File(context.cacheDir, UPDATES_DIR)
        if (!dir.exists()) return
        dir.listFiles()?.forEach { file ->
            runCatching { file.delete() }
        }
    }

    /** 规范化版本号：去掉前导 v/V 和 -test 等后缀，例如 "v2.18.7-test" -> "2.18.7"。 */
    fun normalizeVersion(raw: String): String {
        val trimmed = raw.trim().removePrefix("v").removePrefix("V")
        return trimmed.substringBefore('-').substringBefore('+').trim()
    }

    /** 语义化版本号比较：仅当 remote 严格高于 current 时返回 true。 */
    fun isNewerVersion(remote: String, current: String): Boolean {
        val remoteParts = parseVersionParts(remote)
        val currentParts = parseVersionParts(current)
        if (remoteParts.isEmpty() || currentParts.isEmpty()) return false
        val maxLen = maxOf(remoteParts.size, currentParts.size)
        for (i in 0 until maxLen) {
            val r = remoteParts.getOrElse(i) { 0 }
            val c = currentParts.getOrElse(i) { 0 }
            if (r != c) return r > c
        }
        return false
    }

    private fun parseVersionParts(raw: String): List<Int> {
        val normalized = normalizeVersion(raw)
        if (normalized.isEmpty()) return emptyList()
        val parts = normalized.split('.')
        val numbers = mutableListOf<Int>()
        for (part in parts) {
            val value = part.toIntOrNull() ?: return emptyList()
            numbers.add(value)
        }
        return numbers
    }

    /** 解析 Worker `/latest` 或 GitHub `releases/latest` 返回的 JSON。 */
    fun parseReleaseJson(jsonText: String): ReleaseInfo? {
        val obj = runCatching { JSONObject(jsonText) }.getOrNull() ?: return null
        val tagName = obj.optString("tag_name", "").trim()
        val version = normalizeVersion(tagName)
        if (tagName.isEmpty() || version.isEmpty()) return null

        val title = obj.optString("name", "").trim().ifEmpty { tagName }
        val body = obj.optString("body", "")
        val htmlUrl = obj.optString("html_url", "").trim().ifEmpty { RELEASES_PAGE_URL }

        var apkName: String? = null
        var apkSize = 0L
        var apkSha256: String? = null
        var primaryDownloadUrl: String? = null

        val assets = obj.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name", "").trim()
                if (!name.endsWith(".apk", ignoreCase = true)) continue
                apkName = name
                apkSize = asset.optLong("size", 0L).coerceAtLeast(0L)
                val digest = asset.optString("digest", "").trim()
                if (digest.startsWith("sha256:", ignoreCase = true)) {
                    val hex = digest.substringAfter(':').trim().lowercase()
                    if (hex.length == 64 && hex.all { it in '0'..'9' || it in 'a'..'f' }) {
                        apkSha256 = hex
                    }
                }
                val url = asset.optString("browser_download_url", "").trim()
                if (url.startsWith("https://") || url.startsWith("http://")) {
                    primaryDownloadUrl = url
                }
                break
            }
        }

        val downloadUrls = LinkedHashSet<String>()
        if (!primaryDownloadUrl.isNullOrBlank()) {
            downloadUrls.add(primaryDownloadUrl)
        }
        if (!apkName.isNullOrBlank()) {
            val encodedTag = URLEncoder.encode(tagName, "UTF-8").replace("+", "%20")
            val encodedName = URLEncoder.encode(apkName, "UTF-8").replace("+", "%20")
            downloadUrls.add("$GITHUB_DOWNLOAD_BASE/$encodedTag/$encodedName")
        }

        return ReleaseInfo(
            tagName = tagName,
            version = version,
            title = title,
            body = body,
            htmlUrl = htmlUrl,
            apkName = apkName,
            apkSizeBytes = apkSize,
            apkSha256 = apkSha256,
            downloadUrls = downloadUrls.toList(),
        )
    }

    /** 按当前应用语言截取对应的中文或英文更新日志，并整理为适合弹窗阅读的纯文本。 */
    fun formatReleaseNotes(rawBody: String, english: Boolean): String {
        if (rawBody.isBlank()) return ""
        val normalized = rawBody.replace("\r\n", "\n").replace('\r', '\n')
        val section = extractLanguageSection(normalized, english) ?: normalized
        return cleanMarkdownText(section)
    }

    private fun extractLanguageSection(text: String, english: Boolean): String? {
        val lines = text.lines()
        val zhIndex = lines.indexOfFirst { it.trim().matches(Regex("^##\\s*中文\\s*$")) }
        val enIndex = lines.indexOfFirst { it.trim().matches(Regex("^##\\s*English\\s*$", RegexOption.IGNORE_CASE)) }
        if (zhIndex < 0 && enIndex < 0) return null

        val targetIndex = if (english) enIndex else zhIndex
        if (targetIndex < 0) return null

        val endIndex = ((targetIndex + 1) until lines.size)
            .firstOrNull { lines[it].trim().startsWith("## ") }
            ?: lines.size
        return lines.subList(targetIndex + 1, endIndex).joinToString("\n").trim()
    }

    private fun cleanMarkdownText(text: String): String {
        var result = text
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
        // 处理 Atom 源里 <li><p> 产生的 "- \n正文" 断行
        result = result.replace(Regex("(?m)^[-*]\\s*\\n+\\s*"), "• ")
        result = result.replace(Regex("(?m)^[-*]\\s+"), "• ")
        result = result.replace(Regex("(?m)^#{1,6}\\s+"), "")
        result = result.replace(Regex("\\*\\*(.+?)\\*\\*"), "$1")
        result = result.replace(Regex("`([^`]+)`"), "$1")
        // 应用内更新面向已安装用户，去掉面向首次下载者的「安装 / Installation」说明段
        result = result.lines()
            .filterNot { line ->
                line.trim().matches(Regex("^(安装|Installation)(?:[\\s\\u3000]|[：:—–-]).*", RegexOption.IGNORE_CASE))
            }
            .joinToString("\n")
        result = result.replace(Regex("\\n{3,}"), "\n\n")
        return result.trim()
    }

    suspend fun fetchLatestRelease(): Result<ReleaseInfo> = withContext(Dispatchers.IO) {
        val urls = listOf(PRIMARY_LATEST_URL, FALLBACK_LATEST_URL)
        var lastError: Exception? = null
        for (url in urls) {
            coroutineContext.ensureActive()
            try {
                val body = httpGetText(url)
                val parsed = parseReleaseJson(body)
                if (parsed != null) return@withContext Result.success(parsed)
                lastError = IOException("Invalid release metadata from $url")
            } catch (e: Exception) {
                lastError = e
            }
        }
        Result.failure(lastError ?: IOException("Failed to check updates"))
    }

    suspend fun downloadApk(
        context: Context,
        release: ReleaseInfo,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        if (release.downloadUrls.isEmpty()) {
            return@withContext Result.failure(IOException("No APK download URL available"))
        }

        val updatesDir = File(context.cacheDir, UPDATES_DIR).apply { mkdirs() }
        cleanupOldUpdates(context)

        val safeName = (release.apkName ?: "${release.tagName}.apk")
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
        val targetFile = File(updatesDir, safeName)
        val partFile = File(updatesDir, "$safeName.part")

        var lastError: Exception? = null
        for (downloadUrl in release.downloadUrls) {
            coroutineContext.ensureActive()
            runCatching { partFile.delete() }
            try {
                downloadSingleFile(
                    downloadUrl = downloadUrl,
                    destination = partFile,
                    fallbackTotalBytes = release.apkSizeBytes,
                    expectedSha256 = release.apkSha256,
                    onProgress = onProgress,
                )
                if (targetFile.exists()) targetFile.delete()
                if (!partFile.renameTo(targetFile)) {
                    partFile.copyTo(targetFile, overwrite = true)
                    partFile.delete()
                }
                return@withContext Result.success(targetFile)
            } catch (e: Exception) {
                runCatching { partFile.delete() }
                if (e is kotlinx.coroutines.CancellationException) throw e
                lastError = e
            }
        }
        Result.failure(lastError ?: IOException("APK download failed"))
    }

    private fun httpGetText(urlText: String): String {
        val conn = (URL(urlText).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8_000
            readTimeout = 10_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "application/json")
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("HTTP $code")
            }
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun downloadSingleFile(
        downloadUrl: String,
        destination: File,
        fallbackTotalBytes: Long,
        expectedSha256: String?,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ) {
        val conn = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("HTTP $code")
            }
            val headerLength = conn.contentLengthLong
            val totalBytes = if (headerLength > 0L) headerLength else fallbackTotalBytes
            val digest = if (expectedSha256 != null) MessageDigest.getInstance("SHA-256") else null
            var downloaded = 0L
            var lastNotifyMs = 0L

            onProgress(0L, totalBytes)
            conn.inputStream.use { input ->
                FileOutputStream(destination).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        digest?.update(buffer, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastNotifyMs >= 80L || (totalBytes > 0L && downloaded >= totalBytes)) {
                            lastNotifyMs = now
                            onProgress(downloaded, totalBytes)
                        }
                    }
                    output.flush()
                }
            }
            if (downloaded <= 0L) {
                throw IOException("Downloaded APK is empty")
            }
            if (digest != null && expectedSha256 != null) {
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actual.equals(expectedSha256, ignoreCase = true)) {
                    throw IOException("SHA-256 checksum mismatch")
                }
            }
            onProgress(downloaded, if (totalBytes > 0L) totalBytes else downloaded)
        } finally {
            conn.disconnect()
        }
    }
}
