package com.yinsu.app.ui.search

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

internal data class PhotoAnalysis(
    val tags: Set<PhotoTag>,
    val faces: List<IndexedFace>,
    val gps: Pair<Double, Double>?,
)

private data class ExifMetadata(
    val orientation: Int = ExifInterface.ORIENTATION_NORMAL,
    val gps: Pair<Double, Double>? = null,
    val isFrontCamera: Boolean = false,
    val hasCameraExif: Boolean = false,
)

private data class DecodedPhoto(
    val bitmap: Bitmap,
    val origWidth: Int,
    val origHeight: Int,
)

/**
 * On-device photo analysis. ML Kit labels content and OpenCV detects faces on upright pixels.
 * Screenshot labels are independent of people indexing: a saved photo or video-call capture may
 * contain a usable face even though it should not be categorized as a selfie/group shot.
 */
@Singleton
internal class PhotoContentTagger @Inject constructor(
    @ApplicationContext private val context: Context,
    private val faceIndexer: FaceIndexer,
) {
    private val labeler by lazy { ImageLabeling.getClient(ImageLabelerOptions.DEFAULT_OPTIONS) }
    private val screenDims by lazy {
        val dm = context.resources.displayMetrics
        dm.widthPixels to dm.heightPixels
    }

    suspend fun analyze(
        uri: Uri,
        photoName: String = "",
        ruleTag: PhotoTag? = null,
        indexFaces: Boolean = true,
    ): PhotoAnalysis = withContext(Dispatchers.Default) {
        val meta = withContext(Dispatchers.IO) { readExif(uri) }
        val decoded = withContext(Dispatchers.IO) { decodeUpright(uri, meta.orientation) }
            ?: error("Could not decode photo")
        val upright = decoded.bitmap
        try {
            val screenCaptureHint = isScreenCapture(
                name = photoName,
                width = decoded.origWidth,
                height = decoded.origHeight,
                hasCameraExif = meta.hasCameraExif,
                screenW = screenDims.first,
                screenH = screenDims.second,
            )
            val knownScreenshot = ruleTag == PhotoTag.Screenshot || screenCaptureHint
            val scoredLabels = if (knownScreenshot) emptyList() else withContext(Dispatchers.IO) {
                val image = InputImage.fromBitmap(upright, 0)
                val rawLabels = try {
                    Tasks.await(labeler.process(image))
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    if (!indexFaces) throw e
                    emptyList() // Content labels are best-effort; they must not block face recognition.
                }
                rawLabels.map { ScoredLabel(it.text, it.confidence) }
            }
            val screenshot = knownScreenshot || (!meta.hasCameraExif && scoredLabels.any {
                it.confidence >= 0.72f && it.text.equals("Screenshot", ignoreCase = true)
            })
            if (screenshot && !indexFaces) {
                return@withContext PhotoAnalysis(setOf(PhotoTag.Screenshot), emptyList(), meta.gps)
            }
            // A failed decode/detection is different from a successful scan with no faces.
            val faceOut = faceIndexer.processUpright(uri, upright, indexFaces)
            if (screenshot) {
                return@withContext PhotoAnalysis(setOf(PhotoTag.Screenshot), faceOut.indexed, meta.gps)
            }
            val tags = classifyPhotoContent(
                labels = scoredLabels,
                faces = faceOut.summaries,
                imgWidth = upright.width,
                imgHeight = upright.height,
                isFrontCamera = meta.isFrontCamera,
                ruleTag = ruleTag,
                hasCameraExif = meta.hasCameraExif,
                screenCaptureHint = false,
            )
            PhotoAnalysis(tags = tags, faces = faceOut.indexed, gps = meta.gps)
        } finally {
            upright.recycle()
        }
    }

    private fun readExif(uri: Uri): ExifMetadata = runCatching {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val exif = ExifInterface(input)
            val orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            val coords = FloatArray(2)
            val gps = if (exif.getLatLong(coords)) coords[0].toDouble() to coords[1].toDouble() else null
            val lens = exif.getAttribute("LensModel").orEmpty()
            val isFront = lens.contains("front", ignoreCase = true)
            val hasCameraExif = !exif.getAttribute(ExifInterface.TAG_MAKE).isNullOrBlank() ||
                !exif.getAttribute(ExifInterface.TAG_MODEL).isNullOrBlank()
            ExifMetadata(orientation = orientation, gps = gps, isFrontCamera = isFront, hasCameraExif = hasCameraExif)
        }
    }.getOrNull() ?: ExifMetadata()

    private fun decodeUpright(uri: Uri, orientation: Int): DecodedPhoto? =
        decodeBitmapFactory(uri, orientation) ?: decodeImageDecoder(uri)

    private fun decodeImageDecoder(uri: Uri): DecodedPhoto? {
        if (Build.VERSION.SDK_INT < 28) return null
        return runCatching {
            var width = 0
            var height = 0
            // ImageDecoder applies the image container's own orientation before returning pixels.
            val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
                width = info.size.width
                height = info.size.height
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val (w, h) = decodeSize(width, height)
                decoder.setTargetSize(w, h)
            }
            DecodedPhoto(bitmap, width, height)
        }.getOrNull()
    }

    private fun decodeBitmapFactory(uri: Uri, orientation: Int): DecodedPhoto? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_DECODE_SIDE) sample *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val raw = context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, options)
        } ?: return null
        val upright = applyExifOrientation(raw, orientation)
        val (w, h) = decodeSize(upright.width, upright.height)
        val scaled = Bitmap.createScaledBitmap(upright, w, h, true)
        if (scaled !== upright) upright.recycle()
        DecodedPhoto(scaled, bounds.outWidth, bounds.outHeight)
    }.getOrNull()

    private fun decodeSize(width: Int, height: Int): Pair<Int, Int> {
        val side = maxOf(width, height)
        if (side <= MAX_DECODE_SIDE) return width to height
        return (width.toLong() * MAX_DECODE_SIDE / side).toInt().coerceAtLeast(1) to
            (height.toLong() * MAX_DECODE_SIDE / side).toInt().coerceAtLeast(1)
    }

    private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            else -> return bitmap
        }
        val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (rotated !== bitmap) bitmap.recycle()
        return rotated
    }

    private companion object {
        const val MAX_DECODE_SIDE = 1600
    }
}
