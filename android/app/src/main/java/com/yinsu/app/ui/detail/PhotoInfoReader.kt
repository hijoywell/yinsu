package com.yinsu.app.ui.detail

import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import com.yinsu.app.data.local.OfflinePlaceNames
import com.yinsu.app.data.local.chineseAdministrativeCity
import com.yinsu.app.domain.model.MediaItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

internal data class PhotoParam(
    val prefix: String? = null,
    val value: String,
    val suffix: String? = null,
)

internal data class PhotoInfo(
    val takenAt: String? = null,
    val format: String? = null,
    val folder: String? = null,
    val album: String? = null,
    val camera: String? = null,
    val lens: String? = null,
    val parameters: List<PhotoParam> = emptyList(),
    val coordinates: String? = null,
    val shortLocation: String? = null,
    val address: String? = null,
    val flashFired: Boolean? = null,
    val width: Int? = null,
    val height: Int? = null,
    val durationSeconds: Double? = null,
    val frameRate: Double? = null,
)

private data class GeoText(val shortLabel: String?, val fullAddress: String?)

private val infoCache = ConcurrentHashMap<String, PhotoInfo>()
private val geoCache = ConcurrentHashMap<String, GeoText>()
private val groupGeoCache = ConcurrentHashMap<String, String>()
private val geoProbeDispatcher = Dispatchers.IO.limitedParallelism(2)

internal fun hasMediaLocation(context: Context): Boolean = Build.VERSION.SDK_INT < 29 ||
    context.checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION) == PackageManager.PERMISSION_GRANTED

internal fun cachedGroupLocation(groupKey: String): String? = groupGeoCache[groupKey]

internal suspend fun readGroupLocation(
    context: Context,
    groupKey: String,
    items: List<MediaItem>,
    locationGranted: Boolean,
): String? {
    groupGeoCache[groupKey]?.let { return it }
    if (!locationGranted) return null

    return withContext(geoProbeDispatcher) {
        groupGeoCache[groupKey]?.let { return@withContext it }
        // Date groups can be large: even scanning existing entries stays off the UI thread.
        for (item in items) {
            if (!item.path.startsWith("content://") || item.isVideo) continue
            val cached = infoCache["${item.path}_true"]?.shortLocation
            if (!cached.isNullOrBlank()) {
                groupGeoCache[groupKey] = cached
                return@withContext cached
            }
        }
        var checked = 0
        for (item in items) {
            if (!item.path.startsWith("content://") || item.isVideo) continue
            checked++
            val loc = readQuickLocation(context, item, true)
            if (!loc.isNullOrBlank() && !loc.contains("°")) {
                groupGeoCache[groupKey] = loc
                return@withContext loc
            }
            if (checked >= 3) break
        }
        null
    }
}

internal suspend fun readQuickLocation(
    context: Context,
    item: MediaItem,
    locationGranted: Boolean,
    offline: OfflinePlaceNames? = null,
): String? {
    val key = "${item.path}_$locationGranted"
    infoCache[key]?.let { cached ->
        return cached.shortLocation ?: cached.coordinates
    }
    if (!locationGranted || !item.path.startsWith("content://") || item.isVideo) return null
    val info = readPhotoInfo(context, item, locationGranted, addressTimeoutMs = 1_500L, offline = offline)
    return info.shortLocation ?: info.coordinates
}

