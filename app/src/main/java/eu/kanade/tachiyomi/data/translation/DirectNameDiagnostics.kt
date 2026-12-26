package eu.kanade.tachiyomi.data.translation

/**
 * Lightweight, in-memory-only auto-naming diagnostics for Direct API mode.
 *
 * Stores only page numbers, reason enums, and integer counts—never source/translated text,
 * never writes to disk or SharedPreferences, and never changes PC assistant behavior.
 */
internal object DirectNameDiagnostics {
    private const val MAX_TRACKED_PAGES = 64
    private const val MAX_TRACKED_MANGAS = 64

    enum class Reason {
        CACHE_HIT,
        PARTIAL_SKIPPED,
        CACHE_CLEARED,
        MISSING_NAMES_VERSION,
        MODEL_OMITTED_NAMES,
        FILTERED_BY_VALIDATOR,
        SKIPPED_FIXED_OR_REMOVED,
        SKIPPED_CAPACITY,
        UPDATED_EXISTING,
        RECORDED_NEW,
    }

    data class ExtractionSummary(
        val rawCandidates: Int,
        val filtered: Int,
        val deduplicated: Int,
        val kept: Int,
        val partial: Boolean,
    )

    data class RecordOutcome(
        val validatorKept: Int,
        val newlyAdded: Int,
        val updatedExisting: Int,
        val skippedFixedOrRemoved: Int,
        val skippedCapacity: Int,
    )

    data class PageDiagnostic(
        val pageNumber: Int,
        val reason: Reason,
        val rawCandidates: Int = 0,
        val filteredByValidator: Int = 0,
        val validatorKept: Int = 0,
        val newlyAdded: Int = 0,
        val updatedExisting: Int = 0,
        val skippedFixedOrRemoved: Int = 0,
        val skippedCapacity: Int = 0,
    ) {
        fun formatSummary(): String {
            val prefix = "最近直连译名（第 $pageNumber 页）："
            return when (reason) {
                Reason.CACHE_HIT -> "${prefix}命中本地缓存，未重新向模型提取译名"
                Reason.PARTIAL_SKIPPED -> "${prefix}本页为不完整结果（partial），已跳过译名写入"
                Reason.CACHE_CLEARED -> "${prefix}译页期间已清理缓存，本次未写入译名"
                Reason.MISSING_NAMES_VERSION -> "${prefix}直连结果缺少自动译名版本标记，未写入译名"
                Reason.MODEL_OMITTED_NAMES -> "${prefix}模型未返回 names 词条"
                Reason.FILTERED_BY_VALIDATOR ->
                    "${prefix}模型返回 $rawCandidates 条候选，全部被校验规则过滤（共 $filteredByValidator 条）"
                Reason.SKIPPED_FIXED_OR_REMOVED ->
                    "${prefix}模型返回 $validatorKept 条有效译名，均已在固定词表或移除名单中，未新增"
                Reason.SKIPPED_CAPACITY ->
                    "${prefix}译名库已达上限，本次跳过 $skippedCapacity 条新词条"
                Reason.UPDATED_EXISTING -> {
                    val filterNote = if (filteredByValidator > 0) "（另过滤 $filteredByValidator 条无效候选）" else ""
                    "${prefix}更新 $updatedExisting 条已有译名，无新增$filterNote"
                }
                Reason.RECORDED_NEW -> {
                    val filterNote = if (filteredByValidator > 0) "（另过滤 $filteredByValidator 条无效候选）" else ""
                    "${prefix}新增 $newlyAdded 条译名$filterNote"
                }
            }
        }
    }

    private val lock = Any()
    private val extractions = LinkedHashMap<String, ExtractionSummary>()
    private val latestByManga = LinkedHashMap<Long, PageDiagnostic>()

    fun validateNamesVersion(learning: Boolean, isDirect: Boolean, namesVersion: Int) {
        if (!learning || namesVersion == 1) return
        if (isDirect) {
            throw DirectVisionException("自动译名", "直连译文未包含自动译名版本标记，未写入译名")
        }
        error("请使用自动译名版电脑助手")
    }

    fun beginPage(imageHash: String) {
        if (imageHash.isEmpty()) return
        synchronized(lock) {
            extractions.remove(imageHash)
        }
    }

    fun recordExtraction(
        imageHash: String,
        rawCandidates: Int,
        filtered: Int,
        deduplicated: Int,
        kept: Int,
        partial: Boolean,
    ) {
        if (imageHash.isEmpty()) return
        synchronized(lock) {
            val prev = extractions.remove(imageHash)
            val merged = if (prev == null) {
                ExtractionSummary(
                    rawCandidates = rawCandidates,
                    filtered = filtered,
                    deduplicated = deduplicated,
                    kept = kept,
                    partial = partial,
                )
            } else {
                ExtractionSummary(
                    rawCandidates = prev.rawCandidates + rawCandidates,
                    filtered = prev.filtered + filtered,
                    deduplicated = prev.deduplicated + deduplicated,
                    kept = prev.kept + kept,
                    partial = prev.partial || partial,
                )
            }
            extractions[imageHash] = merged
            while (extractions.size > MAX_TRACKED_PAGES) {
                val oldestKey = extractions.entries.firstOrNull()?.key ?: break
                extractions.remove(oldestKey)
            }
        }
    }

