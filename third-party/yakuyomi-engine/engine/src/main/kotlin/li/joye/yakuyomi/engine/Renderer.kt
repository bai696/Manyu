package li.joye.yakuyomi.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.icu.text.BreakIterator
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import java.util.Locale
import android.graphics.Typeface
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 排版方向。AUTO＝依內容（CJK 直排、純英數橫排），對應 m-i-t config 的 direction:auto。 */
enum class TextOrientation { VERTICAL, HORIZONTAL, AUTO }

/**
 * 排版（純文字框法，可靠）：定位 + 大小都用文字框，框適度放大（[RenderConfig.expandW]/[RenderConfig.expandH]）給呼吸空間。
 * 對齊 parity/typeset_parity.py（§4 第二層：同輸入近輸出）。
 *   不靠氣泡 flood-fill——相鄰氣泡會連通成一塊、整個算錯，已棄用。
 *   直排：CJK 上→下、欄右→左、向上對齊、每欄少 [RenderConfig.colTrim] 字（縮短欄長、減少凸出）、標點旋轉、短 ASCII 串縱中橫（tate-chu-yoko，見 [RenderConfig.tateChuYoko]）。
 *   橫排：左→右、上→下、向上對齊。
 *   文字色：[RenderConfig.colorMode]=auto 取去字後背景亮度判黑/白字（白底黑字、黑底白字）；OCR color head 色相太雜不採用。
 * ★ 後續：字型可選。
 */
object Renderer {

    fun render(
        page: Bitmap,
        regions: List<TextRegion>,
        cfg: RenderConfig = RenderConfig(),
        tf: Typeface? = null,
    ): Bitmap {
        val out = page.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(out)
        val face = tf ?: Typeface.DEFAULT
        val fill = Paint().apply { color = Color.BLACK; isAntiAlias = true; typeface = face }
        val stroke = Paint().apply {
            color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 4f
            isAntiAlias = true; typeface = face
        }
        for (region in regions) {
            val text = region.translatedText.ifBlank { region.sourceText }
            if (text.isBlank()) continue
            if (region.x1 - region.x0 < 8f || region.y1 - region.y0 < 8f) continue
            val bubble = if (cfg.fitBubbles) BubbleBounds.find(page, region, regions) else null
            // 气泡内部 mask：圆角/椭圆也能用满可用面积（字号显著变大）。斜框不适用。
            val rawMask = if (cfg.fitBubbles && abs(region.angle) < 1f) BubbleMask.extract(page, region) else null
            // mask 失败时的兜底：非画面区用气泡矩形/文字框外扩的内切椭圆，避免回退到 OCR 窄框导致字号骤降。
            val mask = rawMask ?: if (cfg.fitBubbles && !region.onArt && abs(region.angle) < 1f) {
                bubble?.let { BubbleMask.ellipse(it.left.toInt(), it.top.toInt(), it.right.toInt(), it.bottom.toInt()) }
                    ?: run {
                        val pad = max(region.boxW, region.boxH) * 0.35f
                        BubbleMask.ellipse(
                            (region.x0 - pad).toInt().coerceAtLeast(0),
                            (region.y0 - pad).toInt().coerceAtLeast(0),
                            (region.x1 + pad).toInt().coerceAtMost(page.width - 1),
                            (region.y1 + pad).toInt().coerceAtMost(page.height - 1),
                        )
                    }
            } else null
            val effectiveConfig = if (cfg.fitBubbles) cfg.copy(expandW = 1f, expandH = 1f, colTrim = 0, rowTrim = 0, fontScale = 1f) else cfg
            val onArt = region.onArt && bubble == null && mask == null
            val (fillColor, outlineColor) = textColors(page, region, cfg, onArt, mask)
            fill.color = fillColor
            stroke.color = outlineColor
            val vertical = when (cfg.orientation) {
                TextOrientation.AUTO -> if (bubble != null) {
                    bubble.height() > bubble.width() * 1.35f && region.direction == "v"
                } else {
                    region.direction == "v"
                } // 跟著偵測到的原文方向（對齊 m-i-t），不再無腦直排
                TextOrientation.VERTICAL -> true
                TextOrientation.HORIZONTAL -> false
            }
            // 斜框：繞區域中心旋轉畫布、用去傾斜框排版。
            // 旋轉方向經 PCA 量測對齊 m-i-t 樣本：region 正角＝文字右端下斜。
            // Android Canvas 正角＝順時針（y 朝下）＝右端下斜 → 直接 +angle（parity 用 PIL、正角逆時針故取 -angle）。
            val rotate = abs(region.angle) >= 1f
            val x0: Float; val y0: Float; val x1: Float; val y1: Float
            if (rotate) {
                x0 = region.cx - region.boxW / 2f; y0 = region.cy - region.boxH / 2f
                x1 = region.cx + region.boxW / 2f; y1 = region.cy + region.boxH / 2f
                canvas.save(); canvas.rotate(region.angle, region.cx, region.cy)
            } else {
                x0 = (mask?.left ?: bubble?.left ?: region.x0.toInt()).toFloat()
                y0 = (mask?.top ?: bubble?.top ?: region.y0.toInt()).toFloat()
                x1 = (mask?.right ?: bubble?.right ?: region.x1.toInt()).toFloat()
                y1 = (mask?.bottom ?: bubble?.bottom ?: region.y1.toInt()).toFloat()
            }
            android.util.Log.d("ManyuRender", "region vertical=" + vertical + " mask=" + (mask != null) + " text=" + text.length + " box=" + (x1 - x0).toInt() + "x" + (y1 - y0).toInt() + " dir=" + region.direction)
            canvas.save()
            if (cfg.fitBubbles) canvas.clipRect(RectF(x0, y0, x1, y1))
            // 3% 内边距：避免文字顶到气泡描边/框线，溢出时也留出视觉余量。
            val padX = (x1 - x0) * 0.03f
            val padY = (y1 - y0) * 0.03f
            if (vertical) {
                drawVertical(canvas, x0 + padX, y0 + padY, x1 - padX, y1 - padY, text, fill, stroke, effectiveConfig, onArt)
            } else if (mask != null) {
                drawHorizontalMasked(canvas, mask, text, fill, stroke, effectiveConfig, onArt)
            } else {
                drawHorizontal(canvas, x0 + padX, y0 + padY, x1 - padX, y1 - padY, text, fill, stroke, effectiveConfig, onArt)
            }
            canvas.restore()
            if (rotate) canvas.restore()
        }
        return out
    }

