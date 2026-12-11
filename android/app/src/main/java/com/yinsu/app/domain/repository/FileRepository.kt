package com.yinsu.app.domain.repository

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.yinsu.app.data.remote.ApiService
import com.yinsu.app.domain.model.FileEntry
import com.yinsu.app.domain.model.RecordingItem
import com.yinsu.app.domain.model.StorageInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class FileRepository @Inject constructor(
    private val service: ApiService,
    private val client: com.yinsu.app.data.remote.ApiClient,
    @ApplicationContext private val context: Context,
) {

    suspend fun list(path: String): List<FileEntry> = withContext(Dispatchers.IO) {
        service.listFiles(path).entries.map {
            FileEntry(
                path = it.path,
                name = it.name,
                isDir = it.isDir,
                size = it.size,
                modTime = com.yinsu.app.data.remote.dto.TimeParser.toEpochSeconds(it.modTime),
            )
        }.sortedWith(compareByDescending<FileEntry> { it.isDir }.thenBy { it.name.lowercase() })
    }

    suspend fun mkdir(path: String) = withContext(Dispatchers.IO) { service.mkdir(path) }

    suspend fun delete(path: String) = withContext(Dispatchers.IO) { service.deletePath(path) }

    suspend fun storage(): StorageInfo = withContext(Dispatchers.IO) {
        val s = service.storageInfo()
        StorageInfo(
            current = s.current,
            sdAvailable = s.sdAvailable,
            emmcRoot = s.emmcRoot,
            sdRoot = s.sdRoot,
            totalBytes = s.totalBytes,
            usedBytes = s.usedBytes,
        )
    }

    suspend fun setStorage(target: String) = withContext(Dispatchers.IO) { service.setStorage(target) }

    suspend fun recordings(): List<RecordingItem> = withContext(Dispatchers.IO) {
        runCatching {
            service.listFiles("/recordings").entries
                .filter { !it.isDir && it.name.lowercase().endsWith(".wav") }
                .map {
                    RecordingItem(
                        it.path, it.name, it.size,
                        com.yinsu.app.data.remote.dto.TimeParser.toEpochSeconds(it.modTime),
                    )
                }
                .sortedByDescending { it.modTime ?: 0L }
        }.getOrDefault(emptyList())
    }

    /**
     * 下载到相册（图片/视频），其他类型存到 Download。
     * onProgress: (received, total)
     */
    suspend fun download(
        remotePath: String,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): Uri = withContext(Dispatchers.IO) {
        val url = service.downloadUrl(remotePath)
        val req = Request.Builder().url(url).get().build()
        val resp = client.transferClientRef.newCall(req).execute()
        if (!resp.isSuccessful) throw IOException("下载失败: HTTP ${resp.code}")
        val body = resp.body ?: throw IOException("下载失败: 空响应")
        val total = body.contentLength()
        val name = remotePath.substringAfterLast('/')
        val lower = name.lowercase()
        val mime = when {
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".mp4") -> "video/mp4"
            lower.endsWith(".mov") -> "video/quicktime"
            lower.endsWith(".wav") -> "audio/wav"
            else -> "application/octet-stream"
        }
        val isMedia = mime.startsWith("image/") || mime.startsWith("video/")

        val resolver = context.contentResolver
        val collection = when {
            mime.startsWith("image/") && Build.VERSION.SDK_INT >= 29 ->
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            mime.startsWith("video/") && Build.VERSION.SDK_INT >= 29 ->
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            mime.startsWith("image/") -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            mime.startsWith("video/") -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else -> null
        }

        if (collection != null && isMedia) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                if (Build.VERSION.SDK_INT >= 29) {
                    put(MediaStore.MediaColumns.RELATIVE_PATH,
                        if (mime.startsWith("image/")) Environment.DIRECTORY_PICTURES
                        else Environment.DIRECTORY_MOVIES)
                }
            }
            val uri = resolver.insert(collection, values)
                ?: throw IOException("无法创建媒体文件")
            resolver.openOutputStream(uri)?.use { out ->
                body.byteStream().use { input ->
                    val buf = ByteArray(64 * 1024)
                    var received = 0L
                    var last = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        received += n
                        if (received - last > 512 * 1024) {
                            last = received
                            onProgress(received, total)
                        }
                    }
                    onProgress(received, total)
                }
            }
            uri
        } else {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "Yinsu",
            ).apply { mkdirs() }
            val file = File(dir, name)
            file.outputStream().use { out ->
                body.byteStream().use { input ->
                    val buf = ByteArray(64 * 1024)
                    var received = 0L
                    var last = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        received += n
                        if (received - last > 512 * 1024) {
                            last = received
                            onProgress(received, total)
                        }
                    }
                    onProgress(received, total)
                }
            }
            Uri.fromFile(file)
        }
    }

    suspend fun upload(
        dirPath: String,
        file: File,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ) = withContext(Dispatchers.IO) {
        uploadStream(
            dirPath = dirPath,
            name = file.name,
            size = file.length(),
            open = { file.inputStream() },
            onProgress = onProgress,
        )
    }

    /**
     * 流式上传，避免 SAF / 媒体库文件先落一份临时副本。
     * size 未知时传 -1，服务端仍可通过 chunked 方式接收。
     */
    suspend fun uploadStream(
        dirPath: String,
        name: String,
        size: Long,
        open: () -> InputStream,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ) = withContext(Dispatchers.IO) {
        var temp: File? = null
        try {
            // 长度未知时先落一份缓存，避免服务端需要处理 chunked 上传。
            val length: Long
            val opener: () -> InputStream
            if (size >= 0) {
                length = size
                opener = open
            } else {
                val cached = File.createTempFile("yinsu_upload_", ".tmp", context.cacheDir)
                temp = cached
                open().use { input -> cached.outputStream().use { input.copyTo(it) } }
                length = cached.length()
                opener = { cached.inputStream() }
            }
            val body = StreamRequestBody(length, mimeForName(name).toMediaType(), opener, onProgress)
            val multipart = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("file", name, body)
                .build()
            client.postFormTransfer("/api/v1/files/upload", mapOf("path" to dirPath), multipart)
        } finally {
            temp?.delete()
        }
        Unit
    }

    /** 下载远端文件到调用方提供的输出流（本机 SAF 文件、临时文件等）。 */
    suspend fun downloadTo(
        remotePath: String,
        output: OutputStream,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): Long = withContext(Dispatchers.IO) {
        val url = service.downloadUrl(remotePath)
        val req = Request.Builder().url(url).get().build()
        val resp = client.transferClientRef.newCall(req).execute()
        if (!resp.isSuccessful) throw IOException("下载失败: HTTP ${resp.code}")
        val body = resp.body ?: throw IOException("下载失败: 空响应")
        val total = body.contentLength()
        output.use { out ->
            body.byteStream().use { input ->
                val buf = ByteArray(64 * 1024)
                var received = 0L
                var last = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    received += n
                    if (received - last > 512 * 1024) {
                        last = received
                        onProgress(received, total)
                    }
                }
                out.flush()
                onProgress(received, total)
                received
            }
        }
    }

    fun mimeForName(name: String): String {
        val lower = name.lowercase()
        return when {
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".webp") -> "image/webp"
            lower.endsWith(".heic") || lower.endsWith(".heif") -> "image/heic"
            lower.endsWith(".gif") -> "image/gif"
            lower.endsWith(".mp4") -> "video/mp4"
            lower.endsWith(".mov") -> "video/quicktime"
            lower.endsWith(".mkv") -> "video/x-matroska"
            lower.endsWith(".wav") -> "audio/wav"
            lower.endsWith(".mp3") -> "audio/mpeg"
            lower.endsWith(".m4a") -> "audio/mp4"
            lower.endsWith(".txt") -> "text/plain"
            lower.endsWith(".json") -> "application/json"
            lower.endsWith(".pdf") -> "application/pdf"
            else -> "application/octet-stream"
        }
    }

    private class StreamRequestBody(
        private val size: Long,
        private val contentType: okhttp3.MediaType,
        private val open: () -> InputStream,
        private val onProgress: (Long, Long) -> Unit,
    ) : RequestBody() {
        override fun contentType() = contentType
        override fun contentLength() = size

        override fun writeTo(sink: BufferedSink) {
            var written = 0L
            var last = 0L
            open().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    sink.write(buf, 0, n)
                    written += n
                    if (written - last > 512 * 1024) {
                        last = written
                        onProgress(written, size)
                    }
                }
            }
            onProgress(written, size)
        }
    }
}
