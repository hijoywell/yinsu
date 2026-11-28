package com.yinsu.app.ui.search

internal data class PhotoAlbumSection(
    val title: String,
    val entries: List<PhotoTimeAlbum>,
) { val isEmpty: Boolean get() = entries.isEmpty() }

/** One section per category; its members (cities / tags) sit side by side in a single row. */
internal fun locationSections(places: Map<String, List<String>>): List<PhotoAlbumSection> =
    if (places.isEmpty()) emptyList() else listOf(
        PhotoAlbumSection(
            "地点",
            places.entries.sortedByDescending { it.value.size }.map { (city, rows) ->
                PhotoTimeAlbum(city, rows, setOf(city))
            },
        ),
    )

internal fun tagSections(grouped: Map<PhotoTag, List<String>>): List<PhotoAlbumSection> {
    if (grouped.isEmpty()) return emptyList()
    // A photo can carry several tags (a group shot by a lake is both 合影 and 风景). Lead each
    // category with photos that belong to it alone, so no two categories share a cover.
    val membership = HashMap<String, Int>()
    grouped.values.forEach { rows -> rows.forEach { membership[it] = (membership[it] ?: 0) + 1 } }
    return listOf(
        PhotoAlbumSection(
            "智能分类",
            grouped.entries.sortedByDescending { it.value.size }.map { (tag, rows) ->
                PhotoTimeAlbum(tag.label, rows.distinct().sortedBy { membership[it] ?: 0 }, tag.aliases)
            },
        ),
    )
}

/** A block of the search home: one horizontally scrollable row with its own "全部" page. */
internal data class SearchHomeSection(val title: String, val unit: String, val entries: List<PhotoTimeAlbum>)

private val HOME_ORDER = listOf("人物" to "位", "智能分类" to "类", "地点" to "处", "时间" to "组")

/** Home blocks in display order; empty categories are left out. */
internal fun homeSections(
    albums: List<PhotoTimeAlbum>,
    sections: List<PhotoAlbumSection>,
): List<SearchHomeSection> {
    val byTitle = sections.associateBy { it.title }
    return HOME_ORDER.mapNotNull { (title, unit) ->
        val entries = if (title == "时间") albums else byTitle[title]?.entries
        if (entries.isNullOrEmpty()) null else SearchHomeSection(title, unit, entries)
    }
}

internal const val UNCLUSTERED_FACES = "unclustered_faces"

/** One album per clustered person, avatar cover = that person's most representative high-quality face crop. */
internal fun personSections(
    people: Map<Int, List<String>>,
    covers: Map<Int, String?>,
    minPhotos: Int? = null,
    showUnclustered: Boolean = false,
): List<PhotoAlbumSection> {
    if (people.isEmpty()) return emptyList()
    val deduped = people.entries
        .map { (id, rows) -> Triple(id, rows.distinct(), covers[id]) }
        .sortedByDescending { it.second.size }
    val largest = deduped.first().second.size
    val threshold = minPhotos ?: when {
        largest >= 50 -> 5
        largest >= 15 -> 3
        else -> 2
    }
    val recurring = deduped.filter { it.second.size >= threshold }
    val visible = if (showUnclustered) recurring else recurring.ifEmpty {
        deduped.filter { it.second.size >= 2 }.ifEmpty { deduped.take(10) }
    }
    val entries = visible.map { (id, unique, cover) ->
        PhotoTimeAlbum("${unique.size}张", unique, emptySet(), cover, id = "person_$id")
    }.toMutableList()
    if (showUnclustered) {
        val uncertain = deduped.filter { it.second.size < threshold }
        val paths = uncertain.flatMap { it.second }.distinct()
        if (paths.isNotEmpty()) entries += PhotoTimeAlbum(
            "未归类人脸", paths, setOf("未归类人脸"), uncertain.firstNotNullOfOrNull { it.third },
            id = UNCLUSTERED_FACES,
        )
    }
    return listOf(PhotoAlbumSection("人物", entries))
}
