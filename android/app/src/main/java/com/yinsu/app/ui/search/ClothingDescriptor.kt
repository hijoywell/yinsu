package com.yinsu.app.ui.search

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

internal data class IntRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val centerX: Int get() = (left + right) / 2
}

/**
 * Lightweight, illumination-tolerant upper-body clothing descriptor (60 floats = 240 bytes).
 * Samples the torso below a detected face (avoiding neck/chin and adjacent faces in group shots),
 * computes a center-weighted soft HSV histogram split into upper/lower torso bands, and applies
 * Hellinger (sqrt + L2) normalization so dot product == Bhattacharyya similarity in [0, 1].
 */
internal object ClothingDescriptor {
    private const val HUE_BINS = 12
    private const val CHROMATIC_BINS = HUE_BINS * 2 // dark + bright per hue
    private const val ACHROMATIC_BINS = 6           // black -> white
    private const val BINS_PER_BAND = CHROMATIC_BINS + ACHROMATIC_BINS // 30
    const val DIM = BINS_PER_BAND * 2               // 60 (upper + lower torso)

    /**
     * Computes the torso sampling rectangle below [face], shrinking sideways if another face in
     * [allFaces] sits beside it in a group photo. Returns null if not enough torso is visible.
     */
    fun torsoBounds(face: IntRect, allFaces: List<IntRect>, imgW: Int, imgH: Int): IntRect? {
        val bw = face.width
        val bh = face.height
        if (bw <= 0 || bh <= 0 || imgW <= 0 || imgH <= 0) return null

        val cx = face.centerX
        var left = (cx - bw * 0.85f).toInt()
        var right = (cx + bw * 0.85f).toInt()
        val top = (face.bottom + bh * 0.30f).toInt()
        val bottom = (face.bottom + bh * 1.80f).toInt()

        for (other in allFaces) {
            if (other == face) continue
            // Only consider neighbors roughly at similar vertical level.
            if (other.bottom < face.top - bh || other.top > bottom) continue
            val ocx = other.centerX
            val mid = (cx + ocx) / 2
            if (ocx > cx && mid < right) right = mid
            else if (ocx < cx && mid > left) left = mid
        }

        val x0 = left.coerceIn(0, imgW)
        val y0 = top.coerceIn(0, imgH)
        val x1 = right.coerceIn(x0, imgW)
        val y1 = bottom.coerceIn(y0, imgH)
        if (x1 - x0 < (bw * 0.40f).toInt().coerceAtLeast(12)) return null
        if (y1 - y0 < (bh * 0.25f).toInt().coerceAtLeast(12)) return null
        return IntRect(x0, y0, x1, y1)
    }

    /**
     * Computes the 60-dim Hellinger-normalized clothing histogram from an ARGB_8888 pixel buffer
     * of size [width] x [height] representing the torso ROI.
     */
    fun extract(pixels: IntArray, width: Int, height: Int): FloatArray? {
        if (width < 4 || height < 4 || pixels.size < width * height) return null
        val hist = FloatArray(DIM)
        val stepX = max(1, width / 24)
        val stepY = max(1, height / 24)
        val halfH = height * 0.5f
        val halfW = width * 0.5f
        val invSigmaSq = 1f / (2f * 0.55f * 0.55f)

        var totalWeight = 0f
        var y = 0
        while (y < height) {
            val bandOffset = if (y < halfH) 0 else BINS_PER_BAND
            val row = y * width
            var x = 0
            while (x < width) {
                // Horizontal Gaussian taper suppresses background pixels beside shoulders.
                val nx = (x - halfW) / halfW.coerceAtLeast(1f)
                val w = exp(-nx * nx * invSigmaSq)
                val px = pixels[row + x]
                val r = ((px shr 16) and 0xFF) / 255f
                val g = ((px shr 8) and 0xFF) / 255f
                val b = (px and 0xFF) / 255f

                val maxC = max(r, max(g, b))
                val minC = min(r, min(g, b))
                val delta = maxC - minC
                val v = maxC
                val s = if (maxC > 1e-4f) delta / maxC else 0f

                if (s >= 0.18f && v >= 0.15f && delta > 1e-4f) {
                    var h = when (maxC) {
                        r -> ((g - b) / delta) % 6f
                        g -> ((b - r) / delta) + 2f
                        else -> ((r - g) / delta) + 4f
                    } * 60f
                    if (h < 0f) h += 360f
                    val hPos = (h / 360f) * HUE_BINS
                    val h0 = hPos.toInt() % HUE_BINS
                    val h1 = (h0 + 1) % HUE_BINS
                    val fracH = hPos - hPos.toInt()
                    val brightOffset = if (v >= 0.55f) HUE_BINS else 0
                    val chromaW = w * (0.5f + 0.5f * s)
                    hist[bandOffset + brightOffset + h0] += chromaW * (1f - fracH)
                    hist[bandOffset + brightOffset + h1] += chromaW * fracH
                } else {
                    val vPos = (v * (ACHROMATIC_BINS - 1)).coerceIn(0f, (ACHROMATIC_BINS - 1).toFloat())
                    val v0 = vPos.toInt().coerceAtMost(ACHROMATIC_BINS - 1)
                    val v1 = (v0 + 1).coerceAtMost(ACHROMATIC_BINS - 1)
                    val fracV = vPos - v0
                    val base = bandOffset + CHROMATIC_BINS
                    hist[base + v0] += w * (1f - fracV)
                    hist[base + v1] += w * fracV
                }
                totalWeight += w
                x += stepX
            }
            y += stepY
        }
        if (totalWeight <= 1e-4f) return null

        // L1 normalize per band, then Hellinger (sqrt) + global L2 normalize.
        for (band in 0..1) {
            val offset = band * BINS_PER_BAND
            var sum = 0f
            for (i in 0 until BINS_PER_BAND) sum += hist[offset + i]
            if (sum > 1e-6f) {
                for (i in 0 until BINS_PER_BAND) hist[offset + i] = sqrt(hist[offset + i] / sum)
            }
        }
        var normSq = 0f
        for (x in hist) normSq += x * x
        val norm = sqrt(normSq)
        if (norm <= 1e-6f) return null
        for (i in hist.indices) hist[i] /= norm
        return hist
    }

    /** Bhattacharyya similarity in [0, 1] for two Hellinger-normalized descriptors. */
    fun similarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return 0f
        var dot = 0f
        for (i in a.indices) dot += a[i] * b[i]
        return dot.coerceIn(0f, 1f)
    }

    /** Great-circle distance in kilometers between two WGS-84 coordinates. */
    fun distanceKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLon / 2) * sin(dLon / 2)
        return 2 * r * atan2(sqrt(a), sqrt((1.0 - a).coerceAtLeast(0.0)))
    }
}
