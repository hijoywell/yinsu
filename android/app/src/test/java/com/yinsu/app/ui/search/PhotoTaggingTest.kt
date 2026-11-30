package com.yinsu.app.ui.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoTaggingTest {
    @Test fun mapsMlKitLabelsToTags() {
        assertEquals(
            setOf(PhotoTag.Scenery, PhotoTag.Transport),
            photoTagsFromLabels(listOf("Sky", "Mountain", "Car")),
        )
        assertEquals(setOf(PhotoTag.Digital), photoTagsFromLabels(listOf("Mobile phone")))
        assertEquals(setOf(PhotoTag.Document), photoTagsFromLabels(listOf("Identity document", "Passport")))
        assertEquals(setOf(PhotoTag.Children, PhotoTag.Plant), photoTagsFromLabels(listOf("Child", "Flower")))
    }

    @Test fun wordBoundariesKeepFoodOutOfTransport() {
        assertTrue(photoTagsFromLabels(listOf("Car")).contains(PhotoTag.Transport))
        assertFalse(photoTagsFromLabels(listOf("Carrot")).contains(PhotoTag.Transport))
        assertFalse(photoTagsFromLabels(listOf("Cataract")).contains(PhotoTag.Transport))
        assertFalse(photoTagsFromLabels(listOf("Scatter")).contains(PhotoTag.Document))
    }

    @Test fun personLabelsTriggerFaceStep() {
        assertTrue(isPersonLabel("Portrait of a woman"))
        assertTrue(isPersonLabel("Selfie"))
        assertFalse(isPersonLabel("Mountain landscape"))
    }

    @Test fun filenameAndFolderRulesDetectScreenshots() {
        assertEquals(PhotoTag.Screenshot, classifyPhoto("Screenshot_20250923_120000.jpg", null))
        assertEquals(PhotoTag.Screenshot, classifyPhoto("IMG_123.jpg", "截图"))
        assertEquals(PhotoTag.Screenshot, classifyPhoto("IMG_123.jpg", "Screenshots"))
        assertEquals(PhotoTag.Screenshot, classifyPhoto("S61126-142030.jpg", "Pictures"))
        assertEquals(null, classifyPhoto("wx_camera_1750000000000.jpg", "Camera"))
    }

    @Test fun selfieRequiresCloseFrontalOrFrontCameraNotAnySingleFace() {
        // Distant solo portrait (face is only 10% wide, rear camera) should NOT be tagged Selfie.
        val distant = classifyPhotoContent(
            labels = listOf(ScoredLabel("Person", 0.90f)),
            faces = listOf(DetectedFaceSummary(width = 100, height = 100, yawDeg = 5f, pitchDeg = 0f)),
            imgWidth = 1000,
            imgHeight = 1400,
            isFrontCamera = false,
        )
        assertFalse(PhotoTag.Selfie in distant)

        // Close frontal face (30% wide) IS tagged Selfie.
        val closeUp = classifyPhotoContent(
            labels = listOf(ScoredLabel("Smile", 0.85f)),
            faces = listOf(DetectedFaceSummary(width = 300, height = 300, yawDeg = 8f, pitchDeg = 5f)),
            imgWidth = 1000,
            imgHeight = 1400,
        )
        assertTrue(PhotoTag.Selfie in closeUp)
    }

    @Test fun groupIgnoresTinyBackgroundPasserby() {
        val withPasserby = classifyPhotoContent(
            labels = listOf(ScoredLabel("Person", 0.90f)),
            faces = listOf(
                DetectedFaceSummary(width = 280, height = 280, yawDeg = 0f, pitchDeg = 0f),
                DetectedFaceSummary(width = 60, height = 60, yawDeg = 10f, pitchDeg = 0f),
            ),
            imgWidth = 1000,
            imgHeight = 1400,
        )
        assertFalse(PhotoTag.Group in withPasserby)

        val realGroup = classifyPhotoContent(
            labels = listOf(ScoredLabel("People", 0.90f)),
            faces = listOf(
                DetectedFaceSummary(width = 220, height = 220, yawDeg = 0f, pitchDeg = 0f),
                DetectedFaceSummary(width = 190, height = 190, yawDeg = 5f, pitchDeg = 0f),
            ),
            imgWidth = 1000,
            imgHeight = 1400,
        )
        assertTrue(PhotoTag.Group in realGroup)
    }

    @Test fun suppressesPortraitBackgroundAndFurFalsePositives() {
        // Outdoor close portrait with sky, grass, and fur coat misread as Dog:0.78
        val tags = classifyPhotoContent(
            labels = listOf(
                ScoredLabel("Sky", 0.80f),
                ScoredLabel("Grass", 0.78f),
                ScoredLabel("Dog", 0.78f),
                ScoredLabel("Toy", 0.90f),
            ),
            faces = listOf(DetectedFaceSummary(width = 320, height = 320, yawDeg = 5f, pitchDeg = 0f)),
            imgWidth = 1000,
            imgHeight = 1400,
        )
        assertTrue(PhotoTag.Selfie in tags)
        assertFalse(PhotoTag.Scenery in tags)
        assertFalse(PhotoTag.Plant in tags)
        assertFalse(PhotoTag.Animal in tags)
        assertFalse(PhotoTag.Children in tags)

        // Solo cat photo at 0.81 IS recognized as Animal.
        val pet = classifyPhotoContent(
            labels = listOf(ScoredLabel("Cat", 0.81f)),
            faces = emptyList(),
            imgWidth = 1000,
            imgHeight = 1000,
        )
        assertTrue(PhotoTag.Animal in pet)
    }

    @Test fun fuzzyAlbumSearchHandlesSuffixesAndSynonymsWithoutFalseCityMatch() {
        assertTrue(matchesAlbumQuery("重庆", "重庆市", setOf("重庆市")))
        assertTrue(matchesAlbumQuery("2025", "2025年", emptySet()))
        assertTrue(matchesAlbumQuery("小狗", PhotoTag.Animal.label, PhotoTag.Animal.aliases))
        // "上海" must NOT falsely hit Scenery because of single-char alias "海".
        assertFalse(matchesAlbumQuery("上海", PhotoTag.Scenery.label, PhotoTag.Scenery.aliases))
    }

    @Test fun homeShowsOneBlockPerCategoryInDisplayOrder() {
        val album = listOf(PhotoTimeAlbum("2025年", listOf("a", "b")))
        val sections = listOf(
            PhotoAlbumSection("地点", listOf(PhotoTimeAlbum("兰州", listOf("a")))),
            PhotoAlbumSection("人物", listOf(PhotoTimeAlbum("2张", listOf("a", "b"), id = "person_0"))),
            PhotoAlbumSection("智能分类", tagSections(mapOf(
                PhotoTag.Scenery to listOf("a"),
                PhotoTag.Children to listOf("a", "b"),
            )).single().entries),
        )
        val home = homeSections(album, sections)
        // People first, then categories by photo count, places, time; "时间" comes from the time albums.
        assertEquals(listOf("人物", "智能分类", "地点", "时间"), home.map { it.title })
        assertEquals(listOf("儿童", "风景"), home[1].entries.map { it.title })
        assertEquals(listOf("1 位", "2 类", "1 处", "1 组"), home.map { "${it.entries.size} ${it.unit}" })
        // A missing category simply leaves no block.
        assertEquals(listOf("时间"), homeSections(album, emptyList()).map { it.title })
    }

    @Test fun screenshotsNeverEnterGroupSelfieOrDigital() {
        // Gallery grid screenshot caught by ML Kit (even without "Screenshot" in filename):
        val mlShot = classifyPhotoContent(
            labels = listOf(ScoredLabel("Screenshot", 0.88f), ScoredLabel("Mobile phone", 0.80f)),
            faces = listOf(
                DetectedFaceSummary(width = 200, height = 200, yawDeg = 0f, pitchDeg = 0f),
                DetectedFaceSummary(width = 200, height = 200, yawDeg = 0f, pitchDeg = 0f),
            ),
            imgWidth = 1272,
            imgHeight = 2772,
            hasCameraExif = false,
        )
        assertEquals(setOf(PhotoTag.Screenshot), mlShot)

        // ADB screencap PNG matching phone screen dimensions (no camera EXIF, no "Screenshot" in name):
        assertTrue(isScreenCapture("_g3.png", 1272, 2772, hasCameraExif = false, screenW = 1272, screenH = 2772))
        assertTrue(isScreenCapture("_nav_portrait.png", 1080, 2400, hasCameraExif = false))
        // Real camera photo with EXIF or standard 4:3 PNG is NOT a screen capture:
        assertFalse(isScreenCapture("IMG_001.jpg", 1272, 2772, hasCameraExif = true, screenW = 1272, screenH = 2772))
        assertFalse(isScreenCapture("avatar.png", 512, 512, hasCameraExif = false))
    }

    @Test fun tagSectionsLeadWithPhotosThatBelongToOneCategoryOnly() {
        val sections = tagSections(mapOf(
            PhotoTag.Scenery to listOf("shared", "mountain"),
            PhotoTag.Group to listOf("shared", "family"),
        ))
        val scenery = sections.single().entries.first { it.title == "风景" }
        val group = sections.single().entries.first { it.title == "合影" }
        // Both lists used to start with "shared", so the two covers were the same photo.
        assertEquals("mountain", scenery.paths.first())
        assertEquals("family", group.paths.first())
        assertEquals(setOf("shared", "mountain"), scenery.paths.toSet())
    }

    @Test fun sceneryExcludesAnyPhotoWithAPerson() {
        val lake = listOf(ScoredLabel("Lake", 0.90f), ScoredLabel("Sky", 0.85f))
        // A group shot by the lake used to land in both 合影 and 风景.
        val group = classifyPhotoContent(
            labels = lake,
            faces = listOf(
                DetectedFaceSummary(width = 300, height = 300, yawDeg = 0f, pitchDeg = 0f),
                DetectedFaceSummary(width = 260, height = 260, yawDeg = 5f, pitchDeg = 0f),
            ),
            imgWidth = 1200, imgHeight = 1600,
        )
        assertTrue(PhotoTag.Group in group)
        assertFalse(PhotoTag.Scenery in group)

        // One person standing in the landscape is a portrait, not scenery.
        val solo = classifyPhotoContent(
            labels = lake,
            faces = listOf(DetectedFaceSummary(width = 90, height = 90, yawDeg = 0f, pitchDeg = 0f)),
            imgWidth = 2400, imgHeight = 1600,
        )
        assertFalse(PhotoTag.Scenery in solo)

        val pureLandscape = classifyPhotoContent(labels = lake, faces = emptyList(), imgWidth = 1200, imgHeight = 1600)
        assertTrue(PhotoTag.Scenery in pureLandscape)
    }

    @Test fun coverIsPinnedOnceAndOnlyReplacedWhenThatPhotoIsGone() {
        fun face(idx: Int, score: Float) = CoverCandidate("photo", idx, "/crop$idx.jpg", score)
        // First choice: the sharpest face.
        val first = resolveCovers(listOf(face(0, 0.5f), face(1, 0.9f)), pins = emptySet())!!
        assertEquals("/crop1.jpg", first.crop)
        assertEquals(listOf("photo" to 1), first.pin)
        val pins = setOf("photo" to 1)

        // A sharper face of the same person shows up later: the cover must not change.
        val same = resolveCovers(listOf(face(0, 0.5f), face(1, 0.9f), face(2, 1.0f)), pins)!!
        assertEquals("/crop1.jpg", same.crop)
        assertTrue(same.pin.isEmpty() && same.unpin.isEmpty())

        // The pinned photo was deleted: a new cover is chosen and pinned.
        val replaced = resolveCovers(listOf(face(0, 0.5f), face(2, 1.0f)), pins)!!
        assertEquals("/crop2.jpg", replaced.crop)
        assertEquals(listOf("photo" to 2), replaced.pin)

        // Two pinned people merge into one group: the cover of the larger former group survives.
        val other = CoverCandidate("other", 0, "/other0.jpg", 0.3f, prior = 300)
        val mergedPins = pins + ("other" to 0)
        val merged = resolveCovers(listOf(face(0, 0.5f), face(1, 0.9f), other), mergedPins)!!
        assertEquals("/other0.jpg", merged.crop)
        assertEquals(listOf("photo" to 1), merged.unpin)
        assertTrue(merged.pin.isEmpty())

        // Nobody has a usable face crop.
        assertEquals(null, resolveCovers(listOf(CoverCandidate("photo", 3, null, 1f)), mergedPins))
    }

    @Test fun uncertainFacesRemainBrowsableWithoutCreatingSingletonPeople() {
        val entries = personSections(
            people = mapOf(0 to listOf("a", "b"), 1 to listOf("b", "b"), 2 to listOf("c")),
            covers = emptyMap(), minPhotos = 2, showUnclustered = true,
        ).single().entries
        assertEquals(listOf("person_0", UNCLUSTERED_FACES), entries.map { it.id })
        // "b" already belongs to recognized person_0 (e.g. passerby behind a family member);
        // only truly uncategorized photo "c" stays in UNCLUSTERED_FACES.
        assertEquals(setOf("c"), entries.last().paths.toSet())
    }

    @Test fun personSectionsFilterSingletonsAndKeepUniqueIds() {
        val sections = personSections(
            people = mapOf(
                0 to listOf("a", "b", "c"),
                1 to listOf("d", "e", "f"),
                2 to listOf("stranger"),
            ),
            covers = mapOf(0 to "/c0.jpg", 1 to "/c1.jpg", 2 to "/c2.jpg"),
        )
        val entries = sections.single().entries
        assertEquals(2, entries.size)
        assertEquals("3张", entries[0].title)
        assertEquals("3张", entries[1].title)
        assertNotEquals(entries[0].id, entries[1].id)
    }
}
