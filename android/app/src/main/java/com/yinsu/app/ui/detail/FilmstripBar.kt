package com.yinsu.app.ui.detail

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import coil3.compose.AsyncImage
import com.yinsu.app.domain.model.MediaItem
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * 底部全宽缩略图胶片条：
 * - 缩略图铺满屏幕宽度，当前选中项居中高亮
 * - 手指在胶片条上左右划动/甩动时，实时切换主图
 * - 点击任意缩略图可直接跳转并居中
 */
@Composable
fun FilmstripBar(
    items: List<MediaItem>,
    pager: PagerState,
    modelFor: (MediaItem) -> Any,
    onScrubbingChange: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
    vertical: Boolean = false,
) {
    if (items.isEmpty()) return

    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = pager.currentPage.coerceIn(0, items.lastIndex),
    )
    val isDragged by listState.interactionSource.collectIsDraggedAsState()
    val scope = rememberCoroutineScope()
    var pagerSyncing by remember { mutableStateOf(false) }
    var filmstripDriving by remember { mutableStateOf(false) }
    var needsSnapAfterDrive by remember { mutableStateOf(false) }

    val reportScrubbing by rememberUpdatedState(onScrubbingChange)
    DisposableEffect(Unit) { onDispose { reportScrubbing(false) } }
    LaunchedEffect(filmstripDriving) {
        reportScrubbing(filmstripDriving)
    }

    // 仅观察状态，不在观察协程里执行 animateScrollToItem，避免打断动画时杀死监听
    LaunchedEffect(isDragged, listState.isScrollInProgress) {
        if (isDragged) {
            pagerSyncing = false
            filmstripDriving = true
            needsSnapAfterDrive = true
        } else if (!listState.isScrollInProgress && filmstripDriving) {
            filmstripDriving = false
        }
    }

    // 手指划动/惯性滑动胶片条时，跟随居中项实时切换主图
    LaunchedEffect(filmstripDriving, items.size) {
        if (!filmstripDriving) {
            if (needsSnapAfterDrive) {
                needsSnapAfterDrive = false
                val target = pager.currentPage.coerceIn(0, items.lastIndex)
                pagerSyncing = true
                try {
                    listState.animateScrollToItem(target)
                } finally {
                    pagerSyncing = false
                }
            }
            return@LaunchedEffect
        }
        snapshotFlow {
            val info = listState.layoutInfo
            val center = (info.viewportStartOffset + info.viewportEndOffset) / 2
            info.visibleItemsInfo.minByOrNull { abs((it.offset + it.size / 2) - center) }?.index
        }
            .distinctUntilChanged()
            .collectLatest { centerIdx ->
                if (centerIdx != null && centerIdx in items.indices && centerIdx != pager.currentPage) {
                    pager.scrollToPage(centerIdx)
                }
            }
    }

    // 主图滑动翻页时，胶片条同步居中
    LaunchedEffect(pager.currentPage, items.size) {
        if (filmstripDriving || isDragged || listState.isScrollInProgress) return@LaunchedEffect
        val target = pager.currentPage.coerceIn(0, items.lastIndex)
        pagerSyncing = true
        try {
            val visible = listState.layoutInfo.visibleItemsInfo
            val first = visible.firstOrNull()?.index ?: 0
            val last = visible.lastOrNull()?.index ?: 0
            if (target in (first - 8)..(last + 8)) {
                listState.animateScrollToItem(target)
            } else {
                listState.scrollToItem(target)
            }
        } finally {
            pagerSyncing = false
        }
    }

    val thumbWidth = if (vertical) 40.dp else 30.dp
    val thumbHeight = 40.dp
    val shape = RoundedCornerShape(4.dp)

    val thumbs: LazyListScope.() -> Unit = {
            itemsIndexed(
                items = items,
                key = { _, item -> item.path },
                contentType = { _, _ -> "thumb" },
            ) { index, item ->
                val selected = index == pager.currentPage
                Box(
                    modifier = Modifier
                        .size(thumbWidth, thumbHeight)
                        .zIndex(if (selected) 1f else 0f)
                        .graphicsLayer {
                            val s = if (selected) 1.18f else 1f
                            scaleX = s
                            scaleY = s
                        }
                        .clip(shape)
                        .background(Color(0xFF1E1E22))
                        .then(if (selected) Modifier.border(2.dp, Color.White, shape) else Modifier)
                        .clickable {
                            scope.launch {
                                pagerSyncing = true
                                try {
                                    pager.scrollToPage(index)
                                    listState.animateScrollToItem(index)
                                } finally {
                                    pagerSyncing = false
                                }
                            }
                        },
                ) {
                    AsyncImage(
                        model = modelFor(item),
                        contentDescription = "第 ${index + 1} 项" + if (selected) "，当前" else "",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
    }
    BoxWithConstraints(
        modifier = if (vertical) modifier.fillMaxWidth()
        else modifier.fillMaxWidth().height(54.dp).padding(top = 6.dp),
    ) {
        if (vertical) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(vertical = ((maxHeight - thumbHeight) / 2).coerceAtLeast(0.dp)),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                content = thumbs,
            )
        } else {
            LazyRow(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = ((maxWidth - thumbWidth) / 2).coerceAtLeast(0.dp)),
                horizontalArrangement = Arrangement.spacedBy(3.dp),
                verticalAlignment = Alignment.CenterVertically,
                content = thumbs,
            )
        }
    }
}
