package com.yinsu.app.ui.search

import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.os.Build
import com.yinsu.app.data.local.chineseAdministrativeCity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.coroutines.resume

private val cityCache = HashMap<Pair<Double, Double>, String>()

/** Keep the exact city text returned by reverse geocoding; never infer a city from a rectangle. */
internal fun normalizeCityName(raw: String?, lat: Double? = null, lon: Double? = null): String? =
    raw?.trim()?.takeIf { it.isNotEmpty() }

/** Reverse-geocode the GPS from the photo. A failed lookup stays unknown instead of guessing. */
internal suspend fun cityFor(context: Context, lat: Double, lon: Double): String? {
    val key = lat to lon
    synchronized(cityCache) { cityCache[key]?.let { return it } }
    val resolved = geocodeCity(context, lat, lon)?.let(::normalizeCityName) ?: return null
    synchronized(cityCache) {
        if (cityCache.size > 400) cityCache.clear()
        cityCache[key] = resolved
    }
    return resolved
}

private suspend fun geocodeCity(context: Context, lat: Double, lon: Double): String? {
    if (!Geocoder.isPresent()) return null
    val place = try {
        val geocoder = Geocoder(context, Locale.CHINA)
        if (Build.VERSION.SDK_INT >= 33) {
            withTimeoutOrNull(4_000) {
                suspendCancellableCoroutine<Address?> { continuation ->
                    geocoder.getFromLocation(lat, lon, 1, object : Geocoder.GeocodeListener {
                        override fun onGeocode(addresses: MutableList<Address>) {
                            continuation.resume(addresses.firstOrNull())
                        }
                        override fun onError(errorMessage: String?) { continuation.resume(null) }
                    })
                }
            }
        } else {
            @Suppress("DEPRECATION")
            geocoder.getFromLocation(lat, lon, 1)?.firstOrNull()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    } ?: return null

    return geocodedAdministrativeCity(
        place.adminArea,
        place.locality,
        place.subAdminArea,
        place.subLocality,
    ) ?: place.featureName?.trim()?.takeIf { it.isNotEmpty() }
}

/** Same city extraction used by photo details and search location albums. */
internal fun geocodedAdministrativeCity(vararg fields: String?): String? {
    val chineseCity = chineseAdministrativeCity(*fields)
    if (chineseCity != null) return chineseCity
    if (fields.any { it?.endsWith("省") == true || it?.endsWith("自治区") == true || it?.endsWith("特别行政区") == true }) return null
    // Callers pass adminArea, locality, subAdminArea, subLocality — match PhotoInfoReader's
    // non-Chinese fallback: locality first, then sub-admin, then admin.
    return sequenceOf(fields.getOrNull(1), fields.getOrNull(2), fields.getOrNull(0), fields.getOrNull(3))
        .mapNotNull { it?.trim()?.takeIf(String::isNotEmpty) }
        .firstOrNull()
}
