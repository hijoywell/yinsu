package com.yinsu.app.data.local

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.util.Size
import androidx.core.graphics.get
import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.key.Keyer
import coil3.request.Options
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume

private val gridThumbnailDispatcher = Dispatchers.IO.limitedParallelism(4)

data class LocalThumb(
    val uriString: String,
    val isVideo: Boolean,
    val sizePx: Int = 360,
    val gridRequest: Boolean = false,
)

class LocalThumbKeyer : Keyer<LocalThumb> {
    override fun key(data: LocalThumb, options: Options): String =
        "local_thumb:${data.uriString}:${data.sizePx}"
}

class LocalThumbFetcher(
    private val context: Context,
    private val data: LocalThumb,
) : Fetcher {

    override suspend fun fetch(): FetchResult? = if (data.gridRequest) {
        withContext(gridThumbnailDispatcher) { loadThumbnail() }
    } else {
        loadThumbnail()
    }

    private suspend fun loadThumbnail(): FetchResult? {
        val uri = Uri.parse(data.uriString)
        val osThumb = if (Build.VERSION.SDK_INT >= 29) loadSystemThumbnail(uri) else null
        // Do not fall back to decoding originals for tiles that already scrolled off-screen.
        coroutineContext.ensureActive()

        // 部分电影/MKV 前几秒是黑屏，系统缩略图若全黑则跳过片头重新抽帧
        val bitmap: Bitmap? = if (osThumb != null && (!data.isVideo || !isNearlyBlack(osThumb))) {
            osThumb
        } else {
            fallbackDecode(uri) ?: osThumb
        }

        return bitmap?.let {
            ImageFetchResult(
                image = it.asImage(),
                isSampled = true,
                dataSource = DataSource.DISK,
            )
        }
    }

    @androidx.annotation.RequiresApi(29)
    private suspend fun loadSystemThumbnail(uri: Uri): Bitmap? = suspendCancellableCoroutine { continuation ->
        val signal = CancellationSignal()
        continuation.invokeOnCancellation { signal.cancel() }
        val bitmap = try {
            context.contentResolver.loadThumbnail(uri, Size(data.sizePx, data.sizePx), signal)
        } catch (_: OperationCanceledException) {
            null
        } catch (_: java.io.IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: SecurityException) {
            null
        }
        continuation.resume(bitmap)
    }

    private fun isNearlyBlack(bmp: Bitmap): Boolean {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return true
        var maxLuma = 0
        for (iy in 1..4) {
            val y = (h * iy / 5).coerceIn(0, h - 1)
            for (ix in 1..4) {
                val x = (w * ix / 5).coerceIn(0, w - 1)
                val px = bmp[x, y]
                val luma = (Color.red(px) * 30 + Color.green(px) * 59 + Color.blue(px) * 11) / 100
                if (luma > maxLuma) maxLuma = luma
                if (maxLuma >= 18) return false
            }
        }
        return true
    }

    private fun fallbackDecode(uri: Uri): Bitmap? {
        if (data.isVideo) {
            val retriever = MediaMetadataRetriever()
            return try {
                retriever.setDataSource(context, uri)
                val durMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                val candidatesUs = if (durMs > 2_000L) {
                    listOf(
                        minOf(120_000_000L, durMs * 50L),   // 5%，长片最多到 2 分钟处
                        minOf(300_000_000L, durMs * 150L),  // 15%
                        0L,
                    )
                } else {
                    listOf(0L)
                }
                var best: Bitmap? = null
                for (tUs in candidatesUs) {
                    val frame = if (Build.VERSION.SDK_INT >= 27) {
                        retriever.getScaledFrameAtTime(
                            tUs,
                            MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                            data.sizePx,
                            data.sizePx,
                        )
                    } else {
                        retriever.getFrameAtTime(tUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    }
                    if (frame != null) {
                        best = frame
                        if (!isNearlyBlack(frame)) break
                    }
                }
                best
            } catch (_: Throwable) {
                null
            } finally {
                runCatching { retriever.release() }
            }
        }
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
            var sample = 1
            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
            while (maxDim / (sample * 2) >= data.sizePx) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            }
        }.getOrNull()
    }

    class Factory(private val context: Context) : Fetcher.Factory<LocalThumb> {
        override fun create(data: LocalThumb, options: Options, imageLoader: ImageLoader): Fetcher =
            LocalThumbFetcher(context.applicationContext, data)
    }
}
