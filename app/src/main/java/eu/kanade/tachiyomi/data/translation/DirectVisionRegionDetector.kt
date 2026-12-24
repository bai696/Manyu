package eu.kanade.tachiyomi.data.translation

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal data class DetectedBox(
    val id: Int,
    val box: IntArray,
    val kind: String,
    val score: Float,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DetectedBox) return false
        return id == other.id &&
            box.contentEquals(other.box) &&
            kind == other.kind &&
            score == other.score
    }

    override fun hashCode(): Int {
        var result = id
        result = 31 * result + box.contentHashCode()
        result = 31 * result + kind.hashCode()
        result = 31 * result + score.hashCode()
        return result
    }
}

internal data class DetectionResult(
    val regions: List<DetectedBox>,
    val regionSource: String,
)

internal interface RegionDetector {
    val sourceId: String
    fun detect(bitmap: Bitmap, leftToRight: Boolean = false): List<DetectedBox>
    fun close()
}

internal class RtDetrComicDetector(
    context: Context,
) : RegionDetector {
    private val appContext = context.applicationContext
    private val inferLock = Any()

    @Volatile
    private var closed = false

    private val session: OrtSession by lazy {
        val modelFile = ensureModelFile(appContext)
        val env = OrtEnvironment.getEnvironment()
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(2)
            setInterOpNumThreads(1)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
            setMemoryPatternOptimization(false)
        }
        opts.use { env.createSession(modelFile.absolutePath, it) }
    }

    override val sourceId: String = SOURCE_ID

    override fun detect(bitmap: Bitmap, leftToRight: Boolean): List<DetectedBox> {
        if (closed || bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return emptyList()
        }
        val pageW = bitmap.width
        val pageH = bitmap.height
        val slices = DirectVisionRegionDetector.computeTileSlices(pageW, pageH)
        val raw = mutableListOf<DetectedBox>()
        synchronized(inferLock) {
            if (closed) return emptyList()
            val env = OrtEnvironment.getEnvironment()
            val ortSession = session
            for ((y0, y1) in slices) {
                val tileH = y1 - y0
                if (tileH <= 0) continue
                val cropped = if (y0 == 0 && y1 == pageH) {
                    bitmap
                } else {
                    Bitmap.createBitmap(bitmap, 0, y0, pageW, tileH)
                }
                try {
                    val tileRaw = runSingleTile(env, ortSession, cropped, pageW, pageH, y0)
                    raw.addAll(tileRaw)
                } finally {
                    if (cropped !== bitmap) cropped.recycle()
                }
            }
        }
        return DirectVisionRegionDetector.filterAndLimitRegions(
            raw = raw,
            pageW = pageW,
            pageH = pageH,
            maxCount = DirectVisionRegionDetector.MAX_REGIONS,
            leftToRight = leftToRight,
        )
    }

    private fun runSingleTile(
        env: OrtEnvironment,
        ortSession: OrtSession,
        tile: Bitmap,
        pageW: Int,
        pageH: Int,
        offsetY: Int,
    ): List<DetectedBox> {
        val tileW = tile.width
        val tileH = tile.height
        val resized = if (tileW == INPUT_SIZE && tileH == INPUT_SIZE) {
            tile
        } else {
            Bitmap.createScaledBitmap(tile, INPUT_SIZE, INPUT_SIZE, true)
        }
        val inputFloats = FloatArray(3 * INPUT_SIZE * INPUT_SIZE)
        try {
            val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)
            resized.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
            val plane = INPUT_SIZE * INPUT_SIZE
            for (i in 0 until plane) {
                val px = pixels[i]
                inputFloats[i] = ((px ushr 16) and 0xFF) * INV_255
                inputFloats[plane + i] = ((px ushr 8) and 0xFF) * INV_255
                inputFloats[2 * plane + i] = (px and 0xFF) * INV_255
            }
        } finally {
            if (resized !== tile) resized.recycle()
        }

        val imageTensor = OnnxTensor.createTensor(
            env,
            FloatBuffer.wrap(inputFloats),
            longArrayOf(1L, 3L, INPUT_SIZE.toLong(), INPUT_SIZE.toLong()),
        )
        val origSizeTensor = OnnxTensor.createTensor(
            env,
            LongBuffer.wrap(longArrayOf(tileW.toLong(), tileH.toLong())),
            longArrayOf(1L, 2L),
        )
        try {
            val inputs = mapOf(
                "images" to imageTensor,
                "orig_target_sizes" to origSizeTensor,
            )
            ortSession.run(inputs).use { result ->
                val labelsTensor = result.get("labels").orElse(null) as? OnnxTensor ?: return emptyList()
                val boxesTensor = result.get("boxes").orElse(null) as? OnnxTensor ?: return emptyList()
                val scoresTensor = result.get("scores").orElse(null) as? OnnxTensor ?: return emptyList()

                val labelBuf = labelsTensor.longBuffer ?: return emptyList()
                val labels = LongArray(labelBuf.remaining())
                labelBuf.get(labels)

                val boxBuf = boxesTensor.floatBuffer ?: return emptyList()
                val boxes = FloatArray(boxBuf.remaining())
                boxBuf.get(boxes)

                val scoreBuf = scoresTensor.floatBuffer ?: return emptyList()
                val scores = FloatArray(scoreBuf.remaining())
                scoreBuf.get(scores)

                return DirectVisionRegionDetector.selectRawDetections(
                    labels = labels,
                    boxes = boxes,
                    scores = scores,
                    pageW = pageW,
                    pageH = pageH,
                    offsetY = offsetY,
                )
            }
        } finally {
            imageTensor.close()
            origSizeTensor.close()
        }
    }

    override fun close() {
        synchronized(inferLock) {
            if (closed) return
            closed = true
            runCatching { session.close() }
        }
    }

    companion object {
        const val SOURCE_ID = "rtdetr-v4-s-int8"
        private const val ASSET_PATH = "direct-vision/detector-v4-s_int8.onnx"
        private const val CACHE_SUBDIR = "manyu-translation/direct-models"
        private const val CACHE_FILENAME = "detector-v4-s_int8.onnx"
        private const val INPUT_SIZE = 640
        private const val INV_255 = 1f / 255f

        private val copyLock = Any()

        internal fun ensureModelFile(context: Context): File = synchronized(copyLock) {
            val dir = File(context.noBackupFilesDir, CACHE_SUBDIR)
            if (!dir.exists()) dir.mkdirs()
            val target = File(dir, CACHE_FILENAME)
            val expectedSize = runCatching {
                context.assets.openFd(ASSET_PATH).use { it.length }
            }.getOrDefault(-1L)

            if (target.isFile && target.length() > 0L && (expectedSize <= 0L || target.length() == expectedSize)) {
                return target
            }

            val staged = File(dir, "$CACHE_FILENAME.tmp")
            context.assets.open(ASSET_PATH).use { input ->
                staged.outputStream().use { output ->
                    input.copyTo(output, bufferSize = 65_536)
                }
            }
            if (target.exists()) target.delete()
            if (!staged.renameTo(target)) {
                staged.copyTo(target, overwrite = true)
                staged.delete()
            }
            return target
        }
    }
}

