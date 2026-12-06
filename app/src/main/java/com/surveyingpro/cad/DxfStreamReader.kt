package com.surveyingpro.cad

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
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
                // Group 42 belongs to the preceding vertex and describes its bulge.
                val vertices = ArrayList<Triple<Double, Double, Double>>()
                var pendingX: Double? = null
                var pendingY: Double? = null
                var pendingBulge = 0.0
                fun commitVertex() {
                    val x = pendingX; val y = pendingY
                    if (x != null && y != null && x.isFinite() && y.isFinite()) vertices.add(Triple(x, y, pendingBulge))
                    pendingX = null; pendingY = null; pendingBulge = 0.0
                }
                for ((code, value) in fields) {
                    when (code) {
                        10 -> { if (pendingX != null || pendingY != null) commitVertex(); pendingX = value.toDoubleOrNull()?.takeIf { it.isFinite() } }
                        20 -> pendingY = value.toDoubleOrNull()?.takeIf { it.isFinite() }
                        42 -> pendingBulge = value.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0
                    }
                }
                commitVertex()
                if (vertices.size < 2) return null
                val closed = ((number(70)?.toInt() ?: 0) and 1) != 0
                val sampled = CadGeometryEngine.polylineWithBulges(vertices, closed)
                val elevation = number(38) ?: 0.0
                val normalX = number(210) ?: 0.0
                val normalY = number(220) ?: 0.0
                val normalZ = number(230) ?: 1.0
                val xy = DoubleArray(sampled.size)
                var i = 0
                while (i + 1 < sampled.size) {
                    val wcs = ocsToWcs(sampled[i], sampled[i + 1], elevation, normalX, normalY, normalZ)
                    xy[i] = wcs.first; xy[i + 1] = wcs.second; i += 2
                }
                return CadEntity(xy, closed, layer, color)
            }
            "CIRCLE" -> {
                val cx = number(10) ?: return null
                val cy = number(20) ?: return null
                val radius = number(40)?.takeIf { it > 0.0 } ?: return null
                return CadEntity(CadGeometryEngine.circle(cx, cy, radius), true, layer, color)
            }
            "ARC" -> {
                val cx = number(10) ?: return null
                val cy = number(20) ?: return null
                val radius = number(40)?.takeIf { it > 0.0 } ?: return null
                val start = number(50) ?: return null
                val end = number(51) ?: return null
                return CadEntity(CadGeometryEngine.arc(cx, cy, radius, start, end), false, layer, color)
            }
            "HATCH" -> return decodeHatch(fields, layer, color)
            "TEXT", "MTEXT" -> {
                val x = number(10) ?: return null
                val y = number(20) ?: return null
                val textValue = if (type == "MTEXT") {
                    fields.filter { it.first == 3 || it.first == 1 }.joinToString("") { it.second }
                } else first(1).orEmpty()
                if (textValue.isBlank()) return null
                return CadEntity(
                    xy = doubleArrayOf(x, y),
                    layer = layer,
                    colorArgb = color,
                    textContent = textValue,
                    textHeight = (number(40) ?: 1.0).coerceAtLeast(0.01),
                    textRotationDegrees = number(50) ?: 0.0,
                    textWidthFactor = (number(41) ?: 1.0).coerceAtLeast(0.01)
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
                // Edge fragments are independent: DXF does not guarantee their order or direction.
                val edgeFragments = ArrayList<List<Pair<Double, Double>>>()
                var edgesRead = 0
                while (index < fields.size && edgesRead < itemCount &&
                    fields[index].first != 92 && fields[index].first != 93 && fields[index].first != 78) {
                    if (fields[index].first != 72) { index++; continue }
                    val edgeType = fields[index].second.toIntOrNull() ?: 0
                    index++
                    val edgeData = ArrayList<Pair<Int, String>>()
                    while (index < fields.size && fields[index].first != 72 &&
                        fields[index].first != 92 && fields[index].first != 93 && fields[index].first != 78) {
                        edgeData.add(fields[index++])
                    }
                    edgesRead++
                    fun ev(code: Int): Double? = edgeData.firstOrNull { it.first == code }
                        ?.second?.toDoubleOrNull()?.takeIf { it.isFinite() }
                    when (edgeType) {
                        1 -> {
                            val x1=ev(10); val y1=ev(20); val x2=ev(11); val y2=ev(21)
                            if(x1!=null && y1!=null && x2!=null && y2!=null)
                                edgeFragments.add(listOf(x1 to y1, x2 to y2))
                        }
                        2 -> {
                            val cx=ev(10); val cy=ev(20); val radius=ev(40); val start=ev(50); val end=ev(51)
                            if(cx!=null && cy!=null && radius!=null && radius>0.0 && start!=null && end!=null) {
                                val points=CadGeometryEngine.arc(cx,cy,radius,start,end,ev(73)?.toInt()!=0,4.0)
                                edgeFragments.add(pointsToPairs(points))
                            }
                        }
                        3 -> {
                            // Ellipse edge: center + major-axis vector + minor/major ratio.
                            val cx=ev(10); val cy=ev(20); val mx=ev(11); val my=ev(21)
                            val ratio=ev(40); val start=ev(50); val end=ev(51)
                            if(cx!=null && cy!=null && mx!=null && my!=null && ratio!=null && ratio>0.0 && start!=null && end!=null) {
                                val ccw=ev(73)?.toInt()!=0
                                var sweep=if(ccw) end-start else start-end
                                val tau=2.0*Math.PI
                                while(sweep<0.0) sweep+=tau
                                while(sweep>=tau) sweep-=tau
                                if(!ccw) sweep=-sweep
                                val steps=ceil(abs(sweep)/(Math.PI/90.0)).toInt().coerceIn(4,720)
                                val points=(0..steps).map { k ->
                                    val t=start+sweep*k/steps
                                    (cx+mx*cos(t)-my*ratio*sin(t)) to (cy+my*cos(t)+mx*ratio*sin(t))
                                }
                                edgeFragments.add(points)
                            }
                        }
                        4 -> {
                            fun coordinatePairs(xCode:Int,yCode:Int):List<Pair<Double,Double>> {
                                val xs=edgeData.filter { it.first==xCode }.mapNotNull { it.second.toDoubleOrNull()?.takeIf { it.isFinite() } }
                                val ys=edgeData.filter { it.first==yCode }.mapNotNull { it.second.toDoubleOrNull()?.takeIf { it.isFinite() } }
                                return xs.zip(ys)
                            }
                            val fit=coordinatePairs(11,21)
                            val control=coordinatePairs(10,20)
                            val source=if(fit.size>=2) fit else control
                            if(source.size>=2) edgeFragments.add(CadGeometryEngine.sampleSpline(source,12))
                        }
                    }
                }
                val stitched=HatchTopologyEngine.stitch(edgeFragments,1e-5)
                if(stitched.isNotEmpty()) {
                    loop.addAll(stitched.first())
                    // Preserve additional closed loops found inside the same edge path.
                    stitched.drop(1).forEach { extra ->
                        val clean=if(closeEnough(extra.first(),extra.last())) extra else extra+extra.first()
                        val wcs=DoubleArray(clean.size*2)
                        clean.forEachIndexed { i,p ->
                            val q=ocsToWcs(p.first,p.second,elevation,normalX,normalY,normalZ)
                            wcs[i*2]=q.first; wcs[i*2+1]=q.second
                        }
                        if(wcs.size>=6) loops.add(wcs)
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
        // Larger enclosing rings are stored first; EVEN_ODD fill still preserves islands.
        loops.sortByDescending { ring ->
            var area=0.0
            var k=0
            while(k+3<ring.size) { area += ring[k]*ring[k+3]-ring[k+2]*ring[k+1]; k+=2 }
            kotlin.math.abs(area)
        }
        val outer = loops.first()
        val solid = fields.firstOrNull { it.first == 70 }?.second?.toIntOrNull() == 1
        val angle = fields.firstOrNull { it.first == 53 }?.second?.toDoubleOrNull()
            ?.takeIf { it.isFinite() } ?: 45.0
        val offsetX = fields.firstOrNull { it.first == 45 }?.second?.toDoubleOrNull()
            ?.takeIf { it.isFinite() } ?: 0.0
        val offsetY = fields.firstOrNull { it.first == 46 }?.second?.toDoubleOrNull()
            ?.takeIf { it.isFinite() } ?: 0.0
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
            hatchSpacing = spacing
        )
    }

    private fun pointsToPairs(coords: DoubleArray): List<Pair<Double, Double>> {
        val out=ArrayList<Pair<Double,Double>>(coords.size/2)
        var i=0
        while(i+1<coords.size) { out.add(coords[i] to coords[i+1]); i+=2 }
        return out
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
