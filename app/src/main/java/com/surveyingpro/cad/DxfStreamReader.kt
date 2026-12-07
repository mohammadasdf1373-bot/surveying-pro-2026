package com.surveyingpro.cad

import com.surveyingpro.cad.engine.BoundaryLoop
import com.surveyingpro.cad.engine.HatchDefinition
import com.surveyingpro.cad.engine.HatchPatternLine
import com.surveyingpro.cad.engine.Vec2
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Streaming DXF reader. Entity records are decoded as they arrive. BLOCKS are
 * retained as reusable templates so INSERT references can be expanded into
 * drawing-space geometry when the ENTITIES section is reached.
 */
object DxfStreamReader {
    fun read(
        input: InputStream,
        onEntity: (CadEntity) -> Unit,
        onProgress: (Long) -> Unit = {},
        onHatch: (HatchDefinition) -> Unit = {}
    ) {
        val reader = BufferedReader(InputStreamReader(input, Charsets.US_ASCII), 64 * 1024)
        val blocks = HashMap<String, MutableList<CadEntity>>()
        val blockBases = HashMap<String, Pair<Double, Double>>()
        val layerColors = HashMap<String, Int>()
        var section = ""
        var activeBlock: String? = null
        var type = ""
        var fields = ArrayList<Pair<Int, String>>(32)
        var legacyHeader: List<Pair<Int, String>>? = null
        val legacyVertices = ArrayList<Pair<Double, Double>>()
        var lineCount = 0L
        var entityCount = 0

        fun layerOf(f: List<Pair<Int, String>>) = f.firstOrNull { it.first == 8 }?.second ?: "0"
        fun colorOf(f: List<Pair<Int, String>>): Int? {
            val trueColor = f.firstOrNull { it.first == 420 }?.second?.toLongOrNull()
            if (trueColor != null) return (0xFF000000L or (trueColor and 0x00FFFFFFL)).toInt()
            val index = f.firstOrNull { it.first == 62 }?.second?.toIntOrNull()
            return when {
                index == null || index == 256 -> layerColors[layerOf(f)]
                index == 0 -> null
                else -> aciColor(index)
            }
        }

        fun emit(entity: CadEntity?) {
            if (entity == null) return
            val block = activeBlock
            if (section == "BLOCKS" && block != null) {
                blocks.getOrPut(block) { ArrayList() }.add(entity)
            } else {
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
                val xy = DoubleArray(legacyVertices.size * 2)
                legacyVertices.forEachIndexed { i, p -> xy[i * 2] = p.first; xy[i * 2 + 1] = p.second }
                emit(CadEntity(xy, closed && legacyVertices.size >= 3, layerOf(header), colorOf(header), "POLYLINE"))
            }
            legacyHeader = null
            legacyVertices.clear()
        }

        fun handleRecord(recordType: String, record: List<Pair<Int, String>>) {
            when (recordType) {
                "SECTION" -> section = record.firstOrNull { it.first == 2 }?.second?.uppercase() ?: section
                "ENDSEC" -> { section = ""; activeBlock = null }
                "BLOCK" -> {
                    activeBlock = record.firstOrNull { it.first == 2 }?.second
                        ?: record.firstOrNull { it.first == 3 }?.second
                    activeBlock?.let { name ->
                        blockBases[name] = (value(record, 10) ?: 0.0) to (value(record, 20) ?: 0.0)
                    }
                }
                "ENDBLK" -> activeBlock = null
                "LAYER" -> {
                    val name = record.firstOrNull { it.first == 2 }?.second
                    if (name != null) {
                        val rgb = record.firstOrNull { it.first == 420 }?.second?.toLongOrNull()
                        val index = record.firstOrNull { it.first == 62 }?.second?.toIntOrNull()
                        val color = if (rgb != null) (0xFF000000L or (rgb and 0x00FFFFFFL)).toInt()
                            else index?.let { aciColor(it) }
                        if (color != null) layerColors[name] = color
                    }
                }
                "HATCH" -> decodeHatch(record)?.let(onHatch)
                "INSERT" -> {
                    val name = record.firstOrNull { it.first == 2 }?.second ?: return
                    val x = value(record, 10) ?: return
                    val y = value(record, 20) ?: return
                    val sx = value(record, 41) ?: 1.0
                    val sy = value(record, 42) ?: 1.0
                    val angle = Math.toRadians(value(record, 50) ?: 0.0)
                    val (baseX, baseY) = blockBases[name] ?: (0.0 to 0.0)
                    val columns = (record.firstOrNull { it.first == 70 }?.second?.toIntOrNull() ?: 1).coerceIn(1, 100)
                    val rows = (record.firstOrNull { it.first == 71 }?.second?.toIntOrNull() ?: 1).coerceIn(1, 100)
                    val columnSpacing = value(record, 44) ?: 0.0
                    val rowSpacing = value(record, 45) ?: 0.0
                    val layer = layerOf(record)
                    val color = colorOf(record)
                    for (row in 0 until rows) for (column in 0 until columns) {
                        val localX = column * columnSpacing * sx
                        val localY = row * rowSpacing * sy
                        val insertX = x + localX * cos(angle) - localY * sin(angle)
                        val insertY = y + localX * sin(angle) + localY * cos(angle)
                        blocks[name]?.forEach { template ->
                            transform(template, baseX, baseY, insertX, insertY, sx, sy, angle, layer, color)?.let {
                                if (section == "BLOCKS" && activeBlock != null) blocks.getOrPut(activeBlock!!) { ArrayList() }.add(it)
                                else { onEntity(it); entityCount++ }
                            }
                        }
                    }
                }
                else -> {
                    val decoded = decode(recordType, record, layerColors) ?: return
                    if (section == "BLOCKS" && activeBlock != null) {
                        blocks.getOrPut(activeBlock!!) { ArrayList() }.add(decoded)
                    } else {
                        onEntity(decoded)
                        entityCount++
                    }
                }
            }
        }

        while (true) {
            val codeLine = reader.readLine() ?: break
            val valueLine = reader.readLine() ?: break
            lineCount += 2
            val code = codeLine.trim().toIntOrNull() ?: continue
            if (code == 0) {
                val nextType = valueLine.trim().uppercase()
                when (type) {
                    "VERTEX" -> {
                        vertexFrom(fields)?.let { legacyVertices += it }
                        fields.clear()
                        if (nextType != "VERTEX") {
                            emitLegacyPolyline()
                            type = nextType
                        } else type = "VERTEX"
                    }
                    "POLYLINE" -> {
                        legacyHeader = fields.toList()
                        fields.clear()
                        if (nextType == "VERTEX") type = "VERTEX"
                        else { emitLegacyPolyline(); type = nextType }
                    }
                    else -> {
                        if (type.isNotEmpty()) handleRecord(type, fields)
                        fields.clear()
                        type = nextType
                    }
                }
            } else if (type.isNotEmpty()) {
                fields.add(code to valueLine.trim())
            }
            if (lineCount % 20_000L == 0L) onProgress(lineCount)
        }

        when (type) {
            "VERTEX" -> { vertexFrom(fields)?.let { legacyVertices += it }; emitLegacyPolyline() }
            "POLYLINE" -> { legacyHeader = fields.toList(); emitLegacyPolyline() }
            else -> if (type.isNotEmpty()) handleRecord(type, fields)
        }
        onProgress(lineCount)
    }

