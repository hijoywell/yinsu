package com.yinsu.app.ui.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class PhotoTimeAlbumsTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val today = LocalDate.of(2026, 11, 26)
    private fun photo(path: String, instant: String) = DatedPhoto(path, Instant.parse(instant).epochSecond)

    @Test fun groupsUseLocalDatesAndNeverShowEmptyAlbums() {
        val photos = listOf(
            photo("today", "2026-11-26T06:00:00Z"),
            photo("yesterday", "2026-11-24T17:00:00Z"),
            photo("old", "2025-07-11T00:00:00Z"),
            DatedPhoto("unknown", null),
        )
        val albums = photoTimeAlbums(photos, today, zone)
        val byTitle = albums.associateBy { it.title }
        assertFalse("昨天" in byTitle)
        assertEquals(listOf("today", "yesterday"), byTitle.getValue("2026年11月").paths)
        assertEquals(listOf("old"), byTitle.getValue("2025年7月").paths)
        // "去年" holds 2025-01-01..2025-12-31 in this fixture, so it only holds the 2025 photo.
        val lastYear = byTitle.getValue("去年").paths
        assertEquals(listOf("old"), lastYear)
        assertFalse("today" in lastYear)
        assertFalse("今天" in byTitle)
        assertFalse("今年" in byTitle)
        assertTrue(albums.none { it.paths.isEmpty() || "unknown" in it.paths })
    }

    @Test fun holidayRangeIncludesOnlyActualMatches() {
        val albums = photoTimeAlbums(listOf(photo("inside", "2025-10-07T15:59:00Z"), photo("outside", "2025-10-07T16:00:00Z")), today, zone)
        val holiday = albums.single { it.title == "2025年国庆节" }
        assertEquals(listOf("inside"), holiday.paths)
        assertTrue("国庆节" in holiday.aliases)
    }
}
