package com.surveyingpro.cad

import java.io.BufferedReader
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.Charset
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Streaming ASCII DXF reader. Imports model-space entities and resolves entity
 * colors from true-color (420), indexed color (62), or the layer table.
 */
data class DxfReadSummary(val importedEntities: Int, val unsupportedEntities: Int, val unsupportedTypes: Set<String>)

object DxfStreamReader {
    private data class DxfTextStyle(
        val font: String = "",
        val bigFont: String = "",
        val widthFactor: Double = 1.0,
        val obliqueDegrees: Double = 0.0,
        val fixedHeight: Double = 0.0
    )
    private data class LegacyPolyline(
        val points: ArrayList<Pair<Double, Double>>,
        val closed: Boolean,
        val layer: String,
        val color: Int?
    )

    fun read(input: InputStream, onEntity: (CadEntity) -> Unit, onProgress: (Long) -> Unit = {}): DxfReadSummary {
        // Honor the code page declared in the DXF header (ANSI_1256 for this survey drawing).
        // The stream is reset after inspecting the header, so geometry and entity parsing remain streaming.
        val source = BufferedInputStream(input)
        source.mark(128 * 1024)
        val headerBytes = ByteArray(128 * 1024)
        val headerLength = source.read(headerBytes).coerceAtLeast(0)
        source.reset()
        val headerText = String(headerBytes, 0, headerLength, Charsets.ISO_8859_1)
        val marker = headerText.indexOf("DWGCODEPAGE", ignoreCase = true)
        val declaredCodePage = if (marker >= 0) {
            Regex("ANSI_[0-9]+|UTF-8", RegexOption.IGNORE_CASE)
                .find(headerText.substring(marker + "DWGCODEPAGE".length))?.value?.uppercase().orEmpty()
        } else ""
        val dxfCharset = when (declaredCodePage) {
            "ANSI_1256" -> Charset.forName("windows-1256")
            "ANSI_1252" -> Charset.forName("windows-1252")
            "ANSI_1251" -> Charset.forName("windows-1251")
            "ANSI_1254" -> Charset.forName("windows-1254")
            "ANSI_932" -> Charset.forName("windows-932")
            "UTF-8" -> Charsets.UTF_8
            else -> Charsets.UTF_8
        }
        val reader = BufferedReader(InputStreamReader(source, dxfCharset), 64 * 1024)
        var entityType = ""
        val fields = ArrayList<Pair<Int, String>>(32)
        // O(1) access to the first occurrence of common DXF group codes.
        // Keep the ordered field list as well: repeated codes are meaningful for polylines/HATCH.
        val firstFields = HashMap<Int, String>(32)
        val layerColors = HashMap<String, Int>()
        val textStyles = HashMap<String, DxfTextStyle>()
        var linePairs = 0L
        var bytesRead = 0L
        var importedCount = 0
        var unsupportedCount = 0
        val unsupportedTypes = linkedSetOf<String>()
        var inEntities = false
        var inTables = false
        var pendingPolyline: LegacyPolyline? = null

        fun field(code: Int): String? = firstFields[code]
        fun number(code: Int): Double? = field(code)?.toDoubleOrNull()?.takeIf { it.isFinite() }
        fun layerName(): String = field(8)?.ifBlank { "0" } ?: "0"

        fun emitLegacyPolyline() {
            val poly = pendingPolyline ?: return
            if (poly.points.size >= 2) {
                val coords = DoubleArray(poly.points.size * 2)
                poly.points.forEachIndexed { index, point ->
                    coords[index * 2] = point.first
                    coords[index * 2 + 1] = point.second
                }
                val resolved = poly.color ?: layerColors[poly.layer.lowercase()] ?: DEFAULT_COLOR
                onEntity(CadEntity(coords, poly.closed, poly.layer, resolved))
                importedCount++
            }
            pendingPolyline = null
        }

        fun flush() {
            when (entityType) {
                "SECTION" -> {
                    val section = field(2)
                    inEntities = section?.equals("ENTITIES", ignoreCase = true) == true
                    inTables = section?.equals("TABLES", ignoreCase = true) == true
                }
                "ENDSEC" -> {
                    emitLegacyPolyline()
                    inEntities = false
                    inTables = false
                }
                "LAYER" -> if (inTables) {
                    val name = field(2)?.ifBlank { "0" } ?: "0"
                    val index = field(62)?.toIntOrNull()
                    val trueColor = field(420)?.toLongOrNull()?.toInt()
                    val color = trueColor?.let { 0xFF000000.toInt() or (it and 0x00FFFFFF) }
                        ?: index?.let { aciColor(abs(it)) }
                    if (color != null) layerColors[name.lowercase()] = color
                }
                "STYLE" -> if (inTables) {
                    val name = field(2)?.ifBlank { "Standard" } ?: "Standard"
                    val width = field(41)?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: 1.0
                    val oblique = field(50)?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0
                    val fixedHeight = field(40)?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
                    textStyles[name.lowercase()] = DxfTextStyle(
                        font = field(3).orEmpty(),
                        bigFont = field(4).orEmpty(),
                        widthFactor = width,
                        obliqueDegrees = oblique,
                        fixedHeight = fixedHeight
                    )
                }
                "POLYLINE" -> if (inEntities) {
                    emitLegacyPolyline()
                    val flags = field(70)?.toIntOrNull() ?: 0
                    val layer = layerName()
                    val color = entityColor(firstFields, layerColors, layer)
                    pendingPolyline = LegacyPolyline(ArrayList(), (flags and 1) != 0, layer, color)
                }
                "VERTEX" -> if (inEntities && pendingPolyline != null) {
                    val x = number(10)
                    val y = number(20)
                    if (x != null && y != null) pendingPolyline?.points?.add(x to y)
                }
                "SEQEND" -> if (inEntities) emitLegacyPolyline()
                else -> if (inEntities) {
                    val decoded = decode(entityType, fields, firstFields, layerColors, textStyles)
                    if (decoded != null) { onEntity(decoded); importedCount++ }
                    else { unsupportedCount++; unsupportedTypes.add(entityType) }
                }
            }
            fields.clear()
            firstFields.clear()
        }

        while (true) {
            val codeLine = reader.readLine() ?: break
            val value = reader.readLine() ?: break
            linePairs++
            bytesRead += codeLine.length.toLong() + value.length.toLong() + 2L
            val code = codeLine.trim().toIntOrNull() ?: continue
            if (code == 0) {
                flush()
                entityType = value.trim().uppercase()
            } else if (entityType.isNotEmpty()) {
                val trimmedValue = value.trim()
                fields.add(code to trimmedValue)
                if (!firstFields.containsKey(code)) firstFields[code] = trimmedValue
            }
            if (linePairs % 20_000L == 0L) onProgress(bytesRead)
        }
        flush()
        emitLegacyPolyline()
        return DxfReadSummary(importedCount, unsupportedCount, unsupportedTypes)
    }

