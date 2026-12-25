package com.yc.loudnorm

import android.Manifest
import android.app.RecoverableSecurityException
import android.content.ContentUris
import android.content.Context
import android.content.IntentSender
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import java.io.File

/** 尝试删除处理任务对应的原文件，兼容 SAF 文档、系统照片选择器、OEM 相册与 MediaStore 媒体库。 */
internal object OriginalFileDeleter {

    data class ResolvedTarget(
        val originalUriText: String,
        val originalUri: Uri,
        val mediaUri: Uri?,
        val filePath: String?,
        val isAudio: Boolean,
    )

    sealed class SingleResult {
        object Deleted : SingleResult()
        data class NeedsConsent(val intentSender: IntentSender) : SingleResult()
        data class Failed(val reason: String) : SingleResult()
    }

    /** 按待删文件类型申请最小必要媒体读取权限，避免删视频时额外弹出音频权限框。 */
    fun mediaReadPermissions(targets: List<ResolvedTarget>): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            buildList {
                if (targets.any { !it.isAudio }) add(Manifest.permission.READ_MEDIA_VIDEO)
                if (targets.any { it.isAudio }) add(Manifest.permission.READ_MEDIA_AUDIO)
                if (isEmpty()) {
                    add(Manifest.permission.READ_MEDIA_VIDEO)
                    add(Manifest.permission.READ_MEDIA_AUDIO)
                }
            }.toTypedArray()
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

