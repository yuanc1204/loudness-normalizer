package com.yc.loudnorm

import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.ViewModel

/**
 * 列表中的单个待处理媒体项。
 * 由 MainViewModel 持有，避免切语言或系统配置变化重建 Activity 时丢失文件、裁剪与封面。
 */
class PickedFile(val uri: Uri, var name: String, val isAudio: Boolean) {
    var inConcat = false
    var thumbnail: Bitmap? = null
    var thumbnailFailed = false
    var durationMs = 0L
    var sizeBytes = 0L
    var displayWidth = 0
    var displayHeight = 0
    var fps = 30f
    var metaLoaded = false
    var clipRanges: List<ClipRange>? = null
    var coverPositionMs: Long? = null
    var editRevision = 0
    var failedHint: String? = null
}

/** 跨配置变化（如应用内切换中英文、深浅色切换）保留已选文件列表与编辑状态。 */
class MainViewModel : ViewModel() {
    val picked = mutableListOf<PickedFile>()
    var completed: ProcessingService.ProcessingState? = null
    val deletedOriginalUris = mutableSetOf<String>()

    override fun onCleared() {
        picked.forEach { it.thumbnail?.recycle() }
        picked.clear()
        super.onCleared()
    }
}
