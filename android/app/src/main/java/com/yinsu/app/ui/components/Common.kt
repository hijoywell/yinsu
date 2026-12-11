package com.yinsu.app.ui.components

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yinsu.app.domain.model.ConnectionPhase
import com.yinsu.app.domain.model.ConnectionState

/**
 * 连接状态条。三种态：已连接（青绿容器）/ 未连接（错误容器）/ 探测中（中性）。
 */
@Composable
fun ConnectionBar(
    state: ConnectionState,
    storageLabel: String? = null,
    onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val (bg, fg) = when (state.phase) {
        ConnectionPhase.Connected -> cs.primaryContainer to cs.onPrimaryContainer
        ConnectionPhase.Disconnected -> cs.errorContainer to cs.onErrorContainer
        ConnectionPhase.Probing -> cs.surfaceContainerHigh to cs.onSurfaceVariant
        ConnectionPhase.Idle -> cs.surfaceContainerHigh to cs.onSurfaceVariant
    }
    val dotColor = when (state.phase) {
        ConnectionPhase.Connected -> androidx.compose.ui.graphics.Color(0xFF2E7D32)
        ConnectionPhase.Disconnected -> cs.error
        else -> cs.outline
    }
    val title = when (state.phase) {
        ConnectionPhase.Connected -> "已连接"
        ConnectionPhase.Disconnected -> "未连接到设备"
        ConnectionPhase.Probing -> "正在检测设备…"
        ConnectionPhase.Idle -> "未连接"
    }
    val subtitle = buildString {
        if (state.phase == ConnectionPhase.Connected) {
            append(state.baseUrl.removePrefix("http://"))
            storageLabel?.let { append(" · ").append(it) }
        } else {
            append(state.message ?: "请连接热点 GreatProduct")
        }
    }

    Surface(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        shape = MaterialTheme.shapes.small,
        color = bg,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 13.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            Box(
                Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    color = fg,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    lineHeight = 15.sp,
                )
                Text(
                    subtitle,
                    color = fg.copy(alpha = 0.72f),
                    fontSize = 10.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    lineHeight = 14.sp,
                )
            }
        }
    }
}

/** 胶囊分段控件（全部/照片/视频） */
@Composable
fun SegmentedChips(
    options: List<String>,
    selectedIndex: Int,
    counts: List<Int?> = emptyList(),
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        options.forEachIndexed { index, label ->
            val active = index == selectedIndex
            val count = counts.getOrNull(index)
            FilterChip(
                selected = active,
                onClick = { onSelect(index) },
                label = {
                    Text(
                        if (count != null && count > 0) "$label $count" else label,
                        fontSize = 12.5.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                    )
                },
                shape = RoundedCornerShape(100.dp),
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                    selectedLabelColor = com.yinsu.app.ui.theme.onPrimaryFor(
                        MaterialTheme.colorScheme.primary,
                    ),
                ),
                border = FilterChipDefaults.filterChipBorder(
                    enabled = true,
                    selected = active,
                    borderColor = MaterialTheme.colorScheme.outlineVariant,
                    selectedBorderColor = MaterialTheme.colorScheme.primary,
                ),
            )
        }
    }
}

/** 空状态 */
@Composable
fun EmptyState(
    title: String,
    hint: String? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    icon: @Composable (() -> Unit)? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        icon?.invoke()
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        if (hint != null) {
            Spacer(Modifier.height(6.dp))
            Text(
                hint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
        }
        if (actionLabel != null && onAction != null) {
            Spacer(Modifier.height(18.dp))
            Button(onClick = onAction, shape = RoundedCornerShape(100.dp)) {
                Text(actionLabel)
            }
        }
    }
}

/** 传输进度面板 */
@Composable
fun TransferPanel(
    title: String,
    fileName: String,
    current: Long,
    total: Long,
    detail: String? = null,
    onCollapse: (() -> Unit)? = null,
) {
    val cs = MaterialTheme.colorScheme
    val pct = if (total > 0) (current * 100 / total).toInt() else 0
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        shape = MaterialTheme.shapes.medium,
        color = cs.surfaceContainer,
        border = androidx.compose.foundation.BorderStroke(1.dp, cs.outlineVariant),
    ) {
        Column(Modifier.padding(13.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    "$pct%",
                    style = MaterialTheme.typography.titleSmall,
                    color = cs.primary,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(
                progress = { if (total > 0) current.toFloat() / total else 0f },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(5.dp)
                    .clip(RoundedCornerShape(100.dp)),
                color = cs.primary,
                trackColor = cs.surfaceVariant,
                drawStopIndicator = {},
            )
            Spacer(Modifier.height(7.dp))
            Row {
                Text(
                    fileName,
                    style = MaterialTheme.typography.labelMedium,
                    color = cs.outline,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    detail ?: formatBytes(current, total),
                    style = MaterialTheme.typography.labelMedium,
                    color = cs.outline,
                )
            }
        }
    }
}