    private fun decode(
        type: String,
        fields: List<Pair<Int, String>>,
        firstFields: Map<Int, String>,
        layerColors: Map<String, Int>,
        textStyles: Map<String, DxfTextStyle>
    ): CadEntity? {
        fun first(code: Int): String? = firstFields[code]
        fun number(code: Int): Double? = first(code)?.toDoubleOrNull()?.takeIf { it.isFinite() }
        val layer = first(8)?.ifBlank { "0" } ?: "0"
        val color = entityColor(firstFields, layerColors, layer) ?: DEFAULT_COLOR

        when (type) {
            "LINE" -> {
                val x1 = number(10) ?: return null
                val y1 = number(20) ?: return null
                val x2 = number(11) ?: return null
                val y2 = number(21) ?: return null
                return CadEntity(doubleArrayOf(x1, y1, x2, y2), false, layer, color)
            }
            "POINT" -> {
                val x = number(10) ?: return null
                val y = number(20) ?: return null
                return CadEntity(doubleArrayOf(x, y), false, layer, color)
            }
            "LWPOLYLINE" -> {
                val points = ArrayList<Pair<Double, Double>>()
                var pendingX: Double? = null
                for ((code, value) in fields) {
                    if (code == 10) pendingX = value.toDoubleOrNull()?.takeIf { it.isFinite() }
                    if (code == 20 && pendingX != null) {
                        val y = value.toDoubleOrNull()?.takeIf { it.isFinite() }
                        if (y != null) points.add(pendingX!! to y)
                        pendingX = null
                    }
                }
                if (points.size < 2) return null
                val elevation = number(38) ?: 0.0
                val normalX = number(210) ?: 0.0
                val normalY = number(220) ?: 0.0
                val normalZ = number(230) ?: 1.0
                val xy = DoubleArray(points.size * 2)
                points.forEachIndexed { index, p ->
                    val wcs = ocsToWcs(p.first, p.second, elevation, normalX, normalY, normalZ)
                    xy[index * 2] = wcs.first
                    xy[index * 2 + 1] = wcs.second
                }
                val closed = ((number(70)?.toInt() ?: 0) and 1) != 0
                return CadEntity(xy, closed, layer, color)
            }
            "CIRCLE" -> {
                val cx = number(10) ?: return null
                val cy = number(20) ?: return null
                val radius = number(40)?.takeIf { it > 0.0 } ?: return null
                return sampledCurve(cx, cy, radius, 0.0, 360.0, 64, true, layer, color)
            }
            "ARC" -> {
                val cx = number(10) ?: return null
                val cy = number(20) ?: return null
                val radius = number(40)?.takeIf { it > 0.0 } ?: return null
                val start = number(50) ?: return null
                var end = number(51) ?: return null
                while (end <= start) end += 360.0
                val segments = ((end - start) / 5.0).toInt().coerceIn(8, 144)
                return sampledCurve(cx, cy, radius, start, end, segments, false, layer, color)
            }
            "HATCH" -> return decodeHatch(fields, layer, color)
            "TEXT", "MTEXT" -> {
                val x = number(10) ?: return null
                val y = number(20) ?: return null
                val textValue = if (type == "MTEXT") {
                    fields.filter { it.first == 3 || it.first == 1 }.joinToString("") { it.second }
                } else first(1).orEmpty()
                if (textValue.isBlank()) return null
                val styleName = first(7)?.ifBlank { "Standard" } ?: "Standard"
                val style = textStyles[styleName.lowercase()] ?: DxfTextStyle()
                val rawHeight = number(40) ?: 0.0
                val effectiveHeight = if (rawHeight > 0.0) rawHeight else style.fixedHeight.takeIf { it > 0.0 } ?: 1.0
                val entityWidthFactor = if (type == "MTEXT") style.widthFactor else
                    (number(41) ?: 1.0).coerceAtLeast(0.01) * style.widthFactor
                val mtextAttachment = number(71)?.toInt() ?: 1
                val horizontal = if (type == "MTEXT") ((mtextAttachment - 1).coerceIn(0, 8) % 3) else number(72)?.toInt() ?: 0
                val vertical = if (type == "MTEXT") {
                    when ((mtextAttachment - 1).coerceIn(0, 8) / 3) { 0 -> 3; 1 -> 2; else -> 1 }
                } else number(73)?.toInt() ?: 0
                val alignX = if (type == "TEXT" && (horizontal != 0 || vertical != 0)) number(11) else null
                val alignY = if (alignX != null) number(21) else null
                return CadEntity(
                    xy = doubleArrayOf(x, y),
                    layer = layer,
                    colorArgb = color,
                    textContent = textValue,
                    textHeight = effectiveHeight.coerceAtLeast(0.001),
                    textRotationDegrees = number(50) ?: 0.0,
                    textWidthFactor = entityWidthFactor.coerceIn(0.05, 20.0),
                    textStyleName = styleName,
                    textObliqueDegrees = number(51) ?: style.obliqueDegrees,
                    textHorizontalAlignment = horizontal,
                    textVerticalAlignment = vertical,
                    textBoxWidth = if (type == "MTEXT") (number(41) ?: 0.0).coerceAtLeast(0.0) else 0.0,
                    textLineSpacingFactor = (number(44) ?: 1.0).coerceIn(0.5, 4.0),
                    textAlignmentX = alignX,
                    textAlignmentY = alignY,
                    textFontName = style.font
                )
            }
        }
        return null
    }

