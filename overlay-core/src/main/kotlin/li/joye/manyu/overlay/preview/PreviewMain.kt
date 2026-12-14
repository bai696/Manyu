package li.joye.manyu.overlay.preview

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import li.joye.manyu.overlay.Box
import li.joye.manyu.overlay.CardPlan
import li.joye.manyu.overlay.DrawPlan
import li.joye.manyu.overlay.FontMetrics
import li.joye.manyu.overlay.OverlayRegion
import li.joye.manyu.overlay.Pt
import li.joye.manyu.overlay.Quad
import li.joye.manyu.overlay.Typesetter
import java.awt.AlphaComposite
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.AffineTransform
import java.awt.geom.Ellipse2D
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import java.io.File
import java.util.Locale
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Host preview: reads the frozen 20-page matrix (material.json + original image),
 * runs the same DrawPlan engine the Android view uses, renders PNGs with AWT, and
 * writes report.json. This is the evidence path that does not need a phone.
 */
fun main(args: Array<String>) {
    val options = parseArgs(args)
    val inputs = File(options.getValue("--inputs"))
    val out = File(options.getValue("--out"))
    val fontFile = File(options["--font"] ?: "")
    out.mkdirs()
    val plansDir = File(out, "plans").apply { mkdirs() }

    val font = if (fontFile.isFile) {
        Font.createFont(Font.TRUETYPE_FONT, fontFile).deriveFont(Font.PLAIN, 24f)
    } else {
        println("WARN font not found: " + fontFile.path + " -> SansSerif")
        Font(Font.SANS_SERIF, Font.PLAIN, 24)
    }
    val fonts = AwtFonts(font)
    val typesetter = Typesetter(fonts)

    val fixtureOrder = readFixtureOrder(inputs)
    val pages = pageDirectories(inputs).sortedBy { dir: File ->
        val position: Int = fixtureOrder.indexOf(dir.name)
        if (position < 0) Int.MAX_VALUE else position
    }
    val reports = ArrayList<PageReport>(pages.size)
    var totalPlaced = 0
    var totalAnnotated = 0
    var totalUntranslated = 0
    var totalOut = 0
    var totalOverlap = 0
    var totalOverflow = 0

    for (dir in pages) {
        val id = dir.name
        val materialFile = File(dir, "material.json")
        if (!materialFile.isFile) {
            println("SKIP " + id + ": no material.json")
            continue
        }
        val imageFile = findOriginal(inputs, id)
        if (imageFile == null) {
            println("SKIP " + id + ": no original image")
            continue
        }
        val image = ImageIO.read(imageFile)
        if (image == null) {
            println("SKIP " + id + ": image decode failed")
            continue
        }
        val regions = readRegions(materialFile, image.width, image.height)
            .map { it.copy(fillColor = sampleFill(image, it.sourceBox)) }
        val plan = typesetter.plan(image.width, image.height, regions)
        File(plansDir, id + ".json").writeText(plan.toJson(), Charsets.UTF_8)

        val outOfBounds = plan.cards.count { !it.background.isInside(image.width, image.height) }
        var overlaps = 0
        for (i in plan.cards.indices) {
            for (j in i + 1 until plan.cards.size) {
                if (plan.cards[i].background.intersects(plan.cards[j].background)) overlaps++
            }
        }
        val overflow = plan.cards.count { glyphOverflow(it) }

        val rendered = render(image, plan, fonts)
        ImageIO.write(rendered, "png", File(out, id + ".png"))

        val report = PageReport(
            id = id,
            width = image.width,
            height = image.height,
            regions = plan.statuses.size,
            placed = plan.placed,
            annotated = plan.overflow.size,
            untranslated = plan.untranslated,
            outOfBounds = outOfBounds,
            overlaps = overlaps,
            overflow = overflow,
        )
        reports.add(report)
        totalPlaced += report.placed
        totalAnnotated += report.annotated
        totalUntranslated += report.untranslated
        totalOut += outOfBounds
        totalOverlap += overlaps
        totalOverflow += overflow
        println(
            id + " " + image.width + "x" + image.height +
                " regions=" + report.regions + " placed=" + report.placed +
                " annotated=" + report.annotated + " untranslated=" + report.untranslated +
                " out=" + outOfBounds + " overlap=" + overlaps + " overflow=" + overflow,
        )
    }

    val json = buildReport(reports, totalPlaced, totalAnnotated, totalUntranslated, totalOut, totalOverlap, totalOverflow, fontFile)
    File(out, "report.json").writeText(json, Charsets.UTF_8)
    println("TOTAL pages=" + reports.size + " placed=" + totalPlaced + " annotated=" + totalAnnotated +
        " untranslated=" + totalUntranslated + " outOfBounds=" + totalOut +
        " overlaps=" + totalOverlap + " overflow=" + totalOverflow)
    if (totalOut > 0 || totalOverlap > 0) {
        // Overlaps are reported, not fatal: cards are never relocated, so a crowded page may
        // legitimately overlap. Out-of-page is still a hard failure.
        if (totalOut > 0) throw IllegalStateException("preview failed: outOfBounds=" + totalOut)
    }
}

