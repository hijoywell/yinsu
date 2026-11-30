package com.yinsu.app.data.local

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import com.yinsu.app.domain.model.MediaItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 读取手机本地相册（MediaStore）。
 * 用于「本地」分页；「云端」来自板端 /api/v1/media。
 */
@Singleton
class LocalMediaStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    suspend fun listImages(requireComplete: Boolean = false): List<MediaItem> = withContext(Dispatchers.IO) {
        query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, isVideo = false, requireComplete = requireComplete)
    }

    suspend fun listVideos(): List<MediaItem> = withContext(Dispatchers.IO) {
        query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, isVideo = true)
    }

    private fun query(uri: Uri, isVideo: Boolean, requireComplete: Boolean = false): List<MediaItem> {
        val hasOrientationCol = !isVideo || android.os.Build.VERSION.SDK_INT >= 29
        val projection = buildList {
            add(MediaStore.MediaColumns._ID)
            add(MediaStore.MediaColumns.DISPLAY_NAME)
            add(MediaStore.MediaColumns.SIZE)
            add(MediaStore.MediaColumns.DATE_ADDED)
            add(MediaStore.MediaColumns.DATE_TAKEN)
            add(MediaStore.MediaColumns.WIDTH)
            add(MediaStore.MediaColumns.HEIGHT)
            add(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
            if (hasOrientationCol) add("orientation")
            if (isVideo) add(MediaStore.Video.Media.DURATION)
        }.toTypedArray()
        val out = mutableListOf<MediaItem>()
        runCatching {
            val cursor = context.contentResolver.query(
                uri,
                projection,
                null,
                null,
                "${MediaStore.MediaColumns.DATE_ADDED} DESC",
            )
            check(!requireComplete || cursor != null) { "MediaStore returned no photo cursor" }
            cursor?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                val dateCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
                val takenCol = c.getColumnIndex(MediaStore.MediaColumns.DATE_TAKEN)
                val wCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.WIDTH)
                val hCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.HEIGHT)
                val bucketCol = c.getColumnIndex(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
                val oriCol = if (hasOrientationCol) c.getColumnIndex("orientation") else -1
                val durCol = if (isVideo) c.getColumnIndex(MediaStore.Video.Media.DURATION) else -1
                while (c.moveToNext()) {
                    val id = c.getLong(idCol)
                    val contentUri = ContentUris.withAppendedId(uri, id)
                    val rawW = c.getInt(wCol).takeIf { it > 0 }
                    val rawH = c.getInt(hCol).takeIf { it > 0 }
                    val ori = if (oriCol >= 0) c.getInt(oriCol) else 0
                    val rotated = ori == 90 || ori == 270
                    val durationSec = if (durCol >= 0) {
                        c.getLong(durCol).takeIf { it > 0L }?.div(1000.0)
                    } else null
                    val name = c.getString(nameCol) ?: "IMG_$id"
                    val bucket = if (bucketCol >= 0) c.getString(bucketCol)?.takeIf { it.isNotBlank() } else null
                    out += MediaItem(
                        path = contentUri.toString(),
                        name = name,
                        size = c.getLong(sizeCol),
                        // 日期优先级：拍摄时间(DATE_TAKEN,毫秒) → 文件名时间戳 → 加入时间(DATE_ADDED,秒)。
                        modTime = resolveModTime(c, takenCol, dateCol, name),
                        type = if (isVideo) "video" else "image",
                        width = if (rotated) rawH else rawW,
                        height = if (rotated) rawW else rawH,
                        durationSec = durationSec,
                        bucket = bucket,
                    )
                }
            }
        }.onFailure { if (requireComplete || it is kotlinx.coroutines.CancellationException) throw it }
        return out
    }

    /** 解析照片/视频日期的三级回退：拍摄时间 → 文件名时间戳 → 加入时间。 */
    private fun resolveModTime(c: android.database.Cursor, takenCol: Int, dateCol: Int, name: String): Long? {
        val takenMs = if (takenCol >= 0) c.getLong(takenCol) else 0L
        if (takenMs > 0L) return takenMs / 1000L
        parseFileNameTime(name)?.let { return it }
        return c.getLong(dateCol)
    }

    private fun parseFileNameTime(name: String): Long? {
        // 微信相机 / 微信导出：13 位毫秒时间戳
        Regex("""(?:wx_camera_|mmexport)(\d{13})""").find(name)?.groupValues?.get(1)?.toLongOrNull()?.let { return it / 1000L }
        // 常见相机/截图命名：IMG_/VID_/PXL_/Screenshot_ 后跟 YYYYMMDD
        Regex("""(?:IMG|VID|PXL|Screenshot|SAVE)[_-](\d{8})""").find(name)?.groupValues?.get(1)?.let { ymd ->
            val year = ymd.substring(0, 4).toInt()
            val month = ymd.substring(4, 6).toInt()
            val day = ymd.substring(6, 8).toInt()
            if (year in 1970..2100 && month in 1..12 && day in 1..31) {
                return LocalDate.of(year, month, day).atStartOfDay(ZoneId.systemDefault()).toEpochSecond()
            }
        }
        return null
    }
}