    /**
     * Decode HATCH boundary paths without treating arc centres or pattern
     * definition coordinates as vertices. Supports polyline paths (including
     * bulge arcs), line edges and circular-arc edges. All loops are retained so
     * EVEN_ODD fill correctly preserves islands/holes.
     */
    private fun decodeHatch(fields: List<Pair<Int, String>>, layer: String, color: Int): CadEntity? {
        val loops = ArrayList<DoubleArray>()
        val elevation = fields.firstOrNull { it.first == 30 }?.second?.toDoubleOrNull()
            ?.takeIf { it.isFinite() } ?: 0.0
        val normalX = fields.firstOrNull { it.first == 210 }?.second?.toDoubleOrNull()
            ?.takeIf { it.isFinite() } ?: 0.0
        val normalY = fields.firstOrNull { it.first == 220 }?.second?.toDoubleOrNull()
            ?.takeIf { it.isFinite() } ?: 0.0
        val normalZ = fields.firstOrNull { it.first == 230 }?.second?.toDoubleOrNull()
            ?.takeIf { it.isFinite() } ?: 1.0

        fun closeEnough(a: Pair<Double, Double>, b: Pair<Double, Double>): Boolean =
            hypot(a.first - b.first, a.second - b.second) <= 1e-8

        fun appendArc(
            out: ArrayList<Pair<Double, Double>>,
            cx: Double, cy: Double, radius: Double,
            startDegrees: Double, sweepDegrees: Double
        ) {
            if (!cx.isFinite() || !cy.isFinite() || !radius.isFinite() || radius <= 0.0) return
            val steps = ceil(abs(sweepDegrees) / 5.0).toInt().coerceIn(2, 720)
            val firstAngle = Math.toRadians(startDegrees)
            val start = (cx + radius * cos(firstAngle)) to (cy + radius * sin(firstAngle))
            if (out.isEmpty()) out.add(start)
            else if (!closeEnough(out.last(), start)) out.add(start)
            for (step in 1..steps) {
                val angle = Math.toRadians(startDegrees + sweepDegrees * step / steps)
                out.add((cx + radius * cos(angle)) to (cy + radius * sin(angle)))
            }
        }

        var index = 0
        while (index < fields.size) {
            if (fields[index].first != 92) { index++; continue }
            val pathFlags = fields[index].second.toIntOrNull() ?: 0
            index++
            while (index < fields.size && fields[index].first != 93 &&
                fields[index].first != 92 && fields[index].first != 78) index++
            if (index >= fields.size || fields[index].first != 93) continue
            val itemCount = (fields[index].second.toIntOrNull() ?: 0).coerceIn(0, 100000)
            index++
            val loop = ArrayList<Pair<Double, Double>>()

            if ((pathFlags and 2) != 0) {
                var closed = false
                var hasBulge = false
                while (index < fields.size && fields[index].first != 10 &&
                    fields[index].first != 92 && fields[index].first != 93 && fields[index].first != 78) {
                    when (fields[index].first) {
                        72 -> hasBulge = fields[index].second.toIntOrNull() == 1
                        73 -> closed = fields[index].second.toIntOrNull() == 1
                    }
                    index++
                }
                val vertices = ArrayList<Triple<Double, Double, Double>>(itemCount.coerceAtMost(10000))
                var readCount = 0
                while (index < fields.size && readCount < itemCount &&
                    fields[index].first != 92 && fields[index].first != 93 && fields[index].first != 78) {
                    if (fields[index].first != 10) { index++; continue }
                    val x = fields[index].second.toDoubleOrNull()
                    index++
                    var y: Double? = null
                    var bulge = 0.0
                    while (index < fields.size && fields[index].first != 10 &&
                        fields[index].first != 92 && fields[index].first != 93 && fields[index].first != 78) {
                        when (fields[index].first) {
                            20 -> y = fields[index].second.toDoubleOrNull()
                            42 -> bulge = fields[index].second.toDoubleOrNull() ?: 0.0
                        }
                        index++
                    }
                    if (x != null && y != null && x.isFinite() && y.isFinite()) {
                        vertices.add(Triple(x, y, if (hasBulge) bulge else 0.0))
                    }
                    readCount++
                }
                if (vertices.size >= 2) {
                    val segmentCount = if (closed) vertices.size else vertices.size - 1
                    for (segment in 0 until segmentCount) {
                        val a = vertices[segment]
                        val b = vertices[(segment + 1) % vertices.size]
                        val startPoint = a.first to a.second
                        if (loop.isEmpty()) loop.add(startPoint)
                        else if (!closeEnough(loop.last(), startPoint)) loop.add(startPoint)
                        val dx = b.first - a.first
                        val dy = b.second - a.second
                        val chord = hypot(dx, dy)
                        val bulge = a.third
                        if (abs(bulge) > 1e-10 && chord > 1e-10) {
                            val sweep = Math.toDegrees(4.0 * kotlin.math.atan(bulge))
                            val offset = chord * (1.0 - bulge * bulge) / (4.0 * bulge)
                            val cx = (a.first + b.first) / 2.0 - (dy / chord) * offset
                            val cy = (a.second + b.second) / 2.0 + (dx / chord) * offset
                            val radius = hypot(a.first - cx, a.second - cy)
                            val startAngle = Math.toDegrees(kotlin.math.atan2(a.second - cy, a.first - cx))
                            val steps = ceil(abs(sweep) / 5.0).toInt().coerceIn(2, 720)
                            for (step in 1 until steps) {
                                val angle = Math.toRadians(startAngle + sweep * step / steps)
                                loop.add((cx + radius * cos(angle)) to (cy + radius * sin(angle)))
                            }
                        }
                        loop.add(b.first to b.second)
                    }
                }
            } else {
                var edgesRead = 0
                while (index < fields.size && edgesRead < itemCount &&
                    fields[index].first != 92 && fields[index].first != 93 && fields[index].first != 78) {
                    if (fields[index].first != 72) { index++; continue }
                    val edgeType = fields[index].second.toIntOrNull() ?: 0
                    index++
                    val edgeData = ArrayList<Pair<Int, String>>()
                    while (index < fields.size && fields[index].first != 72 &&
                        fields[index].first != 92 && fields[index].first != 93 && fields[index].first != 78) {
                        edgeData.add(fields[index])
                        index++
                    }
                    edgesRead++
                    fun edgeValue(code: Int): Double? = edgeData.firstOrNull { it.first == code }
                        ?.second?.toDoubleOrNull()?.takeIf { it.isFinite() }
                    when (edgeType) {
                        1 -> {
                            val x1 = edgeValue(10); val y1 = edgeValue(20)
                            val x2 = edgeValue(11); val y2 = edgeValue(21)
                            if (x1 != null && y1 != null && x2 != null && y2 != null) {
                                val a = x1 to y1
                                if (loop.isEmpty()) loop.add(a)
                                else if (!closeEnough(loop.last(), a)) loop.add(a)
                                loop.add(x2 to y2)
                            }
                        }
                        2 -> {
                            val cx = edgeValue(10); val cy = edgeValue(20)
                            val radius = edgeValue(40); val start = edgeValue(50); val end = edgeValue(51)
                            if (cx != null && cy != null && radius != null && start != null && end != null) {
                                val ccw = edgeValue(73)?.toInt() == 1
                                var sweep = if (ccw) end - start else start - end
                                while (sweep < 0.0) sweep += 360.0
                                while (sweep >= 360.0) sweep -= 360.0
                                if (!ccw) sweep = -sweep
                                appendArc(loop, cx, cy, radius, start, sweep)
                            }
                        }
                        3 -> {
                            // DXF elliptical edge: major-axis vector (11/21), ratio (40),
                            // parameter angles (50/51, radians) and orientation (73).
                            val cx = edgeValue(10); val cy = edgeValue(20)
                            val mx = edgeValue(11); val my = edgeValue(21)
                            val ratio = edgeValue(40); val start = edgeValue(50); val end = edgeValue(51)
                            if (cx != null && cy != null && mx != null && my != null &&
                                ratio != null && ratio > 0.0 && start != null && end != null) {
                                val ccw = edgeValue(73)?.toInt() == 1
                                var sweep = if (ccw) end - start else start - end
                                while (sweep < 0.0) sweep += 2.0 * Math.PI
                                while (sweep >= 2.0 * Math.PI) sweep -= 2.0 * Math.PI
                                if (!ccw) sweep = -sweep
                                val steps = ceil(abs(sweep) / (Math.PI / 90.0)).toInt().coerceIn(4, 720)
                                for (step in 0..steps) {
                                    val t = start + sweep * step / steps
                                    val point = (cx + mx * cos(t) - my * ratio * sin(t)) to
                                        (cy + my * cos(t) + mx * ratio * sin(t))
                                    if (loop.isEmpty() || !closeEnough(loop.last(), point)) loop.add(point)
                                }
                            }
                        }
                        4 -> {
                            // Spline edge: prefer fit points, then control points. Sample a
                            // Catmull-Rom chain so curved boundaries remain curved in the fill.
                            fun pairs(xCode: Int, yCode: Int): List<Pair<Double, Double>> {
                                val xs = edgeData.filter { it.first == xCode }.mapNotNull { it.second.toDoubleOrNull() }
                                val ys = edgeData.filter { it.first == yCode }.mapNotNull { it.second.toDoubleOrNull() }
                                return xs.zip(ys).filter { it.first.isFinite() && it.second.isFinite() }
                            }
                            val fit = pairs(11, 21)
                            val control = pairs(10, 20)
                            val source = if (fit.size >= 2) fit else control
                            if (source.size >= 2) {
                                fun catmull(a: Double, b: Double, c: Double, d: Double, t: Double): Double {
                                    val t2 = t * t
                                    val t3 = t2 * t
                                    return 0.5 * (2.0 * b + (-a + c) * t +
                                        (2.0 * a - 5.0 * b + 4.0 * c - d) * t2 +
                                        (-a + 3.0 * b - 3.0 * c + d) * t3)
                                }
                                if (loop.isEmpty()) loop.add(source.first())
                                for (segment in 0 until source.lastIndex) {
                                    val p0 = source[(segment - 1).coerceAtLeast(0)]
                                    val p1 = source[segment]
                                    val p2 = source[segment + 1]
                                    val p3 = source[(segment + 2).coerceAtMost(source.lastIndex)]
                                    for (step in 1..12) {
                                        val t = step / 12.0
                                        val point = catmull(p0.first, p1.first, p2.first, p3.first, t) to
                                            catmull(p0.second, p1.second, p2.second, p3.second, t)
                                        if (loop.isEmpty() || !closeEnough(loop.last(), point)) loop.add(point)
                                    }
                                }
                            }
                        }
                        else -> Unit
                    }
                }
            }

            if (loop.size >= 3) {
                val cleaned = ArrayList<Pair<Double, Double>>(loop.size)
                for (point in loop) {
                    if (cleaned.isEmpty() || !closeEnough(cleaned.last(), point)) cleaned.add(point)
                }
                if (cleaned.size >= 3) {
                    if (!closeEnough(cleaned.first(), cleaned.last())) cleaned.add(cleaned.first())
                    val wcs = DoubleArray(cleaned.size * 2)
                    cleaned.forEachIndexed { i, point ->
                        val transformed = ocsToWcs(point.first, point.second, elevation, normalX, normalY, normalZ)
                        wcs[i * 2] = transformed.first
                        wcs[i * 2 + 1] = transformed.second
                    }
                    loops.add(wcs)
                }
            }
        }

        if (loops.isEmpty()) return null
        val outer = loops.first()
        val solid = fields.firstOrNull { it.first == 70 }?.second?.toIntOrNull() == 1
        val overallAngle = fields.firstOrNull { it.first == 52 }?.second?.toDoubleOrNull()
            ?.takeIf { it.isFinite() } ?: 0.0
        val patternScale = (fields.firstOrNull { it.first == 41 }?.second?.toDoubleOrNull()
            ?.takeIf { it.isFinite() && abs(it) > 1e-12 } ?: 1.0).let { abs(it) }
        val patternName = fields.firstOrNull { it.first == 2 }?.second.orEmpty()
        val origin = ocsToWcs(0.0, 0.0, 0.0, normalX, normalY, normalZ)
        val definitionLines = ArrayList<HatchPatternLine>()
        val definitionCountIndex = fields.indexOfFirst { it.first == 78 }
        if (definitionCountIndex >= 0) {
            val definitionCount = (fields[definitionCountIndex].second.toIntOrNull() ?: 0).coerceIn(0, 256)
            var cursor = definitionCountIndex + 1
            repeat(definitionCount) {
                while (cursor < fields.size && fields[cursor].first != 53 && fields[cursor].first != 98) cursor++
                if (cursor >= fields.size || fields[cursor].first != 53) return@repeat
                val lineAngle = fields[cursor++].second.toDoubleOrNull() ?: return@repeat
                fun take(code: Int, fallback: Double = 0.0): Double {
                    while (cursor < fields.size && fields[cursor].first != code &&
                        fields[cursor].first != 53 && fields[cursor].first != 98) cursor++
                    if (cursor >= fields.size || fields[cursor].first != code) return fallback
                    return fields[cursor++].second.toDoubleOrNull()?.takeIf { it.isFinite() } ?: fallback
                }
                val baseX = take(43) * patternScale
                val baseY = take(44) * patternScale
                val offsetX = take(45) * patternScale
                val offsetY = take(46) * patternScale
                val dashCount = take(79).toInt().coerceIn(0, 64)
                val dashes = ArrayList<Double>(dashCount)
                repeat(dashCount) { dashes.add(take(49) * patternScale) }

                val angleRad = Math.toRadians(lineAngle + overallAngle)
                val rawDirectionX = cos(angleRad)
                val rawDirectionY = sin(angleRad)
                val direction = ocsToWcs(rawDirectionX, rawDirectionY, 0.0, normalX, normalY, normalZ)
                val base = ocsToWcs(baseX, baseY, elevation, normalX, normalY, normalZ)
                val offset = ocsToWcs(offsetX, offsetY, 0.0, normalX, normalY, normalZ)
                val worldAngle = kotlin.math.atan2(direction.second - origin.second, direction.first - origin.first)
                definitionLines.add(HatchPatternLine(
                    worldAngle,
                    base.first,
                    base.second,
                    offset.first - origin.first,
                    offset.second - origin.second,
                    dashes
                ))
            }
        }
        val angle = (definitionLines.firstOrNull()?.angleRadians?.let { Math.toDegrees(it) })
            ?: ((fields.firstOrNull { it.first == 53 }?.second?.toDoubleOrNull() ?: 45.0) + overallAngle)
        val firstDefinition = definitionLines.firstOrNull()
        val offsetX = firstDefinition?.offsetX ?: 0.0
        val offsetY = firstDefinition?.offsetY ?: 0.0
        val declaredSpacing = hypot(offsetX, offsetY)
        var minX = Double.POSITIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        var maxY = Double.NEGATIVE_INFINITY
        var i = 0
        while (i + 1 < outer.size) {
            minX = minOf(minX, outer[i]); maxX = maxOf(maxX, outer[i])
            minY = minOf(minY, outer[i + 1]); maxY = maxOf(maxY, outer[i + 1])
            i += 2
        }
        val fallbackSpacing = (hypot(maxX - minX, maxY - minY) / 30.0).coerceAtLeast(1.0)
        val spacing = if (declaredSpacing > 1e-9) declaredSpacing else fallbackSpacing
        return CadEntity(
            xy = outer,
            closed = true,
            layer = layer,
            colorArgb = color,
            hatchLoops = loops,
            hatchSolid = solid,
            hatchAngleDegrees = angle,
            hatchSpacing = spacing,
            hatchPatternLines = definitionLines,
            hatchPatternName = patternName,
            hatchPatternScale = patternScale
        )
    }

