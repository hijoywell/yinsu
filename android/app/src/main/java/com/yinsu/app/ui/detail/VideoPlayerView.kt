package com.yinsu.app.ui.detail

import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.VolumeOff
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.MediaItem as Media3Item
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.mkv.MatroskaExtractor
import coil3.compose.AsyncImage
import com.yinsu.app.domain.model.MediaItem
import kotlinx.coroutines.delay

/**
 * 基于 Media3 ExoPlayer + FFmpeg 音频扩展 + SurfaceView 的视频播放器：
 * - 支持 4K HDR/Dolby Vision 硬件渲染（SurfaceView）
 * - 集成 Jellyfin FFmpeg 软解扩展，支持 MKV 常见 AC-3 / E-AC-3 / DTS / TrueHD 音轨
 * - 音频失败时自动降级静音重试，防止整部视频无法播放
 */
@OptIn(ExperimentalMaterial3Api::class)
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
internal fun VideoPlayerView(
    item: MediaItem,
    previewModel: Any,
    posterModel: Any,
    videoUrl: String,
    fallbackUrl: String?,
    authHeaders: Map<String, String>,
    active: Boolean,
    chrome: Boolean,
    onToggleChrome: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var currentUrl by remember(item.path, videoUrl) { mutableStateOf(videoUrl) }
    var usedFallback by remember(item.path, videoUrl) { mutableStateOf(false) }
    var disableAudioFallback by remember(item.path, videoUrl) { mutableStateOf(false) }
    var disableCueSeekFallback by remember(item.path, videoUrl) { mutableStateOf(false) }
    var retryKey by remember(item.path) { mutableIntStateOf(0) }

    var surfaceViewRef by remember { mutableStateOf<SurfaceView?>(null) }
    var playerRef by remember { mutableStateOf<ExoPlayer?>(null) }

    var prepared by remember(item.path, currentUrl, retryKey, disableAudioFallback, disableCueSeekFallback) { mutableStateOf(false) }
    var renderingStarted by remember(item.path, currentUrl, retryKey, disableAudioFallback, disableCueSeekFallback) { mutableStateOf(false) }
    var buffering by remember(item.path, currentUrl, retryKey, disableAudioFallback, disableCueSeekFallback) { mutableStateOf(false) }
    var playing by remember(item.path) { mutableStateOf(true) }
    var muted by remember { mutableStateOf(false) }
    var errorMessage by remember(item.path, currentUrl, retryKey, disableAudioFallback, disableCueSeekFallback) { mutableStateOf<String?>(null) }

    var durationMs by remember(item.path) {
        mutableStateOf(((item.durationSec ?: 0.0) * 1000).toLong().coerceAtLeast(0L))
    }
    var positionMs by remember(item.path) { mutableStateOf(0L) }
    var seeking by remember { mutableStateOf(false) }
    var seekPreviewMs by remember { mutableStateOf(0L) }

    var previewAspect by remember(item.path) { mutableStateOf<Float?>(null) }
    var posterAspect by remember(item.path) { mutableStateOf<Float?>(null) }
    var exoAspect by remember(item.path, currentUrl) { mutableStateOf<Float?>(null) }

    val uprightPosterAspect: Float? = posterAspect ?: previewAspect?.takeIf { kotlin.math.abs(it - 1f) > 0.08f }
    val displayAspect: Float = remember(exoAspect, uprightPosterAspect, item.width, item.height) {
        when {
            exoAspect != null -> exoAspect!!.coerceIn(0.2f, 5f)
            uprightPosterAspect != null -> uprightPosterAspect.coerceIn(0.2f, 5f)
            (item.width ?: 0) > 0 && (item.height ?: 0) > 0 ->
                (item.width!!.toFloat() / item.height!!.toFloat()).coerceIn(0.2f, 5f)
            else -> 16f / 9f
        }
    }

    DisposableEffect(active, currentUrl, retryKey, disableAudioFallback, disableCueSeekFallback, surfaceViewRef) {
        val sv = surfaceViewRef
        if (!active || sv == null) {
            sv?.visibility = View.GONE
            playerRef = null
            return@DisposableEffect onDispose {}
        }
        sv.visibility = View.VISIBLE

        val renderersFactory = DefaultRenderersFactory(context)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            .setEnableDecoderFallback(true)
        val trackSelector = DefaultTrackSelector(context).apply {
            if (disableAudioFallback) {
                parameters = buildUponParameters()
                    .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                    .build()
            }
        }
        val dataSourceFactory = if (currentUrl.startsWith("content://")) {
            SeekableContentDataSource.Factory(context)
        } else {
            val httpFactory = DefaultHttpDataSource.Factory().apply {
                if (authHeaders.isNotEmpty()) setDefaultRequestProperties(authHeaders)
            }
            DefaultDataSource.Factory(context, httpFactory)
        }
        val extractorsFactory = DefaultExtractorsFactory().apply {
            if (disableCueSeekFallback) {
                setMatroskaExtractorFlags(MatroskaExtractor.FLAG_DISABLE_SEEK_FOR_CUES)
            }
        }
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory)
        val player = ExoPlayer.Builder(context, renderersFactory)
            .setTrackSelector(trackSelector)
            .setMediaSourceFactory(mediaSourceFactory)
            .build()

        playerRef = player
        var released = false
        buffering = true
        errorMessage = null
        prepared = false
        renderingStarted = false

        val listener = object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    val rawW = videoSize.width * videoSize.pixelWidthHeightRatio
                    val rawH = videoSize.height.toFloat()
                    var ratio = rawW / rawH
                    val ref = uprightPosterAspect
                    if (ref != null && ((ref < 0.98f && ratio > 1.02f) || (ref > 1.02f && ratio < 0.98f))) {
                        ratio = 1f / ratio
                    }
                    exoAspect = ratio.coerceIn(0.2f, 5f)
                }
            }

            override fun onRenderedFirstFrame() {
                renderingStarted = true
                buffering = false
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_BUFFERING -> buffering = true
                    Player.STATE_READY -> {
                        prepared = true
                        buffering = false
                        if (player.duration > 0L) durationMs = player.duration
                    }
                    Player.STATE_ENDED -> {
                        playing = false
                        positionMs = durationMs
                        player.pause()
                        player.seekTo(0L)
                    }
                    Player.STATE_IDLE -> Unit
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (released) return
                val isAudioErr = error.errorCode in listOf(
                    PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
                    PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
                ) || (error.cause?.message?.contains("audio", ignoreCase = true) == true)

                when {
                    error.errorCode == PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE &&
                        !disableCueSeekFallback -> {
                        disableCueSeekFallback = true
                    }
                    isAudioErr && !disableAudioFallback -> {
                        disableAudioFallback = true
                    }
                    !usedFallback && fallbackUrl != null && currentUrl != fallbackUrl -> {
                        usedFallback = true
                        currentUrl = fallbackUrl
                    }
                    !disableAudioFallback && (error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ||
                        error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED) -> {
                        // 若是音轨解码导致初始化失败，尝试静音保画面播放一次
                        disableAudioFallback = true
                    }
                    else -> {
                        buffering = false
                        errorMessage = "无法播放 (${error.errorCodeName}) · 点击重试"
                        playing = false
                    }
                }
            }
        }

        player.addListener(listener)
        player.setVideoSurfaceView(sv)
        player.volume = if (muted) 0f else 1f
        player.setMediaItem(Media3Item.fromUri(currentUrl))
        player.playWhenReady = playing
        player.prepare()

        onDispose {
            released = true
            playerRef = null
            sv.visibility = View.GONE
            player.removeListener(listener)
            runCatching { player.clearVideoSurfaceView(sv) }
            runCatching { player.release() }
        }
    }

    LaunchedEffect(muted, playerRef) {
        playerRef?.volume = if (muted) 0f else 1f
    }

    LaunchedEffect(active, playing, prepared) {
        while (active && playing && prepared) {
            if (!seeking) {
                playerRef?.currentPosition?.let { pos ->
                    if (pos >= 0L) positionMs = pos
                }
            }
            delay(250)
        }
    }

    fun togglePlay() {
        val mp = playerRef
        if (errorMessage != null) {
            usedFallback = false
            disableAudioFallback = false
            disableCueSeekFallback = false
            currentUrl = videoUrl
            playing = true
            retryKey++
            return
        }
        if (mp == null) {
            playing = !playing
            return
        }
        if (playing) {
            mp.playWhenReady = false
            mp.pause()
            playing = false
        } else {
            if (durationMs > 0L && positionMs >= durationMs - 250L) {
                mp.seekTo(0L)
                positionMs = 0L
            }
            mp.playWhenReady = true
            mp.play()
            playing = true
        }
    }

    val tapInteraction = remember { MutableInteractionSource() }

    Box(
        modifier = modifier
            .fillMaxSize()
            .clickable(
                interactionSource = tapInteraction,
                indication = null,
                onClick = onToggleChrome,
            ),
        contentAlignment = Alignment.Center,
    ) {
        // 视频渲染层（SurfaceView，支持 4K HDR / 10bit / Dolby Vision）
        if (active) {
            BoxWithConstraints(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                val viewModifier = if (maxWidth / maxHeight > displayAspect) {
                    Modifier.fillMaxHeight().aspectRatio(displayAspect)
                } else {
                    Modifier.fillMaxWidth().aspectRatio(displayAspect)
                }
                AndroidView(
                    factory = { ctx ->
                        SurfaceView(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            )
                            surfaceViewRef = this
                        }
                    },
                    onRelease = { sv ->
                        sv.visibility = View.GONE
                        if (surfaceViewRef === sv) surfaceViewRef = null
                    },
                    modifier = viewModifier,
                )
            }
        }

        // 封面底图（未渲染出视频首帧或非当前页时覆盖在上方，避免黑屏闪烁）
        if (!active || !renderingStarted || errorMessage != null) {
            AsyncImage(
                model = previewModel,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                onSuccess = { state ->
                    val img = state.result.image
                    if (img.width > 0 && img.height > 0) {
                        previewAspect = img.width.toFloat() / img.height.toFloat()
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
            if (active) {
                AsyncImage(
                    model = posterModel,
                    contentDescription = item.name,
                    contentScale = ContentScale.Fit,
                    onSuccess = { state ->
                        val img = state.result.image
                        if (img.width > 0 && img.height > 0) {
                            posterAspect = img.width.toFloat() / img.height.toFloat()
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        // 缓冲指示 / 错误重试 / 中央播放按钮
        if (active && errorMessage != null) {
            Surface(
                onClick = ::togglePlay,
                shape = RoundedCornerShape(100.dp),
                color = Color(0xCC1E2024),
            ) {
                Text(
                    errorMessage!!,
                    color = Color.White,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
                )
            }
        } else if (active && buffering && playing) {
            CircularProgressIndicator(
                color = Color.White,
                strokeWidth = 2.5.dp,
                modifier = Modifier.size(34.dp),
            )
        } else if (chrome || !playing) {
            Surface(
                onClick = ::togglePlay,
                shape = CircleShape,
                color = Color(0x9916181C),
                modifier = Modifier.size(58.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = if (playing) "暂停" else "播放",
                        tint = Color.White,
                        modifier = Modifier.size(30.dp),
                    )
                }
            }
        }

        // 底部紧凑进度控制条（位于胶片条上方）
        AnimatedVisibility(
            visible = chrome && active && errorMessage == null,
            enter = fadeIn(tween(120)),
            exit = fadeOut(tween(150)),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(start = 14.dp, end = 14.dp, bottom = 128.dp),
        ) {
            val total = durationMs.coerceAtLeast(1L)
            val shownPos = if (seeking) seekPreviewMs else positionMs.coerceIn(0L, total)
            Surface(
                shape = RoundedCornerShape(100.dp),
                color = Color(0xB8181A1E),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = ::togglePlay, modifier = Modifier.size(34.dp)) {
                        Icon(
                            if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            contentDescription = if (playing) "暂停" else "播放",
                            tint = Color.White,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Text(
                        formatVideoTime(shownPos),
                        color = Color.White.copy(alpha = 0.9f),
                        fontSize = 11.sp,
                    )
                    Slider(
                        value = shownPos.toFloat() / total.toFloat(),
                        onValueChange = { frac ->
                            seeking = true
                            seekPreviewMs = (frac * total).toLong()
                        },
                        onValueChangeFinished = {
                            val target = seekPreviewMs
                            positionMs = target
                            seeking = false
                            playerRef?.seekTo(target)
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(28.dp)
                            .padding(horizontal = 6.dp),
                        thumb = {
                            Box(
                                Modifier
                                    .size(12.dp)
                                    .clip(CircleShape)
                                    .background(Color.White),
                            )
                        },
                        track = { sliderState ->
                            SliderDefaults.Track(
                                sliderState = sliderState,
                                modifier = Modifier.height(3.dp),
                                thumbTrackGapSize = 0.dp,
                                drawStopIndicator = null,
                                colors = SliderDefaults.colors(
                                    activeTrackColor = Color.White,
                                    inactiveTrackColor = Color.White.copy(alpha = 0.28f),
                                ),
                            )
                        },
                    )
                    Text(
                        formatVideoTime(durationMs),
                        color = Color.White.copy(alpha = 0.72f),
                        fontSize = 11.sp,
                    )
                    IconButton(onClick = { muted = !muted }, modifier = Modifier.size(34.dp)) {
                        Icon(
                            if (muted) Icons.AutoMirrored.Outlined.VolumeOff else Icons.AutoMirrored.Outlined.VolumeUp,
                            contentDescription = if (muted) "取消静音" else "静音",
                            tint = Color.White,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }
}

private fun formatVideoTime(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val sec = totalSec % 60L
    return if (h > 0L) "%d:%02d:%02d".format(h, m, sec) else "%02d:%02d".format(m, sec)
}
