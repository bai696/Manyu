package eu.kanade.tachiyomi.diagnostics

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import eu.kanade.tachiyomi.data.translation.ManyuRenderIndex
import eu.kanade.tachiyomi.data.translation.ManyuTranslation
import eu.kanade.tachiyomi.data.translation.writeAtomically
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import li.joye.yakuyomi.engine.PageAnalysis
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.PageStats
import li.joye.yakuyomi.engine.Pt
import li.joye.yakuyomi.engine.TextLine
import li.joye.yakuyomi.engine.TextRegion
import li.joye.yakuyomi.engine.TranslationEngine
import tachiyomi.domain.chapter.model.Chapter
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

internal object TranslationAlphaChecks {
    private enum class Fault { NONE, BEFORE_LAYOUT, DURING_LAYOUT }

    suspend fun run(context: Context, root: File, engine: TranslationEngine, stats: MutableList<String>) {
        val source = Bitmap.createBitmap(202, 130, Bitmap.Config.ARGB_8888)
        val mask = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        val paint = Paint()
        fun rectangle(bitmap: Bitmap, left: Float, top: Float, right: Float, bottom: Float, color: Int) {
            paint.color = color
            Canvas(bitmap).drawRect(left, top, right, bottom, paint)
        }

        fun region(left: Float, top: Float, right: Float, bottom: Float, target: String): TextRegion {
            val quad = listOf(Pt(left, top), Pt(right, top), Pt(right, bottom), Pt(left, bottom))
            val line = TextLine(quad, 1f).apply { text = "原文" }
            return TextRegion(
                listOf(line), "h", 0f, (left + right) / 2, (top + bottom) / 2, right - left, bottom - top,
            ).apply { translatedText = target }
        }
        try {
            source.eraseColor(Color.BLACK)
            mask.eraseColor(Color.BLACK)
            rectangle(source, 10f, 10f, 91f, 115f, Color.WHITE)
            rectangle(source, 111f, 10f, 192f, 115f, Color.WHITE)
            rectangle(source, 91f, 38f, 111f, 45f, Color.WHITE)
            rectangle(source, 21f, 57f, 79f, 64f, Color.BLACK)
            rectangle(source, 123f, 57f, 181f, 64f, Color.BLACK)
            rectangle(mask, 21f, 57f, 79f, 64f, Color.WHITE)
            rectangle(mask, 123f, 57f, 181f, 64f, Color.WHITE)
            val left = region(18f, 51f, 82f, 73f, "甲")
            val right = region(120f, 51f, 184f, 73f, "乙")
            val original = source.copy(Bitmap.Config.ARGB_8888, false)
            try {
                suspend fun expectOriginal(
                    name: String,
                    vararg regions: TextRegion,
                    input: Bitmap = source,
                    inputMask: Bitmap = mask,
                ) {
                    android.util.Log.i("ManyuBubbleLayout", "fixture=$name")
                    val snapshot = input.copy(Bitmap.Config.ARGB_8888, false)
                    val image = engine.renderCached(input, PageAnalysis(inputMask, regions.toList()))
                    try {
                        check(image == null && input.sameAs(snapshot)) { "$name failed: did not preserve original" }
                        stats += "$name PASS original pixels intact"
                    } finally {
                        image?.recycle()
                        snapshot.recycle()
                    }
                }
                expectOriginal("alpha-all-unsafe", region(18f, 51f, 82f, 73f, "甲".repeat(1024)))
                expectOriginal("alpha-missing", left, region(120f, 51f, 184f, 73f, ""))
                expectOriginal("alpha-duplicate", left, left, right)
                expectOriginal("alpha-cross-petal", left, right, region(30f, 53f, 170f, 67f, "跨瓣"))
                expectOriginal("alpha-layout-failed", left, region(120f, 51f, 184f, 73f, "乙".repeat(1024)))
                expectOriginal("beta-single-source-crossing", region(22f, 28f, 179f, 91f, "跨瓣"))
                val interrupted = source.copy(Bitmap.Config.ARGB_8888, true)
                try {
                    rectangle(interrupted, 94f, 38f, 108f, 45f, Color.BLACK)
                    expectOriginal(
                        "gamma-interrupted-neck-partial", left, region(120f, 51f, 184f, 73f, "乙".repeat(1024)),
                        input = interrupted,
                    )
                    android.util.Log.i("ManyuBubbleLayout", "fixture=gamma-interrupted-neck-both")
                    val result = checkNotNull(engine.renderCached(interrupted, PageAnalysis(mask, listOf(left, right))))
                    try {
                        check(result.getPixel(25, 60) != interrupted.getPixel(25, 60))
                        check(result.getPixel(125, 60) != interrupted.getPixel(125, 60))
                        for (y in 38 until 45) {
                            for (x in 91 until 111) {
                                check(result.getPixel(x, y) == interrupted.getPixel(x, y))
                            }
                        }
                        stats += "gamma-interrupted-neck-both PASS both sides placed; neck pixels intact"
                    } finally {
                        result.recycle()
                    }
                } finally {
                    interrupted.recycle()
                }
                val thick = source.copy(Bitmap.Config.ARGB_8888, true)
                val thickMask = mask.copy(Bitmap.Config.ARGB_8888, true)
                try {
                    rectangle(thick, 21f, 55f, 79f, 69f, Color.BLACK)
                    rectangle(thick, 123f, 55f, 181f, 69f, Color.BLACK)
                    rectangle(thickMask, 21f, 55f, 79f, 69f, Color.WHITE)
                    rectangle(thickMask, 123f, 55f, 181f, 69f, Color.WHITE)
                    expectOriginal(
                        "beta-alpha-thick-neck-missing-petal",
                        left, region(120f, 51f, 184f, 73f, ""), input = thick, inputMask = thickMask,
                    )
                } finally {
                    thick.recycle()
                    thickMask.recycle()
                }
                android.util.Log.i("ManyuBubbleLayout", "fixture=alpha-filtered-petal")
                check(engine.renderCached(source, PageAnalysis(mask, listOf(left), listOf(left, right))) == null)
                check(source.sameAs(original))
                stats += "alpha-filtered-petal PASS original pixels intact"

                suspend fun expectPlaced(name: String, regions: List<TextRegion>, both: Boolean) {
                    android.util.Log.i("ManyuBubbleLayout", "fixture=$name")
                    val result = checkNotNull(engine.renderCached(source, PageAnalysis(mask, regions))) { name }
                    try {
                        check(result.getPixel(25, 60) != original.getPixel(25, 60)) { "$name left" }
                        check((result.getPixel(125, 60) != original.getPixel(125, 60)) == both) { "$name right" }
                        check(source.sameAs(original))
                        File(root, "$name.png").writeAtomically {
                            check(result.compress(Bitmap.CompressFormat.PNG, 100, it))
                        }
                        stats += "$name PASS"
                    } finally {
                        result.recycle()
                    }
                }
                expectPlaced("alpha-two-petals", listOf(left, right), both = true)
                expectPlaced("alpha-single-petal", listOf(left), both = false)
                assertGlyphMapping(source, mask, engine, left, right, stats)
                assertNoCache(context, root, original, stats)
                for (fault in Fault.entries) {
                    assertMaterialReuse(context, root, original, mask, left, right, engine, fault, stats)
                }
            } finally {
                original.recycle()
            }
        } finally {
            source.recycle()
            mask.recycle()
        }
    }

