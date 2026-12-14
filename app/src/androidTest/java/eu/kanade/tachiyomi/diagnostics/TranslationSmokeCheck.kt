package eu.kanade.tachiyomi.diagnostics

import android.app.Activity
import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.SystemClock
import eu.kanade.tachiyomi.data.translation.ManyuPageMaterials
import eu.kanade.tachiyomi.data.translation.ManyuTranslation
import eu.kanade.tachiyomi.data.translation.isCompleteJpeg
import eu.kanade.tachiyomi.data.translation.writeAtomically
import kotlinx.coroutines.runBlocking
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.TranslationEngine
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal object TranslationSmokeCheck {
    fun run(instrumentation: Instrumentation) {
        val context = instrumentation.targetContext
        val out = Bundle()
        val details = JSONArray()
        var complete = false
        try {
            val launch = checkNotNull(context.packageManager.getLaunchIntentForPackage(context.packageName))
            val activity = instrumentation.startActivitySync(launch)
            repeat(10) {
                if (!activity.hasWindowFocus()) SystemClock.sleep(150)
            }
            check(activity.hasWindowFocus()) { "Cannot establish Manyu foreground network access" }
            val root = File(context.cacheDir, "codex-manyun3")
            val fixtureList = JSONArray(File(root, "fixtures.json").readText())
            val app = ManyuTranslation(context)
            check(app.modelsReady() && app.hasKey())
            val config = app.configuration()
            runBlocking {
                var engine: TranslationEngine? = null
                var currentLanguage: String? = null
                try {
                    caseLoop@ for (index in 0 until fixtureList.length()) {
                        val item = fixtureList.getJSONObject(index)
                        val id = item.getString("id")
                        val language = item.getString("lang")
                        val originalName = item.getString("file")
                        require(id.matches(Regex("[a-z0-9-]+")) && originalName.matches(Regex("[a-z0-9.-]+")))
                        require(language == "ko" || language == "ja")
                        val folder = File(root, id)
                        val display = File(folder, "rendered.jpg")
                        val page = JSONObject().put("id", id).put("lang", language)
                        details.put(page)
                        if (display.isCompleteJpeg()) {
                            page.put("state", "reused")
                            continue
                        }
                        val original = checkNotNull(BitmapFactory.decodeFile(File(root, originalName).path))
                        try {
                            if (engine == null || currentLanguage != language) {
                                engine?.close()
                                engine = app.createEngine(config, language)
                                currentLanguage = language
                            }
                            when (val result = checkNotNull(engine).translatePage(original)) {
                                is PageResult.Translated -> {
                                    val stats = result.stats
                                    val analysis = checkNotNull(result.analysis)
                                    try {
                                        val raw = JSONArray()
                                        for (region in analysis.recognizedRegions) {
                                            raw.put(
                                                JSONObject().put("x", region.cx.toDouble()).put("y", region.cy.toDouble())
                                                    .put("direction", region.direction).put("source", region.sourceText)
                                                    .put("lines", JSONArray(region.lines.map { it.text })),
                                            )
                                        }
                                        File(folder, "ocr-raw.json").writeAtomically { output ->
                                            output.write(raw.toString(2).toByteArray(Charsets.UTF_8))
                                        }
                                        ManyuPageMaterials(folder, "material").write(analysis) { commit ->
                                            commit()
                                            true
                                        }
                                        display.writeAtomically { output ->
                                            check(result.page.compress(Bitmap.CompressFormat.JPEG, 94, output))
                                        }
                                        page.put("state", "translated")
                                            .put("lines", stats.lines).put("regions", stats.regions).put("kept", stats.kept)
                                            .put("detectMs", stats.detectMs).put("ocrMs", stats.ocrMs)
                                            .put("translateMs", stats.translateMs).put("eraseMs", stats.inpaintMs)
                                            .put("layoutMs", stats.renderMs).put("wallMs", stats.wallMs)
                                            .put("promptTokens", stats.promptTokens).put("completionTokens", stats.completionTokens)
                                    } finally {
                                        analysis.mask.recycle()
                                        if (result.page !== original) result.page.recycle()
                                    }
                                }
                                is PageResult.Skipped -> {
                                    result.analysis?.mask?.recycle()
                                    page.put("state", "skipped").put("reason", result.reason)
                                }
                                is PageResult.Failed -> {
                                    page.put("state", "failed").put("reason", result.reason)
                                    if (result.httpCode in setOf(401, 402, 403)) break@caseLoop
                                }
                            }
                        } finally {
                            original.recycle()
                        }
                    }
                } finally {
                    engine?.close()
                }
            }
            complete = details.length() == fixtureList.length() && (0 until details.length()).all {
                details.getJSONObject(it).getString("state") in setOf("translated", "reused")
            }
        } catch (error: Throwable) {
            out.putString("failure", error.stackTraceToString())
        } finally {
            out.putString("stream", "\n${details.toString(2)}\n")
            instrumentation.finish(if (complete) Activity.RESULT_OK else Activity.RESULT_CANCELED, out)
        }
    }
}