    /**
     * Convert an entity point from its Object Coordinate System (OCS) into
     * World Coordinate System (WCS), following the DXF arbitrary-axis rule.
     * LINE and ordinary model-space coordinates are already WCS and must not
     * be passed through this function.
     */
    private fun ocsToWcs(
        x: Double, y: Double, elevation: Double,
        rawNx: Double, rawNy: Double, rawNz: Double
    ): Pair<Double, Double> {
        var nx = rawNx
        var ny = rawNy
        var nz = rawNz
        var normalLength = kotlin.math.sqrt(nx * nx + ny * ny + nz * nz)
        if (!normalLength.isFinite() || normalLength < 1e-12) {
            nx = 0.0; ny = 0.0; nz = 1.0
            normalLength = 1.0
        }
        nx /= normalLength; ny /= normalLength; nz /= normalLength

        // OCS X axis = world Y x normal for near-vertical normals,
        // otherwise world Z x normal. OCS Y axis = normal x OCS X.
        var ax: Double
        var ay: Double
        var az: Double
        if (kotlin.math.abs(nx) < 1.0 / 64.0 && kotlin.math.abs(ny) < 1.0 / 64.0) {
            ax = nz; ay = 0.0; az = -nx
        } else {
            ax = -ny; ay = nx; az = 0.0
        }
        val axisLength = kotlin.math.sqrt(ax * ax + ay * ay + az * az).coerceAtLeast(1e-12)
        ax /= axisLength; ay /= axisLength; az /= axisLength
        val bx = ny * az - nz * ay
        val by = nz * ax - nx * az
        val xWcs = x * ax + y * bx + elevation * nx
        val yWcs = x * ay + y * by + elevation * ny
        return xWcs to yWcs
    }

    private fun pointsToArray(points: List<Pair<Double, Double>>): DoubleArray {
        val coords = DoubleArray(points.size * 2)
        points.forEachIndexed { index, p ->
            coords[index * 2] = p.first
            coords[index * 2 + 1] = p.second
        }
        return coords
    }

    private fun entityColor(firstFields: Map<Int, String>, layerColors: Map<String, Int>, layer: String): Int? {
        val trueColor = firstFields[420]?.toLongOrNull()?.toInt()
        if (trueColor != null) return 0xFF000000.toInt() or (trueColor and 0x00FFFFFF)
        val indexed = firstFields[62]?.toIntOrNull()
        if (indexed != null && indexed != 0) return aciColor(abs(indexed))
        return layerColors[layer.lowercase()] ?: DEFAULT_COLOR
    }

    /** Common AutoCAD ACI colors are exact; remaining hue bands are approximated. */
    private fun aciColor(index: Int): Int {
        val exact = when (index) {
            1 -> 0xFFFF0000.toInt()
            2 -> 0xFFFFFF00.toInt()
            3 -> 0xFF00FF00.toInt()
            4 -> 0xFF00FFFF.toInt()
            5 -> 0xFF0000FF.toInt()
            6 -> 0xFFFF00FF.toInt()
            7 -> 0xFFFFFFFF.toInt()
            8 -> 0xFF808080.toInt()
            9 -> 0xFFC0C0C0.toInt()
            250 -> 0xFF333333.toInt()
            251 -> 0xFF505050.toInt()
            252 -> 0xFF696969.toInt()
            253 -> 0xFF828282.toInt()
            254 -> 0xFFBEBEBE.toInt()
            255 -> 0xFFFFFFFF.toInt()
            else -> null
        }
        if (exact != null) return exact
        if (index !in 10..249) return DEFAULT_COLOR
        val hueBand = (index - 10) / 10
        val shade = (index - 10) % 10
        val hue = hueBand * 15.0
        val saturation = when (shade % 5) { 0 -> 1.0; 1 -> 0.8; 2 -> 0.6; 3 -> 0.4; else -> 0.2 }
        val value = if (shade < 5) 1.0 else 0.65
        return hsvToArgb(hue, saturation, value)
    }

    private fun hsvToArgb(hue: Double, saturation: Double, value: Double): Int {
        val h = (hue % 360.0) / 60.0
        val c = value * saturation
        val x = c * (1.0 - abs(h % 2.0 - 1.0))
        val (r, g, b) = when (h.toInt()) {
            0 -> Triple(c, x, 0.0)
            1 -> Triple(x, c, 0.0)
            2 -> Triple(0.0, c, x)
            3 -> Triple(0.0, x, c)
            4 -> Triple(x, 0.0, c)
            else -> Triple(c, 0.0, x)
        }
        val m = value - c
        return (0xFF shl 24) or
            (((r + m) * 255.0).toInt().coerceIn(0, 255) shl 16) or
            (((g + m) * 255.0).toInt().coerceIn(0, 255) shl 8) or
            ((b + m) * 255.0).toInt().coerceIn(0, 255)
    }