private class AwtFonts(private val base: Font) : FontMetrics {
    private val frc = java.awt.font.FontRenderContext(AffineTransform(), true, true)

    override fun advance(text: String, size: Float): Float {
        if (text.isEmpty()) return 0f
        val derived = base.deriveFont(size)
        val gv = derived.createGlyphVector(frc, text)
        return gv.getGlyphPosition(gv.numGlyphs).x.toFloat()
    }

    override fun ascent(size: Float): Float {
        val lm = base.deriveFont(size).getLineMetrics("汉", frc)
        return -lm.ascent
    }

    override fun descent(size: Float): Float {
        val lm = base.deriveFont(size).getLineMetrics("汉", frc)
        return lm.descent
    }
}

private fun render(source: BufferedImage, plan: DrawPlan, fonts: FontMetrics): BufferedImage {
    val out = BufferedImage(source.width, source.height, BufferedImage.TYPE_INT_RGB)
    val g = out.createGraphics()
    g.drawImage(source, 0, 0, null)
    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
    g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)

    for (card in plan.cards) drawCard(g, card, fonts)

    for (marker in plan.markers) {
        val radius = marker.radiusDp
        g.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.92f)
        g.color = Color(255, 176, 32)
        g.fill(Ellipse2D.Float(marker.x - radius, marker.y - radius, radius * 2f, radius * 2f))
        g.composite = AlphaComposite.SrcOver
        g.color = Color(90, 55, 0)
        g.stroke = BasicStroke(1.5f)
        g.draw(Ellipse2D.Float(marker.x - radius, marker.y - radius, radius * 2f, radius * 2f))
        if (marker.number > 0) {
            g.color = Color(60, 40, 0)
            g.font = g.font.deriveFont(Font.BOLD, radius * 1.25f)
            val fm = g.fontMetrics
            g.drawString(marker.number.toString(), marker.x - fm.stringWidth(marker.number.toString()) / 2f, marker.y + fm.ascent / 2f - fm.descent / 2f)
        } else {
            g.color = Color.WHITE
            g.fill(Ellipse2D.Float(marker.x - 2.2f, marker.y - 2.2f, 4.4f, 4.4f))
        }
    }
    drawPanel(g, plan)
    g.dispose()
    return out
}

private fun drawPanel(g: Graphics2D, plan: DrawPlan) {
    if (plan.overflow.isEmpty()) return
    val lineH = 18f
    val shown = min(plan.overflow.size, 6)
    val pad = 10f
    val panelH = lineH * shown + pad * 2
    val left = pad
    val right = plan.pageWidth - pad
    val top = plan.pageHeight - panelH - pad
    g.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.85f)
    g.color = Color(20, 20, 20)
    g.fill(RoundRectangle2D.Float(left, top, right - left, panelH, 12f, 12f))
    g.composite = AlphaComposite.SrcOver
    g.color = Color.WHITE
    g.font = g.font.deriveFont(Font.PLAIN, 13f)
    var y = top + pad + lineH * 0.8f
    for (entry in plan.overflow.take(shown)) {
        g.drawString(entry.number.toString() + ". " + entry.text, left + pad, y)
        y += lineH
    }
}

