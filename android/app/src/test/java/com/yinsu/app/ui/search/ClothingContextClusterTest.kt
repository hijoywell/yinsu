package com.yinsu.app.ui.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class ClothingContextClusterTest {
    private fun solidPixels(argb: Int, w: Int = 32, h: Int = 32): IntArray = IntArray(w * h) { argb }

    private fun emb(vararg values: Float): FloatArray {
        val v = FloatArray(8) { values.getOrElse(it) { 0f } }
        var n = 0f
        for (x in v) n += x * x
        n = sqrt(n)
        for (i in v.indices) v[i] /= n
        return v
    }

    @Test fun torsoBoundsAvoidsNeighborAndRejectsHeadOnlyCrop() {
        val leftFace = IntRect(100, 100, 200, 200)
        val rightFace = IntRect(240, 110, 340, 210)
        val torso = ClothingDescriptor.torsoBounds(leftFace, listOf(leftFace, rightFace), 600, 800)
        assertNotNull(torso)
        // Must stop at midpoint between leftFace.centerX (150) and rightFace.centerX (290) -> 220.
        assertTrue(torso!!.right <= 220)
        assertTrue(torso.top >= 230)

        // Face at very bottom edge has no visible torso.
        val edgeFace = IntRect(100, 680, 200, 780)
        assertNull(ClothingDescriptor.torsoBounds(edgeFace, listOf(edgeFace), 600, 800))
    }

    @Test fun clothingHistogramSeparatesColorsAndHandlesLightingShift() {
        val yellow1 = ClothingDescriptor.extract(solidPixels(0xFFE6C832.toInt()), 32, 32)!!
        val yellow2 = ClothingDescriptor.extract(solidPixels(0xFFD4B828.toInt()), 32, 32)!!
        val blue = ClothingDescriptor.extract(solidPixels(0xFF2858C8.toInt()), 32, 32)!!
        val black = ClothingDescriptor.extract(solidPixels(0xFF1A1A1A.toInt()), 32, 32)!!

        assertTrue(ClothingDescriptor.similarity(yellow1, yellow2) > 0.90f)
        assertTrue(ClothingDescriptor.similarity(yellow1, blue) < 0.10f)
        assertTrue(ClothingDescriptor.similarity(yellow1, black) < 0.10f)
    }

    @Test fun sameEventClothingRescuesSunglassesShot() {
        val yellow = ClothingDescriptor.extract(solidPixels(0xFFE6C832.toInt()), 32, 32)!!
        val blue = ClothingDescriptor.extract(solidPixels(0xFF2858C8.toInt()), 32, 32)!!
        val t0 = 1_750_000_000L

        val momClear = emb(1f, 0f, 0f, 0f)
        // Sunglasses shot: face similarity 0.32 (below normal 0.40/0.42 threshold, above 0.26 floor).
        val momSunglasses = emb(0.32f, 0.947f, 0f, 0f)
        val dad = emb(0f, 0f, 1f, 0f)

        val faces = listOf(
            ClusterFace("m1", 0, momClear, timeSec = t0, lat = 30.6, lon = 104.0, clothing = yellow),
            ClusterFace("m2", 0, momClear, timeSec = t0 + 300, lat = 30.6, lon = 104.0, clothing = yellow),
            ClusterFace("m3", 0, momClear, timeSec = t0 + 600, lat = 30.6, lon = 104.0, clothing = yellow),
            ClusterFace("m_sun", 0, momSunglasses, timeSec = t0 + 1200, lat = 30.601, lon = 104.001, clothing = yellow),
            ClusterFace("d1", 0, dad, timeSec = t0 + 100, lat = 30.6, lon = 104.0, clothing = blue),
            ClusterFace("d2", 0, dad, timeSec = t0 + 400, lat = 30.6, lon = 104.0, clothing = blue),
            ClusterFace("d3", 0, dad, timeSec = t0 + 700, lat = 30.6, lon = 104.0, clothing = blue),
        )
        val res = FaceClusters.cluster(faces)
        assertEquals(2, res.personCount)
        assertEquals(res.assignments[0], res.assignments[3])
        assertNotEquals(res.assignments[0], res.assignments[4])
    }

    @Test fun crossDayOrFarGpsDisablesClothingRescue() {
        val yellow = ClothingDescriptor.extract(solidPixels(0xFFE6C832.toInt()), 32, 32)!!
        val t0 = 1_750_000_000L
        val momClear = emb(1f, 0f, 0f, 0f)
        val momSunglasses = emb(0.32f, 0.947f, 0f, 0f)

        // Next day (+24h): clothing must NOT bridge a 0.32 face match.
        val nextDay = FaceClusters.cluster(
            listOf(
                ClusterFace("m1", 0, momClear, timeSec = t0, lat = 30.6, lon = 104.0, clothing = yellow),
                ClusterFace("m2", 0, momClear, timeSec = t0 + 300, lat = 30.6, lon = 104.0, clothing = yellow),
                ClusterFace("m3", 0, momClear, timeSec = t0 + 600, lat = 30.6, lon = 104.0, clothing = yellow),
                ClusterFace("m_next", 0, momSunglasses, timeSec = t0 + 86_400, lat = 30.6, lon = 104.0, clothing = yellow),
            ),
        )
        assertEquals(2, nextDay.personCount)

        // Same hour, but 100km away: clothing must NOT bridge.
        val farCity = FaceClusters.cluster(
            listOf(
                ClusterFace("m1", 0, momClear, timeSec = t0, lat = 30.6, lon = 104.0, clothing = yellow),
                ClusterFace("m2", 0, momClear, timeSec = t0 + 300, lat = 30.6, lon = 104.0, clothing = yellow),
                ClusterFace("m3", 0, momClear, timeSec = t0 + 600, lat = 30.6, lon = 104.0, clothing = yellow),
                ClusterFace("m_far", 0, momSunglasses, timeSec = t0 + 1800, lat = 31.6, lon = 104.0, clothing = yellow),
            ),
        )
        assertEquals(2, farCity.personCount)
    }

    @Test fun outfitClashDisablesClothingForMatchingSistersOnly() {
        val pink = ClothingDescriptor.extract(solidPixels(0xFFF29CB8.toInt()), 32, 32)!!
        val yellow = ClothingDescriptor.extract(solidPixels(0xFFE6C832.toInt()), 32, 32)!!
        val t0 = 1_750_000_000L

        val sis1 = emb(1f, 0f, 0f, 0f)
        val sis2 = emb(0f, 1f, 0f, 0f)
        // Occluded pink-jacket face weakly resembling sis1 (0.32): must NOT rescue because pink clashed!
        val pinkOccluded = emb(0.32f, 0f, 0.947f, 0f)
        val mom = emb(0f, 0f, 0f, 1f)
        val momSun = emb(0f, 0f, 0.32f, 0.32f, 0.89f) // cos to mom = 0.32, unique yellow shirt -> rescues!

        val faces = listOf(
            // Group photo of Sister 1 and Sister 2 both wearing matching pink jackets -> pink clashes!
            ClusterFace("sis_group", 0, sis1, timeSec = t0, clothing = pink),
            ClusterFace("sis_group", 1, sis2, timeSec = t0, clothing = pink),
            ClusterFace("s1_a", 0, sis1, timeSec = t0 + 120, clothing = pink),
            ClusterFace("s1_b", 0, sis1, timeSec = t0 + 240, clothing = pink),
            ClusterFace("pink_occ", 0, pinkOccluded, timeSec = t0 + 360, clothing = pink),
            // Mom wears unique yellow shirt in the same outing.
            ClusterFace("mom1", 0, mom, timeSec = t0 + 100, clothing = yellow),
            ClusterFace("mom2", 0, mom, timeSec = t0 + 200, clothing = yellow),
            ClusterFace("mom3", 0, mom, timeSec = t0 + 300, clothing = yellow),
            ClusterFace("mom_sun", 0, momSun, timeSec = t0 + 400, clothing = yellow),
        )
        val res = FaceClusters.cluster(faces)
        // Pink occluded stays separate from Sister 1 (outfit clash protected!).
        assertNotEquals(res.assignments[0], res.assignments[4])
        // Mom's sunglasses shot in unique yellow shirt IS rescued into Mom!
        assertEquals(res.assignments[5], res.assignments[8])
    }

    @Test fun faceFloorBlocksClothingOnlyFalseMerge() {
        val yellow = ClothingDescriptor.extract(solidPixels(0xFFE6C832.toInt()), 32, 32)!!
        val t0 = 1_750_000_000L
        val personA = emb(1f, 0f, 0f, 0f)
        val stranger = emb(0.10f, 0.995f, 0f, 0f) // faceSim = 0.10 < 0.26 floor

        val res = FaceClusters.cluster(
            listOf(
                ClusterFace("a1", 0, personA, timeSec = t0, clothing = yellow),
                ClusterFace("a2", 0, personA, timeSec = t0 + 200, clothing = yellow),
                ClusterFace("a3", 0, personA, timeSec = t0 + 400, clothing = yellow),
                ClusterFace("stranger", 0, stranger, timeSec = t0 + 600, clothing = yellow),
            ),
        )
        assertEquals(2, res.personCount)
        assertNotEquals(res.assignments[0], res.assignments[3])
    }

    @Test fun burstSequenceRescuesOccludedShotWithoutTorso() {
        val t0 = 1_750_000_000L
        val personA = emb(1f, 0f, 0f, 0f)
        val burstOccluded = emb(0.36f, 0.933f, 0f, 0f) // 20s later, no torso, faceSim 0.36 >= 0.34

        val res = FaceClusters.cluster(
            listOf(
                ClusterFace("a1", 0, personA, timeSec = t0),
                ClusterFace("a2", 0, personA, timeSec = t0 + 300),
                ClusterFace("a3", 0, personA, timeSec = t0 + 600),
                ClusterFace("a_burst", 0, burstOccluded, timeSec = t0 + 620),
            ),
        )
        assertEquals(1, res.personCount)
        assertEquals(res.assignments[0], res.assignments[3])
    }
}
