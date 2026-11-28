package com.yinsu.app.ui.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SFaceClustersTest {
    private val front = floatArrayOf(1f, 0f, 0f)
    private val other = floatArrayOf(0f, 1f, 0f)
    private val turned = floatArrayOf(0.56f, 0.8285f, 0f)

    private fun core(uri: String, embedding: FloatArray, idx: Int = 0) = ClusterFace(uri, idx, embedding)

    private fun loose(uri: String, embedding: FloatArray, idx: Int = 0) =
        ClusterFace(uri, idx, embedding, quality = 0.3f, isCore = false)

    private fun cluster(vararg faces: ClusterFace): FaceClusterResult {
        val result = FaceClusters.clusterSFace(faces.toList())
        assertEquals(faces.size, result.assignments.size)
        assertEquals((0 until result.personCount).toList(), result.assignments.distinct().sorted())
        assertTrue(faces.indices.groupBy { result.assignments[it] }.values.all { members ->
            members.map { faces[it].uri }.distinct().size == members.size
        })
        return result
    }

    @Test fun samePhotoNeverMergesEvenIdenticalFaces() {
        val result = cluster(core("siblings", front), core("siblings", front, idx = 1))
        assertEquals(2, result.personCount)
        val weak = cluster(loose("siblings", front), loose("siblings", front, idx = 1))
        assertEquals(2, weak.personCount)
        val mixed = cluster(core("siblings", front), loose("siblings", front, idx = 1))
        assertEquals(2, mixed.personCount)
    }

    @Test fun closeSiblingsCanEachKeepTheirOwnClearPhotos() {
        val sibling = floatArrayOf(0.91f, 0.4146f, 0f)
        val result = cluster(
            core("group", front), core("group", sibling, idx = 1),
            core("a-portrait", front), core("b-portrait", sibling),
        )
        assertEquals(2, result.personCount)
        assertEquals(result.assignments[0], result.assignments[2])
        assertEquals(result.assignments[1], result.assignments[3])
    }

    @Test fun distinctPhotoFragmentsReconcileButAnySharedPhotoVetoesTheGroupMerge() {
        val result = cluster(core("a", front), core("b", front), core("c", turned), core("d", turned))
        assertEquals(1, result.personCount)

        val cannotLink = cluster(
            core("group", front), core("a", front), core("group", turned, idx = 1), core("b", turned),
        )
        assertEquals(2, cannotLink.personCount)
        assertEquals(cannotLink.assignments[0], cannotLink.assignments[1])
        assertEquals(cannotLink.assignments[2], cannotLink.assignments[3])
    }

    @Test fun weakSingletonCannotUseTheMultiPhotoFragmentThreshold() {
        val result = cluster(core("a", front), core("b", front), core("c", turned))
        assertEquals(2, result.personCount)
        assertEquals(result.assignments[0], result.assignments[1])
        assertNotEquals(result.assignments[0], result.assignments[2])
    }

    @Test fun fragmentReconciliationAbstainsWhenTwoOtherClustersArePlausible() {
        val another = floatArrayOf(0.54f, 0f, 0.8417f)
        val result = cluster(
            core("a", front), core("b", front), core("c", turned), core("d", turned),
            core("e", another), core("f", another),
        )
        assertEquals(3, result.personCount)
    }

    @Test fun weakFaceNeedsMarginOverRunnerUp() {
        val ambiguous = loose("weak", floatArrayOf(0.72f, 0.66f, 0.21f))
        assertEquals(1, cluster(core("a", front), ambiguous).personCount)
        val result = cluster(core("a", front), core("b", other), ambiguous)
        assertEquals(3, result.personCount)
    }

    @Test fun samePhotoCompetitorIsNotIgnoredWhenChoosingWeakAttachment() {
        val weak = loose("group", floatArrayOf(0.78f, 0.62f, 0.07f), idx = 1)
        assertEquals(1, cluster(core("b", other), weak).personCount)
        val blocked = cluster(core("group", front), core("b", other), weak)
        assertEquals(3, blocked.personCount)
    }

    @Test fun twoSimilarFacesInOnePhotoCannotBothClaimTheSameAnchor() {
        val first = loose("group", floatArrayOf(0.94f, 0.341f, 0f))
        val second = loose("group", floatArrayOf(0.92f, 0.392f, 0f), idx = 1)
        val result = cluster(core("portrait", front), first, second)
        assertEquals(3, result.personCount)
    }

    @Test fun weakAttachmentsDoNotMoveTheIdentityOrBridgeToAnotherWeakFace() {
        val result = cluster(
            core("a", front), loose("b", floatArrayOf(0.70f, 0.7141f, 0f)),
            loose("c", floatArrayOf(0.40f, 0.9165f, 0f)),
        )
        assertEquals(2, result.personCount)
        assertEquals(result.assignments[0], result.assignments[1])
        assertNotEquals(result.assignments[1], result.assignments[2])
    }

    @Test fun matchingOutfitsTimeAndLocationCannotRescueWeakFaceEvidence() {
        fun event(face: ClusterFace, second: Long) =
            face.copy(timeSec = second, lat = 30.6, lon = 104.0, clothing = floatArrayOf(1f, 0f))

        val stranger = loose("stranger", floatArrayOf(0.40f, 0.9165f, 0f))
        val result = cluster(
            event(core("a", front), 10_000L), event(core("b", front), 10_005L),
            event(core("c", front), 10_010L), event(stranger, 10_015L),
        )
        assertEquals(2, result.personCount)
        assertNotEquals(result.assignments[0], result.assignments[3])
    }

    @Test fun denseIdsAreStableAcrossInputOrdersAndInvalidDescriptorsStaySeparate() {
        val faces = listOf(
            core("a", front), core("b", other), core("c", front), core("d", other),
            core("e", floatArrayOf(0f, 0f, 0f)), core("f", floatArrayOf(Float.NaN, 0f, 0f)),
            core("g", floatArrayOf(1f, 0f)),
        )
        val ids = cluster(*faces.toTypedArray()).assignments.toList()
        assertEquals(5, ids.distinct().size)
        assertEquals(ids, cluster(*faces.asReversed().toTypedArray()).assignments.reversed())
    }

    @Test fun identicalDistinctPhotoBurstsCanMergeInBatches() {
        val unit = FloatArray(128) { if (it == 0) 1f else 0f }
        val faces = Array(512) { core("image-$it", unit) }
        assertEquals(1, cluster(*faces).personCount)
    }
}
