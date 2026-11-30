package com.yinsu.app.ui.search

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * Offline quality harness for the production person pass ([FaceClusters.clusterSFace]). Skipped
 * unless run with `-PyinsuFaces=<export file>`; the export comes from a pulled index DB
 * (`tools/export_faces.py`), so no face data is ever committed.
 *
 * It reports the failures a user actually sees, and it is what any future threshold or merge-rule
 * change has to be measured against:
 *  - how long a person pass takes, because that cost is paid when the search page opens;
 *  - how many "people" are single-face fragments, and how many albums that produces;
 *  - whether two detections from one photo share a cluster, which is never allowed;
 *  - how many same-outing face pairs (the strongest automatic positive signal in a personal
 *    gallery) stay split, and how many of those are near-identical.
 *
 * `-PyinsuSame=1,2,3` marks stored ids the user confirmed to be one person.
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

    private fun cosine(a: FloatArray, b: FloatArray): Float {
        var dot = 0f
        for (i in a.indices) dot += a[i] * b[i]
        return dot
    }

    @Test fun sFaceQualityReport() {
        val path = System.getProperty("yinsu.faces") ?: ""
        val outDir = System.getProperty("yinsu.out") ?: ""
        assumeTrue("set -PyinsuFaces=<export> to run", path.isNotEmpty() && File(path).exists())
        val rows = load(path)
        assertTrue("Expected a real export", rows.size > 100)
        val same = (System.getProperty("yinsu.same") ?: "").split(',').mapNotNull { it.trim().toIntOrNull() }.toSet()
        val faces = rows.map { it.face }

        val started = System.nanoTime()
        val assignments = FaceClusters.clusterSFace(faces).assignments
        val millis = (System.nanoTime() - started) / 1_000_000L
        assertTrue("the person pass must be deterministic", FaceClusters.clusterSFace(faces)
            .assignments.contentEquals(assignments))

        val clusters = assignments.indices.groupBy { assignments[it] }
        val singletons = clusters.values.count { it.size == 1 }
        val bigClusters = clusters.values.count { it.size >= 10 }
        val albums = clusters.values.count { it.map { i -> rows[i].uri }.distinct().size >= 2 }

        val sb = StringBuilder()
        sb.append("faces=${rows.size} clusters=${clusters.size} clusteringMs=$millis\n")
        sb.append("singletons=$singletons clustersWith>=10faces=$bigClusters albumsShown(>=2photos)=$albums\n")
        // Two detections inside one photo are different people by definition, and duplicates are
        // suppressed before indexing, so sharing a cluster is always a merge error.
        sb.append("same-photo faces merged into one cluster: " +
            "${clusters.values.sumOf { it.size - it.map { i -> rows[i].uri }.distinct().size }}\n")

        // Faces from one outing (different photos, close in time) are the strongest automatic
        // positive signal a personal gallery offers.
        val ordered = rows.indices.sortedBy { rows[it].face.timeSec ?: 0L }
        var pairs = 0
        var merged = 0
        var split = 0
        var worstCosine = 0f
        var worstPair: Pair<Int, Int>? = null
        for (a in ordered.indices) {
            for (b in a + 1 until minOf(a + 30, ordered.size)) {
                val i = ordered[a]
                val j = ordered[b]
                val ti = rows[i].face.timeSec ?: continue
                val tj = rows[j].face.timeSec ?: continue
                if (abs(ti - tj) > FaceClusters.BURST_WINDOW_SEC || rows[i].uri == rows[j].uri) continue
                pairs++
                if (assignments[i] == assignments[j]) {
                    merged++
                } else {
                    val c = cosine(rows[i].face.embedding, rows[j].face.embedding)
                    if (c >= 0.60f) {
                        split++
                        if (c > worstCosine) {
                            worstCosine = c
                            worstPair = i to j
                        }
                    }
                }
            }
        }
        sb.append(String.format("same-outing pairs=%d merged=%d (%.1f%%) splitWithCosine>=0.60=%d%n",
            pairs, merged, 100.0 * merged / maxOf(pairs, 1), split))
        worstPair?.let { (i, j) ->
            sb.append(String.format("  worst unmerged pair cosine=%.3f clusterSizes=%dx%d quality=%.2f/%.2f%n",
                worstCosine, clusters.getValue(assignments[i]).size, clusters.getValue(assignments[j]).size,
                rows[i].face.quality, rows[j].face.quality))
        }

        if (same.isNotEmpty()) {
            val ids = rows.indices.filter { rows[it].storedPerson in same }.map { assignments[it] }.toSet()
            sb.append("user-confirmed same person (stored=$same) -> clusters=${ids.size} " +
                "${if (ids.size == 1) "MERGED" else "SPLIT"}\n")
        }

        if (outDir.isNotEmpty()) {
            File(outDir).mkdirs()
            File(outDir, "sface-report.txt").writeText(sb.toString())
        }
        println(sb)
    }
}