    private fun value(fields: List<Pair<Int, String>>, code: Int): Double? =
        fields.firstOrNull { it.first == code }?.second?.toDoubleOrNull()

    private fun decode(type: String, fields: List<Pair<Int, String>>, layerColors: Map<String, Int>): CadEntity? {
        // Fast paths for the most numerous DXF primitives. Decode their fields
        // in one pass instead of repeatedly scanning the record for each value.
        if (type == "LINE" || type == "POINT") {
            var layer = "0"
            var trueColor: Long? = null
            var colorIndex: Int? = null
            var x1: Double? = null; var y1: Double? = null
            var x2: Double? = null; var y2: Double? = null
            for ((code, raw) in fields) {
                when (code) {
                    8 -> layer = raw
                    420 -> trueColor = raw.toLongOrNull()
                    62 -> colorIndex = raw.toIntOrNull()
                    10 -> x1 = raw.toDoubleOrNull()
                    20 -> y1 = raw.toDoubleOrNull()
                    11 -> x2 = raw.toDoubleOrNull()
                    21 -> y2 = raw.toDoubleOrNull()
                }
            }
            val color = when {
                trueColor != null -> (0xFF000000L or (trueColor!! and 0x00FFFFFFL)).toInt()
                colorIndex == null || colorIndex == 256 -> layerColors[layer]
                colorIndex == 0 -> null
                else -> aciColor(colorIndex!!)
            }
            val ax = x1 ?: return null
            val ay = y1 ?: return null
            if (type == "POINT") return CadEntity(doubleArrayOf(ax, ay), false, layer, color, type)
            val bx = x2 ?: return null
            val by = y2 ?: return null
            if (ax == bx && ay == by) return null
            return CadEntity(doubleArrayOf(ax, ay, bx, by), false, layer, color, type)
        }
        if (type == "LWPOLYLINE") {
            var layer = "0"
            var trueColor: Long? = null
            var colorIndex: Int? = null
            var flags = 0
            val coordinates = ArrayList<Double>()
            var pendingX: Double? = null
            for ((code, raw) in fields) {
                when (code) {
                    8 -> layer = raw
                    420 -> trueColor = raw.toLongOrNull()
                    62 -> colorIndex = raw.toIntOrNull()
                    70 -> flags = raw.toIntOrNull() ?: 0
                    10 -> pendingX = raw.toDoubleOrNull()
                    20 -> {
                        val x = pendingX
                        if (x != null) {
                            val y = raw.toDoubleOrNull()
                            if (y != null) { coordinates.add(x); coordinates.add(y) }
                            pendingX = null
                        }
                    }
                }
            }
            if (coordinates.size < 4) return null
            val color = when {
                trueColor != null -> (0xFF000000L or (trueColor!! and 0x00FFFFFFL)).toInt()
                colorIndex == null || colorIndex == 256 -> layerColors[layer]
                colorIndex == 0 -> null
                else -> aciColor(colorIndex!!)
            }
            return CadEntity(coordinates.toDoubleArray(), (flags and 1) == 1 && coordinates.size >= 6, layer, color, type)
        }

        val layer = fields.firstOrNull { it.first == 8 }?.second ?: "0"
        val trueColor = fields.firstOrNull { it.first == 420 }?.second?.toLongOrNull()
        val colorIndex = fields.firstOrNull { it.first == 62 }?.second?.toIntOrNull()
        val color = when {
            trueColor != null -> (0xFF000000L or (trueColor and 0x00FFFFFFL)).toInt()
            colorIndex == null || colorIndex == 256 -> layerColors[layer]
            colorIndex == 0 -> null
            else -> aciColor(colorIndex)
        }
        fun v(code: Int) = value(fields, code)
        fun flag() = fields.firstOrNull { it.first == 70 }?.second?.toIntOrNull() ?: 0
        if (type == "ELLIPSE") {
            val cx = v(10) ?: return null; val cy = v(20) ?: return null
            val ax = v(11) ?: return null; val ay = v(21) ?: return null
            val ratio = (v(40) ?: return null).coerceIn(1e-6, 1.0)
            val start = v(41) ?: 0.0
            val end = v(42) ?: (2.0 * PI)
            var sweep = end - start
            if (sweep <= 0.0) sweep += 2.0 * PI
            val steps = ((sweep * kotlin.math.hypot(ax, ay) / 4.0).toInt()).coerceIn(16, 512)
            val xy = DoubleArray((steps + 1) * 2)
            for (i in 0..steps) {
                val t = start + sweep * i / steps
                xy[i * 2] = cx + ax * cos(t) - ay * ratio * sin(t)
                xy[i * 2 + 1] = cy + ay * cos(t) + ax * ratio * sin(t)
            }
            return CadEntity(xy, false, layer, color, type)
        }
        if (type == "3DFACE" || type == "SOLID" || type == "TRACE") {
            val coords = ArrayList<Double>()
            for (code in listOf(10, 11, 12, 13)) {
                val x = v(code) ?: continue
                val y = v(code + 10) ?: continue
                coords += x; coords += y
            }
            if (coords.size < 6) return null
            return CadEntity(coords.toDoubleArray(), true, layer, color, type)
        }
        if (type == "CIRCLE" || type == "ARC") {
            val cx = v(10) ?: return null; val cy = v(20) ?: return null
            val radius = v(40)?.takeIf { it > 0.0 } ?: return null
            val start = if (type == "CIRCLE") 0.0 else Math.toRadians(v(50) ?: return null)
            val end = if (type == "CIRCLE") 360.0 else v(51) ?: return null
            var sweep = Math.toRadians(end) - start
            if (type == "ARC" && sweep <= 0.0) sweep += 2.0 * PI
            val steps = ((kotlin.math.abs(sweep) * radius / 4.0).toInt()).coerceIn(16, 512)
            val xy = DoubleArray((steps + 1) * 2)
            for (i in 0..steps) {
                val a = start + sweep * i / steps
                xy[i * 2] = cx + radius * cos(a); xy[i * 2 + 1] = cy + radius * sin(a)
            }
            return CadEntity(xy, type == "CIRCLE", layer, color, type)
        }
        if (type == "TEXT" || type == "MTEXT" || type == "ATTRIB" || type == "ATTDEF") {
            val x = v(10) ?: return null; val y = v(20) ?: return null
            val rawText = fields.filter { it.first == 1 || (type == "MTEXT" && it.first == 3) }
                .joinToString("") { it.second }
            val height = (v(40) ?: 2.5).coerceAtLeast(0.1)
            val rotation = v(50) ?: 0.0
            return CadEntity(doubleArrayOf(x, y), false, layer, color, type,
                cleanMText(rawText), height, rotation)
        }
        if (type == "DIMENSION") {
            val x1 = v(13); val y1 = v(23); val x2 = v(14); val y2 = v(24)
            val tx = v(11) ?: v(10); val ty = v(21) ?: v(20)
            val text = fields.firstOrNull { it.first == 1 }?.second?.takeIf { it.isNotBlank() && it != "<>" }
                ?: v(42)?.let { "%.3f".format(java.util.Locale.US, it) } ?: ""
            if (x1 == null || y1 == null || x2 == null || y2 == null) return null
            val lineX = v(10) ?: tx ?: x1
            val lineY = v(20) ?: ty ?: y1
            val dx = x2 - x1
            val dy = y2 - y1
            val length = kotlin.math.hypot(dx, dy).coerceAtLeast(1e-12)
            val nx = -dy / length
            val ny = dx / length
            val offset = (lineX - x1) * nx + (lineY - y1) * ny
            val p1x = x1 + nx * offset
            val p1y = y1 + ny * offset
            val p2x = x2 + nx * offset
            val p2y = y2 + ny * offset
            val labelX = tx ?: (p1x + p2x) * 0.5
            val labelY = ty ?: (p1y + p2y) * 0.5
            return CadEntity(
                doubleArrayOf(x1, y1, x2, y2, p1x, p1y, p2x, p2y, labelX, labelY),
                false, layer, color, type, text, (v(40) ?: 2.5).coerceAtLeast(0.1), 0.0
            )
        }
        return null
    }

