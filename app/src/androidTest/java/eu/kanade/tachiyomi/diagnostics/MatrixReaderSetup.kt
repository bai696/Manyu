package eu.kanade.tachiyomi.diagnostics

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import eu.kanade.tachiyomi.data.translation.ManyuRenderIndex
import eu.kanade.tachiyomi.data.translation.ManyuTranslation
import eu.kanade.tachiyomi.data.translation.hex
import eu.kanade.tachiyomi.data.translation.isCompleteJpeg
import eu.kanade.tachiyomi.data.translation.moveAtomicallyTo
import eu.kanade.tachiyomi.data.translation.sha256
import eu.kanade.tachiyomi.data.translation.stageWrite
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import kotlin.time.Instant

internal object MatrixReaderSetup {
    fun run(instrumentation: Instrumentation, action: String) {
        val context = instrumentation.targetContext
        val root = File(context.cacheDir, "codex-manyun3")
        val prefs = context.getSharedPreferences("manyu_translation", Context.MODE_PRIVATE)
        val saved = File(root, "reader-settings-backup.json")
        val result = Bundle()
        try {
            val text = when (action) {
                "pause", "ko", "ja" -> {
                    if (!saved.exists()) {
                        val snapshot = JSONObject()
                        if (prefs.contains("reader_enabled")) snapshot.put("enabled", prefs.getBoolean("reader_enabled", false))
                        if (prefs.contains("prefetch_chapters")) snapshot.put("prefetch", prefs.getInt("prefetch_chapters", 2))
                        if (prefs.contains("unknown_source_language")) snapshot.put("language", prefs.getString("unknown_source_language", ""))
                        saved.writeText(snapshot.toString())
                    }
                    val edit = prefs.edit().putBoolean("reader_enabled", action != "pause").putInt("prefetch_chapters", 0)
                    if (action != "pause") edit.putString("unknown_source_language", action)
                    check(edit.commit())
                    "Acceptance reader settings applied: $action"
                }
                "restore" -> {
                    val backup = JSONObject(saved.readText())
                    val edit = prefs.edit().remove("reader_enabled").remove("prefetch_chapters").remove("unknown_source_language")
                    if (backup.has("enabled")) edit.putBoolean("reader_enabled", backup.getBoolean("enabled"))
                    if (backup.has("prefetch")) edit.putInt("prefetch_chapters", backup.getInt("prefetch"))
                    if (backup.has("language")) edit.putString("unknown_source_language", backup.getString("language"))
                    check(edit.commit() && saved.delete())
                    "Previous reader settings restored"
                }
                "adopt" -> adopt(context, root)
                else -> error("Unsupported reader check")
            }
            result.putString("stream", "\n$text\n")
            instrumentation.finish(Activity.RESULT_OK, result)
        } catch (error: Throwable) {
            result.putString("stream", "\n${error.stackTraceToString()}\n")
            instrumentation.finish(Activity.RESULT_CANCELED, result)
        }
    }

    private data class LocalChapter(val mangaId: Long, val id: Long, val date: Instant?)

    private fun adopt(context: Context, root: File): String {
        val home = File(context.noBackupFilesDir, "manyu-translation")
        val pages = File(home, "pages")
        val index = ManyuRenderIndex(pages, File(home, "pages-v2.tsv"))
        val generation = index.generation()
        val cfg = ManyuTranslation(context).configuration()
        val fixtureList = JSONArray(File(root, "fixtures.json").readText())
        val plan = (0 until fixtureList.length()).map { fixtureList.getJSONObject(it) }.groupBy { it.getString("lang") }
        val sourcePaths = context.getDatabasePath("tachiyomi.db")
        SQLiteDatabase.openDatabase(sourcePaths.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            for ((lang, items) in plan) {
                check(lang == "ko" || lang == "ja")
                val book = "CodexN3-" + lang.uppercase()
                val backend = "${cfg.custom}:${cfg.endpoint}:${cfg.model}:$lang"
                for ((part, cases) in items.chunked(5).withIndex()) {
                    val chapterPath = "$book/Chapter-0${part + 1}.cbz"
                    val chapter = db.rawQuery(
                        "SELECT manga_id, id, remote_date_upload FROM chapter WHERE remote_url = ?",
                        arrayOf(chapterPath),
                    ).use { cursor ->
                        check(cursor.moveToFirst()) { "Open test book first: $chapterPath" }
                        LocalChapter(cursor.getLong(0), cursor.getLong(1), if (cursor.isNull(2)) null else {
                            Instant.fromEpochMilliseconds(cursor.getLong(2))
                        })
                    }
                    for ((page, item) in cases.withIndex()) {
                        val id = item.getString("id")
                        val original = File(root, item.getString("file"))
                        val hash = original.sha256()
                        check(hash == item.getString("sha256"))
                        val digest = digest("${chapter.mangaId}:${chapter.id}:$page:$hash:$backend:chs-context-v3")
                        val lookup = digest("${chapter.mangaId}:${chapter.id}:$chapterPath:${chapter.date}:$page:$backend:chs-context-v3")
                        val source = File(root, id)
                        val rendered = File(source, "rendered.jpg")
                        check(rendered.isCompleteJpeg()) { "Translation missing for $id" }
                        val record = File(source, "material.json")
                        val maskHash = JSONObject(record.readText()).getString("maskSha256")
                        val mask = File(source, "material.$maskHash.mask.png")
                        check(mask.sha256() == maskHash)
                        copy(mask, File(pages, "$digest.$maskHash.mask.png"))
                        copy(record, File(pages, "$digest.json"))
                        val image = File(pages, "$digest-layout-v11.jpg")
                        copy(rendered, image)
                        index.record(lookup, image, generation)
                    }
                }
            }
        }
        return "Imported ${fixtureList.length()} probe translations into the normal local reader cache; real model calls 0"
    }

    private fun copy(from: File, to: File) {
        val staged = to.stageWrite { output -> from.inputStream().use { it.copyTo(output) } }
        try {
            staged.moveAtomicallyTo(to)
        } finally {
            staged.delete()
        }
    }

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).hex()
}
