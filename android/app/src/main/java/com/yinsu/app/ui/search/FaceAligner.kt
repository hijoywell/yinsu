package com.yinsu.app.ui.search

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

internal data class Point2D(val x: Float, val y: Float)

/**
 * 2D similarity transform without reflection or shear:
 *   x' = a * x - b * y + tx
 *   y' = b * x + a * y + ty
 */
internal data class SimilarityTransform(
    val a: Float,
    val b: Float,
    val tx: Float,
    val ty: Float,
) {
    val scale: Float get() = sqrt(a * a + b * b)

    fun apply(p: Point2D): Point2D = Point2D(a * p.x - b * p.y + tx, b * p.x + a * p.y + ty)

    /** 3x3 row-major affine matrix compatible with android.graphics.Matrix.setValues. */
    fun toMatrixValues(): FloatArray = floatArrayOf(
        a, -b, tx,
        b, a, ty,
        0f, 0f, 1f,
    )
}

internal object FaceAligner {
    const val ALIGNED_SIZE = 112

    // Canonical InsightFace / ArcFace / MobileFaceNet 5-point template for 112x112 input:
    // viewer-left eye (subject right eye), viewer-right eye (subject left eye),
    // nose tip, viewer-left mouth corner (subject mouth right), viewer-right mouth corner (subject mouth left).
    val TEMPLATE_LEFT_EYE = Point2D(38.2946f, 51.6963f)
    val TEMPLATE_RIGHT_EYE = Point2D(73.5318f, 51.5014f)
    val TEMPLATE_NOSE = Point2D(56.0252f, 71.7366f)
    val TEMPLATE_MOUTH_LEFT = Point2D(41.5493f, 92.3655f)
    val TEMPLATE_MOUTH_RIGHT = Point2D(70.7299f, 92.2041f)

    /**
     * Exact least-squares 2D similarity transform mapping [src] landmarks to [dst] template points.
     * Supports 2 to 5 correspondences; returns null if points are degenerate.
     */
    fun estimateSimilarity(src: List<Point2D>, dst: List<Point2D>): SimilarityTransform? {
        val n = src.size
        if (n < 2 || n != dst.size) return null
        var sx = 0.0
        var sy = 0.0
        var dx = 0.0
        var dy = 0.0
        for (i in 0 until n) {
            sx += src[i].x
            sy += src[i].y
            dx += dst[i].x
            dy += dst[i].y
        }
        val meanSx = sx / n
        val meanSy = sy / n
        val meanDx = dx / n
        val meanDy = dy / n

        var denom = 0.0
        var numA = 0.0
        var numB = 0.0
        for (i in 0 until n) {
            val px = src[i].x - meanSx
            val py = src[i].y - meanSy
            val qx = dst[i].x - meanDx
            val qy = dst[i].y - meanDy
            denom += px * px + py * py
            numA += px * qx + py * qy
            numB += px * qy - py * qx
        }
        if (denom < 1e-4) return null
        val a = (numA / denom).toFloat()
        val b = (numB / denom).toFloat()
        val scale = sqrt(a * a + b * b)
        if (!scale.isFinite() || scale < 1e-3f || scale > 50f) return null
        val tx = (meanDx - (a * meanSx - b * meanSy)).toFloat()
        val ty = (meanDy - (b * meanSx + a * meanSy)).toFloat()
        return SimilarityTransform(a, b, tx, ty)
    }

    /**
     * Computes a square bounding box centered around [left..right, top..bottom] expanded by [margin],
     * shifted back inside [0..imgW, 0..imgH] so aspect ratio stays 1:1 whenever the image allows.
     */
    fun squareCropBounds(
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        imgW: Int,
        imgH: Int,
        margin: Float,
    ): IntArray? {
        if (imgW <= 0 || imgH <= 0 || right <= left || bottom <= top) return null
        val bw = right - left
        val bh = bottom - top
        val side = min(min(imgW, imgH), (max(bw, bh) * (1f + 2f * margin)).toInt().coerceAtLeast(16))
        val cx = (left + right) / 2
        val cy = (top + bottom) / 2
        val x0 = (cx - side / 2).coerceIn(0, (imgW - side).coerceAtLeast(0))
        val y0 = (cy - side / 2).coerceIn(0, (imgH - side).coerceAtLeast(0))
        val x1 = (x0 + side).coerceAtMost(imgW)
        val y1 = (y0 + side).coerceAtMost(imgH)
        if (x1 <= x0 || y1 <= y0) return null
        return intArrayOf(x0, y0, x1, y1)
    }

    /**
     * 4-neighbor Laplacian variance on ARGB_8888 pixels as a fast sharpness metric.
     * Blurry crops typically measure < 60; crisp faces measure 150-800+.
     */
    fun laplacianVariance(pixels: IntArray, width: Int, height: Int): Float {
        if (width < 3 || height < 3 || pixels.size < width * height) return 0f
        val luma = FloatArray(width * height)
        for (i in 0 until width * height) {
            val px = pixels[i]
            val r = (px shr 16) and 0xFF
            val g = (px shr 8) and 0xFF
            val b = px and 0xFF
            luma[i] = 0.299f * r + 0.587f * g + 0.114f * b
        }
        var sum = 0.0
        var sumSq = 0.0
        var count = 0
        for (y in 1 until height - 1) {
            val row = y * width
            for (x in 1 until width - 1) {
                val idx = row + x
                val lap = (
                    luma[idx - width] + luma[idx + width] +
                        luma[idx - 1] + luma[idx + 1] - 4f * luma[idx]
                    ).toDouble()
                sum += lap
                sumSq += lap * lap
                count++
            }
        }
        if (count == 0) return 0f
        val mean = sum / count
        return (sumSq / count - mean * mean).coerceAtLeast(0.0).toFloat()
    }

    /**
     * Composite face quality score in [0, 1] combining pose frontality, sharpness, face size, and eye openness.
     */
    fun qualityScore(
        minFaceSidePx: Int,
        yawDeg: Float,
        pitchDeg: Float,
        sharpness: Float,
        leftEyeOpen: Float?,
        rightEyeOpen: Float?,
    ): Float {
        val yawScore = (1f - abs(yawDeg) / 55f).coerceIn(0f, 1f)
        val pitchScore = (1f - abs(pitchDeg) / 45f).coerceIn(0f, 1f)
        val poseScore = yawScore * pitchScore
        val sizeScore = (minFaceSidePx / 220f).coerceIn(0.15f, 1f)
        val sharpScore = (sharpness / 250f).coerceIn(0.15f, 1f)
        val eyeScore = when {
            leftEyeOpen != null && rightEyeOpen != null -> ((leftEyeOpen + rightEyeOpen) * 0.5f).coerceIn(0.2f, 1f)
            leftEyeOpen != null -> leftEyeOpen.coerceIn(0.2f, 1f)
            rightEyeOpen != null -> rightEyeOpen.coerceIn(0.2f, 1f)
            else -> 0.75f
        }
        return (poseScore * 0.45f + sharpScore * 0.25f + sizeScore * 0.20f + eyeScore * 0.10f).coerceIn(0f, 1f)
    }
}
