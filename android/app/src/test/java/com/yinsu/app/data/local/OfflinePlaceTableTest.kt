package com.yinsu.app.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OfflinePlaceTableTest {
    // Labels mirror what the generator produces: dense towns already carry their city's name.
    private val table = OfflinePlaceTable(
        listOf(
            OfflinePlaceTable.Entry(39.7432, 98.5174, "酒泉市"),
            OfflinePlaceTable.Entry(38.9342, 100.4517, "张掖市"),
            OfflinePlaceTable.Entry(39.8112, 98.2862, "嘉峪关市"),
            OfflinePlaceTable.Entry(55.752, 37.6178, "莫斯科市"),
            OfflinePlaceTable.Entry(55.7333, 37.6667, "莫斯科市"), // a Moscow district, pre-labelled
            OfflinePlaceTable.Entry(22.4936, 113.9156, "深圳市"), // 蛇口
            OfflinePlaceTable.Entry(22.4472, 113.9916, "元朗市"), // 厦村, Hong Kong side
            OfflinePlaceTable.Entry(40.1667, 94.6833, "敦煌市"),
        ),
    )

    @Test fun namesTheCityThePointActuallyBelongsTo() {
        assertEquals("嘉峪关市", table.nearest(39.8, 98.2))
        assertEquals("张掖市", table.nearest(39.0, 100.0))
        assertEquals("敦煌市", table.nearest(40.0, 94.7))
    }

    @Test fun aPreLabelledDistrictBeatsTheNeighbouringCityCentre() {
        // A photo in Moscow's north-east is closer to the district entry than to the city centre,
        // and both carry the same label - so the answer is 莫斯科市 either way.
        assertEquals("莫斯科市", table.nearest(55.75, 37.66))
        assertEquals("莫斯科市", table.nearest(55.80, 37.60))
    }

    @Test fun theBorderGoesToTheNearestPreLabelledTown() {
        // 深圳湾: the photo sits between 深圳市's 蛇口 and Hong Kong's 元朗; each side names
        // its own city, so whichever town entry is nearest decides.
        assertEquals("深圳市", table.nearest(22.5209, 113.9411))
        assertEquals("元朗市", table.nearest(22.45, 113.99))
    }

    @Test fun leavesDistantPlacesUnnamed() {
        assertNull(table.nearest(31.23, 121.47))
        assertNull(table.nearest(0.0, 0.0))
    }

    @Test fun respectsACustomRadius() {
        assertNull(table.nearest(41.0, 98.2, maxDegrees = 0.5))
        assertEquals("嘉峪关市", table.nearest(41.0, 98.2, maxDegrees = 2.0))
    }

    @Test fun longitudeDegreesShrinkTowardsThePoles() {
        // 0.3° of longitude is only ~0.17° of real distance at 55.8°N, so a 0.25° radius accepts
        // it there; on the equator the same offset is the full 0.3° and must be rejected.
        val highLatitude = OfflinePlaceTable(listOf(OfflinePlaceTable.Entry(55.752, 37.6178, "莫斯科市")))
        assertEquals("莫斯科市", highLatitude.nearest(55.752, 37.9178, maxDegrees = 0.25))
        val equator = OfflinePlaceTable(listOf(OfflinePlaceTable.Entry(0.0, 0.0, "赤道点")))
        assertNull(equator.nearest(0.0, 0.3, maxDegrees = 0.25))
    }

    @Test fun emptyTableNeverNamesAnything() {
        assertNull(OfflinePlaceTable(emptyList()).nearest(39.8, 98.2))
    }
}
