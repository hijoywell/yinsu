package com.yinsu.app.ui.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoTaggingSubjectTest {
    @Test fun plantsInAPortraitBackgroundDoNotQualify() {
        val plants = arrayOf("Flower" to 0.97f, "Grass" to 0.91f)

        // A detectable but distant or turned face used to allow strong Plant labels through.
        assertFalse(PhotoTag.Plant in tags(*plants, faces = listOf(distantFace)))
        // A person label guards the same rule when face detection misses the subject.
        assertFalse(PhotoTag.Plant in tags(*plants, "Girl" to 0.93f))
        assertTrue(PhotoTag.Plant in tags(*plants))
    }

    @Test fun foodRequiresConfidentFoodEvidenceNotDiningContext() {
        assertFalse(PhotoTag.Food in tags("Restaurant" to 0.99f))
        assertFalse(PhotoTag.Food in tags("Dish" to 0.75f, "Coffee" to 0.70f))
        assertFalse(PhotoTag.Food in tags("Meal" to 0.98f, "Cake" to 0.85f, faces = listOf(distantFace)))

        assertTrue(PhotoTag.Food in tags("Food" to 0.89f))
        assertTrue(PhotoTag.Food in tags("Cake" to 0.88f))
        assertTrue(PhotoTag.Food in tags("Cake" to 0.96f, faces = listOf(distantFace)))
    }

    @Test fun transportRequiresAVehicleNotJustRoadOrTraffic() {
        assertFalse(PhotoTag.Transport in tags("Road" to 0.99f, "Traffic" to 0.99f))
        assertFalse(PhotoTag.Transport in tags("Car" to 0.72f, "Road" to 0.95f))
        assertFalse(PhotoTag.Transport in tags("Girl" to 0.94f, "Vehicle" to 0.98f, "Car" to 0.87f))

        assertTrue(PhotoTag.Transport in tags("Road" to 0.99f, "Car" to 0.89f))
        assertTrue(PhotoTag.Transport in tags("Vehicle" to 0.89f))
        assertTrue(PhotoTag.Transport in tags("Bicycle" to 0.96f, faces = listOf(distantFace)))
    }

    @Test fun animalBackdropDoesNotClassifyASoloPortraitAsAnimal() {
        assertFalse(PhotoTag.Animal in tags("Girl" to 0.95f, "Animal" to 0.98f))
        assertFalse(PhotoTag.Animal in tags("Girl" to 0.96f, "Dog" to 0.91f))
        assertFalse(PhotoTag.Animal in tags("Dog" to 0.89f, "Animal" to 0.97f, faces = listOf(distantFace)))
        assertFalse(PhotoTag.Animal in tags("Pet dog" to 0.91f, faces = listOf(distantFace)))

        // A standalone pet retains the existing species bar. A real animal can also co-occur with people.
        assertTrue(PhotoTag.Animal in tags("Cat" to 0.81f))
        assertTrue(PhotoTag.Animal in tags("Wildlife" to 0.88f))
        assertTrue(PhotoTag.Animal in tags("Dog" to 0.96f, faces = listOf(distantFace)))
        assertTrue(PhotoTag.Animal in tags("Dog" to 0.92f, "Pet" to 0.90f, faces = listOf(distantFace)))
    }

    @Test fun filenamesAndFoldersCannotOverrideStrictSubjectRules() {
        for (tag in listOf(PhotoTag.Plant, PhotoTag.Food, PhotoTag.Transport, PhotoTag.Animal)) {
            assertEquals(null, classifyPhoto("IMG_123.jpg", tag.label))
            assertEquals(null, classifyPhoto("${tag.label}.jpg", null))
            assertFalse(tag in tags("Girl" to 0.94f, ruleTag = tag))
        }
        assertEquals(PhotoTag.Document, classifyPhoto("IMG_123.jpg", "证件"))
        assertEquals(PhotoTag.Screenshot, classifyPhoto("Screenshot_001.jpg", "植物"))
    }

    private val distantFace = DetectedFaceSummary(width = 100, height = 100, yawDeg = 32f, pitchDeg = 0f)

    private fun tags(
        vararg labels: Pair<String, Float>,
        faces: List<DetectedFaceSummary> = emptyList(),
        ruleTag: PhotoTag? = null,
    ): Set<PhotoTag> = classifyPhotoContent(
        labels = labels.map { (text, score) -> ScoredLabel(text, score) },
        faces = faces,
        imgWidth = 1000,
        imgHeight = 1400,
        ruleTag = ruleTag,
    )
}