private fun drawCard(g: Graphics2D, card: CardPlan, fonts: FontMetrics) {
    val old = g.transform
    if (abs(card.rotationDeg) > 0.01f) {
        g.rotate(Math.toRadians(card.rotationDeg.toDouble()), card.box.centerX.toDouble(), card.box.centerY.toDouble())
    }
    g.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, card.alpha)
    val fill = card.fillColor
    g.color = if (fill != 0) {
        Color((fill shr 16) and 0xFF, (fill shr 8) and 0xFF, fill and 0xFF)
    } else {
        Color(252, 250, 246)
    }
    val bg = card.background
    val arc = max(2f, if (card.cornerRadiusPx > 0f) card.cornerRadiusPx * 2f else card.cornerRadiusDp * 2f)
    g.fill(RoundRectangle2D.Float(bg.left, bg.top, bg.width, bg.height, arc, arc))
    g.composite = AlphaComposite.SrcOver
    g.color = Color(60, 60, 60, 70)
    g.stroke = BasicStroke(0.8f)
    g.draw(RoundRectangle2D.Float(bg.left, bg.top, bg.width, bg.height, arc, arc))

    g.color = Color(17, 17, 17)
    for (line in card.lines) {
        for (glyph in line.glyphs) {
            val font = g.font.deriveFont(glyph.size)
            g.font = font
            if (glyph.scaleX != 1f) {
                val save = g.transform
                g.translate(glyph.pivotX.toDouble(), 0.0)
                g.scale(glyph.scaleX.toDouble(), 1.0)
                g.translate(-glyph.pivotX.toDouble(), 0.0)
                g.drawString(glyph.text, glyph.x, glyph.baseline)
                g.transform = save
            } else {
                g.drawString(glyph.text, glyph.x, glyph.baseline)
            }
        }
    }
    g.transform = old
}

/** Median colour of the bubble around a region, sampled the same way the Android side does. */
private fun sampleFill(image: BufferedImage, box: Box): Int {
    val samples = ArrayList<Int>(9)
    for (fy in intArrayOf(20, 50, 80)) {
        for (fx in intArrayOf(20, 50, 80)) {
            if (fx == 50 && fy == 50) continue
            val x = (box.left + box.width * fx / 100f).toInt().coerceIn(0, image.width - 1)
            val y = (box.top + box.height * fy / 100f).toInt().coerceIn(0, image.height - 1)
            val px = image.getRGB(x, y)
            val luma = (0.299 * ((px shr 16) and 0xFF) + 0.587 * ((px shr 8) and 0xFF) + 0.114 * (px and 0xFF)).toInt()
            if (luma > 40) samples.add(px)
        }
    }
    if (samples.size < 4) return 0
    fun median(shift: Int): Int = samples.map { (it shr shift) and 0xFF }.sorted()[samples.size / 2]
    return (0xFF shl 24) or (median(16) shl 16) or (median(8) shl 8) or median(0)
}

private fun glyphOverflow(card: CardPlan): Boolean {
    val bg = card.background
    val rad = Math.toRadians(-card.rotationDeg.toDouble())
    val cx = card.box.centerX.toDouble()
    val cy = card.box.centerY.toDouble()
    val cos = Math.cos(rad)
    val sin = Math.sin(rad)
    fun inside(x: Float, y: Float): Boolean {
        val dx = x - cx
        val dy = y - cy
        val rx = (cx + dx * cos - dy * sin).toFloat()
        val ry = (cy + dx * sin + dy * cos).toFloat()
        return rx >= bg.left - 1f && rx <= bg.right + 1f && ry >= bg.top - 1f && ry <= bg.bottom + 1f
    }
    for (line in card.lines) {
        for (glyph in line.glyphs) {
            val w = glyph.advance * glyph.scaleX
            val left = if (glyph.scaleX == 1f) glyph.x else glyph.pivotX - w / 2f
            val right = left + w
            val top = glyph.baseline - glyph.size * 0.92f
            val bottom = glyph.baseline + glyph.size * 0.26f
            if (!inside(left, top) || !inside(right, top) || !inside(left, bottom) || !inside(right, bottom)) {
                return true
            }
        }
    }
    return false
}

private data class PageReport(
    val id: String,
    val width: Int,
    val height: Int,
    val regions: Int,
    val placed: Int,
    val annotated: Int,
    val untranslated: Int,
    val outOfBounds: Int,
    val overlaps: Int,
    val overflow: Int,
)

private fun readRegions(file: File, pageWidth: Int, pageHeight: Int): List<OverlayRegion> {
    val root = Json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject
    val out = ArrayList<OverlayRegion>()
    collect(root["regions"] as? JsonArray, "placed", pageWidth, pageHeight, out)
    collect(root["untranslated"] as? JsonArray, "untranslated", pageWidth, pageHeight, out)
    return out
}