internal suspend fun readPhotoInfo(
    context: Context,
    item: MediaItem,
    locationGranted: Boolean,
    addressTimeoutMs: Long = 6_000L,
    offline: OfflinePlaceNames? = null,
): PhotoInfo = withContext(Dispatchers.IO) {
    val cacheKey = "${item.path}_$locationGranted"
    infoCache[cacheKey]?.let { return@withContext it }

    val uri = Uri.parse(item.path)
    if (uri.scheme != ContentResolver.SCHEME_CONTENT) {
        val ext = item.name.substringAfterLast('.', "").uppercase(Locale.ROOT).ifBlank { null }
        val parent = item.path.substringBeforeLast('/', "").ifBlank { "/" }
        return@withContext PhotoInfo(
            takenAt = item.modTime?.let { formatMediaDate(it * 1000) },
            format = ext,
            folder = "设备存储$parent",
            width = item.width,
            height = item.height,
            durationSeconds = item.durationSec,
        )
    }

    val resolver = context.contentResolver
    val collection = if (item.isVideo) "video" else "image"
    val bucket = if (item.isVideo) MediaStore.Video.Media.BUCKET_DISPLAY_NAME else MediaStore.Images.Media.BUCKET_DISPLAY_NAME
    val dateTaken = if (item.isVideo) MediaStore.Video.Media.DATE_TAKEN else MediaStore.Images.Media.DATE_TAKEN
    val columns = mutableListOf(dateTaken, bucket, MediaStore.MediaColumns.WIDTH, MediaStore.MediaColumns.HEIGHT)
    if (Build.VERSION.SDK_INT >= 29) columns += MediaStore.MediaColumns.RELATIVE_PATH

    var taken: String? = null
    var folder: String? = null
    var album: String? = null
    var w: Int? = item.width
    var h: Int? = item.height
    runCatching {
        resolver.query(uri, columns.toTypedArray(), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val date = cursor.getColumnIndex(dateTaken)
                if (date >= 0) taken = cursor.getLong(date).takeIf { it > 0L }?.let(::formatMediaDate)
                album = cursor.getColumnIndex(bucket).takeIf { it >= 0 }?.let(cursor::getString)?.takeIf { it.isNotBlank() }
                if (w == null) {
                    w = cursor.getColumnIndex(MediaStore.MediaColumns.WIDTH).takeIf { it >= 0 }?.let(cursor::getInt)?.takeIf { it > 0 }
                }
                if (h == null) {
                    h = cursor.getColumnIndex(MediaStore.MediaColumns.HEIGHT).takeIf { it >= 0 }?.let(cursor::getInt)?.takeIf { it > 0 }
                }
                if (Build.VERSION.SDK_INT >= 29) {
                    folder = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                        .takeIf { it >= 0 }?.let(cursor::getString)?.takeIf { it.isNotBlank() }
                        ?.let { "手机存储/${it.trimStart('/')}" }
                }
            }
        }
    }
    if (taken == null) {
        taken = item.modTime?.let { formatMediaDate(it * 1000) }
    }

    val mime = runCatching { resolver.getType(uri) }.getOrNull()
    val rawFmt = mime?.takeIf { it.startsWith("$collection/") }?.substringAfter('/')?.uppercase(Locale.ROOT)
    val format = when (rawFmt) {
        "X-MATROSKA", "MATROSKA" -> "MKV"
        "QUICKTIME" -> "MOV"
        else -> rawFmt
    }
    val original = if (locationGranted && Build.VERSION.SDK_INT >= 29) {
        runCatching { MediaStore.setRequireOriginal(uri) }.getOrDefault(uri)
    } else uri

    val base = PhotoInfo(
        takenAt = taken,
        format = format,
        folder = folder,
        album = album,
        width = w,
        height = h,
    )

    val finalInfo = if (item.isVideo) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toDoubleOrNull()?.div(1000)
            val fps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toDoubleOrNull()?.takeIf { it > 0 }
            base.copy(durationSeconds = duration ?: item.durationSec, frameRate = fps)
        } catch (_: Exception) {
            base.copy(durationSeconds = item.durationSec)
        } finally {
            runCatching { retriever.release() }
        }
    } else {
        fun exif(source: Uri) = runCatching { resolver.openInputStream(source)?.use { ExifInterface(it) } }.getOrNull()
        val meta = exif(original) ?: if (original != uri) exif(uri) else null
        if (meta == null) {
            base
        } else {
            fun tag(name: String) = meta.getAttribute(name)?.trim()?.takeIf { it.isNotEmpty() }
            fun positive(name: String) = meta.getAttributeDouble(name, .0).takeIf { it.isFinite() && it > 0 }

            val model = tag(ExifInterface.TAG_MODEL)
            val make = tag(ExifInterface.TAG_MAKE)
            val camera = model ?: make
            val exposure = positive(ExifInterface.TAG_EXPOSURE_TIME)
            val evRaw = meta.getAttributeDouble(ExifInterface.TAG_EXPOSURE_BIAS_VALUE, Double.NaN)
                .takeIf { it.isFinite() }
            val flashVal = meta.getAttributeInt(ExifInterface.TAG_FLASH, -1)
            val flashFired = if (flashVal >= 0) (flashVal and 0x1) != 0 else null

            val params = buildList {
                tag("ISOSpeedRatings")?.trim('0')?.takeIf { it.isNotBlank() }?.let {
                    add(PhotoParam(prefix = "ISO ", value = it))
                }
                evRaw?.let { ev ->
                    val rounded = if (kotlin.math.abs(ev) < 0.05) 0.0 else ev
                    add(PhotoParam(prefix = "ev ", value = String.format(Locale.ROOT, "%.1f", rounded)))
                }
                exposure?.let { sec ->
                    val v = if (sec < .5) "1/${kotlin.math.round(1 / sec).toInt()}" else compact(sec)
                    add(PhotoParam(value = v, suffix = " s"))
                }
                positive(ExifInterface.TAG_F_NUMBER)?.let {
                    add(PhotoParam(prefix = "f ", value = compact(it)))
                }
                val focal = positive(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM)
                    ?: positive(ExifInterface.TAG_FOCAL_LENGTH)
                focal?.let {
                    add(PhotoParam(value = compact(it), suffix = " mm"))
                }
            }

            val exifW = meta.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0).takeIf { it > 0 }
            val exifH = meta.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0).takeIf { it > 0 }

            val coords = FloatArray(2)
            var coordinates: String? = null
            var geoText: GeoText? = null
            if (locationGranted && meta.getLatLong(coords)) {
                val lat = coords[0].toDouble()
                val lon = coords[1].toDouble()
                coordinates = String.format(Locale.ROOT, "%.4f°, %.4f°", lat, lon)
                geoText = resolveAddress(context, lat, lon, addressTimeoutMs, offline)
            }

            base.copy(
                takenAt = tag(ExifInterface.TAG_DATETIME_ORIGINAL)?.let(::formatExifDate) ?: taken,
                camera = camera,
                lens = tag("LensModel"),
                parameters = params,
                coordinates = coordinates,
                shortLocation = geoText?.shortLabel,
                address = geoText?.fullAddress,
                flashFired = flashFired,
                width = w ?: exifW,
                height = h ?: exifH,
            )
        }
    }

    // Coordinates without a place can be a transient service failure. Let detail retry.
    if (finalInfo.coordinates == null || finalInfo.shortLocation != null || finalInfo.address != null) {
        if (infoCache.size > 200) infoCache.clear()
        infoCache[cacheKey] = finalInfo
    }
    finalInfo
}