internal object DirectVisionRegionDetector {
    private const val TAG = "DirectVisionDetector"

    const val KIND_BUBBLE = "bubble"
    const val KIND_TEXT_BUBBLE = "text_bubble"
    const val KIND_TEXT_FREE = "text_free"

    const val MAX_REGIONS = 60
    const val MIN_SIDE_PX = 8
    const val MIN_AREA_PX = 100
    const val TEXT_SCORE_THRESHOLD = 0.35f
    const val BUBBLE_SCORE_THRESHOLD = 0.38f

    private val detectorLock = Any()
    private var cachedDetector: RegionDetector? = null

    fun detect(context: Context, bitmap: Bitmap, leftToRight: Boolean = false): DetectionResult {
        val detector = getOrCreate(context)
        val regions = detector.detect(bitmap, leftToRight = leftToRight)
        return DetectionResult(regions = regions, regionSource = detector.sourceId)
    }

    fun detectOrNull(context: Context, bitmap: Bitmap, leftToRight: Boolean = false): DetectionResult? = try {
        detect(context, bitmap, leftToRight = leftToRight)
    } catch (e: Throwable) {
        runCatching { Log.w(TAG, "Local region detection failed, falling back to MODEL_BOX", e) }
        null
    }

    private fun getOrCreate(context: Context): RegionDetector = synchronized(detectorLock) {
        cachedDetector ?: RtDetrComicDetector(context.applicationContext).also { cachedDetector = it }
    }