    private suspend fun assertGlyphMapping(
        source: Bitmap,
        mask: Bitmap,
        engine: TranslationEngine,
        left: TextRegion,
        right: TextRegion,
        stats: MutableList<String>,
    ) {
        val analysis = PageAnalysis(mask, listOf(left, right))
        val original = checkNotNull(engine.renderCached(source, analysis))
        try {
            for ((petal, changesLeft) in listOf(left to true, right to false)) {
                val previous = petal.translatedText
                try {
                    petal.translatedText = "中"
                    val changed = checkNotNull(engine.renderCached(source, analysis))
                    try {
                        var leftDifferences = 0
                        var rightDifferences = 0
                        for (y in 0 until source.height) {
                            for (x in 0 until source.width) {
                                if (original.getPixel(x, y) == changed.getPixel(x, y)) continue
                                if (x < source.width / 2) leftDifferences++ else rightDifferences++
                            }
                        }
                        check((leftDifferences > 0) == changesLeft && (rightDifferences > 0) != changesLeft)
                    } finally {
                        changed.recycle()
                    }
                } finally {
                    petal.translatedText = previous
                }
            }
            stats += "alpha-glyph-mapping PASS changing either translation only changes its own petal"
        } finally {
            original.recycle()
        }
    }

    private suspend fun assertNoCache(context: Context, root: File, page: Bitmap, stats: MutableList<String>) {
        val storage = java.nio.file.Files.createTempDirectory(root.toPath(), "alpha-cache-").toFile()
        val prefs = context.getSharedPreferences(storage.name, Context.MODE_PRIVATE)
        try {
            val original = ByteArrayOutputStream().use {
                check(page.compress(Bitmap.CompressFormat.PNG, 100, it))
                it.toByteArray()
            }
            val readerPage = ReaderPage(0).apply {
                chapter = ReaderChapter(Chapter.create().copy(id = 10001, mangaId = 10002))
            }
            val stub = object : TranslationEngine {
                override suspend fun translatePage(
                    page: Bitmap, context: List<Pair<String, String>>, commitAnalysis: suspend (PageAnalysis) -> Boolean,
                ) =
                    PageResult.Skipped("No safely placed bubbles", PageStats(1, 1, 0, 0, 0, 0, 0, 0))
                override suspend fun renderCached(page: Bitmap, analysis: PageAnalysis): Bitmap? = null
                override fun close() = Unit
                override fun warmUp() = Unit
            }
            val index = ManyuRenderIndex(File(storage, "pages"), File(storage, "pages-v2.tsv"))
            val translation = ManyuTranslation(context, storage, prefs, index)
            val result = translation.translate(readerPage, { ByteArrayInputStream(original) }, "alpha-check", emptyList()) { stub }
            check(result != null && result.image == null)
            check(storage.walkTopDown().none { it.isFile }) { "Unexpected cache output" }
            check(readerPage.translatedImage.value == null)
            stats += "alpha-cache-integration PASS no material, JPEG, index or skip marker"
        } finally {
            context.deleteSharedPreferences(storage.name)
            storage.deleteRecursively()
        }
    }

