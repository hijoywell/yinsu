package com.yinsu.app.ui.search

import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

internal data class PhotoTimeAlbum(
    val title: String,
    val paths: List<String>,
    val aliases: Set<String> = emptySet(),
    val cover: String? = null,
    val id: String = title,
)
internal data class DatedPhoto(val path: String, val time: Long?)

internal fun photoTimeAlbums(photos: List<DatedPhoto>, today: LocalDate, zone: ZoneId): List<PhotoTimeAlbum> {
    val dated = photos.mapNotNull { photo ->
        photo.time?.takeIf { it > 0 }?.let { photo.path to Instant.ofEpochSecond(it).atZone(zone).toLocalDate() }
    }
    val result = mutableListOf<PhotoTimeAlbum>()
    fun add(title: String, aliases: Set<String> = emptySet(), matches: (LocalDate) -> Boolean) {
        val paths = dated.filter { matches(it.second) }.map { it.first }
        if (paths.isNotEmpty()) result += PhotoTimeAlbum(title, paths, aliases)
    }
    add("去年", setOf("${today.year - 1}年")) { it.year == today.year - 1 }
    val springFestival = mapOf(2024 to "2024-02-10", 2025 to "2025-01-29", 2026 to "2026-02-17", 2027 to "2027-02-06")
    for (year in dated.map { it.second.year }.distinct().sortedDescending()) {
        if (year != today.year && year != today.year - 1) add("${year}年") { it.year == year }
        val festivals = listOfNotNull(
            springFestival[year]?.let { "春节" to LocalDate.parse(it) },
            "元旦" to LocalDate.of(year, 1, 1),
            "劳动节" to LocalDate.of(year, 5, 1),
            "国庆节" to LocalDate.of(year, 10, 1),
        )
        for ((label, date) in festivals) {
            val end = date.plusDays(if (label == "国庆节" || label == "春节") 6 else 0)
            add("${year}年$label", setOf(label)) { it in date..end }
        }
    }
    dated.groupBy { YearMonth.from(it.second) }.toSortedMap(reverseOrder()).forEach { (month, rows) ->
        result += PhotoTimeAlbum("${month.year}年${month.monthValue}月", rows.map { it.first }, setOf(month.toString()))
    }
    return result
}