    internal fun computeTileSlices(pageW: Int, pageH: Int): List<Pair<Int, Int>> {
        if (pageW <= 0 || pageH <= 0) return emptyList()
        if (pageH <= (pageW * 2.4f).roundToInt() || pageH <= 1800) {
            return listOf(0 to pageH)
        }
        val tileH = max((pageW * 1.6f).roundToInt(), 1280).coerceAtMost(pageH)
        val overlap = min(240, tileH / 5).coerceAtLeast(64)
        val step = (tileH - overlap).coerceAtLeast(1)
        val slices = mutableListOf<Pair<Int, Int>>()
        var y = 0
        while (y < pageH) {
            val end = min(y + tileH, pageH)
            val start = if (end == pageH && end - y < tileH / 2 && slices.isNotEmpty()) {
                max(0, pageH - tileH)
            } else {
                y
            }
            if (slices.isEmpty() || slices.last().first != start || slices.last().second != end) {
                slices.add(start to end)
            }
            if (end >= pageH) break
            y += step
        }
        return slices
    }

    internal fun selectRawDetections(
        labels: LongArray,
        boxes: FloatArray,
        scores: FloatArray,
        pageW: Int,
        pageH: Int,
        offsetY: Int = 0,
        textThreshold: Float = TEXT_SCORE_THRESHOLD,
        bubbleThreshold: Float = BUBBLE_SCORE_THRESHOLD,
    ): List<DetectedBox> {
        val count = minOf(labels.size, scores.size, boxes.size / 4)
        if (count <= 0 || pageW <= 0 || pageH <= 0) return emptyList()

        val textBoxes = mutableListOf<DetectedBox>()
        val bubbleCandidates = mutableListOf<DetectedBox>()

        for (i in 0 until count) {
            val score = scores[i]
            if (!score.isFinite()) continue
            val labelId = labels[i]
            val kind = when (labelId) {
                0L -> KIND_BUBBLE
                1L -> KIND_TEXT_BUBBLE
                2L -> KIND_TEXT_FREE
                else -> continue
            }
            val threshold = if (kind == KIND_BUBBLE) bubbleThreshold else textThreshold
            if (score < threshold) continue

            val base = i * 4
            val l = boxes[base].roundToInt().coerceIn(0, pageW)
            val t = (boxes[base + 1].roundToInt() + offsetY).coerceIn(0, pageH)
            val r = boxes[base + 2].roundToInt().coerceIn(0, pageW)
            val b = (boxes[base + 3].roundToInt() + offsetY).coerceIn(0, pageH)
            val w = r - l
            val h = b - t
            if (w < MIN_SIDE_PX || h < MIN_SIDE_PX || w.toLong() * h.toLong() < MIN_AREA_PX) continue

            val candidate = DetectedBox(id = 0, box = intArrayOf(l, t, r, b), kind = kind, score = score)
            if (kind == KIND_BUBBLE) {
                bubbleCandidates.add(candidate)
            } else {
                textBoxes.add(candidate)
            }
        }

        val combined = ArrayList<DetectedBox>(textBoxes.size + bubbleCandidates.size)
        combined.addAll(textBoxes)
        for (bubble in bubbleCandidates) {
            val coveredByText = textBoxes.any { text ->
                intersectionOverBox(bubble.box, text.box) >= 0.35f || boxIou(bubble.box, text.box) >= 0.25f
            }
            if (!coveredByText) {
                combined.add(bubble)
            }
        }
        return combined
    }

