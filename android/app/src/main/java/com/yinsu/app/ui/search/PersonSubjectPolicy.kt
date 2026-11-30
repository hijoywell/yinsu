package com.yinsu.app.ui.search

import kotlin.math.abs
import kotlin.math.min

/** Per-detection admission for People, independent of smart album tags and identity similarity. */
internal object PersonSubjectPolicy {
    data class Face(val box: IntRect, val yawDeg: Float, val pitchDeg: Float)

    private val portrait = listOf("portrait", "selfie", "headshot", "close up")
    private val groupPortrait = listOf("group photo", "group portrait", "family photo", "family portrait", "class photo", "team photo")
    private val crowd = listOf("crowd", "pedestrian", "audience", "spectator", "street scene", "traffic", "parade")
    private val setting = listOf(
        "landscape", "mountain", "lake", "sea", "waterfall", "sunset", "beach", "forest", "scenery",
        "architecture", "building", "monument", "temple", "cityscape", "bridge", "museum", "stadium",
        "street", "road", "urban area", "tourist attraction", "skyline", "plaza", "marketplace",
    )
    private val nonHuman = listOf(
        "sculpture", "statue", "figurine", "doll", "toy", "plush", "teddy", "cartoon", "anime", "comics",
        "poster", "painting", "drawing", "illustration", "mannequin", "puppet", "bust", "pottery", "ceramic",
        "fresco", "mural", "bronze", "marble", "terracotta", "porcelain", "wax figure", "waxwork",
        "graphic design", "animation", "display screen", "theater mask", "halloween mask",
        "cat", "dog", "ape", "monkey", "gorilla", "chimpanzee", "panda",
    )
    private val human = listOf("person", "people", "selfie", "child", "baby", "toddler", "boy", "girl", "man", "woman", "human")

    private data class SubjectFace(val index: Int, val face: Face, val area: Float, val x: Float, val y: Float) {
        val box get() = face.box
        val posed get() = abs(face.yawDeg) <= 32f && abs(face.pitchDeg) <= 27f
        val composed get() = x in 0.12f..0.88f && y in 0.10f..0.79f
        val nearCenter get() = x in 0.25f..0.75f && y in 0.16f..0.72f
    }

    fun select(
        width: Int,
        height: Int,
        faces: List<Face>,
        labels: List<ScoredLabel>,
        isFrontCamera: Boolean = false,
    ): Set<Int> {
        if (width <= 0 || height <= 0) return emptySet()
        val frameArea = width.toFloat() * height
        val candidates = faces.mapIndexedNotNull { i, face ->
            val b = face.box
            val area = b.width.toFloat() * b.height / frameArea
            if (min(b.width, b.height) < MIN_FACE_SIDE || area < MIN_AREA) null else
                SubjectFace(i, face, area, (b.left + b.right) * 0.5f / width, (b.top + b.bottom) * 0.5f / height)
        }.sortedByDescending { it.area }
        val biggest = candidates.firstOrNull() ?: return emptySet()
        val explicitGroup = score(labels, groupPortrait) >= 0.62f
        val explicitPortrait = explicitGroup || score(labels, portrait) >= 0.68f
        val scene = score(labels, setting) >= 0.68f
        val clearHumanLabel = score(labels, human) >= 0.82f
        // Face count alone doesn't mean a crowd: look for layers of faces without a posed row.
        val flatCohort = candidates.filter { it.area >= biggest.area * 0.45f }
        val crowdLayout = flatCohort.size >= 6 && flatCohort.none { f ->
            flatCohort.count { g -> g.posed && inSameRow(f, g) } * 3 >= flatCohort.size * 2
        }
        val crowdScene = score(labels, crowd) >= 0.63f || crowdLayout
        val dense = candidates.size >= 5 || crowdScene

        val result = linkedSetOf<Int>()
        if (explicitGroup) {
            // Follow the connected foreground group through adjacent rows of similar scale.
            // Two equally tiny faces far behind it must not form a second group by themselves.
            val cohort = candidates.filter { it.area >= biggest.area * 0.24f && it.composed }
            val anchor = cohort.firstOrNull { it.nearCenter && it.area >= biggest.area * 0.45f } ?: cohort.firstOrNull()
            if (anchor != null) {
                val group = mutableListOf(anchor)
                val seen = hashSetOf(anchor.index)
                var cursor = 0
                while (cursor < group.size) {
                    val member = group[cursor++]
                    for (peer in cohort) {
                        if (peer.index !in seen && nearGroupPeer(member, peer)) {
                            group += peer
                            seen += peer.index
                        }
                    }
                }
                if (group.size >= 2) result += seen
            }
        }

        val sizable = candidates.filter { it.area >= (if (scene) 0.0085f else 0.0065f) && it.composed }
        for (f in sizable) {
            val row = sizable.filter { inSameRow(f, it) && nearGroupPeer(f, it) }
            val background = candidates.filter { g -> row.none { it.index == g.index } }
            val foregroundGroup = background.isNotEmpty() && background.first().area <= row.minOf { it.area } * 0.50f
            val groupComposition = row.size >= 2 && row.count { it.posed } * 3 >= row.size * 2 &&
                row.any { it.nearCenter } && (!crowdScene || foregroundGroup)
            if (groupComposition) row.forEach { result += it.index }
        }

        for (f in candidates) {
            // A close face need not be centered or front-facing. A medium-sized scene/crowd face
            // needs stronger evidence than the same composition in a conventional portrait.
            val competitor = candidates.firstOrNull { it.index != f.index }?.area ?: 0f
            val dominant = competitor < f.area * 0.46f
            val close = f.area >= 0.048f && (f.composed || f.area >= 0.09f) &&
                (!crowdScene || dominant || f.index in result)
            val explicit = explicitPortrait && f.area >= 0.0038f && f.composed &&
                (f.nearCenter || f.area >= 0.014f) && (dominant || f.index in result || !dense && f.area >= 0.016f)
            val selfie = isFrontCamera && !crowdScene && f.area >= 0.007f && f.composed &&
                (dominant && f.posed || f.index in result)
            val basicPortrait = f.nearCenter && dominant &&
                (f.area >= (if (scene || dense) 0.027f else 0.012f)) && (f.posed || f.area >= 0.021f)
            val fullBodyPortrait = clearHumanLabel && !scene && !dense && dominant && f.posed && f.area >= 0.0055f &&
                width <= height * 1.15f && f.x in 0.32f..0.68f && f.y in 0.16f..0.44f
            if (close || explicit || selfie || basicPortrait || fullBodyPortrait) result += f.index
        }
        return result
    }