    /** 文字色 (fill, outline)：auto＝取去字後背景亮度（暗底白字、亮底黑字，對齊 parity auto_colors）；mono＝黑字白邊。 */
    private fun textColors(page: Bitmap, r: TextRegion, cfg: RenderConfig, onArt: Boolean, mask: BubbleMask? = null): Pair<Int, Int> {
        if (cfg.colorMode == "mono") return Color.BLACK to Color.WHITE
        // 壓在畫面上(lama 重建的 busy 背景)：一律黑字+粗白邊。白邊把字框出來，任何雜亂背景都讀得到（對齊 m-i-t 做法）。
        if (onArt) return Color.BLACK to Color.WHITE
        // 有气泡 mask 时只在气泡内部取样：避免框里混进深色画面 → 误判成白字（白底白字＝看不见）
        val lum = if (mask != null) maskLuminance(page, mask) else bgLuminance(page, r.x0, r.y0, r.x1, r.y1)
        return if (lum < cfg.bgDark) Color.WHITE to Color.BLACK else Color.BLACK to Color.WHITE
    }

    /** 气泡 mask 内部（去掉四周 20%）的平均亮度。 */
    private fun maskLuminance(page: Bitmap, mask: BubbleMask): Float {
        var sum = 0.0
        var n = 0
        val y0 = mask.top + (mask.height * 0.2f).toInt()
        val y1 = mask.bottom - (mask.height * 0.2f).toInt()
        var y = y0
        while (y < y1) {
            val s = mask.spanAt(y) ?: run { y += 2; null }
            if (s != null) {
                val x0 = s[0] + ((s[1] - s[0]) * 0.2f).toInt()
                val x1 = s[1] - ((s[1] - s[0]) * 0.2f).toInt()
                var x = x0
                while (x < x1) {
                    val p = page.getPixel(x.coerceIn(0, page.width - 1), y.coerceIn(0, page.height - 1))
                    sum += 0.299 * Color.red(p) + 0.587 * Color.green(p) + 0.114 * Color.blue(p)
                    n++
                    x += 3
                }
            }
            y += 3
        }
        return if (n == 0) 255f else (sum / n).toFloat()
    }

