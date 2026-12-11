package com.yinsu.app.ui.gallery

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.yinsu.app.domain.model.MediaItem
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.ceil

enum class GroupGranularity { Day, Month, Year }

internal fun defaultPhotoGridColumns(landscape: Boolean): Int = if (landscape) 5 else 3

internal data class GalleryZoomSelection(
    val portraitTier: Int? = null,
    val landscapeTier: Int? = null,
) {
    fun indexFor(landscape: Boolean, tiers: List<Int>): Int {
        val override = if (landscape) landscapeTier else portraitTier
        val default = tiers.indexOf(defaultPhotoGridColumns(landscape)).coerceAtLeast(0)
        return (override ?: default).coerceIn(0, tiers.lastIndex)
    }

    fun withTier(landscape: Boolean, tier: Int): GalleryZoomSelection =
        if (landscape) copy(landscapeTier = tier.coerceAtLeast(0))
        else copy(portraitTier = tier.coerceAtLeast(0))
}

fun granularityForColumns(columns: Int): GroupGranularity = when {
    columns <= 5 -> GroupGranularity.Day
    columns <= 7 -> GroupGranularity.Month
    else -> GroupGranularity.Year
}

fun spacingForColumns(columns: Int): Dp = when {
    columns <= 3 -> 3.dp
    columns <= 6 -> 2.dp
    else -> 1.5.dp
}

fun cornerForColumns(columns: Int): Dp = when {
    columns <= 3 -> 7.dp
    columns <= 6 -> 4.dp
    columns <= 10 -> 2.dp
    else -> 0.dp
}

fun headerHeightForColumns(columns: Int): Dp = when {
    columns <= 7 -> 34.dp
    else -> 32.dp
}

fun buildGalleryGroups(
    items: List<MediaItem>,
    granularity: GroupGranularity,
): List<Pair<String?, List<MediaItem>>> {
    if (items.isEmpty()) return emptyList()
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    val yesterday = today.minusDays(1)
    val currentYear = today.year
    val out = mutableListOf<Pair<String?, List<MediaItem>>>()
    var lastCode = Int.MIN_VALUE
    var currentKey: String? = null
    var bucket = mutableListOf<MediaItem>()

    items.forEach { item ->
        val ts = item.modTime
        val code: Int
        val key: String
        if (ts == null) {
            code = Int.MIN_VALUE + 1
            key = "未知日期"
        } else {
            val dt = Instant.ofEpochSecond(ts).atZone(zone)
            when (granularity) {
                GroupGranularity.Day -> {
                    val d = dt.toLocalDate()
                    code = d.year * 10000 + d.monthValue * 100 + d.dayOfMonth
                    key = when (d) {
                        today -> "今天"
                        yesterday -> "昨天"
                        else -> if (d.year == currentYear) {
                            "${d.monthValue}月${d.dayOfMonth}日"
                        } else {
                            "${d.year}年${d.monthValue}月${d.dayOfMonth}日"
                        }
                    }
                }
                GroupGranularity.Month -> {
                    code = dt.year * 100 + dt.monthValue
                    key = "${dt.year}年${dt.monthValue}月"
                }
                GroupGranularity.Year -> {
                    code = dt.year
                    key = "${dt.year} 年"
                }
            }
        }
        if (code != lastCode) {
            if (bucket.isNotEmpty()) out += currentKey to bucket
            lastCode = code
            currentKey = key
            bucket = mutableListOf()
        }
        bucket += item
    }
    if (bucket.isNotEmpty()) out += currentKey to bucket
    return out
}

/**
 * 计算缩放档位列表：3 列 → 5 列 → 15 列 → 全部照片一页显示（上限 24 列，兼顾流畅度与参考图密度）。
 */
fun computeZoomTiers(
    yearGroups: List<Pair<String?, List<MediaItem>>>,
    viewportWidthPx: Float,
    usableHeightPx: Float,
    density: Density,
): List<Int> {
    if (yearGroups.isEmpty() || viewportWidthPx <= 0f || usableHeightPx <= 0f) return listOf(3)

    val spacingPx = with(density) { 1.5.dp.toPx() }
    val headerPx = with(density) { 32.dp.toPx() }
    val horizontalPadPx = with(density) { 6.dp.toPx() }
    val headerCount = yearGroups.count { it.first != null }

    var fitAllCols = 24
    for (cols in 5..24) {
        val cellPx = ((viewportWidthPx - horizontalPadPx - spacingPx * (cols - 1)) / cols).coerceAtLeast(1f)
        var rows = 0
        yearGroups.forEach { (_, list) ->
            rows += ceil(list.size / cols.toFloat()).toInt()
        }
        val totalHeight = headerCount * (headerPx + spacingPx) + rows * (cellPx + spacingPx)
        if (totalHeight <= usableHeightPx) {
            fitAllCols = cols
            break
        }
    }

    val tiers = mutableListOf(3, 5, 15)
    if (fitAllCols > 15) {
        tiers += fitAllCols
    }
    return tiers
}

@Composable
fun Modifier.galleryPinchGesture(
    enabled: Boolean,
    onPinchDelta: (zoomChange: Float, pivotX: Float, pivotY: Float) -> Unit,
    onPinchEnd: () -> Unit,
): Modifier {
    val latestDelta by rememberUpdatedState(onPinchDelta)
    val latestEnd by rememberUpdatedState(onPinchEnd)
    if (!enabled) return this
    return this.pointerInput(enabled) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false)
            var pinching = false
            do {
                val event = awaitPointerEvent()
                val pressed = event.changes.count { it.pressed }
                if (pressed >= 2) {
                    pinching = true
                    val zoom = event.calculateZoom()
                    val centroid = event.calculateCentroid(useCurrent = true)
                    val px = if (centroid.x.isFinite() && size.width > 0) {
                        (centroid.x / size.width).coerceIn(0f, 1f)
                    } else 0.5f
                    val py = if (centroid.y.isFinite() && size.height > 0) {
                        (centroid.y / size.height).coerceIn(0f, 1f)
                    } else 0.5f
                    if (zoom.isFinite() && zoom != 1f) {
                        latestDelta(zoom, px, py)
                    }
                    event.changes.forEach { if (it.pressed) it.consume() }
                } else if (pinching) {
                    // 第二根手指抬起即结束缩放手势，避免单指继续拖动触发误滑
                    break
                }
            } while (event.changes.any { it.pressed })
            if (pinching) {
                latestEnd()
            }
        }
    }
}
