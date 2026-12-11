package com.yinsu.app.ui.components

import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.ceil
import kotlin.math.roundToInt

@Composable
internal fun rememberNavigationGlass(enabled: Boolean): NavigationGlass? {
    if (!enabled || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
    val scene = rememberGraphicsLayer()
    val blurredPatch = rememberGraphicsLayer()
    return remember(scene, blurredPatch) { NavigationGlass(scene, blurredPatch) }
}

/** Reuses the page's GPU display list. Only a small patch around the nav is blurred. */
internal class NavigationGlass(private val scene: GraphicsLayer, private val patch: GraphicsLayer) {
    private var scenePosition by mutableStateOf(Offset.Unspecified)
    private var patchPosition by mutableStateOf(Offset.Unspecified)
    private var recordedRadius = 0f

    // The source must be drawn behind the glass and must not include the glass itself.
    val source: Modifier = Modifier
        .onGloballyPositioned { scenePosition = it.positionInRoot() }
        .drawWithContent {
            if (drawContext.canvas.nativeCanvas.isHardwareAccelerated) {
                scene.record { this@drawWithContent.drawContent() }
                drawLayer(scene)
            } else {
                drawContent()
            }
        }

    val effect: Modifier = Modifier
        .onGloballyPositioned { patchPosition = it.positionInRoot() }
        .drawWithContent {
            val sourceOrigin = scenePosition
            val targetOrigin = patchPosition
            if (sourceOrigin.isSpecified && targetOrigin.isSpecified && scene.size != IntSize.Zero &&
                drawContext.canvas.nativeCanvas.isHardwareAccelerated) {
                val radius = 12.dp.toPx()
                if (recordedRadius != radius) {
                    patch.renderEffect = BlurEffect(radius, radius, TileMode.Clamp)
                    recordedRadius = radius
                }
                // Include neighboring page pixels so the blur does not smear the patch edges.
                val halo = ceil(radius * 2).toInt()
                val delta = sourceOrigin - targetOrigin
                patch.record(IntSize(size.width.roundToInt() + halo * 2, size.height.roundToInt() + halo * 2)) {
                    translate(delta.x + halo, delta.y + halo) { drawLayer(scene) }
                }
                translate(-halo.toFloat(), -halo.toFloat()) { drawLayer(patch) }
            }
            drawContent()
        }
}
