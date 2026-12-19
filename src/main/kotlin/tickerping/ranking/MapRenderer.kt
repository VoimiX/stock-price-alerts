package tickerping.ranking

import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.Locale
import javax.imageio.ImageIO
import kotlin.math.*

private val ink = Color(0x0B1422)
private val muted = Color(0xAEBFD2)
private val white = Color(0xF5FAFF)

internal fun tileColor(pct: Double): Color {
    val neutral = Color(0x39475C)
    val end = if (pct > 0) Color(0x00875E) else Color(0xCC2749)
    val weight = sqrt((abs(pct) / 3).coerceIn(0.0, 1.0))
    fun mix(a: Int, b: Int) = (a + weight * (b - a)).roundToInt()
    return Color(mix(neutral.red,end.red), mix(neutral.green,end.green), mix(neutral.blue,end.blue))
}

private fun number(value: Double) = String.format(Locale.ROOT, "%.2f", value).replace('.', ',')
private fun amount(value: Double) = when {
    value >= 1e9 -> number(value / 1e9) + " млрд ₽"
    value >= 1e6 -> number(value / 1e6) + " млн ₽"
    else -> number(value / 1e3) + " тыс. ₽"
}

private fun Graphics2D.text(value: String, x: Int, y: Int, size: Int, tone: Color, bold: Boolean = false) {
    font = Font(Font.SANS_SERIF, if (bold) Font.BOLD else Font.PLAIN, size)
    color = tone
    drawString(value, x, y)
}

// Split along the longer axis, keeping each rectangle proportional to its trading value.
private fun Graphics2D.drawTiles(items: List<MapTile>, x: Int, y: Int, w: Int, h: Int) {
    if (w < 1 || h < 1) return
    if (items.size > 1) {
        val total = items.sumOf { it.turnover }
        var part = items.first().turnover
        var mid = 1
        while (mid < items.lastIndex && part + items[mid].turnover / 2 < total / 2) {
            part += items[mid++].turnover
        }
        val span = max(w, h)
        if (span < 2) return
        val cut = (span * part / total).roundToInt().coerceIn(1, span - 1)
        val a = items.subList(0, mid)
        val b = items.subList(mid, items.size)
        if (w >= h) {
            drawTiles(a, x, y, cut, h)
            drawTiles(b, x + cut, y, w - cut, h)
        } else {
            drawTiles(a, x, y, w, cut)
            drawTiles(b, x, y + cut, w, h - cut)
        }
        return
    }
    val (ticker, value, pct) = items.single()
    color = tileColor(pct)
    val gap = if (min(w,h) < 40) 1 else 2
    val radius = min(16, min(w,h) / 5)
    fillRoundRect(x + gap, y + gap, max(1,w - 2*gap), max(1,h - 2*gap), radius, radius)
    val change = (if (pct > 0) "+" else if (pct < 0) "−" else "") + number(abs(pct)) + "%"
    val lines = if (w >= 145 && h >= 138) listOf(ticker,change,amount(value))
        else if (h >= 46 && w >= 62) listOf(ticker,change) else listOf(ticker)
    val base = min(72, ((h - 6) * .81 / lines.size).toInt())
    val sizes = listOf(base, (base * .78).toInt(), min(30, (base * .60).toInt()))
    val fonts = lines.mapIndexed { i, label ->
        val f = Font(Font.SANS_SERIF, if (i == 0) Font.BOLD else Font.PLAIN, max(1,sizes[i]))
        val width = getFontMetrics(f).stringWidth(label)
        f.deriveFont(max(1f, f.size * min(1f, (w - min(36f, w * .17f)) / max(1,width))))
    }
    val height = fonts.sumOf { getFontMetrics(it).height }
    var top = y + (h - height) / 2
    for ((i,label) in lines.withIndex()) {
        font = fonts[i]
        val m = fontMetrics
        color = white
        if (font.size >= 10 && height <= h - 2 && m.stringWidth(label) <= w - 4)
            drawString(label, x + (w - m.stringWidth(label)) / 2, top + m.ascent)
        top += m.height
    }
}

internal fun renderMap(map: MarketMap): ByteArray {
    require(map.tiles.isNotEmpty())
    val image = BufferedImage(1500, 1500, BufferedImage.TYPE_INT_RGB)
    val g = image.createGraphics()
    try {
        with(g) {
            setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            color = ink
            fillRect(0,0,1500,1500)
            text("Мосбиржа", 36, 76, 52, white, true)
            text("Основная сессия  /  ${map.date}  ·  ${map.time} МСК", 38, 125, 29, muted)
            val volume = amount(map.tiles.sumOf { it.turnover })
            text(volume, 1460 - getFontMetrics(Font(Font.SANS_SERIF, Font.BOLD, 44)).stringWidth(volume), 73, 44, white, true)
            text("Оборот на карте", 1212, 124, 28, muted)
            drawTiles(map.tiles, 30, 158, 1440, 1210)
            text("Площадь — оборот в ₽", 36, 1439, 29, white, true)
            text(map.coverage?.let { "TickerPing   /   $it" } ?: "TickerPing", 36, 1477, 25, muted)
            for (i in -3..3) {
                val left = 606 + (i + 3) * 124
                color = tileColor(i.toDouble())
                fillRoundRect(left, 1400, 118, 28, 8, 8)
                val label = when (i) { -3 -> "≤−3%"; 3 -> "≥+3%"; else -> (if (i > 0) "+" else "") + i + "%" }
                text(label, left + 59 - getFontMetrics(Font(Font.SANS_SERIF, Font.PLAIN, 26)).stringWidth(label)/2, 1465, 26, muted)
            }
        }
    } finally { g.dispose() }
    return ByteArrayOutputStream().use {
        check(ImageIO.write(image, "png", it))
        it.toByteArray()
    }
}
