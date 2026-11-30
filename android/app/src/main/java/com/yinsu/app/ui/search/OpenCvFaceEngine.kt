package com.yinsu.app.ui.search

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import dagger.hilt.android.qualifiers.ApplicationContext
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import org.opencv.objdetect.FaceDetectorYN
import org.opencv.objdetect.FaceRecognizerSF
import java.io.File
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** YuNet and SFace inference is entirely local and accepts only EXIF-upright images. */
@Singleton
internal class OpenCvFaceEngine @Inject constructor(@ApplicationContext private val context: Context) {
    data class Detection internal constructor(
        val box: Rect,
        val confidence: Float,
        // Geometric proxies from the five landmarks, not calibrated head Euler angles.
        val yawDeg: Float,
        val pitchDeg: Float,
        internal val row: FloatArray,
    )

    data class Encoding(val embedding: FloatArray, val sharpness: Float)
    data class Face(val detection: Detection, val encoding: Encoding?)

    // Each OpenCV DNN wrapper mutates input size and network state during inference, so we keep a
    // small pool of independent workers instead of serializing the whole prefetch pipeline behind
    // one global lock. YuNet is only ~230 KB; SFace is created lazily only when a worker encodes.
    private class Worker(
        private val yunetPath: String,
        private val sfacePath: () -> String,
    ) {
        val detector: FaceDetectorYN by lazy {
            FaceDetectorYN.create(yunetPath, "", Size(320.0, 320.0), HINT_SCORE, 0.3f, 5000)
        }
        val recognizer: FaceRecognizerSF by lazy {
            FaceRecognizerSF.create(sfacePath(), "")
        }
    }

    private val nativeReady by lazy {
        check(OpenCVLoader.initLocal()) { "Unable to load the bundled OpenCV runtime" }
        Core.setNumThreads(2)
    }
    private val yunetModelPath by lazy { modelFile(YUNET_MODEL, YUNET_SHA) }
    private val sfaceModelPath by lazy { modelFile(SFACE_MODEL, SFACE_SHA) }
    private val workers by lazy {
        nativeReady
        ArrayBlockingQueue<Worker>(WORKER_COUNT).apply {
            repeat(WORKER_COUNT) { add(Worker(yunetModelPath) { sfaceModelPath }) }
        }
    }

    /** A completed call with no faces means detection ran successfully; native/model failures throw. */
    fun analyze(
        bitmap: Bitmap,
        checkActive: () -> Unit = {},
        shouldEncode: (Detection) -> Boolean = { false },
    ): List<Face> = withWorker(checkActive) { worker ->
        withBgr(bitmap) { image ->
            ScanTiming.measured(ScanTiming.DETECT) { detect(worker.detector, image, checkActive) }.map { face ->
                checkActive()
                Face(face, if (shouldEncode(face)) encodeMeasured(worker, image, face) else null)
            }
        }
    }

    /** Encode only admitted subjects, reusing the detector's landmarks without another detection. */
    fun encodeDetections(bitmap: Bitmap, detections: List<Detection>, checkActive: () -> Unit): List<Face> {
        if (detections.isEmpty()) return emptyList()
        return withWorker(checkActive) { worker ->
            withBgr(bitmap) { image ->
                detections.map { face ->
                    checkActive()
                    Face(face, encodeMeasured(worker, image, face))
                }
            }
        }
    }

    private fun encodeMeasured(worker: Worker, image: Mat, face: Detection): Encoding =
        ScanTiming.measured(ScanTiming.ENCODE) { encode(worker.recognizer, image, face) }

    private fun <T> withWorker(checkActive: () -> Unit, block: (Worker) -> T): T {
        checkActive()
        val worker = try {
            workers.take()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        }
        return try {
            checkActive()
            block(worker)
        } catch (failure: LinkageError) {
            throw IllegalStateException("OpenCV face runtime or JNI bindings unavailable", failure)
        } finally {
            // We own exactly one slot; nonblocking return stays safe even on interruption.
            check(workers.offer(worker))
        }
    }

