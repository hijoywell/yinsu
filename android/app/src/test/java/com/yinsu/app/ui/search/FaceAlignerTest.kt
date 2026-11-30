package com.yinsu.app.ui.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class FaceAlignerTest {
    @Test fun fivePointSimilarityRecoversRotationScaleAndTranslation() {
        val template = listOf(
            FaceAligner.TEMPLATE_LEFT_EYE,
            FaceAligner.TEMPLATE_RIGHT_EYE,
            FaceAligner.TEMPLATE_NOSE,
            FaceAligner.TEMPLATE_MOUTH_LEFT,
            FaceAligner.TEMPLATE_MOUTH_RIGHT,
        )
        // Generate tilted, scaled, translated face landmarks in a 1200x1600 upright photo.
        val angleRad = Math.toRadians(28.0)
        val scale = 3.2
        val offsetX = 410.0
        val offsetY = 520.0
        val src = template.map { p ->
            val x = scale * (p.x * cos(angleRad) - p.y * sin(angleRad)) + offsetX
            val y = scale * (p.x * sin(angleRad) + p.y * cos(angleRad)) + offsetY
            Point2D(x.toFloat(), y.toFloat())
        }
        val transform = FaceAligner.estimateSimilarity(src, template)
        assertNotNull(transform)
        for (i in template.indices) {
            val mapped = transform!!.apply(src[i])
            assertEquals(template[i].x, mapped.x, 1e-2f)
            assertEquals(template[i].y, mapped.y, 1e-2f)
        }
    }

    @Test fun squareCropBoundsPreservesAspectNearEdges() {
        val bounds = FaceAligner.squareCropBounds(
            left = 10,
            top = 5,
            right = 110,
            bottom = 125,
            imgW = 1000,
            imgH = 1200,
            margin = 0.35f,
        )
        assertNotNull(bounds)
        val w = bounds!![2] - bounds[0]
        val h = bounds[3] - bounds[1]
        assertEquals(w, h)
        assertTrue(bounds[0] >= 0 && bounds[1] >= 0 && bounds[2] <= 1000 && bounds[3] <= 1200)
    }

    @Test fun laplacianVarianceDistinguishesSharpFromFlat() {
        val w = 32
        val h = 32
        val flat = IntArray(w * h) { 0xFF808080.toInt() }
        val checker = IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            if ((x + y) % 2 == 0) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        }
        assertEquals(0f, FaceAligner.laplacianVariance(flat, w, h), 1e-3f)
        assertTrue(FaceAligner.laplacianVariance(checker, w, h) > 1000f)
    }

    @Test fun qualityScorePrefersFrontalSharpFaceOverBlurryProfile() {
        val frontal = FaceAligner.qualityScore(200, yawDeg = 4f, pitchDeg = 3f, sharpness = 300f, leftEyeOpen = 0.95f, rightEyeOpen = 0.95f)
        val profile = FaceAligner.qualityScore(80, yawDeg = 42f, pitchDeg = 18f, sharpness = 40f, leftEyeOpen = 0.2f, rightEyeOpen = 0.2f)
        assertTrue(frontal > profile + 0.35f)
    }
}
