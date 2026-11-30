package com.yinsu.app.ui.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonSubjectPolicyTest {
    private fun face(x: Int, y: Int, side: Int, yaw: Float = 0f): PersonSubjectPolicy.Face {
        val half = side / 2
        return PersonSubjectPolicy.Face(IntRect(x - half, y - half, x - half + side, y - half + side), yaw, 0f)
    }

    private fun choose(vararg faces: PersonSubjectPolicy.Face, labels: List<ScoredLabel> = emptyList()) =
        PersonSubjectPolicy.select(1000, 800, faces.toList(), labels)

    @Test fun landscapeRejectsClearButSmallTouristsAndKeepsAnIntentionalScenicPortrait() {
        val scenery = listOf(ScoredLabel("Landscape", 0.95f), ScoredLabel("Person", 0.85f))
        assertTrue(choose(face(850, 515, 76), face(480, 535, 66), labels = scenery).isEmpty())
        assertEquals(setOf(0), choose(face(370, 295, 190, yaw = 35f), face(840, 515, 65), labels = scenery))
    }

    @Test fun crowdHasNoIndividualSubjectButForegroundPairDoes() {
        val people = arrayOf(face(180, 345, 89), face(320, 510, 90), face(500, 320, 105),
            face(610, 550, 95), face(800, 425, 102), face(735, 295, 89))
        val crowd = listOf(ScoredLabel("Crowd", 0.92f))
        assertTrue(choose(*people, labels = crowd).isEmpty())
        assertTrue(choose(*people).isEmpty())
        assertEquals(setOf(0, 1), choose(face(360, 260, 200), face(620, 265, 195), *people, labels = crowd))
    }

    @Test fun intentionallyPosedGroupDoesNotRequireCloseUpFaces() {
        val faces = arrayOf(face(290, 300, 78), face(425, 292, 75), face(565, 310, 80), face(720, 302, 76), face(795, 525, 59))
        assertEquals(setOf(0, 1, 2, 3), choose(*faces))
        val multiRow = arrayOf(face(390, 268, 54), face(525, 272, 54), face(445, 325, 59), face(574, 333, 59),
            face(765, 520, 57), face(835, 525, 57))
        assertEquals(setOf(0, 1, 2, 3), choose(*multiRow, labels = listOf(ScoredLabel("Class photo", 0.90f))))
    }

    @Test fun subjectDoesNotHaveToFaceCameraOrSitInTheCenter() {
        assertEquals(setOf(0), choose(face(155, 295, 210, yaw = 55f), face(670, 440, 61)))
        assertEquals(setOf(0), choose(face(530, 270, 80), labels = listOf(ScoredLabel("Portrait", 0.88f))))
    }

    @Test fun fullBodyCompositionNeedsMoreThanAVisibleHumanInASetting() {
        val candidate = listOf(face(410, 325, 82))
        val human = listOf(ScoredLabel("Person", 0.93f))
        assertEquals(setOf(0), PersonSubjectPolicy.select(800, 1200, candidate, human))
        assertTrue(PersonSubjectPolicy.select(800, 1200, candidate, human + ScoredLabel("Building", 0.90f)).isEmpty())
    }

    @Test fun uncertainSingletonsDoNotAppearUntilAnotherPhotoSupportsThem() {
        val single = mapOf(1 to listOf("photo1"), 2 to listOf("photo4"))
        assertTrue(personSections(single, emptyMap(), minPhotos = 2, requireRecurring = true).isEmpty())
        val confirmed = single + (1 to listOf("photo1", "photo2"))
        val sections = personSections(confirmed, emptyMap(), minPhotos = 2, requireRecurring = true)
        assertEquals(listOf("person_1"), sections.single().entries.map { it.id })
        assertEquals(listOf("photo1", "photo2"), sections.single().entries.single().paths)
    }

    @Test fun localizedToyOrStatueWinsAgainstFaceLikeAppearanceWithoutAWholeFrameHint() {
        val full = listOf(ScoredLabel("Vacation", 0.95f))
        val doll = listOf(ScoredLabel("Doll", 0.84f), ScoredLabel("Portrait", 0.93f), ScoredLabel("Eyelash", 0.91f))
        assertTrue(PersonSubjectPolicy.needsTighterCrop(full, doll))
        assertFalse(PersonSubjectPolicy.keepHuman(full, doll))
        assertFalse(PersonSubjectPolicy.keepHuman(full, emptyList(), listOf(ScoredLabel("Sculpture", 0.82f))))
        assertFalse(PersonSubjectPolicy.keepHuman(full, listOf(ScoredLabel("Monkey", 0.91f))))
    }

    @Test fun mixedPhotoKeepsTheRealPersonAndRejectsTheAmbiguousOrInanimateFace() {
        val full = listOf(ScoredLabel("Statue", 0.88f), ScoredLabel("Person", 0.78f))
        assertTrue(PersonSubjectPolicy.keepHuman(full, listOf(ScoredLabel("Woman", 0.85f))))
        assertFalse(PersonSubjectPolicy.keepHuman(full, listOf(ScoredLabel("Portrait", 0.92f))))
        assertFalse(PersonSubjectPolicy.keepHuman(full, listOf(ScoredLabel("Person", 0.76f)), listOf(ScoredLabel("Statue", 0.87f))))
        val holdingToy = listOf(ScoredLabel("Toy", 0.87f))
        assertTrue(PersonSubjectPolicy.keepHuman(holdingToy, listOf(ScoredLabel("Toy", 0.69f)), listOf(ScoredLabel("Child", 0.93f))))
    }
}
