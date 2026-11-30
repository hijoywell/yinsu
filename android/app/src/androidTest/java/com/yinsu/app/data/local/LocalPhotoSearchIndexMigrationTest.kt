package com.yinsu.app.data.local

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yinsu.app.domain.model.MediaItem
import com.yinsu.app.ui.search.IndexedFace
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalPhotoSearchIndexMigrationTest {
    @Test
    fun oldEmbeddingsAreRebuiltAndOnlySuccessfulScansAreCommitted() = runBlocking {
        val (root, context) = tempIndexContext()
        val uri = "content://test/photos/1"
        val faceUri = "content://test/photos/2"
        try {
            LocalPhotoSearchIndex(context).use { index ->
                index.writableDatabase.apply {
                    execSQL("INSERT INTO photo(uri,name,city,tag,scanned,lat,lon) VALUES (?, 'one.jpg', 'City', 'Group', 1, 55.0, 37.0)", arrayOf(uri))
                    execSQL("INSERT INTO photo(uri,name) VALUES (?, 'two.jpg')", arrayOf(faceUri))
                    execSQL("INSERT INTO face(uri,idx,embedding,person) VALUES (?, 0, zeroblob(2048), 1)", arrayOf(uri))
                    execSQL("INSERT INTO person_cover(uri,idx) VALUES (?, 0)", arrayOf(uri))
                    emulateLegacyVersion(15)
                }
            }
            LocalPhotoSearchIndex(context).use { index ->
                val saved = index.scanState().getValue(uri)
                assertFalse(saved.scanned)
                assertEquals("City", saved.city)
                assertEquals("Group", saved.tag)
                assertEquals(55.0, saved.lat ?: 0.0, 0.0)
                assertEquals(37.0, saved.lon ?: 0.0, 0.0)
                assertTrue(index.allFaces().isEmpty())
                assertTrue(index.pinnedCovers().isEmpty())

                val feature = IndexedFace(FloatArray(128).also { it[0] = 1f }, "", 500, 0.8f, true)
                val failed = runCatching {
                    index.saveScan(faceUri, null, "", null, null, listOf(feature, feature.copy(embedding = FloatArray(512))))
                }
                assertTrue(failed.isFailure)
                assertFalse(index.scanState().getValue(faceUri).scanned)
                assertTrue(index.allFaces().isEmpty()) // first insert rolled back with the invalid second face

                index.saveScan(faceUri, null, "", null, null, listOf(feature))
                index.saveScan(uri, saved.city, "", saved.lat, saved.lon, emptyList())
                assertTrue(index.scanState().values.all { it.scanned })
                assertEquals(128, index.allFaces().single().embedding.size)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun admissionUpgradeRequeuesPhotosAndRestoresOnlyVerifiedOverrides() = runBlocking {
        val (root, context) = tempIndexContext()
        val a = "content://test/photo/1"
        val b = "content://test/photo/2"
        val cropDir = File(root, "face_crops").apply { mkdirs() }
        fun face(file: String, pixels: String, axis: Int): IndexedFace = IndexedFace(
            FloatArray(128).also { it[axis] = 1f },
            File(cropDir, file).apply { writeText(pixels) }.absolutePath,
            500, 0.8f, true,
        )
        val oldStranger = face("old-0.jpg", "stranger", 0)
        val oldNamed = face("old-1.jpg", "named", 1)
        val oldIgnored = face("old-2.jpg", "ignored", 2)
        val oldOther = face("old-b.jpg", "other", 3)
        try {
            LocalPhotoSearchIndex(context).use { index ->
                index.reconcile(listOf(photo(a), photo(b)))
                index.saveScan(a, "City", "Group", 1.0, 2.0, listOf(oldStranger, oldNamed, oldIgnored))
                index.saveScan(b, null, "", null, null, listOf(oldOther))
                index.ignoreFaces(listOf(a to 2))
                index.setPersonName(listOf(a to 1), a to 1, "Named")
                index.setPersonName(listOf(a to 0), a to 0, "Do not bind")
                index.addMustLink(a to 1, a to 2)
                index.addCannotLink(a to 1, b to 0)
                assertTrue(index.savePersonPass(
                    index.personCache().revision, listOf(Triple(a, 1, 7)), emptySet(), listOf(a to 1), emptyList(),
                ))
                index.writableDatabase.emulateLegacyVersion(29)
            }
            LocalPhotoSearchIndex(context).use { index ->
                val saved = index.scanState().getValue(a)
                assertFalse(saved.scanned)
                assertEquals("Group", saved.tag)
                assertEquals("City", saved.city)
                assertEquals(1.0, saved.lat ?: 0.0, 0.0)
                assertTrue(index.allFaces().isEmpty())
                assertTrue(index.personNames().isEmpty())
                assertTrue(index.ignoredFaces().isEmpty())
                assertTrue(index.pinnedCovers().isEmpty())
                assertFalse(index.personCache().valid)

                val newIgnored = face("new-0.jpg", "ignored", 2)
                // Even with the old embedding, different crop content must not inherit the name.
                val replacement = face("new-1.jpg", "different image content", 0)
                val newNamed = face("new-2.jpg", "named", 1)
                index.saveScan(a, saved.city, "", saved.lat, saved.lon, listOf(newIgnored, replacement, newNamed))
                assertEquals(mapOf((a to 2) to "Named"), index.personNames())
                assertEquals(setOf(a to 2), index.pinnedCovers())
                assertEquals(setOf(a to 0), index.ignoredFaces())
                assertEquals(listOf((a to 0) to (a to 2)), index.mustLinks())
                assertTrue(index.cannotLinks().isEmpty())
                assertFalse(File(oldNamed.crop).exists())
                assertTrue(File(newNamed.crop).exists())

                // Exact crop + vector agreement is necessary, but ambiguous duplicates aren't enough.
                val duplicate = face("new-b0.jpg", "other", 3)
                index.saveScan(b, null, "", null, null, listOf(duplicate, duplicate))
                assertTrue(index.cannotLinks().isEmpty())
                assertTrue(index.scanState().values.all { it.scanned })
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun cacheInvalidatedOnDeletionButPartialVisibilityDoesNotPrune() = runBlocking {
        val (root, context) = tempIndexContext()
        val a = "content://test/photo/1"
        val b = "content://test/photo/2"
        val feature = IndexedFace(FloatArray(128).also { it[0] = 1f }, "", 500, 0.8f, true)
        try {
            LocalPhotoSearchIndex(context).use { index ->
                index.reconcile(listOf(photo(a), photo(b)))
                for (uri in listOf(a, b)) index.saveScan(uri, null, "", null, null, listOf(feature))
                val writes = listOf(Triple(a, 0, 7), Triple(b, 0, 7))
                assertTrue(index.savePersonPass(index.personCache().revision, writes, emptySet(), emptyList(), emptyList()))
                val valid = index.personCache()
                assertTrue(valid.valid)
                index.saveCity(a, "City")
                index.finishTagReview(a, "Food")
                index.reconcile(listOf(photo(a)), pruneMissing = false)
                assertEquals(valid, index.personCache())
                assertEquals(setOf(a, b), index.scanState().keys)

                index.reconcile(listOf(photo(a)), pruneMissing = true)
                assertFalse(index.personCache().valid)
                assertEquals(7, index.allFaces().single().person) // positive ids alone don't prove cache validity
                assertFalse(index.savePersonPass(valid.revision, writes, emptySet(), emptyList(), emptyList()))
                assertEquals(setOf(a), index.scanState().keys)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun photo(uri: String) = MediaItem(uri, "photo.jpg", 1L, 1L, "image")

    private fun SQLiteDatabase.emulateLegacyVersion(oldVersion: Int) {
        val triggers = rawQuery("SELECT name FROM sqlite_master WHERE type = 'trigger' AND name LIKE 'invalidate_%'", null)
            .use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
        for (name in triggers) execSQL("DROP TRIGGER $name")
        val tables = rawQuery("SELECT name FROM sqlite_master WHERE type = 'table' AND name LIKE 'old_%'", null)
            .use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
        for (name in tables + "person_cache") execSQL("DROP TABLE $name")
        version = oldVersion
    }

    private fun tempIndexContext(): Pair<File, Context> {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val root = kotlin.io.path.createTempDirectory(target.cacheDir.toPath(), "face-migration-").toFile()
        val context = object : ContextWrapper(target) {
            override fun getApplicationContext(): Context = this
            override fun getDatabasePath(name: String): File = File(root, name)
            override fun getFilesDir(): File = root
            override fun getNoBackupFilesDir(): File = root
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?) =
                SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory)

            override fun openOrCreateDatabase(
                name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?,
            ) = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).path, factory, errorHandler)
        }
        return root to context
    }
}
