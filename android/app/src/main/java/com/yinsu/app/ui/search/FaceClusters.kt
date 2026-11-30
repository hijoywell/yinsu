package com.yinsu.app.ui.search

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

internal data class ClusterFace(
    val uri: String,
    val idx: Int,
    val embedding: FloatArray,
    val quality: Float = 1f,
    val isCore: Boolean = true,
    val timeSec: Long? = null,
    val lat: Double? = null,
    val lon: Double? = null,
    val clothing: FloatArray? = null,
    val city: String? = null,
)

internal data class FaceClusterResult(
    val assignments: IntArray,
    val personCount: Int,
)

/** Knobs of the context-rescue pass. Defaults are the shipped values; the tuning harness varies them. */
internal data class ClusterTuning(
    val maxFragmentPhotos: Int = FaceClusters.MAX_FRAGMENT_PHOTOS,
    val eventWindowSec: Long = FaceClusters.EVENT_WINDOW_SEC,
    val contextMergeThreshold: Float = FaceClusters.CONTEXT_MERGE_THRESHOLD,
    val contextMargin: Float = FaceClusters.CONTEXT_MARGIN,
    val contextFaceFloor: Float = FaceClusters.CONTEXT_FACE_FLOOR,
    val burstFaceFloor: Float = FaceClusters.BURST_FACE_FLOOR,
    val clothingMatchThreshold: Float = FaceClusters.CLOTHING_MATCH_THRESHOLD,
    /** Cluster similarity above which a same-photo conflict is ignored (lookalike faces polluting a cluster). */
    val cannotLinkOverride: Float = FaceClusters.SAME_PHOTO_OVERRIDE_THRESHOLD,
    /** Final fusion of complete clusters by centroid; <= 0 disables the pass. */
    val finalFusionThreshold: Float = FaceClusters.DEFAULT_FUSION_THRESHOLD,
)

/**
 * [cluster] is the legacy five-pass pipeline for 5-point aligned 512-d InsightFace w600k_mbf.
 * [clusterSFace] has independent thresholds and never uses the legacy context or conflict override.
 * Legacy passes:
 * 1. Core tight UPGMA: merges high-quality core faces via unnormalized mean dot product
 *    (exact group-average cosine), naturally resisting snowball chaining.
 * 2. Core centroid fusion: merges split sub-clusters of the same person (e.g. bare face vs
 *    sunglasses / hat) via L2-normalized centroid cosine while strictly enforcing same-photo
 *    Cannot-Link so lookalike family members who appear together stay separate.
 * 3. Non-core attachment: attaches profile / lower-quality faces to the nearest core centroid
 *    without drifting it; remaining unattached non-core faces cluster conservatively.
 * 4. Context rescue (date + GPS + clothing): rescues small occluded fragments (sunglasses, hats,
 *    profiles, bursts) back into their main person cluster within the same outing when clothing
 *    matches strongly, face similarity passes a safety floor, no same-event outfit clash ("撞衫")
 *    is detected, and the match is unambiguous over runner-up people.
 * 5. Final fusion: once every group is complete, whole clusters are compared by centroid again.
 *    Occluded groups are compared piecemeal above, which under-sells them, and a lookalike's face
 *    inside the main group can veto the merge through the same-photo rule; at this level the
 *    comparison is reliable, so a clear match overrides that veto.
 */
internal object FaceClusters {
    const val DEFAULT_CORE_THRESHOLD = 0.40f
    const val DEFAULT_CENTROID_MERGE_THRESHOLD = 0.48f
    const val DEFAULT_ATTACH_THRESHOLD = 0.42f
    // Calibrated for 512-d w600k_mbf: different people (even lookalike sisters) measure <0.58;
    // >=0.68 in the same photo indicates a collage/mirror/repeated thumbnail of the SAME person.
    const val SAME_PHOTO_OVERRIDE_THRESHOLD = 0.68f
    // Final fusion of whole clusters: a person's occluded groups (hat, profile) measure 0.72-0.76
    // against their main group on w600k_mbf, lookalike siblings 0.54, other people < 0.40.
    const val DEFAULT_FUSION_THRESHOLD = 0.65f

    const val EVENT_WINDOW_SEC = 4L * 3600L        // 4 hours = same outing / outfit
    const val BURST_WINDOW_SEC = 90L               // 90 seconds = continuous burst sequence
    const val EVENT_MAX_KM = 10.0                  // 10 km GPS radius when both coords exist
    const val OUTFIT_CLASH_THRESHOLD = 0.72f       // same-photo people wearing matching outfits
    const val CLOTHING_MATCH_THRESHOLD = 0.78f     // high-confidence torso color/pattern match
    const val CONTEXT_FACE_FLOOR = 0.26f           // minimum face similarity to allow clothing rescue
    const val BURST_FACE_FLOOR = 0.34f             // minimum face similarity for 90s burst rescue
    const val CONTEXT_MERGE_THRESHOLD = 0.42f      // combined context score threshold
    const val CONTEXT_MARGIN = 0.08f               // required lead over second-best person
    const val MAX_FRAGMENT_PHOTOS = 12             // only small occluded fragments get context-rescued

    private class Cluster(
        val members: MutableList<Int>,
        val uris: HashSet<String>,
        val sum: FloatArray,
        val mean: FloatArray,
        val centroid: FloatArray,
        var active: Boolean = true,
        var bestPartner: Int = -1,
        var bestSim: Float = -1f,
    )

    fun cluster(
        faces: List<ClusterFace>,
        coreThreshold: Float = DEFAULT_CORE_THRESHOLD,
        centroidMergeThreshold: Float = DEFAULT_CENTROID_MERGE_THRESHOLD,
        attachThreshold: Float = DEFAULT_ATTACH_THRESHOLD,
        tuning: ClusterTuning = ClusterTuning(),
    ): FaceClusterResult {
        if (faces.isEmpty()) return FaceClusterResult(IntArray(0), 0)
        if (faces.size == 1) return FaceClusterResult(intArrayOf(0), 1)

        val normEmbs = faces.map { normalizedCopy(it.embedding) }
        val coreIndices = faces.indices.filter { faces[it].isCore }.ifEmpty { faces.indices.toList() }
        val isCoreSet = coreIndices.toHashSet()
        val nonCoreIndices = faces.indices.filterNot { it in isCoreSet }

        val coreClusters = ArrayList<Cluster>(coreIndices.size)
        for (idx in coreIndices) {
            val emb = normEmbs[idx]
            coreClusters.add(
                Cluster(
                    members = mutableListOf(idx),
                    uris = hashSetOf(faces[idx].uri),
                    sum = emb.copyOf(),
                    mean = emb.copyOf(),
                    centroid = emb.copyOf(),
                ),
            )
        }
        // Pass 1: exact average-linkage (UPGMA) on core faces.
        mergePass(coreClusters, useNormalizedCentroid = false, threshold = coreThreshold, override = tuning.cannotLinkOverride)
        // Pass 2: fuse split sub-clusters of the same person (sunglasses/hats) via normalized centroids.
        mergePass(coreClusters, useNormalizedCentroid = true, threshold = centroidMergeThreshold, override = tuning.cannotLinkOverride)

        val liveCores = coreClusters.filter { it.active }

        // Pass 3: attach non-core faces to core centroids without drifting them.
        val unattached = mutableListOf<Int>()
        for (idx in nonCoreIndices.sortedByDescending { faces[it].quality }) {
            val emb = normEmbs[idx]
            val uri = faces[idx].uri
            var bestCluster: Cluster? = null
            var bestSim = -1f
            for (c in liveCores) {
                val sim = cosine(emb, c.centroid)
                if (sim <= bestSim) continue
                if (sim < SAME_PHOTO_OVERRIDE_THRESHOLD && uri in c.uris) continue
                bestSim = sim
                bestCluster = c
            }
            if (bestCluster != null && bestSim >= attachThreshold) {
                bestCluster.members.add(idx)
                bestCluster.uris.add(uri)
            } else {
                unattached.add(idx)
            }
        }

        val allClusters = ArrayList<Cluster>(liveCores.size + unattached.size)
        allClusters.addAll(liveCores)
        if (unattached.isNotEmpty()) {
            val leftover = ArrayList<Cluster>(unattached.size)
            for (idx in unattached) {
                val emb = normEmbs[idx]
                leftover.add(
                    Cluster(
                        members = mutableListOf(idx),
                        uris = hashSetOf(faces[idx].uri),
                        sum = emb.copyOf(),
                        mean = emb.copyOf(),
                        centroid = emb.copyOf(),
                    ),
                )
            }
            mergePass(leftover, useNormalizedCentroid = false, threshold = max(coreThreshold, attachThreshold), override = tuning.cannotLinkOverride)
            allClusters.addAll(leftover.filter { it.active })
        }

        // Pass 4: rescue small occluded fragments (sunglasses, hats, bursts) via same-event clothing & time.
        rescueFragmentsWithContext(faces, normEmbs, allClusters, tuning)
        val finalClusters = allClusters.filter { it.active }.toMutableList()

        // Pass 5: fuse complete clusters by centroid. A person's sub-clusters are compared piecemeal
        // above, which under-sells an occluded group; once each group is whole the comparison is reliable.
        if (tuning.finalFusionThreshold > 0f && finalClusters.size > 1) {
            for (c in finalClusters) refreshCentroid(c, normEmbs)
            mergePass(finalClusters, useNormalizedCentroid = true, threshold = tuning.finalFusionThreshold, override = tuning.cannotLinkOverride)
            finalClusters.removeAll { !it.active }
        }

        // Deterministic ordering: most distinct photos first, then highest face quality, then earliest index.
        finalClusters.sortWith(
            compareByDescending<Cluster> { it.uris.size }
                .thenByDescending { c -> c.members.maxOf { faces[it].quality } }
                .thenBy { c -> c.members.min() },
        )

        val assignments = IntArray(faces.size)
        finalClusters.forEachIndexed { personId, cluster ->
            for (memberIdx in cluster.members) {
                assignments[memberIdx] = personId
            }
        }
        return FaceClusterResult(assignments, finalClusters.size)
    }

