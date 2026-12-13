package com.yinsu.app.data.local

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * Nearest-place lookup over a bundled table, so a GPS position can be named without the network.
 *
 * The phone's system geocoder is a Google Play service call: on the device hotspot there is no
 * internet, and every lookup fails. This table is the offline path (see
 * `scripts/build_place_cities.py` for how it is generated from GeoNames).
 *
 * The table is dense and pre-labelled: every town already carries the name of the city it belongs
 * to (深圳市 for Shekou, 莫斯科市 for Moscow's districts), so "which city is this point in" is a
 * plain nearest-entry query - the old city-vs-town scoring could be outvoted by a border town
 * whose name merely ends with 市 (厦村市 is a market village in Hong Kong).
 */
internal class OfflinePlaceTable(entries: List<Entry>) {

    data class Entry(val lat: Double, val lon: Double, val name: String)

    private val latitudes = DoubleArray(entries.size)
    private val longitudes = DoubleArray(entries.size)
    private val names = arrayOfNulls<String>(entries.size)
    // One bucket per whole degree; a query only scans the cells its radius can reach.
    private val buckets = HashMap<Int, IntArray>()

    init {
        entries.forEachIndexed { index, entry ->
            latitudes[index] = entry.lat
            longitudes[index] = entry.lon
            names[index] = entry.name
        }
        val grouped = HashMap<Int, MutableList<Int>>()
        entries.forEachIndexed { index, entry ->
            val key = cellKey(floor(entry.lat).toInt(), floor(entry.lon).toInt())
            grouped.getOrPut(key) { ArrayList() }.add(index)
        }
        grouped.forEach { (key, value) -> buckets[key] = value.toIntArray() }
    }

    val size: Int get() = latitudes.size

    /**
     * The label of the closest entry within [maxDegrees], or null when nothing is that close.
     * Longitude is scaled by cos(latitude) so the radius stays a real-world distance.
     */
    fun nearest(lat: Double, lon: Double, maxDegrees: Double = DEFAULT_RADIUS): String? {
        if (latitudes.isEmpty() || maxDegrees <= 0.0) return null
        val cosLat = cos(Math.toRadians(lat)).coerceAtLeast(0.01)
        // Longitude degrees are shorter near the poles, so widen that search span accordingly.
        val lonSpan = (maxDegrees / cosLat).coerceAtMost(180.0)
        val latCell = floor(lat).toInt()
        val lonCell = floor(lon).toInt()
        val latReach = (maxDegrees + 1.0).toInt()
        val lonReach = (lonSpan + 1.0).toInt()

        var best: String? = null
        var bestDistance = maxDegrees
        for (dLat in -latReach..latReach) {
            for (dLon in -lonReach..lonReach) {
                val indices = buckets[cellKey(latCell + dLat, lonCell + dLon)] ?: continue
                for (index in indices) {
                    val dy = latitudes[index] - lat
                    if (abs(dy) > bestDistance) continue
                    val dx = (longitudes[index] - lon) * cosLat
                    val distance = sqrt(dx * dx + dy * dy)
                    if (distance <= bestDistance) {
                        bestDistance = distance
                        best = names[index]
                    }
                }
            }
        }
        return best
    }

    private fun cellKey(latCell: Int, lonCell: Int): Int =
        ((latCell + LAT_OFFSET) shl 16) or (lonCell + LON_OFFSET)

    companion object {
        /** ~165 km: the nearest city still names a photo taken in the countryside around it. */
        const val DEFAULT_RADIUS = 1.5
        private const val LAT_OFFSET = 90
        private const val LON_OFFSET = 180
    }
}

@Singleton
internal class OfflinePlaceNames @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val table: OfflinePlaceTable by lazy { load() }

    fun nearest(lat: Double, lon: Double, maxDegrees: Double = OfflinePlaceTable.DEFAULT_RADIUS): String? =
        table.nearest(lat, lon, maxDegrees)

    /** Parse the asset ahead of the first search, so no refresh ever waits on ~1.5 MB of text. */
    fun warm() {
        table
    }

    private fun load(): OfflinePlaceTable = runCatching {
        val entries = ArrayList<OfflinePlaceTable.Entry>(50_000)
        context.assets.open(ASSET).bufferedReader().useLines { lines ->
            lines.forEach { line ->
                if (line.isEmpty() || line[0] == '#') return@forEach
                val first = line.indexOf('\t')
                if (first <= 0) return@forEach
                val second = line.indexOf('\t', first + 1)
                if (second <= first) return@forEach
                val third = line.indexOf('\t', second + 1)
                if (third <= second) return@forEach
                val lat = line.substring(0, first).toDoubleOrNull() ?: return@forEach
                val lon = line.substring(first + 1, second).toDoubleOrNull() ?: return@forEach
                val name = line.substring(third + 1)
                if (name.isNotEmpty()) entries.add(OfflinePlaceTable.Entry(lat, lon, name))
            }
        }
        OfflinePlaceTable(entries)
    }.getOrElse { OfflinePlaceTable(emptyList()) }

    private companion object {
        const val ASSET = "place_cities.txt"
    }
}
