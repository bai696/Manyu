package eu.kanade.tachiyomi.diagnostics

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import eu.kanade.tachiyomi.data.translation.ManyuTranslation
import eu.kanade.tachiyomi.data.translation.SecretCipher
import eu.kanade.tachiyomi.data.translation.writeAtomically
import org.json.JSONObject
import java.io.File

/** Loops the real reader's translator through the test host, without exporting production settings. */
internal object TranslationReaderMock {
    private val keys = listOf(
        "custom", "endpoint", "model", "encrypted_key", "prefetch_chapters", "unknown_source_language", "reader_enabled",
    )

    fun run(probe: Instrumentation, arguments: Bundle) {
        val result = Bundle()
        try {
            val context = probe.targetContext
            val settings = context.getSharedPreferences("manyu_translation", Context.MODE_PRIVATE)
            val backup = File(context.noBackupFilesDir, "beta-reader-mock-settings.json")
            val action = checkNotNull(arguments.getString("action"))
            if (action == "restore") {
                restore(settings, backup)
            } else {
                check(action in listOf("pause", "ko", "ja"))
                val port = checkNotNull(arguments.getString("port")).toInt()
                check(port in 1024..65535)
                val model = checkNotNull(arguments.getString("model"))
                check(model.matches(Regex("manyu-beta-mock-[0-9]+")))
                if (!backup.exists()) {
                    val saved = JSONObject()
                    keys.forEach { key -> settings.all[key]?.let { saved.put(key, it) } }
                    backup.writeAtomically { it.write(saved.toString().toByteArray(Charsets.UTF_8)) }
                }
                val mockKey = checkNotNull(SecretCipher.encrypt("manyu-beta-loopback"))
                check(settings.edit().putBoolean("custom", true)
                    .putString("endpoint", "http://127.0.0.1:$port/chat/completions")
                    .putString("model", model)
                    .putString("encrypted_key", mockKey)
                    .putInt("prefetch_chapters", 0)
                    .putString("unknown_source_language", action.takeIf { it != "pause" }.orEmpty())
                    .putBoolean("reader_enabled", action != "pause")
                    .commit())
                check(ManyuTranslation(context).configuration().endpoint == "http://127.0.0.1:$port/chat/completions")
            }
            result.putString("stream", "\nReader mock settings: $action\n")
            probe.finish(Activity.RESULT_OK, result)
        } catch (error: Throwable) {
            result.putString("stream", "\n${error.stackTraceToString()}\n")
            probe.finish(Activity.RESULT_CANCELED, result)
        }
    }

    private fun restore(settings: SharedPreferences, backup: File) {
        if (!backup.exists()) return
        val saved = JSONObject(backup.readText())
        val edit = settings.edit()
        for (key in keys) {
            when (val value = saved.opt(key)) {
                is Boolean -> edit.putBoolean(key, value)
                is Int -> edit.putInt(key, value)
                is String -> edit.putString(key, value)
                else -> edit.remove(key)
            }
        }
        check(edit.commit() && backup.delete())
    }
}
