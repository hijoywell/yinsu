package com.yinsu.app.ui.gallery

import org.junit.Assert.assertEquals
import org.junit.Test

class GalleryZoomSelectionTest {
    private val tiers = listOf(3, 5, 15, 24)

    @Test fun defaultsFollowOrientation() {
        val zoom = GalleryZoomSelection()
        assertEquals(3, tiers[zoom.indexFor(landscape = false, tiers)])
        assertEquals(5, tiers[zoom.indexFor(landscape = true, tiers)])
        assertEquals(0, zoom.indexFor(landscape = true, listOf(3)))
    }

    @Test fun pinchOverridesOnlyItsOwnOrientationAndClampsToAvailableTiers() {
        val portrait = GalleryZoomSelection().withTier(landscape = false, tier = 3)
        assertEquals(24, tiers[portrait.indexFor(landscape = false, tiers)])
        assertEquals(5, tiers[portrait.indexFor(landscape = true, tiers)])
        val both = portrait.withTier(landscape = true, tier = 0)
        assertEquals(3, tiers[both.indexFor(landscape = true, tiers)])
        assertEquals(1, both.indexFor(landscape = false, listOf(3, 5)))
    }
}
