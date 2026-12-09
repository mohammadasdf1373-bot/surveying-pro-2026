package com.surveyingpro.cad

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import android.util.Base64
import java.util.LinkedHashMap
import java.util.zip.GZIPInputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import java.nio.charset.Charset
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Small Autodesk SHX 1.0 stroke-font reader. The bundled NASKH_H font is used
 * for KATEB style text; unknown SHX fonts continue through the existing fallback.
 */
object ShxFontRenderer {
    private data class Font(val shapes: Map<Int, IntArray>, val above: Double, val below: Double)
    private data class Rendered(val path: Path, val advance: Double, val minY: Double, val maxY: Double)
    private data class Point(var x: Double, var y: Double)
    private data class State(
        var x: Double = 0.0,
        var y: Double = 0.0,
        var vectorScale: Double = 1.0,
        var penDown: Boolean = true,
        val stack: ArrayDeque<Point> = ArrayDeque()
    )

    private val fonts = HashMap<String, Font>()

    /** True when a DXF STYLE font filename is one of the bundled Persian SHX fonts. */
    fun supportsFont(value: String): Boolean = when (normalizeFontName(value)) {
        "naskh_h.shx", "naskh-h.shx", "naskh_h2.shx", "naskh-h2.shx",
        "naskhec.shx", "naskh-c.shx", "naskhc.shx", "naskhn.shx",
        "naskhd.shx", "naskh-d.shx" -> true
        else -> false
    }

