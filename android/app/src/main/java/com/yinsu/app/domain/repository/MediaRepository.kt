package com.yinsu.app.domain.repository

import android.net.Uri
import com.yinsu.app.data.local.LocalMediaStore
import com.yinsu.app.data.remote.ApiService
import com.yinsu.app.domain.model.MediaItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 统一媒体来源：本地（手机相册）与云端（板端）。
 */
@Singleton
class MediaRepository @Inject constructor(
    private val service: ApiService,
    private val local: LocalMediaStore,
) {

    /** 云端（板端） */
    suspend fun listCloud(type: String, offset: Int, limit: Int): Pair<List<MediaItem>, Int> {
        val dto = service.listMedia(type, offset, limit)
        return dto.items.map { it.toModel() } to dto.total
    }

    /** 本地（手机相册） */
    suspend fun listLocal(): List<MediaItem> = withContext(Dispatchers.IO) {
        val images = local.listImages()
        val videos = local.listVideos()
        (images + videos).sortedByDescending { it.modTime ?: 0L }
    }

    /** Search must never reconcile/prune against a partial MediaStore query. */
    suspend fun listLocalPhotosForSearch(): List<MediaItem> =
        local.listImages(requireComplete = true).sortedByDescending { it.modTime ?: 0L }

    fun cloudThumb(path: String, size: Int = 400) = service.thumbUrl(path, size)
    fun previewUrl(path: String) = service.videoPreviewUrl(path)
    fun downloadUrl(path: String) = service.downloadUrl(path)
    fun authHeaders(): Map<String, String> = service.authHeaders()

    /** 统一的缩略图模型：本地用 contentUri，云端用 URL */
    fun thumbModel(item: MediaItem): Any = if (item.path.startsWith("content://")) {
        Uri.parse(item.path)
    } else {
        cloudThumb(item.path)
    }

    fun fullModel(item: MediaItem): Any = if (item.path.startsWith("content://")) {
        Uri.parse(item.path)
    } else {
        downloadUrl(item.path)
    }

    private fun com.yinsu.app.data.remote.dto.MediaItemDto.toModel() = MediaItem(
        path = path,
        name = name.ifEmpty { path.substringAfterLast('/') },
        size = size,
        modTime = com.yinsu.app.data.remote.dto.TimeParser.toEpochSeconds(modTime),
        type = type.ifEmpty { if (MediaItem.hasVideoExtension(path)) "video" else "image" },
        width = width,
        height = height,
        durationSec = duration,
    )
}
