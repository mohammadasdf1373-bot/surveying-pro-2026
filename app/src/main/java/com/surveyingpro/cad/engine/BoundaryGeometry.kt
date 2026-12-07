package com.surveyingpro.cad.engine

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Reusable planar boundary operations. The caller supplies a drawing-unit tolerance;
 * no screen-pixel tolerance is accepted by this API.
 */
object BoundaryGeometry {
    fun signedArea(vertices: List<Vec2>): Double {
        if (vertices.size < 3) return 0.0
        var twiceArea = 0.0
        for (i in vertices.indices) {
            val a = vertices[i]
            val b = vertices[(i + 1) % vertices.size]
            twiceArea += a.x * b.y - b.x * a.y
        }
        return twiceArea * 0.5
    }

    fun distanceToSegment(point: Vec2, a: Vec2, b: Vec2): Double {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val lengthSquared = dx * dx + dy * dy
        if (lengthSquared == 0.0) return point.distanceTo(a)
        val t = (((point.x - a.x) * dx + (point.y - a.y) * dy) / lengthSquared)
            .coerceIn(0.0, 1.0)
        return point.distanceTo(Vec2(a.x + t * dx, a.y + t * dy))
    }

    /**
     * Returns true for points strictly inside the loop. A point on the boundary
     * is classified by [isOnBoundary] so callers can choose their own pick policy.
     */
    fun contains(point: Vec2, vertices: List<Vec2>): Boolean {
        if (vertices.size < 3 || isOnBoundary(point, vertices, 1e-9)) return false
        var inside = false
        var j = vertices.lastIndex
        for (i in vertices.indices) {
            val a = vertices[i]
            val b = vertices[j]
            val crosses = (a.y > point.y) != (b.y > point.y) &&
                point.x < (b.x - a.x) * (point.y - a.y) / (b.y - a.y) + a.x
            if (crosses) inside = !inside
            j = i
        }
        return inside
    }

    fun isOnBoundary(point: Vec2, vertices: List<Vec2>, tolerance: Double): Boolean {
        require(tolerance >= 0.0 && tolerance.isFinite())
        if (vertices.size < 2) return false
        return vertices.indices.any { i ->
            distanceToSegment(point, vertices[i], vertices[(i + 1) % vertices.size]) <= tolerance
        }
    }

    fun bounds(vertices: List<Vec2>): Bounds2? {
        if (vertices.isEmpty()) return null
        return Bounds2(
            minX = vertices.minOf { it.x },
            minY = vertices.minOf { it.y },
            maxX = vertices.maxOf { it.x },
            maxY = vertices.maxOf { it.y }
        )
    }

    fun normalizeLoop(loop: BoundaryLoop): BoundaryLoop {
        val compact = loop.vertices.fold(mutableListOf<Vec2>()) { acc, point ->
            if (acc.isEmpty() || acc.last().distanceTo(point) > 1e-12) acc.add(point)
            acc
        }.toMutableList()
        if (compact.size > 1 && compact.first().distanceTo(compact.last()) <= 1e-12) {
            compact.removeAt(compact.lastIndex)
        }
        require(compact.size >= 3) { "Boundary collapses below three distinct vertices" }
        require(abs(signedArea(compact)) > 1e-18) { "Boundary area is zero" }
        return BoundaryLoop(compact, loop.isHole)
    }
}

data class Bounds2(
    val minX: Double,
    val minY: Double,
    val maxX: Double,
    val maxY: Double
) {
    init {
        require(minX <= maxX && minY <= maxY)
    }
    fun contains(point: Vec2, tolerance: Double = 0.0): Boolean =
        point.x >= minX - tolerance && point.x <= maxX + tolerance &&
            point.y >= minY - tolerance && point.y <= maxY + tolerance
}
