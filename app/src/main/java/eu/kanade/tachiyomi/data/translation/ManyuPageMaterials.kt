// SPDX-License-Identifier: GPL-3.0-only
package eu.kanade.tachiyomi.data.translation

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.AtomicFile
import li.joye.yakuyomi.engine.PageAnalysis
import li.joye.yakuyomi.engine.Pt
import li.joye.yakuyomi.engine.TextLine
import li.joye.yakuyomi.engine.TextRegion
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** Page materials adapted from Yakuyomi PageTranslator: separate region JSON and lossless mask. */
internal class ManyuPageMaterials(
    private val directory: File,
    private val key: String,
    private val identity: Identity? = null,
) {
    data class Identity(
        val originalSha256: String,
        val textRevision: String,
        val engine: String,
        val backendSha256: String,
        val mangaId: Long = 0L,
    ) {
        fun toJson() = JSONObject().put("originalSha256", originalSha256)
            .put("textRevision", textRevision).put("engine", engine).put("backendSha256", backendSha256)
            .put("mangaId", mangaId)

        companion object {
            fun fromJson(value: JSONObject) = Identity(
                value.getString("originalSha256"), value.getString("textRevision"),
                value.getString("engine"), value.getString("backendSha256"),
                value.optLong("mangaId", 0L),
            )
        }
    }

    /** A persisted region plus its state. status is one of placed / annotated / untranslated. */
    data class MaterialRegion(val region: TextRegion, val status: String, val reason: String?)

    /** Region JSON without requiring the mask, for the overlay renderer. */
    data class Document(val regions: List<MaterialRegion>, val maskDigest: String?, val recognized: List<TextRegion>)

    private val json = File(directory, "$key.json")

    fun write(analysis: PageAnalysis, commit: (() -> Unit) -> Boolean): Boolean {
        val indices = analysis.recognizedRegions.withIndex().associate { it.value to it.index }
        val regions = encodeRegions(analysis.regions, indices, "placed")
        val kept = analysis.regions.toSet()
        val unplaced = encodeRegions(analysis.recognizedRegions.filterNot { it in kept }, indices, "untranslated")
        val maskTemp = json.stageWrite { check(analysis.mask.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        try {
            val digest = maskTemp.sha256()
            val mask = File(directory, "$key.$digest.mask.png")
            val data = JSONObject().put("maskSha256", digest).put("regions", regions).put("untranslated", unplaced)
            identity?.let { data.put("identity", it.toJson()) }
            val jsonTemp = json.stageWrite { it.write(data.toString().toByteArray(Charsets.UTF_8)) }
            try {
                return commit {
                    maskTemp.moveAtomicallyTo(mask)
                    // The JSON is the commit record and only refers to a fully published mask.
                    jsonTemp.moveAtomicallyTo(json)
                }
            } finally {
                jsonTemp.delete()
            }
        } finally {
            maskTemp.delete()
        }
    }

    private fun encodeRegions(source: List<TextRegion>, indices: Map<TextRegion, Int>, status: String) = JSONArray().apply {
        for (region in source) {
            val quads = JSONArray()
            for (line in region.lines) {
                quads.put(JSONArray(line.quad.map { JSONArray(listOf(it.x, it.y)) }))
            }
            put(
                JSONObject().put("quads", quads)
                    .put("direction", region.direction)
                    .put("angle", region.angle.toDouble())
                    .put("cx", region.cx.toDouble())
                    .put("cy", region.cy.toDouble())
                    .put("width", region.boxW.toDouble())
                    .put("height", region.boxH.toDouble())
                    .put("source", region.sourceText)
                    .put("target", region.translatedText)
                    .put("sourceIndex", indices.getValue(region))
                    .put("status", status),
            )
        }
    }

    fun context(): List<Pair<String, String>> = readMetadata()?.let { metadata ->
        metadata.regions.takeLast(4).map { it.sourceText to it.translatedText }
    }.orEmpty()

    fun read(width: Int, height: Int): PageAnalysis? {
        val material = readMetadata()?.takeIf { it.recognized.isNotEmpty() } ?: return null
        val mask = if (material.maskDigest == null) {
            File(directory, "$key.mask.png")
        } else {
            File(directory, "$key.${material.maskDigest}.mask.png")
                .takeIf { runCatching { it.sha256() == material.maskDigest }.getOrDefault(false) } ?: return null
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(mask.path, bounds)
        if (bounds.outWidth != width || bounds.outHeight != height) return null
        val image = BitmapFactory.decodeFile(mask.path) ?: return null
        return PageAnalysis(image, material.regions, material.recognized)
    }

    /** Read only the region records (status included); the mask is not needed to draw an overlay. */
    fun document(): Document? {
        val material = readMetadata() ?: return null
        return Document(material.records, material.maskDigest, material.recognized)
    }

    private data class Metadata(
        val regions: List<TextRegion>,
        val maskDigest: String?,
        val recognized: List<TextRegion>,
        val records: List<MaterialRegion>,
    )

    private data class Decoded(val index: Int, val region: TextRegion, val status: String, val reason: String?)

    private fun readMetadata(): Metadata? {
        if (!json.isFile || json.length() > 1_000_000) return null
        return runCatching {
            val content = json.readText(Charsets.UTF_8)
            val record = if (content.trimStart().startsWith("[")) null else JSONObject(content)
            val digest = record?.getString("maskSha256")
            check(digest == null || digest.matches(Regex("[0-9a-f]{64}")))
            val storedIdentity = record?.optJSONObject("identity")?.let(Identity::fromJson)
            check(identity == null || storedIdentity == null || storedIdentity == identity)
            val regions = record?.getJSONArray("regions") ?: JSONArray(content)
            val kept = decodeRegions(regions)
            val unplaced = decodeRegions(record?.optJSONArray("untranslated") ?: JSONArray())
            val all = kept + unplaced
            val ordered = if (all.all { it.index >= 0 }) {
                check(all.map { it.index }.sorted() == all.indices.toList())
                all.sortedBy { it.index }
            } else {
                all
            }
            val records = ordered.map { MaterialRegion(it.region, it.status, it.reason) }
            Metadata(
                regions = kept.map { it.region },
                maskDigest = digest,
                recognized = ordered.map { it.region },
                records = records,
            )
        }.getOrNull()
    }

    private fun decodeRegions(regions: JSONArray): List<Decoded> =
        List(regions.length()) { index ->
            val entry = regions.getJSONObject(index)
            val quads = entry.getJSONArray("quads")
            val lines = List(quads.length()) { line ->
                val quad = quads.getJSONArray(line)
                check(quad.length() == 4)
                TextLine(List(quad.length()) { point ->
                    val coord = quad.getJSONArray(point)
                    Pt(coord.getDouble(0).toFloat(), coord.getDouble(1).toFloat())
                }, 1f).apply {
                    if (line == 0) text = entry.getString("source")
                }
            }
            val target = entry.getString("target")
            val status = if (entry.has("status") && !entry.isNull("status")) {
                entry.getString("status")
            } else {
                // Legacy JSON compatibility: a region with a target was placed.
                if (target.isNotBlank()) "placed" else "untranslated"
            }
            val reason = if (entry.has("reason") && !entry.isNull("reason")) entry.getString("reason") else null
            Decoded(
                entry.optInt("sourceIndex", -1),
                TextRegion(
                    lines,
                    entry.getString("direction"),
                    entry.getDouble("angle").toFloat(),
                    entry.getDouble("cx").toFloat(),
                    entry.getDouble("cy").toFloat(),
                    entry.getDouble("width").toFloat(),
                    entry.getDouble("height").toFloat(),
                ).apply { translatedText = target },
                status,
                reason,
            )
        }
}

internal fun File.stageWrite(write: (FileOutputStream) -> Unit): File {
    val directory = checkNotNull(parentFile)
    directory.mkdirs()
    val staged = File.createTempFile(".manyu-", ".pending", directory)
    try {
        FileOutputStream(staged).use { output ->
            write(output)
            output.fd.sync()
        }
        return staged
    } catch (e: Throwable) {
        staged.delete()
        throw e
    }
}

internal fun File.moveAtomicallyTo(destination: File) {
    Files.move(toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
}

internal fun File.sha256(): String = inputStream().use { input ->
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(65_536)
    while (true) {
        val size = input.read(buffer)
        if (size == -1) break
        digest.update(buffer, 0, size)
    }
    digest.digest().hex()
}

internal fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 0xff) }

internal fun File.writeAtomically(write: (FileOutputStream) -> Unit) {
    parentFile?.mkdirs()
    val atomic = AtomicFile(this)
    val output = atomic.startWrite()
    try {
        write(output)
        atomic.finishWrite(output)
    } catch (e: Throwable) {
        atomic.failWrite(output)
        throw e
    }
}