    /** 去字後背景在文字框內的平均亮度（Rec.601）。 */
    private fun bgLuminance(page: Bitmap, rx0: Float, ry0: Float, rx1: Float, ry1: Float): Float {
        val w = page.width
        val h = page.height
        val x0 = rx0.toInt().coerceIn(0, w - 1)
        val y0 = ry0.toInt().coerceIn(0, h - 1)
        val x1 = rx1.toInt().coerceIn(x0 + 1, w)
        val y1 = ry1.toInt().coerceIn(y0 + 1, h)
        var sum = 0.0
        var count = 0
        for (y in y0 until y1 step maxOf(1, (y1 - y0) / 12)) {
            for (x in x0 until x1 step maxOf(1, (x1 - x0) / 12)) {
                val p = page.getPixel(x, y)
                sum += 0.299 * Color.red(p) + 0.587 * Color.green(p) + 0.114 * Color.blue(p)
                count++
            }
        }
        return (sum / count).toFloat()
    }

    private fun isCjk(text: String): Boolean = text.any {
        val o = it.code
        o in 0x3040..0x30FF || o in 0x4E00..0x9FFF || o in 0x3400..0x4DBF || o in 0xFF00..0xFFEF
    }

    /** 直排：欄右→左、格上→下、向上對齊；大小填滿放大後的文字框、每欄少 colTrim 格。每格＝1 字或 1 個縱中橫短串。 */
    private fun drawVertical(canvas: Canvas, x0: Float, y0: Float, x1: Float, y1: Float, text: String, fill: Paint, stroke: Paint, cfg: RenderConfig, onArt: Boolean = false) {
        val chars = text.filter { it != '\n' }
        if (chars.isEmpty()) return
        val cells = toVerticalCells(chars, cfg.tateChuYoko)  // 切格：一般字一格、短 ASCII 串併成一個縱中橫格
        val bw = (x1 - x0) * cfg.expandW         // 寬：放大後的文字框寬
        val colRoom = (y1 - y0) * cfg.expandH    // 直欄可用高（從文字框頂往下）
        var s = min(colRoom.toInt() - 3, (cfg.fontSizeMax * cfg.fontScale).roundToInt())
        var fitted: List<List<String>>? = null
        while (s >= minOf(5, cfg.fontSizeMin)) {
            val cpc = maxOf(1, ((colRoom - 3) / (s * 1.10f)).toInt() - cfg.colTrim)
            val attempt = splitColumnsV(cells, cpc)
            if (attempt.size * s * 1.18f + 2f <= bw && attempt.maxOf { it.size } * s * 1.10f + 2f <= colRoom) {
                fitted = attempt
                break
            }
            s--
        }
        val columns = fitted ?: return
        val size = s
        fill.textSize = size.toFloat(); stroke.textSize = size.toFloat()
        stroke.strokeWidth = maxOf(2f, size * (if (onArt) cfg.artStrokeRatio else STROKE_RATIO))  // 描邊隨字級；壓畫面區用更粗白邊
        val lh = size * 1.10f
        val cw = size * 1.18f
        val cols = columns.size
        val tcx = (x0 + x1) / 2f                  // 定位：水平置中於文字框中心
        val rightCx = tcx + cols * cw / 2f - cw / 2f
        val blockH = columns.maxOf { it.size } * lh // 垂直置中：以最長欄格數為塊高，置中於框
        val startCy = (y0 + y1) / 2f - blockH / 2f
        for (col in 0 until cols) {
            val cx = rightCx - col * cw
            var cy = startCy
            for (cell in columns[col]) {
                if (cell.length == 1 || cell.any { !isTcyChar(it) }) {
                    drawCharVertical(canvas, cell, cx, cy + lh / 2f, fill, stroke, cfg.fontBorder)
                } else {
                    drawTateChuYoko(canvas, cell, cx, cy + lh / 2f, cw, fill, stroke, cfg.fontBorder)
                }
                cy += lh
            }
        }
    }

