package com.yinsu.app.ui.detail

import android.content.ContentResolver
import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.LruCache
import android.view.Surface
import android.view.TextureView
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.viewinterop.AndroidView
import com.yinsu.app.domain.model.MediaItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.InputStream
import kotlin.coroutines.coroutineContext

internal data class MotionPhotoSpec(
    val offset: Long,
    val length: Long,
)

private sealed interface MotionProbeCache {
    data object None : MotionProbeCache
    data class Found(val spec: MotionPhotoSpec) : MotionProbeCache
}

private val motionCache = LruCache<String, MotionProbeCache>(1024)
private val motionProbeDispatcher = Dispatchers.IO.limitedParallelism(3)

internal fun cachedMotionPhotoState(path: String): Boolean? = when (motionCache[path]) {
    is MotionProbeCache.Found -> true
    MotionProbeCache.None -> false
    null -> null
}

private val MOTION_FLAG_REGEX = Regex("""(?:GCamera:MotionPhoto|MotionPhoto)\s*=\s*["']1["']""")
private val MICRO_VIDEO_REGEX = Regex("""(?:GCamera:MicroVideo|MicroVideo)\s*=\s*["']1["']""")
private val MICRO_OFFSET_REGEX = Regex("""(?:GCamera:MicroVideoOffset|MicroVideoOffset)\s*=\s*["'](\d+)["']""")
private val ITEM_BLOCKS_REGEX = Regex("""<Container:Item\b([^>]*)/?>|<Container:Item\b([^>]*)>(.*?)</Container:Item>""", RegexOption.DOT_MATCHES_ALL)
private val SEMANTIC_MOTION_REGEX = Regex("""Item:Semantic\s*=\s*["']MotionPhoto["']|<Item:Semantic>\s*MotionPhoto\s*</Item:Semantic>""")
private val MIME_MP4_REGEX = Regex("""Item:Mime\s*=\s*["']video/mp4["']|<Item:Mime>\s*video/mp4\s*</Item:Mime>""")
private val ITEM_LENGTH_REGEX = Regex("""Item:Length\s*=\s*["'](\d+)["']|<Item:Length>\s*(\d+)\s*</Item:Length>""")

/**
 * 检测本地照片是否为实况/动态照片（Android MotionPhoto V2 / MicroVideo V1 / 尾部嵌入 MP4）。
 */
internal suspend fun detectMotionPhoto(context: Context, item: MediaItem): MotionPhotoSpec? {
    if (item.isVideo || !item.path.startsWith("content://")) return null
    motionCache[item.path]?.let { cached ->
        return (cached as? MotionProbeCache.Found)?.spec
    }

    val spec = withContext(motionProbeDispatcher) {
        val uri = Uri.parse(item.path)
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return@withContext null
        val resolver = context.contentResolver
        val sourceUri = if (Build.VERSION.SDK_INT >= 29) {
            runCatching { MediaStore.setRequireOriginal(uri) }.getOrDefault(uri)
        } else uri

        val fileSize = runCatching {
            resolver.openAssetFileDescriptor(sourceUri, "r")?.use { afd ->
                afd.length.takeIf { it > 0 }
            }
        }.getOrNull() ?: item.size.takeIf { it > 0 } ?: return@withContext null

        if (fileSize < 100_000L) return@withContext null

        // 1. 读取头部 192KB 解析 XMP（MotionPhoto V2 / MicroVideo V1）
        val headerText = runCatching {
            resolver.openInputStream(sourceUri)?.use { input ->
                val buf = readUpTo(input, 192 * 1024)
                String(buf, Charsets.ISO_8859_1)
            }
        }.getOrNull().orEmpty()

        parseXmpMotionLength(headerText, fileSize)?.let { length ->
            val offset = fileSize - length
            if (offset > 10_000L && length > 30_000L) {
                return@withContext MotionPhotoSpec(offset, length)
            }
        }

        // 2. 兼容部分厂商实况格式（如早期 OPPO OLive 未写标准 Length）：扫描尾部内嵌 MP4 ftyp 盒
        if (headerText.contains("OLive", ignoreCase = true) ||
            headerText.contains("oplus", ignoreCase = true) ||
            headerText.contains("MotionPhoto", ignoreCase = true) ||
            headerText.contains("LivePhoto", ignoreCase = true)
        ) {
            findEmbeddedMp4Offset(resolver, sourceUri, fileSize)?.let { offset ->
                val length = fileSize - offset
                if (offset > 10_000L && length > 30_000L) {
                    return@withContext MotionPhotoSpec(offset, length)
                }
            }
        }
        null
    }

    motionCache.put(item.path, if (spec != null) MotionProbeCache.Found(spec) else MotionProbeCache.None)
    return spec
}

