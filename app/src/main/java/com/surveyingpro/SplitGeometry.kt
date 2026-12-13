package com.surveyingpro

import org.locationtech.jts.geom.Coordinate
import org.locationtech.jts.geom.Geometry
import org.locationtech.jts.geom.GeometryFactory
import org.locationtech.jts.geom.Polygon
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Isolated parcel-splitting geometry. All boolean operations are performed by
 * JTS in a local orthogonal coordinate system; the production CAD engine and
 * source drawing entities are never modified here.
 *
 * Concave boundaries may produce disconnected components in one strip. They
 * remain one parcel result with multiple boundary rings, rather than being
 * joined with a false connecting edge.
 */
internal object SplitGeometry {
    data class Piece(
        val vertices: List<Vertex>,
        val area: Double,
        val length: Double,
        val isRemainder: Boolean = false,
        val components: List<List<Vertex>> = listOf(vertices)
    )

    private data class Context(
        val source: List<Vertex>,
        val geometry: Polygon,
        val ux: Double,
        val uy: Double,
        val nx: Double,
        val ny: Double,
        val minU: Double,
        val maxU: Double,
        val minV: Double,
        val maxV: Double,
        val template: Vertex
    )

    private val factory = GeometryFactory()
    private const val EPS = 1e-8
    private const val MAX_PIECES = 500

    data class Measurements(
        val labelPoint: Vertex,
        val length: Double,
        val width: Double
    )

    /** Oriented dimensions follow the picked split axis and its perpendicular. */
    fun measurements(piece: Piece, axisE: Double, axisN: Double): Measurements? {
        val axisLength = hypot(axisE, axisN)
        if (!axisLength.isFinite() || axisLength <= EPS) return null
        val ux = axisE / axisLength
        val uy = axisN / axisLength
        val nx = -uy
        val ny = ux
        val all = piece.components.flatten().ifEmpty { piece.vertices }
        if (all.size < 3) return null
        val uValues = all.map { it.e * ux + it.n * uy }
        val vValues = all.map { it.e * nx + it.n * ny }
        val length = (uValues.maxOrNull() ?: return null) - (uValues.minOrNull() ?: return null)
        val width = (vValues.maxOrNull() ?: return null) - (vValues.minOrNull() ?: return null)
        if (!length.isFinite() || !width.isFinite() || length <= EPS || width <= EPS) return null

        // Put the label at the centroid of the largest ring, which is the safest
        // interior candidate when a concave cut produces multiple components.
        val ring = (piece.components.ifEmpty { listOf(piece.vertices) }).maxByOrNull { area(it) } ?: return null
        var crossSum = 0.0
        var cx = 0.0
        var cy = 0.0
        for (i in ring.indices) {
            val a = ring[i]
            val b = ring[(i + 1) % ring.size]
            val cross = a.e * b.n - b.e * a.n
            crossSum += cross
            cx += (a.e + b.e) * cross
            cy += (a.n + b.n) * cross
        }
        val centroid = if (abs(crossSum) > EPS) {
            Vertex(cx / (3.0 * crossSum), cy / (3.0 * crossSum), ring.first().h, ring.first().color, ring.first().layer)
        } else {
            Vertex(ring.map { it.e }.average(), ring.map { it.n }.average(), ring.first().h, ring.first().color, ring.first().layer)
        }
        // A concave polygon centroid may lie outside its boundary. Prefer a
        // guaranteed interior point for the annotation anchor.
        val label = try {
            val coords = ring.map { Coordinate(it.e, it.n) }.toMutableList()
            coords.add(Coordinate(coords.first()))
            val interior = factory.createPolygon(factory.createLinearRing(coords.toTypedArray())).interiorPoint.coordinate
            Vertex(interior.x, interior.y, ring.first().h, ring.first().color, ring.first().layer)
        } catch (_: Exception) {
            centroid
        }
        return Measurements(label, length, width)
    }

    fun area(poly: List<Vertex>): Double {
        if (poly.size < 3) return 0.0
        var sum = 0.0
        for (i in poly.indices) {
            val a = poly[i]
            val b = poly[(i + 1) % poly.size]
            sum += a.e * b.n - b.e * a.n
        }
        return abs(sum) * 0.5
    }

    fun perimeter(poly: List<Vertex>): Double {
        if (poly.size < 2) return 0.0
        return poly.indices.sumOf { i ->
            val a = poly[i]
            val b = poly[(i + 1) % poly.size]
            hypot(b.e - a.e, b.n - a.n)
        }
    }