    /**
     * 直排切格：一般字一格；連續短 ASCII 串（2–[MAX_TCY] 字的數字/字母/!?）併成一個縱中橫格（tate-chu-yoko）。
     * 單字 ASCII（如獨立「5」）維持單格；過長串（> MAX_TCY，如英文長詞）退回逐字（避免水平壓太扁）。
     */
    internal fun toVerticalCells(chars: String, enabled: Boolean): List<String> {
        val breaker = BreakIterator.getCharacterInstance(SIMPLIFIED_CHINESE)
        breaker.setText(chars)
        val graphemes = buildList {
            var from = breaker.first()
            var to = breaker.next()
            while (to != BreakIterator.DONE) {
                add(chars.substring(from, to))
                from = to
                to = breaker.next()
            }
        }
        if (!enabled) return graphemes
        val cells = ArrayList<String>()
        var i = 0
        while (i < graphemes.size) {
            var j = i
            while (j < graphemes.size && graphemes[j].singleOrNull()?.let(::isTcyChar) == true) j++
            if (j - i in 2..MAX_TCY) {
                cells.add(graphemes.subList(i, j).joinToString(""))
                i = j
            } else {
                cells.add(graphemes[i])
                i++
            }
        }
        return cells
    }

    private fun isTcyChar(c: Char): Boolean =
        c in '0'..'9' || c in 'A'..'Z' || c in 'a'..'z' || c == '!' || c == '?'

    /** 直排切欄＋行頭禁則：禁則字（單字標點）不置於欄頭、併回前一欄（最多 +2，避免暴衝）。 */
    internal fun splitColumnsV(cells: List<String>, cpc: Int): List<List<String>> {
        val cols = ArrayList<List<String>>()
        var i = 0
        val n = cells.size
        while (i < n) {
            var end = minOf(i + cpc, n)
            var ext = 0
            while (end < n && cells[end].length == 1 && cells[end][0] in NO_START && ext < 2) { end++; ext++ }
            cols.add(cells.subList(i, end).toList())
            i = end
        }
        return cols
    }

    /** 縱中橫：把短 ASCII 串在一個直排格內水平並排、置中於欄心；超出格寬只橫向壓縮（高度不變、與鄰字視覺一致）。 */
    internal fun drawTateChuYoko(canvas: Canvas, group: String, cx: Float, cyc: Float, cellW: Float, fill: Paint, stroke: Paint, border: Boolean) {
        val w = fill.measureText(group)
        val fm = fill.fontMetrics
        val baseline = cyc - (fm.ascent + fm.descent) / 2f
        val target = cellW * 0.92f
        val scaleX = if (w > target) target / w else 1f
        canvas.save()
        if (scaleX != 1f) canvas.scale(scaleX, 1f, cx, baseline)  // 只橫向縮、繞欄心
        val tx = cx - w / 2f
        if (border) canvas.drawText(group, tx, baseline, stroke)
        canvas.drawText(group, tx, baseline, fill)
        canvas.restore()
    }

