package eu.kanade.tachiyomi.diagnostics

import android.app.Activity
import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.os.Bundle
import android.os.SystemClock
import eu.kanade.tachiyomi.data.translation.ManyuPageMaterials
import eu.kanade.tachiyomi.data.translation.ManyuTranslation
import eu.kanade.tachiyomi.data.translation.writeAtomically
import kotlinx.coroutines.runBlocking
import li.joye.yakuyomi.engine.TranslationEngine
import li.joye.yakuyomi.engine.HistoricalBubbleCoverage
import li.joye.yakuyomi.engine.RenderConfig
import org.json.JSONArray
import java.io.File

internal object TranslationLayoutCheck {
    fun run(probe: Instrumentation, legacy: Boolean) {
        val result = Bundle()
        val context = probe.targetContext
        val root = File(context.cacheDir, "codex-manyun3")
        val stats = mutableListOf<String>()
        try {
            val app = ManyuTranslation(context)
            val inputs = JSONArray(File(root, "fixtures.json").readText())
            val config = app.configuration()
            val historicalFace = if (legacy) {
                Typeface.Builder(context.assets, "fonts/NotoSansSC.ttf")
                    .setFontVariationSettings("'wght' 600").setWeight(600).build()
            } else {
                null
            }
            runBlocking {
                if (!legacy) {
                    app.createEngine(config, "ja").use { engine ->
                        TranslationAlphaChecks.run(context, root, engine, stats)
                    }
                }
                var engine: TranslationEngine? = null
                var language: String? = null
                try {
                    for (index in 0 until inputs.length()) {
                        val entry = inputs.getJSONObject(index)
                        val id = entry.getString("id")
                        val raw = entry.getString("file")
                        check(id.matches(Regex("[a-z0-9-]+")) && raw.matches(Regex("[a-z0-9.-]+")))
                        val currentLanguage = entry.getString("lang")
                        if (!legacy && language != currentLanguage) {
                            engine?.close()
                            engine = app.createEngine(config, currentLanguage)
                            language = currentLanguage
                        }
                        val folder = File(root, id)
                        val source = checkNotNull(BitmapFactory.decodeFile(File(root, raw).path))
                        try {
                            val analysis = checkNotNull(ManyuPageMaterials(folder, "material").read(source.width, source.height))
                            try {
                                android.util.Log.i("ManyuBubbleLayout", "fixture=$id")
                                val started = SystemClock.elapsedRealtime()
                                val rendered = if (legacy) {
                                    HistoricalBubbleCoverage.render(
                                        source, analysis.regions, analysis.mask,
                                        RenderConfig(fitBubbles = true, fontScale = 1f), historicalFace,
                                    ).bitmap
                                } else {
                                    checkNotNull(engine).renderCached(source, analysis)
                                }
                                try {
                                    val revision = if (legacy) "coverage-22cdc31" else ManyuTranslation.RENDER_REVISION
                                    File(folder, "$revision.png").writeAtomically {
                                        check((rendered ?: source).compress(Bitmap.CompressFormat.PNG, 100, it))
                                    }
                                } finally {
                                    rendered?.recycle()
                                }
                                stats += "$id rendered=${rendered != null} ${SystemClock.elapsedRealtime() - started} ms including lossless export"
                            } finally {
                                analysis.mask.recycle()
                            }
                        } finally {
                            source.recycle()
                        }
                    }
                } finally {
                    engine?.close()
                }
            }
            result.putString("stream", stats.joinToString("\n", prefix = "\n", postfix = "\n"))
            probe.finish(Activity.RESULT_OK, result)
        } catch (error: Throwable) {
            result.putString("stream", stats.joinToString("\n", prefix = "\n", postfix = "\n") + error.stackTraceToString())
            probe.finish(Activity.RESULT_CANCELED, result)
        }
    }
}
