package com.surveyingpro

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/**
 * Geometry-only core for the CRUISE offset commands.
 *
 * This class has no reference to PlotView, the drawing document, persistence,
 * selection state, or the existing CAD engine. It returns NEW coordinates and
 * never mutates the input polyline.
 */
internal object CruiseOffsetGeometry {
    internal data class Point(val x: Double, val y: Double)

    private data class UnitSegment(val dx: Double, val dy: Double, val nx: Double, val ny: Double)

    /**
     * Creates a parallel copy of an open or closed polyline.
     *
     * @param source original world-coordinate vertices; never modified
     * @param distance absolute offset distance in drawing units
     * @param side +1 or -1, selected by which side the user taps
     * @param closed whether the source polyline is closed
     *
     * At sharp corners a miter join is used when its length is reasonable.
     * Extremely acute corners are bevelled to avoid unbounded spikes.
     */
    fun offset(
        source: List<Point>,
        distance: Double,
        side: Int,
        closed: Boolean = false
    ): List<Point> {
        if (source.size < 2 || !distance.isFinite() || distance <= 0.0 || side == 0) return emptyList()
        val points = removeConsecutiveDuplicates(source)
        if (points.size < 2) return emptyList()
        val d = distance * if (side > 0) 1.0 else -1.0
        val segmentCount = if (closed) points.size else points.size - 1
        if (segmentCount < 1) return emptyList()

        val segments = ArrayList<UnitSegment>(segmentCount)
        for (i in 0 until segmentCount) {
            val a = points[i]
            val b = points[(i + 1) % points.size]
            val dx = b.x - a.x
            val dy = b.y - a.y
            val length = hypot(dx, dy)
            if (length <= EPS) return emptyList()
            val ux = dx / length
            val uy = dy / length
            // Left-hand normal in world XY.
            segments.add(UnitSegment(ux, uy, -uy, ux))
        }

        if (!closed) {
            val result = ArrayList<Point>(points.size + 4)
            val first = points.first()
            val firstNormal = segments.first()
            result.add(Point(first.x + firstNormal.nx * d, first.y + firstNormal.ny * d))
            for (i in 1 until points.lastIndex) {
                appendJoin(result, points[i], segments[i - 1], segments[i], d)
            }
            val last = points.last()
            val lastNormal = segments.last()
            result.add(Point(last.x + lastNormal.nx * d, last.y + lastNormal.ny * d))
            return result
        }

        val result = ArrayList<Point>(points.size + 8)
        for (i in points.indices) {
            val previous = segments[(i - 1 + segments.size) % segments.size]
            val next = segments[i % segments.size]
            appendJoin(result, points[i], previous, next, d)
        }
        return if (result.size >= 3) result else emptyList()
    }

    private fun appendJoin(
        output: MutableList<Point>,
        vertex: Point,
        before: UnitSegment,
        after: UnitSegment,
        signedDistance: Double
    ) {
        val p1 = Point(vertex.x + before.nx * signedDistance, vertex.y + before.ny * signedDistance)
        val p2 = Point(vertex.x + after.nx * signedDistance, vertex.y + after.ny * signedDistance)
        val cross = before.dx * after.dy - before.dy * after.dx
        val dot = before.dx * after.dx + before.dy * after.dy

        // Straight or almost-straight join: use the average normal to avoid a seam.
        if (abs(cross) <= EPS && dot > 0.0) {
            output.add(Point(
                vertex.x + (before.nx + after.nx) * signedDistance * 0.5,
                vertex.y + (before.ny + after.ny) * signedDistance * 0.5
            ))
            return
        }

        // Intersection of the two translated segment lines.
        if (abs(cross) > EPS) {
            val qx = p2.x - p1.x
            val qy = p2.y - p1.y
            val t = (qx * after.dy - qy * after.dx) / cross
            val intersection = Point(p1.x + before.dx * t, p1.y + before.dy * t)
            val miterLength = hypot(intersection.x - vertex.x, intersection.y - vertex.y)
            val miterLimit = max(abs(signedDistance) * MITER_LIMIT, abs(signedDistance) + EPS)
            if (miterLength <= miterLimit) {
                output.add(intersection)
                return
            }
        }

        // Acute or degenerate corner: bevel, keeping both offset segment ends.
        output.add(p1)
        if (hypot(p2.x - p1.x, p2.y - p1.y) > EPS) output.add(p2)
    }

    private fun removeConsecutiveDuplicates(source: List<Point>): List<Point> {
        val result = ArrayList<Point>(source.size)
        for (point in source) {
            if (!point.x.isFinite() || !point.y.isFinite()) return emptyList()
            val previous = result.lastOrNull()
            if (previous == null || hypot(point.x - previous.x, point.y - previous.y) > EPS) {
                result.add(point)
            }
        }
        return result
    }

    private const val EPS = 1e-10
    private const val MITER_LIMIT = 8.0
}
