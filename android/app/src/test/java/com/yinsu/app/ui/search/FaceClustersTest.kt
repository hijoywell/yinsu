package com.yinsu.app.ui.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import kotlin.math.sqrt

class FaceClustersTest {
    private fun norm(vararg values: Float): FloatArray {
        val v = FloatArray(8) { values.getOrElse(it) { 0f } }
        var n = 0f
        for (x in v) n += x * x
        n = sqrt(n)
        for (i in v.indices) v[i] /= n
        return v
    }

    private fun face(uri: String, emb: FloatArray, idx: Int = 0, quality: Float = 0.9f, isCore: Boolean = true) =
        ClusterFace(uri = uri, idx = idx, embedding = emb, quality = quality, isCore = isCore)

    @Test fun samePersonJoinsOneClusterRegardlessOfOrder() {
        val a1 = norm(1f, 0f, 0f, 0f)
        val a2 = norm(0.95f, 0.3f, 0f, 0f)
        val a3 = norm(0.92f, -0.3f, 0f, 0f)
        val res1 = FaceClusters.cluster(listOf(face("p1", a1), face("p2", a2), face("p3", a3)))
        val res2 = FaceClusters.cluster(listOf(face("p3", a3), face("p1", a1), face("p2", a2)))
        assertEquals(1, res1.personCount)
        assertEquals(1, res2.personCount)
        assertEquals(res1.assignments[0], res1.assignments[1])
        assertEquals(res1.assignments[1], res1.assignments[2])
    }

    @Test fun differentPeopleOpenSeparateClusters() {
        val res = FaceClusters.cluster(
            listOf(
                face("p1", norm(1f, 0f, 0f, 0f)),
                face("p2", norm(0f, 1f, 0f, 0f)),
            ),
        )
        assertEquals(2, res.personCount)
        assertNotEquals(res.assignments[0], res.assignments[1])
    }

    @Test fun samePhotoCannotLinkPreventsMergingLookalikesWhileAllowingCollages() {
        // Two lookalike people (cosine ~0.56, above merge threshold 0.40, below 0.68 collage override) in the SAME photo.
        val personA = norm(1f, 0f, 0f, 0f)
        val personB = norm(0.56f, 0.828f, 0f, 0f)
        val res = FaceClusters.cluster(
            listOf(
                face("group_photo", personA, idx = 0),
                face("group_photo", personB, idx = 1),
            ),
        )
        assertEquals(2, res.personCount)
        assertNotEquals(res.assignments[0], res.assignments[1])

        // Collage showing the SAME person twice (cosine ~0.78 >= 0.68 override) merges into 1 person.
        val samePersonPanel2 = norm(0.78f, 0.625f, 0f, 0f)
        val collage = FaceClusters.cluster(
            listOf(
                face("collage_photo", personA, idx = 0),
                face("collage_photo", samePersonPanel2, idx = 1),
            ),
        )
        assertEquals(1, collage.personCount)
        assertEquals(collage.assignments[0], collage.assignments[1])
    }

    @Test fun nonCoreProfileAttachesWithoutDriftingCoreCentroid() {
        val core1 = norm(1f, 0f, 0f, 0f)
        val core2 = norm(0.99f, 0.14f, 0f, 0f)
        // Profile face has cosine ~0.84 to core centroid, ~0.66 to stranger -> attaches to core.
        val profile = norm(0.80f, 0.60f, 0f, 0f)
        // Stranger has cosine ~0.35 to core centroid (even though ~0.66 to profile) -> stays separate!
        val stranger = norm(0.30f, 0.70f, 0.65f, 0f)
        val res = FaceClusters.cluster(
            listOf(
                face("p1", core1, quality = 0.95f, isCore = true),
                face("p2", core2, quality = 0.90f, isCore = true),
                face("p3", profile, quality = 0.40f, isCore = false),
                face("p4", stranger, quality = 0.90f, isCore = true),
            ),
        )
        assertEquals(2, res.personCount)
        assertEquals(res.assignments[0], res.assignments[1])
        assertEquals(res.assignments[0], res.assignments[2])
        assertNotEquals(res.assignments[0], res.assignments[3])
    }

    @Test fun cosineIsDotProduct() {
        val a = norm(1f, 0f, 0f, 0f)
        val b = norm(1f, 0f, 0f, 0f)
        assertEquals(1f, FaceClusters.cosine(a, b), 1e-4f)
        assertEquals(0f, FaceClusters.cosine(a, norm(0f, 0f, 0f, 1f)), 1e-4f)
    }
}
