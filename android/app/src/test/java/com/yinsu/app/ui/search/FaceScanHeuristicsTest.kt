package com.yinsu.app.ui.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class FaceScanHeuristicsTest {
    @Test fun nonHumanSubjectRejectsStatuesDollsAndClocksWithoutHumanSignal() {
        assertTrue(isNonHumanSubject(listOf(ScoredLabel("Sculpture", 0.82f), ScoredLabel("Artifact", 0.71f))))
        assertTrue(isNonHumanSubject(listOf(ScoredLabel("Toy", 0.78f), ScoredLabel("Plush", 0.74f))))
        assertTrue(isNonHumanSubject(listOf(ScoredLabel("Clock", 0.88f), ScoredLabel("Wood", 0.65f))))
    }

    @Test fun nonHumanSubjectKeepsPersonHoldingAToyOrNextToStatue() {
        assertFalse(isNonHumanSubject(listOf(ScoredLabel("Toy", 0.85f), ScoredLabel("Child", 0.70f))))
        assertFalse(isNonHumanSubject(listOf(ScoredLabel("Sculpture", 0.80f), ScoredLabel("Person", 0.62f))))
        assertFalse(isNonHumanSubject(listOf(ScoredLabel("Smile", 0.76f), ScoredLabel("Doll", 0.72f))))
        assertFalse(isNonHumanSubject(listOf(ScoredLabel("Nature", 0.90f), ScoredLabel("Sky", 0.85f))))
    }

    @Test fun tilePassSkipsEmptyScenesAndSingleLargePortraits() {
        assertFalse(needsTilePasses(1600, 1200, faceMinSides = emptyList(), marginalHints = 0))
        assertFalse(needsTilePasses(1600, 1200, faceMinSides = listOf(180), marginalHints = 0))
        assertFalse(needsTilePasses(800, 600, faceMinSides = listOf(30), marginalHints = 3))
    }

    @Test fun tilePassRunsOnHintsSmallFacesAndGroupShots() {
        assertTrue(needsTilePasses(1600, 1200, faceMinSides = emptyList(), marginalHints = 1))
        assertTrue(needsTilePasses(1600, 1200, faceMinSides = listOf(48), marginalHints = 0))
        assertTrue(needsTilePasses(1600, 1200, faceMinSides = listOf(120, 110), marginalHints = 0))
    }

    @Test fun combineFlipEmbeddingsAveragesAndReNormalizesSafely() {
        val a = floatArrayOf(1f, 0f, 0f)
        val b = floatArrayOf(0f, 1f, 0f)
        val combined = combineFlipEmbeddings(a, b)
        val norm = sqrt(combined.sumOf { it.toDouble() * it }).toFloat()
        assertEquals(1f, norm, 1e-5f)
        assertEquals(combined[0], combined[1], 1e-5f)
        assertTrue(combined[0] > 0.70f)

        // Antipodal inputs fall back cleanly to the original unit vector instead of NaN/zero.
        val opposite = floatArrayOf(-1f, 0f, 0f)
        val fallback = combineFlipEmbeddings(a, opposite)
        assertEquals(1f, fallback[0], 1e-5f)
        assertEquals(0f, fallback[1], 1e-5f)
    }
}
