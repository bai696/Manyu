package eu.kanade.tachiyomi.data.translation

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * High-resolution vertical slicing & result merging for ultra-tall webtoon strips (e.g. 800x8000).
 * Regular manga pages (ratio <= 2.4 or height <= 2400) never enter this path.
 */
internal object DirectVisionStripSlicer {
    const val TALL_ASPECT_RATIO = 2.4f
    const val TALL_MIN_HEIGHT = 2400

    internal const val MAX_MERGED_GROUPS = 180
    private const val MAX_NAMES = 32
    private const val MAX_OBSERVATIONS = 12
    private const val MAX_REPLY_BYTES = 262_116
    private const val EDGE_CLIP_MARGIN = 10

    private val json = Json { ignoreUnknownKeys = true }

    internal data class SliceReply(
        val y0: Int,
        val rawSliceH: Int,
        val sliceW: Int,
        val sliceH: Int,
        val replyJson: String,
    )

    fun isTallStrip(rawW: Int, rawH: Int): Boolean =
        rawW > 0 && rawH > 0 && rawH > (rawW * TALL_ASPECT_RATIO).roundToInt() && rawH > TALL_MIN_HEIGHT

    fun planStripSlices(rawW: Int, rawH: Int): List<Pair<Int, Int>> {
        if (!isTallStrip(rawW, rawH)) return if (rawW > 0 && rawH > 0) listOf(0 to rawH) else emptyList()
        val sliceH = max((rawW * 2.0f).roundToInt(), 1600).coerceAtMost(2000).coerceAtMost(rawH)
        val overlap = min(280, sliceH / 6).coerceAtLeast(120)
        val step = (sliceH - overlap).coerceAtLeast(1)
        val slices = mutableListOf<Pair<Int, Int>>()
        var y = 0
        while (y < rawH) {
            val end = min(y + sliceH, rawH)
            val start = if (end == rawH && end - y < sliceH / 2 && slices.isNotEmpty()) {
                max(0, rawH - sliceH)
            } else {
                y
            }
            if (slices.isEmpty() || slices.last().first != start || slices.last().second != end) {
                slices.add(start to end)
            }
            if (end >= rawH) break
            y += step
        }
        return slices
    }

