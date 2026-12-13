package com.yinsu.app.ui.search

import com.yinsu.app.data.local.PlaceAnchor
import com.yinsu.app.data.remote.DeviceSearchAlbum
import com.yinsu.app.data.remote.DeviceSearchOverview
import com.yinsu.app.data.remote.DeviceSearchSection
import com.yinsu.app.data.remote.DeviceSearchSnapshot
import org.junit.Assert.*
import org.junit.Test

class DeviceSceneSearchTest {
    private val person = DeviceSearchAlbum("person:1", "人物 1", 100, aliases = listOf("Alex", "家人"))
    private val scenery = DeviceSearchAlbum("scene:风景", "风景", 437, aliases = listOf("Lake"))
    private val group = DeviceSearchAlbum("scene:合影", "合影", 32, aliases = listOf("家人"))
    private val time = DeviceSearchAlbum("time:2026-12", "2026年12月", 20, aliases = listOf("December"))
    private val place = DeviceSearchAlbum("place:sz", "深圳市", 225, aliases = listOf("Shenzhen"))
    private val board = DeviceSearchSnapshot(DeviceSearchOverview(listOf(
        DeviceSearchSection("places", "地点", "处", listOf(place)),
        DeviceSearchSection("times", "时间", "组", listOf(time)),
        DeviceSearchSection("scenes", "智能分类", "类", listOf(scenery, group)),
        DeviceSearchSection("people", "人物", "位", listOf(person)),
    )))

    @Test fun namesAPlaceCellFromTheNearestKnownCityWithoutReachingTooFar() {
        // Anchors are individual photos of the phone's own index, so they sit inside the cell the
        // board reports (the city centre would be tens of kilometres away from a cell's centre).
        val anchors = listOf(
            PlaceAnchor("酒泉市", 39.82, 98.18),
            PlaceAnchor("张掖市", 38.95, 100.02),
            PlaceAnchor("莫斯科市", 55.79, 37.62),
        )
        assertEquals("酒泉市", nearestPlaceName(anchors, 39.8, 98.2))
        assertEquals("张掖市", nearestPlaceName(anchors, 39.0, 100.0))
        assertEquals("莫斯科市", nearestPlaceName(anchors, 55.8, 37.6))
        // Nothing within reach keeps the board's coordinate title instead of inventing a city.
        assertNull(nearestPlaceName(anchors, 31.2, 121.5))
        assertNull(nearestPlaceName(emptyList(), 39.8, 98.2))
        // A wider search radius is honoured when the caller asks for it.
        assertEquals("酒泉市", nearestPlaceName(anchors, 40.0, 98.2, maxDegrees = 0.5))
    }

    @Test fun placeAlbumsExposeTheirCoordinatesForReverseGeocoding() {
        // The board only knows the EXIF grid cell; the phone turns it into a place name.
        assertEquals(39.8 to 98.2, devicePlaceCoordinates(DeviceSearchAlbum("place:398:982", "约 北纬39.8° 东经98.2°", 172)))
        assertEquals(-33.9 to 151.2, devicePlaceCoordinates(DeviceSearchAlbum("place:-339:1512", "约 南纬33.9° 东经151.2°", 5)))
        assertEquals(55.8 to -37.6, devicePlaceCoordinates(DeviceSearchAlbum("place:558:-376", "约 北纬55.8° 西经37.6°", 95)))
        // An id alone is enough when the title is missing or in another format.
        assertEquals(39.0 to 100.0, devicePlaceCoordinates(DeviceSearchAlbum("place:390:1000", "未知地点", 167)))
        // A board that already sends a real name, or a malformed id, must stay untouched.
        assertNull(devicePlaceCoordinates(place))
        assertNull(devicePlaceCoordinates(DeviceSearchAlbum("place:abc", "约 北纬", 1)))
        assertNull(devicePlaceCoordinates(DeviceSearchAlbum("place:999:999", "地点", 1)))
    }

    @Test fun searchesTitlesAndAliasesAcrossGroupsInLocalDisplayOrderWithoutInventingResults() {
        val sections = deviceSearchGroups(board)
        assertEquals(listOf("人物", "智能分类", "地点", "时间"), sections.map { it.title })
        assertEquals(listOf(4, 3, 2, 2), sections.map { it.kind.columns })
        assertEquals(sections, matchingDeviceAlbums(sections, "  "))
        assertEquals(listOf(person, group), matchingDeviceAlbums(sections, " 家人 ").flatMap { it.albums })
        assertEquals(listOf(scenery), matchingDeviceAlbums(sections, " 风 ").flatMap { it.albums })
        assertEquals(listOf(place), matchingDeviceAlbums(sections, "sHENzhen").flatMap { it.albums })
        assertEquals(listOf(time), matchingDeviceAlbums(sections, "December").flatMap { it.albums })
        assertEquals(emptyList<DeviceSearchGroup>(), matchingDeviceAlbums(sections, "香格里拉"))
    }

    @Test fun showsRealEmptyRegionsAndUsesMetadataPendingOnlyForPlacesAndTimes() {
        val pendingBoard = DeviceSearchSnapshot(DeviceSearchOverview(emptyList(), metadataPending = true))
        val pending = deviceSearchGroups(pendingBoard)
        assertEquals(listOf("人物", "智能分类", "地点", "时间"), pending.map { it.title })
        assertTrue(pending.all { it.albums.isEmpty() })
        assertEquals(listOf("地点", "时间"), pending.filter { "正在整理" in it.emptyHint }.map { it.title })
        val finished = deviceSearchGroups(pendingBoard.copy(overview = pendingBoard.overview.copy(metadataPending = false)))
        assertTrue(finished.all { "暂无" in it.emptyHint })
    }

    @Test fun legacyFirmwareShowsOnlyActualSceneAlbumsAndAnExplicitUpgradeHint() {
        val legacy = deviceSearchGroups(DeviceSearchSnapshot(DeviceSearchOverview(listOf(
            DeviceSearchSection("scenes", "智能分类", "类", listOf(scenery)),
        )), legacyScenesOnly = true))
        assertEquals(listOf(scenery), legacy.flatMap { it.albums })
        assertTrue(legacy.filter { it.kind != DeviceSearchKind.Scenes }.all { "当前固件仅支持智能分类" in it.emptyHint })
        assertTrue(matchingDeviceAlbums(legacy, "深圳").isEmpty())
    }
}
