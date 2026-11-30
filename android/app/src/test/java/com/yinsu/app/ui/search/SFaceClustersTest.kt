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

    @Test fun cannotLinkedWeakFacesFromDifferentPhotosCannotBothAttach() {
        val faces = listOf(core("anchor", front), loose("weak-a", front), loose("weak-b", front))
        assertEquals(1, FaceClusters.clusterSFace(faces).personCount)

        val result = FaceClusters.clusterSFace(
            faces,
            cannotLinks = listOf(("weak-a" to 0) to ("weak-b" to 0)),
        )
        assertEquals(2, result.personCount)
        assertEquals(result.assignments[0], result.assignments[1])
        assertNotEquals(result.assignments[1], result.assignments[2])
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

    @Test fun highConfidenceFragmentsOfSamePersonDoNotDeadlockEachOther() {
        // Two fragments both ~0.78-0.80 close to the main anchor (and to each other) used to
        // deadlock the 0.075 runner-up margin even though none of them ever co-occurred.
        val anchor = floatArrayOf(1f, 0f, 0f)
        val fragA = floatArrayOf(0.80f, 0.60f, 0f)
        val fragB = floatArrayOf(0.78f, 0f, 0.6258f)
        val result = cluster(
            core("m1", anchor), core("m2", anchor), core("m3", anchor),
            core("a1", fragA), core("a2", fragA),
            core("b1", fragB), core("b2", fragB),
        )
        assertEquals(1, result.personCount)
    }

    @Test fun userMustLinkMergesDistinctClustersWithoutBreakingSamePhotoRule() {
        val faces = listOf(
            core("a1", front), core("a2", front),
            core("b1", other), core("b2", other),
        )
        val merged = FaceClusters.clusterSFace(
            faces,
            mustLinks = listOf(("a1" to 0) to ("b1" to 0)),
        )
        assertEquals(1, merged.personCount)

        // Same-photo faces still cannot merge even if linked.
        val conflictFaces = listOf(core("same", front, idx = 0), core("same", other, idx = 1))
        val conflict = FaceClusters.clusterSFace(
            conflictFaces,
            mustLinks = listOf(("same" to 0) to ("same" to 1)),
        )
        assertEquals(2, conflict.personCount)
    }

    @Test fun sameEventClothingRescuesModerateFaceFragment() {
        val outfit = floatArrayOf(1f, 0f, 0f, 0f)
        val occluded = floatArrayOf(0.50f, 0.866f, 0f)
        val faces = listOf(
            core("p1", front).copy(timeSec = 10_000L, clothing = outfit),
            core("p2", front).copy(timeSec = 10_060L, clothing = outfit),
            core("p3", front).copy(timeSec = 10_120L, clothing = outfit),
            loose("p4", occluded).copy(timeSec = 10_180L, clothing = outfit),
        )
        val result = cluster(*faces.toTypedArray())
        assertEquals(1, result.personCount)
    }

    @Test fun userCannotLinkKeepsSimilarPeopleSeparate() {
        val nearTwin = floatArrayOf(0.95f, 0.3122f, 0f)
        val faces = listOf(
            core("a1", front), core("a2", front),
            core("b1", nearTwin), core("b2", nearTwin),
        )
        // Without cannot-link these very close faces merge.
        assertEquals(1, FaceClusters.clusterSFace(faces).personCount)

        // With user cannot-link, they must stay separate even though they never shared a photo.
        val separated = FaceClusters.clusterSFace(
            faces,
            cannotLinks = listOf(("a1" to 0) to ("b1" to 0)),
        )
        assertEquals(2, separated.personCount)
        assertEquals(separated.assignments[0], separated.assignments[1])
        assertEquals(separated.assignments[2], separated.assignments[3])
        assertNotEquals(separated.assignments[0], separated.assignments[2])
    }

    @Test fun multiPrototypeAfterMustLinkPullsInMatchingLooseAppearance() {
        val sunglasses = floatArrayOf(0f, 1f, 0f)
        val thirdPerson = floatArrayOf(0f, 0f, 1f)
        val faces = listOf(
            core("bare1", front), core("bare2", front),
            core("sun1", sunglasses), core("sun2", sunglasses),
            // A loose sunglasses shot that is orthogonal to bare-face mean after averaging,
            // plus an unrelated third person that must NOT get pulled in.
            loose("sun3", floatArrayOf(0.05f, 0.9987f, 0f)),
            core("other1", thirdPerson), core("other2", thirdPerson),
        )
        val merged = FaceClusters.clusterSFace(
            faces,
            mustLinks = listOf(("bare1" to 0) to ("sun1" to 0)),
        )
        assertEquals(2, merged.personCount)
        assertEquals(merged.assignments[0], merged.assignments[2])
        assertEquals(merged.assignments[0], merged.assignments[4])
        assertNotEquals(merged.assignments[0], merged.assignments[5])
    }

    @Test fun establishedReconciliationMergesTwinAppearancesViaSharedConflictExemption() {
        // Two lookalike sisters who appear together in both bare-headed and hatted photos:
        // cos(A_bare, A_hat) = 0.667, cos(B_bare, B_hat) = 0.667,
        // cos(A_bare, B_bare) = 0.613 (co-occurring), cos(A_bare, B_hat) = 0.280 (disamb = 0.387).
        val sABare = floatArrayOf(0.80f, 0.44f, 0.408f, 0f)
        val sBBare = floatArrayOf(0.80f, -0.44f, 0.408f, 0f)
        val sAHat = floatArrayOf(0.80f, 0.44f, -0.408f, 0f)
        val sBHat = floatArrayOf(0.80f, -0.44f, -0.408f, 0f)
        val faces = buildList {
            for (k in 0 until 5) {
                add(core("bare-$k", sABare, idx = 0))
                add(core("bare-$k", sBBare, idx = 1))
                add(core("hat-$k", sAHat, idx = 0))
                add(core("hat-$k", sBHat, idx = 1))
            }
        }
        val result = cluster(*faces.toTypedArray())
        assertEquals(2, result.personCount)
        // Sister A bare == Sister A hat, Sister B bare == Sister B hat, and A != B.
        assertEquals(result.assignments[0], result.assignments[2])
        assertEquals(result.assignments[1], result.assignments[3])
        assertNotEquals(result.assignments[0], result.assignments[1])
    }

    @Test fun establishedReconciliationRejectsLowSimilarityDifferentPeople() {
        // Two different people (~0.50 normalized centroid cosine, different days) must NOT merge.
        val faces = buildList {
            for (k in 0 until 6) {
                val a = FloatArray(14).apply { this[0] = 0.81f; this[2 + k] = 0.5864f }
                val b = FloatArray(14).apply { this[0] = 0.81f * 0.54f; this[1] = 0.81f * 0.8417f; this[8 + k] = 0.5864f }
                add(core("day1-$k", a).copy(timeSec = 10_000L + k * 60))
                add(core("day2-$k", b).copy(timeSec = 200_000L + k * 60))
            }
        }
        val result = cluster(*faces.toTypedArray())
        assertEquals(2, result.personCount)
    }

    @Test fun establishedReconciliationMergesSamePersonAcrossDaysWhenUnambiguous() {
        // Same person photographed on different days (e.g. daytime vs nighttime with clear glasses,
        // ~0.60 normalized centroid cosine, zero competitors) merges automatically.
        val faces = buildList {
            for (k in 0 until 6) {
                val a = FloatArray(14).apply { this[0] = 0.81f; this[2 + k] = 0.5864f }
                val b = FloatArray(14).apply { this[0] = 0.81f * 0.65f; this[1] = 0.81f * 0.7599f; this[8 + k] = 0.5864f }
                add(core("day1-$k", a).copy(timeSec = 10_000L + k * 60))
                add(core("day2-$k", b).copy(timeSec = 200_000L + k * 60))
            }
        }
        val result = cluster(*faces.toTypedArray())
        assertEquals(1, result.personCount)
    }

    @Test fun establishedReconciliationMergesSameOutingOccludedSequence() {
        // Same person wearing a hoodie/sunglasses during the same outing (~0.58 normalized centroid
        // cosine, realistic intra-cluster variance so Pass 2 leaves them split, 0 competitors).
        val faces = buildList {
            for (k in 0 until 6) {
                val bare = FloatArray(14).apply { this[0] = 0.81f; this[2 + k] = 0.5864f }
                val hoodie = FloatArray(14).apply { this[0] = 0.81f * 0.63f; this[1] = 0.81f * 0.7766f; this[8 + k] = 0.5864f }
                add(core("trip-a-$k", bare).copy(timeSec = 50_000L + k * 60))
                add(core("trip-b-$k", hoodie).copy(timeSec = 51_000L + k * 60))
            }
        }
        val result = cluster(*faces.toTypedArray())
        assertEquals(1, result.personCount)
    }

    @Test fun establishedClothingRescueRespectsOutfitClash() {
        val outfit = floatArrayOf(1f, 0f, 0f, 0f)
        val personA = floatArrayOf(1f, 0f, 0f, 0f)
        val personB = floatArrayOf(0.51f, 0.8602f, 0f, 0f)
        val bystander = floatArrayOf(0f, 0f, 1f, 0f)
        // A and bystander appear together wearing the same uniform -> outfit clash disables clothing boost.
        val faces = buildList {
            add(core("group-clash", personA, idx = 0).copy(timeSec = 60_000L, clothing = outfit))
            add(core("group-clash", bystander, idx = 1).copy(timeSec = 60_000L, clothing = outfit))
            for (k in 0 until 5) {
                add(core("a-$k", personA).copy(timeSec = 60_100L + k * 60, clothing = outfit))
                add(core("b-$k", personB).copy(timeSec = 60_500L + k * 60, clothing = outfit))
            }
        }
        val result = cluster(*faces.toTypedArray())
        assertNotEquals(result.assignments[0], result.assignments[3])
    }

    @Test fun sameDaySameCityContextBridgesSunglassesAndBareFaceWithoutFalseMergingDifferentCities() {
        // Outdoor sunglasses vs evening clear-face (~0.49 normalized centroid cosine, 5h apart).
        fun buildFaces(cityB: String, timeOffsetSec: Long) = buildList {
            for (k in 0 until 6) {
                val sun = FloatArray(14).apply { this[0] = 0.81f; this[2 + k] = 0.5864f }
                val clear = FloatArray(14).apply {
                    this[0] = 0.81f * 0.535f
                    this[1] = 0.81f * 0.8448f
                    this[8 + k] = 0.5864f
                }
                add(core("day-$k", sun).copy(timeSec = 50_000L + k * 60, city = "酒泉市"))
                add(core("eve-$k", clear).copy(timeSec = 50_000L + timeOffsetSec + k * 60, city = cityB))
            }
        }
        // Same day (5h) + same city -> merges into 1 person!
        assertEquals(1, cluster(*buildFaces("酒泉市", 5L * 3600L).toTypedArray()).personCount)
        // Different city on same day -> stays 2!
        assertEquals(2, cluster(*buildFaces("深圳市", 5L * 3600L).toTypedArray()).personCount)
        // Different day (> 16h) in same city -> stays 2!
        assertEquals(2, cluster(*buildFaces("酒泉市", 30L * 3600L).toTypedArray()).personCount)
    }

    @Test fun onlyEstablishedGroupCanAbsorbFragmentsAndRescueLooseFaces() {
        // Use only loose faces so initial attachment has no core targets. At 0.63, the
        // two-face fragment can be absorbed, but cannot pass the final prototype gate for a five-photo target.
        val fragment = floatArrayOf(0.63f, 0.7766f, 0f)
        val matureWithFragment = List(5) { loose("anchor-$it", front) } +
            listOf(loose("fragment-a", fragment), loose("fragment-b", fragment))
        assertEquals(1, cluster(*matureWithFragment.toTypedArray()).personCount)

        val singleton = floatArrayOf(0.55f, 0f, 0.8352f)
        val matureWithSingleton = List(15) { loose("anchor-$it", front) } + loose("singleton", singleton)
        assertEquals(1, cluster(*matureWithSingleton.toTypedArray()).personCount)
    }

    @Test fun smallFragmentKeepsConflictingRunnerUpRegardlessOfCandidateOrder() {
        // The available target scores 0.63, but the blocked identity scores 0.61. With five
        // photos per target, the final prototype pass also cannot accept a 0.63 match.
        val blockedVec = floatArrayOf(0.61f, 0.7924f, 0f)
        val targetVec = floatArrayOf(0.63f, 0f, 0.7766f)
        for (blockedSortsFirst in listOf(true, false)) {
            val blockedPrefix = if (blockedSortsFirst) "a" else "b"
            val targetPrefix = if (blockedSortsFirst) "b" else "a"
            val faces = List(5) { core("$blockedPrefix-$it", blockedVec) } +
                List(5) { core("$targetPrefix-$it", targetVec) } +
                listOf(loose("fragment-a", front), loose("fragment-b", front))
            val result = FaceClusters.clusterSFace(
                faces,
                cannotLinks = listOf(("$blockedPrefix-0" to 0) to ("fragment-a" to 0)),
            )
            assertEquals("blocked candidate sorts first: $blockedSortsFirst", 3, result.personCount)
            assertEquals(result.assignments[10], result.assignments[11])
            assertNotEquals(result.assignments[0], result.assignments[10])
            assertNotEquals(result.assignments[5], result.assignments[10])
        }
    }

    @Test fun postReconciliationMultiPrototypeRescuesLooseFacesRejectedDuringSplit() {
        // Person A has two established appearances (8 bare + 8 hat = 16 photos, merged by
        // established reconciliation); a loose face sitting right between bare and hat was
        // rejected during Pass 3 on margin while bare and hat were separate, but attaches cleanly
        // once they merge into one well-established person!
        val bare = FloatArray(20).apply { this[0] = 0.81f }
        val hat = FloatArray(20).apply { this[0] = 0.81f * 0.65f; this[1] = 0.81f * 0.7599f }
        val faces = buildList {
            for (k in 0 until 8) {
                val a = bare.copyOf().apply { this[2 + k] = 0.5864f }
                val b = hat.copyOf().apply { this[10 + k] = 0.5864f }
                add(core("bare-$k", a).copy(timeSec = 10_000L + k * 60))
                add(core("hat-$k", b).copy(timeSec = 20_000L + k * 60))
            }
            // Loose face equidistant to bare and hat (cos ~0.58 to each) + an unrelated stranger on dim 19.
            val between = FloatArray(20).apply { this[0] = 0.56f; this[1] = 0.25f; this[18] = 0.79f }
            val stranger = FloatArray(20).apply { this[19] = 1f }
            add(loose("between", between))
            add(loose("stranger", stranger))
        }
        val result = cluster(*faces.toTypedArray())
        assertEquals(2, result.personCount)
        assertEquals(result.assignments[0], result.assignments[16])
        assertNotEquals(result.assignments[0], result.assignments[17])
    }
}