private fun parseXmpMotionLength(xmp: String, fileSize: Long): Long? {
    if (xmp.isEmpty()) return null

    // MotionPhoto V2 (Container:Directory)
    if (MOTION_FLAG_REGEX.containsMatchIn(xmp) || xmp.contains("MotionPhoto")) {
        val matches = ITEM_BLOCKS_REGEX.findAll(xmp)
        for (m in matches) {
            val block = m.value
            if (SEMANTIC_MOTION_REGEX.containsMatchIn(block) || MIME_MP4_REGEX.containsMatchIn(block)) {
                val lenMatch = ITEM_LENGTH_REGEX.find(block)
                val lenStr = lenMatch?.groups?.get(1)?.value ?: lenMatch?.groups?.get(2)?.value
                val len = lenStr?.toLongOrNull()
                if (len != null && len in 30_000L until fileSize) {
                    return len
                }
            }
        }
    }

    // MicroVideo V1
    if (MICRO_VIDEO_REGEX.containsMatchIn(xmp)) {
        val offsetVal = MICRO_OFFSET_REGEX.find(xmp)?.groupValues?.getOrNull(1)?.toLongOrNull()
        if (offsetVal != null && offsetVal in 30_000L until fileSize) {
            return offsetVal
        }
    }

    return null
}

private suspend fun findEmbeddedMp4Offset(
    resolver: ContentResolver,
    uri: Uri,
    fileSize: Long,
): Long? = runCatching {
    // 大多数实况视频在 1MB~25MB 之间，扫描末尾最多 24MB 寻找标准 MP4 ftyp 魔数
    val scanStart = (fileSize - 24L * 1024 * 1024).coerceAtLeast(10_000L)
    resolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
        afd.createInputStream().use { input ->
            var skipped = 0L
            while (skipped < scanStart) {
                coroutineContext.ensureActive()
                val n = input.skip(scanStart - skipped)
                if (n <= 0) break
                skipped += n
            }
            val chunkSize = 64 * 1024
            val overlap = 16
            val buf = ByteArray(chunkSize + overlap)
            var carry = 0
            var pos = skipped
            while (true) {
                coroutineContext.ensureActive()
                val read = input.read(buf, carry, chunkSize)
                if (read <= 0) break
                val total = carry + read
                var i = 0
                while (i <= total - 12) {
                    // MP4 box: [4 bytes big-endian size 16..64]['f','t','y','p'][mp42|isom|iso2|mp41]
                    if (buf[i + 4] == 'f'.code.toByte() &&
                        buf[i + 5] == 't'.code.toByte() &&
                        buf[i + 6] == 'y'.code.toByte() &&
                        buf[i + 7] == 'p'.code.toByte()
                    ) {
                        val boxSize = ((buf[i].toInt() and 0xFF) shl 24) or
                            ((buf[i + 1].toInt() and 0xFF) shl 16) or
                            ((buf[i + 2].toInt() and 0xFF) shl 8) or
                            (buf[i + 3].toInt() and 0xFF)
                        if (boxSize in 16..64) {
                            val brand = String(buf, i + 8, 4, Charsets.US_ASCII)
                            if (brand == "mp42" || brand == "isom" || brand == "iso2" || brand == "mp41") {
                                return@runCatching pos - carry + i
                            }
                        }
                    }
                    i++
                }
                val nextCarry = minOf(overlap, total)
                pos += read
                System.arraycopy(buf, total - nextCarry, buf, 0, nextCarry)
                carry = nextCarry
            }
        }
    }
    null
}.getOrNull()

private fun readUpTo(input: InputStream, maxBytes: Int): ByteArray {
    val out = ByteArray(maxBytes)
    var total = 0
    while (total < maxBytes) {
        val n = input.read(out, total, maxBytes - total)
        if (n <= 0) break
        total += n
    }
    return if (total == maxBytes) out else out.copyOf(total)
}

/**
 * 在照片上方叠加播放实况嵌入视频（零拷贝直接从文件偏移量播放，播完自动回调收起）。
 */
