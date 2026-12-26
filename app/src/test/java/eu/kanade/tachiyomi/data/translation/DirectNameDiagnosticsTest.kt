package eu.kanade.tachiyomi.data.translation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class DirectNameDiagnosticsTest {

    @BeforeEach
    fun setUp() {
        DirectNameDiagnostics.resetForTest()
    }

    @Test
    fun `validateNamesVersion preserves PC assistant error and avoids PC assistant error in direct mode`() {
        // PC mode keeps exact legacy error message
        val pcEx = assertThrows(IllegalStateException::class.java) {
            DirectNameDiagnostics.validateNamesVersion(learning = true, isDirect = false, namesVersion = 0)
        }
        assertEquals("请使用自动译名版电脑助手", pcEx.message)

        // Direct mode throws DirectVisionException without mentioning PC assistant
        val directEx = assertThrows(DirectVisionException::class.java) {
            DirectNameDiagnostics.validateNamesVersion(learning = true, isDirect = true, namesVersion = 0)
        }
        assertFalse(directEx.userMessage.contains("电脑助手"))
        assertTrue(directEx.userMessage.contains("自动译名"))

        // Valid version or disabled learning passes in both modes
        DirectNameDiagnostics.validateNamesVersion(learning = true, isDirect = false, namesVersion = 1)
        DirectNameDiagnostics.validateNamesVersion(learning = true, isDirect = true, namesVersion = 1)
        DirectNameDiagnostics.validateNamesVersion(learning = false, isDirect = true, namesVersion = 0)
        DirectNameDiagnostics.validateNamesVersion(learning = false, isDirect = false, namesVersion = 0)
    }

    @Test
    fun `diagnose distinguishes cache hit partial cache cleared missing version omitted names filtered and recorded`() {
        // Cache hit
        val cacheDiag = DirectNameDiagnostics.diagnose(
            pageNumber = 3,
            cached = true,
            partial = false,
            hasNamesVersion = true,
            cacheCleared = false,
            extraction = null,
            outcome = null,
        )
        assertEquals(DirectNameDiagnostics.Reason.CACHE_HIT, cacheDiag.reason)
        assertTrue(cacheDiag.formatSummary().contains("缓存"))

        // Partial skipped
        val partialDiag = DirectNameDiagnostics.diagnose(
            pageNumber = 4,
            cached = false,
            partial = true,
            hasNamesVersion = true,
            cacheCleared = false,
            extraction = DirectNameDiagnostics.ExtractionSummary(rawCandidates = 2, filtered = 0, deduplicated = 0, kept = 0, partial = true),
            outcome = null,
        )
        assertEquals(DirectNameDiagnostics.Reason.PARTIAL_SKIPPED, partialDiag.reason)
        assertTrue(partialDiag.formatSummary().contains("partial"))

        // Cache cleared mid-flight
        val clearedDiag = DirectNameDiagnostics.diagnose(
            pageNumber = 5,
            cached = false,
            partial = false,
            hasNamesVersion = true,
            cacheCleared = true,
            extraction = null,
            outcome = null,
        )
        assertEquals(DirectNameDiagnostics.Reason.CACHE_CLEARED, clearedDiag.reason)
        assertTrue(clearedDiag.formatSummary().contains("清理缓存"))

        // Missing namesVersion
        val missingVersionDiag = DirectNameDiagnostics.diagnose(
            pageNumber = 6,
            cached = false,
            partial = false,
            hasNamesVersion = false,
            cacheCleared = false,
            extraction = null,
            outcome = null,
        )
        assertEquals(DirectNameDiagnostics.Reason.MISSING_NAMES_VERSION, missingVersionDiag.reason)
        assertFalse(missingVersionDiag.formatSummary().contains("电脑助手"))

        // Model omitted names array / returned 0 candidates
        val omittedDiag = DirectNameDiagnostics.diagnose(
            pageNumber = 7,
            cached = false,
            partial = false,
            hasNamesVersion = true,
            cacheCleared = false,
            extraction = DirectNameDiagnostics.ExtractionSummary(rawCandidates = 0, filtered = 0, deduplicated = 0, kept = 0, partial = false),
            outcome = DirectNameDiagnostics.RecordOutcome(validatorKept = 0, newlyAdded = 0, updatedExisting = 0, skippedFixedOrRemoved = 0, skippedCapacity = 0),
        )
        assertEquals(DirectNameDiagnostics.Reason.MODEL_OMITTED_NAMES, omittedDiag.reason)
        assertTrue(omittedDiag.formatSummary().contains("未返回"))

        // Model returned candidates, all filtered by validator rules
        val filteredDiag = DirectNameDiagnostics.diagnose(
            pageNumber = 8,
            cached = false,
            partial = false,
            hasNamesVersion = true,
            cacheCleared = false,
            extraction = DirectNameDiagnostics.ExtractionSummary(rawCandidates = 3, filtered = 3, deduplicated = 0, kept = 0, partial = false),
            outcome = DirectNameDiagnostics.RecordOutcome(validatorKept = 0, newlyAdded = 0, updatedExisting = 0, skippedFixedOrRemoved = 0, skippedCapacity = 0),
        )
        assertEquals(DirectNameDiagnostics.Reason.FILTERED_BY_VALIDATOR, filteredDiag.reason)
        assertTrue(filteredDiag.formatSummary().contains("过滤"))
        assertTrue(filteredDiag.formatSummary().contains("3"))

        // Validator kept names, but all were already in fixed glossary or removed list
        val fixedOrRemovedDiag = DirectNameDiagnostics.diagnose(
            pageNumber = 9,
            cached = false,
            partial = false,
            hasNamesVersion = true,
            cacheCleared = false,
            extraction = DirectNameDiagnostics.ExtractionSummary(rawCandidates = 2, filtered = 0, deduplicated = 0, kept = 2, partial = false),
            outcome = DirectNameDiagnostics.RecordOutcome(validatorKept = 2, newlyAdded = 0, updatedExisting = 0, skippedFixedOrRemoved = 2, skippedCapacity = 0),
        )
        assertEquals(DirectNameDiagnostics.Reason.SKIPPED_FIXED_OR_REMOVED, fixedOrRemovedDiag.reason)
        assertTrue(fixedOrRemovedDiag.formatSummary().contains("固定"))

        // Updated existing recorded names
        val updatedDiag = DirectNameDiagnostics.diagnose(
            pageNumber = 10,
            cached = false,
            partial = false,
            hasNamesVersion = true,
            cacheCleared = false,
            extraction = DirectNameDiagnostics.ExtractionSummary(rawCandidates = 1, filtered = 0, deduplicated = 0, kept = 1, partial = false),
            outcome = DirectNameDiagnostics.RecordOutcome(validatorKept = 1, newlyAdded = 0, updatedExisting = 1, skippedFixedOrRemoved = 0, skippedCapacity = 0),
        )
        assertEquals(DirectNameDiagnostics.Reason.UPDATED_EXISTING, updatedDiag.reason)
        assertTrue(updatedDiag.formatSummary().contains("已有"))

        // Recorded new names
        val recordedDiag = DirectNameDiagnostics.diagnose(
            pageNumber = 11,
            cached = false,
            partial = false,
            hasNamesVersion = true,
            cacheCleared = false,
            extraction = DirectNameDiagnostics.ExtractionSummary(rawCandidates = 3, filtered = 1, deduplicated = 0, kept = 2, partial = false),
            outcome = DirectNameDiagnostics.RecordOutcome(validatorKept = 2, newlyAdded = 2, updatedExisting = 0, skippedFixedOrRemoved = 0, skippedCapacity = 0),
        )
        assertEquals(DirectNameDiagnostics.Reason.RECORDED_NEW, recordedDiag.reason)
        assertTrue(recordedDiag.formatSummary().contains("新增 2"))
        assertTrue(recordedDiag.formatSummary().contains("过滤 1"))
    }

    @Test
    fun `validator feeds extraction counters accurately and diagnostic summary never leaks source text`() {
        val hashOmitted = "1111111111111111111111111111111111111111111111111111111111111111"
        val hashFiltered = "2222222222222222222222222222222222222222222222222222222222222222"
        val regions = listOf(
            DetectedBox(1, intArrayOf(40, 40, 320, 220), DirectVisionRegionDetector.KIND_TEXT_BUBBLE, 0.91f),
        )
        val memoryJson = """{"visualFacts":true,"fixed":{},"learned":{}}"""

        // Case 1: Model omits names array
        DirectNameDiagnostics.beginPage(hashOmitted)
        DirectVisionValidator.buildMarkedReplyJson(
            rawModelText = """{"items":[{"id":1,"src":"SECRET_RAW_TOKEN_A","zh":"普通对白"}]}""",
            detectedRegions = regions,
            w = 800,
            h = 1200,
            imageHash = hashOmitted,
            model = "fictional-vl-1",
            regionSource = RtDetrComicDetector.SOURCE_ID,
            memoryJson = memoryJson,
        )
        val omittedSummary = DirectNameDiagnostics.consumeExtraction(hashOmitted)
        assertEquals(0, omittedSummary?.rawCandidates)
        assertEquals(0, omittedSummary?.filtered)
        assertEquals(0, omittedSummary?.kept)

        // Case 2: Model emits names that are all filtered out (generic + ungrounded)
        DirectNameDiagnostics.beginPage(hashFiltered)
        DirectVisionValidator.buildMarkedReplyJson(
            rawModelText = """
                {
                  "items": [
                    {
                      "id": 1,
                      "src": "SECRET_RAW_TOKEN_B",
                      "zh": "哥哥快看",
                      "names": [
                        {"src": "哥哥", "zh": "哥哥", "kind": "人物"},
                        {"src": "GHOST_NAME", "zh": "幻觉角色", "kind": "人物"}
                      ]
                    }
                  ]
                }
            """.trimIndent(),
            detectedRegions = regions,
            w = 800,
            h = 1200,
            imageHash = hashFiltered,
            model = "fictional-vl-1",
            regionSource = RtDetrComicDetector.SOURCE_ID,
            memoryJson = memoryJson,
        )
        val filteredSummary = DirectNameDiagnostics.consumeExtraction(hashFiltered)
        assertEquals(2, filteredSummary?.rawCandidates)
        assertEquals(2, filteredSummary?.filtered)
        assertEquals(0, filteredSummary?.kept)

        val diag = DirectNameDiagnostics.diagnose(
            pageNumber = 2,
            cached = false,
            partial = false,
            hasNamesVersion = true,
            cacheCleared = false,
            extraction = filteredSummary,
            outcome = DirectNameDiagnostics.classifyRecordOutcome(
                replyNameSrcs = emptyList(),
                fixedKeys = emptySet(),
                removedKeys = emptySet(),
                existingKeys = emptySet(),
            ),
        )
        DirectNameDiagnostics.record(mangaId = 777L, diagnostic = diag)
        val rendered = DirectNameDiagnostics.formatLatest(777L)
        assertTrue(rendered != null && rendered.contains("过滤"))
        assertFalse(rendered!!.contains("SECRET_RAW_TOKEN_B"))
        assertFalse(rendered.contains("GHOST_NAME"))
        assertNull(DirectNameDiagnostics.formatLatest(888L))
    }

    @Test
    fun `classifyRecordOutcome accounts for fixed removed existing new and capacity limit`() {
        val outcome = DirectNameDiagnostics.classifyRecordOutcome(
            replyNameSrcs = listOf("FixedHero", "RemovedFoe", "KnownAlly", "FreshLead", "FreshLead", "OverflowChar"),
            fixedKeys = setOf("FixedHero"),
            removedKeys = setOf("RemovedFoe"),
            existingKeys = setOf("KnownAlly"),
            capacityLimit = 2,
        )
        assertEquals(6, outcome.validatorKept)
        assertEquals(2, outcome.skippedFixedOrRemoved)
        assertEquals(2, outcome.updatedExisting) // KnownAlly + second occurrence of FreshLead
        assertEquals(1, outcome.newlyAdded) // first occurrence of FreshLead fills cap 1 -> 2
        assertEquals(1, outcome.skippedCapacity) // OverflowChar exceeds cap=2
    }
}
