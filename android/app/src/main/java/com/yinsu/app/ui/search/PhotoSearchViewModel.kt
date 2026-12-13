package com.yinsu.app.ui.search

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yinsu.app.BuildConfig
import com.yinsu.app.data.local.LocalPhotoSearchIndex
import com.yinsu.app.data.local.OfflinePlaceNames
import com.yinsu.app.data.local.ScanWrite
import com.yinsu.app.domain.model.MediaItem
import com.yinsu.app.domain.repository.MediaRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject

internal data class PhotoSearchState(
    val albums: List<PhotoTimeAlbum> = emptyList(),
    val sections: List<PhotoAlbumSection> = emptyList(),
    val sectionProgress: Boolean = false,
    val faceScanned: Int = 0,
    val faceScanFailures: Int = 0,
    val hiddenFaceCount: Int = 0,
    val photos: Map<String, MediaItem> = emptyMap(),
    val results: List<MediaItem> = emptyList(),
    val loading: Boolean = true,
    val error: Boolean = false,
)

private data class ClusterResult(
    val photos: Map<Int, List<String>>,
    val covers: Map<Int, String>,
    val names: Map<Int, String>,
    val reassignments: List<Triple<String, Int, Int>>,
    val coverChoices: Map<Int, CoverChoice?>,
    val personSections: List<PhotoAlbumSection>,
    val topCrops: Map<Int, List<String>>,
    val members: Map<Int, List<Pair<String, Int>>>,
    val anchors: Map<Int, Pair<String, Int>>,
)

/** Only a completed, unmodified full-library pass can be reused; content reviews are independent. */
internal fun canReusePersonPass(
    fullAccess: Boolean,
    hasPendingFaceScans: Boolean,
    forceRecluster: Boolean,
    cacheValid: Boolean,
    allAssigned: Boolean,
): Boolean = fullAccess && !hasPendingFaceScans && !forceRecluster && cacheValid && allAssigned

