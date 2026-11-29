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
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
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
        val meta = withContext(Dispatchers.IO) { ScanTiming.measured(ScanTiming.EXIF) { readExif(uri) } }
        val decoded = withContext(Dispatchers.IO) { ScanTiming.measured(ScanTiming.DECODE) { decodeUpright(uri, meta.orientation) } }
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
            // coroutineScope keeps the face pass inside the lifetime of `upright`: the bitmap is
            // only recycled once the child is finished or cancelled, never while it is in use.
            val analysis = coroutineScope {
                // YuNet/SFace is CPU work and the labeler blocks on its own task. Their results are
                // independent, so running them together costs max() instead of the sum. The
                // screenshot shortcut below is the tag-review path (indexFaces = false), which stays
                // serial so a capture never pays for face work it discards.
                // Skip face extraction entirely for known screenshots and non-camera artwork filenames.
                val knownNonPhoto = knownScreenshot || isNonCameraArtwork(photoName, meta.hasCameraExif)
                val faceTask = if (indexFaces && !knownNonPhoto) async(Dispatchers.Default) {
                    faceIndexer.processUpright(uri, upright, indexFaces)
                } else {
                    null
                }
                val scoredLabels = if (knownScreenshot) emptyList() else withContext(Dispatchers.IO) {
                    val image = InputImage.fromBitmap(upright, 0)
                    val started = System.nanoTime()
                    val rawLabels = try {
                        Tasks.await(labeler.process(image))
                    } catch (e: InterruptedException) {
                        throw e
                    } catch (e: Exception) {
                        if (!indexFaces) throw e
                        emptyList() // Content labels are best-effort; they must not block face recognition.
                    } finally {
                        ScanTiming.record(ScanTiming.LABEL, (System.nanoTime() - started) / 1_000_000L)
                    }
                    rawLabels.map { ScoredLabel(it.text, it.confidence) }
                }
                val screenshot = knownScreenshot || (!meta.hasCameraExif && scoredLabels.any {
                    it.confidence >= 0.72f && it.text.equals("Screenshot", ignoreCase = true)
                })
                val nonCameraArtwork = knownNonPhoto || isNonCameraArtwork(photoName, meta.hasCameraExif, scoredLabels)
                if (screenshot) {
                    faceTask?.await()?.indexed?.forEach { face ->
                        if (face.crop.isNotEmpty()) runCatching { java.io.File(face.crop).delete() }
                    }
                    PhotoAnalysis(setOf(PhotoTag.Screenshot), emptyList(), meta.gps)
                } else {
                    // A failed decode/detection is different from a successful scan with no faces.
                    val rawFaceOut = if (nonCameraArtwork) {
                        faceTask?.await()?.indexed?.forEach { face ->
                            if (face.crop.isNotEmpty()) runCatching { java.io.File(face.crop).delete() }
                        }
                        FaceDetectionOutput(emptyList(), emptyList())
                    } else {
                        faceTask?.await() ?: faceIndexer.processUpright(uri, upright, indexFaces)
                    }
                    val suppressFaces = nonCameraArtwork || isNonHumanSubject(scoredLabels)
                    val faceOut = if (suppressFaces) {
                        rawFaceOut.indexed.forEach { face ->
                            if (face.crop.isNotEmpty()) runCatching { java.io.File(face.crop).delete() }
                        }
                        FaceDetectionOutput(emptyList(), emptyList())
                    } else if (hasNonHumanHint(scoredLabels)) {
                        // Mixed photo (real people + a statue/doll/cartoon): photo-level labels cannot
                        // drop just the inanimate face, so inspect each large face crop individually.
                        filterNonHumanFaces(rawFaceOut)
                    } else {
                        rawFaceOut
                    }
                    PhotoAnalysis(
                        tags = classifyPhotoContent(
                            labels = scoredLabels,
                            faces = faceOut.summaries,
                            imgWidth = upright.width,
                            imgHeight = upright.height,
                            isFrontCamera = meta.isFrontCamera,
                            ruleTag = ruleTag,
                            hasCameraExif = meta.hasCameraExif,
                            screenCaptureHint = false,
                        ),
                        faces = faceOut.indexed,
                        gps = meta.gps,
                    )
                }
            }
            analysis
        } finally {
            upright.recycle()
        }
    }

    /**
     * Checks a single stored face crop to detect museum statues, paintings, pottery, dolls, or
     * sketches that were erroneously detected as faces. Best-effort: returns false on any error.
     */
    suspend fun isNonHumanCrop(cropPath: String): Boolean = withContext(Dispatchers.IO) {
        if (cropPath.isEmpty()) return@withContext false
        val crop = BitmapFactory.decodeFile(cropPath) ?: return@withContext false
        val labels = try {
            runCatching {
                Tasks.await(labeler.process(InputImage.fromBitmap(crop, 0)))
            }.getOrNull()?.map { ScoredLabel(it.text, it.confidence) } ?: return@withContext false
        } finally {
            crop.recycle()
        }
        isNonHumanFaceCrop(labels)
    }

    /**
     * Checks up to 3 representative crops of a clustered "person" to detect inanimate false-positive
     * albums (e.g. a cartoon statue / doll that appeared in several photos alongside real people).
     * Requires at least 2 crops strongly labeled non-human with zero competing human labels.
     */
    suspend fun isNonHumanCropCluster(cropPaths: List<String>): Boolean = withContext(Dispatchers.IO) {
        val sample = cropPaths.filter { it.isNotEmpty() }.take(3)
        if (sample.size < 2) return@withContext false
        var nonHumanHits = 0
        for (path in sample) {
            if (isNonHumanCrop(path)) {
                nonHumanHits++
            } else {
                // Any single crop with human or ambiguous signal immediately keeps the cluster.
                return@withContext false
            }
        }
        nonHumanHits >= 2
    }

    /**
     * Drops individual inanimate faces (statue / doll / cartoon) from a mixed photo by labeling each
     * large stored face crop. Only invoked when photo-level labels already hint at a non-human
     * subject, so pure-portrait photos never pay for extra labeling. Best-effort: a labeling failure
     * keeps the face rather than losing a real person.
     */
    private suspend fun filterNonHumanFaces(out: FaceDetectionOutput): FaceDetectionOutput {
        if (out.indexed.isEmpty()) return out
        val kept = withContext(Dispatchers.IO) {
            out.indexed.filter { face ->
                if (face.area < MIN_LABEL_FACE_AREA || face.crop.isEmpty()) return@filter true
                val crop = BitmapFactory.decodeFile(face.crop) ?: return@filter true
                try {
                    val labels = runCatching {
                        Tasks.await(labeler.process(InputImage.fromBitmap(crop, 0)))
                    }.getOrNull() ?: return@filter true
                    val nonHuman = isNonHumanFaceCrop(labels.map { ScoredLabel(it.text, it.confidence) })
                    if (nonHuman) runCatching { java.io.File(face.crop).delete() }
                    !nonHuman
                } finally {
                    crop.recycle()
                }
            }
        }
        return if (kept.size == out.indexed.size) out else out.copy(indexed = kept)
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

    /**
     * Decodes to at most [MAX_DECODE_SIDE] pixels, EXIF-upright.
     *
     * ImageDecoder goes first: it subsamples in the compressed domain and applies the container's
     * own orientation inside the same pass. BitmapFactory needs the opposite order — decode, then a
     * full-size rotate copy, then a separate scale copy — and those two extra large allocations
     * were the single biggest cost of a gallery scan.
     */
    private fun decodeUpright(uri: Uri, orientation: Int): DecodedPhoto? =
        decodeImageDecoder(uri) ?: decodeBitmapFactory(uri, orientation)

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
        // Inspect medium and larger detected faces in photos that carry a museum/statue/artwork hint.
        const val MIN_LABEL_FACE_AREA = 900
    }
}
