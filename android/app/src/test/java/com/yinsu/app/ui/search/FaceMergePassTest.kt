package com.yinsu.app.ui.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import kotlin.math.sqrt

class FaceMergePassTest {
    private fun unit(i: Int): FloatArray = FloatArray(8) { if (it == i) 1f else 0f }

    private fun normalized(vararg weights: Float): FloatArray {
        val v = FloatArray(8) { weights.getOrElse(it) { 0f } }
        var norm = 0f
        for (x in v) norm += x * x
        norm = sqrt(norm)
        for (j in v.indices) v[j] /= norm
        return v
    }

    @Test fun agglomerativeClusterFusesDriftedViewsOfSamePerson() {
        val a = unit(0)
        val b = normalized(0.6f, 0.8f) // cos(a, b) = 0.60
        val bridge = normalized(0.85f * 1f + 0.87f * 0.6f, 0.87f * 0.8f)
        val res = FaceClusters.cluster(
            listOf(
                ClusterFace("p1", 0, a),
                ClusterFace("p2", 0, b),
                ClusterFace("p3", 0, bridge),
            ),
        )
        assertEquals(1, res.personCount)
        assertEquals(res.assignments[0], res.assignments[1])
        assertEquals(res.assignments[1], res.assignments[2])
    }

    @Test fun agglomerativeClusterResistsChainingDissimilarPeople() {
        // Person A=(1,0), Person B=(0.6,0.8), Person C=(0,1):
        // cos(A,B)=0.60, cos(B,C)=0.80, but cos(A,C)=0.0 -> average linkage must NOT chain all 3 into one!
        val res = FaceClusters.cluster(
            listOf(
                ClusterFace("p1", 0, unit(0)),
                ClusterFace("p2", 0, normalized(0.6f, 0.8f)),
                ClusterFace("p3", 0, unit(1)),
            ),
        )
        assertEquals(2, res.personCount)
        assertNotEquals(res.assignments[0], res.assignments[2])
    }

    @Test fun centroidFusionMergesSplitSubClustersWithoutViolatingCannotLink() {
        // Person A split into two 2-photo sub-clusters (e.g. bare face vs sunglasses):
        // sub1 mean norm ~0.95, sub2 mean norm ~0.95, centroid cosine ~0.55 (>= 0.48) -> merges!
        val aBare1 = normalized(1.0f, 0.2f, 0.0f, 0.0f)
        val aBare2 = normalized(1.0f, -0.2f, 0.0f, 0.0f)
        val aSun1 = normalized(0.55f, 0.0f, 0.83f, 0.1f)
        val aSun2 = normalized(0.55f, 0.0f, 0.83f, -0.1f)
        val res = FaceClusters.cluster(
            listOf(
                ClusterFace("p1", 0, aBare1),
                ClusterFace("p2", 0, aBare2),
                ClusterFace("p3", 0, aSun1),
                ClusterFace("p4", 0, aSun2),
            ),
            coreThreshold = 0.65f,
            centroidMergeThreshold = 0.48f,
        )
        assertEquals(1, res.personCount)
    }

    @Test fun differentPeopleRemainSeparate() {
        val res = FaceClusters.cluster(
            listOf(
                ClusterFace("p1", 0, unit(0)),
                ClusterFace("p2", 0, unit(1)),
                ClusterFace("p3", 0, unit(2)),
                ClusterFace("p4", 0, unit(3)),
            ),
        )
        assertEquals(4, res.personCount)
    }
}