    private fun <T> withBgr(bitmap: Bitmap, block: (Mat) -> T): T {
        val rgba = Mat()
        val bgr = Mat()
        // Android's bitmapToMat supports software ARGB_8888/RGB_565, not hardware bitmaps.
        var software: Bitmap? = null
        try {
            software = if (bitmap.config == Bitmap.Config.ARGB_8888 || bitmap.config == Bitmap.Config.RGB_565) {
                bitmap
            } else {
                requireNotNull(bitmap.copy(Bitmap.Config.ARGB_8888, false)) { "Cannot read face input bitmap" }
            }
            Utils.bitmapToMat(software, rgba)
            Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)
            rgba.release()
            return block(bgr)
        } finally {
            bgr.release()
            rgba.release()
            if (software !== bitmap) software?.recycle()
        }
    }

    private fun detect(detector: FaceDetectorYN, image: Mat, checkActive: () -> Unit): List<Detection> {
        val full = Rect(0, 0, image.cols(), image.rows())
        val fullPass = detectRegion(detector, image, full, FULL_INPUT_PX)
        val confirmed = fullPass.filter { it.confidence >= CONFIDENT_SCORE }
        val marginalHints = fullPass.size - confirmed.size
        val found = confirmed.toMutableList()
        // The full frame keeps large faces intact. Overlapping tile passes cost up to four extra
        // detections per photo, so they run only when the full-frame pass shows evidence of small
        // or group faces (a near-miss hint, a small face, or multiple people in frame).
        if (needsTilePasses(
                imageWidth = full.width(),
                imageHeight = full.height(),
                faceMinSides = confirmed.map { min(it.box.width(), it.box.height()) },
                marginalHints = marginalHints,
            )
        ) {
            for ((left, right) in tileSpans(full.width())) {
                for ((top, bottom) in tileSpans(full.height())) {
                    checkActive()
                    found += detectRegion(detector, image, Rect(left, top, right, bottom), TILE_INPUT_PX)
                        .filter { it.confidence >= CONFIDENT_SCORE }
                }
            }
        }
        val survivors = keptDetectionIndices(
            boxes = found.map { PxBox(it.box.left, it.box.top, it.box.right, it.box.bottom) },
            confidences = found.map { it.confidence },
            landmarkRows = found.map { it.row },
            iouLimit = CROSS_PASS_NMS,
            eyeLimit = CROSS_PASS_EYE_LIMIT,
        )
        return survivors.map { found[it] }
    }

    private fun tileSpans(length: Int): List<Pair<Int, Int>> {
        if (length < TILE_TRIGGER_PX) return listOf(0 to length)
        val overlap = (length * 0.12f).roundToInt()
        return listOf(0 to length / 2 + overlap, length / 2 - overlap to length)
    }

    private fun detectRegion(detector: FaceDetectorYN, image: Mat, region: Rect, maxInputPx: Int): List<Detection> {
        val roi = image.submat(region.top, region.bottom, region.left, region.right)
        val resized = Mat()
        val rows = Mat()
        try {
            val scale = min(1.0, maxInputPx.toDouble() / max(roi.cols(), roi.rows()))
            val input = if (scale == 1.0) roi else {
                val size = Size(max(1, (roi.cols() * scale).roundToInt()).toDouble(),
                    max(1, (roi.rows() * scale).roundToInt()).toDouble())
                Imgproc.resize(roi, resized, size, 0.0, 0.0, Imgproc.INTER_AREA)
                resized
            }
            detector.setInputSize(input.size())
            check(detector.detect(input, rows) == 1) { "YuNet did not process the image" }
            if (rows.empty()) return emptyList()
            check(rows.cols() == ROW_SIZE && rows.type() == CvType.CV_32FC1) { "Unexpected YuNet output shape" }
            val sx = roi.cols().toFloat() / input.cols()
            val sy = roi.rows().toFloat() / input.rows()
            return List(rows.rows()) { index ->
                val row = FloatArray(ROW_SIZE)
                check(rows.get(index, 0, row) == ROW_SIZE * Float.SIZE_BYTES) { "Incomplete YuNet output" }
                row
            }.mapNotNull { row -> mapDetection(row, sx, sy, region, image.cols(), image.rows()) }
        } finally {
            rows.release()
            resized.release()
            roi.release()
        }
    }

    private fun mapDetection(row: FloatArray, sx: Float, sy: Float, region: Rect, width: Int, height: Int): Detection? {
        check(row.all { it.isFinite() }) { "Non-finite YuNet output" }
        // YuNet row: x, y, w, h, subject right eye, left eye, nose, right mouth, left mouth, confidence.
        row[0] = row[0] * sx + region.left
        row[1] = row[1] * sy + region.top
        row[2] *= sx
        row[3] *= sy
        for (i in 4 until 14 step 2) {
            row[i] = row[i] * sx + region.left
            row[i + 1] = row[i + 1] * sy + region.top
        }
        val x = row[0]
        val y = row[1]
        val right = x + row[2]
        val bottom = y + row[3]
        // The overlap covers these seam-crossing detections in the neighboring tile or full pass.
        if ((region.left > 0 && x <= region.left + 1) || (region.right < width && right >= region.right - 1) ||
            (region.top > 0 && y <= region.top + 1) || (region.bottom < height && bottom >= region.bottom - 1)
        ) return null
        val box = Rect(floor(x).toInt().coerceIn(0, width), floor(y).toInt().coerceIn(0, height),
            ceil(right).toInt().coerceIn(0, width), ceil(bottom).toInt().coerceIn(0, height))
        if (min(box.width(), box.height()) < MIN_DETECTION_PX) return null
        val ex = row[6] - row[4]
        val ey = row[7] - row[5]
        val distance = hypot(ex, ey)
        if (distance < 2f) return null
        val axisX = ex / distance
        val axisY = ey / distance
        val eyeX = (row[4] + row[6]) * 0.5f
        val eyeY = (row[5] + row[7]) * 0.5f
        val noseX = row[8] - eyeX
        val noseY = row[9] - eyeY
        val mouthX = (row[10] + row[12]) * 0.5f - eyeX
        val mouthY = (row[11] + row[13]) * 0.5f - eyeY
        val mouthBelowEyes = mouthY * axisX - mouthX * axisY
        if (mouthBelowEyes < 2f) return null
        val yaw = ((noseX * axisX + noseY * axisY) / distance * 100f).coerceIn(-90f, 90f)
        val noseFraction = (noseY * axisX - noseX * axisY) / mouthBelowEyes
        val pitch = ((noseFraction - 0.50f) * 120f).coerceIn(-90f, 90f)
        return Detection(box, row[14], yaw, pitch, row)
    }

    private fun encode(recognizer: FaceRecognizerSF, bgr: Mat, face: Detection): Encoding {
        val row = Mat(1, ROW_SIZE, CvType.CV_32FC1)
        val aligned = Mat()
        val flipped = Mat()
        val features = Mat()
        val flippedFeatures = Mat()
        try {
            check(row.put(0, 0, face.row) == ROW_SIZE * Float.SIZE_BYTES)
            recognizer.alignCrop(bgr, row, aligned)
            check(aligned.cols() == 112 && aligned.rows() == 112) { "Unexpected SFace alignment output" }
            val originalEmbedding = extractUnitEmbedding(recognizer, aligned, features)
            // Horizontal flip TTA reduces pose/lighting asymmetry noise on angled and half-lit faces.
            Core.flip(aligned, flipped, 1)
            val flippedEmbedding = extractUnitEmbedding(recognizer, flipped, flippedFeatures)
            val combined = combineFlipEmbeddings(originalEmbedding, flippedEmbedding)
            return Encoding(combined, sharpness(aligned))
        } finally {
            flippedFeatures.release()
            features.release()
            flipped.release()
            aligned.release()
            row.release()
        }
    }

    private fun extractUnitEmbedding(recognizer: FaceRecognizerSF, aligned: Mat, features: Mat): FloatArray {
        recognizer.feature(aligned, features)
        check(features.total() == EMBEDDING_SIZE.toLong() && features.type() == CvType.CV_32FC1) {
            "Unexpected SFace embedding shape"
        }
        val embedding = FloatArray(EMBEDDING_SIZE)
        check(features.get(0, 0, embedding) == EMBEDDING_SIZE * Float.SIZE_BYTES) { "Incomplete SFace output" }
        val norm = sqrt(embedding.sumOf { it.toDouble() * it })
        check(norm.isFinite() && norm > 0.0) { "Invalid SFace embedding" }
        for (i in embedding.indices) embedding[i] = (embedding[i] / norm).toFloat()
        return embedding
    }

    private fun sharpness(aligned: Mat): Float {
        val gray = Mat()
        val laplacian = Mat()
        val mean = MatOfDouble()
        val stddev = MatOfDouble()
        try {
            Imgproc.cvtColor(aligned, gray, Imgproc.COLOR_BGR2GRAY)
            Imgproc.Laplacian(gray, laplacian, CvType.CV_32F)
            Core.meanStdDev(laplacian, mean, stddev)
            val deviation = stddev.toArray().single()
            return (deviation * deviation).toFloat()
        } finally {
            stddev.release()
            mean.release()
            laplacian.release()
            gray.release()
        }
    }

    private fun modelFile(name: String, sha256: String): String {
        // readNet requires a local path. The no-backup directory contains only verified public weights.
        val dir = File(context.noBackupFilesDir, "opencv_face_models")
        check(dir.isDirectory || dir.mkdirs()) { "Cannot create the OpenCV model directory" }
        val out = File(dir, name)
        if (out.isFile && out.inputStream().use { hash(it) } == sha256) return out.absolutePath
        val temp = File.createTempFile(name, ".tmp", dir)
        try {
            context.assets.open("face_models/$name").use { source ->
                check(temp.outputStream().use { hash(source, it) } == sha256) { "Bundled model failed verification: $name" }
            }
            check(temp.renameTo(out)) { "Cannot stage OpenCV model: $name" }
            return out.absolutePath
        } finally {
            temp.delete()
        }
    }

    private fun hash(input: InputStream, output: java.io.OutputStream? = null): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val stream = DigestInputStream(input, digest)
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            output?.write(buffer, 0, count)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val EMBEDDING_SIZE = 128
        private const val WORKER_COUNT = 2
        private const val ROW_SIZE = 15
        private const val FULL_INPUT_PX = 640
        private const val TILE_TRIGGER_PX = 900
        private const val TILE_INPUT_PX = 832
        private const val CROSS_PASS_NMS = 0.35f
        private const val CROSS_PASS_EYE_LIMIT = 0.6f
        private const val MIN_DETECTION_PX = 20
        private const val CONFIDENT_SCORE = 0.80f
        private const val HINT_SCORE = 0.55f
        private const val YUNET_MODEL = "face_detection_yunet_2023mar.onnx"
        private const val SFACE_MODEL = "face_recognition_sface_2021dec.onnx"
        private const val YUNET_SHA = "8f2383e4dd3cfbb4553ea8718107fc0423210dc964f9f4280604804ed2552fa4"
        private const val SFACE_SHA = "0ba9fbfa01b5270c96627c4ef784da859931e02f04419c829e83484087c34e79"
    }
}

