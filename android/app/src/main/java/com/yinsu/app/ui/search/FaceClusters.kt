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
    private const val SFACE_FRAGMENT_MARGIN = 0.075f
    private const val SFACE_CO_OCCURRENCE_MARGIN = 0.04f
    private const val SFACE_ATTACH_CENTROID = 0.57f
    private const val SFACE_ATTACH_AVERAGE = 0.48f
    private const val SFACE_ATTACH_MARGIN = 0.10f
    private const val SFACE_NON_CORE_AVERAGE = 0.73f

    private class SFaceGroup(index: Int, uri: String, val mean: FloatArray) {
        val members = mutableListOf(index)
        val uris = hashSetOf(uri)
        var anchorCount = 1
            private set
        var meanLength = 1f
            private set

        fun merge(other: SFaceGroup) {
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
        }
    }

    private data class SFaceAttachment(val index: Int, val target: Int, val similarity: Float)

    /** Clusters SFace descriptors; returns dense person IDs in the caller's input order. */
    fun clusterSFace(faces: List<ClusterFace>): FaceClusterResult {
        if (faces.isEmpty()) return FaceClusterResult(IntArray(0), 0)
        val order = faces.indices.sortedWith(compareBy<Int> { faces[it].uri }.thenBy { faces[it].idx })
        val cores = ArrayList<SFaceGroup>()
        val loose = ArrayList<SFaceGroup>()
        val invalid = ArrayList<SFaceGroup>()
        for (i in order) {
            val face = faces[i]
            val unit = normalizedSFace(face.embedding)
            val group = SFaceGroup(i, face.uri, unit ?: FloatArray(0))
            when {
                unit == null -> invalid.add(group)
                face.isCore -> cores.add(group)
                else -> loose.add(group)
            }
        }

        // Reliable, mutually preferred groups form first. A softer centroid pass can then join
        // distinct-photo fragments, but requires average cross-group support as well as uniqueness.
        val seeds = mergeSFaceGroups(cores, SFACE_CORE_AVERAGE)
        val identities = mergeSFaceGroups(seeds, SFACE_FRAGMENT_CENTROID, reconcile = true)

        // Attach weak inputs against frozen anchors. Neither an attachment nor its metadata can
        // move a centroid, create a bridge, or make the next attachment score higher.
        val proposals = loose.mapNotNull { face -> proposeSFaceAttachment(face, identities) }
        val attached = HashSet<Int>()
        for (samePhoto in proposals.groupBy { it.target to faces[it.index].uri }.values) {
            val best = samePhoto.maxBy { it.similarity }
            if (samePhoto.any {
                    it !== best && best.similarity - it.similarity < SFACE_CO_OCCURRENCE_MARGIN
                }
            ) continue
            val target = identities[best.target]
            if (target.uris.add(faces[best.index].uri)) {
                target.members.add(best.index)
                attached.add(best.index)
            }
        }
        val unassigned = loose.filter { it.members.single() !in attached }
        val finalGroups = identities + mergeSFaceGroups(unassigned, SFACE_NON_CORE_AVERAGE) + invalid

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
                    val small = if (a.uris.size <= b.uris.size) a.uris else b.uris
                    val large = if (small === a.uris) b.uris else a.uris
                    if (small.any { it in large }) {
                        // A co-occurring lookalike is never eligible, but still casts a vote
                        // against merging another face with nearly the same score.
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
                    val floor = if (groups[i].anchorCount == 1 || groups[j].anchorCount == 1) {
                        SFACE_SINGLE_ANCHOR_AVERAGE
                    } else {
                        SFACE_FRAGMENT_AVERAGE
                    }
                    if (average[i] < floor || similarity[i] - runnerUp[i] < margin ||
                        similarity[i] - runnerUp[j] < margin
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

    private fun proposeSFaceAttachment(face: SFaceGroup, identities: List<SFaceGroup>): SFaceAttachment? {
        var best = -1
        var similarity = -1f
        var average = -1f
        var runnerUp = -1f
        for (i in identities.indices) {
            val group = identities[i]
            if (face.mean.size != group.mean.size) continue
            val avg = cosine(face.mean, group.mean)
            val score = avg / group.meanLength
            // A same-photo identity can still be the nearest face or runner-up. Do not let a
            // cannot-link hide ambiguity or turn a disallowed winner into an automatic fallback.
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
            similarity - runnerUp < SFACE_ATTACH_MARGIN || face.uris.single() in identities[best].uris
        ) return null
        return SFaceAttachment(face.members.single(), best, similarity)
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
