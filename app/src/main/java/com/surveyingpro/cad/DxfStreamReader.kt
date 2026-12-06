package com.surveyingpro.cad

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Sequential DXF group-code reader. It keeps only the current entity in memory
 * (plus the vertices of the current legacy POLYLINE), then emits render geometry.
 */
object DxfStreamReader {
    fun read(
        input: InputStream,
        onEntity: (CadEntity) -> Unit,
        onProgress: (Long) -> Unit = {}
    ) {
        val reader = BufferedReader(InputStreamReader(input, Charsets.US_ASCII), 64 * 1024)
        var type = ""
        var fields = ArrayList<Pair<Int, String>>(32)
        var legacyHeader: List<Pair<Int, String>>? = null
        val legacyVertices = ArrayList<Pair<Double, Double>>()
        var lineCount = 0L
        var entityCount = 0

        fun emit(entity: CadEntity?) {
            if (entity != null) {
                onEntity(entity)
                entityCount++
            }
        }
        fun vertexFrom(f: List<Pair<Int, String>>): Pair<Double, Double>? {
            val x = f.firstOrNull { it.first == 10 }?.second?.toDoubleOrNull() ?: return null
            val y = f.firstOrNull { it.first == 20 }?.second?.toDoubleOrNull() ?: return null
            return x to y
        }
        fun emitLegacyPolyline() {
            val header = legacyHeader ?: return
            if (legacyVertices.size >= 2) {
                val closed = (header.firstOrNull { it.first == 70 }?.second?.toIntOrNull() ?: 0) and 1 == 1
                val coordinates = ArrayList<Double>(legacyVertices.size * 2)
                legacyVertices.forEach { coordinates += it.first; coordinates += it.second }
                emit(CadEntity(coordinates.toDoubleArray(), closed && legacyVertices.size >= 3))
            }
            legacyHeader = null
            legacyVertices.clear()
        }

        while (true) {
            val codeLine = reader.readLine() ?: break
            val value = reader.readLine() ?: break
            lineCount += 2
            val code = codeLine.trim().toIntOrNull() ?: continue
            if (code == 0) {
                val nextType = value.trim().uppercase()
                when (type) {
                    "VERTEX" -> {
                        vertexFrom(fields)?.let { legacyVertices += it }
                        fields.clear()
                        if (nextType == "VERTEX") {
                            type = "VERTEX"
                        } else {
                            emitLegacyPolyline()
                            type = nextType
                        }
                    }
                    "POLYLINE" -> {
                        legacyHeader = fields.toList()
                        fields.clear()
                        if (nextType == "VERTEX") type = "VERTEX"
                        else {
                            emitLegacyPolyline()
                            type = nextType
                        }
                    }
                    "SEQEND" -> {
                        fields.clear()
                        type = nextType
                    }
                    else -> {
                        if (type.isNotEmpty()) emit(decode(type, fields))
                        fields.clear()
                        type = nextType
                    }
                }
            } else if (type.isNotEmpty()) {
                fields.add(code to value.trim())
            }
            if (lineCount % 20000L == 0L) onProgress(lineCount)
        }

        when (type) {
            "VERTEX" -> {
                vertexFrom(fields)?.let { legacyVertices += it }
                emitLegacyPolyline()
            }
            "POLYLINE" -> {
                legacyHeader = fields.toList()
                emitLegacyPolyline()
            }
            else -> if (type.isNotEmpty() && type != "SEQEND") emit(decode(type, fields))
        }
        onProgress(lineCount)
    }

    private fun decode(type: String, fields: List<Pair<Int, String>>): CadEntity? {
        fun first(code: Int) = fields.firstOrNull { it.first == code }?.second?.toDoubleOrNull()
        fun flag() = fields.firstOrNull { it.first == 70 }?.second?.toIntOrNull() ?: 0
        if (type == "LINE") {
            val x1 = first(10) ?: return null
            val y1 = first(20) ?: return null
            val x2 = first(11) ?: return null
            val y2 = first(21) ?: return null
            return CadEntity(doubleArrayOf(x1, y1, x2, y2))
        }
        if (type == "POINT") {
            val x = first(10) ?: return null
            val y = first(20) ?: return null
            return CadEntity(doubleArrayOf(x, y))
        }
        if (type == "LWPOLYLINE") {
            val vertices = ArrayList<Pair<Double, Double>>()
            var pendingX: Double? = null
            for ((code, value) in fields) {
                if (code == 10) pendingX = value.toDoubleOrNull()
                if (code == 20 && pendingX != null) {
                    val y = value.toDoubleOrNull()
                    if (y != null) vertices += pendingX!! to y
                    pendingX = null
                }
            }
            if (vertices.size < 2) return null
            val xy = DoubleArray(vertices.size * 2)
            vertices.forEachIndexed { i, p -> xy[i * 2] = p.first; xy[i * 2 + 1] = p.second }
            return CadEntity(xy, (flag() and 1) == 1 && vertices.size >= 3)
        }
        if (type == "CIRCLE" || type == "ARC") {
            val cx = first(10) ?: return null
            val cy = first(20) ?: return null
            val radius = first(40)?.takeIf { it > 0.0 } ?: return null
            val start = if (type == "CIRCLE") 0.0 else Math.toRadians(first(50) ?: return null)
            var end = if (type == "CIRCLE") 360.0 else first(51) ?: return null
            if (type == "CIRCLE") end = 360.0
            var sweep = Math.toRadians(end) - start
            if (type == "ARC" && sweep <= 0.0) sweep += 2.0 * PI
            val steps = ((kotlin.math.abs(sweep) * radius / 4.0).toInt()).coerceIn(16, 512)
            val xy = DoubleArray((steps + 1) * 2)
            for (i in 0..steps) {
                val a = start + sweep * i / steps
                xy[i * 2] = cx + radius * cos(a)
                xy[i * 2 + 1] = cy + radius * sin(a)
            }
            return CadEntity(xy, type == "CIRCLE")
        }
        return null
    }
}