/**
 * Decides whether overlapping 2x2 tile passes are worth running for a photo.
 *
 * Tile passes cost up to four extra YuNet inferences, so they only run when the full-frame pass
 * indicates there may be small/group faces to recover: a marginal near-miss hint, multiple faces
 * already in frame, or a face close to the full-frame resolution limit.
 */
internal fun needsTilePasses(
    imageWidth: Int,
    imageHeight: Int,
    faceMinSides: List<Int>,
    marginalHints: Int,
    triggerPx: Int = 900,
    smallFacePx: Int = 72,
): Boolean {
    if (maxOf(imageWidth, imageHeight) < triggerPx) return false
    if (marginalHints > 0) return true
    if (faceMinSides.isEmpty()) return false
    if (faceMinSides.size >= 2) return true
    return faceMinSides.min() < smallFacePx
}

/**
 * Averages L2-normalized original and horizontally flipped face embeddings and re-normalizes.
 * Falls back to [original] if the sum cancels out (antipodal / degenerate input).
 */
internal fun combineFlipEmbeddings(original: FloatArray, flipped: FloatArray): FloatArray {
    require(original.size == flipped.size) { "Mismatched embedding dimensions" }
    val out = FloatArray(original.size)
    var squares = 0.0
    for (i in out.indices) {
        val sum = original[i] + flipped[i]
        out[i] = sum
        squares += sum.toDouble() * sum
    }
    val norm = sqrt(squares)
    if (!norm.isFinite() || norm <= 1e-6) return original.copyOf()
    for (i in out.indices) out[i] = (out[i] / norm).toFloat()
    return out
}
