package com.yinsu.app.ui.gallery

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yinsu.app.domain.model.MediaItem
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.roundToInt

private data class GridLayoutIndex(
    val yOffsets: FloatArray,
    val dates: List<String>,
    val totalHeightPx: Float,
)

/**
 * 图库右侧快速滚动滑块：
 * - 正常滚动网格时浮现右侧胶囊滑块
 * - 按住并拖动滑块时，左侧显示当前位置照片对应的日期气泡
 */
@Composable
fun GalleryFastScroller(
    gridState: LazyGridState,
    groups: List<Pair<String?, List<MediaItem>>>,
    columns: Int = 3,
    spacing: Dp = 3.dp,
    headerHeight: Dp = 34.dp,
    topClearance: Dp = 8.dp,
    bottomClearance: Dp = 74.dp,
    gridTopPadding: Dp = 4.dp,
    gridBottomPadding: Dp = bottomClearance,
    modifier: Modifier = Modifier,
    itemsAreRows: Boolean = false,
) {
    val cs = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val isDark = cs.surface.let { 0.299f * it.red + 0.587f * it.green + 0.114f * it.blue } < 0.5f

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val viewportWidthPx = with(density) { maxWidth.toPx() }
        val viewportHeightPx = with(density) { maxHeight.toPx() }
        val topMarginPx = with(density) { topClearance.toPx() }
        val bottomMarginPx = with(density) { bottomClearance.toPx() }
        val thumbHeightPx = with(density) { 48.dp.toPx() }

        val layoutIndex = remember(groups, columns, spacing, headerHeight, viewportWidthPx, gridTopPadding, gridBottomPadding, itemsAreRows) {
            buildGridLayoutIndex(
                groups = groups,
                columns = columns.coerceAtLeast(1),
                viewportWidthPx = viewportWidthPx,
                horizontalPaddingPx = with(density) { 3.dp.toPx() },
                spacingPx = with(density) { spacing.toPx() },
                topPaddingPx = with(density) { gridTopPadding.toPx() },
                bottomPaddingPx = with(density) { gridBottomPadding.toPx() },
                headerHeightPx = with(density) { headerHeight.toPx() },
                itemsAreRows = itemsAreRows,
            )
        }

        val maxScrollPx = (layoutIndex.totalHeightPx - viewportHeightPx).coerceAtLeast(1f)
        val isScrollable by remember(gridState) {
            derivedStateOf { gridState.canScrollForward || gridState.canScrollBackward }
        }

        val scrollFractionState = remember(gridState, layoutIndex, maxScrollPx) {
            derivedStateOf {
                if (!gridState.canScrollBackward) return@derivedStateOf 0f
                if (!gridState.canScrollForward) return@derivedStateOf 1f
                val idx = gridState.firstVisibleItemIndex.coerceIn(0, (layoutIndex.yOffsets.size - 1).coerceAtLeast(0))
                val baseY = layoutIndex.yOffsets.getOrElse(idx) { 0f }
                val currentY = baseY + gridState.firstVisibleItemScrollOffset
                (currentY / maxScrollPx).coerceIn(0f, 1f)
            }
        }

        var isDragging by remember { mutableStateOf(false) }
        var dragFraction by remember { mutableFloatStateOf(0f) }
        val activeFractionState = remember(layoutIndex, maxScrollPx) {
            derivedStateOf { if (isDragging) dragFraction else scrollFractionState.value }
        }

        val trackTravelPx = (viewportHeightPx - topMarginPx - bottomMarginPx - thumbHeightPx).coerceAtLeast(1f)

        // 拖动时同步滚动网格
        LaunchedEffect(isDragging, layoutIndex, maxScrollPx) {
            if (!isDragging) return@LaunchedEffect
            snapshotFlow { dragFraction }
                .collectLatest { frac ->
                    if (layoutIndex.yOffsets.isEmpty()) return@collectLatest
                    val targetY = frac * maxScrollPx
                    val (idx, offset) = findItemAtY(layoutIndex.yOffsets, targetY)
                    gridState.scrollToItem(idx, offset)
                }
        }

        // 滚动或拖动时显示，停止后延迟 1.4 秒隐藏
        var showThumb by remember { mutableStateOf(false) }
        val scrolling = gridState.isScrollInProgress
        LaunchedEffect(scrolling, isDragging, isScrollable) {
            if (!isScrollable) {
                showThumb = false
                return@LaunchedEffect
            }
            if (scrolling || isDragging) {
                showThumb = true
            } else if (showThumb) {
                delay(1_400)
                showThumb = false
            }
        }

        // 仅在拖动时读取日期，避免普通滚动触发任何重组
        val activeDateLabelState = remember(layoutIndex, trackTravelPx, maxScrollPx) {
            derivedStateOf {
                if (layoutIndex.dates.isEmpty()) return@derivedStateOf ""
                val sampleY = activeFractionState.value * (maxScrollPx + trackTravelPx)
                val (idx, _) = findItemAtY(layoutIndex.yOffsets, sampleY)
                layoutIndex.dates.getOrElse(idx) { "" }
            }
        }

        val pillBg = if (isDark) cs.surfaceContainerHighest.copy(alpha = 0.72f) else Color.White.copy(alpha = 0.72f)
        val pillFg = if (isDark) Color(0xFFF2F5F3) else Color(0xFF181D1B)
        val pillBorder = BorderStroke(
            0.8.dp,
            if (isDark) cs.outlineVariant.copy(alpha = 0.45f) else Color.White.copy(alpha = 0.75f),
        )
        val bubbleShape = RoundedCornerShape(100.dp)
        val thumbShape = RoundedCornerShape(24.dp)

        AnimatedVisibility(
            visible = showThumb && isScrollable && layoutIndex.yOffsets.isNotEmpty(),
            enter = fadeIn(tween(150)),
            exit = fadeOut(tween(300)),
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .offset {
                            val y = topMarginPx + activeFractionState.value * trackTravelPx
                            IntOffset(0, y.roundToInt())
                        }
                        .padding(end = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AnimatedVisibility(
                        visible = isDragging,
                        enter = fadeIn(tween(120)) + scaleIn(initialScale = 0.92f, animationSpec = tween(120)),
                        exit = fadeOut(tween(150)),
                    ) {
                        val dateText = activeDateLabelState.value
                        if (dateText.isNotEmpty()) {
                            Box(
                                modifier = Modifier
                                    .padding(end = 10.dp)
                                    .shadow(
                                        elevation = 4.dp,
                                        shape = bubbleShape,
                                        clip = false,
                                        ambientColor = Color.Black.copy(alpha = 0.08f),
                                        spotColor = Color.Black.copy(alpha = 0.14f),
                                    )
                                    .clip(bubbleShape)
                                    .background(pillBg)
                                    .border(pillBorder, bubbleShape),
                            ) {
                                Text(
                                    text = dateText,
                                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = pillFg,
                                    maxLines = 1,
                                )
                            }
                        }
                    }

                    // 右侧胶囊拖动按钮
                    Box(
                        modifier = Modifier
                            .width(42.dp)
                            .height(52.dp)
                            .pointerInput(trackTravelPx, activeFractionState) {
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    down.consume()
                                    dragFraction = activeFractionState.value
                                    isDragging = true
                                    try {
                                        var pointerId = down.id
                                        while (true) {
                                            val event = awaitPointerEvent()
                                            val change = event.changes.firstOrNull { it.id == pointerId }
                                                ?: event.changes.firstOrNull()
                                                ?: break
                                            if (!change.pressed) break
                                            val dy = change.positionChange().y
                                            if (dy != 0f) {
                                                change.consume()
                                                dragFraction = (dragFraction + dy / trackTravelPx).coerceIn(0f, 1f)
                                            }
                                            pointerId = change.id
                                        }
                                    } finally {
                                        isDragging = false
                                    }
                                }
                            },
                        contentAlignment = Alignment.CenterEnd,
                    ) {
                        Box(
                            modifier = Modifier
                                .width(34.dp)
                                .height(48.dp)
                                .shadow(
                                    elevation = 4.dp,
                                    shape = thumbShape,
                                    clip = false,
                                    ambientColor = Color.Black.copy(alpha = 0.08f),
                                    spotColor = Color.Black.copy(alpha = 0.14f),
                                )
                                .clip(thumbShape)
                                .background(pillBg)
                                .border(pillBorder, thumbShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            DoubleArrowIcon(color = pillFg)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DoubleArrowIcon(color: Color) {
    Canvas(modifier = Modifier.size(14.dp, 18.dp)) {
        val cx = size.width / 2f
        val cy = size.height / 2f
        val halfW = size.width * 0.34f
        val triH = size.height * 0.24f
        val gap = size.height * 0.14f

        val up = Path().apply {
            moveTo(cx, cy - gap - triH)
            lineTo(cx - halfW, cy - gap)
            lineTo(cx + halfW, cy - gap)
            close()
        }
        val down = Path().apply {
            moveTo(cx, cy + gap + triH)
            lineTo(cx - halfW, cy + gap)
            lineTo(cx + halfW, cy + gap)
            close()
        }
        drawPath(up, color)
        drawPath(down, color)
    }
}

private fun buildGridLayoutIndex(
    groups: List<Pair<String?, List<MediaItem>>>,
    columns: Int,
    viewportWidthPx: Float,
    horizontalPaddingPx: Float,
    spacingPx: Float,
    topPaddingPx: Float,
    bottomPaddingPx: Float,
    headerHeightPx: Float,
    itemsAreRows: Boolean,
): GridLayoutIndex {
    if (groups.isEmpty()) return GridLayoutIndex(FloatArray(0), emptyList(), 0f)

    val cellSize = ((viewportWidthPx - horizontalPaddingPx * 2f - spacingPx * (columns - 1)) / columns).coerceAtLeast(1f)
    val yList = mutableListOf<Float>()
    val dates = mutableListOf<String>()
    var y = topPaddingPx
    var firstRow = true

    groups.forEach { (label, list) ->
        val dateText = label ?: "未知日期"
        if (label != null) {
            if (!firstRow) y += spacingPx
            firstRow = false
            yList += y
            dates += dateText
            y += headerHeightPx
        }
        list.forEachIndexed { index, _ ->
            if (index % columns == 0) {
                if (!firstRow) y += spacingPx
                firstRow = false
            }
            if (!itemsAreRows || index % columns == 0) {
                yList += y
                dates += dateText
            }
            if (index % columns == columns - 1 || index == list.lastIndex) {
                y += cellSize
            }
        }
    }
    val totalHeight = y + bottomPaddingPx
    return GridLayoutIndex(yList.toFloatArray(), dates, totalHeight)
}

private fun findItemAtY(yOffsets: FloatArray, targetY: Float): Pair<Int, Int> {
    if (yOffsets.isEmpty()) return 0 to 0
    val clamped = targetY.coerceAtLeast(0f)
    var lo = 0
    var hi = yOffsets.lastIndex
    var best = 0
    while (lo <= hi) {
        val mid = (lo + hi) ushr 1
        if (yOffsets[mid] <= clamped) {
            best = mid
            lo = mid + 1
        } else {
            hi = mid - 1
        }
    }
    // 同一行有最多 3 个相同 yOffset 的项，回退到行首索引使 scrollToItem 更精确
    while (best > 0 && yOffsets[best - 1] == yOffsets[best]) {
        best--
    }
    val offset = (clamped - yOffsets[best]).roundToInt().coerceAtLeast(0)
    return best to offset
}