    fun hasMediaReadPermission(context: Context, targets: List<ResolvedTarget>): Boolean =
        mediaReadPermissions(targets).all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }

    fun canUseDirectFileDelete(target: ResolvedTarget): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !Environment.isExternalStorageManager()) {
            return false
        }
        val path = target.filePath ?: return false
        val file = File(path)
        return file.exists() && file.isFile
    }

    /**
     * 解析单个输入 URI：提取真实本地路径，并归一化为类型化 MediaStore URI（Video/Audio/Images）。
     * createDeleteRequest 不接受 MediaStore.Files 通用 URI，因此这里绝不返回 file/ 集合地址。
     * 需在后台线程调用。
     */
    fun resolveTarget(context: Context, uriText: String, isAudio: Boolean): ResolvedTarget {
        val uri = Uri.parse(uriText)
        var filePath = extractFilePath(context, uri)
        val mediaUri = resolveTypedMediaUri(context, uri, filePath, isAudio)
        if (filePath == null && mediaUri != null) {
            filePath = queryDataPath(context, mediaUri)
        }
        return ResolvedTarget(uriText, uri, mediaUri, filePath, isAudio)
    }

    private fun resolveTypedMediaUri(
        context: Context,
        uri: Uri,
        filePath: String?,
        isAudio: Boolean,
    ): Uri? {
        if (uri.scheme == "content") {
            if (uri.authority == MediaStore.AUTHORITY) {
                normalizeToTypedMediaUri(context, uri, isAudio)?.let { return it }
            }
            if (DocumentsContract.isDocumentUri(context, uri)) {
                try {
                    MediaStore.getMediaUri(context, uri)
                        ?.let { normalizeToTypedMediaUri(context, it, isAudio) }
                        ?.let { return it }
                } catch (_: Exception) {
                }
                parseMediaDocument(context, uri, isAudio)?.let { return it }
            }
        }
        if (filePath != null) {
            findMediaByPath(context, filePath, isAudio)?.let { return it }
        }
        return findMediaByNameAndSize(context, uri, filePath, isAudio)
    }

    private fun normalizeToTypedMediaUri(context: Context, mediaUri: Uri, isAudio: Boolean): Uri? {
        if (mediaUri.authority != MediaStore.AUTHORITY) return null
        val segments = mediaUri.pathSegments
        val id = mediaUri.lastPathSegment?.toLongOrNull() ?: return null
        if (segments.any { it.startsWith("picker") }) {
            return findExistingById(context, id, isAudio)
        }
        if (segments.contains("video") || segments.contains("audio") || segments.contains("images")) {
            return mediaUri
        }
        if (segments.contains("file")) {
            return resolveTypedFromFilesUri(context, mediaUri, id, isAudio)
        }
        return findExistingById(context, id, isAudio)
    }

    private fun findExistingById(context: Context, id: Long, isAudio: Boolean): Uri? {
        for (collection in orderedMediaCollections(isAudio)) {
            try {
                context.contentResolver.query(
                    collection, arrayOf(MediaStore.MediaColumns._ID),
                    "${MediaStore.MediaColumns._ID}=?", arrayOf(id.toString()), null,
                )?.use { c ->
                    if (c.moveToFirst()) return ContentUris.withAppendedId(collection, id)
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun resolveTypedFromFilesUri(
        context: Context,
        filesUri: Uri,
        id: Long,
        isAudio: Boolean,
    ): Uri? {
        val mediaType = try {
            context.contentResolver.query(
                filesUri, arrayOf(MediaStore.Files.FileColumns.MEDIA_TYPE), null, null, null,
            )?.use { c -> if (c.moveToFirst()) c.getInt(0) else null }
        } catch (_: Exception) {
            null
        }
        val collection = when (mediaType) {
            MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            MediaStore.Files.FileColumns.MEDIA_TYPE_AUDIO -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            else -> return findExistingById(context, id, isAudio)
        }
        return ContentUris.withAppendedId(collection, id)
    }

    private fun parseMediaDocument(context: Context, uri: Uri, isAudio: Boolean): Uri? {
        if (uri.authority != "com.android.providers.media.documents") return null
        val docId = try {
            DocumentsContract.getDocumentId(uri)
        } catch (_: Exception) {
            return null
        }
        val split = docId.split(':')
        if (split.size != 2) return null
        val id = split[1].toLongOrNull() ?: return null
        return when (split[0]) {
            "video" -> ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
            "audio" -> ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
            "image" -> ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
            "document" -> findExistingById(context, id, isAudio)
            else -> null
        }
    }

    private fun extractFilePath(context: Context, uri: Uri): String? {
        if (uri.scheme == "file") {
            return normalizeStoragePath(uri.path)
        }
        if (DocumentsContract.isDocumentUri(context, uri) &&
            uri.authority == "com.android.externalstorage.documents"
        ) {
            val docId = try {
                DocumentsContract.getDocumentId(uri)
            } catch (_: Exception) {
                null
            }
            if (!docId.isNullOrBlank()) {
                val split = docId.split(':', limit = 2)
                if (split.size == 2 && split[1].isNotBlank()) {
                    val path = if (split[0].equals("primary", ignoreCase = true)) {
                        File(Environment.getExternalStorageDirectory(), split[1]).absolutePath
                    } else {
                        "/storage/${split[0]}/${split[1]}"
                    }
                    return normalizeStoragePath(path)
                }
            }
        }
        queryDataPath(context, uri)?.let { return it }
        return extractPathFromUriText(uri)
    }

    @Suppress("DEPRECATION")
    private fun queryDataPath(context: Context, uri: Uri): String? {
        val raw = try {
            context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        } catch (_: Exception) {
            null
        }
        return normalizeStoragePath(raw)
    }

    /** 部分 OEM 相册（如 MIUI Gallery）的 content URI 路径本身携带完整 /storage/emulated/0/... 路径。 */
    private fun extractPathFromUriText(uri: Uri): String? {
        val decoded = uri.path ?: return null
        val externalRoot = Environment.getExternalStorageDirectory().absolutePath
        for (marker in listOf("$externalRoot/", "/storage/emulated/", "/storage/", "/sdcard/")) {
            val idx = decoded.indexOf(marker)
            if (idx >= 0) {
                val candidate = normalizeStoragePath(decoded.substring(idx))
                if (candidate != null && File(candidate).exists()) return candidate
            }
        }
        return null
    }

    private fun normalizeStoragePath(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || !trimmed.startsWith("/")) return null
        val externalRoot = Environment.getExternalStorageDirectory().absolutePath
        return if (trimmed.startsWith("/sdcard/")) {
            externalRoot + trimmed.removePrefix("/sdcard")
        } else {
            trimmed
        }
    }

    @Suppress("DEPRECATION")
    private fun findMediaByPath(context: Context, filePath: String, isAudio: Boolean): Uri? {
        val collections = orderedMediaCollections(isAudio)
        val externalRoot = Environment.getExternalStorageDirectory().absolutePath
        val candidates = buildSet {
            add(filePath)
            if (filePath.startsWith("$externalRoot/")) {
                add("/sdcard/" + filePath.removePrefix("$externalRoot/"))
            }
        }
        for (collection in collections) {
            for (candidate in candidates) {
                try {
                    context.contentResolver.query(
                        collection, arrayOf(MediaStore.MediaColumns._ID),
                        "${MediaStore.MediaColumns.DATA}=?", arrayOf(candidate), null,
                    )?.use { c ->
                        if (c.moveToFirst()) return ContentUris.withAppendedId(collection, c.getLong(0))
                    }
                } catch (_: Exception) {
                }
            }
        }
        // 兜底按 RELATIVE_PATH + DISPLAY_NAME 精确匹配
        if (filePath.startsWith("$externalRoot/")) {
            val rel = filePath.removePrefix("$externalRoot/")
            val slash = rel.lastIndexOf('/')
            if (slash > 0) {
                val relDir = rel.substring(0, slash + 1)
                val displayName = rel.substring(slash + 1)
                for (collection in collections) {
                    try {
                        context.contentResolver.query(
                            collection, arrayOf(MediaStore.MediaColumns._ID),
                            "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?",
                            arrayOf(relDir, displayName), null,
                        )?.use { c ->
                            if (c.moveToFirst()) return ContentUris.withAppendedId(collection, c.getLong(0))
                        }
                    } catch (_: Exception) {
                    }
                }
            }
        }
        return null
    }

    /** 按文件名 + 字节数匹配，仅在结果唯一时采用，避免误删同名文件。 */
    private fun findMediaByNameAndSize(
        context: Context,
        uri: Uri,
        filePath: String?,
        isAudio: Boolean,
    ): Uri? {
        var name: String? = null
        var size = -1L
        try {
            context.contentResolver.query(
                uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null,
            )?.use { c ->
                if (c.moveToFirst()) {
                    name = c.getString(0)
                    if (!c.isNull(1)) size = c.getLong(1)
                }
            }
        } catch (_: Exception) {
        }
        if (name.isNullOrBlank()) {
            name = filePath?.substringAfterLast('/')
                ?: uri.lastPathSegment?.substringAfterLast('/')
        }
        if (size <= 0L) {
            size = try {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
            } catch (_: Exception) {
                -1L
            }
        }
        if (size <= 0L && filePath != null) {
            val f = File(filePath)
            if (f.exists() && f.isFile) size = f.length()
        }
        val targetName = name?.takeIf { it.isNotBlank() } ?: return null
        if (size <= 0L) return null
        val matches = mutableListOf<Uri>()
        for (collection in orderedMediaCollections(isAudio)) {
            try {
                context.contentResolver.query(
                    collection, arrayOf(MediaStore.MediaColumns._ID),
                    "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.SIZE}=?",
                    arrayOf(targetName, size.toString()), null,
                )?.use { c ->
                    while (c.moveToNext()) matches.add(ContentUris.withAppendedId(collection, c.getLong(0)))
                }
            } catch (_: Exception) {
            }
        }
        return matches.singleOrNull()
    }

    private fun orderedMediaCollections(isAudio: Boolean): List<Uri> = if (isAudio) {
        listOf(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
        )
    } else {
        listOf(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
        )
    }

    fun deleteDirect(context: Context, target: ResolvedTarget): SingleResult {
        val resolver = context.contentResolver
        var lastError: String? = null

        if (DocumentsContract.isDocumentUri(context, target.originalUri) &&
            target.originalUri.authority != "com.android.providers.media.documents"
        ) {
            try {
                if (DocumentsContract.deleteDocument(resolver, target.originalUri)) {
                    notifyGalleryRemoved(context, target.filePath)
                    return SingleResult.Deleted
                }
                lastError = "deleteDocument=false"
            } catch (e: RecoverableSecurityException) {
                return SingleResult.NeedsConsent(e.userAction.actionIntent.intentSender)
            } catch (e: Exception) {
                lastError = "deleteDocument:${e.javaClass.simpleName}:${e.message}"
            }
        }

        val deleteUri = target.mediaUri ?: target.originalUri
        try {
            if (resolver.delete(deleteUri, null, null) > 0) {
                notifyGalleryRemoved(context, target.filePath)
                return SingleResult.Deleted
            }
            lastError = "resolver.delete=0"
        } catch (e: RecoverableSecurityException) {
            return SingleResult.NeedsConsent(e.userAction.actionIntent.intentSender)
        } catch (e: Exception) {
            lastError = "resolver.delete:${e.javaClass.simpleName}:${e.message}"
        }

        if (canUseDirectFileDelete(target)) {
            val file = File(target.filePath!!)
            try {
                if (file.delete()) {
                    target.mediaUri?.let { runCatching { resolver.delete(it, null, null) } }
                    notifyGalleryRemoved(context, file.absolutePath)
                    return SingleResult.Deleted
                }
                lastError = "file.delete=false"
            } catch (e: Exception) {
                lastError = "file.delete:${e.javaClass.simpleName}:${e.message}"
            }
        }

        val summary = "authority=${target.originalUri.authority}, mediaUri=${target.mediaUri != null}, " +
            "filePath=${target.filePath != null}, error=${lastError ?: "unknown"}"
        return SingleResult.Failed(summary)
    }

    private fun notifyGalleryRemoved(context: Context, filePath: String?) {
        if (filePath.isNullOrBlank()) return
        try {
            MediaScannerConnection.scanFile(context, arrayOf(filePath), null, null)
        } catch (_: Exception) {
        }
    }

    fun createMediaStoreDeleteIntent(context: Context, mediaUris: List<Uri>): Pair<IntentSender?, String?> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || mediaUris.isEmpty()) return null to null
        return try {
            MediaStore.createDeleteRequest(context.contentResolver, mediaUris).intentSender to null
        } catch (e: Exception) {
            null to "createDeleteRequest:${e.javaClass.simpleName}:${e.message}"
        }
    }
}