    // Conservative SFace cosine gates. These are clustering defaults, not a pair-verification
    // threshold: false joins persist across an album, so prefer a split when evidence is weak.
    private const val SFACE_CORE_AVERAGE = 0.64f
    private const val SFACE_FRAGMENT_CENTROID = 0.53f
    private const val SFACE_FRAGMENT_AVERAGE = 0.46f
    private const val SFACE_SINGLE_ANCHOR_AVERAGE = 0.60f
    private const val SFACE_SINGLE_ANCHOR_HIGH_CENTROID = 0.66f
    private const val SFACE_SINGLE_ANCHOR_HIGH_AVERAGE = 0.50f
    private const val SFACE_HIGH_CONFIDENCE_CENTROID = 0.70f
    private const val SFACE_FRAGMENT_MARGIN = 0.075f
    private const val SFACE_CO_OCCURRENCE_MARGIN = 0.04f
    private const val SFACE_ATTACH_CENTROID = 0.57f
    private const val SFACE_ATTACH_AVERAGE = 0.48f
    private const val SFACE_ATTACH_MARGIN = 0.10f
    private const val SFACE_NON_CORE_AVERAGE = 0.73f
    private const val SFACE_CONTEXT_FACE_FLOOR = 0.45f
    private const val SFACE_BURST_FACE_FLOOR = 0.50f
    private const val SFACE_MAX_CONTEXT_FRAGMENT_PHOTOS = 24
    private const val SFACE_LARGE_FRAGMENT_CLOTH_THRESHOLD = 0.85f
    private const val SFACE_LARGE_FRAGMENT_FACE_FLOOR = 0.52f
    private const val SFACE_COMPLETE_CENTROID = 0.68f
    private const val SFACE_COMPLETE_BYPASS_CENTROID = 0.72f
    private const val SFACE_ESTABLISHED_MIN_PHOTOS = 5
    private const val SFACE_ESTABLISHED_GENERAL_CENTROID = 0.56f
    private const val SFACE_ESTABLISHED_EVENT_CENTROID = 0.56f
    private const val SFACE_ESTABLISHED_EVENT_HIGH_MARGIN_CENTROID = 0.53f
    private const val SFACE_ESTABLISHED_HIGH_MARGIN = 0.15f
    private const val SFACE_ESTABLISHED_CLOTH_CENTROID = 0.48f
    private const val SFACE_ESTABLISHED_CLOTH_THRESHOLD = 0.78f
    private const val SFACE_ESTABLISHED_MARGIN = 0.08f
    private const val SFACE_ESTABLISHED_MIN_AVG_PAIRWISE = 0.28f
    private const val SFACE_ABSORB_SMALL_CENTROID = 0.62f
    private const val SFACE_ABSORB_SMALL_MARGIN = 0.12f
    private const val SFACE_ABSORB_SMALL_AVG = 0.35f
    private const val SFACE_SAME_DAY_LOC_WINDOW_SEC = 16L * 3600L
    private const val SFACE_SAME_DAY_LOC_MAX_KM = 50.0
    private const val SFACE_SAME_DAY_LOC_CENTROID = 0.47f
    private const val SFACE_SAME_DAY_LOC_AVG = 0.25f
    private const val SFACE_SAME_DAY_LOC_SMALL_GAP = 0.12f
    private const val SFACE_FINAL_ATTACH_HIGH = 0.58f
    private const val SFACE_FINAL_ATTACH_HIGH_MARGIN = 0.10f
    private const val SFACE_FINAL_ATTACH_MED = 0.54f
    private const val SFACE_FINAL_ATTACH_MED_MARGIN = 0.12f
    private const val SFACE_FINAL_ATTACH_SMALL_TARGET = 0.64f
    private const val SFACE_FINAL_ATTACH_MIN_LARGE = 15
    private const val SFACE_FINAL_ATTACH_EXCL_MARGIN = 0.14f
    private const val SFACE_FINAL_ATTACH_BURST = 0.48f
    private const val SFACE_SUBPROTO_MAX = 5
    private const val SFACE_SUBPROTO_DIVERSITY = 0.72f
    private const val SFACE_SUBPROTO_NBR_SIM = 0.65f
    private const val SFACE_SUBPROTO_MIN_NBRS = 3
    private const val SFACE_MAX_PROTOTYPES = 4
    private const val SFACE_PROTOTYPE_DIVERSITY = 0.82f
    private const val SFACE_PROTO_ATTACH_CENTROID = 0.64f

    private class SFaceGroup(index: Int, uri: String, val mean: FloatArray) {
        val members = mutableListOf(index)
        val uris = hashSetOf(uri)
        val prototypes = mutableListOf<FloatArray>().apply {
            if (mean.isNotEmpty()) add(mean.copyOf())
        }
        var anchorCount = 1
            private set
        var meanLength = 1f
            private set

        fun unitCentroid(): FloatArray? {
            if (mean.isEmpty() || meanLength <= 1e-6f) return null
            return FloatArray(mean.size) { mean[it] / meanLength }
        }

        fun addPrototype(unitVec: FloatArray) {
            if (unitVec.isEmpty() || prototypes.size >= SFACE_MAX_PROTOTYPES) return
            if (prototypes.any { it.size == unitVec.size && cosine(it, unitVec) >= SFACE_PROTOTYPE_DIVERSITY }) return
            prototypes.add(unitVec.copyOf())
        }

        fun merge(other: SFaceGroup) {
            val otherCentroid = other.unitCentroid()
            val total = anchorCount + other.anchorCount
            var squares = 0f
            for (d in mean.indices) {
                val value = (mean[d] * anchorCount + other.mean[d] * other.anchorCount) / total
                mean[d] = value
                squares += value * value
            }
            meanLength = sqrt(squares)
            anchorCount = total
            members.addAll(other.members)
            uris.addAll(other.uris)
            if (otherCentroid != null) addPrototype(otherCentroid)
            for (proto in other.prototypes) addPrototype(proto)
        }

        fun setWeightedCentroid(unitVec: FloatArray) {
            if (unitVec.size != mean.size) return
            for (d in mean.indices) mean[d] = unitVec[d]
            meanLength = 1f
            addPrototype(unitVec)
        }
    }

    private data class SFaceAttachment(val index: Int, val target: Int, val similarity: Float)

    /** Clusters SFace descriptors; returns dense person IDs in the caller's input order. */
    fun clusterSFace(
        faces: List<ClusterFace>,
        mustLinks: Collection<Pair<Pair<String, Int>, Pair<String, Int>>> = emptyList(),
        cannotLinks: Collection<Pair<Pair<String, Int>, Pair<String, Int>>> = emptyList(),
    ): FaceClusterResult {
        if (faces.isEmpty()) return FaceClusterResult(IntArray(0), 0)
        val order = faces.indices.sortedWith(compareBy<Int> { faces[it].uri }.thenBy { faces[it].idx })
        val cannotLinkMap = buildCannotLinkMap(faces, cannotLinks)
        val cores = ArrayList<SFaceGroup>()
        val loose = ArrayList<SFaceGroup>()
        val invalid = ArrayList<SFaceGroup>()
        val units = arrayOfNulls<FloatArray>(faces.size)
        for (i in order) {
            val face = faces[i]
            val unit = normalizedSFace(face.embedding)
            units[i] = unit
            val group = SFaceGroup(i, face.uri, unit?.copyOf() ?: FloatArray(0))
            when {
                unit == null -> invalid.add(group)
                face.isCore -> cores.add(group)
                else -> loose.add(group)
            }
        }

        // Reliable, mutually preferred groups form first. A softer centroid pass can then join
        // distinct-photo fragments, but requires average cross-group support as well as uniqueness.
        val seeds = mergeSFaceGroups(cores, SFACE_CORE_AVERAGE, cannotLinkMap = cannotLinkMap)
        val identities = mergeSFaceGroups(seeds, SFACE_FRAGMENT_CENTROID, reconcile = true, cannotLinkMap = cannotLinkMap)

        // Attach weak inputs against frozen anchors. Neither an attachment nor its metadata can
        // move a centroid, create a bridge, or make the next attachment score higher.
        val proposals = loose.mapNotNull { face -> proposeSFaceAttachment(face, identities, cannotLinkMap) }
        val winners = proposals.groupBy { it.target to faces[it.index].uri }.values.mapNotNull { samePhoto ->
            val best = samePhoto.maxBy { it.similarity }
            best.takeUnless {
                samePhoto.any { other -> other !== best && best.similarity - other.similarity < SFACE_CO_OCCURRENCE_MARGIN }
            }
        }
        // Different-photo winners can still conflict. Prefer the stronger proposal and recheck
        // against members accepted since scoring, without updating the frozen anchor mean.
        val orderedWinners = if (cannotLinkMap.isEmpty()) winners else winners.sortedByDescending { it.similarity }
        val attached = HashSet<Int>()
        for (best in orderedWinners) {
            val target = identities[best.target]
            val forbidden = cannotLinkMap[best.index]
            if (forbidden != null && target.members.any { it in forbidden }) continue
            if (target.uris.add(faces[best.index].uri)) {
                target.members.add(best.index)
                attached.add(best.index)
            }
        }
        val unassigned = loose.filter { it.members.single() !in attached }
        val unassignedGroups = mergeSFaceGroups(unassigned, SFACE_NON_CORE_AVERAGE, cannotLinkMap = cannotLinkMap)
        // Allow established identities and loose-only groups to reconcile at high centroid cosine
        // (e.g. a person's side-profile/sunglasses group from another day) while keeping strict
        // same-photo cannot-link and co-occurrence margin protections.
        val reconciled = mergeSFaceGroups(
            identities + unassignedGroups,
            SFACE_HIGH_CONFIDENCE_CENTROID,
            reconcile = true,
            cannotLinkMap = cannotLinkMap,
        )
        val rescued = rescueSFaceWithContext(reconciled, faces, units, cannotLinkMap)
        val complete = reconcileCompleteSFaceGroups(rescued, faces, units, cannotLinkMap)
        val established = reconcileEstablishedSFaceGroups(complete, faces, units, cannotLinkMap)
        val linked = if (mustLinks.isEmpty()) {
            established
        } else {
            val merged = applyMustLinks(established, faces, units, mustLinks, cannotLinkMap)
            rescueWithPrototypes(merged, faces, units, cannotLinkMap)
        }
        val finalGroups = linked + invalid

        // URI + face index stabilize person IDs for equally sized and equally good clusters when
        // callers supply the same photo set in a different order.
        val ranked = finalGroups.sortedWith(
            compareByDescending<SFaceGroup> { it.members.size }
                .thenByDescending { group ->
                    group.members.maxOf { faces[it].quality.takeIf { q -> q.isFinite() } ?: 0f }
                }
                .thenBy { faces[it.members.first()].uri }
                .thenBy { faces[it.members.first()].idx },
        )
        val assignments = IntArray(faces.size)
        ranked.forEachIndexed { person, group ->
            for (member in group.members) assignments[member] = person
        }
        return FaceClusterResult(assignments, ranked.size)
    }

