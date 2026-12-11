package com.yinsu.app.ui.gallery

import com.yinsu.app.data.remote.GalleryEndpoint
import com.yinsu.app.domain.model.MediaItem
import com.yinsu.app.domain.repository.CloudMediaPage

internal enum class CloudGalleryLoad { First, Append }

internal data class CloudGalleryFailure(val message: String, val offline: Boolean = false) {
    companion object {
        val Offline = CloudGalleryFailure("请检查手机是否连接到设备热点", offline = true)
    }
}

/** Offset counts server rows, not unique grid items. A failed request never consumes rows. */
internal data class CloudGalleryPaging(
    val items: List<MediaItem> = emptyList(),
    val total: Int = 0,
    val nextOffset: Int = 0,
    val endpoint: GalleryEndpoint? = null,
    val loading: CloudGalleryLoad? = null,
    val firstError: CloudGalleryFailure? = null,
    val appendError: CloudGalleryFailure? = null,
) {
    val hasMore: Boolean get() = endpoint != null && nextOffset < total
    val canAutoAppend: Boolean get() = hasMore && loading == null && firstError == null && appendError == null

    fun begin(load: CloudGalleryLoad, retry: Boolean = false): CloudGalleryPaging? {
        if (loading != null) return null
        return when (load) {
            CloudGalleryLoad.First -> copy(loading = load, firstError = null, appendError = null)
            CloudGalleryLoad.Append -> if (hasMore && firstError == null && (retry || appendError == null)) {
                copy(loading = load, appendError = null)
            } else null
        }
    }

    fun succeed(page: CloudMediaPage): CloudGalleryPaging {
        val append = loading == CloudGalleryLoad.Append
        val seen = if (append) items.mapTo(HashSet(items.size)) { it.path } else HashSet()
        val newItems = page.items.filter { seen.add(it.path) }
        return copy(
            items = if (append) items + newItems else newItems,
            total = page.total,
            nextOffset = (page.offset.toLong() + page.items.size).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            endpoint = page.endpoint,
            loading = null,
            firstError = null,
            appendError = null,
        )
    }

    fun fail(failure: CloudGalleryFailure): CloudGalleryPaging = when (loading) {
        CloudGalleryLoad.First -> copy(loading = null, firstError = failure)
        CloudGalleryLoad.Append -> copy(loading = null, appendError = failure)
        null -> this
    }

    fun remove(path: String): CloudGalleryPaging {
        val updated = items.filterNot { it.path == path }
        if (updated.size == items.size) return this
        return copy(items = updated, total = (total - 1).coerceAtLeast(0))
    }
}
