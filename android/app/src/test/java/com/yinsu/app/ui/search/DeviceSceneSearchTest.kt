package com.yinsu.app.ui.search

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