/** Floating navigation with a tinted surface fallback when background blur is unavailable. */
@Composable
fun FloatingNavBar(
    items: List<NavItem>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    vertical: Boolean = false,
    backdrop: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val isLight = cs.surface.luminanceApprox() > 0.5f
    val base = if (isLight) cs.surfaceContainer else cs.surfaceContainerHigh
    val barBg = lerp(base, cs.primary, if (isLight) 0.13f else 0.09f)
        .copy(alpha = if (isLight) 0.76f else 0.82f)
    val barEdge = Brush.verticalGradient(
        listOf(Color.White.copy(alpha = if (isLight) 0.9f else 0.28f),
            cs.outline.copy(alpha = if (isLight) 0.42f else 0.52f)),
    )
    val barSheen = Brush.verticalGradient(
        listOf(Color.White.copy(alpha = if (isLight) 0.22f else 0.07f), Color.Transparent),
    )
    val barShape = RoundedCornerShape(30.dp)
    val config = LocalConfiguration.current
    val fixedBarWidth = (minOf(config.screenWidthDp, config.screenHeightDp) - 56)
        .coerceIn(260, 360).dp

    Box(
        modifier = if (vertical) {
            modifier.fillMaxHeight()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical))
                .padding(horizontal = 7.dp, vertical = 4.dp)
        } else {
            modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = NavigationBarSizes.bottomMargin)
        },
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier
                .width(if (vertical) 58.dp else fixedBarWidth)
                .shadow(10.dp, barShape, clip = false)
                .clip(barShape)
                .then(backdrop)
                .background(barBg)
                .background(barSheen)
                .border(1.dp, barEdge, barShape),
            shape = barShape,
            color = Color.Transparent,
        ) {
            if (vertical) {
                Column(Modifier.height(NavigationBarSizes.railHeight).padding(5.dp)) {
                    items.forEachIndexed { index, item ->
                        FloatingNavButton(item, index == selectedIndex, Modifier.weight(1f).fillMaxWidth().padding(vertical = 2.dp)) {
                            onSelect(index)
                        }
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth().height(NavigationBarSizes.bottomHeight).padding(horizontal = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    items.forEachIndexed { index, item ->
                        val active = index == selectedIndex
                        val itemHeight by animateDpAsState(if (active) 52.dp else 48.dp, label = "h")
                        FloatingNavButton(item, active, Modifier.weight(1f).padding(horizontal = 2.dp).height(itemHeight)) {
                            onSelect(index)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FloatingNavButton(item: NavItem, active: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val tint = if (active) cs.primary else cs.onSurfaceVariant.copy(alpha = 0.85f)
    Box(
        modifier = modifier
            // 椭圆高亮：完全圆角并占满格子左右，形成贯穿式长椭圆。
            .padding(vertical = 1.dp)
            .clip(RoundedCornerShape(100))
            .background(if (active) cs.primary.copy(alpha = 0.16f) else androidx.compose.ui.graphics.Color.Transparent)
            .clickableNoRipple(onClick),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Icon(item.icon, contentDescription = item.label, tint = tint, modifier = Modifier.size(23.dp))
            Text(item.label, fontSize = 10.sp, lineHeight = 12.sp,
                fontWeight = if (active) FontWeight.Bold else FontWeight.SemiBold, color = tint)
        }
    }
}

data class NavItem(val label: String, val icon: androidx.compose.ui.graphics.vector.ImageVector)

internal object NavigationBarSizes {
    val bottomHeight = 62.dp
    val railHeight = 248.dp
    val bottomMargin = 8.dp
    val contentClearance = bottomHeight + bottomMargin + 12.dp
    val viewerButtonSize = 54.dp
}

@Composable
private fun Modifier.clickableNoRipple(onClick: () -> Unit): Modifier {
    val interaction = androidx.compose.runtime.remember {
        androidx.compose.foundation.interaction.MutableInteractionSource()
    }
    return clickable(interactionSource = interaction, indication = null, onClick = onClick)
}

private fun androidx.compose.ui.graphics.Color.luminanceApprox(): Float =
    0.299f * red + 0.587f * green + 0.114f * blue

fun formatBytes(used: Long, total: Long): String {
    fun fmt(v: Long): String = when {
        v >= 1024L * 1024 * 1024 -> String.format("%.1f GB", v / 1024.0 / 1024 / 1024)
        v >= 1024L * 1024 -> String.format("%.0f MB", v / 1024.0 / 1024)
        v >= 1024 -> String.format("%.0f KB", v / 1024.0)
        else -> "$v B"
    }
    return if (total > 0) "${fmt(used)} / ${fmt(total)}" else fmt(used)
}
