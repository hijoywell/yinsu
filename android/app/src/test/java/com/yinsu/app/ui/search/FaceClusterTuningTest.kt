package com.yinsu.app.ui.search

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Offline tuning harness for [FaceClusters] on real data. Skipped unless run with
 * `-PyinsuFaces=<export file> -PyinsuOut=<report dir> -PyinsuSame=1,2,3` (stored ids known to be
 * one person). The export comes from the pulled index DB, so no face data is ever committed.
 */
class FaceClusterTuningTest {

    private class Row(val uri: String, val face: ClusterFace, val storedPerson: Int)

    private fun load(path: String): List<Row> {
        val bytes = DataInputStream(File(path).inputStream()).use { it.readBytes() }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val count = buf.int
        buf.int // dim
        return buildList {
            for (n in 0 until count) {
                val dim = buf.int
                val emb = FloatArray(dim) { buf.float }
                val quality = buf.float
                val isCore = buf.int != 0
                val person = buf.int
                val time = buf.long.takeIf { it >= 0 }
                val hasGps = buf.int != 0
                val lat = buf.double.takeIf { hasGps }
                val lon = buf.double.takeIf { hasGps }
                val hasClothing = buf.int != 0
                val clothingDim = buf.int
                val clothing = if (hasClothing) FloatArray(clothingDim) { buf.float } else null
                val uri = ByteArray(buf.int).also { buf.get(it) }.decodeToString()
                add(Row(uri, ClusterFace(uri, n, emb, quality, isCore, time, lat, lon, clothing), person))
            }
        }
    }

    private class Report(
        val persons: Int,
        val sameClusters: Int,
        val largestShare: Double,
        val mixed: List<String>,
        val composition: List<String>,
        val assignments: IntArray,
    )

    /** `same` lists stored ids that are one person; every other stored id is treated as a distinct person. */
    private fun run(rows: List<Row>, same: Set<Int>, tuning: ClusterTuning): Report {
        val result = FaceClusters.cluster(rows.map { it.face }, tuning = tuning)
        val byCluster = rows.indices.groupBy { result.assignments[it] }
        fun label(p: Int) = if (p in same) "p$p" else "p$p"
        val target = rows.indices.filter { rows[it].storedPerson in same }
        val parts = target.groupBy { result.assignments[it] }.values.sortedByDescending { it.size }
        val mixed = mutableListOf<String>()
        val composition = mutableListOf<String>()
        for (members in byCluster.values.sortedByDescending { it.size }) {
            val labels = members.groupingBy { label(rows[it].storedPerson) }.eachCount()
            val text = labels.entries.sortedByDescending { it.value }.joinToString(" ") { "${it.key}:${it.value}" }
            if (members.any { rows[it].storedPerson in same } || members.size >= 6) composition += "[${members.size}] $text"
            val strong = labels.filterValues { it >= 3 }
            if (strong.size >= 2 && strong.keys.any { it !in same.map { k -> "p$k" } }) {
                mixed += strong.entries.joinToString("/", prefix = "[", postfix = "]") { "${it.key}:${it.value}" }
            }
        }
        return Report(byCluster.size, parts.count { it.size >= 3 }, parts.first().size.toDouble() / target.size, mixed, composition, result.assignments)
    }

    private fun line(name: String, r: Report): String =
        "$name -> persons=${r.persons} SAME clusters>=3faces=${r.sameClusters} largestShare=${"%.2f".format(r.largestShare)} mixed=${r.mixed.size} ${r.mixed.take(10)}\n      " +
            r.composition.joinToString("\n      ")

