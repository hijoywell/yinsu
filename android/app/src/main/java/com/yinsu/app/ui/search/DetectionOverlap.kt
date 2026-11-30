package com.yinsu.app.ui.search

import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Axis-aligned pixel box. Kept free of Android and OpenCV types so the cross-pass overlap rules can
 * be exercised on the JVM instead of only on a handset.
 */
internal data class PxBox(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val area: Long get() = width.toLong() * height
}

/** Fraction of the union covered by the intersection. Zero for empty or disjoint boxes. */
internal fun overlapIoU(a: PxBox, b: PxBox): Float {
    if (a.width <= 0 || a.height <= 0 || b.width <= 0 || b.height <= 0) return 0f
    val inter = max(0, min(a.right, b.right) - max(a.left, b.left)).toLong() *
        max(0, min(a.bottom, b.bottom) - max(a.top, b.top))
    if (inter == 0L) return 0f
    return inter.toFloat() / (a.area + b.area - inter)
}

/**
 * Distance between two detections' eye midpoints, in units of their average eye distance.
 *
 * YuNet's landmark row is x, y, w, h, left eye, right eye, nose, right mouth, left mouth, score.
 * Boxes alone cannot separate a duplicate of one face from a small face genuinely nested in a big
 * one (a baby in front of an adult), but the eyes of the same face always land in the same place.
 * Returns null when either detection has no usable eye pair.
 */
internal fun eyeOffsetInEyeUnits(rowA: FloatArray, rowB: FloatArray): Float? {
    if (rowA.size < 8 || rowB.size < 8) return null
    val spanA = hypot((rowA[6] - rowA[4]).toDouble(), (rowA[7] - rowA[5]).toDouble()).toFloat()
    val spanB = hypot((rowB[6] - rowB[4]).toDouble(), (rowB[7] - rowB[5]).toDouble()).toFloat()
    if (!spanA.isFinite() || !spanB.isFinite() || spanA <= 1f || spanB <= 1f) return null
    val dx = (rowA[4] + rowA[6]) * 0.5f - (rowB[4] + rowB[6]) * 0.5f
    val dy = (rowA[5] + rowA[7]) * 0.5f - (rowB[5] + rowB[7]) * 0.5f
    return hypot(dx.toDouble(), dy.toDouble()).toFloat() / ((spanA + spanB) * 0.5f)
}

/**
 * Cross-pass de-duplication for one photo. Candidates are considered in confidence order and a
 * loser is dropped against every survivor, so the survivor list is order-independent apart from
 * that sort.
 *
 * IoU catches most shifted duplicates, but a tight box and a wider box that also takes in hair can
 * agree on almost nothing relative to their union while being the same face — and each survivor
 * then becomes its own "person". The landmark check catches exactly those, and it deliberately does
 * not fire for a small face nested inside a larger one, whose eyes are somewhere else entirely.
 */
internal fun keptDetectionIndices(
    boxes: List<PxBox>,
    confidences: List<Float>,
    landmarkRows: List<FloatArray>,
    iouLimit: Float,
    eyeLimit: Float,
): List<Int> {
    val order = boxes.indices.sortedByDescending { confidences[it] }
    val kept = ArrayList<Int>(boxes.size)
    for (candidate in order) {
        val box = boxes[candidate]
        val duplicate = kept.any { winner ->
            overlapIoU(boxes[winner], box) >= iouLimit ||
                (eyeOffsetInEyeUnits(landmarkRows[winner], landmarkRows[candidate])?.let { it < eyeLimit } ?: false)
        }
        if (!duplicate) kept += candidate
    }
    return kept
}