    fun mergeSliceReplies(
        slices: List<SliceReply>,
        rawW: Int,
        rawH: Int,
        targetW: Int,
        targetH: Int,
        imageHash: String,
        model: String,
        regionSource: String,
        hasMemory: Boolean,
        forcePartial: Boolean = false,
    ): String {
        require(rawW > 0 && rawH > 0 && targetW > 0 && targetH > 0)
        data class MergedGroup(
            val sliceIndex: Int,
            val origGroupIndex: Int,
            val src: String,
            val zh: String,
            val box: IntArray,
            val clippedEdge: Boolean,
        )

        val groups = mutableListOf<MergedGroup>()
        val names = mutableListOf<JsonObject>()
        val seenNames = mutableSetOf<Triple<String, String, String>>()
        val pendingObs = mutableListOf<Pair<Pair<Int, Int>, JsonObject>>()
        var anyPartial = forcePartial

        for ((sliceIdx, slice) in slices.withIndex()) {
            val obj = runCatching { json.parseToJsonElement(slice.replyJson) as? JsonObject }.getOrNull() ?: continue
            if (obj["partial"]?.jsonPrimitive?.booleanOrNull == true) {
                anyPartial = true
            }
            val rawGroups = obj["groups"] as? JsonArray ?: continue
            val scaleX = targetW.toDouble() / rawW.toDouble()
            val scaleY = targetH.toDouble() / rawH.toDouble()
            val rawSliceScaleX = rawW.toDouble() / max(1, slice.sliceW).toDouble()
            val rawSliceScaleY = slice.rawSliceH.toDouble() / max(1, slice.sliceH).toDouble()

            for ((gIdx, el) in rawGroups.withIndex()) {
                val g = el as? JsonObject ?: continue
                val src = g["src"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val zh = g["zh"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val rawBox = g["box"] as? JsonArray ?: continue
                if (zh.isEmpty() || rawBox.size != 4) continue

                val sl = rawBox[0].jsonPrimitive.intOrNull ?: continue
                val st = rawBox[1].jsonPrimitive.intOrNull ?: continue
                val sr = rawBox[2].jsonPrimitive.intOrNull ?: continue
                val sb = rawBox[3].jsonPrimitive.intOrNull ?: continue

                val clippedTop = slice.y0 > 0 && st <= EDGE_CLIP_MARGIN
                val clippedBottom = (slice.y0 + slice.rawSliceH) < rawH && sb >= (slice.sliceH - EDGE_CLIP_MARGIN)
                val clipped = clippedTop || clippedBottom

                val pageL = (sl * rawSliceScaleX * scaleX).roundToInt().coerceIn(0, targetW)
                val pageT = ((st * rawSliceScaleY + slice.y0) * scaleY).roundToInt().coerceIn(0, targetH)
                val pageR = (sr * rawSliceScaleX * scaleX).roundToInt().coerceIn(0, targetW)
                val pageB = ((sb * rawSliceScaleY + slice.y0) * scaleY).roundToInt().coerceIn(0, targetH)
                if (pageR - pageL < 4 || pageB - pageT < 4) continue

                val mappedBox = intArrayOf(pageL, pageT, pageR, pageB)
                val candidate = MergedGroup(sliceIdx, gIdx, src, zh, mappedBox, clipped)

                val overlapIdx = groups.indexOfFirst { existing ->
                    existing.sliceIndex != sliceIdx && isSeamDuplicate(existing.box, mappedBox, existing.src, src)
                }
                if (overlapIdx >= 0) {
                    val prev = groups[overlapIdx]
                    if (isBetterReplacement(mappedBox, zh, clipped, prev.box, prev.zh, prev.clippedEdge)) {
                        groups[overlapIdx] = candidate
                    }
                } else if (groups.size < MAX_MERGED_GROUPS) {
                    groups.add(candidate)
                } else {
                    anyPartial = true
                }
            }

            if (hasMemory) {
                val rawNames = obj["names"] as? JsonArray
                if (rawNames != null) {
                    for (nEl in rawNames) {
                        if (names.size >= MAX_NAMES) break
                        val nObj = nEl as? JsonObject ?: continue
                        val nSrc = nObj["src"]?.jsonPrimitive?.contentOrNull ?: continue
                        val nZh = nObj["zh"]?.jsonPrimitive?.contentOrNull ?: continue
                        val nKind = nObj["kind"]?.jsonPrimitive?.contentOrNull ?: continue
                        if (seenNames.add(Triple(nSrc, nZh, nKind))) {
                            names.add(nObj)
                        }
                    }
                }
                val rawObs = obj["observations"] as? JsonArray
                if (rawObs != null) {
                    for (oEl in rawObs) {
                        val oObj = oEl as? JsonObject ?: continue
                        val origIdx = oObj["group"]?.jsonPrimitive?.intOrNull ?: continue
                        pendingObs.add((sliceIdx to origIdx) to oObj)
                    }
                }
            }
        }

        if (groups.isEmpty()) {
            throw DirectVisionException("结果校验", "本页没有识别到可译文字")
        }

        val groupIndexMap = HashMap<Pair<Int, Int>, Int>(groups.size)
        groups.forEachIndexed { mergedIdx, g ->
            groupIndexMap[g.sliceIndex to g.origGroupIndex] = mergedIdx
        }

        val mergedObs = if (hasMemory && !anyPartial) {
            pendingObs.mapNotNull { (key, obs) ->
                val newIdx = groupIndexMap[key] ?: return@mapNotNull null
                buildJsonObject {
                    for ((k, v) in obs) {
                        if (k == "group") put("group", newIdx) else put(k, v)
                    }
                }
            }.take(MAX_OBSERVATIONS)
        } else {
            emptyList()
        }

        fun encode(includeObs: Boolean): String {
            val reply = buildJsonObject {
                putJsonArray("groups") {
                    for (g in groups) {
                        addJsonObject {
                            put("src", g.src)
                            put("zh", g.zh)
                            putJsonArray("box") {
                                for (c in g.box) add(c)
                            }
                        }
                    }
                }
                put("hash", imageHash)
                put("model", model)
                put("pv", DirectVisionPrompt.PROMPT_VERSION)
                put("markVersion", DirectVisionMarkupPrompt.MARKUP_PROMPT_VERSION)
                put("regionSource", "$regionSource:sliced")
                put("partial", anyPartial)
                if (hasMemory) {
                    put("namesVersion", 1)
                    putJsonArray("names") {
                        if (!anyPartial) {
                            for (n in names) add(n)
                        }
                    }
                }
                if (includeObs && mergedObs.isNotEmpty()) {
                    putJsonArray("observations") {
                        for (o in mergedObs) add(o)
                    }
                }
            }
            return json.encodeToString(JsonObject.serializer(), reply)
        }

        var encoded = encode(includeObs = mergedObs.isNotEmpty())
        if (mergedObs.isNotEmpty() && encoded.toByteArray(Charsets.UTF_8).size > MAX_REPLY_BYTES) {
            encoded = encode(includeObs = false)
        }
        if (encoded.toByteArray(Charsets.UTF_8).size > MAX_REPLY_BYTES) {
            throw DirectVisionException("结果校验", "译文过长，请使用短页")
        }
        return encoded
    }

    private fun isSeamDuplicate(a: IntArray, b: IntArray, srcA: String, srcB: String): Boolean {
        val iou = DirectVisionRegionDetector.boxIou(a, b)
        if (iou >= 0.35f) return true
        val interX = min(a[2], b[2]) - max(a[0], b[0])
        val interY = min(a[3], b[3]) - max(a[1], b[1])
        if (interX <= 0 || interY <= 0) return false
        val interArea = interX.toLong() * interY.toLong()
        val areaA = (a[2] - a[0]).toLong() * (a[3] - a[1]).toLong()
        val areaB = (b[2] - b[0]).toLong() * (b[3] - b[1]).toLong()
        val minArea = min(areaA, areaB).coerceAtLeast(1L)
        if (interArea.toFloat() / minArea.toFloat() >= 0.60f) return true
        val cleanA = srcA.trim().lowercase()
        val cleanB = srcB.trim().lowercase()
        return cleanA.length >= 4 && cleanA == cleanB && interArea > 0L
    }

    private fun isBetterReplacement(
        candidateBox: IntArray,
        candidateZh: String,
        candidateClipped: Boolean,
        existingBox: IntArray,
        existingZh: String,
        existingClipped: Boolean,
    ): Boolean {
        if (existingClipped && !candidateClipped) return true
        if (!existingClipped && candidateClipped) return false
        if (candidateZh.length != existingZh.length) return candidateZh.length > existingZh.length
        val candArea = (candidateBox[2] - candidateBox[0]).toLong() * (candidateBox[3] - candidateBox[1]).toLong()
        val existArea = (existingBox[2] - existingBox[0]).toLong() * (existingBox[3] - existingBox[1]).toLong()
        return candArea > existArea
    }
}
