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
 * On-device photo analysis. OpenCV detects faces on upright pixels while ML Kit labels the scene.
 * Only admitted subjects are embedded or written to the People index; tags remain a separate output.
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
            if (knownScreenshot) return@withContext PhotoAnalysis(setOf(PhotoTag.Screenshot), emptyList(), meta.gps)
            // Keep the detector inside the lifetime of the upright bitmap. A labeling or detection
            // failure is retryable: don't persist a best guess without running the subject gate.
            coroutineScope {
                val knownArtwork = isNonCameraArtwork(photoName, meta.hasCameraExif)
                val faceTask = if (knownArtwork) null else async { faceIndexer.detectUpright(upright) }
                val scoredLabels = imageLabels(upright)
                val screenshot = !meta.hasCameraExif && scoredLabels.any {
                    it.confidence >= 0.72f && it.text.equals("Screenshot", ignoreCase = true)
                }
                if (screenshot) {
                    faceTask?.cancel()
                    return@coroutineScope PhotoAnalysis(setOf(PhotoTag.Screenshot), emptyList(), meta.gps)
                }

                // Semantic artwork labels apply to each candidate, not as a global veto for
                // a real person standing next to a poster or painting in an EXIF-less photo.
                val detections = faceTask?.await().orEmpty()
                val subjects = if (indexFaces) selectSubjects(upright, detections, scoredLabels, meta.isFrontCamera) else emptySet()
                val indexed = if (subjects.isEmpty()) emptyList() else faceIndexer.indexSubjects(uri, upright, detections, subjects)
                // Keep the tag-only review independent of the admission policy.
                val summaryDetections = if (isNonHumanSubject(scoredLabels)) {
                    if (indexFaces) detections.filterIndexed { i, _ -> i in subjects } else emptyList()
                } else detections
                PhotoAnalysis(
                    tags = classifyPhotoContent(
                        labels = scoredLabels,
                        faces = faceIndexer.summaries(summaryDetections),
                        imgWidth = upright.width,
                        imgHeight = upright.height,
                        isFrontCamera = meta.isFrontCamera,
                        ruleTag = ruleTag,
                        hasCameraExif = meta.hasCameraExif,
                    ),
                    faces = indexed,
                    gps = meta.gps,
                )
            }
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
            imageLabels(crop)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            return@withContext false
        } finally {
            crop.recycle()
        }
        !PersonSubjectPolicy.keepHuman(emptyList(), labels)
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

    private suspend fun selectSubjects(
        image: Bitmap,
        detections: List<OpenCvFaceEngine.Detection>,
        labels: List<ScoredLabel>,
        isFrontCamera: Boolean,
    ): Set<Int> {
        val faces = detections.map { face ->
            val b = face.box
            PersonSubjectPolicy.Face(IntRect(b.left, b.top, b.right, b.bottom), face.yawDeg, face.pitchDeg)
        }
        val selected = PersonSubjectPolicy.select(image.width, image.height, faces, labels, isFrontCamera)
        return buildSet {
            for (i in selected) {
                val local = labelFaceRegion(image, faces[i].box, margin = 0.35f)
                val tight = if (PersonSubjectPolicy.needsTighterCrop(labels, local)) {
                    labelFaceRegion(image, faces[i].box, margin = 0f)
                } else emptyList()
                if (PersonSubjectPolicy.keepHuman(labels, local, tight)) add(i)
            }
        }
    }

    private suspend fun labelFaceRegion(image: Bitmap, box: IntRect, margin: Float): List<ScoredLabel> {
        // Clip in place instead of shifting a square inward, which can favor an adjacent face.
        val dx = (box.width * margin).toInt()
        val dy = (box.height * margin).toInt()
        val left = (box.left - dx).coerceAtLeast(0)
        val top = (box.top - dy).coerceAtLeast(0)
        val right = (box.right + dx).coerceAtMost(image.width)
        val bottom = (box.bottom + dy).coerceAtMost(image.height)
        val crop = Bitmap.createBitmap(image, left, top, right - left, bottom - top)
        try {
            return imageLabels(crop)
        } finally {
            if (crop !== image) crop.recycle()
        }
    }

    private suspend fun imageLabels(bitmap: Bitmap): List<ScoredLabel> = withContext(Dispatchers.IO) {
        val started = System.nanoTime()
        try {
            Tasks.await(labeler.process(InputImage.fromBitmap(bitmap, 0))).map { ScoredLabel(it.text, it.confidence) }
        } finally {
            ScanTiming.record(ScanTiming.LABEL, (System.nanoTime() - started) / 1_000_000L)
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
    }
}
