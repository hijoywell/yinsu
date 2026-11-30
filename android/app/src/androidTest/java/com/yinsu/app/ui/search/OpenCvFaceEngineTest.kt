package com.yinsu.app.ui.search

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class OpenCvFaceEngineTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val engine = OpenCvFaceEngine(context)

    @Test
    fun syntheticBlankHasNoFaces() {
        val blank = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }
        try {
            assertTrue(engine.analyze(blank) { true }.isEmpty())
        } finally {
            blank.recycle()
        }
    }

    @Test
    fun publicPortraitCanBeDetectedAlignedAndIndexed() = runBlocking {
        val portrait = publicPortrait()
        var crop: File? = null
        try {
            val face = engine.analyze(portrait).single()
            assertNull(face.encoding)
            assertTrue(face.detection.box.contains(218, 111))
            val indexer = FaceIndexer(context, engine)
            val uri = Uri.parse("content://com.yinsu.app.test/fixtures/opencv-smoke-astronaut")
            val tagOnly = indexer.processUpright(uri, portrait, indexFaces = false)
            assertEquals(1, tagOnly.summaries.size)
            assertTrue(tagOnly.indexed.isEmpty())

            val output = indexer.processUpright(uri, portrait)
            assertEquals(tagOnly.summaries, output.summaries)
            val indexed = output.indexed.single()
            crop = File(indexed.crop)
            assertTrue(crop.isFile && crop.length() > 0L)
            indexed.clothing?.let { assertEquals(ClothingDescriptor.DIM, it.size) }
            val embedding = indexed.embedding
            assertEquals(OpenCvFaceEngine.EMBEDDING_SIZE, embedding.size)
            assertTrue(embedding.all { it.isFinite() })
            assertEquals(1.0, embedding.sumOf { it.toDouble() * it }, 1e-5)
        } finally {
            crop?.delete()
            portrait.recycle()
        }
    }

    @Test
    fun overlappingGroupPassMapsDistinctBoxesToOriginalCoordinates() {
        val portrait = publicPortrait()
        val group = Bitmap.createBitmap(1600, 960, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }
        // The smallest face is ~16 pixels wide at the full-frame 640 px detector input.
        val locations = listOf(Rect(90, 110, 225, 245), Rect(720, 400, 855, 535), Rect(1330, 680, 1394, 744))
        try {
            val canvas = Canvas(group)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            for (dst in locations) canvas.drawBitmap(portrait, Rect(155, 45, 300, 190), dst, paint)
            val result = engine.analyze(group) { true }
            assertEquals("Overlap must not repeat a face", locations.size, result.size)
            for (dst in locations) {
                val face = result.single { dst.contains(it.detection.box.centerX(), it.detection.box.centerY()) }
                assertNotNull(face.encoding)
            }
            // The fixture repeats the same face at separate positions; embedding must disregard that translation.
            val first = checkNotNull(result.first().encoding).embedding
            for (face in result.drop(1)) {
                val other = checkNotNull(face.encoding).embedding
                val cosine = first.indices.sumOf { first[it].toDouble() * other[it] }
                assertTrue("Cosine for the same face: $cosine", cosine > 0.75)
            }
        } finally {
            group.recycle()
            portrait.recycle()
        }
    }

    private fun publicPortrait(): Bitmap = instrumentation.context.assets.open("opencv_smoke_astronaut.png").use {
        checkNotNull(BitmapFactory.decodeStream(it))
    }
}