    /**
     * Automatically reconciles established multi-photo person clusters (>= 5 distinct photos)
     * that were split by sunglasses, hats, lighting, or co-occurring lookalike deadlocks.
     *
     * Key guards that keep lookalike siblings/strangers separate:
     *  - Only compares established clusters against each other so tiny 2-4 photo fragments cannot
     *    hijack `best` or deadlock the runner-up margin of real identities.
     *  - Requires mutual-best preference, runner-up margin >= 0.08, and average pairwise cosine >= 0.28.
     *  - Co-occurring lookalike disambiguation with shared-conflict exemption: if cluster C shares
     *    a photo with A ONLY, B must beat C by >= 0.08 (proving B belongs to A, not C). If C shares
     *    photos with BOTH A and B, C is provably a distinct third person and cannot veto A + B.
     *  - Same-outing clothing rescue (respecting outfit-clash detection) joins occluded sequences
     *    worn during the same event.
     */
    private fun reconcileEstablishedSFaceGroups(
        groups: List<SFaceGroup>,
        faces: List<ClusterFace>,
        units: Array<FloatArray?>,
        cannotLinkMap: Map<Int, HashSet<Int>>,
    ): List<SFaceGroup> {
        val established = ArrayList<SFaceGroup>()
        val smaller = ArrayList<SFaceGroup>()
        for (g in groups) {
            if (g.uris.size >= SFACE_ESTABLISHED_MIN_PHOTOS) {
                weightedUnitCentroid(g.members, faces, units)?.let { g.setWeightedCentroid(it) }
                established.add(g)
            } else {
                smaller.add(g)
            }
        }
        if (established.isEmpty()) return groups
        val clashed by lazy(LazyThreadSafetyMode.NONE) { computeOutfitClashes(faces) }

        fun sameOutingInfo(a: SFaceGroup, b: SFaceGroup): Pair<Boolean, Float> {
            var sameEvent = false
            var bestCloth = -1f
            for (fi in a.members) {
                val ff = faces[fi]
                if ((ff.timeSec ?: 0L) <= 0L) continue
                for (ti in b.members) {
                    val tf = faces[ti]
                    if (!isSameEvent(ff, tf, EVENT_WINDOW_SEC)) continue
                    sameEvent = true
                    if (!clashed[fi] && !clashed[ti]) {
                        val fc = ff.clothing
                        val tc = tf.clothing
                        if (fc != null && tc != null) {
                            bestCloth = max(bestCloth, ClothingDescriptor.similarity(fc, tc))
                        }
                    }
                }
            }
            return sameEvent to bestCloth
        }

        fun avgPairwiseCosine(a: SFaceGroup, b: SFaceGroup): Float {
            var sum = 0.0
            var count = 0
            for (fi in a.members) {
                val fu = units[fi] ?: continue
                for (ti in b.members) {
                    val tu = units[ti] ?: continue
                    if (fu.size != tu.size) continue
                    sum += cosine(fu, tu)
                    count++
                }
            }
            return if (count > 0) (sum / count).toFloat() else -1f
        }

        fun mergeMutualEstablished() {
            while (established.size > 1) {
                val n = established.size
                val centroids = Array(n) { i -> established[i].unitCentroid() }
                val sim = Array(n) { FloatArray(n) { -1f } }
                val conflict = Array(n) { BooleanArray(n) }
                for (i in 0 until n) {
                    val ci = centroids[i] ?: continue
                    for (j in i + 1 until n) {
                        val cj = centroids[j] ?: continue
                        if (ci.size != cj.size) continue
                        val s = cosine(ci, cj)
                        sim[i][j] = s
                        sim[j][i] = s
                        val c = groupsConflict(established[i], established[j], cannotLinkMap)
                        conflict[i][j] = c
                        conflict[j][i] = c
                    }
                }
                val best = IntArray(n) { -1 }
                val bestSim = FloatArray(n) { -1f }
                val secondSim = FloatArray(n) { -1f }
                for (i in 0 until n) {
                    for (j in 0 until n) {
                        if (i == j || conflict[i][j]) continue
                        val s = sim[i][j]
                        if (s > bestSim[i] || (s == bestSim[i] && (i xor j) < (i xor best[i]))) {
                            secondSim[i] = bestSim[i]
                            bestSim[i] = s
                            best[i] = j
                        } else if (s > secondSim[i]) {
                            secondSim[i] = s
                        }
                    }
                }

                data class MergeOp(val i: Int, val j: Int, val score: Float)
                val ops = mutableListOf<MergeOp>()
                for (i in 0 until n) {
                    val j = best[i]
                    if (j <= i || best[j] != i) continue
                    val s = bestSim[i]
                    if (s < SFACE_ESTABLISHED_CLOTH_CENTROID) continue
                    val gapI = s - secondSim[i]
                    val gapJ = s - secondSim[j]
                    if (gapI < SFACE_ESTABLISHED_MARGIN || gapJ < SFACE_ESTABLISHED_MARGIN) continue
                    val (sameEvent, bestCloth) = sameOutingInfo(established[i], established[j])
                    val highMarginEvent = sameEvent &&
                        s >= SFACE_ESTABLISHED_EVENT_HIGH_MARGIN_CENTROID &&
                        gapI >= SFACE_ESTABLISHED_HIGH_MARGIN &&
                        gapJ >= SFACE_ESTABLISHED_HIGH_MARGIN
                    val qualifies = s >= SFACE_ESTABLISHED_GENERAL_CENTROID ||
                        (sameEvent && s >= SFACE_ESTABLISHED_EVENT_CENTROID) ||
                        highMarginEvent ||
                        (bestCloth >= SFACE_ESTABLISHED_CLOTH_THRESHOLD && s >= SFACE_ESTABLISHED_CLOTH_CENTROID)
                    if (!qualifies) continue

                    // Disambiguate against every co-occurring lookalike C that conflicts with
                    // exactly ONE of (i, j); a shared enemy C conflicting with BOTH cannot own either.
                    var unambiguous = true
                    for (c in 0 until n) {
                        if (c == i || c == j) continue
                        if (conflict[i][c] && !conflict[j][c] && s - sim[j][c] < SFACE_ESTABLISHED_MARGIN) {
                            unambiguous = false
                            break
                        }
                        if (conflict[j][c] && !conflict[i][c] && s - sim[i][c] < SFACE_ESTABLISHED_MARGIN) {
                            unambiguous = false
                            break
                        }
                    }
                    if (!unambiguous) continue
                    if (avgPairwiseCosine(established[i], established[j]) < SFACE_ESTABLISHED_MIN_AVG_PAIRWISE) continue
                    ops += MergeOp(i, j, s)
                }
                if (ops.isEmpty()) break
                ops.sortByDescending { it.score }
                val used = BooleanArray(n)
                val consumed = BooleanArray(n)
                var mergedAny = false
                for (op in ops) {
                    if (used[op.i] || used[op.j]) continue
                    val keep = if (established[op.i].uris.size >= established[op.j].uris.size) op.i else op.j
                    val drop = if (keep == op.i) op.j else op.i
                    established[keep].merge(established[drop])
                    weightedUnitCentroid(established[keep].members, faces, units)
                        ?.let { established[keep].setWeightedCentroid(it) }
                    used[op.i] = true
                    used[op.j] = true
                    consumed[drop] = true
                    mergedAny = true
                }
                if (!mergedAny) break
                val next = established.filterIndexed { idx, _ -> !consumed[idx] }
                established.clear()
                established.addAll(next)
            }
        }

        mergeMutualEstablished()

        // Absorb high-confidence 2-4 photo fragments into established identities once the main
        // identities have stabilized. Conflict groups still vote as competitors so lookalikes
        // stay protected.
        if (established.isNotEmpty() && smaller.isNotEmpty()) {
            val estCentroids = Array(established.size) { i -> established[i].unitCentroid() }
            val remainingSmall = ArrayList<SFaceGroup>(smaller.size)
            for (frag in smaller) {
                if (frag.uris.size < 2) {
                    remainingSmall.add(frag)
                    continue
                }
                val fragCent = weightedUnitCentroid(frag.members, faces, units)
                if (fragCent == null) {
                    remainingSmall.add(frag)
                    continue
                }
                var bestIdx = -1
                var bestSim = -1f
                var runnerUp = -1f
                for (k in established.indices) {
                    val tc = estCentroids[k] ?: continue
                    if (fragCent.size != tc.size) continue
                    val s = cosine(fragCent, tc)
                    if (groupsConflict(frag, established[k], cannotLinkMap)) {
                        if (s > runnerUp) runnerUp = s
                        continue
                    }
                    if (s > bestSim) {
                        // The runner-up may already be a better, but conflicting, candidate.
                        runnerUp = max(runnerUp, bestSim)
                        bestSim = s
                        bestIdx = k
                    } else if (s > runnerUp) {
                        runnerUp = s
                    }
                }
                if (bestIdx >= 0 &&
                    bestSim >= SFACE_ABSORB_SMALL_CENTROID &&
                    bestSim - runnerUp >= SFACE_ABSORB_SMALL_MARGIN &&
                    avgPairwiseCosine(frag, established[bestIdx]) >= SFACE_ABSORB_SMALL_AVG
                ) {
                    established[bestIdx].merge(frag)
                    weightedUnitCentroid(established[bestIdx].members, faces, units)?.let {
                        established[bestIdx].setWeightedCentroid(it)
                        estCentroids[bestIdx] = it
                    }
                } else {
                    remainingSmall.add(frag)
                }
            }
            smaller.clear()
            smaller.addAll(remainingSmall)
        }

        // Same-outing strong clothing rescue for established occluded sequences (e.g. a person
        // wearing a sun hat + sunglasses for a whole afternoon) where target is larger and
        // already had a different mutual-best partner during the face-only pass.
        if (established.size > 1 && faces.any { (it.timeSec ?: 0L) > 0L }) {
            established.sortByDescending { it.uris.size }
            val active = BooleanArray(established.size) { true }
            var rescuedAny = false
            for (fragIdx in established.indices) {
                if (!active[fragIdx]) continue
                val frag = established[fragIdx]
                val fragCent = frag.unitCentroid() ?: continue
                var bestTarget = -1
                var bestScore = -1f
                var secondScore = -1f
                for (tgtIdx in established.indices) {
                    if (tgtIdx == fragIdx || !active[tgtIdx]) continue
                    val tgt = established[tgtIdx]
                    if (tgt.uris.size <= frag.uris.size) continue
                    if (groupsConflict(frag, tgt, cannotLinkMap)) continue
                    val tgtCent = tgt.unitCentroid() ?: continue
                    if (fragCent.size != tgtCent.size) continue
                    val cc = cosine(fragCent, tgtCent)
                    if (cc < SFACE_ESTABLISHED_CLOTH_CENTROID) continue
                    val (_, bestCloth) = sameOutingInfo(frag, tgt)
                    if (bestCloth < SFACE_ESTABLISHED_CLOTH_THRESHOLD) continue
                    val score = cc + (bestCloth - OUTFIT_CLASH_THRESHOLD) * 0.65f
                    if (score > bestScore) {
                        secondScore = bestScore
                        bestScore = score
                        bestTarget = tgtIdx
                    } else if (score > secondScore) {
                        secondScore = score
                    }
                }
                if (bestTarget >= 0 && (secondScore < 0f || bestScore - secondScore >= SFACE_ESTABLISHED_MARGIN)) {
                    established[bestTarget].merge(frag)
                    weightedUnitCentroid(established[bestTarget].members, faces, units)
                        ?.let { established[bestTarget].setWeightedCentroid(it) }
                    active[fragIdx] = false
                    rescuedAny = true
                }
            }
            if (rescuedAny) {
                val kept = established.filterIndexed { idx, _ -> active[idx] }
                established.clear()
                established.addAll(kept)
                mergeMutualEstablished()
            }
        }

        // Same-day + same-location context bridge: joins a person's outdoor sunglasses sequence
        // and indoor/evening clear-face sequence taken on the same trip day in the same city or
        // GPS region (<= 16h, <= 50km). Strictly guarded by mutual-best preference, strong gap on
        // the smaller cluster (>= 0.12), co-occurring lookalike disambiguation (>= 0.08), and
        // average pairwise cosine (>= 0.25) so different people on the same trip never merge.
        if (established.size > 1 && faces.any { (it.timeSec ?: 0L) > 0L }) {
            fun hasSameDayLocation(a: SFaceGroup, b: SFaceGroup): Boolean {
                for (fi in a.members) {
                    val ff = faces[fi]
                    if ((ff.timeSec ?: 0L) <= 0L) continue
                    for (ti in b.members) {
                        if (isSameDayLocation(ff, faces[ti])) return true
                    }
                }
                return false
            }

            while (established.size > 1) {
                val n = established.size
                val centroids = Array(n) { i -> established[i].unitCentroid() }
                val sim = Array(n) { FloatArray(n) { -1f } }
                val conflict = Array(n) { BooleanArray(n) }
                for (i in 0 until n) {
                    val ci = centroids[i] ?: continue
                    for (j in i + 1 until n) {
                        val cj = centroids[j] ?: continue
                        if (ci.size != cj.size) continue
                        val s = cosine(ci, cj)
                        sim[i][j] = s
                        sim[j][i] = s
                        val c = groupsConflict(established[i], established[j], cannotLinkMap)
                        conflict[i][j] = c
                        conflict[j][i] = c
                    }
                }
                val best = IntArray(n) { -1 }
                val bestSim = FloatArray(n) { -1f }
                val secondSim = FloatArray(n) { -1f }
                for (i in 0 until n) {
                    for (j in 0 until n) {
                        if (i == j || conflict[i][j]) continue
                        val s = sim[i][j]
                        if (s > bestSim[i] || (s == bestSim[i] && (i xor j) < (i xor best[i]))) {
                            secondSim[i] = bestSim[i]
                            bestSim[i] = s
                            best[i] = j
                        } else if (s > secondSim[i]) {
                            secondSim[i] = s
                        }
                    }
                }

                var bestPairA = -1
                var bestPairB = -1
                var bestPairScore = -1f
                for (i in 0 until n) {
                    val j = best[i]
                    if (j <= i || best[j] != i) continue
                    val s = bestSim[i]
                    if (s < SFACE_SAME_DAY_LOC_CENTROID || s <= bestPairScore) continue
                    val big = if (established[i].uris.size >= established[j].uris.size) i else j
                    val sml = if (big == i) j else i
                    if (s - secondSim[sml] < SFACE_SAME_DAY_LOC_SMALL_GAP) continue
                    // Another non-conflicting fragment of the same person may sit near `big`,
                    // whereas a runner-up that conflicts with `sml` could be a real competitor.
                    var badBigRunner = false
                    for (k in 0 until n) {
                        if (k == big || k == sml || conflict[big][k]) continue
                        if (conflict[sml][k] && s - sim[big][k] < SFACE_ESTABLISHED_MARGIN) {
                            badBigRunner = true
                            break
                        }
                    }
                    if (badBigRunner) continue
                    var unambiguous = true
                    for (c in 0 until n) {
                        if (c == i || c == j) continue
                        if (conflict[i][c] && !conflict[j][c] && s - sim[j][c] < SFACE_ESTABLISHED_MARGIN) {
                            unambiguous = false
                            break
                        }
                        if (conflict[j][c] && !conflict[i][c] && s - sim[i][c] < SFACE_ESTABLISHED_MARGIN) {
                            unambiguous = false
                            break
                        }
                    }
                    if (!unambiguous) continue
                    if (!hasSameDayLocation(established[i], established[j])) continue
                    if (avgPairwiseCosine(established[i], established[j]) < SFACE_SAME_DAY_LOC_AVG) continue
                    bestPairA = big
                    bestPairB = sml
                    bestPairScore = s
                }
                if (bestPairA < 0) break
                established[bestPairA].merge(established[bestPairB])
                weightedUnitCentroid(established[bestPairA].members, faces, units)
                    ?.let { established[bestPairA].setWeightedCentroid(it) }
                established.removeAt(bestPairB)
            }
        }

        // Final post-reconciliation attachment: Pass 3 ran while people were still split into
        // competing fragments (e.g. bare vs hat vs sunglasses), rejecting many valid faces on
        // runner-up margin. Now that established identities are complete, attach remaining
        // unclustered faces against denoised multi-prototypes without drifting anchors.
        if (established.isNotEmpty() && smaller.isNotEmpty()) {
            val estProtos = Array(established.size) { idx ->
                buildDenoisedSubPrototypes(established[idx].members, faces, units)
            }
            val estTimes = Array(established.size) { idx ->
                established[idx].members.mapNotNull { faces[it].timeSec?.takeIf { t -> t > 0L } }.toLongArray()
            }

            data class FinalProposal(
                val groupIdx: Int,
                val targetIdx: Int,
                val score: Float,
            )

            val proposals = mutableListOf<FinalProposal>()
            for (gIdx in smaller.indices) {
                val frag = smaller[gIdx]
                val fragVec = if (frag.members.size == 1) {
                    units[frag.members[0]]
                } else {
                    weightedUnitCentroid(frag.members, faces, units)
                } ?: continue

                var bestAll = -1
                var bestAllSim = -1f
                var secondAllSim = -1f
                var bestAvail = -1
                var bestAvailSim = -1f
                var secondAvailSim = -1f

                for (k in established.indices) {
                    var maxSim = -1f
                    for (proto in estProtos[k]) {
                        if (proto.size == fragVec.size) {
                            maxSim = max(maxSim, cosine(fragVec, proto))
                        }
                    }
                    if (maxSim > bestAllSim) {
                        secondAllSim = bestAllSim
                        bestAllSim = maxSim
                        bestAll = k
                    } else if (maxSim > secondAllSim) {
                        secondAllSim = maxSim
                    }
                    if (!groupsConflict(frag, established[k], cannotLinkMap)) {
                        if (maxSim > bestAvailSim) {
                            secondAvailSim = bestAvailSim
                            bestAvailSim = maxSim
                            bestAvail = k
                        } else if (maxSim > secondAvailSim) {
                            secondAvailSim = maxSim
                        }
                    }
                }
                if (bestAvail < 0) continue

                val largeTarget = established[bestAvail].uris.size >= SFACE_FINAL_ATTACH_MIN_LARGE
                val directMatch = bestAll == bestAvail && if (largeTarget) {
                    (bestAllSim >= SFACE_FINAL_ATTACH_HIGH && bestAllSim - secondAllSim >= SFACE_FINAL_ATTACH_HIGH_MARGIN) ||
                        (bestAllSim >= SFACE_FINAL_ATTACH_MED && bestAllSim - secondAllSim >= SFACE_FINAL_ATTACH_MED_MARGIN)
                } else {
                    // Small/occluded clusters (< 15 photos) require strict similarity so they never
                    // act as a magnet for unrelated hat/sunglasses shots.
                    bestAllSim >= SFACE_FINAL_ATTACH_SMALL_TARGET && bestAllSim - secondAllSim >= SFACE_FINAL_ATTACH_MED_MARGIN
                }
                // Same-photo exclusion: if the #1 lookalike is already present in this exact photo,
                // the remaining face can safely join a well-established available identity.
                val exclusionMatch = largeTarget &&
                    bestAll != bestAvail &&
                    bestAll >= 0 &&
                    frag.uris.any { it in established[bestAll].uris } &&
                    bestAvailSim >= SFACE_FINAL_ATTACH_HIGH &&
                    bestAvailSim - secondAvailSim >= SFACE_FINAL_ATTACH_EXCL_MARGIN
                val burstMatch = largeTarget && !directMatch && bestAll == bestAvail &&
                    bestAllSim >= SFACE_FINAL_ATTACH_BURST &&
                    bestAllSim - secondAllSim >= SFACE_FINAL_ATTACH_MED_MARGIN &&
                    frag.members.any { fi ->
                        val tf = faces[fi].timeSec ?: return@any false
                        tf > 0L && estTimes[bestAvail].any { abs(tf - it) <= BURST_WINDOW_SEC }
                    }
                if (directMatch || exclusionMatch || burstMatch) {
                    proposals += FinalProposal(gIdx, bestAvail, bestAvailSim)
                }
            }

            // Apply highest-similarity proposals first while strictly preserving same-photo rules.
            val consumedSmall = BooleanArray(smaller.size)
            for (prop in proposals.sortedByDescending { it.score }) {
                val frag = smaller[prop.groupIdx]
                val target = established[prop.targetIdx]
                if (groupsConflict(frag, target, cannotLinkMap)) continue
                target.members.addAll(frag.members)
                target.uris.addAll(frag.uris)
                consumedSmall[prop.groupIdx] = true
            }
            val remaining = smaller.filterIndexed { i, _ -> !consumedSmall[i] }
            smaller.clear()
            smaller.addAll(remaining)
        }
        return established + smaller
    }