internal fun <T : Any> Result<T>.completedPhotoScan(onFailure: (Throwable) -> Unit): T? = getOrElse { failure ->
    if (failure is CancellationException) throw failure
    onFailure(failure)
    null
}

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
    private val offlinePlaces: OfflinePlaceNames,
) : ViewModel() {
    private val _state = MutableStateFlow(PhotoSearchState())
    val state = _state.asStateFlow()
    private var refreshJob: Job? = null
    private var searchJob: Job? = null
    private var classifyJob: Job? = null
    private var lastFullAccess: Boolean? = null
    private var query = ""
    private var albumId: String? = null
    /** Latest personId -> member face keys, used by rename / merge / hide actions. */
    private var personMembers: Map<Int, List<Pair<String, Int>>> = emptyMap()
    private var personAnchors: Map<Int, Pair<String, Int>> = emptyMap()

    fun refresh(
        granted: Boolean,
        debounce: Boolean = false,
        fullAccess: Boolean = true,
        retryScan: Boolean = false,
        forceRecluster: Boolean = false,
    ) {
        refreshJob?.cancel()
        if (!granted || (!fullAccess && lastFullAccess != false)) {
            searchJob?.cancel()
            classifyJob?.cancel()
            lastFullAccess = null
            clearScopeState()
            _state.value = PhotoSearchState(loading = granted)
        }
        refreshJob = viewModelScope.launch {
            if (debounce) delay(250)
            if (!granted) return@launch
            try {
                val list = media.listLocalPhotosForSearch()
                val current = _state.value
                val sameScope = lastFullAccess == fullAccess && list.size == current.photos.size &&
                    list.all { current.photos[it.path] == it }
                if (!retryScan && !forceRecluster && !current.loading && !current.error && sameScope &&
                    (classifyJob?.isActive == true || (!current.sectionProgress && current.faceScanFailures == 0))
                ) return@launch
                if (!sameScope) {
                    searchJob?.cancel()
                    clearScopeState()
                    _state.value = PhotoSearchState()
                }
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
                    hiddenFaceCount = previous.hiddenFaceCount,
                    results = previous.results.mapNotNull { photos[it.path] },
                )
                filter(query, albumId)
                startClassification(list, fullAccess, forceRecluster)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("YinsuSearch", "refresh failed", e)
                if (granted) _state.value = _state.value.copy(loading = false, error = true)
            }
        }
    }

    fun renamePerson(personAlbumId: String, name: String) {
        val pid = parsePersonId(personAlbumId) ?: return
        val members = personMembers[pid].orEmpty()
        val anchor = personAnchors[pid] ?: members.firstOrNull() ?: return
        viewModelScope.launch {
            index.setPersonName(members, anchor, name)
            refresh(granted = true, fullAccess = lastFullAccess ?: true, forceRecluster = true)
        }
    }

    fun mergePersons(sourceAlbumId: String, targetAlbumId: String) {
        val srcId = parsePersonId(sourceAlbumId) ?: return
        val tgtId = parsePersonId(targetAlbumId) ?: return
        if (srcId == tgtId) return
        val srcAnchor = personAnchors[srcId] ?: personMembers[srcId]?.firstOrNull() ?: return
        val tgtAnchor = personAnchors[tgtId] ?: personMembers[tgtId]?.firstOrNull() ?: return
        viewModelScope.launch {
            index.addMustLink(tgtAnchor, srcAnchor)
            refresh(granted = true, fullAccess = lastFullAccess ?: true, forceRecluster = true)
        }
    }

    fun hidePerson(personAlbumId: String) {
        val pid = parsePersonId(personAlbumId) ?: return
        val members = personMembers[pid].orEmpty()
        if (members.isEmpty()) return
        viewModelScope.launch {
            index.ignoreFaces(members)
            refresh(granted = true, fullAccess = lastFullAccess ?: true, forceRecluster = true)
        }
    }

    fun restoreHiddenPeople() {
        viewModelScope.launch {
            index.clearIgnoredFaces()
            refresh(granted = true, fullAccess = lastFullAccess ?: true, forceRecluster = true)
        }
    }

    private fun clearScopeState() {
        personMembers = emptyMap()
        personAnchors = emptyMap()
        if (albumId?.startsWith("person_") == true) albumId = null
    }

    private fun parsePersonId(id: String): Int? =
        if (id.startsWith("person_")) id.removePrefix("person_").toIntOrNull() else null

    private fun startClassification(list: List<MediaItem>, fullAccess: Boolean, forceRecluster: Boolean = false) {
        if (classifyJob?.isActive == true) return
        classifyJob = viewModelScope.launch {
            try {
                classify(list, fullAccess, forceRecluster)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("YinsuSearch", "classification failed", e)
                _state.value = _state.value.copy(sectionProgress = false, error = true)
            }
        }
    }

    private suspend fun classify(list: List<MediaItem>, fullAccess: Boolean, forceRecluster: Boolean) {
        coroutineScope {
            val stored = index.scanState()
            val tags = HashMap<PhotoTag, MutableSet<String>>()
            val places = HashMap<String, MutableSet<String>>()
            fun apply(path: String, city: String?, found: Set<PhotoTag>) {
                found.forEach { tags.getOrPut(it) { linkedSetOf() }.add(path) }
                city?.let { places.getOrPut(it) { linkedSetOf() }.add(path) }
            }
            var scanned = 0
            var failures = 0

            val authorizedPaths = list.mapTo(HashSet()) { it.path }
            val initialCache = index.personCache()
            suspend fun loadFaces() = index.allFaces().asSequence()
                .filter { it.uri in authorizedPaths }
                .mapTo(mutableListOf()) { face ->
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
                        city = face.city,
                        person = face.person,
                    )
                }

            val tracked = loadFaces()

            suspend fun buildAndPublish(contentFinished: Boolean, finalFacePass: Boolean, hadPendingScans: Boolean) {
                // A final pass uses a fresh snapshot after writes, including any newly verified overrides.
                val cache = if (finalFacePass && hadPendingScans) index.personCache() else initialCache
                val candidates = if (finalFacePass && hadPendingScans) loadFaces() else tracked
                val pins = index.pinnedCovers()
                val ignored = index.ignoredFaces().filterTo(HashSet()) { it.first in authorizedPaths }
                val mustLinks = index.mustLinks()
                val cannotLinks = index.cannotLinks()
                val customNames = index.personNames()
                val included = candidates.filterNot { (it.uri to it.idx) in ignored }
                val reuseStored = finalFacePass && canReusePersonPass(
                    fullAccess, hadPendingScans, forceRecluster, cache.valid, included.all { it.person >= 0 },
                )
                val result = withContext(Dispatchers.Default) {
                    val clusterInput = included.map {
                        ClusterFace(
                            uri = it.uri,
                            idx = it.idx,
                            embedding = it.embedding,
                            quality = it.quality,
                            isCore = it.isCore,
                            timeSec = it.timeSec,
                            lat = it.lat,
                            lon = it.lon,
                            city = it.city,
                            clothing = it.clothing,
                        )
                    }
                    // Re-entering the page with a finished index already has every face assigned, so
                    // re-running the quadratic person pass would only reproduce the stored answer.
                    val assignments = if (reuseStored) {
                        if (BuildConfig.DEBUG) Log.i("YinsuSearch", "person pass: reused ${included.size} stored assignments")
                        IntArray(included.size) { included[it].person }
                    } else {
                        val started = System.nanoTime()
                        val clustered = FaceClusters.clusterSFace(clusterInput, mustLinks, cannotLinks).assignments
                        if (BuildConfig.DEBUG) Log.i("YinsuSearch",
                            "person pass: clustered ${included.size} faces into " +
                                "${clustered.toSet().size} people in " +
                                "${(System.nanoTime() - started) / 1_000_000L}ms")
                        clustered
                    }
                    val previousSize = if (fullAccess) included.groupingBy { it.person }.eachCount() else emptyMap()
                    val photosMap = HashMap<Int, MutableList<String>>()
                    val membersByPerson = HashMap<Int, MutableList<Pair<String, Int>>>()
                    val namesMap = HashMap<Int, String>()
                    val sums = HashMap<Int, FloatArray>()
                    val changed = mutableListOf<Triple<String, Int, Int>>()
                    included.forEachIndexed { i, face ->
                        val person = assignments[i]
                        if (finalFacePass && fullAccess && person != face.person) {
                            changed.add(Triple(face.uri, face.idx, person))
                        }
                        photosMap.getOrPut(person) { mutableListOf() }.add(face.uri)
                        val key = face.uri to face.idx
                        membersByPerson.getOrPut(person) { mutableListOf() }.add(key)
                        if (person !in namesMap) {
                            customNames[key]?.let { namesMap[person] = it }
                        }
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
                    included.forEachIndexed { i, face ->
                        val person = assignments[i]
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
                    val anchors = members.mapNotNull { (pid, cands) ->
                        val chosen = cands.firstOrNull { it.crop == choices[pid]?.crop && it.crop != null }
                            ?.let { it.uri to it.idx }
                            ?: cands.maxByOrNull { it.score }?.let { it.uri to it.idx }
                        chosen?.let { pid to it }
                    }.toMap()
                    val personPhotos = photosMap.mapValues { it.value.toList() }
                    val personCovers = choices.mapNotNull { (person, choice) -> choice?.let { person to it.crop } }.toMap()
                    val topCrops = members.mapValues { (_, cands) ->
                        cands.sortedByDescending { it.score }.mapNotNull { it.crop }.take(3)
                    }
                    val builtPersonSections = personSections(
                        personPhotos, personCovers, namesMap, minPhotos = 2, showUnclustered = false, requireRecurring = true,
                    )
                    ClusterResult(
                        personPhotos,
                        personCovers,
                        namesMap,
                        changed,
                        choices,
                        builtPersonSections,
                        topCrops,
                        membersByPerson,
                        anchors,
                    )
                }
                val rejected = HashSet<Pair<String, Int>>()
                val dropPersonIds = HashSet<Int>()
                if (finalFacePass && fullAccess && !reuseStored) {
                    // Review the full-scope result before marking it reusable, regardless of pending
                    // reverse-geocoding or tag work. Explicitly curated people are not auto-deleted.
                    val curated = (mustLinks + cannotLinks).flatMapTo(HashSet()) { listOf(it.first, it.second) }
                    curated.addAll(customNames.keys)
                    val visibleFaces = HashSet<Pair<String, Int>>()
                    for (entry in result.personSections.firstOrNull()?.entries.orEmpty()) {
                        val pid = parsePersonId(entry.id) ?: continue
                        val members = result.members[pid].orEmpty()
                        visibleFaces.addAll(members)
                        if (entry.paths.size > 15 || members.any { it in curated }) continue
                        if (tagger.isNonHumanCropCluster(result.topCrops[pid].orEmpty())) {
                            dropPersonIds.add(pid)
                            rejected.addAll(members)
                        }
                    }
                    // Singleton clusters are not published but are still eligible for auditing.
                    for (face in included) {
                        val key = face.uri to face.idx
                        if (key in visibleFaces || key in curated) continue
                        val crop = face.crop ?: continue
                        if (tagger.isNonHumanCrop(crop)) rejected.add(key)
                    }
                    val keptChoices = result.coverChoices.filterKeys { it !in dropPersonIds }.values
                    val accepted = index.savePersonPass(
                        cache.revision,
                        result.reassignments,
                        rejected,
                        keptChoices.flatMap { it?.pin.orEmpty() },
                        keptChoices.flatMap { it?.unpin.orEmpty() },
                    )
                    if (!accepted) return // Its source index or user overrides changed while clustering.
                }
                val finalPersonSections = if (dropPersonIds.isEmpty()) result.personSections else personSections(
                    result.photos.filterKeys { it !in dropPersonIds },
                    result.covers,
                    result.names,
                    minPhotos = 2,
                    showUnclustered = false,
                    requireRecurring = true,
                )
                val visibleIds = finalPersonSections.firstOrNull()?.entries.orEmpty().mapNotNull { parsePersonId(it.id) }.toSet()
                personMembers = result.members.filterKeys { it in visibleIds }
                personAnchors = result.anchors.filterKeys { it in visibleIds }
                _state.value = _state.value.copy(
                    sections = finalPersonSections +
                        tagSections(tags.mapValues { it.value.toList() }) +
                        locationSections(places.mapValues { it.value.toList() }),
                    sectionProgress = !contentFinished,
                    faceScanned = scanned,
                    faceScanFailures = failures,
                    hiddenFaceCount = ignored.size,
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
                    // The bundled table is authoritative and needs no network: it also repairs
                    // rows the old network geocoder gave up on (and any name it had mangled into
                    // a village), so one city never splits into several albums.
                    val bundledCity = if (saved.lat != null && saved.lon != null) {
                        normalizeCityName(offlinePlaces.nearest(saved.lat, saved.lon))
                    } else null
                    val normalizedCity = bundledCity ?: normalizeCityName(saved.city, saved.lat, saved.lon)
                    if (bundledCity != null && bundledCity != saved.city) {
                        index.saveCity(photo.path, bundledCity, saved.lat, saved.lon)
                    }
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
            buildAndPublish(
                contentFinished = !hasBackgroundWork,
                finalFacePass = pending.isEmpty(),
                hadPendingScans = pending.isNotEmpty(),
            )
            if (!hasBackgroundWork) return@coroutineScope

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
                    val city = withContext(Dispatchers.IO) {
                        cityFor(appContext, coords.first, coords.second, offlinePlaces)
                    }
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

            // Scan results are committed in batches. One transaction per photo spends the whole scan
            // on journal syncs; a cancelled scan simply leaves the tail pending for the next refresh.
            val batch = mutableListOf<ScanWrite>()
            suspend fun flushBatch() {
                if (batch.isEmpty()) return
                val started = System.nanoTime()
                index.saveScans(batch.toList())
                ScanTiming.record(ScanTiming.INDEX_WRITE, (System.nanoTime() - started) / 1_000_000L)
                batch.clear()
            }
            ScanTiming.reset()

            // JPEG decoding dominates a photo and is independent per file, so several photos are
            // decoded and labeled ahead while the shared YuNet/SFace pass stays serialized behind its
            // own lock (one model instance, no extra native memory). All bookkeeping — the tracked
            // face list, the tag sets, the write batch — stays on this coroutine, and the results are
            // order-independent, so out-of-order arrival changes nothing but the progress cadence.
            coroutineScope {
                val analyses = Channel<Pair<MediaItem, Result<PhotoAnalysis>>>(capacity = PREFETCH)
                val nextWork = AtomicInteger(0)
                val workers = List(PREFETCH) {
                    launch(Dispatchers.Default) {
                        while (true) {
                            val slot = nextWork.getAndIncrement()
                            if (slot >= pending.size) break
                            ensureActive()
                            val photo = pending[slot]
                            val outcome = runCatching {
                                withTimeoutOrNull(ANALYSIS_TIMEOUT_MS) {
                                    tagger.analyze(
                                        Uri.parse(photo.path),
                                        photo.name,
                                        classifyPhoto(photo.name, photo.bucket),
                                    )
                                } ?: error("Photo analysis timed out")
                            }
                            analyses.send(photo to outcome)
                        }
                    }
                }
                launch {
                    workers.joinAll()
                    analyses.close()
                }

                for ((photo, outcome) in analyses) {
                    ensureActive()
                    val analysis = outcome.completedPhotoScan { failure ->
                        failures++
                        // Leave this row pending for explicit retry or the next refresh.
                        if (failures <= 3) {
                            Log.w("YinsuSearch", "Photo analysis failed: ${failure.javaClass.simpleName}")
                        }
                        _state.value = _state.value.copy(faceScanFailures = failures)
                    } ?: continue

                    val saved = stored[photo.path]
                    val lat = analysis.gps?.first ?: saved?.lat
                    val lon = analysis.gps?.second ?: saved?.lon
                    // The bundled table answers without network, so a fresh photo is named right
                    // here instead of waiting for a geocoding round trip that fails offline.
                    val city = saved?.city ?: if (lat != null && lon != null) {
                        offlinePlaces.nearest(lat, lon)
                    } else null
                    batch += ScanWrite(
                        photo.path, city, analysis.tags.joinToString(",") { it.name }, lat, lon, analysis.faces,
                    )
                    if (batch.size >= SCAN_WRITE_BATCH) flushBatch()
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
                                city = city,
                                person = -1,
                            ),
                        )
                    }
                    scanned++
                    if (BuildConfig.DEBUG) ScanTiming.photoFinished()?.let { Log.i("YinsuScan", it) }
                    val attempted = scanned
                    // Incrementally refresh people during a long scan so main clusters appear within
                    // seconds instead of keeping the section blank until 100%.
                    if (attempted == 32 || attempted == 96 || (attempted > 96 && attempted % 128 == 0)) {
                        flushBatch() // a migrated ignore/name/cover must be visible with its new face
                        buildAndPublish(contentFinished = false, finalFacePass = false, hadPendingScans = true)
                    } else if (attempted == 8 || attempted % 32 == 0) {
                        publishContent(finished = false)
                    }
                }
            }
            // The final clustering persists person assignments, so every face row must be committed.
            flushBatch()
            if (pending.isNotEmpty()) {
                buildAndPublish(
                    contentFinished = geoRetry.isEmpty() && tagReview.isEmpty(),
                    finalFacePass = true,
                    hadPendingScans = true,
                )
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
        val city: String?,
        var person: Int,
    )

    private companion object {
        const val GEO_FAIL_LIMIT = 3

        /** Photos per index transaction. A cancelled scan loses at most this much of the tail. */
        const val SCAN_WRITE_BATCH = 16

        /** Photos decoded/labeled ahead of the serialized face pass. Each holds one decoded bitmap. */
        const val PREFETCH = 3

        /** Wall-clock limit for one photo. A stuck decode costs this once, not the whole scan. */
        const val ANALYSIS_TIMEOUT_MS = 25_000L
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
