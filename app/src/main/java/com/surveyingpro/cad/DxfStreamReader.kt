package com.surveyingpro.cad

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Streaming ASCII DXF reader.
 *
 * Only records inside the ENTITIES section are imported; geometry in BLOCKS,
 * HEADER and TABLES is deliberately ignored until INSERT/block expansion exists.
 * A single entity (or legacy POLYLINE sequence) is buffered at a time.
 */
object DxfStreamReader {
    private data class LegacyPolyline(val points: ArrayList<Pair<Double, Double>>, val closed: Boolean)

    fun read(
        input: InputStream,
        onEntity: (CadEntity) -> Unit,
        onProgress: (Long) -> Unit = {}
    ) {
        val reader = BufferedReader(InputStreamReader(input, Charsets.UTF_8), 64 * 1024)
        var entityType = ""
        val fields = ArrayList<Pair<Int, String>>(32)
        var linePairs = 0L
        var inEntities = false
        var pendingPolyline: LegacyPolyline? = null

        fun emitLegacyPolyline() {
            val poly = pendingPolyline ?: return
            if (poly.points.size >= 2) {
                val coords = DoubleArray(poly.points.size * 2)
                poly.points.forEachIndexed { index, point ->
                    coords[index * 2] = point.first
                    coords[index * 2 + 1] = point.second
                }
                onEntity(CadEntity(coords, poly.closed))
            }
            pendingPolyline = null
        }

        fun field(code: Int): String? = fields.firstOrNull { it.first == code }?.second
        fun number(code: Int): Double? = field(code)?.toDoubleOrNull()?.takeIf { it.isFinite() }

        fun flush() {
            when (entityType) {
                "SECTION" -> {
                    inEntities = field(2)?.equals("ENTITIES", ignoreCase = true) == true
                }
                "ENDSEC" -> {
                    emitLegacyPolyline()
                    inEntities = false
                }
                "POLYLINE" -> if (inEntities) {
                    emitLegacyPolyline()
                    val flags = field(70)?.toIntOrNull() ?: 0
                    pendingPolyline = LegacyPolyline(ArrayList(), (flags and 1) != 0)
                }
                "VERTEX" -> if (inEntities && pendingPolyline != null) {
                    val x = number(10)
                    val y = number(20)
                    if (x != null && y != null) pendingPolyline?.points?.add(x to y)
                }
                "SEQEND" -> if (inEntities) emitLegacyPolyline()
                else -> if (inEntities) decode(entityType, fields)?.let(onEntity)
            }
            fields.clear()
        }

        while (true) {
            val codeLine = reader.readLine() ?: break
            val value = reader.readLine() ?: break
            linePairs += 1
            val code = codeLine.trim().toIntOrNull() ?: continue
            if (code == 0) {
                flush()
                entityType = value.trim().uppercase()
            } else if (entityType.isNotEmpty()) {
                fields.add(code to value.trim())
            }
            if (linePairs % 20_000L == 0L) onProgress(linePairs * 2L)
        }
        flush()
        emitLegacyPolyline()
    }

    private fun decode(type: String, fields: List<Pair<Int, String>>): CadEntity? {
        fun first(code: Int): String? = fields.firstOrNull { it.first == code }?.second
        fun number(code: Int): Double? = first(code)?.toDoubleOrNull()?.takeIf { it.isFinite() }

        when (type) {
            "LINE" -> {
                val x1 = number(10) ?: return null
                val y1 = number(20) ?: return null
                val x2 = number(11) ?: return null
                val y2 = number(21) ?: return null
                return CadEntity(doubleArrayOf(x1, y1, x2, y2))
            }
            "POINT" -> {
                val x = number(10) ?: return null
                val y = number(20) ?: return null
                return CadEntity(doubleArrayOf(x, y))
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
                val xy = DoubleArray(points.size * 2)
                points.forEachIndexed { i, p -> xy[i * 2] = p.first; xy[i * 2 + 1] = p.second }
                val closed = ((number(70)?.toInt() ?: 0) and 1) != 0
                return CadEntity(xy, closed)
            }
            "CIRCLE" -> {
                val cx = number(10) ?: return null
                val cy = number(20) ?: return null
                val radius = number(40)?.takeIf { it > 0.0 } ?: return null
                return sampledCurve(cx, cy, radius, 0.0, 360.0, 64, true)
            }
            "ARC" -> {
                val cx = number(10) ?: return null
                val cy = number(20) ?: return null
                val radius = number(40)?.takeIf { it > 0.0 } ?: return null
                val start = number(50) ?: return null
                var end = number(51) ?: return null
                while (end <= start) end += 360.0
                val segments = ((end - start) / 5.0).toInt().coerceIn(8, 144)
                return sampledCurve(cx, cy, radius, start, end, segments, false)
            }
        }
        return null
    }

    private fun sampledCurve(
        cx: Double, cy: Double, radius: Double,
        startDegrees: Double, endDegrees: Double, segments: Int, closed: Boolean
    ): CadEntity {
        val xy = DoubleArray((segments + 1) * 2)
        for (i in 0..segments) {
            val angle = (startDegrees + (endDegrees - startDegrees) * i / segments) * PI / 180.0
            xy[i * 2] = cx + radius * cos(angle)
            xy[i * 2 + 1] = cy + radius * sin(angle)
        }
        return CadEntity(xy, closed)
    }
}