    /**
     * Builds up to [SFACE_SUBPROTO_MAX] denoised unit prototypes for an established identity
     * (global weighted centroid plus diverse local-neighborhood centroids with >= 3 members)
     * so bare-face, hat, and sunglasses appearances each have a clean prototype without letting
     * a single noisy outlier act as a magnet.
     */
    private fun buildDenoisedSubPrototypes(
        members: List<Int>,
        faces: List<ClusterFace>,
        units: Array<FloatArray?>,
    ): List<FloatArray> {
        val global = weightedUnitCentroid(members, faces, units) ?: return emptyList()
        val protos = mutableListOf(global)
        val ranked = members.sortedByDescending { idx ->
            val q = faces[idx].quality.takeIf { it.isFinite() } ?: 0f
            q + (if (faces[idx].isCore) 0.2f else 0f)
        }
        for (idx in ranked) {
            if (protos.size >= SFACE_SUBPROTO_MAX) break
            val u = units[idx] ?: continue
            if (u.size != global.size) continue
            if (protos.any { cosine(it, u) >= SFACE_SUBPROTO_DIVERSITY }) continue
            val neighbors = members.filter { m ->
                val mu = units[m]
                mu != null && mu.size == u.size && cosine(mu, u) >= SFACE_SUBPROTO_NBR_SIM
            }
            if (neighbors.size >= SFACE_SUBPROTO_MIN_NBRS) {
                weightedUnitCentroid(neighbors, faces, units)?.let { protos.add(it) }
            }
        }
        return protos
    }

