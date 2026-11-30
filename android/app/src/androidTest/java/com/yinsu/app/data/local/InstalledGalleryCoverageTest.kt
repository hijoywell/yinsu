package com.yinsu.app.data.local

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in device audit of the completed scan, reporting only counts, never photos or embeddings. */
@RunWith(AndroidJUnit4::class)
class InstalledGalleryCoverageTest {
    @Test
    fun grantedPhotosWereScannedAndSamePhotoFacesHaveDifferentAssignments() = runBlocking {
        assumeTrue("Run only after a full gallery scan", InstrumentationRegistry.getArguments()
            .getString("yinsuOnDeviceCoverage") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES
            else Manifest.permission.READ_EXTERNAL_STORAGE
        assertEquals(PackageManager.PERMISSION_GRANTED, context.checkSelfPermission(permission))
        val authorized = LocalMediaStore(context).listImages(requireComplete = true).mapTo(HashSet()) { it.path }
        assertTrue("Expected a nonempty gallery", authorized.isNotEmpty())
        LocalPhotoSearchIndex(context).use { index ->
            val state = index.scanState()
            val scanned = authorized.count { state[it]?.scanned == true }
            assertEquals("Index/photo inventory mismatch", authorized.size, state.size)
            val sql = """
                SELECT COUNT(*), COUNT(DISTINCT uri), COUNT(DISTINCT person),
                    COALESCE(SUM(CASE WHEN length(embedding) != 512 THEN 1 ELSE 0 END), 0),
                    COALESCE(SUM(CASE WHEN person < 0 THEN 1 ELSE 0 END), 0)
                FROM face
            """.trimIndent()
            val db = index.readableDatabase
            db.rawQuery(sql, null).use { c ->
                assertTrue(c.moveToFirst())
                Log.i("YinsuCoverage", "authorized=${authorized.size} scanned=$scanned " +
                    "faces=${c.getInt(0)} facePhotos=${c.getInt(1)} clusters=${c.getInt(2)} " +
                    "wrongEmbeddingSize=${c.getInt(3)} unassigned=${c.getInt(4)}")
                assertTrue("Expected some faces in the scanned gallery", c.getInt(0) > 0)
                assertEquals("A non-SFace descriptor is present", 0, c.getInt(3))
                assertEquals("Some faces were not assigned", 0, c.getInt(4))
            }
            db.rawQuery("SELECT COUNT(*) FROM (SELECT 1 FROM face GROUP BY uri, person HAVING COUNT(*) > 1)", null).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("Distinct detections in a photo were assigned the same person", 0, c.getInt(0))
            }
            assertEquals("Unreadable or unprocessed gallery photos remain", authorized.size, scanned)
        }
    }
}
