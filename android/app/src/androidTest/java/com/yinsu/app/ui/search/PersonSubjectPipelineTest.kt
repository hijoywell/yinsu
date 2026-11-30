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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Public photographs + composited controls. Does not query or change the device's MediaStore. */
@RunWith(AndroidJUnit4::class)
class PersonSubjectPipelineTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val engine = OpenCvFaceEngine(context)
    private val tagger = PhotoContentTagger(context, FaceIndexer(context, engine))

    @Test fun foregroundPortraitsAndBackgroundFacesGoDownDifferentPaths() = runBlocking {
        val portrait = fixture("opencv_smoke_astronaut.png")
        val background = bitmap(1600, 960)
        val pair = bitmap(1600, 960)
        try {
            drawPortrait(Canvas(background), portrait, Rect(1300, 605, 1450, 755))
            assertEquals("The background fixture must have a detectable face", 1, engine.analyze(background).size)
            assertTrue(analyze(background).isEmpty())

            val canvas = Canvas(pair)
            drawPortrait(canvas, portrait, Rect(475, 200, 735, 460))
            drawPortrait(canvas, portrait, Rect(800, 200, 1060, 460))
            drawPortrait(canvas, portrait, Rect(1300, 605, 1450, 755))
            assertEquals("The group fixture must expose all three boxes to the subject policy", 3, engine.analyze(pair).size)
            val group = analyze(pair)
            assertEquals("Keep both intended subjects and not the background face", 2, group.size)
            val reference = analyze(portrait).single()
            val people = FaceClusters.clusterSFace(listOf(
                ClusterFace("original", 0, reference.embedding),
                ClusterFace("another-photo", 0, group.first().embedding),
            ))
            assertEquals("The same face in separate photos should resolve to one identity", 1, people.personCount)
        } finally {
            portrait.recycle()
            background.recycle()
            pair.recycle()
        }
    }

    @Test fun statueIsRejectedAloneAndDoesNotSuppressTheRealPersonInAMixedFrame() = runBlocking {
        val portrait = fixture("opencv_smoke_astronaut.png")
        val statue = fixture("met_marble_augustus.jpg")
        val mixed = bitmap(1100, 720)
        try {
            assertEquals("The sculpture must look enough like a face to fool the detector", 1, engine.analyze(statue).size)
            assertTrue("Inanimate face must not enter the index", analyze(statue).isEmpty())
            val canvas = Canvas(mixed)
            drawPortrait(canvas, portrait, Rect(220, 168, 524, 472))
            canvas.drawBitmap(statue, Rect(34, 102, 433, 510), Rect(564, 168, 846, 472), Paint(Paint.FILTER_BITMAP_FLAG))
            assertEquals(2, engine.analyze(mixed).size)
            val kept = analyze(mixed).single()
            val reference = analyze(portrait).single()
            assertTrue("The surviving person must be the real portrait, not the sculpture",
                FaceClusters.cosine(kept.embedding, reference.embedding) > 0.75f)
        } finally {
            portrait.recycle()
            statue.recycle()
            mixed.recycle()
        }
    }

    private fun drawPortrait(canvas: Canvas, portrait: Bitmap, destination: Rect) {
        canvas.drawBitmap(portrait, Rect(155, 45, 300, 190), destination, Paint(Paint.FILTER_BITMAP_FLAG))
    }

    private fun bitmap(width: Int, height: Int) = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
        eraseColor(Color.rgb(135, 150, 155))
    }

    private fun fixture(name: String): Bitmap = instrumentation.context.assets.open(name).use {
        checkNotNull(BitmapFactory.decodeStream(it))
    }

    private suspend fun analyze(image: Bitmap): List<IndexedFace> {
        val file = File.createTempFile("subject_fixture_", ".jpg", context.cacheDir)
        try {
            file.outputStream().use { check(image.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
            val result = tagger.analyze(Uri.fromFile(file), file.name)
            for (face in result.faces) {
                val crop = File(face.crop)
                assertTrue("An admitted face must have a portrait crop", crop.isFile)
                assertEquals(OpenCvFaceEngine.EMBEDDING_SIZE, face.embedding.size)
                crop.delete()
            }
            return result.faces
        } finally {
            file.delete()
        }
    }
}
