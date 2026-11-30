package com.yinsu.app.ui.gallery

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned

/** Live thumbnail geometry in the same window as the viewer overlay. */
@Stable
class GalleryViewerTransition {
    private data class Tile(val owner: Any, val bounds: Rect)
    private val tiles = mutableMapOf<String, Tile>()
    var foregroundPath by mutableStateOf<String?>(null)

    fun bounds(path: String): Rect? = tiles[path]?.bounds?.takeIf { it.width > 0f && it.height > 0f }

    internal fun attach(path: String, owner: Any, bounds: Rect) {
        tiles[path] = Tile(owner, bounds)
    }

    internal fun detach(path: String, owner: Any) {
        if (tiles[path]?.owner === owner) tiles.remove(path)
    }
}

internal fun Modifier.viewerThumbnail(path: String, transition: GalleryViewerTransition?): Modifier {
    if (transition == null) return this
    return composed {
        val owner = remember(path, transition) { Any() }
        DisposableEffect(path, transition, owner) {
            onDispose { transition.detach(path, owner) }
        }
        Modifier.onGloballyPositioned { transition.attach(path, owner, it.boundsInWindow()) }
            .graphicsLayer { alpha = if (transition.foregroundPath == path) 0f else 1f }
    }.let { then(it) }
}
