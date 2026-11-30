package com.yinsu.app.ui.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression guard for cross-pass de-duplication. The overlapping tile passes can report the same
 * face twice with boxes that disagree under IoU; each survivor used to become its own person. A
 * genuinely nested small face (a baby held in front of an adult) must still survive.
 */
class DetectionOverlapTest {
    /** YuNet row: x, y, w, h, left eye, right eye, nose, mouth right, mouth left, score. */
    private fun row(box: PxBox, eyeLeft: Pair<Float, Float>, eyeRight: Pair<Float, Float>): FloatArray =
        floatArrayOf(
            box.left.toFloat(), box.top.toFloat(), box.width.toFloat(), box.height.toFloat(),
            eyeLeft.first, eyeLeft.second, eyeRight.first, eyeRight.second,
            (eyeLeft.first + eyeRight.first) / 2, eyeLeft.second + 30f,
            eyeLeft.first + 5f, eyeLeft.second + 55f, eyeRight.first - 5f, eyeRight.second + 55f,
            0.9f,
        )

    private fun keep(vararg faces: Pair<PxBox, FloatArray>) = keptDetectionIndices(
        boxes = faces.map { it.first },
        confidences = List(faces.size) { 0.9f },
        landmarkRows = faces.map { it.second },
        iouLimit = 0.35f,
        eyeLimit = 0.6f,
    )

    private val eyes = { b: PxBox ->
        val cx = b.left + b.width / 2f
        val cy = b.top + b.height * 0.38f
        val half = b.width * 0.22f
        Pair(cx - half, cy) to Pair(cx + half, cy)
    }

    @Test fun identicalDetectionSurvivesOnce() {
        val a = PxBox(100, 100, 180, 200)
        val (l, r) = eyes(a)
        assertEquals(1, keep(a to row(a, l, r), a to row(a, l, r)).size)
    }

    @Test fun shiftedDuplicateWithDifferentBoxSizeIsSuppressedByLandmarks() {
        val tight = PxBox(100, 100, 180, 200)
        val wider = PxBox(100, 100, 260, 340)   // same face, box also takes in hair
        assertTrue("the boxes must disagree under IoU", overlapIoU(tight, wider) < 0.35f)
        val (l, r) = eyes(tight)               // the same face: the eyes are in the same place
        assertEquals(1, keep(tight to row(tight, l, r), wider to row(wider, l, r)).size)
    }

    @Test fun nestedSmallerFaceOfADifferentPersonSurvives() {
        val adult = PxBox(100, 60, 300, 320)
        val baby = PxBox(150, 220, 210, 290)
        val (al, ar) = eyes(adult)
        val (bl, br) = eyes(baby)
        val offset = checkNotNull(eyeOffsetInEyeUnits(row(adult, al, ar), row(baby, bl, br)))
        assertTrue("the baby's eyes are elsewhere: $offset", offset >= 0.6f)
        assertEquals(2, keep(adult to row(adult, al, ar), baby to row(baby, bl, br)).size)
    }

    @Test fun sideBySideFacesBothSurvive() {
        val a = PxBox(0, 0, 80, 100)
        val b = PxBox(120, 0, 200, 100)
        val (al, ar) = eyes(a)
        val (bl, br) = eyes(b)
        assertEquals(2, keep(a to row(a, al, ar), b to row(b, bl, br)).size)
    }

    @Test fun unusableLandmarksFallBackToBoxOverlap() {
        val a = PxBox(0, 0, 80, 80)
        val b = PxBox(200, 0, 280, 80)
        val flat = FloatArray(15)
        assertNull(eyeOffsetInEyeUnits(flat, flat))
        assertEquals(2, keep(a to flat, b to flat).size)
    }

    @Test fun higherConfidenceCandidateIsTheOneKept() {
        val tight = PxBox(100, 100, 180, 200)
        val wider = PxBox(100, 100, 260, 340)
        val (l, r) = eyes(tight)
        val kept = keptDetectionIndices(
            boxes = listOf(tight, wider),
            confidences = listOf(0.81f, 0.94f),
            landmarkRows = listOf(row(tight, l, r), row(wider, l, r)),
            iouLimit = 0.35f,
            eyeLimit = 0.6f,
        )
        assertEquals(listOf(1), kept)
    }
}