    private fun buildCannotLinkMap(
        faces: List<ClusterFace>,
        cannotLinks: Collection<Pair<Pair<String, Int>, Pair<String, Int>>>,
    ): Map<Int, HashSet<Int>> {
        if (cannotLinks.isEmpty()) return emptyMap()
        val keyToIdx = HashMap<Pair<String, Int>, Int>(faces.size)
        faces.forEachIndexed { i, f -> keyToIdx[f.uri to f.idx] = i }
        val map = HashMap<Int, HashSet<Int>>()
        for ((a, b) in cannotLinks) {
            val ia = keyToIdx[a] ?: continue
            val ib = keyToIdx[b] ?: continue
            if (ia == ib) continue
            map.getOrPut(ia) { HashSet() }.add(ib)
            map.getOrPut(ib) { HashSet() }.add(ia)
        }
        return map
    }

    private fun membersConflict(
        membersA: List<Int>,
        membersB: List<Int>,
        cannotLinkMap: Map<Int, HashSet<Int>>,
    ): Boolean {
        if (cannotLinkMap.isEmpty()) return false
        val (small, large) = if (membersA.size <= membersB.size) membersA to membersB else membersB to membersA
        val largeSet = if (large.size > 8) large.toHashSet() else null
        for (m in small) {
            val forbidden = cannotLinkMap[m] ?: continue
            if (largeSet != null) {
                if (forbidden.any { it in largeSet }) return true
            } else {
                if (large.any { it in forbidden }) return true
            }
        }
        return false
    }

    private fun groupsConflict(
        a: SFaceGroup,
        b: SFaceGroup,
        cannotLinkMap: Map<Int, HashSet<Int>>,
    ): Boolean {
        val small = if (a.uris.size <= b.uris.size) a.uris else b.uris
        val large = if (small === a.uris) b.uris else a.uris
        if (small.any { it in large }) return true
        return membersConflict(a.members, b.members, cannotLinkMap)
    }

    private fun weightedUnitCentroid(
        members: List<Int>,
        faces: List<ClusterFace>,
        units: Array<FloatArray?>,
    ): FloatArray? {
        var dim = 0
        for (m in members) {
            val u = units[m]
            if (u != null && u.isNotEmpty()) {
                dim = u.size
                break
            }
        }
        if (dim == 0) return null
        val sum = FloatArray(dim)
        var any = false
        for (m in members) {
            val u = units[m] ?: continue
            if (u.size != dim) continue
            val q = faces[m].quality.takeIf { it.isFinite() }?.coerceIn(0.2f, 1f) ?: 0.5f
            val weight = q * (if (faces[m].isCore) 1.35f else 1f)
            for (d in 0 until dim) sum[d] += u[d] * weight
            any = true
        }
        if (!any) return null
        return normalizedSFace(sum)
    }

    private fun normalizedSFace(embedding: FloatArray): FloatArray? {
        var squares = 0.0
        for (value in embedding) {
            if (!value.isFinite()) return null
            squares += value.toDouble() * value
        }
        if (squares <= 0.0) return null
        val length = sqrt(squares)
        return FloatArray(embedding.size) { (embedding[it] / length).toFloat() }
    }

