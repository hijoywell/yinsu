package com.yinsu.app.ui.search

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yinsu.app.data.local.LocalPhotoSearchIndex
import com.yinsu.app.domain.model.MediaItem
import com.yinsu.app.domain.repository.MediaRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject

internal data class PhotoSearchState(
    val albums: List<PhotoTimeAlbum> = emptyList(),
    val sections: List<PhotoAlbumSection> = emptyList(),
    val sectionProgress: Boolean = false,
    val faceScanned: Int = 0,
    val faceScanFailures: Int = 0,
    val photos: Map<String, MediaItem> = emptyMap(),
    val results: List<MediaItem> = emptyList(),
    val loading: Boolean = true,
    val error: Boolean = false,
)

private data class ClusterResult(
    val photos: Map<Int, List<String>>,
    val covers: Map<Int, String>,
    val reassignments: List<Triple<String, Int, Int>>,
    val coverChoices: Map<Int, CoverChoice?>,
)

/** [prior] is the size of the face's previous group: it decides whose cover survives a merge. */
internal data class CoverCandidate(val uri: String, val idx: Int, val crop: String?, val score: Float, val prior: Int = 0)

internal data class CoverChoice(
    val crop: String,
    /** Faces to pin / release so the stored pins match this choice. */
    val pin: List<Pair<String, Int>>,
    val unpin: List<Pair<String, Int>>,
)

/**
 * A person's cover is chosen once and then pinned: a newer or sharper face never replaces it.
 * It is only chosen again when the pinned face is gone (its photo was deleted), and when two
 * pinned people merge into one group, the cover of the larger former group is kept.
 */
internal fun resolveCovers(members: List<CoverCandidate>, pins: Set<Pair<String, Int>>): CoverChoice? {
    val usable = members.filter { it.crop != null }.sortedByDescending { it.score }
    val pinned = usable.filter { (it.uri to it.idx) in pins }
        .sortedWith(compareByDescending<CoverCandidate> { it.prior }.thenBy { it.uri }.thenBy { it.idx })
    val chosen = pinned.firstOrNull() ?: usable.firstOrNull() ?: return null
    val key = chosen.uri to chosen.idx
    val mergedPins = usable.filter { (it.uri to it.idx) in pins }.map { it.uri to it.idx }.filter { it != key }
    return CoverChoice(
        crop = chosen.crop!!,
        pin = if (key in pins) emptyList() else listOf(key),
        unpin = mergedPins,
    )
}