private fun collect(
    array: JsonArray?,
    defaultStatus: String,
    pageWidth: Int,
    pageHeight: Int,
    out: MutableList<OverlayRegion>,
) {
    if (array == null) return
    for (element in array) {
        val o = element.jsonObject
        val quads = (o["quads"] as? JsonArray)?.map { q ->
            val points = q.jsonArray.map { p ->
                val coords = p.jsonArray
                Pt(coords[0].jsonPrimitive.float, coords[1].jsonPrimitive.float)
            }
            Quad(points)
        }.orEmpty()
        val target = o["target"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val status = o["status"]?.jsonPrimitive?.contentOrNull ?: defaultStatus
        val reason = o["reason"]?.jsonPrimitive?.contentOrNull
        out.add(
            OverlayRegion(
                index = out.size,
                quads = quads,
                direction = o["direction"]?.jsonPrimitive?.contentOrNull ?: "h",
                angle = o["angle"]?.jsonPrimitive?.float ?: 0f,
                cx = o["cx"]?.jsonPrimitive?.float ?: 0f,
                cy = o["cy"]?.jsonPrimitive?.float ?: 0f,
                width = o["width"]?.jsonPrimitive?.float ?: 0f,
                height = o["height"]?.jsonPrimitive?.float ?: 0f,
                source = o["source"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                target = target,
                backgroundVariance = 0f,
                status = status,
                reason = reason,
            ),
        )
    }
}

private fun readFixtureOrder(inputs: File): List<String> {
    val fixtures = File(inputs, "fixtures.json")
    if (!fixtures.isFile) return emptyList()
    return runCatching {
        Json.parseToJsonElement(fixtures.readText(Charsets.UTF_8)).jsonArray.map {
            it.jsonObject["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        }
    }.getOrDefault(emptyList())
}

private fun pageDirectories(inputs: File): List<File> =
    inputs.listFiles { f -> f.isDirectory && File(f, "material.json").isFile }.orEmpty().toList()

private fun findOriginal(inputs: File, id: String): File? {
    val candidates = listOf("jpg", "jpeg", "png", "webp").map { File(inputs, id + "." + it) }
    return candidates.firstOrNull { it.isFile }
}

private fun parseArgs(args: Array<String>): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    var i = 0
    while (i < args.size) {
        val key = args[i]
        if (key.startsWith("--") && i + 1 < args.size) {
            out[key] = args[i + 1]
            i += 2
        } else {
            i++
        }
    }
    require(out.containsKey("--inputs")) { "missing --inputs" }
    require(out.containsKey("--out")) { "missing --out" }
    return out
}

private fun buildReport(
    pages: List<PageReport>,
    placed: Int,
    annotated: Int,
    untranslated: Int,
    outOfBounds: Int,
    overlaps: Int,
    overflow: Int,
    font: File,
): String {
    val sb = StringBuilder(2048)
    sb.append("{\n  \"generatedBy\": \"overlay-core preview\",\n")
    sb.append("  \"font\": \"").append(escape(font.path)).append("\",\n")
    sb.append("  \"pages\": [")
    pages.forEachIndexed { i, p ->
        if (i > 0) sb.append(',')
        sb.append("\n    {\"id\": \"").append(escape(p.id)).append("\", ")
        sb.append("\"width\": ").append(p.width).append(", \"height\": ").append(p.height).append(", ")
        sb.append("\"regions\": ").append(p.regions).append(", ")
        sb.append("\"placed\": ").append(p.placed).append(", ")
        sb.append("\"annotated\": ").append(p.annotated).append(", ")
        sb.append("\"untranslated\": ").append(p.untranslated).append(", ")
        sb.append("\"outOfBounds\": ").append(p.outOfBounds).append(", ")
        sb.append("\"overlaps\": ").append(p.overlaps).append(", ")
        sb.append("\"overflow\": ").append(p.overflow).append('}')
    }
    if (pages.isNotEmpty()) sb.append("\n  ")
    sb.append("],\n  \"totals\": {")
    sb.append("\"pages\": ").append(pages.size)
    sb.append(", \"placed\": ").append(placed)
    sb.append(", \"annotated\": ").append(annotated)
    sb.append(", \"untranslated\": ").append(untranslated)
    sb.append(", \"outOfBounds\": ").append(outOfBounds)
    sb.append(", \"overlaps\": ").append(overlaps)
    sb.append(", \"overflow\": ").append(overflow)
    sb.append("}\n}\n")
    return sb.toString()
}

private fun escape(text: String): String = text.replace("\\", "\\\\").replace("\"", "\\\"")
