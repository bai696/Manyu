package li.joye.yakuyomi.engine

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 韩文 OCR：PaddleOCR PP-OCRv5 Korean mobile rec（ONNX Runtime）。
 *
 * 与日文 NCNN 48px CTC 并存：检测仍由 NCNN DBNet 出四点多边形，韩文按横排裁切后送 ONNX 识别。
 * 前处理对齐 PaddleOCR 训练：BGR、h=48、宽按比例（上限 320）、(x/127.5 - 1)。
 * 解码头：blank=0，字典随后，若输出维度=字典+2 则再附一档空格。
 */
class KoreanOcr(
    modelBytes: ByteArray,
    dictionary: List<String>,
    threads: Int = 4,
) : OcrEngine {

    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession = env.createSession(
        modelBytes,
        OrtSession.SessionOptions().apply { setIntraOpNumThreads(threads.coerceAtLeast(1)) },
    )
    private val inputName: String = session.inputNames.first()
    private val dict = dictionary
    private var outputClasses = 0

    override suspend fun recognize(page: Bitmap, lines: List<TextLine>) = withContext(Dispatchers.Default) {
        for (line in lines) recognizeOne(page, line)
    }

    override fun warmUp() {
        runCatching { infer(FloatArray(3 * 48 * 64), 64) }
    }

    override fun close() {
        runCatching { session.close() }
    }

    private fun recognizeOne(page: Bitmap, line: TextLine) {
        try {
            if (line.quad.size != 4) return
            val (ordered, _) = sortPnts(line.quad)
            val strip = cropHorizontal(page, ordered) ?: return
            try {
                val w = strip.width
                val chw = toBgrChw(strip)
                line.direction = "h"
                val (text, prob) = infer(chw, w)
                if (prob >= 0.35f) line.text = text
            } finally {
                strip.recycle()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Korean OCR 单行失败：${t.message}")
        }
    }

    /** 透视裁切到 48px 高（韩文横排，不做 90° 旋转）。 */
    private fun cropHorizontal(page: Bitmap, pts: List<Pt>): Bitmap? {
        val p1x = (pts[0].x + pts[1].x) / 2f; val p1y = (pts[0].y + pts[1].y) / 2f
        val p2x = (pts[2].x + pts[3].x) / 2f; val p2y = (pts[2].y + pts[3].y) / 2f
        val p3x = (pts[1].x + pts[2].x) / 2f; val p3y = (pts[1].y + pts[2].y) / 2f
        val p4x = (pts[3].x + pts[0].x) / 2f; val p4y = (pts[3].y + pts[0].y) / 2f
        val vLen = hypot((p2x - p1x).toDouble(), (p2y - p1y).toDouble()).toFloat()
        val hLen = hypot((p4x - p3x).toDouble(), (p4y - p3y).toDouble()).toFloat()
        val ratio = vLen / max(hLen, 1e-6f)
        val h = 48
        val w = (h / ratio).roundToInt().coerceIn(16, MAX_WIDTH)
        val src = floatArrayOf(pts[0].x, pts[0].y, pts[1].x, pts[1].y, pts[2].x, pts[2].y, pts[3].x, pts[3].y)
        val dst = floatArrayOf(0f, 0f, (w - 1).toFloat(), 0f, (w - 1).toFloat(), (h - 1).toFloat(), 0f, (h - 1).toFloat())
        val m = Matrix()
        if (!m.setPolyToPoly(src, 0, dst, 0, 4)) return null
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
            Canvas(it).drawBitmap(page, m, Paint(Paint.FILTER_BITMAP_FLAG))
        }
    }

    /** ARGB → BGR NCHW float，(x/127.5 - 1)。 */
    private fun toBgrChw(bmp: Bitmap): FloatArray {
        val w = bmp.width; val h = bmp.height
        val px = IntArray(w * h); bmp.getPixels(px, 0, w, 0, 0, w, h)
        val out = FloatArray(3 * w * h)
        val area = w * h
        for (i in 0 until area) {
            val p = px[i]
            out[i] = ((p and 0xFF) / 127.5f) - 1f
            out[area + i] = (((p shr 8) and 0xFF) / 127.5f) - 1f
            out[2 * area + i] = (((p shr 16) and 0xFF) / 127.5f) - 1f
        }
        return out
    }

    private fun infer(chw: FloatArray, w: Int): Pair<String, Float> {
        val shape = longArrayOf(1, 3, 48, w.toLong())
        OnnxTensor.createTensor(env, FloatBuffer.wrap(chw), shape).use { input ->
            session.run(mapOf(inputName to input)).use { result ->
                @Suppress("UNCHECKED_CAST")
                val logits = result[0].value as Array<Array<FloatArray>>
                val steps = logits[0]
                return decodeCtc(steps)
            }
        }
    }

    /** greedy CTC：argmax → 去 blank → 合并重复。 */
    private fun decodeCtc(steps: Array<FloatArray>): Pair<String, Float> {
        val sb = StringBuilder()
        var last = -1
        var probSum = 0f
        var emits = 0
        for (row in steps) {
            var best = 0
            var bestV = row[0]
            for (i in 1 until row.size) if (row[i] > bestV) { bestV = row[i]; best = i }
            if (best == 0) { last = 0; continue }
            if (best == last) continue
            last = best
            val ch = charAt(best)
            if (ch != null) { sb.append(ch); probSum += bestV; emits++ }
        }
        return sb.toString().trim() to if (emits == 0) 0f else probSum / emits
    }

    private fun charAt(index: Int): String? {
        if (index in 1..dict.size) return dict[index - 1]
        return if (index == dict.size + 1) " " else null
    }

    /** 四角排序（与日文 OCR 同一套 sort_pnts 逻辑；韩文只取其水平方向）。 */
    private fun sortPnts(quad: List<Pt>): Pair<List<Pt>, Boolean> {
        val n = quad.size
        val norms = FloatArray(n * n)
        for (i in 0 until n) for (j in 0 until n) {
            val vx = quad[i].x - quad[j].x
            val vy = quad[i].y - quad[j].y
            norms[i * n + j] = hypot(vx.toDouble(), vy.toDouble()).toFloat()
        }
        val order = (0 until n * n).sortedBy { norms[it] }
        val b0 = order[8]; val b1 = order[10]
        var l0x = quad[b0 / n].x - quad[b0 % n].x
        var l0y = quad[b0 / n].y - quad[b0 % n].y
        val l1x = quad[b1 / n].x - quad[b1 % n].x
        val l1y = quad[b1 / n].y - quad[b1 % n].y
        if (l0x * l1x + l0y * l1y < 0f) { l0x = -l0x; l0y = -l0y }
        val sx = abs((l0x + l1x) / 2f)
        val sy = abs((l0y + l1y) / 2f)
        val isV = sx <= sy
        return if (isV) {
            val byY = quad.sortedBy { it.y }
            val first2 = listOf(byY[0], byY[1]).sortedBy { it.x }
            val last2 = listOf(byY[2], byY[3]).sortedBy { it.x }
            Pair(listOf(first2[0], first2[1], last2[1], last2[0]), true)
        } else {
            val byX = quad.sortedBy { it.x }
            val ls = listOf(byX[0], byX[1]).sortedBy { it.y }
            val rs = listOf(byX[2], byX[3]).sortedBy { it.y }
            Pair(listOf(ls[0], rs[0], rs[1], ls[1]), false)
        }
    }

    companion object {
        private const val TAG = "KoreanOcr"
        private const val MAX_WIDTH = 640
    }
}
