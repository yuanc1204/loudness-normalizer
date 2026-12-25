package com.yc.loudnorm

import android.Manifest
import android.app.RecoverableSecurityException
import android.content.ContentUris
import android.content.Context
import android.content.IntentSender
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat

/** 尝试删除处理任务对应的原文件，兼容 SAF 文档、系统照片选择器与 MediaStore 媒体库权限模型。 */
internal object OriginalFileDeleter {

    sealed class SingleResult {
        object Deleted : SingleResult()
        data class NeedsConsent(val intentSender: IntentSender) : SingleResult()
        object Failed : SingleResult()
    }

    /** 读取其他应用（相机、相册）媒体所需的权限；只用于定位原文件对应的媒体库条目。 */
    fun mediaReadPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_AUDIO)
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

    fun hasMediaReadPermission(context: Context): Boolean = mediaReadPermissions().all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * 把任意来源的输入 URI 归一化为 MediaStore 条目，供系统删除确认弹窗使用。
     * 依次尝试：媒体库 URI、照片选择器 URI、文档 URI、文件路径匹配、文件名与大小匹配。
     * 需在后台线程调用。
     */
    fun resolveMediaStoreUri(context: Context, uri: Uri): Uri? {
        if (uri.scheme != "content") return null
        if (uri.authority == MediaStore.AUTHORITY) {
            val segments = uri.pathSegments
            // 系统照片选择器返回只读 URI（content://media/picker/...），末段即本地媒体库 ID。
            if (segments.any { it.startsWith("picker") }) {
                val id = uri.lastPathSegment?.toLongOrNull() ?: return null
                return ContentUris.withAppendedId(collectionFor(context, uri), id)
            }
            return uri
        }
        if (DocumentsContract.isDocumentUri(context, uri)) {
            try {
                MediaStore.getMediaUri(context, uri)?.let { return it }
            } catch (_: Exception) {
            }
            parseMediaDocument(uri)?.let { return it }
        }
        findByDataPath(context, uri)?.let { return it }
        return findByNameAndSize(context, uri)
    }

    private fun collectionFor(context: Context, uri: Uri): Uri {
        val type = try {
            context.contentResolver.getType(uri)
        } catch (_: Exception) {
            null
        }.orEmpty()
        return when {
            type.startsWith("video/") -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            type.startsWith("audio/") -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            type.startsWith("image/") -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            else -> MediaStore.Files.getContentUri("external")
        }
    }

    private fun parseMediaDocument(uri: Uri): Uri? {
        if (uri.authority != "com.android.providers.media.documents") return null
        val docId = try {
            DocumentsContract.getDocumentId(uri)
        } catch (_: Exception) {
            return null
        }
        val split = docId.split(':')
        if (split.size != 2) return null
        val id = split[1].toLongOrNull() ?: return null
        val base = when (split[0]) {
            "video" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            "audio" -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            "image" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            "document" -> MediaStore.Files.getContentUri("external")
            else -> return null
        }
        return ContentUris.withAppendedId(base, id)
    }

    /** 部分相册或文件管理器会暴露 _data 绝对路径，按路径精确匹配媒体库条目。 */
    @Suppress("DEPRECATION")
    private fun findByDataPath(context: Context, uri: Uri): Uri? {
        val path = try {
            context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        } catch (_: Exception) {
            null
        }
        if (path.isNullOrBlank() || !path.startsWith("/")) return null
        val files = MediaStore.Files.getContentUri("external")
        return try {
            context.contentResolver.query(
                files, arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.DATA}=?", arrayOf(path), null,
            )?.use { c ->
                if (c.count == 1 && c.moveToFirst()) ContentUris.withAppendedId(files, c.getLong(0)) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    /** 最后按文件名 + 字节数匹配，仅在结果唯一时采用，避免误删同名文件。 */
    private fun findByNameAndSize(context: Context, uri: Uri): Uri? {
        val (name, size) = try {
            context.contentResolver.query(
                uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null,
            )?.use { c ->
                if (!c.moveToFirst()) return null
                val n = c.getString(0)
                val s = if (c.isNull(1)) -1L else c.getLong(1)
                n to s
            } ?: return null
        } catch (_: Exception) {
            return null
        }
        if (name.isNullOrBlank() || size <= 0L) return null
        val matches = mutableListOf<Uri>()
        for (collection in listOf(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
        )) {
            try {
                context.contentResolver.query(
                    collection, arrayOf(MediaStore.MediaColumns._ID),
                    "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.SIZE}=?",
                    arrayOf(name, size.toString()), null,
                )?.use { c ->
                    while (c.moveToNext()) matches.add(ContentUris.withAppendedId(collection, c.getLong(0)))
                }
            } catch (_: Exception) {
            }
        }
        return matches.singleOrNull()
    }

    fun deleteDirect(context: Context, uri: Uri): SingleResult {
        val resolver = context.contentResolver
        return try {
            val ok = if (DocumentsContract.isDocumentUri(context, uri)) {
                DocumentsContract.deleteDocument(resolver, uri)
            } else {
                resolver.delete(uri, null, null) > 0
            }
            if (ok) SingleResult.Deleted else SingleResult.Failed
        } catch (e: RecoverableSecurityException) {
            SingleResult.NeedsConsent(e.userAction.actionIntent.intentSender)
        } catch (_: Exception) {
            SingleResult.Failed
        }
    }

    fun createMediaStoreDeleteIntent(context: Context, mediaUris: List<Uri>): IntentSender? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || mediaUris.isEmpty()) return null
        return try {
            MediaStore.createDeleteRequest(context.contentResolver, mediaUris).intentSender
        } catch (_: Exception) {
            null
        }
    }
}
