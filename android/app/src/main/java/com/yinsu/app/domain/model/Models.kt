package com.yinsu.app.domain.model

data class MediaItem(
    val path: String,
    val name: String,
    val size: Long,
    val modTime: Long?,
    val type: String,
    val width: Int? = null,
    val height: Int? = null,
    val durationSec: Double? = null,
    val bucket: String? = null,
    val galleryThumbnail: CloudGalleryThumbnail? = null,
) {
    val isVideo: Boolean get() = type.equals("video", true) || hasVideoExtension(name)

    val isImage: Boolean get() = !isVideo

    companion object {
        private val VIDEO_EXTS = setOf("mp4", "mov", "mkv", "webm", "m4v", "3gp", "ts", "h264")

        fun hasVideoExtension(pathOrName: String): Boolean {
            val ext = pathOrName.substringAfterLast('.', "").lowercase()
            return ext in VIDEO_EXTS
        }
    }
}

/** The endpoint that supplied the list owns its thumbnails; a failed tile never changes it. */
data class CloudGalleryThumbnail(val url: String, val legacy: Boolean) {
    fun forSize(size: Int): String = if (legacy) "$url&size=$size" else url
}

data class FileEntry(
    val path: String,
    val name: String,
    val isDir: Boolean,
    val size: Long,
    val modTime: Long?,
)

data class DeviceInfo(
    val version: String,
    val ssid: String,
    val gateway: String,
    val storageRoot: String,
    val storageSource: String,
    val diskTotal: Long,
    val diskUsed: Long,
    val diskFree: Long,
    val farFieldReady: Boolean,
)

data class StorageInfo(
    val current: String,
    val sdAvailable: Boolean,
    val emmcRoot: String,
    val sdRoot: String,
    val totalBytes: Long,
    val usedBytes: Long,
)

data class RecordingItem(
    val path: String,
    val name: String,
    val size: Long,
    val modTime: Long?,
)

enum class ConnectionPhase { Idle, Probing, Connected, Disconnected }

data class ConnectionState(
    val phase: ConnectionPhase = ConnectionPhase.Idle,
    val baseUrl: String = "http://192.168.4.1:8080",
    val deviceName: String? = null,
    val firmware: String? = null,
    val message: String? = null,
)
