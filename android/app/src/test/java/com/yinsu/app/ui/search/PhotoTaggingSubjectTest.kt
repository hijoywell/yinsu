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

    @Test fun mixedPeopleAndStatuePhotoKeepsPeopleButFlagsNonHumanHint() {
        val mixed = listOf(ScoredLabel("Girl", 0.95f), ScoredLabel("Toy", 0.88f), ScoredLabel("Figurine", 0.80f))
        // People present: the whole photo must NOT be suppressed...
        assertFalse(isNonHumanSubject(mixed))
        // ...but the non-human hint lets the tagger inspect individual face crops instead.
        assertTrue(hasNonHumanHint(mixed))

        val pureStatue = listOf(ScoredLabel("Statue", 0.90f), ScoredLabel("Sculpture", 0.85f))
        assertTrue(isNonHumanSubject(pureStatue))
        assertTrue(hasNonHumanHint(pureStatue))

        // A tight crop of the inanimate face carries no human signal -> per-face filter drops it.
        val statueCrop = listOf(ScoredLabel("Toy", 0.90f), ScoredLabel("Cartoon", 0.82f))
        assertTrue(isNonHumanSubject(statueCrop))
        // A tight crop of a real face carries human signal -> kept even if a stray object label fires.
        val realCrop = listOf(ScoredLabel("Smile", 0.90f), ScoredLabel("Hair", 0.85f), ScoredLabel("Toy", 0.70f))
        assertFalse(isNonHumanSubject(realCrop))
        // Tight face-crop detector: cartoon doll with painted hair/eyelash + strong Toy/Doll is rejected,
        // while a real child crop with strong Person/Girl identity is kept.
        val dollCropWithPaintedFeatures = listOf(
            ScoredLabel("Toy", 0.85f),
            ScoredLabel("Hair", 0.78f),
            ScoredLabel("Eyelash", 0.72f),
        )
        assertTrue(isNonHumanFaceCrop(dollCropWithPaintedFeatures))
        val realChildCrop = listOf(
            ScoredLabel("Girl", 0.86f),
            ScoredLabel("Smile", 0.88f),
            ScoredLabel("Toy", 0.74f),
        )
        assertFalse(isNonHumanFaceCrop(realChildCrop))
        // Museum exhibits (statue/bust/painting/pottery) are rejected even when "Portrait" fires.
        assertTrue(isNonHumanFaceCrop(listOf(ScoredLabel("Sculpture", 0.82f), ScoredLabel("Portrait", 0.78f))))
        assertTrue(isNonHumanFaceCrop(listOf(ScoredLabel("Painting", 0.79f), ScoredLabel("Art", 0.84f), ScoredLabel("Portrait", 0.75f))))
        assertTrue(isNonHumanFaceCrop(listOf(ScoredLabel("Pottery", 0.88f), ScoredLabel("Ceramic", 0.80f))))
        // No non-human hint at all -> pure portraits skip per-crop labeling entirely.
        assertFalse(hasNonHumanHint(listOf(ScoredLabel("Girl", 0.95f), ScoredLabel("Smile", 0.9f))))
    }

    @Test fun nonCameraArtworkRejectsMoviePostersWithoutDroppingMeituOrWeChatPhotos() {
        assertTrue(isNonCameraArtwork("poster.jpg", hasCameraExif = false))
        assertTrue(isNonCameraArtwork("fanart.jpg", hasCameraExif = false))
        assertTrue(isNonCameraArtwork("landscape.jpg", hasCameraExif = false))
        assertTrue(isNonCameraArtwork("random.png", hasCameraExif = false, labels = listOf(ScoredLabel("Poster", 0.80f))))
        // Real camera photos (with EXIF) and edited/WeChat family photos are kept.
        assertFalse(isNonCameraArtwork("poster.jpg", hasCameraExif = true))
        assertFalse(isNonCameraArtwork("MEITU_20250717_203022086.jpg", hasCameraExif = false))
        assertFalse(isNonCameraArtwork("mmexport1756478322868.jpg", hasCameraExif = false))
        assertFalse(isNonCameraArtwork("wx_camera_1795872595234.jpg", hasCameraExif = false))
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