@HiltViewModel
internal class PhotoSearchViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val media: MediaRepository,
    private val index: LocalPhotoSearchIndex,
    private val tagger: PhotoContentTagger,
) : ViewModel() {
    private val _state = MutableStateFlow(PhotoSearchState())
    val state = _state.asStateFlow()
    private var refreshJob: Job? = null
    private var searchJob: Job? = null
    private var classifyJob: Job? = null
    private var lastFullAccess: Boolean? = null
    private var query = ""
    private var albumId: String? = null
    /** (uri, idx) of the face pinned as each person's cover; see [resolveCovers]. */
    private var pinned: MutableSet<Pair<String, Int>> = mutableSetOf()

    fun refresh(granted: Boolean, debounce: Boolean = false, fullAccess: Boolean = true, retryScan: Boolean = false) {
        refreshJob?.cancel()
        if (!granted) {
            searchJob?.cancel()
            classifyJob?.cancel()
            lastFullAccess = null
            _state.value = PhotoSearchState(loading = false)
        }
        if (granted && !fullAccess && lastFullAccess != false) _state.value = PhotoSearchState()
        refreshJob = viewModelScope.launch {
            if (debounce) delay(250)
            if (!granted) return@launch
            try {
                val list = media.listLocalPhotosForSearch()
                val current = _state.value
                val sameScope = lastFullAccess == fullAccess && list.size == current.photos.size &&
                    list.all { current.photos[it.path] == it }
                if (!retryScan && !current.loading && !current.error && sameScope &&
                    (classifyJob?.isActive == true || (!current.sectionProgress && current.faceScanFailures == 0))
                ) return@launch
                classifyJob?.cancelAndJoin()
                index.reconcile(list, pruneMissing = fullAccess)
                lastFullAccess = fullAccess
                val (photos, albums) = withContext(Dispatchers.Default) {
                    val zone = ZoneId.systemDefault()
                    list.associateBy { it.path } to photoTimeAlbums(list.map { DatedPhoto(it.path, it.modTime) }, LocalDate.now(zone), zone)
                }
                searchJob?.cancel()
                // Keep the categories on screen: they are rebuilt below from the index, and dropping
                // them here makes every refresh (e.g. returning to the foreground) flash.
                val previous = _state.value
                _state.value = PhotoSearchState(
                    photos = photos,
                    albums = albums,
                    loading = false,
                    sections = if (photos.isEmpty()) emptyList() else previous.sections,
                    sectionProgress = photos.isNotEmpty(),
                    faceScanned = if (sameScope) previous.faceScanned else 0,
                    results = previous.results.mapNotNull { photos[it.path] },
                )
                filter(query, albumId)
                startClassification(list, fullAccess)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("YinsuSearch", "refresh failed", e)
                if (granted) _state.value = _state.value.copy(loading = false, error = true)
            }
        }
    }

    private fun startClassification(list: List<MediaItem>, fullAccess: Boolean) {
        if (classifyJob?.isActive == true) return
        classifyJob = viewModelScope.launch {
            val stored = index.scanState()
            pinned = index.pinnedCovers().toMutableSet()
            val tags = HashMap<PhotoTag, MutableSet<String>>()
            val places = HashMap<String, MutableSet<String>>()
            fun apply(path: String, city: String?, found: Set<PhotoTag>) {
                found.forEach { tags.getOrPut(it) { linkedSetOf() }.add(path) }
                city?.let { places.getOrPut(it) { linkedSetOf() }.add(path) }
            }
            var scanned = 0
            var failures = 0

            val authorizedPaths = list.mapTo(HashSet()) { it.path }
            val tracked = index.allFaces().asSequence().filter { it.uri in authorizedPaths }.mapTo(mutableListOf()) { face ->
                MutableFace(
                    uri = face.uri,
                    idx = face.idx,
                    embedding = face.embedding,
                    crop = face.crop,
                    area = face.area,
                    quality = face.quality,
                    isCore = face.isCore,
                    clothing = face.clothing,
                    timeSec = face.timeSec,
                    lat = face.lat,
                    lon = face.lon,
                    person = face.person,
                )
            }

            suspend fun buildAndPublish(finished: Boolean, persistClusters: Boolean) {
                val pins = pinned.toSet()
                val (personPhotos, personCovers, updates, coverChoices) = withContext(Dispatchers.Default) {
                    val clusterInput = tracked.map {
                        ClusterFace(
                            uri = it.uri,
                            idx = it.idx,
                            embedding = it.embedding,
                            quality = it.quality,
                            isCore = it.isCore,
                            timeSec = it.timeSec,
                            lat = it.lat,
                            lon = it.lon,
                            clothing = it.clothing,
                        )
                    }
                    val clustered = FaceClusters.clusterSFace(clusterInput)
                    // Taken before the reassignment loop below overwrites face.person.
                    val previousSize = tracked.groupingBy { it.person }.eachCount()
                    val photosMap = HashMap<Int, MutableList<String>>()
                    val sums = HashMap<Int, FloatArray>()
                    val changed = mutableListOf<Triple<String, Int, Int>>()
                    tracked.forEachIndexed { i, face ->
                        val person = clustered.assignments[i]
                        if (persistClusters && person != face.person) {
                            face.person = person
                            changed.add(Triple(face.uri, face.idx, person))
                        }
                        photosMap.getOrPut(person) { mutableListOf() }.add(face.uri)
                        val sum = sums.getOrPut(person) { FloatArray(face.embedding.size) }
                        for (d in face.embedding.indices) sum[d] += face.embedding[d]
                    }
                    val centroids = sums.mapValues { (_, s) ->
                        var n = 0f
                        for (x in s) n += x * x
                        n = kotlin.math.sqrt(n)
                        if (n > 0f) FloatArray(s.size) { s[it] / n } else s
                    }
                    val members = HashMap<Int, MutableList<CoverCandidate>>()
                    tracked.forEachIndexed { i, face ->
                        val person = clustered.assignments[i]
                        val centSim = centroids[person]?.let { FaceClusters.cosine(face.embedding, it) } ?: 0f
                        val coreBonus = if (face.isCore) 0.15f else 0f
                        members.getOrPut(person) { mutableListOf() }.add(
                            CoverCandidate(
                                face.uri, face.idx, face.crop,
                                face.quality * 0.55f + centSim * 0.45f + coreBonus,
                                prior = if (face.person >= 0) previousSize[face.person] ?: 0 else 0,
                            ),
                        )
                    }
                    val choices = members.mapValues { (_, faces) -> resolveCovers(faces, pins) }
                    ClusterResult(
                        photosMap.mapValues { it.value.toList() },
                        choices.mapNotNull { (person, choice) -> choice?.let { person to it.crop } }.toMap(),
                        changed,
                        choices,
                    )
                }
                if (persistClusters && fullAccess) {
                    if (updates.isNotEmpty()) index.updatePersonAssignments(updates)
                    // Only a final publish pins covers; interim ones during a scan just display them.
                    val toPin = coverChoices.values.flatMap { it?.pin.orEmpty() }
                    val toUnpin = coverChoices.values.flatMap { it?.unpin.orEmpty() }
                    if (toPin.isNotEmpty() || toUnpin.isNotEmpty()) {
                        index.updateCoverPins(toPin, toUnpin)
                        pinned.addAll(toPin)
                        pinned.removeAll(toUnpin.toSet())
                    }
                }
                _state.value = _state.value.copy(
                    sections = personSections(personPhotos, personCovers, minPhotos = 2, showUnclustered = true) +
                        tagSections(tags.mapValues { it.value.toList() }) +
                        locationSections(places.mapValues { it.value.toList() }),
                    sectionProgress = !finished,
                    faceScanned = scanned,
                    faceScanFailures = failures,
                )
                filter(query, albumId)
            }

            // Sections render instantly from persisted results; only pending photos need vision work.
            val pending = mutableListOf<MediaItem>()
            val geoRetry = mutableListOf<MediaItem>()
            val tagReview = mutableListOf<Pair<MediaItem, Set<PhotoTag>>>()
            for (photo in list) {
                val saved = stored[photo.path]
                val complete = saved?.scanned == true && saved.tag != null
                if (complete) scanned++ else pending += photo
                if (saved != null && saved.tag != null) {
                    val savedTags = saved.tag.split(',').mapNotNull { name ->
                        PhotoTag.entries.firstOrNull { it.name == name.trim() }
                    }.toSet()
                    val normalizedCity = normalizeCityName(saved.city, saved.lat, saved.lon)
                    val visibleTags = if (saved.needsTagReview) savedTags - REVIEWED_TAGS else savedTags
                    if (complete && saved.needsTagReview) tagReview += photo to visibleTags
                    apply(photo.path, normalizedCity, visibleTags)
                    if (normalizedCity != saved.city && normalizedCity != null) {
                        index.saveCity(photo.path, normalizedCity, saved.lat, saved.lon)
                    }
                    if (complete && normalizedCity == null && saved.geoFails < GEO_FAIL_LIMIT) {
                        geoRetry += photo
                    }
                }
            }
            val hasBackgroundWork = pending.isNotEmpty() || geoRetry.isNotEmpty() || tagReview.isNotEmpty()
            buildAndPublish(finished = !hasBackgroundWork, persistClusters = true)
            if (!hasBackgroundWork) return@launch

            fun publishContent(finished: Boolean) {
                _state.value = _state.value.copy(
                    sections = _state.value.sections.filter { it.title == "人物" } +
                        tagSections(tags.mapValues { it.value.toList() }) + locationSections(places.mapValues { it.value.toList() }),
                    sectionProgress = !finished,
                    faceScanned = scanned,
                    faceScanFailures = failures,
                )
                filter(query, albumId)
            }

            val freshlyReadGps = HashMap<String, Pair<Double, Double>>()
            suspend fun finishContentReviews() {
                // Network geocoding must not hold up the local gallery face scan.
                for ((i, photo) in geoRetry.withIndex()) {
                    ensureActive()
                    val previous = stored[photo.path]
                    val lat = previous?.lat
                    val lon = previous?.lon
                    val coords = freshlyReadGps[photo.path] ?:
                        if (lat != null && lon != null) lat to lon else readGpsCoords(Uri.parse(photo.path))
                    if (coords == null) {
                        index.markNoGeo(photo.path, GEO_FAIL_LIMIT)
                        continue
                    }
                    val city = withContext(Dispatchers.IO) { cityFor(appContext, coords.first, coords.second) }
                    if (city != null) {
                        index.saveCity(photo.path, city, coords.first, coords.second)
                        places.getOrPut(city) { linkedSetOf() }.add(photo.path)
                    } else {
                        index.addGeoFail(photo.path)
                    }
                    if ((i + 1) % 8 == 0) publishContent(finished = false)
                }
                if (geoRetry.isNotEmpty()) publishContent(finished = false)
                for ((i, review) in tagReview.withIndex()) {
                    val (photo, untouched) = review
                    ensureActive()
                    val result = try {
                        withTimeoutOrNull(25_000) {
                            tagger.analyze(Uri.parse(photo.path), photo.name, classifyPhoto(photo.name, photo.bucket), indexFaces = false)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Leave the review pending for next session; don't persist a failed detection.
                        null
                    } ?: continue
                    val reviewed = result.tags intersect REVIEWED_TAGS
                    index.finishTagReview(photo.path, (untouched + reviewed).joinToString(",") { it.name })
                    apply(photo.path, null, reviewed)
                    if ((i + 1) % 12 == 0) publishContent(finished = false)
                }
            }

            for ((attempt, photo) in pending.withIndex()) {
                ensureActive()
                val uri = Uri.parse(photo.path)
                val saved = stored[photo.path]
                val ruleTag = classifyPhoto(photo.name, photo.bucket)
                val analysis = try {
                    withTimeoutOrNull(25_000) { tagger.analyze(uri, photo.name, ruleTag) }
                        ?: error("Photo analysis timed out")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failures++
                    // Leave this row pending for explicit retry or the next refresh.
                    if (failures <= 3) Log.w("YinsuSearch", "Photo analysis failed: ${e.javaClass.simpleName}")
                    _state.value = _state.value.copy(faceScanFailures = failures)
                    continue
                }
                val city = saved?.city
                val lat = analysis.gps?.first ?: saved?.lat
                val lon = analysis.gps?.second ?: saved?.lon
                index.saveScan(photo.path, city, analysis.tags.joinToString(",") { it.name }, lat, lon, analysis.faces)
                if (city == null && (saved?.geoFails ?: 0) < GEO_FAIL_LIMIT) {
                    if (lat != null && lon != null) {
                        freshlyReadGps[photo.path] = lat to lon
                        geoRetry += photo
                    } else {
                        index.markNoGeo(photo.path, GEO_FAIL_LIMIT)
                    }
                }
                saved?.tag?.split(',')?.forEach { name ->
                    PhotoTag.entries.firstOrNull { it.name == name.trim() }?.let { tag ->
                        tags[tag]?.let { paths -> if (paths.remove(photo.path) && paths.isEmpty()) tags.remove(tag) }
                    }
                }
                apply(photo.path, city, analysis.tags)

                analysis.faces.forEachIndexed { idx, face ->
                    tracked.add(
                        MutableFace(
                            uri = photo.path,
                            idx = idx,
                            embedding = face.embedding,
                            crop = face.crop,
                            area = face.area,
                            quality = face.quality,
                            isCore = face.isCore,
                            clothing = face.clothing,
                            timeSec = photo.modTime,
                            lat = lat,
                            lon = lon,
                            person = -1,
                        ),
                    )
                }
                scanned++
                val attempted = attempt + 1
                if (attempted == 8 || attempted % 32 == 0) publishContent(finished = false)
            }
            if (pending.isNotEmpty()) {
                buildAndPublish(finished = geoRetry.isEmpty() && tagReview.isEmpty(), persistClusters = true)
            }
            Log.i("YinsuSearch", "Face scan: authorized=${list.size} scanned=$scanned pending=$failures " +
                "facePhotos=${tracked.map { it.uri }.toSet().size} faces=${tracked.size} fullAccess=$fullAccess")
            finishContentReviews()
            publishContent(finished = true)
        }
    }

    private suspend fun readGpsCoords(uri: Uri): Pair<Double, Double>? = withContext(Dispatchers.IO) {
        runCatching {
            val coords = FloatArray(2)
            appContext.contentResolver.openInputStream(uri)?.use { input ->
                if (android.media.ExifInterface(input).getLatLong(coords)) {
                    coords[0].toDouble() to coords[1].toDouble()
                } else null
            }
        }.getOrNull()
    }

    private class MutableFace(
        val uri: String,
        val idx: Int,
        val embedding: FloatArray,
        val crop: String?,
        val area: Int,
        val quality: Float,
        val isCore: Boolean,
        val clothing: FloatArray?,
        val timeSec: Long?,
        val lat: Double?,
        val lon: Double?,
        var person: Int,
    )

    private companion object {
        const val GEO_FAIL_LIMIT = 3
        val REVIEWED_TAGS = setOf(PhotoTag.Plant, PhotoTag.Food, PhotoTag.Transport, PhotoTag.Animal)
    }

    fun filter(text: String, selectedAlbum: String?) {
        query = text.trim()
        albumId = selectedAlbum
        val needle = query
        searchJob?.cancel()
        if (needle.isEmpty() && selectedAlbum == null) return
        searchJob = viewModelScope.launch {
            delay(100)
            val snapshot = _state.value
            if (snapshot.loading) return@launch
            try {
                val paths = if (selectedAlbum != null) {
                    snapshot.albums.firstOrNull { it.id == selectedAlbum || it.title == selectedAlbum }?.paths.orEmpty() +
                        snapshot.sections.flatMap { it.entries }
                            .firstOrNull { it.id == selectedAlbum || it.title == selectedAlbum }?.paths.orEmpty()
                } else {
                    val albums = snapshot.albums + snapshot.sections.flatMap { it.entries }
                    val matched = albums.filter { matchesAlbumQuery(needle, it.title, it.aliases) }
                    matched.flatMap { it.paths } + index.filenames(needle)
                }
                val results = withContext(Dispatchers.Default) {
                    paths.distinct().mapNotNull(snapshot.photos::get).sortedByDescending { it.modTime }
                }
                _state.value = _state.value.copy(results = results, error = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("YinsuSearch", "search failed", e)
                _state.value = _state.value.copy(results = emptyList(), error = true)
            }
        }
    }
}