    private suspend fun assertMaterialReuse(
        context: Context,
        root: File,
        page: Bitmap,
        mask: Bitmap,
        translated: TextRegion,
        filtered: TextRegion,
        engine: TranslationEngine,
        fault: Fault,
        stats: MutableList<String>,
    ) {
        val storage = java.nio.file.Files.createTempDirectory(root.toPath(), "beta-cache-").toFile()
        val prefs = context.getSharedPreferences(storage.name, Context.MODE_PRIVATE)
        val pages = File(storage, "pages")
        val indexFile = File(storage, "pages-v2.tsv")
        val original = ByteArrayOutputStream().use {
            check(page.compress(Bitmap.CompressFormat.PNG, 100, it))
            it.toByteArray()
        }
        val readerPage = ReaderPage(0).apply {
            chapter = ReaderChapter(Chapter.create().copy(id = 10003, mangaId = 10002))
        }
        fun reader() = ManyuTranslation(context, storage, prefs, ManyuRenderIndex(pages, indexFile))
        var translateCalls = 0
        var redrawCalls = 0
        val stub = object : TranslationEngine {
            override suspend fun translatePage(
                page: Bitmap, context: List<Pair<String, String>>, commitAnalysis: suspend (PageAnalysis) -> Boolean,
            ): PageResult {
                check(translateCalls++ == 0)
                val analysis = PageAnalysis(
                    mask.copy(Bitmap.Config.ARGB_8888, false), listOf(translated), listOf(translated, filtered),
                )
                check(commitAnalysis(analysis))
                if (fault != Fault.NONE) {
                    try {
                        if (fault == Fault.BEFORE_LAYOUT) error("Injected before layout")
                        // Force a real renderer failure on its first mask read after committing a healthy copy.
                        analysis.mask.recycle()
                        val failure = runCatching {
                            engine.renderCached(page, PageAnalysis(analysis.mask, listOf(translated)))?.recycle()
                        }.exceptionOrNull()
                        check(failure is IllegalStateException && failure.message.orEmpty().contains("recycled", true))
                        throw failure
                    } finally {
                        if (!analysis.mask.isRecycled) analysis.mask.recycle()
                    }
                }
                return PageResult.Skipped(
                    "No safely placed bubbles", PageStats(2, 2, 1, 0, 0, 0, 0, 0),
                    analysis,
                )
            }

            override suspend fun renderCached(page: Bitmap, analysis: PageAnalysis): Bitmap? {
                redrawCalls++
                check(analysis.mask.sameAs(mask))
                check(analysis.regions.map { it.translatedText } == listOf(translated.translatedText))
                check(analysis.recognizedRegions.map { it.translatedText } == listOf(translated.translatedText, filtered.translatedText))
                return null
            }

            override fun close() = Unit
            override fun warmUp() = Unit
        }
        try {
            suspend fun read() = reader().translate(
                readerPage, { ByteArrayInputStream(original) }, "gamma-material", emptyList(),
            ) { stub }
            repeat(2) { attempt ->
                val outcome = runCatching { read() }
                if (attempt == 0 && fault != Fault.NONE) {
                    val failure = outcome.exceptionOrNull()
                    val message = if (fault == Fault.BEFORE_LAYOUT) "Injected before layout" else "recycled"
                    check(failure is IllegalStateException && failure.message.orEmpty().contains(message, true))
                } else {
                    val result = outcome.getOrThrow()
                    check(result != null && result.image == null && result.context.isNotEmpty())
                }
                check(!indexFile.exists() && readerPage.translatedImage.value == null)
                check(pages.listFiles().orEmpty().map { it.extension }.sorted() == listOf("json", "png"))
                val metadata = org.json.JSONObject(pages.listFiles().orEmpty().single { it.extension == "json" }.readText())
                val identity = metadata.getJSONObject("identity")
                check(identity.getString("originalSha256").matches(Regex("[0-9a-f]{64}")))
                check(identity.getString("engine").contains("yakuyomi") && identity.getString("textRevision") == "chs-context-v3")
            }
            check(translateCalls == 1 && redrawCalls == 1)
            stats += "gamma-material-reuse-$fault PASS one translation, one reload, persisted JSON and mask, no JPEG or success index"
        } finally {
            context.deleteSharedPreferences(storage.name)
            storage.deleteRecursively()
        }
    }
}