    fun consumeExtraction(imageHash: String): ExtractionSummary? {
        if (imageHash.isEmpty()) return null
        synchronized(lock) {
            return extractions.remove(imageHash)
        }
    }

    fun clearPage(imageHash: String) {
        if (imageHash.isEmpty()) return
        synchronized(lock) {
            extractions.remove(imageHash)
        }
    }

    fun classifyRecordOutcome(
        replyNameSrcs: List<String>,
        fixedKeys: Set<String>,
        removedKeys: Set<String>,
        existingKeys: Set<String>,
        capacityLimit: Int = 500,
    ): RecordOutcome {
        val known = HashSet<String>(existingKeys)
        var newlyAdded = 0
        var updatedExisting = 0
        var skippedFixedOrRemoved = 0
        var skippedCapacity = 0

        for (src in replyNameSrcs) {
            if (src in fixedKeys || src in removedKeys) {
                skippedFixedOrRemoved++
            } else if (src in known) {
                updatedExisting++
            } else if (known.size < capacityLimit) {
                known.add(src)
                newlyAdded++
            } else {
                skippedCapacity++
            }
        }

        return RecordOutcome(
            validatorKept = replyNameSrcs.size,
            newlyAdded = newlyAdded,
            updatedExisting = updatedExisting,
            skippedFixedOrRemoved = skippedFixedOrRemoved,
            skippedCapacity = skippedCapacity,
        )
    }

    fun diagnose(
        pageNumber: Int,
        cached: Boolean,
        partial: Boolean,
        hasNamesVersion: Boolean,
        cacheCleared: Boolean,
        extraction: ExtractionSummary?,
        outcome: RecordOutcome? = null,
    ): PageDiagnostic {
        if (cached) {
            return PageDiagnostic(pageNumber = pageNumber, reason = Reason.CACHE_HIT)
        }
        if (partial) {
            return PageDiagnostic(
                pageNumber = pageNumber,
                reason = Reason.PARTIAL_SKIPPED,
                rawCandidates = extraction?.rawCandidates ?: 0,
                filteredByValidator = extraction?.filtered ?: 0,
            )
        }
        if (!hasNamesVersion) {
            return PageDiagnostic(
                pageNumber = pageNumber,
                reason = Reason.MISSING_NAMES_VERSION,
                rawCandidates = extraction?.rawCandidates ?: 0,
                filteredByValidator = extraction?.filtered ?: 0,
            )
        }
        if (cacheCleared) {
            return PageDiagnostic(
                pageNumber = pageNumber,
                reason = Reason.CACHE_CLEARED,
                rawCandidates = extraction?.rawCandidates ?: 0,
                filteredByValidator = extraction?.filtered ?: 0,
            )
        }

        val validatorKept = outcome?.validatorKept ?: extraction?.kept ?: 0
        val newlyAdded = outcome?.newlyAdded ?: 0
        val updatedExisting = outcome?.updatedExisting ?: 0
        val skippedFixedOrRemoved = outcome?.skippedFixedOrRemoved ?: 0
        val skippedCapacity = outcome?.skippedCapacity ?: 0
        val rawCandidates = extraction?.rawCandidates ?: validatorKept
        val filteredByValidator = extraction?.filtered ?: 0

        val reason = when {
            newlyAdded > 0 -> Reason.RECORDED_NEW
            updatedExisting > 0 -> Reason.UPDATED_EXISTING
            validatorKept > 0 && skippedCapacity > 0 && skippedFixedOrRemoved == 0 -> Reason.SKIPPED_CAPACITY
            validatorKept > 0 -> Reason.SKIPPED_FIXED_OR_REMOVED
            rawCandidates > 0 && filteredByValidator > 0 -> Reason.FILTERED_BY_VALIDATOR
            else -> Reason.MODEL_OMITTED_NAMES
        }

        return PageDiagnostic(
            pageNumber = pageNumber,
            reason = reason,
            rawCandidates = rawCandidates,
            filteredByValidator = filteredByValidator,
            validatorKept = validatorKept,
            newlyAdded = newlyAdded,
            updatedExisting = updatedExisting,
            skippedFixedOrRemoved = skippedFixedOrRemoved,
            skippedCapacity = skippedCapacity,
        )
    }

    fun record(mangaId: Long, diagnostic: PageDiagnostic) {
        if (mangaId <= 0L) return
        synchronized(lock) {
            latestByManga.remove(mangaId)
            latestByManga[mangaId] = diagnostic
            while (latestByManga.size > MAX_TRACKED_MANGAS) {
                val oldestKey = latestByManga.entries.firstOrNull()?.key ?: break
                latestByManga.remove(oldestKey)
            }
        }
    }

    fun latest(mangaId: Long): PageDiagnostic? = synchronized(lock) { latestByManga[mangaId] }

    fun formatLatest(mangaId: Long): String? = latest(mangaId)?.formatSummary()

    internal fun resetForTest() {
        synchronized(lock) {
            extractions.clear()
            latestByManga.clear()
        }
    }
}