    private fun clean(poly: List<Vertex>): List<Vertex> {
        val out = ArrayList<Vertex>()
        for (p in poly) {
            if (!p.e.isFinite() || !p.n.isFinite()) return emptyList()
            if (out.isEmpty() || hypot(p.e - out.last().e, p.n - out.last().n) > EPS) out.add(p)
        }
        if (out.size > 1 && hypot(out.first().e - out.last().e, out.first().n - out.last().n) <= EPS) {
            out.removeAt(out.lastIndex)
        }
        return out
    }

    private fun prepare(polyInput: List<Vertex>, axisE: Double, axisN: Double): Context? {
        val poly = clean(polyInput)
        if (poly.size < 3 || area(poly) <= EPS) return null
        val axisLength = hypot(axisE, axisN)
        if (!axisLength.isFinite() || axisLength <= EPS) return null
        val ux = axisE / axisLength
        val uy = axisN / axisLength
        val nx = -uy
        val ny = ux
        val coordinates = poly.map { p ->
            Coordinate(p.e * ux + p.n * uy, p.e * nx + p.n * ny)
        }.toMutableList()
        coordinates.add(Coordinate(coordinates.first()))
        return try {
            val polygon = factory.createPolygon(factory.createLinearRing(coordinates.toTypedArray()))
            if (!polygon.isValid || polygon.area <= EPS) return null
            val env = polygon.envelopeInternal
            Context(poly, polygon, ux, uy, nx, ny,
                env.minX, env.maxX, env.minY, env.maxY, poly.first())
        } catch (_: Exception) {
            null
        }
    }

    private fun clipBand(context: Context, low: Double, high: Double): Geometry? {
        if (!low.isFinite() || !high.isFinite() || high - low <= EPS) return null
        val spanU = max(1.0, context.maxU - context.minU)
        val margin = spanU * 2.0 + 1.0
        val coords = arrayOf(
            Coordinate(context.minU - margin, low),
            Coordinate(context.maxU + margin, low),
            Coordinate(context.maxU + margin, high),
            Coordinate(context.minU - margin, high),
            Coordinate(context.minU - margin, low)
        )
        return try {
            context.geometry.intersection(factory.createPolygon(coords))
        } catch (_: Exception) {
            null
        }
    }

    private fun makePiece(context: Context, clipped: Geometry, remainder: Boolean = false): Piece? {
        if (clipped.isEmpty || clipped.area <= EPS) return null
        val rings = ArrayList<List<Vertex>>()
        fun addRing(coords: Array<Coordinate>) {
            if (coords.size < 4) return
            val ring = coords.dropLast(1).map { c ->
                Vertex(
                    c.x * context.ux + c.y * context.nx,
                    c.x * context.uy + c.y * context.ny,
                    context.template.h,
                    context.template.color,
                    context.template.layer
                )
            }
            val compact = clean(ring)
            if (compact.size >= 3 && area(compact) > EPS) rings.add(compact)
        }
        fun collect(g: Geometry) {
            when (g) {
                is Polygon -> {
                    addRing(g.exteriorRing.coordinates)
                    for (i in 0 until g.numInteriorRing) addRing(g.getInteriorRingN(i).coordinates)
                }
                else -> for (i in 0 until g.numGeometries) {
                    val child = g.getGeometryN(i)
                    if (child !== g) collect(child)
                }
            }
        }
        collect(clipped)
        if (rings.isEmpty()) return null
        return Piece(rings.first(), clipped.area, clipped.length, remainder, rings)
    }

    private fun verify(context: Context, pieces: List<Piece>): Boolean {
        if (pieces.size < 2 || pieces.any { it.components.isEmpty() || it.area <= EPS || !it.area.isFinite() }) return false
        val total = pieces.sumOf { it.area }
        return abs(total - context.geometry.area) <= max(1e-5, context.geometry.area * 1e-7)
    }

    /**
     * Returns the complete unaccepted tail after a contiguous sequence of
     * accepted strips. The cut is solved by area against the original valid
     * polygon, so the tail is a real clipped geometry, not an arithmetic area
     * remainder or a separately regenerated subdivision.
     */
    fun remainderAfterArea(
        polyInput: List<Vertex>,
        consumedArea: Double,
        axisE: Double,
        axisN: Double
    ): Piece? {
        if (!consumedArea.isFinite() || consumedArea < -EPS) return null
        val c = prepare(polyInput, axisE, axisN) ?: return null
        val total = c.geometry.area
        val tolerance = max(1e-5, total * 1e-7)
        if (consumedArea > total + tolerance) return null
        if (consumedArea <= tolerance) return makePiece(c, c.geometry, true)
        if (total - consumedArea <= tolerance) return null

        var low = c.minV
        var high = c.maxV
        repeat(72) {
            val mid = (low + high) * 0.5
            val consumed = clipBand(c, c.minV, mid) ?: return null
            if (consumed.area < consumedArea) low = mid else high = mid
        }
        val tail = clipBand(c, (low + high) * 0.5, c.maxV) ?: return null
        val result = makePiece(c, tail, true) ?: return null
        if (abs(consumedArea + result.area - total) > tolerance) return null
        return result
    }

