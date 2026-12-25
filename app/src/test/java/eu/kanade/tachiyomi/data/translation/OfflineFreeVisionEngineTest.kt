package eu.kanade.tachiyomi.data.translation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OfflineFreeVisionEngineTest {

    @Test
    fun `VisionMode and OfflineSourceLang round-trip cleanly`() {
        assertEquals(VisionMode.OFFLINE_FREE, VisionMode.fromId("offline"))
        assertEquals(VisionMode.DIRECT_API, VisionMode.fromId("direct"))
        assertEquals(VisionMode.DIRECT_API, VisionMode.fromId("unknown"))

        assertEquals(OfflineSourceLang.AUTO, OfflineSourceLang.fromId(null))
        assertEquals(OfflineSourceLang.JAPANESE, OfflineSourceLang.fromId("ja"))
        assertEquals(OfflineSourceLang.KOREAN, OfflineSourceLang.fromId("ko"))
        assertEquals(OfflineSourceLang.ENGLISH, OfflineSourceLang.fromId("en"))
    }

    @Test
    fun `assembleBubbleLines orders vertical Japanese right-to-left and joins English with spaces`() {
        val jaCols = listOf(
            OfflineFreeVisionEngine.OcrLineBox("食べないの？", left = 10, top = 12, right = 34, bottom = 120),
            OfflineFreeVisionEngine.OcrLineBox("それ", left = 46, top = 10, right = 68, bottom = 90),
        )
        assertEquals("それ食べないの？", OfflineFreeVisionEngine.assembleBubbleLines(jaCols, verticalJapanese = true))

        val enLines = listOf(
            OfflineFreeVisionEngine.OcrLineBox("Wait, don't", left = 8, top = 10, right = 120, bottom = 32),
            OfflineFreeVisionEngine.OcrLineBox("give up yet!", left = 10, top = 38, right = 122, bottom = 60),
        )
        assertEquals("Wait, don't give up yet!", OfflineFreeVisionEngine.assembleBubbleLines(enLines, verticalJapanese = false))

        val hyphenated = listOf(
            OfflineFreeVisionEngine.OcrLineBox("unbeliev-", left = 5, top = 10, right = 90, bottom = 30),
            OfflineFreeVisionEngine.OcrLineBox("able!", left = 5, top = 34, right = 60, bottom = 54),
        )
        assertEquals("unbelievable!", OfflineFreeVisionEngine.assembleBubbleLines(hyphenated, verticalJapanese = false))
    }

    @Test
    fun `detectTranslateLang identifies Japanese Korean English and respects explicit override`() {
        assertEquals("ja", OfflineFreeVisionEngine.detectTranslateLang("それ食べないの？", OfflineSourceLang.AUTO, ""))
        assertEquals("ko", OfflineFreeVisionEngine.detectTranslateLang("괜찮아? 가자!", OfflineSourceLang.AUTO, ""))
        assertEquals("en", OfflineFreeVisionEngine.detectTranslateLang("Let's go back to the future!", OfflineSourceLang.AUTO, ""))
        assertEquals("en", OfflineFreeVisionEngine.detectTranslateLang("123", OfflineSourceLang.AUTO, "en"))
        assertEquals("ko", OfflineFreeVisionEngine.detectTranslateLang("Hello", OfflineSourceLang.KOREAN, "en"))
    }

    @Test
    fun `isLikelyNoiseOrSfx filters free-art katakana SFX while keeping real bubble dialogue`() {
        assertTrue(OfflineFreeVisionEngine.isLikelyNoiseOrSfx("   ", DirectVisionRegionDetector.KIND_TEXT_BUBBLE))
        assertTrue(OfflineFreeVisionEngine.isLikelyNoiseOrSfx("……！？", DirectVisionRegionDetector.KIND_TEXT_BUBBLE))
        assertTrue(OfflineFreeVisionEngine.isLikelyNoiseOrSfx("ドンッ", DirectVisionRegionDetector.KIND_TEXT_FREE))
        assertTrue(OfflineFreeVisionEngine.isLikelyNoiseOrSfx("ゴゴゴ", DirectVisionRegionDetector.KIND_TEXT_FREE))
        assertFalse(OfflineFreeVisionEngine.isLikelyNoiseOrSfx("え？", DirectVisionRegionDetector.KIND_TEXT_BUBBLE))
        assertFalse(OfflineFreeVisionEngine.isLikelyNoiseOrSfx("イヴ！", DirectVisionRegionDetector.KIND_TEXT_BUBBLE))
        assertFalse(OfflineFreeVisionEngine.isLikelyNoiseOrSfx("Go!", DirectVisionRegionDetector.KIND_TEXT_BUBBLE))
    }

    @Test
    fun `normalizeTranslatedText and applyGlossaryHint clean spacing and preserve fixed terms`() {
        assertEquals(
            "伊芙，那个你不吃吗？",
            OfflineFreeVisionEngine.normalizeTranslatedText("src", "伊芙 ， 那个你不吃吗 ？"),
        )
        val terms = listOf("イヴ" to "伊芙")
        assertEquals(
            "伊芙好温柔！",
            OfflineFreeVisionEngine.applyGlossaryHint("イヴ好温柔！", "イヴ優しい！", terms),
        )
    }

    @Test
    fun `predownloadTargets in AUTO mode includes Japanese Korean and English`() {
        val codes = OfflineFreeVisionEngine.predownloadTargets(OfflineSourceLang.AUTO).map { it.second }
        assertEquals(listOf("ja", "ko", "en"), codes)
        assertEquals(listOf("ko"), OfflineFreeVisionEngine.predownloadTargets(OfflineSourceLang.KOREAN).map { it.second })
    }

    @Test
    fun `offline cache keys incorporate mangaId and glossary revision when fixed terms exist`() {
        assertEquals(
            "offline-v1-auto",
            VisionPage.offlineCacheKey(OfflineSourceLang.AUTO, mangaId = 42L, hasTerms = false, visionRevision = "rev1"),
        )
        val rev1Key = VisionPage.offlineCacheKey(OfflineSourceLang.AUTO, mangaId = 42L, hasTerms = true, visionRevision = "rev1")
        val rev2Key = VisionPage.offlineCacheKey(OfflineSourceLang.AUTO, mangaId = 42L, hasTerms = true, visionRevision = "rev2")
        assertEquals("offline-v1-auto-42-rev1", rev1Key)
        assertEquals("offline-v1-auto-42-rev2", rev2Key)

        val restoreRev2 = VisionPage.offlineRestorePrefixes(mangaId = 42L, hasTerms = true, visionRevision = "rev2")
        assertTrue(rev2Key in restoreRev2)
        assertFalse(rev1Key in restoreRev2)
    }

    @Test
    fun `buildOfflineReplyJson marks partial true when OCR failures occurred`() {
        val groups = listOf(
            OfflineFreeVisionEngine.TranslatedGroup(
                box = intArrayOf(10, 20, 80, 90),
                src = "はい",
                zh = "好的",
            ),
        )
        val partialJson = kotlinx.serialization.json.Json.parseToJsonElement(
            OfflineFreeVisionEngine.buildOfflineReplyJson("hash1", "rtdetr", groups, partial = true),
        ) as kotlinx.serialization.json.JsonObject
        assertEquals("true", partialJson["partial"].toString())

        val completeJson = kotlinx.serialization.json.Json.parseToJsonElement(
            OfflineFreeVisionEngine.buildOfflineReplyJson("hash1", "rtdetr", groups, partial = false),
        ) as kotlinx.serialization.json.JsonObject
        assertEquals("false", completeJson["partial"].toString())
    }
}