    /**
     * Compare each unordered pair once per round and merge disjoint mutual matches in a batch.
     * Keeps only the top scores per group, not a quadratic score matrix.
     */
    private fun mergeSFaceGroups(
        initial: List<SFaceGroup>,
        threshold: Float,
        reconcile: Boolean = false,
        cannotLinkMap: Map<Int, HashSet<Int>> = emptyMap(),
    ): List<SFaceGroup> {
        var groups = initial
        val margin = if (reconcile) SFACE_FRAGMENT_MARGIN else 0f
        while (groups.size > 1) {
            val best = IntArray(groups.size) { -1 }
            val similarity = FloatArray(groups.size) { -1f }
            val average = FloatArray(groups.size)
            val runnerUp = FloatArray(groups.size) { -1f }
            val blocked = FloatArray(groups.size) { -1f }

            fun consider(i: Int, j: Int, score: Float, avg: Float) {
                // A symmetric tie-break lets a run of identical embeddings merge in batches
                // instead of every face choosing index zero and forcing serial rescans.
                if (score > similarity[i] ||
                    (score == similarity[i] && (i xor j) < (i xor best[i]))
                ) {
                    runnerUp[i] = similarity[i]
                    similarity[i] = score
                    average[i] = avg
                    best[i] = j
                } else if (score > runnerUp[i]) {
                    runnerUp[i] = score
                }
            }

            for (i in groups.indices) {
                val a = groups[i]
                for (j in i + 1 until groups.size) {
                    val b = groups[j]
                    if (a.mean.size != b.mean.size) continue
                    val avg = cosine(a.mean, b.mean)
                    val score = if (reconcile) avg / (a.meanLength * b.meanLength) else avg
                    if (score < threshold - max(margin, SFACE_CO_OCCURRENCE_MARGIN)) continue
                    if (groupsConflict(a, b, cannotLinkMap)) {
                        // A co-occurring or user-rejected lookalike is never eligible, but still
                        // casts a vote against merging another face with nearly the same score.
                        blocked[i] = max(blocked[i], score)
                        blocked[j] = max(blocked[j], score)
                    } else {
                        consider(i, j, score, avg)
                        consider(j, i, score, avg)
                    }
                }
            }

            val consumed = BooleanArray(groups.size)
            var merged = false
            for (i in groups.indices) {
                val j = best[i]
                if (j <= i || best[j] != i || similarity[i] < threshold) continue
                if (similarity[i] - blocked[i] < SFACE_CO_OCCURRENCE_MARGIN ||
                    similarity[i] - blocked[j] < SFACE_CO_OCCURRENCE_MARGIN
                ) continue
                if (reconcile) {
                    val isSingleAnchor = groups[i].anchorCount == 1 || groups[j].anchorCount == 1
                    val highSingleAnchor = isSingleAnchor &&
                        similarity[i] >= SFACE_SINGLE_ANCHOR_HIGH_CENTROID &&
                        average[i] >= SFACE_SINGLE_ANCHOR_HIGH_AVERAGE
                    // `average[i]` is scaled by `a.meanLength * b.meanLength`, which shrinks as a large
                    // cluster accumulates diverse poses. High-confidence normalized centroid matches
                    // (>= SFACE_HIGH_CONFIDENCE_CENTROID) only need a non-degenerate floor.
                    val bypassFragmentDeadlock = !isSingleAnchor && similarity[i] >= SFACE_HIGH_CONFIDENCE_CENTROID
                    val floor = when {
                        bypassFragmentDeadlock -> 0.35f
                        isSingleAnchor -> SFACE_SINGLE_ANCHOR_AVERAGE
                        else -> SFACE_FRAGMENT_AVERAGE
                    }
                    if (!highSingleAnchor && average[i] < floor) continue
                    if (!bypassFragmentDeadlock &&
                        (similarity[i] - runnerUp[i] < margin || similarity[i] - runnerUp[j] < margin)
                    ) continue
                }
                groups[i].merge(groups[j])
                consumed[j] = true
                merged = true
            }
            if (!merged) break
            groups = groups.filterIndexed { i, _ -> !consumed[i] }
        }
        return groups
    }

    /**
     * Reconciles complete multi-photo clusters (>= 2 members) using their quality-weighted
     * all-member centroids. Singletons are left untouched so weak faces can never act as bridges.
     * Enforces strict same-photo/user cannot-link, co-occurrence margin, and runner-up margin.
     */
    private fun reconcileCompleteSFaceGroups(
        groups: List<SFaceGroup>,
        faces: List<ClusterFace>,
        units: Array<FloatArray?>,
        cannotLinkMap: Map<Int, HashSet<Int>>,
    ): List<SFaceGroup> {
        val singles = ArrayList<SFaceGroup>()
        var multi = ArrayList<SFaceGroup>()
        for (g in groups) {
            if (g.members.size < 2) {
                singles.add(g)
            } else {
                weightedUnitCentroid(g.members, faces, units)?.let { g.setWeightedCentroid(it) }
                multi.add(g)
            }
        }
        while (multi.size > 1) {
            val best = IntArray(multi.size) { -1 }
            val similarity = FloatArray(multi.size) { -1f }
            val runnerUp = FloatArray(multi.size) { -1f }
            val blocked = FloatArray(multi.size) { -1f }

            fun consider(i: Int, j: Int, score: Float) {
                if (score > similarity[i] ||
                    (score == similarity[i] && (i xor j) < (i xor best[i]))
                ) {
                    runnerUp[i] = similarity[i]
                    similarity[i] = score
                    best[i] = j
                } else if (score > runnerUp[i]) {
                    runnerUp[i] = score
                }
            }

            for (i in multi.indices) {
                val a = multi[i]
                for (j in i + 1 until multi.size) {
                    val b = multi[j]
                    if (a.mean.size != b.mean.size) continue
                    val score = cosine(a.mean, b.mean) / (a.meanLength * b.meanLength)
                    if (score < SFACE_COMPLETE_CENTROID - SFACE_FRAGMENT_MARGIN) continue
                    if (groupsConflict(a, b, cannotLinkMap)) {
                        blocked[i] = max(blocked[i], score)
                        blocked[j] = max(blocked[j], score)
                    } else {
                        consider(i, j, score)
                        consider(j, i, score)
                    }
                }
            }

            val consumed = BooleanArray(multi.size)
            var merged = false
            for (i in multi.indices) {
                val j = best[i]
                if (j <= i || best[j] != i || similarity[i] < SFACE_COMPLETE_CENTROID) continue
                if (similarity[i] - blocked[i] < SFACE_CO_OCCURRENCE_MARGIN ||
                    similarity[i] - blocked[j] < SFACE_CO_OCCURRENCE_MARGIN
                ) continue
                val bypassMargin = minOf(multi[i].members.size, multi[j].members.size) >= 3 &&
                    similarity[i] >= SFACE_COMPLETE_BYPASS_CENTROID
                if (!bypassMargin &&
                    (similarity[i] - runnerUp[i] < SFACE_FRAGMENT_MARGIN ||
                        similarity[i] - runnerUp[j] < SFACE_FRAGMENT_MARGIN)
                ) continue
                multi[i].merge(multi[j])
                weightedUnitCentroid(multi[i].members, faces, units)?.let { multi[i].setWeightedCentroid(it) }
                consumed[j] = true
                merged = true
            }
            if (!merged) break
            multi = multi.filterIndexedTo(ArrayList()) { i, _ -> !consumed[i] }
        }
        return multi + singles
    }

    private fun proposeSFaceAttachment(
        face: SFaceGroup,
        identities: List<SFaceGroup>,
        cannotLinkMap: Map<Int, HashSet<Int>>,
    ): SFaceAttachment? {
        var best = -1
        var similarity = -1f
        var average = -1f
        var runnerUp = -1f
        for (i in identities.indices) {
            val group = identities[i]
            if (face.mean.size != group.mean.size) continue
            val avg = cosine(face.mean, group.mean)
            val score = avg / group.meanLength
            // A same-photo or cannot-linked identity can still be the nearest face or runner-up.
            // Do not let a cannot-link hide ambiguity or turn a disallowed winner into a fallback.
            if (score > similarity) {
                runnerUp = similarity
                similarity = score
                average = avg
                best = i
            } else if (score > runnerUp) {
                runnerUp = score
            }
        }
        if (best < 0 || similarity < SFACE_ATTACH_CENTROID || average < SFACE_ATTACH_AVERAGE ||
            similarity - runnerUp < SFACE_ATTACH_MARGIN || groupsConflict(face, identities[best], cannotLinkMap)
        ) return null
        return SFaceAttachment(face.members.single(), best, similarity)
    }

    /** Merges groups explicitly linked by the user while preserving same-photo and cannot-link invariants. */
    private fun applyMustLinks(
        groups: List<SFaceGroup>,
        faces: List<ClusterFace>,
        units: Array<FloatArray?>,
        mustLinks: Collection<Pair<Pair<String, Int>, Pair<String, Int>>>,
        cannotLinkMap: Map<Int, HashSet<Int>>,
    ): List<SFaceGroup> {
        if (groups.size < 2 || mustLinks.isEmpty()) return groups
        val keyToGroup = HashMap<Pair<String, Int>, Int>(faces.size)
        groups.forEachIndexed { gi, g ->
            weightedUnitCentroid(g.members, faces, units)?.let { g.addPrototype(it) }
            for (member in g.members) {
                val f = faces[member]
                keyToGroup[f.uri to f.idx] = gi
            }
        }
        val parent = IntArray(groups.size) { it }
        fun find(x: Int): Int {
            var r = x
            while (parent[r] != r) {
                parent[r] = parent[parent[r]]
                r = parent[r]
            }
            return r
        }
        for ((a, b) in mustLinks) {
            val ga = keyToGroup[a]?.let(::find) ?: continue
            val gb = keyToGroup[b]?.let(::find) ?: continue
            if (ga == gb) continue
            val keep = minOf(ga, gb)
            val drop = maxOf(ga, gb)
            // Respect both same-photo and user cannot-link invariants.
            if (groupsConflict(groups[keep], groups[drop], cannotLinkMap)) continue
            val dropCent = weightedUnitCentroid(groups[drop].members, faces, units)
            groups[keep].merge(groups[drop])
            if (dropCent != null) groups[keep].addPrototype(dropCent)
            parent[drop] = keep
        }
        return groups.filterIndexed { i, _ -> find(i) == i }
    }

