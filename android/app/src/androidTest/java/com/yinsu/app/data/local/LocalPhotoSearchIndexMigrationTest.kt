package com.yinsu.app.data.local

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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
        val uri = "content://test/photos/1"
        val faceUri = "content://test/photos/2"
        try {
            LocalPhotoSearchIndex(context).use { index ->
                index.writableDatabase.apply {
                    execSQL("INSERT INTO photo(uri,name,city,tag,scanned,lat,lon) VALUES (?, 'one.jpg', 'City', 'Group', 1, 55.0, 37.0)", arrayOf(uri))
                    execSQL("INSERT INTO photo(uri,name) VALUES (?, 'two.jpg')", arrayOf(faceUri))
                    execSQL("INSERT INTO face(uri,idx,embedding,person) VALUES (?, 0, zeroblob(2048), 1)", arrayOf(uri))
                    execSQL("INSERT INTO person_cover(uri,idx) VALUES (?, 0)", arrayOf(uri))
                    version = 15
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
}