    /** 橫排：列上→下、字左→右、向上對齊；大小填滿放大後的文字框。 */
    private fun drawHorizontal(
        canvas: Canvas, x0: Float, y0: Float, x1: Float, y1: Float, text: String,
        fill: Paint, stroke: Paint, cfg: RenderConfig, onArt: Boolean = false,
    ) {
        val width = ((x1 - x0) * cfg.expandW - 4f).toInt().coerceAtLeast(1)
        val height = ((y1 - y0) * cfg.expandH - 4f).coerceAtLeast(1f)
        val paint = TextPaint(fill)
        val maxSize = min(height.toInt(), (cfg.fontSizeMax * cfg.fontScale).roundToInt())
        for (size in maxSize downTo minOf(5, cfg.fontSizeMin)) {
            paint.textSize = size.toFloat()
            paint.textLocale = SIMPLIFIED_CHINESE
            paint.letterSpacing = if (onArt) 0f else 0.018f
            val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setIncludePad(true)
                .setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY)
                .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                .setLineSpacing(0f, 1.15f)
                .build()
            if (layout.height > height || (0 until layout.lineCount).any { layout.getLineWidth(it) > width }) continue
            canvas.save()
            canvas.translate((x0 + x1 - width) / 2f, (y0 + y1 - layout.height) / 2f)
            if (cfg.fontBorder) {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = maxOf(1f, size * if (onArt) cfg.artStrokeRatio else 0.055f)
                paint.color = stroke.color
                layout.draw(canvas)
            }
            paint.style = Paint.Style.FILL
            paint.color = fill.color
            layout.draw(canvas)
            canvas.restore()
            return
        }
    }

    /** 按气泡遮罩逐行排版：字号尽量大、行宽随遮罩形状变化、逐行居中。 */
    private fun drawHorizontalMasked(
        canvas: Canvas, mask: BubbleMask, text: String,
        fill: Paint, stroke: Paint, cfg: RenderConfig, onArt: Boolean = false,
    ) {
        val paint = TextPaint(fill)
        val padRatio = 0.05f
        // 短句（≤4 字）允许占到气泡高度的 85%，普通对白 65%，避免「好吧」这类小气泡字太小。
        val fillRatio = if (text.length <= 4) 0.85f else 0.65f
        val maxSize = min((mask.height * fillRatio).toInt(), cfg.fontSizeMax).coerceAtLeast(9)
        var size = -1
        var lines: List<String> = emptyList()
        var lh = 0f
        for (s in maxSize downTo max(8, cfg.fontSizeMin)) {
            paint.textSize = s.toFloat()
            val lhTry = s * 1.28f
            val maxLines = ((mask.height * 0.94f) / lhTry).toInt().coerceAtLeast(1)
            val bandH = maxLines * lhTry
            val bandTop = (mask.top + mask.bottom) / 2f - bandH / 2f
            val bandBottom = bandTop + bandH
            val wAvail = mask.minWidthBetween(bandTop.toInt(), bandBottom.toInt()) * (1f - 2 * padRatio)
            if (wAvail < s * 1.2f) continue
            val wrapped = wrapCjk(text, paint, wAvail)
            if (wrapped.size > maxLines) continue
            // 行高必须 ≥ 字号×1.26，不能为了填满高度压缩行距（会叠字）。
            val lineH = max(lhTry, s * 1.26f)
            val totalH = lineH * wrapped.size
            if (totalH > mask.height * 0.96f) continue
            val topY = (mask.top + mask.bottom) / 2f - totalH / 2f
            var ok = true
            wrapped.forEachIndexed { i, line ->
                val ly0 = (topY + i * lineH).toInt()
                val ly1 = (topY + (i + 1) * lineH).toInt()
                val w = mask.minWidthBetween(ly0, ly1) * (1f - 2 * padRatio)
                if (paint.measureText(line) > w) ok = false
            }
            if (!ok) continue
            size = s; lines = wrapped; lh = lineH
            break
        }
        if (size < 0) {
            size = max(8, cfg.fontSizeMin)
            paint.textSize = size.toFloat()
            lines = wrapCjk(text, paint, (mask.width * 0.9f).coerceAtLeast(20f))
            lh = size * 1.3f
        }
        val totalH = lh * lines.size
        val startY = ((mask.top + mask.bottom) / 2f) - totalH / 2f
        val fm = paint.fontMetrics
        for ((i, line) in lines.withIndex()) {
            val cy = startY + lh * (i + 0.5f)
            val cx = mask.centerXBetween((cy - lh / 2).toInt(), (cy + lh / 2).toInt())
            val tw = paint.measureText(line)
            val baseline = cy - (fm.ascent + fm.descent) / 2f
            if (cfg.fontBorder) {
                stroke.textSize = size.toFloat()
                stroke.strokeWidth = maxOf(2f, size * if (onArt) cfg.artStrokeRatio else 0.12f)
                canvas.drawText(line, cx - tw / 2f, baseline, stroke)
            }
            fill.textSize = size.toFloat()
            canvas.drawText(line, cx - tw / 2f, baseline, fill)
        }
    }

    /** 中文断行：ICU 行边界 + 行首禁则（标点不落行首）。 */
    private fun wrapCjk(text: String, paint: Paint, width: Float): List<String> {
        val flat = text.replace("\n", " ").replace("\\s+".toRegex(), " ").trim()
        if (flat.isEmpty()) return emptyList()
        val br = BreakIterator.getLineInstance(SIMPLIFIED_CHINESE)
        br.setText(flat)
        val segs = ArrayList<String>()
        var s = br.first(); var e = br.next()
        while (e != BreakIterator.DONE) { segs.add(flat.substring(s, e)); s = e; e = br.next() }
        val out = ArrayList<String>()
        var cur = StringBuilder()
        for (seg in segs) {
            if (cur.isNotEmpty() && paint.measureText(cur.toString() + seg) > width) {
                out.add(cur.toString()); cur = StringBuilder()
            }
            cur.append(seg)
            var str = cur.toString()
            while (paint.measureText(str) > width && str.length > 1) {
                var cut = str.length - 1
                while (cut > 1 && paint.measureText(str.substring(0, cut)) > width) cut--
                out.add(str.substring(0, cut))
                str = str.substring(cut)
            }
            cur = StringBuilder(str)
        }
        if (cur.isNotEmpty()) out.add(cur.toString())
        // 行首禁则
        for (i in 1 until out.size) {
            var head = out[i]
            while (head.isNotEmpty() && head[0] in FORBIDDEN_START && out[i - 1].isNotEmpty()) {
                head = out[i - 1].takeLast(1) + head
                out[i - 1] = out[i - 1].dropLast(1)
            }
            out[i] = head
        }
        return out.map { it.trim() }.filter { it.isNotEmpty() }
    }

    // 中文行首禁则字符（收尾标点、闭括号）
    private const val FORBIDDEN_START = "、。，．：；！？）〕】｝」』》〉…‥ー～”’%‰℃"
    internal fun drawCharVertical(canvas: Canvas, s: String, cx: Float, cyc: Float, fill: Paint, stroke: Paint, border: Boolean) {
        val w = fill.measureText(s)
        val fm = fill.fontMetrics
        val baseline = cyc - (fm.ascent + fm.descent) / 2f
        val rotate = s.length == 1 && s[0] in ROTATE_CHARS
        if (rotate) { canvas.save(); canvas.rotate(90f, cx, cyc) }
        if (border) canvas.drawText(s, cx - w / 2f, baseline, stroke)
        canvas.drawText(s, cx - w / 2f, baseline, fill)
        if (rotate) canvas.restore()
    }

    private val SIMPLIFIED_CHINESE = Locale.SIMPLIFIED_CHINESE
    private const val STROKE_RATIO = 0.10f  // 描邊寬＝字級×此比例（隨字級縮放）
    private const val MAX_TCY = 4  // 縱中橫一格最多併幾個 ASCII（涵蓋 2 位數年齡、4 位數年份；更長退回逐字避免壓太扁）
    private const val ROTATE_CHARS = "ー－—―‐~〜～…‥（）()「」『』【】〔〕［］｛｝〈〉《》＜＞<>｜|：;"
    // 行頭禁則：不可置於欄/行開頭（收尾標點、小假名）→ 併回前一欄/行（kinsoku）
    private const val NO_START = "、。，．：；！？”’）〕】｝」』》〉…‥ーゝゞヽヾ々ぁぃぅぇぉっゃゅょゎァィゥェォッャュョヮ"
}