private suspend fun resolveAddress(
    context: Context,
    lat: Double,
    lon: Double,
    timeoutMs: Long,
    offline: OfflinePlaceNames? = null,
): GeoText? {
    val cacheKey = String.format(Locale.ROOT, "%.3f,%.3f", lat, lon)
    geoCache[cacheKey]?.let { return it }
    // Offline first: the device hotspot has no internet, so the Play Services geocoder cannot
    // answer there. The bundled table still names the city.
    val bundled = offline?.nearest(lat, lon)?.takeIf { it.isNotBlank() }
    if (!Geocoder.isPresent()) {
        return bundled?.let { GeoText(shortLabel = it, fullAddress = null) }
    }

    val addr = withTimeoutOrNull(timeoutMs) {
        runCatching {
            val geocoder = Geocoder(context, Locale.CHINA)
            if (Build.VERSION.SDK_INT >= 33) {
                suspendCancellableCoroutine { cont ->
                    geocoder.getFromLocation(lat, lon, 1) { list ->
                        if (cont.isActive) cont.resume(list.firstOrNull())
                    }
                }
            } else {
                @Suppress("DEPRECATION")
                geocoder.getFromLocation(lat, lon, 1)?.firstOrNull()
            }
        }.getOrNull()
    } ?: return bundled?.let { GeoText(shortLabel = it, fullAddress = null) }

    val administrative = listOfNotNull(addr.adminArea, addr.locality, addr.subAdminArea, addr.subLocality)
    val chineseCity = chineseAdministrativeCity(addr.adminArea, addr.locality, addr.subAdminArea, addr.subLocality)
    val chineseDistrict = administrative.firstOrNull { it.endsWith("区") || it.endsWith("县") }
    val city = chineseCity ?: addr.locality ?: addr.subAdminArea ?: addr.adminArea
    val district = chineseDistrict ?: addr.subLocality
    val street = addr.thoroughfare
    val number = addr.subThoroughfare

    val shortParts = listOfNotNull(city, district).distinct().filter { it.isNotBlank() }
    val shortLabel = shortParts.joinToString(if (chineseCity != null && chineseDistrict != null) "" else " ").ifBlank {
        addr.featureName?.takeIf { it.isNotBlank() }
    }

    val fullParts = listOfNotNull(city, district, street, number).distinct().filter { it.isNotBlank() }
    val fullAddress = if (fullParts.isNotEmpty()) {
        fullParts.joinToString(", ")
    } else {
        addr.getAddressLine(0)?.takeIf { it.isNotBlank() }
    }

    if (shortLabel == null && fullAddress == null) return null
    val result = GeoText(shortLabel = shortLabel, fullAddress = fullAddress)
    if (geoCache.size > 200) geoCache.clear()
    geoCache[cacheKey] = result
    return result
}

internal fun formatMediaDate(millis: Long): String =
    java.text.SimpleDateFormat("yyyy 年 M 月 d 日 HH:mm", Locale.CHINA).format(java.util.Date(millis))

private fun formatExifDate(value: String): String? = runCatching {
    LocalDateTime.parse(value, DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss", Locale.ROOT))
        .format(DateTimeFormatter.ofPattern("yyyy 年 M 月 d 日 HH:mm", Locale.CHINA))
}.getOrNull()

internal fun compact(value: Double): String = String.format(Locale.ROOT, "%.2f", value).trimEnd('0').trimEnd('.')
