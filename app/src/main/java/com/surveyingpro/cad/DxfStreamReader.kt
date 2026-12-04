package com.surveyingpro.cad

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import kotlin.math.PI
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
    private data class LegacyPolyline(
        val points: ArrayList<Pair<Double, Double>>,
        val closed: Boolean,
        val layer: String,
        val color: Int?
    )

    fun read(input: InputStream, onEntity: (CadEntity) -> Unit, onProgress: (Long) -> Unit = {}): DxfReadSummary {
        val reader = BufferedReader(InputStreamReader(input, Charsets.UTF_8), 64 * 1024)
        var entityType = ""
        val fields = ArrayList<Pair<Int, String>>(32)
        val layerColors = HashMap<String, Int>()
        var linePairs = 0L
        var bytesRead = 0L
        var importedCount = 0
        var unsupportedCount = 0
        val unsupportedTypes = linkedSetOf<String>()
        var inEntities = false
        var inTables = false
        var pendingPolyline: LegacyPolyline? = null

        fun field(code: Int): String? = fields.firstOrNull { it.first == code }?.second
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
                "POLYLINE" -> if (inEntities) {
                    emitLegacyPolyline()
                    val flags = field(70)?.toIntOrNull() ?: 0
                    val layer = layerName()
                    val color = entityColor(fields, layerColors, layer)
                    pendingPolyline = LegacyPolyline(ArrayList(), (flags and 1) != 0, layer, color)
                }
                "VERTEX" -> if (inEntities && pendingPolyline != null) {
                    val x = number(10)
                    val y = number(20)
                    if (x != null && y != null) pendingPolyline?.points?.add(x to y)
                }
                "SEQEND" -> if (inEntities) emitLegacyPolyline()
                else -> if (inEntities) {
                    val decoded = decode(entityType, fields, layerColors)
                    if (decoded != null) { onEntity(decoded); importedCount++ }
                    else { unsupportedCount++; unsupportedTypes.add(entityType) }
                }
            }
            fields.clear()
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
                fields.add(code to value.trim())
            }
            if (linePairs % 20_000L == 0L) onProgress(bytesRead)
        }
        flush()
        emitLegacyPolyline()
        return DxfReadSummary(importedCount, unsupportedCount, unsupportedTypes)
    }

    private fun decode(type: String, fields: List<Pair<Int, String>>, layerColors: Map<String, Int>): CadEntity? {
        fun first(code: Int): String? = fields.firstOrNull { it.first == code }?.second
        fun number(code: Int): Double? = first(code)?.toDoubleOrNull()?.takeIf { it.isFinite() }
        val layer = first(8)?.ifBlank { "0" } ?: "0"
        val color = entityColor(fields, layerColors, layer) ?: DEFAULT_COLOR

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
        }
        return null
    }

    /**
     * Supports the common DXF polyline-boundary hatch format and line-edge
     * boundaries. Patterned hatches use angle (53) and offset (45/46);
     * solid hatches use group 70 = 1. Curved edge paths are currently not expanded.
     */
    private fun decodeHatch(fields: List<Pair<Int, String>>, layer: String, color: Int): CadEntity? {
        val loops = ArrayList<DoubleArray>()
        var current = ArrayList<Pair<Double, Double>>()
        var pendingX: Double? = null
        var pendingEndX: Double? = null
        var inBoundary = false
        val elevation = fields.firstOrNull { it.first == 30 }?.second?.toDoubleOrNull()
            ?.takeIf { it.isFinite() } ?: 0.0
        val normalX = fields.firstOrNull { it.first == 210 }?.second?.toDoubleOrNull()
            ?.takeIf { it.isFinite() } ?: 0.0
        val normalY = fields.firstOrNull { it.first == 220 }?.second?.toDoubleOrNull()
            ?.takeIf { it.isFinite() } ?: 0.0
        val normalZ = fields.firstOrNull { it.first == 230 }?.second?.toDoubleOrNull()
            ?.takeIf { it.isFinite() } ?: 1.0

        fun finishLoop() {
            if (current.size >= 3) {
                val cleaned = ArrayList<Pair<Double, Double>>()
                for (p in current) {
                    if (cleaned.isEmpty() || cleaned.last() != p) cleaned.add(p)
                }
                if (cleaned.size >= 3) {
                    val wcs = DoubleArray(cleaned.size * 2)
                    cleaned.forEachIndexed { index, p ->
                        val transformed = ocsToWcs(p.first, p.second, elevation, normalX, normalY, normalZ)
                        wcs[index * 2] = transformed.first
                        wcs[index * 2 + 1] = transformed.second
                    }
                    loops.add(wcs)
                }
            }
            current = ArrayList()
            pendingX = null
            pendingEndX = null
        }

        for ((code, raw) in fields) {
            // HATCH pattern-definition coordinates follow group 78. They are not
            // boundary vertices; treating them as such can create false segments
            // from/to the drawing origin (0,0).
            if (code == 78) break
            val value = raw.toDoubleOrNull()?.takeIf { it.isFinite() }
            when (code) {
                92 -> {
                    if (inBoundary) finishLoop()
                    inBoundary = true
                }
                10 -> if (inBoundary) pendingX = value
                20 -> if (inBoundary && pendingX != null && value != null) {
                    current.add(pendingX!! to value)
                    pendingX = null
                }
                11 -> if (inBoundary) pendingEndX = value
                21 -> if (inBoundary && pendingEndX != null && value != null) {
                    current.add(pendingEndX!! to value)
                    pendingEndX = null
                }
            }
        }
        if (inBoundary) finishLoop()
        if (loops.isEmpty()) return null

        val all = loops.first()
        val solid = fields.firstOrNull { it.first == 70 }?.second?.toIntOrNull() == 1
        val angle = fields.firstOrNull { it.first == 53 }?.second?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 45.0
        val offsetX = fields.firstOrNull { it.first == 45 }?.second?.toDoubleOrNull() ?: 0.0
        val offsetY = fields.firstOrNull { it.first == 46 }?.second?.toDoubleOrNull() ?: 0.0
        val declaredSpacing = hypot(offsetX, offsetY)
        var minX = Double.POSITIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        var maxY = Double.NEGATIVE_INFINITY
        var i = 0
        while (i + 1 < all.size) {
            minX = minOf(minX, all[i]); maxX = maxOf(maxX, all[i])
            minY = minOf(minY, all[i + 1]); maxY = maxOf(maxY, all[i + 1])
            i += 2
        }
        val fallbackSpacing = hypot(maxX - minX, maxY - minY).coerceAtLeast(1.0) / 30.0
        val spacing = if (declaredSpacing > 1e-9) declaredSpacing else fallbackSpacing
        return CadEntity(
            xy = all,
            closed = true,
            layer = layer,
            colorArgb = color,
            hatchLoops = loops,
            hatchSolid = solid,
            hatchAngleDegrees = angle,
            hatchSpacing = spacing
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

    private fun entityColor(fields: List<Pair<Int, String>>, layerColors: Map<String, Int>, layer: String): Int? {
        val trueColor = fields.firstOrNull { it.first == 420 }?.second?.toLongOrNull()?.toInt()
        if (trueColor != null) return 0xFF000000.toInt() or (trueColor and 0x00FFFFFF)
        val indexed = fields.firstOrNull { it.first == 62 }?.second?.toIntOrNull()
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