    /** Divides the complete source parcel into N equal-area strips perpendicular to the picked axis. */
    fun equalArea(polyInput: List<Vertex>, count: Int, axisE: Double, axisN: Double): List<Piece>? {
        if (count !in 2..MAX_PIECES) return null
        val c = prepare(polyInput, axisE, axisN) ?: return null
        val target = c.geometry.area / count
        val cuts = ArrayList<Double>(count + 1)
        cuts.add(c.minV)
        var previous = c.minV
        for (i in 1 until count) {
            val wanted = target * i
            var left = previous
            var right = c.maxV
            repeat(72) {
                val mid = (left + right) * 0.5
                val clipped = clipBand(c, c.minV, mid) ?: return null
                if (clipped.area < wanted) left = mid else right = mid
            }
            val cut = (left + right) * 0.5
            if (cut - previous <= EPS) return null
            cuts.add(cut)
            previous = cut
        }
        cuts.add(c.maxV)
        val pieces = ArrayList<Piece>(count)
        for (i in 0 until count) {
            val clipped = clipBand(c, cuts[i], cuts[i + 1]) ?: return null
            pieces.add(makePiece(c, clipped) ?: return null)
        }
        return if (verify(c, pieces)) pieces else null
    }

    /** Constant-width strips. The final shorter strip is reported as a remainder. */
    fun fixedWidth(polyInput: List<Vertex>, width: Double, axisE: Double, axisN: Double): List<Piece>? {
        if (!width.isFinite() || width <= EPS) return null
        val c = prepare(polyInput, axisE, axisN) ?: return null
        val span = c.maxV - c.minV
        if (span <= width + EPS) return null
        val rawCount = ceil(span / width)
        if (!rawCount.isFinite() || rawCount > MAX_PIECES || rawCount < 2.0) return null
        val count = rawCount.toInt()
        val pieces = ArrayList<Piece>(count)
        for (i in 0 until count) {
            val low = c.minV + i * width
            val high = min(c.maxV, c.minV + (i + 1) * width)
            val clipped = clipBand(c, low, high) ?: return null
            val remainder = i == count - 1 && high - low < width - 1e-7
            pieces.add(makePiece(c, clipped, remainder) ?: return null)
        }
        return if (verify(c, pieces)) pieces else null
    }

    /**
     * Repeatedly creates parcels of the requested area. A final smaller parcel
     * is explicitly marked as the remainder. Minimum width is an optional
     * user preference; zero disables it completely.
     */
    fun targetArea(
        polyInput: List<Vertex>,
        targetArea: Double,
        minimumWidth: Double,
        axisE: Double,
        axisN: Double
    ): List<Piece>? {
        if (!targetArea.isFinite() || targetArea <= EPS ||
            !minimumWidth.isFinite() || minimumWidth < 0.0) return null
        val c = prepare(polyInput, axisE, axisN) ?: return null
        val totalArea = c.geometry.area
        if (c.maxV - c.minV <= EPS || totalArea <= targetArea + EPS) return null
        val pieces = ArrayList<Piece>()
        var previous = c.minV
        var remaining = totalArea
        while (remaining > targetArea + max(1e-6, targetArea * 1e-7)) {
            if (pieces.size >= MAX_PIECES - 1) return null
            var left = previous
            var right = c.maxV
            repeat(72) {
                val mid = (left + right) * 0.5
                val clipped = clipBand(c, previous, mid) ?: return null
                if (clipped.area < targetArea) left = mid else right = mid
            }
            val cut = (left + right) * 0.5
            val stripWidth = cut - previous
            if (stripWidth <= EPS || (minimumWidth > 0.0 && stripWidth + 1e-7 < minimumWidth)) return null
            val clipped = clipBand(c, previous, cut) ?: return null
            val piece = makePiece(c, clipped) ?: return null
            pieces.add(piece)
            previous = cut
            remaining = totalArea - pieces.sumOf { it.area }
        }
        val tailWidth = c.maxV - previous
        if (tailWidth > EPS) {
            if (minimumWidth > 0.0 && tailWidth + 1e-7 < minimumWidth) return null
            val tail = clipBand(c, previous, c.maxV) ?: return null
            val tailPiece = makePiece(c, tail, tail.area < targetArea - max(1e-5, targetArea * 1e-5)) ?: return null
            pieces.add(tailPiece)
        }
        return if (verify(c, pieces)) pieces else null
    }

