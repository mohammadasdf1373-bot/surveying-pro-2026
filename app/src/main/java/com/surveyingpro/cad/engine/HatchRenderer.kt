package com.surveyingpro.cad.engine

import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

data class HatchSegment(val start: Vec2, val end: Vec2, val patternLineIndex: Int)

object HatchRenderer {
    /**
     * Clips parallel hatch strokes against the even-odd fill of all boundary loops.
     * Returned coordinates remain in drawing units. Dash styling is retained as
     * pattern metadata for the renderer; this method clips the base stroke geometry.
     */
    fun generateSegments(
        definition: HatchDefinition,
        maxSegments: Int = 200_000
    ): List<HatchSegment> {
        require(maxSegments > 0)
        if (definition.solid) return emptyList()
        val loops = definition.boundaryLoops.map { BoundaryGeometry.normalizeLoop(it) }
        val all = loops.flatMap { it.vertices }
        val bounds = BoundaryGeometry.bounds(all) ?: return emptyList()
        val diagonal = hypot(bounds.maxX - bounds.minX, bounds.maxY - bounds.minY)
        if (diagonal == 0.0) return emptyList()

        val output = ArrayList<HatchSegment>()
        definition.patternLines.forEachIndexed { index, line ->
            val angle = line.angleRadians + definition.patternAngleRadians
            val direction = Vec2(cos(angle), sin(angle))
            val normal = Vec2(-direction.y, direction.x)
            val spacingVector = line.delta * definition.patternScale
            val spacing = kotlin.math.abs(spacingVector.x * normal.x + spacingVector.y * normal.y)
            if (spacing <= 1e-12) return@forEachIndexed

            val projections = all.map { it.x * normal.x + it.y * normal.y }
            val originProjection = line.origin.x * normal.x + line.origin.y * normal.y
            val low = projections.minOrNull() ?: return@forEachIndexed
            val high = projections.maxOrNull() ?: return@forEachIndexed
            val first = floor((low - originProjection) / spacing).toInt() - 1
            val last = kotlin.math.ceil((high - originProjection) / spacing).toInt() + 1
            val base = line.origin
            for (step in first..last) {
                val offset = originProjection + step * spacing
                val shift = offset - (base.x * normal.x + base.y * normal.y)
                val anchor = base + normal * shift
                val intersections = mutableListOf<Double>()
                loops.forEach { loop ->
                    val vertices = loop.vertices
                    for (i in vertices.indices) {
                        val a = vertices[i]
                        val b = vertices[(i + 1) % vertices.size]
                        val da = (a.x - anchor.x) * normal.x + (a.y - anchor.y) * normal.y
                        val db = (b.x - anchor.x) * normal.x + (b.y - anchor.y) * normal.y
                        if ((da <= 0.0 && db > 0.0) || (db <= 0.0 && da > 0.0)) {
                            val t = da / (da - db)
                            val p = a + (b - a) * t
                            intersections += (p.x - anchor.x) * direction.x +
                                (p.y - anchor.y) * direction.y
                        }
                    }
                }
                intersections.sort()
                var i = 0
                while (i + 1 < intersections.size) {
                    val t0 = intersections[i]
                    val t1 = intersections[i + 1]
                    if (t1 - t0 > 1e-10) {
                        val mid = anchor + direction * ((t0 + t1) * 0.5)
                        val inside = loops.count { BoundaryGeometry.contains(mid, it.vertices) } % 2 == 1
                        if (inside) {
                            output += HatchSegment(anchor + direction * t0, anchor + direction * t1, index)
                            require(output.size <= maxSegments) {
                                "Hatch exceeds safety limit of $maxSegments segments"
                            }
                        }
                    }
                    i += 2
                }
            }
        }
        return output
    }
}
