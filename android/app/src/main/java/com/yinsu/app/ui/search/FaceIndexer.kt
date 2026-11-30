package com.yinsu.app.ui.search

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.min

internal data class IndexedFace(
    val embedding: FloatArray,
    val crop: String,
    val area: Int,
    val quality: Float,
    val isCore: Boolean,
    val clothing: FloatArray? = null,
)

internal data class FaceDetectionOutput(
    val summaries: List<DetectedFaceSummary>,
    val indexed: List<IndexedFace>,
)

/** Detects faces and optionally creates a locally stored avatar and 128-d SFace embedding. */
@Singleton
internal class FaceIndexer @Inject constructor(
    @ApplicationContext private val context: Context,
    private val engine: OpenCvFaceEngine,
) {
    /** The bitmap must already be EXIF-upright so landmark and crop coordinates agree. */
    suspend fun processUpright(
        uri: Uri,
        uprightBitmap: Bitmap,
        indexFaces: Boolean = true,
    ): FaceDetectionOutput = withContext(Dispatchers.Default) {
        val faces = engine.analyze(uprightBitmap, checkActive = { ensureActive() }) { face ->
            indexFaces && min(face.box.width(), face.box.height()) >= MIN_FACE_PX
        }
        val detections = faces.map { it.detection }
        FaceDetectionOutput(summaries(detections), saveFaces(uri, uprightBitmap, detections, faces, "") { ensureActive() })
    }

    suspend fun detectUpright(uprightBitmap: Bitmap): List<OpenCvFaceEngine.Detection> = withContext(Dispatchers.Default) {
        engine.analyze(uprightBitmap, checkActive = { ensureActive() }).map { it.detection }
    }

    fun summaries(detections: List<OpenCvFaceEngine.Detection>): List<DetectedFaceSummary> = detections.map { face ->
        DetectedFaceSummary(face.box.width(), face.box.height(), face.yawDeg, face.pitchDeg)
    }

    suspend fun indexSubjects(
        uri: Uri,
        uprightBitmap: Bitmap,
        detections: List<OpenCvFaceEngine.Detection>,
        admitted: Set<Int>,
    ): List<IndexedFace> = withContext(Dispatchers.Default) {
        val selected = detections.filterIndexed { index, _ -> index in admitted }
        val encoded = engine.encodeDetections(uprightBitmap, selected) { ensureActive() }
        // Do not overwrite files referenced by the legacy index while the new policy rescans.
        saveFaces(uri, uprightBitmap, detections, encoded, "_subject") { ensureActive() }
    }

    private fun saveFaces(
        uri: Uri,
        uprightBitmap: Bitmap,
        detections: List<OpenCvFaceEngine.Detection>,
        faces: List<OpenCvFaceEngine.Face>,
        cropSuffix: String,
        checkActive: () -> Unit,
    ): List<IndexedFace> {
        if (faces.none { it.encoding != null }) return emptyList()
        val cropDir = File(context.filesDir, "face_crops")
        check(cropDir.isDirectory || cropDir.mkdirs()) { "Cannot create face crop directory" }
        val uriKey = sha256Prefix(uri.toString()) + cropSuffix
        val allFaceRects = detections.map { face ->
            IntRect(face.box.left, face.box.top, face.box.right, face.box.bottom)
        }
        val indexed = mutableListOf<IndexedFace>()
        for ((face, encoding) in faces) {
            checkActive()
            if (encoding == null) continue
            val box = face.box
            val minSide = min(box.width(), box.height())
            val quality = FaceAligner.qualityScore(
                minFaceSidePx = minSide,
                yawDeg = face.yawDeg,
                pitchDeg = face.pitchDeg,
                sharpness = encoding.sharpness,
                leftEyeOpen = null,
                rightEyeOpen = null,
            )
            val isCore = minSide >= CORE_MIN_FACE_PX && face.confidence >= CORE_MIN_CONFIDENCE &&
                abs(face.yawDeg) <= CORE_MAX_YAW_DEG && abs(face.pitchDeg) <= CORE_MAX_PITCH_DEG &&
                encoding.sharpness >= CORE_MIN_SHARPNESS
            val clothing = extractClothing(uprightBitmap, box, allFaceRects)
            val cropFile = File(cropDir, "${uriKey}_${indexed.size}.jpg")
            ScanTiming.measured(ScanTiming.CROP_IO) { saveSquareAvatar(uprightBitmap, box, cropFile) }
            indexed += IndexedFace(encoding.embedding, cropFile.absolutePath, box.width() * box.height(), quality, isCore, clothing)
        }
        return indexed
    }

    private fun extractClothing(bitmap: Bitmap, box: Rect, allFaces: List<IntRect>): FloatArray? {
        val faceRect = IntRect(box.left, box.top, box.right, box.bottom)
        val torso = ClothingDescriptor.torsoBounds(faceRect, allFaces, bitmap.width, bitmap.height) ?: return null
        val w = torso.width
        val h = torso.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, torso.left, torso.top, w, h)
        return ClothingDescriptor.extract(pixels, w, h)
    }

    private fun saveSquareAvatar(bitmap: Bitmap, box: Rect, file: File) {
        val bounds = checkNotNull(FaceAligner.squareCropBounds(
            box.left, box.top, box.right, box.bottom,
            bitmap.width, bitmap.height,
            margin = 0.35f,
        )) { "Invalid face crop bounds" }
        val crop = Bitmap.createBitmap(bitmap, bounds[0], bounds[1], bounds[2] - bounds[0], bounds[3] - bounds[1])
        var avatar: Bitmap? = null
        try {
            val scaled = Bitmap.createScaledBitmap(crop, AVATAR_PX, AVATAR_PX, true)
            avatar = scaled
            val temp = File.createTempFile("face_", ".tmp", file.parentFile)
            try {
                temp.outputStream().use { out ->
                    check(scaled.compress(Bitmap.CompressFormat.JPEG, 90, out)) { "Cannot compress face avatar" }
                }
                check(temp.renameTo(file)) { "Cannot save face avatar" }
            } finally {
                temp.delete()
            }
        } finally {
            if (avatar !== crop && avatar !== bitmap) avatar?.recycle()
            if (crop !== bitmap) crop.recycle()
        }
    }

    private fun sha256Prefix(text: String): String = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8)).take(8).joinToString("") { "%02x".format(it) }

    private companion object {
        // Keep small detected group faces as non-core evidence instead of losing their photos.
        const val MIN_FACE_PX = 28
        const val CORE_MIN_FACE_PX = 72
        const val CORE_MIN_CONFIDENCE = 0.85f
        const val CORE_MAX_YAW_DEG = 30f
        const val CORE_MAX_PITCH_DEG = 25f
        const val CORE_MIN_SHARPNESS = 45f
        const val AVATAR_PX = 256
    }
}