    /**
     * Multi-prototype attachment after user must-links: when a user links bare-face and
     * sunglasses/hat clusters into one person, both sub-prototypes stay active so unassigned
     * singletons or 2-face fragments matching either appearance automatically join that person.
     */
    private fun rescueWithPrototypes(
        groups: List<SFaceGroup>,
        faces: List<ClusterFace>,
        units: Array<FloatArray?>,
        cannotLinkMap: Map<Int, HashSet<Int>>,
    ): List<SFaceGroup> {
        val anchors = groups.filter { it.members.size >= 3 && it.prototypes.size >= 2 }
        if (anchors.isEmpty()) return groups
        val allMulti = groups.filter { it.members.size >= 3 }
        val consumed = HashSet<SFaceGroup>()
        for (frag in groups) {
            if (frag.members.size > 2) continue
            val fragCent = weightedUnitCentroid(frag.members, faces, units) ?: continue
            var bestTarget: SFaceGroup? = null
            var bestSim = -1f
            var runnerUp = -1f
            for (target in allMulti) {
                if (target === frag) continue
                var maxProtoSim = -1f
                for (proto in target.prototypes) {
                    if (proto.size == fragCent.size) {
                        maxProtoSim = max(maxProtoSim, cosine(fragCent, proto))
                    }
                }
                if (maxProtoSim > bestSim) {
                    runnerUp = bestSim
                    bestSim = maxProtoSim
                    bestTarget = target
                } else if (maxProtoSim > runnerUp) {
                    runnerUp = maxProtoSim
                }
            }
            if (bestTarget != null &&
                bestTarget in anchors &&
                bestSim >= SFACE_PROTO_ATTACH_CENTROID &&
                bestSim - runnerUp >= SFACE_ATTACH_MARGIN &&
                !groupsConflict(frag, bestTarget, cannotLinkMap)
            ) {
                bestTarget.members.addAll(frag.members)
                bestTarget.uris.addAll(frag.uris)
                consumed.add(frag)
            }
        }
        return if (consumed.isEmpty()) groups else groups.filterNot { it in consumed }
    }

    /**
     * Rescues small occluded/angled SFace fragments into larger established clusters using
     * same-event clothing similarity or 90s burst proximity, with strict face floors so strangers
     * in matching outfits cannot merge.
     */
    private fun rescueSFaceWithContext(
        groups: List<SFaceGroup>,
        faces: List<ClusterFace>,
        units: Array<FloatArray?>,
        cannotLinkMap: Map<Int, HashSet<Int>> = emptyMap(),
    ): List<SFaceGroup> {
        if (groups.size < 2) return groups
        if (faces.none { (it.timeSec ?: 0L) > 0L }) return groups
        val clashed = computeOutfitClashes(faces)
        val ordered = groups.sortedByDescending { it.uris.size }.toMutableList()
        val active = BooleanArray(ordered.size) { true }

        for (fragIdx in ordered.indices) {
            if (!active[fragIdx]) continue
            val frag = ordered[fragIdx]
            if (frag.uris.size > SFACE_MAX_CONTEXT_FRAGMENT_PHOTOS) continue

            var bestTarget = -1
            var bestScore = -1f
            var secondScore = -1f

            for (tgtIdx in ordered.indices) {
                if (tgtIdx == fragIdx || !active[tgtIdx]) continue
                val tgt = ordered[tgtIdx]
                if (tgt.uris.size <= frag.uris.size || tgt.uris.size < 3) continue
                if (groupsConflict(frag, tgt, cannotLinkMap)) continue

                val score = sFaceContextRescueScore(faces, units, clashed, frag, tgt)
                if (score > bestScore) {
                    secondScore = bestScore
                    bestScore = score
                    bestTarget = tgtIdx
                } else if (score > secondScore) {
                    secondScore = score
                }
            }

            if (bestTarget >= 0 &&
                bestScore >= CONTEXT_MERGE_THRESHOLD &&
                (secondScore < 0f || bestScore - secondScore >= CONTEXT_MARGIN)
            ) {
                // Attach members without shifting target's clean anchor mean, while keeping
                // the rescued appearance as a secondary prototype if distinct.
                ordered[bestTarget].members.addAll(frag.members)
                ordered[bestTarget].uris.addAll(frag.uris)
                frag.unitCentroid()?.let { ordered[bestTarget].addPrototype(it) }
                active[fragIdx] = false
            }
        }
        return ordered.filterIndexed { i, _ -> active[i] }
    }

    private fun sFaceContextRescueScore(
        faces: List<ClusterFace>,
        units: Array<FloatArray?>,
        clashed: BooleanArray,
        frag: SFaceGroup,
        tgt: SFaceGroup,
    ): Float {
        val denom = frag.meanLength * tgt.meanLength
        val centroidSim = if (denom > 0f && frag.mean.size == tgt.mean.size) {
            cosine(frag.mean, tgt.mean) / denom
        } else {
            -1f
        }
        var maxEventFaceSim = -1f
        var bestClothSim = -1f
        var bestBurstFaceSim = -1f

        for (fi in frag.members) {
            val ff = faces[fi]
            val fu = units[fi] ?: continue
            if ((ff.timeSec ?: 0L) <= 0L) continue
            for (ti in tgt.members) {
                val tf = faces[ti]
                val tu = units[ti] ?: continue
                if (fu.size != tu.size) continue
                if (!isSameEvent(ff, tf, EVENT_WINDOW_SEC)) continue
                val fSim = cosine(fu, tu)
                if (fSim > maxEventFaceSim) maxEventFaceSim = fSim

                if (!clashed[fi] && !clashed[ti]) {
                    val fc = ff.clothing
                    val tc = tf.clothing
                    if (fc != null && tc != null) {
                        val cSim = ClothingDescriptor.similarity(fc, tc)
                        if (cSim > bestClothSim) bestClothSim = cSim
                    }
                }
                if (isSameEvent(ff, tf, BURST_WINDOW_SEC) && fSim > bestBurstFaceSim) {
                    bestBurstFaceSim = fSim
                }
            }
        }

        if (maxEventFaceSim < 0f) return -1f
        val effectiveFaceSim = max(centroidSim, maxEventFaceSim)
        val largeFragment = frag.uris.size > MAX_FRAGMENT_PHOTOS

        var bestContext = -1f
        if (largeFragment) {
            // Larger occluded fragments (13-24 photos, e.g. sunglasses/hat sequence on the same
            // outing) require very strong clothing match AND solid centroid support.
            if (bestClothSim >= SFACE_LARGE_FRAGMENT_CLOTH_THRESHOLD &&
                centroidSim >= SFACE_LARGE_FRAGMENT_FACE_FLOOR
            ) {
                val boost = (bestClothSim - OUTFIT_CLASH_THRESHOLD) * 0.65f
                bestContext = max(bestContext, centroidSim + boost)
            }
        } else {
            if (bestClothSim >= CLOTHING_MATCH_THRESHOLD && effectiveFaceSim >= SFACE_CONTEXT_FACE_FLOOR) {
                val boost = (bestClothSim - OUTFIT_CLASH_THRESHOLD) * 0.65f
                bestContext = max(bestContext, effectiveFaceSim + boost)
            }
            if (bestBurstFaceSim >= SFACE_BURST_FACE_FLOOR) {
                val burstFace = max(centroidSim, bestBurstFaceSim)
                bestContext = max(bestContext, burstFace + 0.08f)
            }
        }
        return bestContext
    }

    private fun rescueFragmentsWithContext(
        faces: List<ClusterFace>,
        normEmbs: List<FloatArray>,
        clusters: MutableList<Cluster>,
        tuning: ClusterTuning,
    ) {
        if (clusters.size < 2) return
        val hasAnyTime = faces.any { (it.timeSec ?: 0L) > 0L }
        if (!hasAnyTime) return

        val clashed = computeOutfitClashes(faces)
        // Sort largest-first so main people are stable targets and fragments try rescuing cleanly.
        clusters.sortByDescending { it.uris.size }

        for (fragIdx in clusters.indices) {
            val frag = clusters[fragIdx]
            if (!frag.active || frag.uris.size > tuning.maxFragmentPhotos) continue

            var bestTarget: Cluster? = null
            var bestScore = -1f
            var secondScore = -1f

            for (tgtIdx in clusters.indices) {
                if (tgtIdx == fragIdx) continue
                val tgt = clusters[tgtIdx]
                if (!tgt.active) continue
                if (tgt.uris.size <= frag.uris.size || tgt.uris.size < 3) continue
                if (sharesUri(frag, tgt)) continue

                val score = contextRescueScore(faces, normEmbs, clashed, frag, tgt, tuning)
                if (score > bestScore) {
                    secondScore = bestScore
                    bestScore = score
                    bestTarget = tgt
                } else if (score > secondScore) {
                    secondScore = score
                }
            }

            if (bestTarget != null &&
                bestScore >= tuning.contextMergeThreshold &&
                (secondScore < 0f || bestScore - secondScore >= tuning.contextMargin)
            ) {
                // Attach without updating bestTarget.centroid so occluded shots never drift the clean face vector.
                bestTarget.members.addAll(frag.members)
                bestTarget.uris.addAll(frag.uris)
                frag.active = false
            }
        }
    }