    private fun transform(
        source: CadEntity, baseX: Double, baseY: Double, insertX: Double, insertY: Double,
        sx: Double, sy: Double, angle: Double, insertLayer: String, insertColor: Int?
    ): CadEntity? {
        if (sx == 0.0 || sy == 0.0) return null
        val c = cos(angle); val s = sin(angle)
        val xy = DoubleArray(source.xy.size)
        var i = 0
        while (i + 1 < source.xy.size) {
            val x = (source.xy[i] - baseX) * sx
            val y = (source.xy[i + 1] - baseY) * sy
            xy[i] = insertX + x * c - y * s
            xy[i + 1] = insertY + x * s + y * c
            i += 2
        }
        return source.copy(
            xy = xy,
            layer = if (source.layer == "0") insertLayer else source.layer,
            colorArgb = source.colorArgb ?: insertColor,
            rotationDegrees = source.rotationDegrees + Math.toDegrees(angle)
        )
    }

    private fun decodeHatch(fields: List<Pair<Int, String>>): HatchDefinition? {
        val loops = ArrayList<BoundaryLoop>()
        var current = ArrayList<Vec2>()
        var pendingX: Double? = null
        var inPolylinePath = false
        for ((code, raw) in fields) {
            if (code == 92) {
                if (current.size >= 3) loops += BoundaryLoop(current.toList())
                current = ArrayList()
                inPolylinePath = (raw.toIntOrNull() ?: 0) and 2 != 0
            } else if (inPolylinePath && code == 10) {
                pendingX = raw.toDoubleOrNull()
            } else if (inPolylinePath && code == 20 && pendingX != null) {
                raw.toDoubleOrNull()?.let { current += Vec2(pendingX!!, it) }
                pendingX = null
            }
        }
        if (current.size >= 3) loops += BoundaryLoop(current.toList())
        if (loops.isEmpty()) return null
        val solid = (fields.firstOrNull { it.first == 70 }?.second?.toIntOrNull() ?: 0) == 1
        val patternLines = ArrayList<HatchPatternLine>()
        var angle: Double? = null; var ox = 0.0; var oy = 0.0; var dx = 0.0; var dy = 0.0
        var dashes = ArrayList<Double>()
        fun flushPattern() {
            val a = angle ?: return
            patternLines += HatchPatternLine(Math.toRadians(a), Vec2(ox, oy), Vec2(dx, dy), dashes.toList())
            angle = null; dashes = ArrayList()
        }
        for ((code, raw) in fields) {
            val n = raw.toDoubleOrNull() ?: continue
            when (code) {
                53 -> { flushPattern(); angle = n }
                43 -> ox = n
                44 -> oy = n
                45 -> dx = n
                46 -> dy = n
                49 -> if (angle != null && n != 0.0) dashes += n
            }
        }
        flushPattern()
        return HatchDefinition(
            boundaryLoops = loops,
            patternName = fields.firstOrNull { it.first == 2 }?.second ?: if (solid) "SOLID" else "CUSTOM",
            solid = solid,
            patternAngleRadians = Math.toRadians(value(fields, 52) ?: 0.0),
            patternScale = (value(fields, 41) ?: 1.0).coerceAtLeast(1e-6),
            patternLines = patternLines,
            colorArgb = fields.firstOrNull { it.first == 420 }?.second?.toLongOrNull()
                ?.let { (0xFF000000L or (it and 0x00FFFFFFL)).toInt() }
                ?: fields.firstOrNull { it.first == 62 }?.second?.toIntOrNull()?.let { aciColor(it) }
                ?: 0xFF808080.toInt()
        )
    }

    private fun cleanMText(text: String): String = text
        .replace("\\P", "\n").replace("\\~", " ")
        .replace("{", "").replace("}", "")
        .replace(Regex("\\\\[fF][^;]*;"), "")

    private fun aciColor(index: Int): Int {
        val colors = intArrayOf(
            0xFF000000.toInt(), 0xFFFF0000.toInt(), 0xFFFFFF00.toInt(), 0xFF00FF00.toInt(),
            0xFF00FFFF.toInt(), 0xFF0000FF.toInt(), 0xFFFF00FF.toInt(), 0xFFFFFFFF.toInt(),
            0xFF808080.toInt(), 0xFFC0C0C0.toInt()
        )
        if (index in 1..9) return colors[index]
        if (index == 0 || index == 256) return 0xFFE0E5EA.toInt()
        val hue = ((index - 10).coerceAtLeast(0) % 24) * 15f
        val sat = if (index % 10 == 0) 0.5f else 1f
        val value = if (index % 10 == 0) 0.75f else 1f
        return android.graphics.Color.HSVToColor(floatArrayOf(hue, sat, value))
    }
}
