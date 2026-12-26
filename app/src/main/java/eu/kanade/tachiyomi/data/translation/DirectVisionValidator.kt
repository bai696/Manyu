package eu.kanade.tachiyomi.data.translation

import android.util.Log
import eu.kanade.tachiyomi.BuildConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.math.abs
import kotlin.math.round

internal object DirectVisionValidator {
    private const val TAG = "DirectVisionValidator"
    private const val MAX_REPLY_BYTES = 262116
    private const val MAX_GROUPS = 100
    private const val MAX_TEXT_LENGTH = 500
    private const val MAX_NAMES = 32
    private const val MAX_OBSERVATIONS = 12
    private const val NORM_MIN_BOUND = -5.0
    private const val NORM_MAX_BOUND = 1005.0

    private val json = Json { ignoreUnknownKeys = true }

    private val thinkBlockRegex = Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE)
    private val outerFenceStart = Regex("^```(?:json)?\\s*", RegexOption.IGNORE_CASE)
    private val outerFenceEnd = Regex("\\s*```$")
    private val innerFenceRegex = Regex("```(?:json)?\\s*([\\s\\S]*?)\\s*```", RegexOption.IGNORE_CASE)
    private val numberStringRegex = Regex("^-?\\d+(\\.\\d+)?$")
    private val whitespaceRegex = Regex("\\s+")

    private val genericNames = setOf(
        "妈呀", "妈妈", "爸爸", "哥哥", "姐姐", "妹妹", "弟弟", "老师", "陛下", "殿下",
        "公主", "大人", "主人", "엄마", "아빠", "오빠", "언니", "누나", "선생님", "お母さん", "お兄ちゃん",
    )
    private val genericLatinNames = setOf(
        "sir", "miss", "madam", "master", "lord", "lady", "king", "queen", "prince", "princess",
        "teacher", "doctor", "boss", "brother", "sister", "mother", "father", "mom", "dad",
        "hyung", "hyungnim", "noona", "oppa", "unnie", "sunbae", "sunbaenim", "hoobae",
        "ahjussi", "ajummah", "nim", "ssi",
    )
    private val validKinds = setOf("人物", "地点", "组织")
    private val observationFields = setOf("身份", "性别", "关系", "称呼", "别名", "本名")
    private val directedFields = setOf("关系", "称呼", "别名", "本名")
    private val validModes = setOf("明示", "推断")
    private val uncertainRegex = Regex(
        "[?？]|아니|아닌|않[다아]|아냐|일까|かもしれ|ではな|じゃな|違う|不是|并非|难道|也许|可能是|假如|如果|是不是|\\b(?:maybe|perhaps|isn't|aren't|not)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val maleGenderRegex = Regex("남자|남성|소년|男の子|男性|男子|男孩|男人|\\b(?:man|boy|male)\\b", RegexOption.IGNORE_CASE)
    private val femaleGenderRegex = Regex("여자|여성|소녀|女の子|女性|女子|女孩|女人|\\b(?:woman|girl|female)\\b", RegexOption.IGNORE_CASE)
    private val relationParticleRegex = Regex("(의|の|的)")
    private val foreignRunRegex = Regex("[\\uAC00-\\uD7A3\\u3041-\\u3096\\u30A1-\\u30F6]{3}")
    private val englishOnlyRegex = Regex("^[a-zA-Z ]{6,}$")

    data class Stats(
        val received: Int,
        val invalid: Int,
        val skipped: Int,
        val adjusted: Int,
        val pixelFallback: Int = 0,
    )

    data class MarkedStats(
        val received: Int,
        val kept: Int,
        val filteredEmpty: Int,
        val duplicateId: Int,
        val unknownId: Int,
        val malformed: Int,
        val emptySrc: Int = 0,
        val namesCollected: Int = 0,
    )

    internal data class BoxConversion(
        val box: IntArray,
        val adjusted: Boolean,
        val pixelFallback: Boolean = false,
    )

    private data class ValidGroup(
        val src: String,
        val zh: String,
        val box: IntArray,
    )

    private data class EvidenceRow(
        val src: String,
        val zh: String,
        val facts: JsonArray?,
    )

    private data class NameEntry(
        val src: String,
        val zh: String,
        val kind: String,
        val evidence: String,
    )

    private class NameCollectCounters(
        var rawCandidates: Int = 0,
        var filtered: Int = 0,
        var deduplicated: Int = 0,
    )

    private data class ObservationEntry(
        val subject: String,
        val field: String,
        val target: String,
        val value: String,
        val quote: String,
        val cue: String,
        val group: Int,
        val inferred: Boolean,
    )

    fun buildReplyJson(
        rawModelText: String,
        w: Int,
        h: Int,
        imageHash: String,
        model: String,
        coordMode: DirectCoordMode,
        memoryJson: String?,
        onReport: (Stats) -> Unit = {},
    ): String {
        val payloadText = extractJsonPayload(rawModelText)
        val root = try {
            json.parseToJsonElement(payloadText)
        } catch (e: Exception) {
            throw DirectVisionException("结果校验", "译文不是完整 JSON", cause = e)
        }

        val rows: List<JsonElement> = unwrapRows(root)
            ?: throw DirectVisionException("结果校验", "模型未返回文字框列表")

        if (rows.isEmpty()) {
            throw DirectVisionException("结果校验", "本页没有识别到可译文字")
        }
        if (rows.size > MAX_GROUPS) {
            throw DirectVisionException("结果校验", "本页超过 100 组，请使用短页")
        }

        val memoryObj = memoryJson?.takeIf { it.isNotBlank() }?.let {
            runCatching { json.parseToJsonElement(it) as? JsonObject }.getOrNull()
        }
        val glossaryOnly = memoryObj?.get("glossaryOnly")?.jsonPrimitive?.booleanOrNull == true
        val hasMemory = memoryObj != null && !glossaryOnly
        val wantObservations = hasMemory && memoryObj["visualFacts"]?.jsonPrimitive?.booleanOrNull == true

        val groups = mutableListOf<ValidGroup>()
        val evidenceRows = mutableListOf<EvidenceRow>()
        val names = if (hasMemory) mutableListOf<NameEntry>() else null
        val nameCounters = if (hasMemory) NameCollectCounters() else null
        var invalid = 0
        var skipped = 0
        var adjusted = 0
        var pixelFallback = 0
        var minRawX = Double.POSITIVE_INFINITY
        var maxRawX = Double.NEGATIVE_INFINITY
        var minRawY = Double.POSITIVE_INFINITY
        var maxRawY = Double.NEGATIVE_INFINITY

        for (element in rows) {
            val row = element as? JsonObject
            if (row == null) {
                skipped++
                continue
            }
            val src = firstString(row, "src", "ko", "ja", "source")
            val zh = firstString(row, "zh", "translation")
            val rawBox = row["box"] ?: row["bbox"]

            if (src != null && src.isNotBlank() && zh != null && zh.isBlank()) {
                // Model intentionally left pure SFX blank; skip quietly without poisoning partial/names.
                continue
            }
            if (src == null || zh == null || src.isBlank() || zh.isBlank() ||
                src.length > MAX_TEXT_LENGTH || zh.length > MAX_TEXT_LENGTH
            ) {
                skipped++
                continue
            }

            val parsedNums = parseBoxNumbers(rawBox)
            if (parsedNums == null) {
                invalid++
                continue
            }

            val (nums, hadStringNumber) = parsedNums
            minRawX = minOf(minRawX, nums[0], nums[2])
            maxRawX = maxOf(maxRawX, nums[0], nums[2])
            minRawY = minOf(minRawY, nums[1], nums[3])
            maxRawY = maxOf(maxRawY, nums[1], nums[3])

            val converted = convertBoxDetailed(nums, w, h, coordMode)
            if (converted == null) {
                invalid++
                continue
            }
            val box = converted.box
            if (converted.pixelFallback) {
                pixelFallback++
            }
            if (converted.adjusted || (coordMode == DirectCoordMode.PIXEL && hadStringNumber)) {
                adjusted++
            }

            val duplicate = groups.any { g ->
                g.src == src && g.zh == zh && (0..3).all { i -> abs(g.box[i] - box[i]) <= 2 }
            }
            if (duplicate) {
                adjusted++
                continue
            }

            groups.add(ValidGroup(src, zh, box))
            if (wantObservations) {
                evidenceRows.add(EvidenceRow(src, zh, row["facts"] as? JsonArray))
            }
            if (names != null && names.size < MAX_NAMES) {
                collectNames(row, src, zh, names, nameCounters)
            }
        }

        if (names != null && names.size < MAX_NAMES) {
            collectTopLevelNames(root, groups, names, nameCounters)
        }

        val stats = Stats(rows.size, invalid, skipped, adjusted, pixelFallback)
        if (BuildConfig.DEBUG) {
            val rangeDesc = if (minRawX.isFinite() && maxRawX.isFinite() && minRawY.isFinite() && maxRawY.isFinite()) {
                "x=[$minRawX..$maxRawX], y=[$minRawY..$maxRawY]"
            } else {
                "none"
            }
            runCatching {
                Log.d(
                    TAG,
                    "page=${w}x$h mode=${coordMode.id} rawGroups=${rows.size} valid=${groups.size} " +
                        "invalid=$invalid skipped=$skipped adjusted=$adjusted pixelFallback=$pixelFallback rawRange=$rangeDesc",
                )
            }
        }
        onReport(stats)

        if (groups.isEmpty()) {
            val message = if (invalid > 0) {
                "坐标越界或过小，无法排版（请检查坐标格式是否与模型匹配）"
            } else {
                "原文或译文缺失，无法排版"
            }
            throw DirectVisionException("结果校验", message)
        }

        val bad = invalid + skipped
        val partial = bad > 0
        if (names != null && nameCounters != null) {
            DirectNameDiagnostics.recordExtraction(
                imageHash = imageHash,
                rawCandidates = nameCounters.rawCandidates,
                filtered = nameCounters.filtered,
                deduplicated = nameCounters.deduplicated,
                kept = if (partial) 0 else names.size,
                partial = partial,
            )
        }
        val observations = if (wantObservations && names != null && !partial) {
            visualObservations(evidenceRows, names, memoryObj)
        } else {
            null
        }

        val warnings = buildReviewWarnings(groups)

        fun encodeReply(includeObservations: Boolean): String {
            val reply = buildJsonObject {
                putJsonArray("groups") {
                    for (g in groups) {
                        addJsonObject {
                            put("src", g.src)
                            put("zh", g.zh)
                            putJsonArray("box") {
                                for (coord in g.box) add(coord)
                            }
                        }
                    }
                }
                put("hash", imageHash)
                put("model", model)
                put("pv", DirectVisionPrompt.PROMPT_VERSION)
                put("partial", partial)
                if (warnings.isNotEmpty()) {
                    putJsonArray("review") {
                        for (idx in warnings) add(idx)
                    }
                }
                if (names != null) {
                    put("namesVersion", 1)
                    putJsonArray("names") {
                        if (!partial) {
                            for (n in names) {
                                addJsonObject {
                                    put("src", n.src)
                                    put("zh", n.zh)
                                    put("kind", n.kind)
                                    put("evidence", n.evidence)
                                }
                            }
                        }
                    }
                }
                if (includeObservations && observations != null) {
                    putJsonArray("observations") {
                        for (obs in observations) {
                            addJsonObject {
                                put("subject", obs.subject)
                                put("field", obs.field)
                                put("target", obs.target)
                                put("value", obs.value)
                                put("quote", obs.quote)
                                put("cue", obs.cue)
                                put("group", obs.group)
                                put("inferred", obs.inferred)
                            }
                        }
                    }
                }
            }
            return json.encodeToString(JsonObject.serializer(), reply)
        }

        var encoded = encodeReply(includeObservations = observations != null)
        if (observations != null && encoded.toByteArray(Charsets.UTF_8).size > MAX_REPLY_BYTES) {
            encoded = encodeReply(includeObservations = false)
        }
        if (encoded.toByteArray(Charsets.UTF_8).size > MAX_REPLY_BYTES) {
            throw DirectVisionException("结果校验", "译文过长，请使用短页")
        }
        return encoded
    }

    fun buildMarkedReplyJson(
        rawModelText: String,
        detectedRegions: List<DetectedBox>,
        w: Int,
        h: Int,
        imageHash: String,
        model: String,
        regionSource: String,
        memoryJson: String?,
        onReport: (MarkedStats) -> Unit = {},
    ): String {
        val payloadText = extractJsonPayload(rawModelText)
        val root = try {
            json.parseToJsonElement(payloadText)
        } catch (e: Exception) {
            throw DirectVisionException("结果校验", "译文不是完整 JSON", cause = e)
        }

        val rows: List<JsonElement> = unwrapMarkedRows(root)
            ?: throw DirectVisionException("结果校验", "模型未返回编号译文列表")

        if (rows.isEmpty()) {
            throw DirectVisionException("结果校验", "本页没有识别到可译文字")
        }
        if (rows.size > MAX_GROUPS) {
            throw DirectVisionException("结果校验", "本页超过 100 组，请使用短页")
        }

        val regionById = detectedRegions.associateBy { it.id }
        val memoryObj = memoryJson?.takeIf { it.isNotBlank() }?.let {
            runCatching { json.parseToJsonElement(it) as? JsonObject }.getOrNull()
        }
        val glossaryOnly = memoryObj?.get("glossaryOnly")?.jsonPrimitive?.booleanOrNull == true
        val hasMemory = memoryObj != null && !glossaryOnly
        val wantObservations = hasMemory && memoryObj["visualFacts"]?.jsonPrimitive?.booleanOrNull == true

        val groups = mutableListOf<ValidGroup>()
        val evidenceRows = mutableListOf<EvidenceRow>()
        val names = if (hasMemory) mutableListOf<NameEntry>() else null
        val nameCounters = if (hasMemory) NameCollectCounters() else null
        val seenKeptIds = mutableSetOf<Int>()

        var filteredEmpty = 0
        var duplicateId = 0
        var unknownId = 0
        var malformed = 0
        var emptySrc = 0

        for (element in rows) {
            val row = element as? JsonObject
            if (row == null) {
                malformed++
                continue
            }
            val id = parseRegionId(row["id"])
            if (id == null) {
                malformed++
                continue
            }
            val detected = regionById[id]
            if (detected == null) {
                unknownId++
                continue
            }
            if (id in seenKeptIds) {
                duplicateId++
                continue
            }

            val rawZh = firstString(row, "zh", "translation")
            if (rawZh == null) {
                malformed++
                continue
            }
            val zh = rawZh.trim()
            val src = firstString(row, "src", "ko", "ja", "source").orEmpty().trim()
            if (zh.length > MAX_TEXT_LENGTH || src.length > MAX_TEXT_LENGTH) {
                malformed++
                continue
            }
            if (zh.isEmpty()) {
                filteredEmpty++
                continue
            }
            if (w <= 0 || h <= 0 || detected.box.size != 4) {
                malformed++
                continue
            }
            val rawL = detected.box[0]
            val rawT = detected.box[1]
            val rawR = detected.box[2]
            val rawB = detected.box[3]
            if (rawR <= rawL || rawB <= rawT) {
                malformed++
                continue
            }
            val l = rawL.coerceIn(0, w)
            val t = rawT.coerceIn(0, h)
            val r = rawR.coerceIn(0, w)
            val b = rawB.coerceIn(0, h)
            if (r - l < 4 || b - t < 4) {
                malformed++
                continue
            }

            val box = intArrayOf(l, t, r, b)
            if (src.isEmpty()) emptySrc++
            seenKeptIds.add(id)
            groups.add(ValidGroup(src = src, zh = zh, box = box))
            if (wantObservations) {
                evidenceRows.add(EvidenceRow(src, zh, row["facts"] as? JsonArray))
            }
            if (names != null && names.size < MAX_NAMES) {
                collectNames(row, src, zh, names, nameCounters)
            }
        }

        if (names != null && names.size < MAX_NAMES) {
            collectTopLevelNames(root, groups, names, nameCounters)
        }

        val partial = malformed > 0 || unknownId > maxOf(2, rows.size / 4)
        val stats = MarkedStats(
            received = rows.size,
            kept = groups.size,
            filteredEmpty = filteredEmpty,
            duplicateId = duplicateId,
            unknownId = unknownId,
            malformed = malformed,
            emptySrc = emptySrc,
            namesCollected = if (partial) 0 else (names?.size ?: 0),
        )
        if (BuildConfig.DEBUG) {
            runCatching {
                Log.d(
                    TAG,
                    "marked page=${w}x$h source=$regionSource detected=${detectedRegions.size} " +
                        "received=${rows.size} kept=${groups.size} filteredEmpty=$filteredEmpty " +
                        "dup=$duplicateId unknown=$unknownId malformed=$malformed " +
                        "emptySrc=$emptySrc names=${if (partial) 0 else (names?.size ?: -1)}",
                )
            }
        }
        onReport(stats)

        if (groups.isEmpty()) {
            val message = if (malformed > 0 || unknownId > 0) {
                "编号译文结果损坏，无法排版"
            } else {
                "本页没有识别到可译文字"
            }
            throw DirectVisionException("结果校验", message)
        }

        if (names != null && nameCounters != null) {
            DirectNameDiagnostics.recordExtraction(
                imageHash = imageHash,
                rawCandidates = nameCounters.rawCandidates,
                filtered = nameCounters.filtered,
                deduplicated = nameCounters.deduplicated,
                kept = if (partial) 0 else names.size,
                partial = partial,
            )
        }
        val observations = if (wantObservations && names != null && !partial) {
            visualObservations(evidenceRows, names, memoryObj)
        } else {
            null
        }
        val warnings = buildReviewWarnings(groups)

        fun encodeMarkedReply(includeObservations: Boolean): String {
            val reply = buildJsonObject {
                putJsonArray("groups") {
                    for (g in groups) {
                        addJsonObject {
                            put("src", g.src)
                            put("zh", g.zh)
                            putJsonArray("box") {
                                for (coord in g.box) add(coord)
                            }
                        }
                    }
                }
                put("hash", imageHash)
                put("model", model)
                put("pv", DirectVisionPrompt.PROMPT_VERSION)
                put("markVersion", DirectVisionMarkupPrompt.MARKUP_PROMPT_VERSION)
                put("regionSource", regionSource)
                put("partial", partial)
                if (warnings.isNotEmpty()) {
                    putJsonArray("review") {
                        for (idx in warnings) add(idx)
                    }
                }
                if (names != null) {
                    put("namesVersion", 1)
                    putJsonArray("names") {
                        if (!partial) {
                            for (n in names) {
                                addJsonObject {
                                    put("src", n.src)
                                    put("zh", n.zh)
                                    put("kind", n.kind)
                                    put("evidence", n.evidence)
                                }
                            }
                        }
                    }
                }
                if (includeObservations && observations != null) {
                    putJsonArray("observations") {
                        for (obs in observations) {
                            addJsonObject {
                                put("subject", obs.subject)
                                put("field", obs.field)
                                put("target", obs.target)
                                put("value", obs.value)
                                put("quote", obs.quote)
                                put("cue", obs.cue)
                                put("group", obs.group)
                                put("inferred", obs.inferred)
                            }
                        }
                    }
                }
            }
            return json.encodeToString(JsonObject.serializer(), reply)
        }

        var encoded = encodeMarkedReply(includeObservations = observations != null)
        if (observations != null && encoded.toByteArray(Charsets.UTF_8).size > MAX_REPLY_BYTES) {
            encoded = encodeMarkedReply(includeObservations = false)
        }
        if (encoded.toByteArray(Charsets.UTF_8).size > MAX_REPLY_BYTES) {
            throw DirectVisionException("结果校验", "译文过长，请使用短页")
        }
        return encoded
    }

    internal fun extractJsonPayload(raw: String): String {
        val noThink = thinkBlockRegex.replace(raw, "").trim()
        if (noThink.isEmpty()) {
            throw DirectVisionException("结果校验", "译文不是完整 JSON")
        }

        val unfenced = noThink.replace(outerFenceStart, "").replace(outerFenceEnd, "").trim()
        if (isValidJsonContainer(unfenced)) return unfenced

        for (match in innerFenceRegex.findAll(noThink)) {
            val candidate = match.groupValues[1].trim()
            if (isValidJsonContainer(candidate)) return candidate
        }

        findBalancedJsonContainer(noThink)?.let { return it }

        throw DirectVisionException("结果校验", "译文不是完整 JSON")
    }

    internal fun convertBox(
        rawNums: DoubleArray,
        w: Int,
        h: Int,
        coordMode: DirectCoordMode,
    ): Pair<IntArray, Boolean>? = convertBoxDetailed(rawNums, w, h, coordMode)?.let { it.box to it.adjusted }

    internal fun convertBoxDetailed(
        rawNums: DoubleArray,
        w: Int,
        h: Int,
        coordMode: DirectCoordMode,
    ): BoxConversion? {
        if (rawNums.size != 4 || w <= 0 || h <= 0) return null
        if (rawNums.any { !it.isFinite() }) return null
        return when (coordMode) {
            DirectCoordMode.NORM_1000 -> {
                if (rawNums.any { it < NORM_MIN_BOUND || it > NORM_MAX_BOUND }) {
                    val fallback = convertPixelBox(rawNums, w, h) ?: return null
                    BoxConversion(box = fallback.first, adjusted = true, pixelFallback = true)
                } else {
                    if (rawNums[2] <= rawNums[0] || rawNums[3] <= rawNums[1]) return null
                    val adjusted = rawNums.any { it < 0.0 || it > 1000.0 }
                    val nx0 = rawNums[0].coerceIn(0.0, 1000.0)
                    val ny0 = rawNums[1].coerceIn(0.0, 1000.0)
                    val nx1 = rawNums[2].coerceIn(0.0, 1000.0)
                    val ny1 = rawNums[3].coerceIn(0.0, 1000.0)
                    val l = round(nx0 / 1000.0 * w).toInt().coerceIn(0, w)
                    val t = round(ny0 / 1000.0 * h).toInt().coerceIn(0, h)
                    val r = round(nx1 / 1000.0 * w).toInt().coerceIn(0, w)
                    val b = round(ny1 / 1000.0 * h).toInt().coerceIn(0, h)
                    if (r - l < 4 || b - t < 4) return null
                    BoxConversion(box = intArrayOf(l, t, r, b), adjusted = adjusted, pixelFallback = false)
                }
            }
            DirectCoordMode.PIXEL -> {
                val (box, adjusted) = convertPixelBox(rawNums, w, h) ?: return null
                BoxConversion(box = box, adjusted = adjusted, pixelFallback = false)
            }
        }
    }

    private fun convertPixelBox(rawNums: DoubleArray, w: Int, h: Int): Pair<IntArray, Boolean>? {
        val max = intArrayOf(w, h, w, h)
        for (i in 0..3) {
            val v = rawNums[i]
            if (!v.isFinite() || v < -3.0 || v > max[i] + 3.0) return null
        }
        val box = IntArray(4) { i ->
            round(rawNums[i]).toInt().coerceIn(0, max[i])
        }
        if (box[2] - box[0] < 4 || box[3] - box[1] < 4) return null
        val adjusted = (0..3).any { i -> box[i].toDouble() != rawNums[i] }
        return box to adjusted
    }

    private fun unwrapRows(root: JsonElement): List<JsonElement>? = when (root) {
        is JsonArray -> root
        is JsonObject -> {
            val nested = root["groups"] ?: root["regions"] ?: root["items"]
            when {
                nested is JsonArray -> nested
                root.containsKey("box") || root.containsKey("bbox") -> listOf(root)
                else -> null
            }
        }
        else -> null
    }

    private fun unwrapMarkedRows(root: JsonElement): List<JsonElement>? = when (root) {
        is JsonArray -> root
        is JsonObject -> {
            val nested = root["items"] ?: root["groups"] ?: root["regions"]
            when {
                nested is JsonArray -> nested
                root.containsKey("id") -> listOf(root)
                else -> null
            }
        }
        else -> null
    }

    private fun parseRegionId(el: JsonElement?): Int? {
        val prim = el as? JsonPrimitive ?: return null
        if (prim is JsonNull) return null
        val content = prim.content.trim()
        if (content.isEmpty()) return null
        return content.toIntOrNull()?.takeIf { it > 0 }
    }

    private fun parseBoxNumbers(rawBox: JsonElement?): Pair<DoubleArray, Boolean>? {
        val arr = rawBox as? JsonArray ?: return null
        if (arr.size != 4) return null
        val nums = DoubleArray(4)
        var hadString = false
        for (i in 0..3) {
            val el = arr[i] as? JsonPrimitive ?: return null
            val num = if (el.isString) {
                val s = el.content
                if (!numberStringRegex.matches(s)) return null
                hadString = true
                s.toDoubleOrNull() ?: return null
            } else {
                el.doubleOrNull ?: return null
            }
            if (!num.isFinite()) return null
            nums[i] = num
        }
        return nums to hadString
    }

    private fun firstString(obj: JsonObject, vararg keys: String): String? {
        for (key in keys) {
            val el = obj[key]
            if (el is JsonPrimitive && el.isString) return el.content
        }
        return null
    }

    private fun optionalStringOrEmpty(obj: JsonObject, key: String): String? {
        val el = obj[key] ?: return ""
        if (el is JsonNull) return ""
        return if (el is JsonPrimitive && el.isString) el.content else null
    }

    private fun isValidJsonContainer(text: String): Boolean {
        if (text.isEmpty() || (text[0] != '[' && text[0] != '{')) return false
        val el = runCatching { json.parseToJsonElement(text) }.getOrNull() ?: return false
        return el is JsonArray || el is JsonObject
    }

    private fun findBalancedJsonContainer(text: String): String? {
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (ch == '[' || ch == '{') {
                val end = scanBalancedEnd(text, i)
                if (end > i) {
                    val candidate = text.substring(i, end + 1)
                    if (isValidJsonContainer(candidate)) return candidate
                }
            }
            i++
        }
        return null
    }

    private fun scanBalancedEnd(text: String, start: Int): Int {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                '[', '{' -> depth++
                ']', '}' -> {
                    depth--
                    if (depth == 0) return i
                    if (depth < 0) return -1
                }
            }
        }
        return -1
    }

    private fun collectNames(
        row: JsonObject,
        groupSrc: String,
        groupZh: String,
        out: MutableList<NameEntry>,
        counters: NameCollectCounters? = null,
    ) {
        val rawField = row["names"] ?: return
        if (rawField is JsonNull) return
        val rawNames = rawField as? JsonArray
        if (rawNames == null) {
            counters?.let {
                it.rawCandidates++
                it.filtered++
            }
            return
        }
        for (el in rawNames.take(8)) {
            counters?.let { it.rawCandidates++ }
            val entry = el as? JsonObject
            if (entry == null) {
                counters?.let { it.filtered++ }
                continue
            }
            val src = firstString(entry, "src")
            val zh = firstString(entry, "zh")
            val kind = firstString(entry, "kind")
            if (src == null || zh == null || kind == null || kind !in validKinds) {
                counters?.let { it.filtered++ }
                continue
            }
            if (!isProperName(src) || !isProperName(zh)) {
                counters?.let { it.filtered++ }
                continue
            }
            if (src in genericNames || zh in genericNames) {
                counters?.let { it.filtered++ }
                continue
            }
            if (!containsHan(zh) || src !in groupSrc || zh !in groupZh) {
                counters?.let { it.filtered++ }
                continue
            }
            if (out.any { it.src == src && it.zh == zh && it.kind == kind }) {
                counters?.let { it.deduplicated++ }
                continue
            }
            val evidence = "${excerpt(groupSrc, src)} → ${excerpt(groupZh, zh)}"
            out.add(NameEntry(src, zh, kind, evidence))
            if (out.size >= MAX_NAMES) break
        }
    }

    /** 兼容模型将 names 放在顶层对象 {"items":[...],"names":[...]} 时的专名提取，仍要求同页某组原文和译文逐字印证。 */
    private fun collectTopLevelNames(
        root: JsonElement,
        groups: List<ValidGroup>,
        out: MutableList<NameEntry>,
        counters: NameCollectCounters? = null,
    ) {
        val obj = root as? JsonObject ?: return
        val rawField = obj["names"] ?: return
        if (rawField is JsonNull) return
        val rawNames = rawField as? JsonArray
        if (rawNames == null) {
            counters?.let {
                it.rawCandidates++
                it.filtered++
            }
            return
        }
        if (groups.isEmpty() || out.size >= MAX_NAMES) return
        for (el in rawNames.take(MAX_NAMES)) {
            counters?.let { it.rawCandidates++ }
            val entry = el as? JsonObject
            if (entry == null) {
                counters?.let { it.filtered++ }
                continue
            }
            val src = firstString(entry, "src")
            val zh = firstString(entry, "zh")
            val kind = firstString(entry, "kind")
            if (src == null || zh == null || kind == null || kind !in validKinds) {
                counters?.let { it.filtered++ }
                continue
            }
            if (!isProperName(src) || !isProperName(zh)) {
                counters?.let { it.filtered++ }
                continue
            }
            if (src in genericNames || zh in genericNames) {
                counters?.let { it.filtered++ }
                continue
            }
            if (!containsHan(zh)) {
                counters?.let { it.filtered++ }
                continue
            }
            if (out.any { it.src == src && it.zh == zh && it.kind == kind }) {
                counters?.let { it.deduplicated++ }
                continue
            }
            val matched = groups.firstOrNull { g -> src in g.src && zh in g.zh }
            if (matched == null) {
                counters?.let { it.filtered++ }
                continue
            }
            val evidence = "${excerpt(matched.src, src)} → ${excerpt(matched.zh, zh)}"
            out.add(NameEntry(src, zh, kind, evidence))
            if (out.size >= MAX_NAMES) break
        }
    }

    private fun excerpt(text: String, term: String): String {
        val pos = text.indexOf(term)
        if (pos < 0) return text.take(24).replace(whitespaceRegex, " ")
        val start = maxOf(0, pos - 8)
        val end = minOf(text.length, pos + term.length + 12)
        return text.substring(start, end).replace(whitespaceRegex, " ")
    }

    private fun isProperName(word: String): Boolean {
        if (word.isEmpty()) return false
        if (isLatinOnlyWord(word)) {
            return isLatinProperName(word)
        }
        var count = 0
        var idx = 0
        while (idx < word.length) {
            val cp = word.codePointAt(idx)
            idx += Character.charCount(cp)
            count++
            if (count > 24) return false
            val ok = Character.isLetter(cp) || isCombiningMark(cp) ||
                cp == '·'.code || cp == '・'.code || cp == 'ー'.code
            if (!ok) return false
        }
        return count in 2..24
    }

    private fun isLatinOnlyWord(word: String): Boolean {
        var hasLatinLetter = false
        var idx = 0
        while (idx < word.length) {
            val cp = word.codePointAt(idx)
            idx += Character.charCount(cp)
            val script = Character.UnicodeScript.of(cp)
            when {
                script == Character.UnicodeScript.LATIN -> hasLatinLetter = true
                isCombiningMark(cp) || cp == ' '.code || cp == '-'.code || cp == '\''.code || cp == '’'.code -> Unit
                else -> return false
            }
        }
        return hasLatinLetter
    }

    private fun isLatinProperName(word: String): Boolean {
        if (word.length !in 2..36) return false
        if (word.first() == ' ' || word.last() == ' ' || word.first() == '-' || word.last() == '-') return false
        if ("  " in word || "--" in word) return false
        val lowered = word.lowercase()
        if (lowered in genericLatinNames) return false
        val tokens = lowered.split(' ')
        if (tokens.size !in 1..4) return false
        if (tokens.size == 1 && tokens[0].trim('-', '\'', '’') in genericLatinNames) return false
        return tokens.all { token -> token.any { ch -> ch.isLetter() } }
    }

    private fun isCombiningMark(cp: Int): Boolean = when (Character.getType(cp)) {
        Character.NON_SPACING_MARK.toInt(),
        Character.COMBINING_SPACING_MARK.toInt(),
        Character.ENCLOSING_MARK.toInt(),
        -> true
        else -> false
    }

    private fun containsHan(text: String): Boolean {
        var idx = 0
        while (idx < text.length) {
            val cp = text.codePointAt(idx)
            idx += Character.charCount(cp)
            if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN) return true
        }
        return false
    }

    private fun isHanOnly(text: String, minLen: Int, maxLen: Int): Boolean {
        var count = 0
        var idx = 0
        while (idx < text.length) {
            val cp = text.codePointAt(idx)
            idx += Character.charCount(cp)
            count++
            if (count > maxLen) return false
            if (Character.UnicodeScript.of(cp) != Character.UnicodeScript.HAN) return false
        }
        return count in minLen..maxLen
    }

    private fun visualObservations(
        rows: List<EvidenceRow>,
        names: List<NameEntry>,
        memory: JsonObject,
    ): List<ObservationEntry> {
        val people = names.filter { it.kind == "人物" }.mapTo(mutableSetOf()) { it.src }
        val fixedKeys = (memory["fixed"] as? JsonObject)?.keys.orEmpty()
        val learnedKeys = (memory["learned"] as? JsonObject)?.keys.orEmpty()
        val memoryChars = memory["characters"] as? JsonArray
        if (memoryChars != null) {
            for (el in memoryChars) {
                if (el is JsonPrimitive && el.isString) {
                    val key = el.content
                    if (key in fixedKeys || key in learnedKeys) people.add(key)
                }
            }
        }

        val pageText = rows.joinToString("\n") { it.src }
        val found = mutableListOf<ObservationEntry>()

        for ((groupIndex, row) in rows.withIndex()) {
            val facts = row.facts ?: continue
            for (el in facts.take(6)) {
                val entry = el as? JsonObject ?: continue
                val subject = firstString(entry, "subject") ?: continue
                val field = firstString(entry, "field") ?: continue
                val target = optionalStringOrEmpty(entry, "target") ?: continue
                val value = firstString(entry, "value") ?: continue
                val quote = firstString(entry, "quote") ?: continue
                val cue = firstString(entry, "cue") ?: continue
                val mode = firstString(entry, "mode") ?: continue

                if (field !in observationFields || subject !in people) continue
                if ((field in directedFields) != target.isNotEmpty()) continue
                if (target.isNotEmpty() && (target !in people || target == subject)) continue
                if (subject !in pageText && !(target.isNotEmpty() && target in pageText)) continue
                if (mode !in validModes || cue.isBlank() || cue.length > 50) continue
                if (quote.isBlank() || quote.length > 100 || quote !in row.src) continue
                if (uncertainRegex.containsMatchIn(row.src) ||
                    uncertainRegex.containsMatchIn(row.zh) ||
                    uncertainRegex.containsMatchIn(cue)
                ) {
                    continue
                }
                if (value.isEmpty() || value.length > 24) continue

                val alias = field == "别名" || field == "本名"
                if (alias) {
                    if (value != target) continue
                } else {
                    if (!isHanOnly(value, 1, 12)) continue
                }

                val inferred = mode != "明示" || subject !in quote || (target.isNotEmpty() && target !in quote)
                if (field == "性别") {
                    if (inferred || (value != "男" && value != "女")) continue
                    val targetRegex = if (value == "男") maleGenderRegex else femaleGenderRegex
                    val opposite = if (value == "男") "女" else "男"
                    val oppositeRegex = if (value == "男") femaleGenderRegex else maleGenderRegex
                    if (!targetRegex.containsMatchIn(quote)) continue
                    if (oppositeRegex.containsMatchIn(quote) || value !in row.zh || opposite in row.zh) continue
                }
                if (!inferred && !alias && field != "性别" && value !in row.zh) continue
                if (alias && (subject !in pageText || target !in pageText)) continue
                if (field == "关系" && !inferred &&
                    !relationParticleRegex.containsMatchIn(quote) && "的" !in row.zh
                ) {
                    continue
                }

                val fact = ObservationEntry(subject, field, target, value, quote, cue, groupIndex, inferred)
                val prevIdx = found.indexOfFirst {
                    it.subject == subject && it.field == field && it.target == target && it.value == value
                }
                if (prevIdx < 0) {
                    found.add(fact)
                } else if (found[prevIdx].inferred && !fact.inferred) {
                    found[prevIdx] = fact
                }
                if (found.size >= MAX_OBSERVATIONS) return found
            }
        }
        return found
    }

    private fun buildReviewWarnings(groups: List<ValidGroup>): List<Int> {
        val warnings = mutableListOf<Int>()
        for ((i, g) in groups.withIndex()) {
            if (foreignRunRegex.containsMatchIn(g.zh) ||
                (englishOnlyRegex.matches(g.src) && g.src == g.zh)
            ) {
                warnings.add(i)
            } else if (groups.subList(0, i).any { p -> p.src != g.src && p.zh == g.zh && g.zh.length > 9 }) {
                warnings.add(i)
            } else if (g.src.length > 25 && g.zh.length < 3) {
                warnings.add(i)
            }
        }
        return warnings
    }
}
