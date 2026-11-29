package com.yinsu.app.data.local

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.yinsu.app.domain.model.MediaItem
import com.yinsu.app.ui.search.IndexedFace
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.inject.Inject
import javax.inject.Singleton

internal data class FaceRow(
    val uri: String,
    val idx: Int,
    val person: Int,
    val embedding: FloatArray,
    val crop: String?,
    val area: Int,
    val quality: Float = 1f,
    val isCore: Boolean = true,
    val clothing: FloatArray? = null,
    val timeSec: Long? = null,
    val lat: Double? = null,
    val lon: Double? = null,
    val city: String? = null,
)

internal data class ScanRow(
    val city: String?,
    val tag: String?,
    val scanned: Boolean,
    val geoFails: Int,
    val lat: Double? = null,
    val lon: Double? = null,
    val needsTagReview: Boolean = false,
)

/** One photo's completed scan output, ready for [LocalPhotoSearchIndex.saveScans]. */
internal data class ScanWrite(
    val uri: String,
    val city: String?,
    val tag: String,
    val lat: Double?,
    val lon: Double?,
    val faces: List<IndexedFace>,
)

/** A rebuildable index, not a photo store. Reconcile against the currently authorized MediaStore rows. */
@Singleton
internal class LocalPhotoSearchIndex @Inject constructor(@ApplicationContext context: Context) :
    SQLiteOpenHelper(context, "local_photo_search.db", null, 29) {
    private val appContext = context.applicationContext

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS photo (" +
                "uri TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL, date_seconds INTEGER, " +
                "city TEXT, tag TEXT, scanned INTEGER NOT NULL DEFAULT 0, " +
                "geo_fails INTEGER NOT NULL DEFAULT 0, lat REAL, lon REAL, " +
                "needs_tag_review INTEGER NOT NULL DEFAULT 0)",
        )
        createFaceTable(db)
        createPersonCoverTable(db)
        createPersonOverrideTables(db)
    }

    /** User-curated person overrides: ignored non-faces, must-link merges, and custom names. */
    private fun createPersonOverrideTables(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS ignored_face (" +
                "uri TEXT NOT NULL, idx INTEGER NOT NULL, PRIMARY KEY(uri, idx))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS person_must_link (" +
                "uri_a TEXT NOT NULL, idx_a INTEGER NOT NULL, " +
                "uri_b TEXT NOT NULL, idx_b INTEGER NOT NULL, " +
                "PRIMARY KEY(uri_a, idx_a, uri_b, idx_b))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS person_cannot_link (" +
                "uri_a TEXT NOT NULL, idx_a INTEGER NOT NULL, " +
                "uri_b TEXT NOT NULL, idx_b INTEGER NOT NULL, " +
                "PRIMARY KEY(uri_a, idx_a, uri_b, idx_b))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS person_name (" +
                "uri TEXT NOT NULL, idx INTEGER NOT NULL, name TEXT NOT NULL, " +
                "PRIMARY KEY(uri, idx))",
        )
    }

    /** The face chosen as a person's cover. It is pinned there until that photo is deleted. */
    private fun createPersonCoverTable(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS person_cover (" +
                "uri TEXT NOT NULL, idx INTEGER NOT NULL, PRIMARY KEY(uri, idx))",
        )
    }

    private fun createFaceTable(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS face (" +
                "uri TEXT NOT NULL, idx INTEGER NOT NULL, " +
                "embedding BLOB NOT NULL, person INTEGER NOT NULL, " +
                "crop TEXT, area INTEGER NOT NULL DEFAULT 0, " +
                "quality REAL NOT NULL DEFAULT 0, is_core INTEGER NOT NULL DEFAULT 1, " +
                "clothing BLOB, " +
                "PRIMARY KEY(uri, idx))",
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        addColumnIfMissing(db, "photo", "city", "TEXT")
        addColumnIfMissing(db, "photo", "tag", "TEXT")
        addColumnIfMissing(db, "photo", "scanned", "INTEGER NOT NULL DEFAULT 0")
        addColumnIfMissing(db, "photo", "geo_fails", "INTEGER NOT NULL DEFAULT 0")
        addColumnIfMissing(db, "photo", "lat", "REAL")
        addColumnIfMissing(db, "photo", "lon", "REAL")
        createFaceTable(db)
        addColumnIfMissing(db, "face", "crop", "TEXT")
        addColumnIfMissing(db, "face", "area", "INTEGER NOT NULL DEFAULT 0")
        addColumnIfMissing(db, "face", "quality", "REAL NOT NULL DEFAULT 0")
        addColumnIfMissing(db, "face", "is_core", "INTEGER NOT NULL DEFAULT 1")
        addColumnIfMissing(db, "face", "clothing", "BLOB")
        createPersonCoverTable(db)
        if (oldVersion < 9) {
            // Rebuild index cleanly so screenshots are excluded from Group/Selfie and Person clusters.
            db.execSQL("DELETE FROM face")
            db.execSQL("UPDATE photo SET tag = NULL, scanned = 0")
            runCatching {
                File(appContext.filesDir, "face_crops").listFiles()?.forEach { it.delete() }
            }
        }
        if (oldVersion < 10) {
            // 风景 no longer includes photos with people. The vision results are still valid, so
            // only the stored tag is corrected instead of re-scanning every photo.
            db.rawQuery(
                "SELECT p.uri, p.tag FROM photo p WHERE p.tag LIKE '%Scenery%' " +
                    "AND EXISTS (SELECT 1 FROM face f WHERE f.uri = p.uri)",
                null,
            ).use { c ->
                buildList {
                    while (c.moveToNext()) add(c.getString(0) to withoutScenery(c.getString(1)))
                }
            }.forEach { (uri, tag) -> db.execSQL("UPDATE photo SET tag = ? WHERE uri = ?", arrayOf(tag, uri)) }
        }
        if (oldVersion < 12) {
            addColumnIfMissing(db, "photo", "needs_tag_review", "INTEGER NOT NULL DEFAULT 0")
            // Only revalidate photos carrying affected tags; face rows and pinned covers are untouched.
            db.execSQL(
                "UPDATE photo SET needs_tag_review = 1 WHERE scanned = 1 AND (" +
                    "instr(',' || tag || ',', ',Plant,') > 0 OR instr(',' || tag || ',', ',Food,') > 0 OR " +
                    "instr(',' || tag || ',', ',Transport,') > 0 OR instr(',' || tag || ',', ',Animal,') > 0)",
            )
        }
        if (oldVersion < 13) {
            // Discard labels that may have been assigned by the old overlapping rectangles.
            // Preserve coordinates and scan results; the normal location queue resolves them again.
            db.execSQL(
                "UPDATE photo SET city = NULL, geo_fails = 0 WHERE city IN (?, ?)",
                arrayOf("广州市", "深圳市"),
            )
        }
        if (oldVersion < 14) {
            // Version 14 briefly contained a user-specific manual correction. Do not preserve it.
        }
        if (oldVersion < 15) {
            // Rebuild city labels from the photo's own GPS through the shared reverse-geocoder.
            // This clears every cached city, but keeps coordinates, tags, faces and covers intact.
            db.execSQL("UPDATE photo SET city = NULL, geo_fails = 0 WHERE lat IS NOT NULL AND lon IS NOT NULL")
        }
        if (oldVersion < 16) {
            // SFace's 128-D space is incompatible with legacy InsightFace. Only derived people
            // data is discarded; the original media, cached tags, coordinates and cities remain.
            db.execSQL("DELETE FROM face")
            db.execSQL("DELETE FROM person_cover")
            db.execSQL("UPDATE photo SET scanned = 0")
            runCatching {
                File(appContext.filesDir, "face_crops").listFiles()?.forEach { it.delete() }
                File(appContext.noBackupFilesDir, "w600k_mbf.onnx").delete()
            }
        }
        if (oldVersion < 17) {
            // Version 17 briefly shipped an extra centroid-collapse step in the person pass. It
            // measured as a no-op on real libraries (613 -> 610 clusters) while weakening the
            // mutual-preference and margin guards, so it was removed; nothing here needs changing.
        }
        if (oldVersion < 18) {
            createPersonOverrideTables(db)
        }
        if (oldVersion < 29) {
            createPersonOverrideTables(db)
            if (oldVersion == 22) {
                db.execSQL("DELETE FROM ignored_face")
            }
            // Purge face rows previously indexed from screenshots and movie-poster/artwork files
            // (original photos in MediaStore are untouched).
            val nonPhotoUris = db.rawQuery(
                "SELECT uri FROM photo WHERE tag LIKE '%Screenshot%' OR lower(name) IN (" +
                    "'poster.jpg','poster.png','poster.webp'," +
                    "'fanart.jpg','fanart.png','fanart.webp'," +
                    "'landscape.jpg','landscape.png','landscape.webp'," +
                    "'backdrop.jpg','backdrop.png','backdrop.webp'," +
                    "'banner.jpg','banner.png','clearart.png')",
                null,
            ).use { c ->
                buildList { while (c.moveToNext()) add(c.getString(0)) }
            }
            for (uri in nonPhotoUris) {
                deleteFacesInternal(db, uri, keepCrops = emptySet())
                db.delete("person_cover", "uri = ?", arrayOf(uri))
            }
            db.execSQL("UPDATE face SET person = -1")
        }
    }

    /** Empty means "scanned, no category"; the tag is never left NULL (which means "pending"). */
    private fun withoutScenery(tag: String?): String =
        tag.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() && it != "Scenery" }.joinToString(",")

    private fun addColumnIfMissing(db: SQLiteDatabase, table: String, column: String, definition: String) {
        val exists = db.rawQuery("PRAGMA table_info($table)", null).use { c ->
            var found = false
            while (c.moveToNext()) {
                if (c.getString(1).equals(column, ignoreCase = true)) {
                    found = true
                    break
                }
            }
            found
        }
        if (!exists) {
            db.execSQL("ALTER TABLE $table ADD COLUMN $column $definition")
        }
    }

    suspend fun reconcile(photos: List<MediaItem>, pruneMissing: Boolean = true) = withContext(Dispatchers.IO) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val existing = HashMap<String, Pair<String, Long?>>()
            db.rawQuery("SELECT uri, name, date_seconds FROM photo", null).use { c ->
                while (c.moveToNext()) {
                    ensureActive()
                    existing[c.getString(0)] = c.getString(1) to if (c.isNull(2)) null else c.getLong(2)
                }
            }
            for (photo in photos) {
                ensureActive()
                val prev = existing.remove(photo.path)
                if (prev == (photo.name to photo.modTime)) continue
                if (prev != null) {
                    deleteFacesInternal(db, photo.path, keepCrops = emptySet())
                }
                val values = ContentValues().apply {
                    put("uri", photo.path)
                    put("name", photo.name)
                    put("date_seconds", photo.modTime)
                }
                db.insertWithOnConflict("photo", null, values, SQLiteDatabase.CONFLICT_REPLACE)
                    .also { check(it != -1L) { "Could not update photo index" } }
            }
            if (pruneMissing) for (uri in existing.keys) {
                ensureActive()
                deleteFacesInternal(db, uri, keepCrops = emptySet())
                db.delete("photo", "uri = ?", arrayOf(uri))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Stored scan state for every photo in the index. */
    suspend fun scanState(): Map<String, ScanRow> = withContext(Dispatchers.IO) {
        readableDatabase.rawQuery("SELECT uri, city, tag, scanned, geo_fails, lat, lon, needs_tag_review FROM photo", null).use { c ->
            buildMap {
                while (c.moveToNext()) {
                    ensureActive()
                    put(
                        c.getString(0),
                        ScanRow(
                            city = if (c.isNull(1)) null else c.getString(1),
                            tag = if (c.isNull(2)) null else c.getString(2),
                            scanned = c.getInt(3) != 0,
                            geoFails = c.getInt(4),
                            lat = if (c.isNull(5)) null else c.getDouble(5),
                            lon = if (c.isNull(6)) null else c.getDouble(6),
                            needsTagReview = c.getInt(7) != 0,
                        ),
                    )
                }
            }
        }
    }

    suspend fun finishTagReview(uri: String, tag: String) = withContext(Dispatchers.IO) {
        writableDatabase.execSQL(
            "UPDATE photo SET tag = ?, needs_tag_review = 0 WHERE uri = ? AND needs_tag_review = 1",
            arrayOf(tag, uri),
        )
    }

    suspend fun saveCity(uri: String, city: String, lat: Double? = null, lon: Double? = null) =
        withContext(Dispatchers.IO) {
            writableDatabase.execSQL(
                "UPDATE photo SET city = ?, lat = COALESCE(?, lat), lon = COALESCE(?, lon) WHERE uri = ?",
                arrayOf(city, lat, lon, uri),
            )
        }

    /** Marks a photo as having no GPS so future refreshes skip reverse-geocoding retries. */
    suspend fun markNoGeo(uri: String, limit: Int) = withContext(Dispatchers.IO) {
        writableDatabase.execSQL("UPDATE photo SET geo_fails = ? WHERE uri = ?", arrayOf(limit, uri))
    }

    /** Bumps the reverse-geocode failure counter; the caller gives up once it reaches [GEO_FAIL_LIMIT]. */
    suspend fun addGeoFail(uri: String): Int = withContext(Dispatchers.IO) {
        writableDatabase.execSQL("UPDATE photo SET geo_fails = geo_fails + 1 WHERE uri = ?", arrayOf(uri))
        readableDatabase.rawQuery("SELECT geo_fails FROM photo WHERE uri = ?", arrayOf(uri)).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    /** Stored faces joined with photo date & GPS in insertion order. */
    suspend fun allFaces(): List<FaceRow> = withContext(Dispatchers.IO) {
        readableDatabase.rawQuery(
            "SELECT f.uri, f.idx, f.person, f.embedding, f.crop, f.area, f.quality, f.is_core, " +
                "f.clothing, p.date_seconds, p.lat, p.lon, p.city " +
                "FROM face f LEFT JOIN photo p ON f.uri = p.uri ORDER BY f.rowid",
            null,
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    ensureActive()
                    add(
                        FaceRow(
                            uri = c.getString(0),
                            idx = c.getInt(1),
                            person = c.getInt(2),
                            embedding = blobToFloats(c.getBlob(3)),
                            crop = if (c.isNull(4)) null else c.getString(4),
                            area = c.getInt(5),
                            quality = c.getFloat(6),
                            isCore = c.getInt(7) != 0,
                            clothing = if (c.isNull(8)) null else blobToFloats(c.getBlob(8)),
                            timeSec = if (c.isNull(9)) null else c.getLong(9),
                            lat = if (c.isNull(10)) null else c.getDouble(10),
                            lon = if (c.isNull(11)) null else c.getDouble(11),
                            city = if (c.isNull(12)) null else c.getString(12),
                        ),
                    )
                }
            }
        }
    }

    /** Publish a successful scan and its face rows atomically, including true zero-face scans. */
    suspend fun saveScan(
        uri: String,
        city: String?,
        tag: String,
        lat: Double?,
        lon: Double?,
        faces: List<IndexedFace>,
    ) = saveScans(listOf(ScanWrite(uri, city, tag, lat, lon, faces)))

    /**
     * Publish several scans together. The gallery loop batches these so each photo no longer pays
     * for its own transaction commit; one invalid face still rolls the whole batch back.
     */
    suspend fun saveScans(writes: List<ScanWrite>) = withContext(Dispatchers.IO) {
        if (writes.isEmpty()) return@withContext
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (write in writes) saveScanInternal(db, write)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun saveScanInternal(db: SQLiteDatabase, write: ScanWrite) {
        val (uri, city, tag, lat, lon, faces) = write
        val keep = faces.mapTo(HashSet()) { it.crop }
        deleteFacesInternal(db, uri, keepCrops = keep)
        db.delete("person_cover", "uri = ?", arrayOf(uri))
        faces.forEachIndexed { idx, face ->
            require(face.embedding.size == 128 && face.embedding.all { it.isFinite() })
            val values = ContentValues().apply {
                put("uri", uri)
                put("idx", idx)
                put("person", -1)
                put("embedding", floatsToBlob(face.embedding))
                put("crop", face.crop)
                put("area", face.area)
                put("quality", face.quality)
                put("is_core", if (face.isCore) 1 else 0)
                if (face.clothing != null) put("clothing", floatsToBlob(face.clothing))
                else putNull("clothing")
            }
            db.insertWithOnConflict("face", null, values, SQLiteDatabase.CONFLICT_REPLACE)
                .also { check(it != -1L) { "Could not save face" } }
        }
        val state = ContentValues().apply {
            put("city", city)
            put("tag", tag)
            put("lat", lat)
            put("lon", lon)
            put("needs_tag_review", 0)
            put("scanned", 1)
        }
        check(db.update("photo", state, "uri = ?", arrayOf(uri)) == 1) { "Missing photo index row" }
    }

    /** Pinned cover faces whose photo still exists. */
    suspend fun pinnedCovers(): Set<Pair<String, Int>> = withContext(Dispatchers.IO) {
        val db = writableDatabase
        db.delete("person_cover", "uri NOT IN (SELECT uri FROM photo)", null)
        db.rawQuery(
            "SELECT c.uri, c.idx FROM person_cover c JOIN photo p ON c.uri = p.uri ORDER BY c.rowid", null,
        ).use { c ->
            buildSet {
                while (c.moveToNext()) {
                    ensureActive()
                    add(c.getString(0) to c.getInt(1))
                }
            }
        }
    }

    /** Pins and releases cover faces in one transaction. */
    suspend fun updateCoverPins(pin: List<Pair<String, Int>>, unpin: Collection<Pair<String, Int>>) =
        withContext(Dispatchers.IO) {
            if (pin.isEmpty() && unpin.isEmpty()) return@withContext
            val db = writableDatabase
            db.beginTransaction()
            try {
                for ((uri, idx) in unpin) db.delete("person_cover", "uri = ? AND idx = ?", arrayOf(uri, idx.toString()))
                for ((uri, idx) in pin) {
                    val values = ContentValues().apply { put("uri", uri); put("idx", idx) }
                    db.insertWithOnConflict("person_cover", null, values, SQLiteDatabase.CONFLICT_IGNORE)
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }

    /** Persists updated person cluster ids in one transaction. */
    suspend fun updatePersonAssignments(updates: List<Triple<String, Int, Int>>) = withContext(Dispatchers.IO) {
        if (updates.isEmpty()) return@withContext
        val db = writableDatabase
        db.beginTransaction()
        try {
            val stmt = db.compileStatement("UPDATE face SET person = ? WHERE uri = ? AND idx = ?")
            for ((uri, idx, person) in updates) {
                ensureActive()
                stmt.bindLong(1, person.toLong())
                stmt.bindString(2, uri)
                stmt.bindLong(3, idx.toLong())
                stmt.executeUpdateDelete()
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Faces explicitly hidden / marked as non-human by the user. */
    suspend fun ignoredFaces(): Set<Pair<String, Int>> = withContext(Dispatchers.IO) {
        val db = writableDatabase
        db.delete("ignored_face", "uri NOT IN (SELECT uri FROM photo)", null)
        db.rawQuery("SELECT uri, idx FROM ignored_face", null).use { c ->
            buildSet {
                while (c.moveToNext()) {
                    ensureActive()
                    add(c.getString(0) to c.getInt(1))
                }
            }
        }
    }

    suspend fun ignoreFaces(faces: Collection<Pair<String, Int>>) = withContext(Dispatchers.IO) {
        if (faces.isEmpty()) return@withContext
        val db = writableDatabase
        db.beginTransaction()
        try {
            for ((uri, idx) in faces) {
                val values = ContentValues().apply { put("uri", uri); put("idx", idx) }
                db.insertWithOnConflict("ignored_face", null, values, SQLiteDatabase.CONFLICT_IGNORE)
                db.delete("person_cover", "uri = ? AND idx = ?", arrayOf(uri, idx.toString()))
                db.delete("person_name", "uri = ? AND idx = ?", arrayOf(uri, idx.toString()))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    suspend fun clearIgnoredFaces() = withContext(Dispatchers.IO) {
        writableDatabase.delete("ignored_face", null, null)
    }

    /**
     * Permanently removes specific false-positive face index rows (and their local crop files)
     * detected by automatic non-human filtering without touching the original photo or `photo` row.
     */
    suspend fun deleteFaceEntries(faces: Collection<Pair<String, Int>>) = withContext(Dispatchers.IO) {
        if (faces.isEmpty()) return@withContext
        val db = writableDatabase
        db.beginTransaction()
        try {
            for ((uri, idx) in faces) {
                val args = arrayOf(uri, idx.toString())
                db.rawQuery("SELECT crop FROM face WHERE uri = ? AND idx = ? AND crop IS NOT NULL", args).use { c ->
                    while (c.moveToNext()) runCatching { File(c.getString(0)).delete() }
                }
                db.delete("face", "uri = ? AND idx = ?", args)
                db.delete("ignored_face", "uri = ? AND idx = ?", args)
                db.delete("person_cover", "uri = ? AND idx = ?", args)
                db.delete("person_name", "uri = ? AND idx = ?", args)
                db.delete(
                    "person_must_link",
                    "(uri_a = ? AND idx_a = ?) OR (uri_b = ? AND idx_b = ?)",
                    arrayOf(uri, idx.toString(), uri, idx.toString()),
                )
                db.delete(
                    "person_cannot_link",
                    "(uri_a = ? AND idx_a = ?) OR (uri_b = ? AND idx_b = ?)",
                    arrayOf(uri, idx.toString(), uri, idx.toString()),
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** User-confirmed must-link face pairs that must cluster into the same person. */
    suspend fun mustLinks(): List<Pair<Pair<String, Int>, Pair<String, Int>>> = withContext(Dispatchers.IO) {
        val db = writableDatabase
        db.delete(
            "person_must_link",
            "uri_a NOT IN (SELECT uri FROM photo) OR uri_b NOT IN (SELECT uri FROM photo)",
            null,
        )
        db.rawQuery("SELECT uri_a, idx_a, uri_b, idx_b FROM person_must_link", null).use { c ->
            buildList {
                while (c.moveToNext()) {
                    ensureActive()
                    add((c.getString(0) to c.getInt(1)) to (c.getString(2) to c.getInt(3)))
                }
            }
        }
    }

    suspend fun addMustLink(a: Pair<String, Int>, b: Pair<String, Int>) = withContext(Dispatchers.IO) {
        if (a == b) return@withContext
        val (first, second) = canonicalPair(a, b)
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete(
                "person_cannot_link",
                "uri_a = ? AND idx_a = ? AND uri_b = ? AND idx_b = ?",
                arrayOf(first.first, first.second.toString(), second.first, second.second.toString()),
            )
            val values = ContentValues().apply {
                put("uri_a", first.first)
                put("idx_a", first.second)
                put("uri_b", second.first)
                put("idx_b", second.second)
            }
            db.insertWithOnConflict("person_must_link", null, values, SQLiteDatabase.CONFLICT_IGNORE)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** User-confirmed cannot-link face pairs that must stay in separate person clusters. */
    suspend fun cannotLinks(): List<Pair<Pair<String, Int>, Pair<String, Int>>> = withContext(Dispatchers.IO) {
        val db = writableDatabase
        db.delete(
            "person_cannot_link",
            "uri_a NOT IN (SELECT uri FROM photo) OR uri_b NOT IN (SELECT uri FROM photo)",
            null,
        )
        db.rawQuery("SELECT uri_a, idx_a, uri_b, idx_b FROM person_cannot_link", null).use { c ->
            buildList {
                while (c.moveToNext()) {
                    ensureActive()
                    add((c.getString(0) to c.getInt(1)) to (c.getString(2) to c.getInt(3)))
                }
            }
        }
    }

    suspend fun addCannotLink(a: Pair<String, Int>, b: Pair<String, Int>) = withContext(Dispatchers.IO) {
        if (a == b) return@withContext
        val (first, second) = canonicalPair(a, b)
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete(
                "person_must_link",
                "uri_a = ? AND idx_a = ? AND uri_b = ? AND idx_b = ?",
                arrayOf(first.first, first.second.toString(), second.first, second.second.toString()),
            )
            val values = ContentValues().apply {
                put("uri_a", first.first)
                put("idx_a", first.second)
                put("uri_b", second.first)
                put("idx_b", second.second)
            }
            db.insertWithOnConflict("person_cannot_link", null, values, SQLiteDatabase.CONFLICT_IGNORE)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun canonicalPair(
        a: Pair<String, Int>,
        b: Pair<String, Int>,
    ): Pair<Pair<String, Int>, Pair<String, Int>> =
        if (a.first < b.first || (a.first == b.first && a.second <= b.second)) a to b else b to a

    /** Custom display names anchored to representative faces. */
    suspend fun personNames(): Map<Pair<String, Int>, String> = withContext(Dispatchers.IO) {
        val db = writableDatabase
        db.delete("person_name", "uri NOT IN (SELECT uri FROM photo)", null)
        db.rawQuery("SELECT uri, idx, name FROM person_name", null).use { c ->
            buildMap {
                while (c.moveToNext()) {
                    ensureActive()
                    val name = c.getString(2).trim()
                    if (name.isNotEmpty()) put(c.getString(0) to c.getInt(1), name)
                }
            }
        }
    }

    suspend fun setPersonName(faces: Collection<Pair<String, Int>>, anchor: Pair<String, Int>, name: String) =
        withContext(Dispatchers.IO) {
            val trimmed = name.trim()
            val db = writableDatabase
            db.beginTransaction()
            try {
                for ((uri, idx) in faces) {
                    db.delete("person_name", "uri = ? AND idx = ?", arrayOf(uri, idx.toString()))
                }
                if (trimmed.isNotEmpty()) {
                    val values = ContentValues().apply {
                        put("uri", anchor.first)
                        put("idx", anchor.second)
                        put("name", trimmed)
                    }
                    db.insertWithOnConflict("person_name", null, values, SQLiteDatabase.CONFLICT_REPLACE)
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }

    private fun deleteFacesInternal(db: SQLiteDatabase, uri: String, keepCrops: Set<String>) {
        db.rawQuery("SELECT crop FROM face WHERE uri = ? AND crop IS NOT NULL", arrayOf(uri)).use { c ->
            while (c.moveToNext()) {
                val crop = c.getString(0)
                if (crop !in keepCrops) runCatching { File(crop).delete() }
            }
        }
        db.delete("face", "uri = ?", arrayOf(uri))
        db.delete("ignored_face", "uri = ?", arrayOf(uri))
        db.delete("person_name", "uri = ?", arrayOf(uri))
        db.delete("person_must_link", "uri_a = ? OR uri_b = ?", arrayOf(uri, uri))
        db.delete("person_cannot_link", "uri_a = ? OR uri_b = ?", arrayOf(uri, uri))
    }

    private fun floatsToBlob(arr: FloatArray): ByteArray {
        val buf = ByteBuffer.allocate(arr.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        buf.asFloatBuffer().put(arr)
        return buf.array()
    }

    private fun blobToFloats(blob: ByteArray): FloatArray {
        val out = FloatArray(blob.size / 4)
        ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(out)
        return out
    }

    suspend fun filenames(query: String): List<String> = withContext(Dispatchers.IO) {
        val pattern = query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        readableDatabase.rawQuery(
            "SELECT uri FROM photo WHERE name LIKE ? ESCAPE '\\' ORDER BY date_seconds DESC, uri",
            arrayOf("%$pattern%"),
        ).use { c -> buildList { while (c.moveToNext()) { ensureActive(); add(c.getString(0)) } } }
    }
}