    internal fun filterAndLimitRegions(
        raw: List<DetectedBox>,
        pageW: Int,
        pageH: Int,
        maxCount: Int = MAX_REGIONS,
        leftToRight: Boolean = false,
    ): List<DetectedBox> {
        if (raw.isEmpty() || pageW <= 0 || pageH <= 0 || maxCount <= 0) return emptyList()

        val cleaned = raw.mapNotNull { item ->
            if (item.box.size != 4) return@mapNotNull null
            val l = item.box[0].coerceIn(0, pageW)
            val t = item.box[1].coerceIn(0, pageH)
            val r = item.box[2].coerceIn(0, pageW)
            val b = item.box[3].coerceIn(0, pageH)
            val w = r - l
            val h = b - t
            if (w < MIN_SIDE_PX || h < MIN_SIDE_PX || w.toLong() * h.toLong() < MIN_AREA_PX) {
                return@mapNotNull null
            }
            item.copy(box = intArrayOf(l, t, r, b))
        }
        if (cleaned.isEmpty()) return emptyList()

        val sortedByPriority = cleaned.sortedWith(
            compareByDescending<DetectedBox> { isTextKind(it.kind) }
                .thenByDescending { it.score }
                .thenByDescending { boxArea(it.box) },
        )

        val kept = mutableListOf<DetectedBox>()
        for (cand in sortedByPriority) {
            val redundant = kept.any { existing ->
                val iou = boxIou(cand.box, existing.box)
                if (iou >= 0.55f) return@any true
                if (!isTextKind(cand.kind) && isTextKind(existing.kind)) {
                    if (intersectionOverBox(cand.box, existing.box) >= 0.35f || iou >= 0.25f) {
                        return@any true
                    }
                }
                false
            }
            if (!redundant) {
                kept.add(cand)
            }
        }

        val limited = if (kept.size > maxCount) {
            kept.sortedByDescending { boxArea(it.box).toDouble() * it.score.toDouble() }.take(maxCount)
        } else {
            kept
        }

        val bandH = max(48, pageH / 16)
        val ordered = if (leftToRight) {
            limited.sortedWith(
                compareBy<DetectedBox> { it.box[1] / bandH }
                    .thenBy { it.box[0] }
                    .thenBy { it.box[1] },
            )
        } else {
            limited.sortedWith(
                compareBy<DetectedBox> { it.box[1] / bandH }
                    .thenByDescending { it.box[2] }
                    .thenBy { it.box[1] },
            )
        }

        return ordered.mapIndexed { index, item ->
            item.copy(id = index + 1)
        }
    }

    private fun isTextKind(kind: String): Boolean =
        kind == KIND_TEXT_BUBBLE || kind == KIND_TEXT_FREE

    private fun boxArea(box: IntArray): Long =
        max(0, box[2] - box[0]).toLong() * max(0, box[3] - box[1]).toLong()

    private fun intersectionArea(a: IntArray, b: IntArray): Long {
        val ix0 = max(a[0], b[0])
        val iy0 = max(a[1], b[1])
        val ix1 = min(a[2], b[2])
        val iy1 = min(a[3], b[3])
        if (ix1 <= ix0 || iy1 <= iy0) return 0L
        return (ix1 - ix0).toLong() * (iy1 - iy0).toLong()
    }

    internal fun boxIou(a: IntArray, b: IntArray): Float {
        val inter = intersectionArea(a, b)
        if (inter <= 0L) return 0f
        val union = boxArea(a) + boxArea(b) - inter
        return if (union <= 0L) 0f else inter.toFloat() / union.toFloat()
    }

    private fun intersectionOverBox(container: IntArray, inner: IntArray): Float {
        val innerArea = boxArea(inner)
        if (innerArea <= 0L) return 0f
        return intersectionArea(container, inner).toFloat() / innerArea.toFloat()
    }
}