    @Test fun tuningReport() {
        val path = System.getProperty("yinsu.faces") ?: ""
        val outDir = System.getProperty("yinsu.out") ?: ""
        assumeTrue("set -PyinsuFaces=<export> to run", path.isNotEmpty() && File(path).exists())
        val rows = load(path)
        assertTrue(rows.size > 100)
        val same = (System.getProperty("yinsu.same") ?: "").split(',').mapNotNull { it.trim().toIntOrNull() }.toSet()
        val sb = StringBuilder("faces=${rows.size} same=$same\n")

        val faces = rows.map { it.face }
        val a = FaceClusters.cluster(faces).assignments
        val b = FaceClusters.cluster(faces).assignments
        sb.append("deterministic=").append(a.contentEquals(b)).append('\n')

        val grid = buildList {
            add("baseline (shipped defaults)" to ClusterTuning())
            add("no fusion" to ClusterTuning(finalFusionThreshold = 0f))
            for (fusion in listOf(0.72f, 0.60f, 0.56f, 0.52f)) add("fusion=" to ClusterTuning(finalFusionThreshold = fusion))
        }
        for ((name, tuning) in grid) sb.append(line(name, run(rows, same, tuning))).append('\n')

        // Pairwise centroid similarity between the final clusters of the baseline, to calibrate fusion.
        val base = run(rows, same, ClusterTuning())
        fun norm(v: FloatArray): FloatArray {
            val o = v.copyOf(); var n = 0f; for (x in o) n += x * x; n = kotlin.math.sqrt(n); if (n > 0f) for (i in o.indices) o[i] /= n; return o
        }
        val gl = rows.indices.groupBy { base.assignments!![it] }.values.filter { it.size >= 5 }
        fun center(g: List<Int>): FloatArray {
            val s = FloatArray(512)
            for (i in g) { val e = norm(rows[i].face.embedding); for (d in 0 until s.size) s[d] += e[d] }
            return norm(s)
        }
        fun tag(g: List<Int>) = g.groupingBy { "p${rows[it].storedPerson}" }.eachCount().maxByOrNull { it.value }!!.key + ":" + g.size
        val pairs = mutableListOf<String>()
        for (i in gl.indices) for (j in i + 1 until gl.size) {
            val c = FaceClusters.cosine(center(gl[i]), center(gl[j]))
            if (c >= 0.40f) pairs += "${"%.3f".format(c)} ${tag(gl[i])} ~ ${tag(gl[j])}"
        }
        sb.append("PAIRS baseline final clusters with centroid cos >= 0.40:\n   ").append(pairs.sortedDescending().joinToString("\n   ")).append('\n')

        // Context-rescue terms for one stored fragment against the fused main clusters (clash flags not applied).
        val fragLabel = (System.getProperty("yinsu.frag") ?: "").toIntOrNull()
        if (fragLabel != null) {
            val fused = run(rows, same, ClusterTuning(finalFusionThreshold = 0.65f)).assignments!!
            val frag = rows.indices.filter { rows[it].storedPerson == fragLabel }
            val fragUris = frag.map { rows[it].uri }.toSet()
            val targets = rows.indices.filter { it !in frag }.groupBy { fused[it] }.values.filter { it.size >= 3 }
            for (t in targets) {
                val tUris = t.map { rows[it].uri }.toSet()
                var shared = 0; var centroid = -1f; var ev = -1f; var cloth = -1f; var burst = -1f
                val fc = FloatArray(512); val tc = FloatArray(512)
                for (i in frag + t) { val e = norm(rows[i].face.embedding); val acc = if (i in frag) fc else tc; for (d in 0 until 512) acc[d] += e[d] }
                centroid = FaceClusters.cosine(norm(fc), norm(tc))
                for (i in frag) for (j in t) {
                    if (rows[i].uri == rows[j].uri) shared++
                    val a = rows[i].face; val b = rows[j].face
                    val s = FaceClusters.cosine(norm(a.embedding), norm(b.embedding))
                    if (FaceClusters.isSameEvent(a, b)) {
                        if (s > ev) ev = s
                        if (a.clothing != null && b.clothing != null) cloth = maxOf(cloth, ClothingDescriptor.similarity(a.clothing, b.clothing))
                    }
                    if (FaceClusters.isSameEvent(a, b, FaceClusters.BURST_WINDOW_SEC) && s > burst) burst = s
                }
                val score = maxOf(
                    if (cloth >= 0.78f && maxOf(centroid, ev) >= 0.26f) maxOf(centroid, ev) + (cloth - 0.72f) * 0.65f else -1f,
                    if (burst >= 0.34f) maxOf(centroid, burst) + 0.08f else -1f,
                )
                sb.append("RESCUE p$fragLabel(${frag.size}) -> cluster[${t.size}] sharedPhotos=$shared centroid=${"%.3f".format(centroid)} eventFace=${"%.3f".format(ev)} cloth=${"%.3f".format(cloth)} burstFace=${"%.3f".format(burst)} score=${"%.3f".format(score)}\n")
            }
        }

        if (outDir.isNotEmpty()) {
            File(outDir).mkdirs()
            File(outDir, "tuning-report.txt").writeText(sb.toString())
        }
        println(sb)
    }
}
