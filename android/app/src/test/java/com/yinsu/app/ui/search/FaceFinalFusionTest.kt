package com.yinsu.app.ui.search

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.sqrt

/**
 * Pass 5 (final fusion). Everyone sits in one photo, so the same-photo rule vetoes merges between
 * different people while the clusters grow. The hat group is the same person as the main group;
 * pass 3 refuses to attach its faces one by one, so they only ever meet the main group as whole
 * clusters — which is exactly what pass 5 compares.
 */
class FaceFinalFusionTest {

    private val photo = "collage"

    private fun dir(x: Float, y: Float, seed: Int): FloatArray {
        val n = sqrt(x * x + y * y)
        val j = (seed % 7 - 3) * 0.002f // small deterministic jitter
        return floatArrayOf(x / n + j, y / n - j, j * 0.5f)
    }

    private fun faces() = buildList {
        for (i in 0 until 3) add(ClusterFace(photo, i, dir(1f, 0f, i))) // main person
        // Same person in a hat: 0.70 off the main direction, low-quality faces.
        for (i in 0 until 12) add(ClusterFace(photo, 10 + i, dir(0.70f, 0.7141f, i + 1), quality = 0.3f, isCore = false))
        // A lookalike sibling: 0.50 off, on the other side, also low-quality faces.
        for (i in 0 until 10) add(ClusterFace(photo, 30 + i, dir(0.50f, -0.866f, i + 2), quality = 0.3f, isCore = false))
    }

    private fun sizes(tuning: ClusterTuning): List<Int> {
        val all = faces()
        // Pass 3 only takes near-identical faces, so the hat and sibling groups stay whole.
        val result = FaceClusters.cluster(all, attachThreshold = 0.95f, tuning = tuning)
        return all.indices.groupBy { result.assignments[it] }.values.map { it.size }.sortedDescending()
    }

    @Test fun wholeGroupsFuseOnceTheComparisonIsReliable() {
        // Hat group (12) joins the main person (3); the sibling (10) stays on their own.
        assertEquals(listOf(15, 10), sizes(ClusterTuning()))
    }

    @Test fun withoutFusionTheSamePhotoRuleKeepsTheHatGroupSplit() {
        assertEquals(listOf(12, 10, 3), sizes(ClusterTuning(finalFusionThreshold = 0f)))
    }

    @Test fun fusionNeverOverridesTheVetoForALookalikeSibling() {
        // Even with the threshold dropped under the sibling's 0.50, a shared photo keeps them apart:
        // only a near-certain match (>= 0.68) may override the same-photo rule.
        assertEquals(listOf(15, 10), sizes(ClusterTuning(finalFusionThreshold = 0.49f)))
    }
}