    /** The local crop is always checked for admitted candidates, even when the full frame has no hint. */
    fun needsTighterCrop(full: List<ScoredLabel>, local: List<ScoredLabel>): Boolean =
        score(full, nonHuman) >= 0.72f || score(local, nonHuman) >= 0.64f || hasNonHumanHint(full)

    fun keepHuman(full: List<ScoredLabel>, local: List<ScoredLabel>, tight: List<ScoredLabel> = emptyList()): Boolean {
        val localObject = score(local, nonHuman)
        val tightObject = score(tight, nonHuman)
        val localHuman = score(local, human)
        val tightHuman = score(tight, human)
        val explicitObject = score(full, nonHuman) >= 0.74f
        // Generic labels like hair, smile or portrait are not evidence against a concrete object.
        if (tightObject >= 0.68f && tightHuman < tightObject + 0.10f) return false
        if (localObject >= 0.68f && maxOf(localHuman, tightHuman) < localObject + 0.08f) return false
        // A full-frame statue/toy cue isn't enough to reject a real person in a mixed photo,
        // but an ambiguous crop in this situation should not become a named/visible person.
        if (explicitObject) return maxOf(localHuman, tightHuman) >= 0.71f
        return true
    }

    private fun inSameRow(a: SubjectFace, b: SubjectFace): Boolean =
        abs(midY(a) - midY(b)) <= maxOf(a.box.height, b.box.height) * 0.70f

    private fun nearGroupPeer(a: SubjectFace, b: SubjectFace): Boolean =
        min(a.area, b.area) >= maxOf(a.area, b.area) * 0.42f &&
            abs(midX(a) - midX(b)) <= maxOf(a.box.width, b.box.width) * 4.0f &&
            abs(midY(a) - midY(b)) <= maxOf(a.box.height, b.box.height) * 2.0f

    private fun midX(f: SubjectFace) = (f.box.left + f.box.right) / 2f
    private fun midY(f: SubjectFace) = (f.box.top + f.box.bottom) / 2f
    private fun score(labels: List<ScoredLabel>, keys: List<String>): Float =
        labels.filter { label -> keys.any { matchKeyword(label.text, it) } }.maxOfOrNull { it.confidence } ?: 0f

    const val MIN_FACE_SIDE = 28
    private const val MIN_AREA = 0.0025f
}