    /**
     * Evaluates whether [frag] can be rescued into [tgt] via same-event clothing match or 90s burst.
     * Returns -1f if neither context rule applies or face similarity fails the safety floor.
     */
    private fun contextRescueScore(
        faces: List<ClusterFace>,
        normEmbs: List<FloatArray>,
        clashed: BooleanArray,
        frag: Cluster,
        tgt: Cluster,
        tuning: ClusterTuning,
    ): Float {
        val centroidSim = cosine(frag.centroid, tgt.centroid)
        var maxEventFaceSim = -1f
        var bestClothSim = -1f
        var bestBurstFaceSim = -1f

        for (fi in frag.members) {
            val ff = faces[fi]
            if ((ff.timeSec ?: 0L) <= 0L) continue
            for (ti in tgt.members) {
                val tf = faces[ti]
                if (!isSameEvent(ff, tf, tuning.eventWindowSec)) continue
                val fSim = cosine(normEmbs[fi], normEmbs[ti])
                if (fSim > maxEventFaceSim) maxEventFaceSim = fSim

                if (!clashed[fi] && !clashed[ti]) {
                    val fc = ff.clothing
                    val tc = tf.clothing
                    if (fc != null && tc != null) {
                        val cSim = ClothingDescriptor.similarity(fc, tc)
                        if (cSim > bestClothSim) bestClothSim = cSim
                    }
                }
                if (isSameEvent(ff, tf, BURST_WINDOW_SEC) && fSim > bestBurstFaceSim) {
                    bestBurstFaceSim = fSim
                }
            }
        }

        if (maxEventFaceSim < 0f) return -1f
        val effectiveFaceSim = max(centroidSim, maxEventFaceSim)

        var bestContext = -1f
        if (bestClothSim >= tuning.clothingMatchThreshold && effectiveFaceSim >= tuning.contextFaceFloor) {
            val boost = (bestClothSim - OUTFIT_CLASH_THRESHOLD) * 0.65f
            bestContext = max(bestContext, effectiveFaceSim + boost)
        }
        if (bestBurstFaceSim >= tuning.burstFaceFloor) {
            val burstFace = max(centroidSim, bestBurstFaceSim)
            bestContext = max(bestContext, burstFace + 0.08f)
        }
        return bestContext
    }

    /**
     * Detects matching outfits (e.g. sibling / family / uniform clothes) worn by different people
     * in the same photo, and marks only faces wearing that clashing outfit during that event.
     */
    private fun computeOutfitClashes(faces: List<ClusterFace>): BooleanArray {
        val clashed = BooleanArray(faces.size)
        val byUri = HashMap<String, MutableList<Int>>()
        faces.forEachIndexed { idx, f ->
            if (f.clothing != null) byUri.getOrPut(f.uri) { mutableListOf() }.add(idx)
        }
        val clashPairs = mutableListOf<Pair<Int, Int>>()
        for (indices in byUri.values) {
            if (indices.size < 2) continue
            for (a in 0 until indices.size) {
                val ia = indices[a]
                val ca = faces[ia].clothing ?: continue
                for (b in a + 1 until indices.size) {
                    val ib = indices[b]
                    val cb = faces[ib].clothing ?: continue
                    if (ClothingDescriptor.similarity(ca, cb) >= OUTFIT_CLASH_THRESHOLD) {
                        clashPairs.add(ia to ib)
                    }
                }
            }
        }
        if (clashPairs.isEmpty()) return clashed

        for ((ia, ib) in clashPairs) {
            val fa = faces[ia]
            val ca = fa.clothing ?: continue
            val cb = faces[ib].clothing ?: continue
            clashed[ia] = true
            clashed[ib] = true
            for (k in faces.indices) {
                if (clashed[k]) continue
                val fk = faces[k]
                val ck = fk.clothing ?: continue
                if (!isSameEvent(fa, fk, EVENT_WINDOW_SEC)) continue
                if (ClothingDescriptor.similarity(ck, ca) >= OUTFIT_CLASH_THRESHOLD ||
                    ClothingDescriptor.similarity(ck, cb) >= OUTFIT_CLASH_THRESHOLD
                ) {
                    clashed[k] = true
                }
            }
        }
        return clashed
    }

    internal fun isSameEvent(a: ClusterFace, b: ClusterFace, maxWindowSec: Long = EVENT_WINDOW_SEC): Boolean {
        val ta = a.timeSec ?: return false
        val tb = b.timeSec ?: return false
        if (ta <= 0L || tb <= 0L) return false
        if (abs(ta - tb) > maxWindowSec) return false
        val latA = a.lat
        val lonA = a.lon
        val latB = b.lat
        val lonB = b.lon
        if (latA != null && lonA != null && latB != null && lonB != null) {
            if (ClothingDescriptor.distanceKm(latA, lonA, latB, lonB) > EVENT_MAX_KM) return false
        }
        return true
    }

    /** True when two photos were taken on the same trip day (<= 16h) in the same city or GPS region. */
    internal fun isSameDayLocation(a: ClusterFace, b: ClusterFace): Boolean {
        val ta = a.timeSec ?: return false
        val tb = b.timeSec ?: return false
        if (ta <= 0L || tb <= 0L) return false
        if (abs(ta - tb) > SFACE_SAME_DAY_LOC_WINDOW_SEC) return false
        val cityA = a.city?.trim()?.takeIf { it.isNotEmpty() }
        val cityB = b.city?.trim()?.takeIf { it.isNotEmpty() }
        if (cityA != null && cityB != null) return cityA == cityB
        val latA = a.lat
        val lonA = a.lon
        val latB = b.lat
        val lonB = b.lon
        if (latA != null && lonA != null && latB != null && lonB != null) {
            return ClothingDescriptor.distanceKm(latA, lonA, latB, lonB) <= SFACE_SAME_DAY_LOC_MAX_KM
        }
        return false
    }

    private fun mergePass(
        clusters: MutableList<Cluster>,
        useNormalizedCentroid: Boolean,
        threshold: Float,
        override: Float = SAME_PHOTO_OVERRIDE_THRESHOLD,
    ) {
        if (clusters.count { it.active } < 2) return

        fun vec(c: Cluster): FloatArray = if (useNormalizedCentroid) c.centroid else c.mean

        // Faces in one photo are different people, unless the clusters are near-identical: then one of
        // the two faces is a lookalike that was assigned to the wrong person and must not veto the merge.
        fun canMerge(a: Cluster, b: Cluster, sim: Float): Boolean =
            sim >= override || !sharesUri(a, b)

        fun recomputeBest(i: Int) {
            val ci = clusters[i]
            if (!ci.active) {
                ci.bestPartner = -1
                ci.bestSim = -1f
                return
            }
            val vi = vec(ci)
            var bestJ = -1
            var bestSim = -1f
            for (j in clusters.indices) {
                if (j == i || !clusters[j].active) continue
                val sim = cosine(vi, vec(clusters[j]))
                if (sim > bestSim && canMerge(ci, clusters[j], sim)) {
                    bestSim = sim
                    bestJ = j
                }
            }
            ci.bestPartner = bestJ
            ci.bestSim = bestSim
        }

        for (i in clusters.indices) recomputeBest(i)

        while (true) {
            var bestI = -1
            var bestSim = threshold - 1e-6f
            for (i in clusters.indices) {
                val c = clusters[i]
                if (c.active && c.bestPartner >= 0 && c.bestSim > bestSim) {
                    bestSim = c.bestSim
                    bestI = i
                }
            }
            if (bestI < 0 || bestSim < threshold) break
            val aIdx = bestI
            val bIdx = clusters[aIdx].bestPartner
            if (bIdx < 0 || !clusters[bIdx].active) {
                recomputeBest(aIdx)
                continue
            }

            // Merge b into a.
            val a = clusters[aIdx]
            val b = clusters[bIdx]
            a.members.addAll(b.members)
            a.uris.addAll(b.uris)
            val count = a.members.size.toFloat()
            var normSq = 0f
            for (d in a.sum.indices) {
                val s = a.sum[d] + b.sum[d]
                a.sum[d] = s
                a.mean[d] = s / count
                normSq += s * s
            }
            val norm = sqrt(normSq)
            if (norm > 0f) {
                for (d in a.centroid.indices) a.centroid[d] = a.sum[d] / norm
            }
            b.active = false

            recomputeBest(aIdx)
            val va = vec(a)
            for (k in clusters.indices) {
                if (k == aIdx || !clusters[k].active) continue
                val ck = clusters[k]
                if (ck.bestPartner == aIdx || ck.bestPartner == bIdx) {
                    recomputeBest(k)
                } else {
                    val sim = cosine(vec(ck), va)
                    if (sim > ck.bestSim && canMerge(ck, a, sim)) {
                        ck.bestPartner = aIdx
                        ck.bestSim = sim
                    }
                }
            }
        }
    }

    /** Sum / centroid only track faces merged in mergePass; members attached later are folded in here. */
    private fun refreshCentroid(c: Cluster, normEmbs: List<FloatArray>) {
        c.sum.fill(0f)
        for (m in c.members) {
            val e = normEmbs[m]
            for (d in c.sum.indices) c.sum[d] += e[d]
        }
        var normSq = 0f
        for (s in c.sum) normSq += s * s
        val norm = sqrt(normSq)
        if (norm > 0f) for (d in c.centroid.indices) c.centroid[d] = c.sum[d] / norm
    }

    private fun sharesUri(a: Cluster, b: Cluster): Boolean {
        val (small, large) = if (a.uris.size <= b.uris.size) a.uris to b.uris else b.uris to a.uris
        for (uri in small) if (uri in large) return true
        return false
    }

    private fun normalizedCopy(v: FloatArray): FloatArray {
        val out = v.copyOf()
        var norm = 0f
        for (x in out) norm += x * x
        norm = sqrt(norm)
        if (norm > 0f) for (i in out.indices) out[i] /= norm
        return out
    }

    fun cosine(a: FloatArray, b: FloatArray): Float {
        var dot = 0f
        val n = minOf(a.size, b.size)
        for (i in 0 until n) dot += a[i] * b[i]
        return dot
    }
}