    /**
     * Experimental manual layout: each parcel receives a fixed frontage interval
     * along the picked boundary. The far end of each new cut is adjusted until
     * the clipped wedge reaches the requested area. The unallocated geometry is
     * returned as one explicit remainder; source geometry is never modified.
     */
    /**
     * Fixed-frontage / target-area subdivision.
     * Each parcel occupies the next fixed interval along the selected boundary.
     * Its depth is solved independently against the actual clipped source
     * polygon. The baseline endpoint at the end of each frontage interval stays
     * fixed while the opposite endpoint of the depth cut moves inward.
     * Unallocated geometry is preserved as one explicit remainder.
     */
    fun fixedFrontageTargetArea(
        polyInput: List<Vertex>,
        frontage: Double,
        targetArea: Double,
        axisE: Double,
        axisN: Double,
        baselinePoint: Vertex
    ): List<Piece>? {
        if (!frontage.isFinite() || frontage <= EPS ||
            !targetArea.isFinite() || targetArea <= EPS) return null
        val c = prepare(polyInput, axisE, axisN) ?: return null
        val startU = baselinePoint.e * c.ux + baselinePoint.n * c.uy
        val pickedV = baselinePoint.e * c.nx + baselinePoint.n * c.ny
        val toMin = abs(pickedV - c.minV)
        val toMax = abs(pickedV - c.maxV)
        val baseV = if (toMin <= toMax) c.minV else c.maxV
        val farV = if (toMin <= toMax) c.maxV else c.minV
        val boundaryTolerance = max(0.05, (c.maxV - c.minV) * 0.02)
        if (min(toMin, toMax) > boundaryTolerance || startU < c.minU - boundaryTolerance ||
            startU >= c.maxU - EPS) return null

        var u0 = startU.coerceIn(c.minU, c.maxU)
        var consumed: Geometry? = null
        val pieces = ArrayList<Piece>()
        val areaTolerance = max(1e-5, targetArea * 1e-6)
        val remainingTolerance = max(1e-7, (c.maxU - c.minU) * 1e-8)

        fun frontageDepth(uStart: Double, uEnd: Double, depthV: Double): Geometry? {
            if (uEnd - uStart <= EPS || abs(depthV - baseV) <= EPS) return null
            val lowV = min(baseV, depthV)
            val highV = max(baseV, depthV)
            val rectangle = factory.createPolygon(arrayOf(
                Coordinate(uStart, lowV),
                Coordinate(uEnd, lowV),
                Coordinate(uEnd, highV),
                Coordinate(uStart, highV),
                Coordinate(uStart, lowV)
            ))
            return try { c.geometry.intersection(rectangle) } catch (_: Exception) { null }
        }

        while (u0 < c.maxU - remainingTolerance && pieces.size < MAX_PIECES - 1) {
            val u1 = min(c.maxU, u0 + frontage)
            if (u1 - u0 < frontage - remainingTolerance) break
            val maximum = frontageDepth(u0, u1, farV) ?: break
            if (maximum.area < targetArea - areaTolerance) break

            var low = min(baseV, farV)
            var high = max(baseV, farV)
            repeat(72) {
                val mid = (low + high) * 0.5
                val candidate = frontageDepth(u0, u1, mid) ?: return null
                val growsTowardHigh = farV > baseV
                if ((candidate.area < targetArea) == growsTowardHigh) low = mid else high = mid
            }
            val chosenDepth = (low + high) * 0.5
            val clipped = frontageDepth(u0, u1, chosenDepth) ?: break
            val piece = makePiece(c, clipped) ?: break
            if (abs(piece.area - targetArea) > max(areaTolerance, targetArea * 1e-5)) break

            pieces.add(piece)
            consumed = try {
                if (consumed == null) clipped else consumed.union(clipped)
            } catch (_: Exception) { return null }
            u0 = u1
        }

        if (pieces.isEmpty()) return null
        val tailGeometry = try {
            if (consumed == null) c.geometry else c.geometry.difference(consumed)
        } catch (_: Exception) { return null }
        if (!tailGeometry.isEmpty && tailGeometry.area > max(EPS, c.geometry.area * 1e-10)) {
            pieces.add(makePiece(c, tailGeometry, true) ?: return null)
        }
        return if (verify(c, pieces)) pieces else null
    }


}