    private fun normalizeFontName(value: String): String =
        value.trim().replace('\\\\', '/').substringAfterLast('/').lowercase()
    private val rendered = object : LinkedHashMap<String, Rendered>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Rendered>?): Boolean = size > 768
    }

    fun draw(
        context: Context,
        canvas: Canvas,
        entity: CadEntity,
        viewportScale: Double,
        screenX: (Double) -> Float,
        screenY: (Double) -> Float
    ): Boolean {
        val fontName = normalizeFontName(entity.textFontName)
        val assetBase = when (fontName) {
            "naskh_h.shx", "naskh-h.shx", "naskh_h2.shx", "naskh-h2.shx" -> "naskh_h"
            "naskhec.shx", "naskh-c.shx", "naskhc.shx", "naskhn.shx" -> "naskhec"
            "naskhd.shx", "naskh-d.shx" -> "naskhd"
            else -> return false
        }
        val font = synchronized(fonts) { fonts[assetBase] ?: loadFont(context, assetBase)?.also { fonts[assetBase] = it } } ?: return false
        val raw = KatebTextCodec.legacyBytes(entity.textContent ?: return false)
        if (raw.isEmpty()) return false
        val key = assetBase + ":" + raw.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val text = synchronized(rendered) { rendered[key] ?: renderText(font, raw).also { rendered[key] = it } }
        if (text.path.isEmpty()) return false

        val height = entity.textHeight.takeIf { it.isFinite() && it > 0.0 } ?: 1.0
        val unit = height / font.above.coerceAtLeast(1.0)
        val sx = (viewportScale * unit * entity.textWidthFactor.coerceIn(0.05, 20.0)).toFloat()
        val sy = (viewportScale * unit).toFloat()
        if (!sx.isFinite() || !sy.isFinite() || sx <= 0f || sy <= 0f) return false

        val horizontalOffset = when (entity.textHorizontalAlignment) {
            1, 4 -> -text.advance / 2.0
            2, 5 -> -text.advance
            else -> 0.0
        }
        val anchorX = entity.textAlignmentX ?: entity.xy[0]
        val anchorY = entity.textAlignmentY ?: entity.xy[1]
        val verticalOffset = when (entity.textVerticalAlignment) {
            1 -> font.below
            2 -> -(font.above - font.below) / 2.0
            3 -> -font.above
            else -> 0.0
        }

        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = entity.colorArgb ?: Color.rgb(220, 225, 230)
            style = Paint.Style.STROKE
            strokeWidth = (1.0 / max(viewportScale * unit, 1e-8)).toFloat().coerceIn(0.05f, 20f)
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
        canvas.save()
        canvas.translate(screenX(anchorX), screenY(anchorY))
        canvas.rotate(-entity.textRotationDegrees.toFloat())
        canvas.scale(sx, -sy)
        canvas.translate(horizontalOffset.toFloat(), verticalOffset.toFloat())
        canvas.drawPath(text.path, p)
        canvas.restore()
        return true
    }

    private fun loadFont(context: Context, assetBase: String): Font? = try {
        val encoded = context.assets.open("$assetBase.shx.gz.b64").bufferedReader().use { it.readText().trim() }
        val compressed = Base64.decode(encoded, Base64.DEFAULT)
        val bytes = GZIPInputStream(ByteArrayInputStream(compressed)).use { it.readBytes() }
        parseFont(bytes)
    } catch (_: Exception) {
        null
    }

    private fun u16(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xff) or ((data[offset + 1].toInt() and 0xff) shl 8)

    private fun parseFont(data: ByteArray): Font? {
        val signature = "AutoCAD-86 shapes 1.0".toByteArray(Charsets.US_ASCII)
        if (data.size < 29 || !data.copyOfRange(0, signature.size).contentEquals(signature)) return null
        var pos = 0x17
        if ((data[pos++].toInt() and 0xff) != 0x1a) return null
        val first = u16(data, pos); pos += 2
        val last = u16(data, pos); pos += 2
        val count = u16(data, pos); pos += 2
        if (count !in 1..4096 || first > last || pos + count * 4 > data.size) return null
        val index = ArrayList<Pair<Int, Int>>(count)
        repeat(count) {
            val number = u16(data, pos); pos += 2
            val size = u16(data, pos); pos += 2
            index.add(number to size)
        }
        val shapes = HashMap<Int, IntArray>(count)
        for ((number, size) in index) {
            if (size <= 0 || pos + size > data.size) return null
            val end = pos + size
            while (pos < end && data[pos].toInt() != 0) pos++
            if (pos >= end) return null
            pos++
            val codes = parseCodes(data, pos, end)
            pos = end
            shapes[number] = codes
        }
        val definition = shapes.remove(0) ?: return null
        if (definition.size < 3) return null
        return Font(shapes, definition[0].toDouble().coerceAtLeast(1.0), definition[1].toDouble())
    }

    private fun parseCodes(data: ByteArray, start: Int, end: Int): IntArray {
        var p = start
        val out = ArrayList<Int>(64)
        fun u8(): Int {
            if (p >= end) throw IndexOutOfBoundsException("SHX record truncated")
            return data[p++].toInt() and 0xff
        }
        fun i8(): Int {
            val value = u8()
            return if (value > 127) value - 256 else value
        }
        fun octant(): Int {
            val value = u8()
            return if ((value and 128) != 0) -(value and 127) else value
        }
        while (p < end) {
            val code = u8()
            out.add(code)
            if (code == 0) break
            when {
                code in setOf(1, 2, 5, 6, 14) || code > 14 -> Unit
                code == 3 || code == 4 -> out.add(u8())
                code == 7 -> out.add(u8())
                code == 8 -> { out.add(i8()); out.add(i8()) }
                code == 9 -> {
                    while (p + 1 < end) {
                        val x = i8(); val y = i8()
                        out.add(x); out.add(y)
                        if (x == 0 && y == 0) break
                    }
                }
                code == 10 -> { out.add(u8()); out.add(octant()) }
                code == 11 -> {
                    out.add(u8()); out.add(u8()); out.add(u8()); out.add(u8()); out.add(octant())
                }
                code == 12 -> { out.add(i8()); out.add(i8()); out.add(i8()) }
                code == 13 -> {
                    while (p + 1 < end) {
                        val x = i8(); val y = i8()
                        out.add(x); out.add(y)
                        if (x == 0 && y == 0) break
                        out.add(i8())
                    }
                }
            }
        }
        return out.toIntArray()
    }

    private fun renderText(font: Font, bytes: ByteArray): Rendered {
        val path = Path()
        val state = State()
        path.moveTo(0f, 0f)
        for (b in bytes) {
            val shape = b.toInt() and 0xff
            renderShape(font, shape, state, path, 0)
            state.y = 0.0
            path.moveTo(state.x.toFloat(), 0f)
            state.penDown = true
        }
        val bounds = RectF()
        path.computeBounds(bounds, true)
        return Rendered(path, state.x, bounds.top.toDouble(), bounds.bottom.toDouble())
    }

    private fun renderShape(font: Font, number: Int, s: State, path: Path, depth: Int) {
        if (depth > 20) return
        val codes = font.shapes[number] ?: return
        var i = 0
        var skipNext = false
        s.penDown = true
        while (i < codes.size) {
            val code = codes[i++]
            if (code == 0) break
            if (code > 15 && !skipNext) {
                val angle = code and 15
                val length = (code ushr 4) and 15
                val vx = doubleArrayOf(1.0,1.0,1.0,0.5,0.0,-0.5,-1.0,-1.0,-1.0,-1.0,-1.0,-0.5,0.0,0.5,1.0,1.0)[angle] * length
                val vy = doubleArrayOf(0.0,0.5,1.0,1.0,1.0,1.0,1.0,0.5,0.0,-0.5,-1.0,-1.0,-1.0,-1.0,-1.0,-0.5)[angle] * length
                displacement(s, path, vx, vy)
            } else when (code) {
                1 -> if (!skipNext) s.penDown = true
                2 -> if (!skipNext) s.penDown = false
                3, 4 -> {
                    val factor = codes.getOrNull(i++)?.toDouble()?.takeIf { it > 0.0 } ?: 1.0
                    if (!skipNext) s.vectorScale = if (code == 3) s.vectorScale / factor else s.vectorScale * factor
                }
                5 -> if (!skipNext) s.stack.addLast(Point(s.x, s.y))
                6 -> if (!skipNext && s.stack.isNotEmpty()) {
                    val q = s.stack.removeLast(); s.x = q.x; s.y = q.y; path.moveTo(s.x.toFloat(), s.y.toFloat())
                }
                7 -> {
                    val sub = codes.getOrNull(i++) ?: -1
                    if (!skipNext) renderShape(font, sub, s, path, depth + 1)
                }
                8 -> {
                    val x = codes.getOrNull(i++) ?: 0; val y = codes.getOrNull(i++) ?: 0
                    if (!skipNext) displacement(s, path, x.toDouble(), y.toDouble())
                }
                9 -> {
                    while (i + 1 < codes.size) {
                        val x = codes[i++]; val y = codes[i++]
                        if (x == 0 && y == 0) break
                        if (!skipNext) displacement(s, path, x.toDouble(), y.toDouble())
                    }
                }
                10 -> {
                    val radius = codes.getOrNull(i++)?.toDouble() ?: 0.0
                    val specs = codes.getOrNull(i++) ?: 0
                    if (!skipNext && radius > 0) {
                        val startOct = (abs(specs) ushr 4) and 15
                        val span = ((abs(specs) and 15).let { if (it == 0) 8 else it })
                        val ccw = specs >= 0
                        val a0 = Math.toRadians(startOct * 45.0)
                        val a1 = a0 + Math.toRadians(span * 45.0) * if (ccw) 1 else -1
                        drawArc(s, path, radius * s.vectorScale, a0, a1, ccw)
                    }
                }
                11 -> {
                    val startOff = codes.getOrNull(i++)?.toDouble() ?: 0.0
                    var endOff = codes.getOrNull(i++)?.toDouble() ?: 0.0
                    val radius = (((codes.getOrNull(i++) ?: 0) shl 8) + (codes.getOrNull(i++) ?: 0)).toDouble()
                    val specs = codes.getOrNull(i++) ?: 0
                    if (!skipNext && radius > 0) {
                        if (endOff == 0.0) endOff = 256.0
                        val startOct = (abs(specs) ushr 4) and 15
                        val span = (abs(specs) and 15).let { if (it == 0) 8 else it }
                        val ccw = specs >= 0
                        val start = Math.toRadians(startOct * 45.0 + if (ccw) startOff * 45.0 / 256.0 else -startOff * 45.0 / 256.0)
                        val endOct = if (ccw) startOct + span - 1 else startOct - span + 1
                        val end = Math.toRadians(endOct * 45.0 + if (ccw) endOff * 45.0 / 256.0 else -endOff * 45.0 / 256.0)
                        drawArc(s, path, radius * s.vectorScale, if (ccw) start else end, if (ccw) end else start, ccw)
                    }
                }
                12 -> {
                    val x = codes.getOrNull(i++) ?: 0; val y = codes.getOrNull(i++) ?: 0; val bulge = codes.getOrNull(i++) ?: 0
                    if (!skipNext) drawBulge(s, path, x.toDouble(), y.toDouble(), bulge.toDouble())
                }
                13 -> {
                    while (i + 1 < codes.size) {
                        val x = codes[i++]; val y = codes[i++]
                        if (x == 0 && y == 0) break
                        val bulge = codes.getOrNull(i++) ?: 0
                        if (!skipNext) drawBulge(s, path, x.toDouble(), y.toDouble(), bulge.toDouble())
                    }
                }
                14 -> { skipNext = true; continue }
            }
            skipNext = false
        }
    }

    private fun displacement(s: State, path: Path, dx: Double, dy: Double) {
        s.x += dx * s.vectorScale; s.y += dy * s.vectorScale
        if (s.penDown) path.lineTo(s.x.toFloat(), s.y.toFloat()) else path.moveTo(s.x.toFloat(), s.y.toFloat())
    }

    private fun drawArc(s: State, path: Path, radius: Double, start: Double, end: Double, ccw: Boolean) {
        if (radius <= 0.0) return
        val cx = s.x - radius * cos(start)
        val cy = s.y - radius * sin(start)
        val sweep = if (ccw) positiveAngle(end - start) else -positiveAngle(start - end)
        val steps = ceil(abs(sweep) * max(radius, 1.0) / 2.0).toInt().coerceIn(4, 96)
        for (k in 1..steps) {
            val a = start + sweep * k / steps
            val x = cx + radius * cos(a); val y = cy + radius * sin(a)
            if (s.penDown) path.lineTo(x.toFloat(), y.toFloat()) else path.moveTo(x.toFloat(), y.toFloat())
        }
        s.x = cx + radius * cos(start + sweep); s.y = cy + radius * sin(start + sweep)
    }

    private fun positiveAngle(value: Double): Double {
        var a = value % (2.0 * PI)
        if (a < 0) a += 2.0 * PI
        return a
    }

    private fun drawBulge(s: State, path: Path, dx0: Double, dy0: Double, rawBulge: Double) {
        val dx = dx0 * s.vectorScale; val dy = dy0 * s.vectorScale
        val b = rawBulge / 127.0
        if (abs(b) < 1e-9) { displacement(s, path, dx0, dy0); return }
        val chord = sqrt(dx * dx + dy * dy)
        if (chord < 1e-9) return
        val cx = s.x + dx / 2.0 - dy / chord * chord * (1.0 - b * b) / (4.0 * b)
        val cy = s.y + dy / 2.0 + dx / chord * chord * (1.0 - b * b) / (4.0 * b)
        val radius = sqrt((s.x - cx) * (s.x - cx) + (s.y - cy) * (s.y - cy))
        val a0 = atan2(s.y - cy, s.x - cx)
        val sweep = 4.0 * atan(b)
        val steps = ceil(abs(sweep) * max(radius, 1.0) / 2.0).toInt().coerceIn(4, 96)
        for (k in 1..steps) {
            val a = a0 + sweep * k / steps
            val x = cx + radius * cos(a); val y = cy + radius * sin(a)
            if (s.penDown) path.lineTo(x.toFloat(), y.toFloat()) else path.moveTo(x.toFloat(), y.toFloat())
        }
        s.x += dx; s.y += dy
    }
}