    private fun sampledCurve(
        cx: Double, cy: Double, radius: Double,
        startDegrees: Double, endDegrees: Double, segments: Int, closed: Boolean,
        layer: String, color: Int
    ): CadEntity {
        val xy = DoubleArray((segments + 1) * 2)
        for (i in 0..segments) {
            val angle = (startDegrees + (endDegrees - startDegrees) * i / segments) * PI / 180.0
            xy[i * 2] = cx + radius * cos(angle)
            xy[i * 2 + 1] = cy + radius * sin(angle)
        }
        return CadEntity(xy, closed, layer, color)
    }

    private const val DEFAULT_COLOR = 0xFFE0E5EA.toInt()
}
}DWGCODEPAGE\\s*\\r?\\n\\s*3\\s*\\r?\\n\\s*([A-Z0-9_-]+)""", RegexOption.IGNORE_CASE)
            .find(headerText)?.groupValues?.getOrNull(1)?.uppercase().orEmpty()
        val dxfCharset = when (declaredCodePage) {
            "ANSI_1256" -> Charset.forName("windows-1256")
            "ANSI_1252" -> Charset.forName("windows-1252")
            "ANSI_1251" -> Charset.forName("windows-1251")
            "ANSI_1254" -> Charset.forName("windows-1254")
            "ANSI_932" -> Charset.forName("windows-932")
            "UTF-8" -> Charsets.UTF_8
            else -> Charsets.UTF_8
        }
        val reader = BufferedReader(InputStreamReader(source, dxfCharset), 64 * 1024)
        var entityType = ""
        val fields = ArrayList<Pair<Int, String>>(32)
        // O(1) access to the first occurrence of common DXF group codes.
        // Keep the ordered field list as well: repeated codes are meaningful for polylines/HATCH.
        val firstFields = HashMap<Int, String>(32)
        val layerColors = HashMap<String, Int>()
        val textStyles = HashMap<String, DxfTextStyle>()
        var linePairs = 0L
        var bytesRead = 0L
        var importedCount = 0
        var unsupportedCount = 0
        val unsupportedTypes = linkedSetOf<String>()
        var inEntities = false
        var inTables = false
        var pendingPolyline: LegacyPolyline? = null

        fun field(code: Int): String? = firstFields[code]
        fun number(code: Int): Double? = field(code)?.toDoubleOrNull()?.takeIf { it.isFinite() }
        fun layerName(): String = field(8)?.ifBlank { "0" } ?: "0"

        fun emitLegacyPolyline() {
            val poly = pendingPolyline ?: return
            if (poly.points.size >= 2) {
                val coords = DoubleArray(poly.points.size * 2)
                poly.points.forEachIndexed { index, point ->
                    coords[index * 2] = point.first
                    coords[index * 2 + 1] = point.second
                }
                val resolved = poly.color ?: layerColors[poly.layer.lowercase()] ?: DEFAULT_COLOR
                onEntity(CadEntity(coords, poly.closed, poly.layer, resolved))
                importedCount++
            }
            pendingPolyline = null
        }

        fun flush() {
            when (entityType) {
                "SECTION" -> {
                    val section = field(2)
                    inEntities = section?.equals("ENTITIES", ignoreCase = true) == true
                    inTables = section?.equals("TABLES", ignoreCase = true) == true
                }
                "ENDSEC" -> {
                    emitLegacyPolyline()
                    inEntities = false
                    inTables = false
                }
                "LAYER" -> if (inTables) {
                    val name = field(2)?.ifBlank { "0" } ?: "0"
                    val index = field(62)?.toIntOrNull()
                    val trueColor = field(420)?.toLongOrNull()?.toInt()
                    val color = trueColor?.let { 0xFF000000.toInt() or (it and 0x00FFFFFF) }
                        ?: index?.let { aciColor(abs(it)) }
                    if (color != null) layerColors[name.lowercase()] = color
                }
                "STYLE" -> if (inTables) {
                    val name = field(2)?.ifBlank { "Standard" } ?: "Standard"
                    val width = field(41)?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: 1.0
                    val oblique = field(50)?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0
                    val fixedHeight = field(40)?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
                    textStyles[name.lowercase()] = DxfTextStyle(
                        font = field(3).orEmpty(),
                        bigFont = field(4).orEmpty(),
                        widthFactor = width,
                        obliqueDegrees = oblique,
                        fixedHeight = fixedHeight
                    )
                }
                "POLYLINE" -> if (inEntities) {
                    emitLegacyPolyline()
                    val flags = field(70)?.toIntOrNull() ?: 0
                    val layer = layerName()
                    val color = entityColor(firstFields, layerColors, layer)
                    pendingPolyline = LegacyPolyline(ArrayList(), (flags and 1) != 0, layer, color)
                }
                "VERTEX" -> if (inEntities && pendingPolyline != null) {
                    val x = number(10)
                    val y = number(20)
                    if (x != null && y != null) pendingPolyline?.points?.add(x to y)
                }
                "SEQEND" -> if (inEntities) emitLegacyPolyline()
                else -> if (inEntities) {
                    val decoded = decode(entityType, fields, firstFields, layerColors, textStyles)
                    if (decoded != null) { onEntity(decoded); importedCount++ }
                    else { unsupportedCount++; unsupportedTypes.add(entityType) }
                }
            }
            fields.clear()
            firstFields.clear()
        }

        while (true) {
            val codeLine = reader.readLine() ?: break
            val value = reader.readLine() ?: break
            linePairs++
            bytesRead += codeLine.length.toLong() + value.length.toLong() + 2L
            val code = codeLine.trim().toIntOrNull() ?: continue
            if (code == 0) {
                flush()
                entityType = value.trim().uppercase()
            } else if (entityType.isNotEmpty()) {
                val trimmedValue = value.trim()
                fields.add(code to trimmedValue)
                if (!firstFields.containsKey(code)) firstFields[code] = trimmedValue
            }
            if (linePairs % 20_000L == 0L) onProgress(bytesRead)
        }
        flush()
        emitLegacyPolyline()
        return DxfReadSummary(importedCount, unsupportedCount, unsupportedTypes)
    }

    private fun decode(
        type: String,
        fields: List<Pair<Int, String>>,
        firstFields: Map<Int, String>,
        layerColors: Map<String, Int>,
        textStyles: Map<String, DxfTextStyle>
    ): CadEntity? {
        fun first(code: Int): String? = firstFields[code]
        fun number(code: Int): Double? = first(code)?.toDoubleOrNull()?.takeIf { it.isFinite() }
        val layer = first(8)?.ifBlank { "0" } ?: "0"
        val color = entityColor(firstFields, layerColors, layer) ?: DEFAULT_COLOR

        when (type) {
            "LINE" -> {
                val x1 = number(10) ?: return null
                val y1 = number(20) ?: return null
                val x2 = number(11) ?: return null
                val y2 = number(21) ?: return null
                return CadEntity(doubleArrayOf(x1, y1, x2, y2), false, layer, color)
            }
            "POINT" -> {
                val x = number(10) ?: return null
                val y = number(20) ?: return null
                return CadEntity(doubleArrayOf(x, y), false, layer, color)
            }
            "LWPOLYLINE" -> {
                val points = ArrayList<Pair<Double, Double>>()
                var pendingX: Double? = null
                for ((code, value) in fields) {
                    if (code == 10) pendingX = value.toDoubleOrNull()?.takeIf { it.isFinite() }
                    if (code == 20 && pendingX != null) {
                        val y = value.toDoubleOrNull()?.takeIf { it.isFinite() }
                        if (y != null) points.add(pendingX!! to y)
                        pendingX = null
                    }
                }
                if (points.size < 2) return null
                val elevation = number(38) ?: 0.0
                val normalX = number(210) ?: 0.0
                val normalY = number(220) ?: 0.0
                val normalZ = number(230) ?: 1.0
                val xy = DoubleArray(points.size * 2)
                points.forEachIndexed { index, p ->
                    val wcs = ocsToWcs(p.first, p.second, elevation, normalX, normalY, normalZ)
                    xy[index * 2] = wcs.first
                    xy[index * 2 + 1] = wcs.second
                }
                val closed = ((number(70)?.toInt() ?: 0) and 1) != 0
                return CadEntity(xy, closed, layer, color)
            }
            "CIRCLE" -> {
                val cx = number(10) ?: return null
                val cy = number(20) ?: return null
                val radius = number(40)?.takeIf { it > 0.0 } ?: return null
                return sampledCurve(cx, cy, radius, 0.0, 360.0, 64, true, layer, color)
            }
            "ARC" -> {
                val cx = number(10) ?: return null
                val cy = number(20) ?: return null
                val radius = number(40)?.takeIf { it > 0.0 } ?: return null
                val start = number(50) ?: return null
                var end = number(51) ?: return null
                while (end <= start) end += 360.0
                val segments = ((end - start) / 5.0).toInt().coerceIn(8, 144)
                return sampledCurve(cx, cy, radius, start, end, segments, false, layer, color)
            }
            "HATCH" -> return decodeHatch(fields, layer, color)
            "TEXT", "MTEXT" -> {
                val x = number(10) ?: return null
                val y = number(20) ?: return null
                val textValue = if (type == "MTEXT") {
                    fields.filter { it.first == 3 || it.first == 1 }.joinToString("") { it.second }
                } else first(1).orEmpty()
                if (textValue.isBlank()) return null
                val styleName = first(7)?.ifBlank { "Standard" } ?: "Standard"
                val style = textStyles[styleName.lowercase()] ?: DxfTextStyle()
                val rawHeight = number(40) ?: 0.0
                val effectiveHeight = if (rawHeight > 0.0) rawHeight else style.fixedHeight.takeIf { it > 0.0 } ?: 1.0
                val entityWidthFactor = if (type == "MTEXT") style.widthFactor else
                    (number(41) ?: 1.0).coerceAtLeast(0.01) * style.widthFactor
                val mtextAttachment = number(71)?.toInt() ?: 1
                val horizontal = if (type == "MTEXT") ((mtextAttachment - 1).coerceIn(0, 8) % 3) else number(72)?.toInt() ?: 0
                val vertical = if (type == "MTEXT") {
                    when ((mtextAttachment - 1).coerceIn(0, 8) / 3) { 0 -> 3; 1 -> 2; else -> 1 }
                } else number(73)?.toInt() ?: 0
                val alignX = if (type == "TEXT" && (horizontal != 0 || vertical != 0)) number(11) else null
                val alignY = if (alignX != null) number(21) else null
                return CadEntity(
                    xy = doubleArrayOf(x, y),
                    layer = layer,
                    colorArgb = color,
                    textContent = textValue,
                    textHeight = effectiveHeight.coerceAtLeast(0.001),
                    textRotationDegrees = number(50) ?: 0.0,
                    textWidthFactor = entityWidthFactor.coerceIn(0.05, 20.0),
                    textStyleName = styleName,
                    textObliqueDegrees = number(51) ?: style.obliqueDegrees,
                    textHorizontalAlignment = horizontal,
                    textVerticalAlignment = vertical,
                    textBoxWidth = if (type == "MTEXT") (number(41) ?: 0.0).coerceAtLeast(0.0) else 0.0,
                    textLineSpacingFactor = (number(44) ?: 1.0).coerceIn(0.5, 4.0),
                    textAlignmentX = alignX,
                    textAlignmentY = alignY,
                    textFontName = style.font
                )
            }
        }
        return null
    }

    /**
     * Decode HATCH boundary paths without treating arc centres or pattern
     * definition coordinates as vertices. Supports polyline paths (including
     * bulge arcs), line edges and circular-arc edges. All loops are retained so
     * EVEN_ODD fill correctly preserves islands/holes.
     */
    private fun decodeHatch(fields: List<Pair<Int, String>>, layer: String, color: Int): CadEntity? {
        val loops = ArrayList<DoubleArray>()
        val elevation = fields.firstOrNull { it.first == 30 }?.second?.toDoubleOrNull()
            ?.takeIf { it.isFinite() } ?: 0.0
        val normalX = fields.firstOrNull { it.first == 210 }?.second?.toDoubleOrNull()
            ?.takeIf { it.isFinite() } ?: 0.0
        val normalY = fields.firstOrNull { it.first == 220 }?.second?.toDoubleOrNull()
            ?.takeIf { it.isFinite() } ?: 0.0
        val normalZ = fields.firstOrNull { it.first == 230 }?.second?.toDoubleOrNull()
            ?.takeIf { it.isFinite() } ?: 1.0

        fun closeEnough(a: Pair<Double, Double>, b: Pair<Double, Double>): Boolean =
            hypot(a.first - b.first, a.second - b.second) <= 1e-8

        fun appendArc(
            out: ArrayList<Pair<Double, Double>>,
            cx: Double, cy: Double, radius: Double,
            startDegrees: Double, sweepDegrees: Double
        ) {
            if (!cx.isFinite() || !cy.isFinite() || !radius.isFinite() || radius <= 0.0) return
            val steps = ceil(abs(sweepDegrees) / 5.0).toInt().coerceIn(2, 720)
            val firstAngle = Math.toRadians(startDegrees)
            val start = (cx + radius * cos(firstAngle)) to (cy + radius * sin(firstAngle))
            if (out.isEmpty()) out.add(start)
            else if (!closeEnough(out.last(), start)) out.add(start)
            for (step in 1..steps) {
                val angle = Math.toRadians(startDegrees + sweepDegrees * step / steps)
                out.add((cx + radius * cos(angle)) to (cy + radius * sin(angle)))
            }
        }

        var index = 0
        while (index < fields.size) {
            if (fields[index].first != 92) { index++; continue }
            val pathFlags = fields[index].second.toIntOrNull() ?: 0
            index++
            while (index < fields.size && fields[index].first != 93 &&
                fields[index].first != 92 && fields[index].first != 78) index++
            if (index >= fields.size || fields[index].first != 93) continue
            val itemCount = (fields[index].second.toIntOrNull() ?: 0).coerceIn(0, 100000)
            index++
            val loop = ArrayList<Pair<Double, Double>>()

            if ((pathFlags and 2) != 0) {
                var closed = false
                var hasBulge = false
                while (index < fields.size && fields[index].first != 10 &&
                    fields[index].first != 92 && fields[index].first != 93 && fields[index].first != 78) {
                    when (fields[index].first) {
                        72 -> hasBulge = fields[index].second.toIntOrNull() == 1
                        73 -> closed = fields[index].second.toIntOrNull() == 1
                    }
                    index++
                }
                val vertices = ArrayList<Triple<Double, Double, Double>>(itemCount.coerceAtMost(10000))
                var readCount = 0
                while (index < fields.size && readCount < itemCount &&
                    fields[index].first != 92 && fields[index].first != 93 && fields[index].first != 78) {
                    if (fields[index].first != 10) { index++; continue }
                    val x = fields[index].second.toDoubleOrNull()
                    index++
                    var y: Double? = null
                    var bulge = 0.0
                    while (index < fields.size && fields[index].first != 10 &&
                        fields[index].first != 92 && fields[index].first != 93 && fields[index].first != 78) {
                        when (fields[index].first) {
                            20 -> y = fields[index].second.toDoubleOrNull()
                            42 -> bulge = fields[index].second.toDoubleOrNull() ?: 0.0
                        }
                        index++
                    }
                    if (x != null && y != null && x.isFinite() && y.isFinite()) {
                        vertices.add(Triple(x, y, if (hasBulge) bulge else 0.0))
                    }
                    readCount++
                }
                if (vertices.size >= 2) {
                    val segmentCount = if (closed) vertices.size else vertices.size - 1
                    for (segment in 0 until segmentCount) {
                        val a = vertices[segment]
                        val b = vertices[(segment + 1) % vertices.size]
                        val startPoint = a.first to a.second
                        if (loop.isEmpty()) loop.add(startPoint)
                        else if (!closeEnough(loop.last(), startPoint)) loop.add(startPoint)
                        val dx = b.first - a.first
                        val dy = b.second - a.second
                        val chord = hypot(dx, dy)
                        val bulge = a.third
                        if (abs(bulge) > 1e-10 && chord > 1e-10) {
                            val sweep = Math.toDegrees(4.0 * kotlin.math.atan(bulge))
                            val offset = chord * (1.0 - bulge * bulge) / (4.0 * bulge)
                            val cx = (a.first + b.first) / 2.0 - (dy / chord) * offset
                            val cy = (a.second + b.second) / 2.0 + (dx / chord) * offset
                            val radius = hypot(a.first - cx, a.second - cy)
                            val startAngle = Math.toDegrees(kotlin.math.atan2(a.second - cy, a.first - cx))
                            val steps = ceil(abs(sweep) / 5.0).toInt().coerceIn(2, 720)
                            for (step in 1 until steps) {
                                val angle = Math.toRadians(startAngle + sweep * step / steps)
                                loop.add((cx + radius * cos(angle)) to (cy + radius * sin(angle)))
                            }
                        }
                        loop.add(b.first to b.second)
                    }
                }
            } else {
                var edgesRead = 0
                while (index < fields.size && edgesRead < itemCount &&
                    fields[index].first != 92 && fields[index].first != 93 && fields[index].first != 78) {
                    if (fields[index].first != 72) { index++; continue }
                    val edgeType = fields[index].second.toIntOrNull() ?: 0
                    index++
                    val edgeData = ArrayList<Pair<Int, String>>()
                    while (index < fields.size && fields[index].first != 72 &&
                        fields[index].first != 92 && fields[index].first != 93 && fields[index].first != 78) {
                        edgeData.add(fields[index])
                        index++
                    }
                    edgesRead++
                    fun edgeValue(code: Int): Double? = edgeData.firstOrNull { it.first == code }
                        ?.second?.toDoubleOrNull()?.takeIf { it.isFinite() }
                    when (edgeType) {
                        1 -> {
                            val x1 = edgeValue(10); val y1 = edgeValue(20)
                            val x2 = edgeValue(11); val y2 = edgeValue(21)
                            if (x1 != null && y1 != null && x2 != null && y2 != null) {
                                val a = x1 to y1
                                if (loop.isEmpty()) loop.add(a)
                                else if (!closeEnough(loop.last(), a)) loop.add(a)
                                loop.add(x2 to y2)
                            }
                        }
                        2 -> {
                            val cx = edgeValue(10); val cy = edgeValue(20)
                            val radius = edgeValue(40); val start = edgeValue(50); val end = edgeValue(51)
                            if (cx != null && cy != null && radius != null && start != null && end != null) {
                                val ccw = edgeValue(73)?.toInt() == 1
                                var sweep = if (ccw) end - start else start - end
                                while (sweep < 0.0) sweep += 360.0
                                while (sweep >= 360.0) sweep -= 360.0
                                if (!ccw) sweep = -sweep
                                appendArc(loop, cx, cy, radius, start, sweep)
                            }
                        }
                        3 -> {
                            // DXF elliptical edge: major-axis vector (11/21), ratio (40),
                            // parameter angles (50/51, radians) and orientation (73).
                            val cx = edgeValue(10); val cy = edgeValue(20)
                            val mx = edgeValue(11); val my = edgeValue(21)
                            val ratio = edgeValue(40); val start = edgeValue(50); val end = edgeValue(51)
                            if (cx != null && cy != null && mx != null && my != null &&
                                ratio != null && ratio > 0.0 && start != null && end != null) {
                                val ccw = edgeValue(73)?.toInt() == 1
                                var sweep = if (ccw) end - start else start - end
                                while (sweep < 0.0) sweep += 2.0 * Math.PI
                                while (sweep >= 2.0 * Math.PI) sweep -= 2.0 * Math.PI
                                if (!ccw) sweep = -sweep
                                val steps = ceil(abs(sweep) / (Math.PI / 90.0)).toInt().coerceIn(4, 720)
                                for (step in 0..steps) {
                                    val t = start + sweep * step / steps
                                    val point = (cx + mx * cos(t) - my * ratio * sin(t)) to
                                        (cy + my * cos(t) + mx * ratio * sin(t))
                                    if (loop.isEmpty() || !closeEnough(loop.last(), point)) loop.add(point)
                                }
                            }
                        }
                        4 -> {
                            // Spline edge: prefer fit points, then control points. Sample a
                            // Catmull-Rom chain so curved boundaries remain curved in the fill.
                            fun pairs(xCode: Int, yCode: Int): List<Pair<Double, Double>> {
                                val xs = edgeData.filter { it.first == xCode }.mapNotNull { it.second.toDoubleOrNull() }
                                val ys = edgeData.filter { it.first == yCode }.mapNotNull { it.second.toDoubleOrNull() }
                                return xs.zip(ys).filter { it.first.isFinite() && it.second.isFinite() }
                            }
                            val fit = pairs(11, 21)
                            val control = pairs(10, 20)
                            val source = if (fit.size >= 2) fit else control
                            if (source.size >= 2) {
                                fun catmull(a: Double, b: Double, c: Double, d: Double, t: Double): Double {
                                    val t2 = t * t
                                    val t3 = t2 * t
                                    return 0.5 * (2.0 * b + (-a + c) * t +
                                        (2.0 * a - 5.0 * b + 4.0 * c - d) * t2 +
                                        (-a + 3.0 * b - 3.0 * c + d) * t3)
                                }
                                if (loop.isEmpty()) loop.add(source.first())
                                for (segment in 0 until source.lastIndex) {
                                    val p0 = source[(segment - 1).coerceAtLeast(0)]
                                    val p1 = source[segment]
                                    val p2 = source[segment + 1]
                                    val p3 = source[(segment + 2).coerceAtMost(source.lastIndex)]
                                    for (step in 1..12) {
                                        val t = step / 12.0
                                        val point = catmull(p0.first, p1.first, p2.first, p3.first, t) to
                                            catmull(p0.second, p1.second, p2.second, p3.second, t)
                                        if (loop.isEmpty() || !closeEnough(loop.last(), point)) loop.add(point)
                                    }
                                }
                            }
                        }
                        else -> Unit
                    }
                }
            }

            if (loop.size >= 3) {
                val cleaned = ArrayList<Pair<Double, Double>>(loop.size)
                for (point in loop) {
                    if (cleaned.isEmpty() || !closeEnough(cleaned.last(), point)) cleaned.add(point)
                }
                if (cleaned.size >= 3) {
                    if (!closeEnough(cleaned.first(), cleaned.last())) cleaned.add(cleaned.first())
                    val wcs = DoubleArray(cleaned.size * 2)
                    cleaned.forEachIndexed { i, point ->
                        val transformed = ocsToWcs(point.first, point.second, elevation, normalX, normalY, normalZ)
                        wcs[i * 2] = transformed.first
                        wcs[i * 2 + 1] = transformed.second
                    }
                    loops.add(wcs)
                }
            }
        }

        if (loops.isEmpty()) return null
        val outer = loops.first()
        val solid = fields.firstOrNull { it.first == 70 }?.second?.toIntOrNull() == 1
        val overallAngle = fields.firstOrNull { it.first == 52 }?.second?.toDoubleOrNull()
            ?.takeIf { it.isFinite() } ?: 0.0
        val patternScale = (fields.firstOrNull { it.first == 41 }?.second?.toDoubleOrNull()
            ?.takeIf { it.isFinite() && abs(it) > 1e-12 } ?: 1.0).let { abs(it) }
        val patternName = fields.firstOrNull { it.first == 2 }?.second.orEmpty()
        val origin = ocsToWcs(0.0, 0.0, 0.0, normalX, normalY, normalZ)
        val definitionLines = ArrayList<HatchPatternLine>()
        val definitionCountIndex = fields.indexOfFirst { it.first == 78 }
        if (definitionCountIndex >= 0) {
            val definitionCount = (fields[definitionCountIndex].second.toIntOrNull() ?: 0).coerceIn(0, 256)
            var cursor = definitionCountIndex + 1
            repeat(definitionCount) {
                while (cursor < fields.size && fields[cursor].first != 53 && fields[cursor].first != 98) cursor++
                if (cursor >= fields.size || fields[cursor].first != 53) return@repeat
                val lineAngle = fields[cursor++].second.toDoubleOrNull() ?: return@repeat
                fun take(code: Int, fallback: Double = 0.0): Double {
                    while (cursor < fields.size && fields[cursor].first != code &&
                        fields[cursor].first != 53 && fields[cursor].first != 98) cursor++
                    if (cursor >= fields.size || fields[cursor].first != code) return fallback
                    return fields[cursor++].second.toDoubleOrNull()?.takeIf { it.isFinite() } ?: fallback
                }
                val baseX = take(43) * patternScale
                val baseY = take(44) * patternScale
                val offsetX = take(45) * patternScale
                val offsetY = take(46) * patternScale
                val dashCount = take(79).toInt().coerceIn(0, 64)
                val dashes = ArrayList<Double>(dashCount)
                repeat(dashCount) { dashes.add(take(49) * patternScale) }

                val angleRad = Math.toRadians(lineAngle + overallAngle)
                val rawDirectionX = cos(angleRad)
                val rawDirectionY = sin(angleRad)
                val direction = ocsToWcs(rawDirectionX, rawDirectionY, 0.0, normalX, normalY, normalZ)
                val base = ocsToWcs(baseX, baseY, elevation, normalX, normalY, normalZ)
                val offset = ocsToWcs(offsetX, offsetY, 0.0, normalX, normalY, normalZ)
                val worldAngle = kotlin.math.atan2(direction.second - origin.second, direction.first - origin.first)
                definitionLines.add(HatchPatternLine(
                    worldAngle,
                    base.first,
                    base.second,
                    offset.first - origin.first,
                    offset.second - origin.second,
                    dashes
                ))
            }
        }
        val angle = (definitionLines.firstOrNull()?.angleRadians?.let { Math.toDegrees(it) })
            ?: ((fields.firstOrNull { it.first == 53 }?.second?.toDoubleOrNull() ?: 45.0) + overallAngle)
        val firstDefinition = definitionLines.firstOrNull()
        val offsetX = firstDefinition?.offsetX ?: 0.0
        val offsetY = firstDefinition?.offsetY ?: 0.0
        val declaredSpacing = hypot(offsetX, offsetY)
        var minX = Double.POSITIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        var maxY = Double.NEGATIVE_INFINITY
        var i = 0
        while (i + 1 < outer.size) {
            minX = minOf(minX, outer[i]); maxX = maxOf(maxX, outer[i])
            minY = minOf(minY, outer[i + 1]); maxY = maxOf(maxY, outer[i + 1])
            i += 2
        }
        val fallbackSpacing = (hypot(maxX - minX, maxY - minY) / 30.0).coerceAtLeast(1.0)
        val spacing = if (declaredSpacing > 1e-9) declaredSpacing else fallbackSpacing
        return CadEntity(
            xy = outer,
            closed = true,
            layer = layer,
            colorArgb = color,
            hatchLoops = loops,
            hatchSolid = solid,
            hatchAngleDegrees = angle,
            hatchSpacing = spacing,
            hatchPatternLines = definitionLines,
            hatchPatternName = patternName,
            hatchPatternScale = patternScale
        )
    }

    /**
     * Convert an entity point from its Object Coordinate System (OCS) into
     * World Coordinate System (WCS), following the DXF arbitrary-axis rule.
     * LINE and ordinary model-space coordinates are already WCS and must not
     * be passed through this function.
     */
    private fun ocsToWcs(
        x: Double, y: Double, elevation: Double,
        rawNx: Double, rawNy: Double, rawNz: Double
    ): Pair<Double, Double> {
        var nx = rawNx
        var ny = rawNy
        var nz = rawNz
        var normalLength = kotlin.math.sqrt(nx * nx + ny * ny + nz * nz)
        if (!normalLength.isFinite() || normalLength < 1e-12) {
            nx = 0.0; ny = 0.0; nz = 1.0
            normalLength = 1.0
        }
        nx /= normalLength; ny /= normalLength; nz /= normalLength

        // OCS X axis = world Y x normal for near-vertical normals,
        // otherwise world Z x normal. OCS Y axis = normal x OCS X.
        var ax: Double
        var ay: Double
        var az: Double
        if (kotlin.math.abs(nx) < 1.0 / 64.0 && kotlin.math.abs(ny) < 1.0 / 64.0) {
            ax = nz; ay = 0.0; az = -nx
        } else {
            ax = -ny; ay = nx; az = 0.0
        }
        val axisLength = kotlin.math.sqrt(ax * ax + ay * ay + az * az).coerceAtLeast(1e-12)
        ax /= axisLength; ay /= axisLength; az /= axisLength
        val bx = ny * az - nz * ay
        val by = nz * ax - nx * az
        val xWcs = x * ax + y * bx + elevation * nx
        val yWcs = x * ay + y * by + elevation * ny
        return xWcs to yWcs
    }

    private fun pointsToArray(points: List<Pair<Double, Double>>): DoubleArray {
        val coords = DoubleArray(points.size * 2)
        points.forEachIndexed { index, p ->
            coords[index * 2] = p.first
            coords[index * 2 + 1] = p.second
        }
        return coords
    }

    private fun entityColor(firstFields: Map<Int, String>, layerColors: Map<String, Int>, layer: String): Int? {
        val trueColor = firstFields[420]?.toLongOrNull()?.toInt()
        if (trueColor != null) return 0xFF000000.toInt() or (trueColor and 0x00FFFFFF)
        val indexed = firstFields[62]?.toIntOrNull()
        if (indexed != null && indexed != 0) return aciColor(abs(indexed))
        return layerColors[layer.lowercase()] ?: DEFAULT_COLOR
    }

    /** Common AutoCAD ACI colors are exact; remaining hue bands are approximated. */
    private fun aciColor(index: Int): Int {
        val exact = when (index) {
            1 -> 0xFFFF0000.toInt()
            2 -> 0xFFFFFF00.toInt()
            3 -> 0xFF00FF00.toInt()
            4 -> 0xFF00FFFF.toInt()
            5 -> 0xFF0000FF.toInt()
            6 -> 0xFFFF00FF.toInt()
            7 -> 0xFFFFFFFF.toInt()
            8 -> 0xFF808080.toInt()
            9 -> 0xFFC0C0C0.toInt()
            250 -> 0xFF333333.toInt()
            251 -> 0xFF505050.toInt()
            252 -> 0xFF696969.toInt()
            253 -> 0xFF828282.toInt()
            254 -> 0xFFBEBEBE.toInt()
            255 -> 0xFFFFFFFF.toInt()
            else -> null
        }
        if (exact != null) return exact
        if (index !in 10..249) return DEFAULT_COLOR
        val hueBand = (index - 10) / 10
        val shade = (index - 10) % 10
        val hue = hueBand * 15.0
        val saturation = when (shade % 5) { 0 -> 1.0; 1 -> 0.8; 2 -> 0.6; 3 -> 0.4; else -> 0.2 }
        val value = if (shade < 5) 1.0 else 0.65
        return hsvToArgb(hue, saturation, value)
    }

    private fun hsvToArgb(hue: Double, saturation: Double, value: Double): Int {
        val h = (hue % 360.0) / 60.0
        val c = value * saturation
        val x = c * (1.0 - abs(h % 2.0 - 1.0))
        val (r, g, b) = when (h.toInt()) {
            0 -> Triple(c, x, 0.0)
            1 -> Triple(x, c, 0.0)
            2 -> Triple(0.0, c, x)
            3 -> Triple(0.0, x, c)
            4 -> Triple(x, 0.0, c)
            else -> Triple(c, 0.0, x)
        }
        val m = value - c
        return (0xFF shl 24) or
            (((r + m) * 255.0).toInt().coerceIn(0, 255) shl 16) or
            (((g + m) * 255.0).toInt().coerceIn(0, 255) shl 8) or
            ((b + m) * 255.0).toInt().coerceIn(0, 255)
    }

    private fun sampledCurve(
        cx: Double, cy: Double, radius: Double,
        startDegrees: Double, endDegrees: Double, segments: Int, closed: Boolean,
        layer: String, color: Int
    ): CadEntity {
        val xy = DoubleArray((segments + 1) * 2)
        for (i in 0..segments) {
            val angle = (startDegrees + (endDegrees - startDegrees) * i / segments) * PI / 180.0
            xy[i * 2] = cx + radius * cos(angle)
            xy[i * 2 + 1] = cy + radius * sin(angle)
        }
        return CadEntity(xy, closed, layer, color)
    }

    private const val DEFAULT_COLOR = 0xFFE0E5EA.toInt()
}