@Composable
internal fun MotionPhotoPlayerOverlay(
    uriString: String,
    spec: MotionPhotoSpec,
    uprightAspect: Float?,
    fallbackWidth: Int?,
    fallbackHeight: Int?,
    muted: Boolean,
    onFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val latestOnFinished by rememberUpdatedState(onFinished)
    var renderingStarted by remember(uriString, spec) { mutableStateOf(false) }
    var rawVideoW by remember(uriString, spec) { mutableIntStateOf(fallbackWidth ?: 0) }
    var rawVideoH by remember(uriString, spec) { mutableIntStateOf(fallbackHeight ?: 0) }
    var knownRotation by remember(uriString, spec) { mutableIntStateOf(-1) }
    var surfaceRef by remember { mutableStateOf<Surface?>(null) }

    val displayAspect: Float = remember(uprightAspect, rawVideoW, rawVideoH, knownRotation, fallbackWidth, fallbackHeight) {
        when {
            uprightAspect != null && rawVideoW > 0 && rawVideoH > 0 -> {
                val minD = minOf(rawVideoW, rawVideoH).toFloat()
                val maxD = maxOf(rawVideoW, rawVideoH).toFloat()
                when {
                    uprightAspect < 0.98f -> (minD / maxD).coerceIn(0.2f, 5f)
                    uprightAspect > 1.02f -> (maxD / minD).coerceIn(0.2f, 5f)
                    else -> uprightAspect.coerceIn(0.2f, 5f)
                }
            }
            uprightAspect != null -> uprightAspect.coerceIn(0.2f, 5f)
            rawVideoW > 0 && rawVideoH > 0 -> {
                val fbW = fallbackWidth ?: 0
                val fbH = fallbackHeight ?: 0
                val isPortrait = if (fbW > 0 && fbH > 0 && fbW != fbH) {
                    fbW < fbH
                } else {
                    (knownRotation == 90 || knownRotation == 270) xor (rawVideoW < rawVideoH)
                }
                val minD = minOf(rawVideoW, rawVideoH).toFloat()
                val maxD = maxOf(rawVideoW, rawVideoH).toFloat()
                (if (isPortrait) minD / maxD else maxD / minD).coerceIn(0.2f, 5f)
            }
            else -> 3f / 4f
        }
    }

    LaunchedEffect(uriString, spec) {
        val meta = withContext(Dispatchers.IO) {
            val retriever = MediaMetadataRetriever()
            try {
                val uri = Uri.parse(uriString)
                val src = if (Build.VERSION.SDK_INT >= 29) {
                    runCatching { MediaStore.setRequireOriginal(uri) }.getOrDefault(uri)
                } else uri
                context.contentResolver.openAssetFileDescriptor(src, "r")?.use { afd ->
                    retriever.setDataSource(afd.fileDescriptor, spec.offset, spec.length)
                    val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: -1
                    val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                    val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                    Triple(rot, w, h)
                }
            } catch (_: Throwable) {
                null
            } finally {
                runCatching { retriever.release() }
            }
        }
        if (meta != null) {
            if (meta.first >= 0) knownRotation = meta.first
            if (meta.second > 0 && meta.third > 0) {
                rawVideoW = meta.second
                rawVideoH = meta.third
            }
        }
    }

    val alpha by animateFloatAsState(
        targetValue = if (renderingStarted) 1f else 0f,
        animationSpec = tween(140),
        label = "motionAlpha",
    )

    DisposableEffect(uriString, spec, muted, surfaceRef) {
        val surface = surfaceRef ?: return@DisposableEffect onDispose {}
        val player = MediaPlayer()
        val pfd = runCatching {
            val uri = Uri.parse(uriString)
            val src = if (Build.VERSION.SDK_INT >= 29) {
                runCatching { MediaStore.setRequireOriginal(uri) }.getOrDefault(uri)
            } else uri
            context.contentResolver.openFileDescriptor(src, "r")
        }.getOrNull()

        if (pfd == null) {
            runCatching { player.release() }
            latestOnFinished()
            return@DisposableEffect onDispose {}
        }

        var released = false
        try {
            player.setSurface(surface)
            player.setDataSource(pfd.fileDescriptor, spec.offset, spec.length)
            player.setOnVideoSizeChangedListener { _, w, h ->
                if (w > 0 && h > 0) {
                    rawVideoW = w
                    rawVideoH = h
                }
            }
            player.setOnInfoListener { _, what, _ ->
                if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                    renderingStarted = true
                }
                false
            }
            player.setOnPreparedListener { mp ->
                if (!released) {
                    if (mp.videoWidth > 0 && mp.videoHeight > 0) {
                        rawVideoW = mp.videoWidth
                        rawVideoH = mp.videoHeight
                    }
                    val volume = if (muted) 0f else 1f
                    mp.setVolume(volume, volume)
                    mp.start()
                }
            }
            player.setOnCompletionListener {
                latestOnFinished()
            }
            player.setOnErrorListener { _, _, _ ->
                latestOnFinished()
                true
            }
            player.prepareAsync()
        } catch (_: Throwable) {
            latestOnFinished()
        }

        onDispose {
            released = true
            runCatching { player.stop() }
            runCatching { player.release() }
            runCatching { pfd.close() }
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .graphicsLayer { this.alpha = alpha },
        contentAlignment = Alignment.Center,
    ) {
        val viewModifier = if (maxWidth / maxHeight > displayAspect) {
            Modifier.fillMaxHeight().aspectRatio(displayAspect)
        } else {
            Modifier.fillMaxWidth().aspectRatio(displayAspect)
        }

        AndroidView(
            factory = { ctx ->
                TextureView(ctx).apply {
                    layoutParams = android.view.ViewGroup.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    isOpaque = false
                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                            surfaceRef = Surface(st)
                        }

                        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {}

                        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                            val old = surfaceRef
                            surfaceRef = null
                            old?.release()
                            return true
                        }

                        override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                    }
                }
            },
            modifier = viewModifier,
        )
    }
}
