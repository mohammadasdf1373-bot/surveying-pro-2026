package com.surveyingpro.cad

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

data class HatchSegment(val x1: Double, val y1: Double, val x2: Double, val y2: Double)

/**
 * Generates AutoCAD-style HATCH definition lines against all boundary loops.
 * Supports multiple line families, base points, offset vectors and dash arrays.
 * Work and output are bounded so dense patterns cannot monopolize the render thread.
 */
object HatchPatternEngine {
    fun generate(
        loops: List<DoubleArray>,
        definitions: List<HatchPatternLine>,
        viewport: WorldRect,
        maxLinesPerDefinition: Int = 1200,
        maxSegments: Int = 120_000,
        maxWork: Long = 4_000_000L
    ): List<HatchSegment> {
        if (loops.isEmpty() || definitions.isEmpty()) return emptyList()
        val validLoops = loops.filter { it.size >= 6 && it.size % 2 == 0 }
        if (validLoops.isEmpty()) return emptyList()
        val result = ArrayList<HatchSegment>()
        var work = 0L

        val viewCorners = arrayOf(
            viewport.minX to viewport.minY, viewport.minX to viewport.maxY,
            viewport.maxX to viewport.minY, viewport.maxX to viewport.maxY
        )

        for (definition in definitions) {
            if (result.size >= maxSegments || work >= maxWork) break
            val angle = definition.angleRadians
            if (!angle.isFinite()) continue
            val dx = cos(angle)
            val dy = sin(angle)
            val nx = -dy
            val ny = dx
            val step = definition.offsetX * nx + definition.offsetY * ny
            if (!step.isFinite() || abs(step) < 1e-12) continue

            var minProjection = Double.POSITIVE_INFINITY
            var maxProjection = Double.NEGATIVE_INFINITY
            for (loop in validLoops) {
                var i = 0
                while (i + 1 < loop.size) {
                    val projection = (loop[i] - definition.baseX) * nx +
                        (loop[i + 1] - definition.baseY) * ny
                    minProjection = min(minProjection, projection)
                    maxProjection = max(maxProjection, projection)
                    i += 2
                }
            }
            var viewMin = Double.POSITIVE_INFINITY
            var viewMax = Double.NEGATIVE_INFINITY
            for (corner in viewCorners) {
                val projection = (corner.first - definition.baseX) * nx +
                    (corner.second - definition.baseY) * ny
                viewMin = min(viewMin, projection)
                viewMax = max(viewMax, projection)
            }
            minProjection = max(minProjection, viewMin)
            maxProjection = min(maxProjection, viewMax)
            if (maxProjection < minProjection) continue

            val a = min(minProjection / step, maxProjection / step)
            val b = max(minProjection / step, maxProjection / step)
            var first = floor(a).toLong() - 1L
            val last = ceil(b).toLong() + 1L
            if (last < first) continue
            val count = (last - first + 1L).coerceAtLeast(0L)
            val stride = ceil(count.toDouble() / maxLinesPerDefinition.coerceAtLeast(1)).toLong().coerceAtLeast(1L)
            val edgeCount = validLoops.sumOf { (it.size / 2).toLong() }
            val estimated = count.coerceAtLeast(0L) * edgeCount
            val workStride = if (estimated > maxWork - work && edgeCount > 0L)
                ceil(estimated.toDouble() / (maxWork - work).coerceAtLeast(1L)).toLong().coerceAtLeast(1L)
            else 1L
            val actualStride = max(stride, workStride)
            val intersections = ArrayList<Double>()

            while (first <= last && result.size < maxSegments && work < maxWork) {
                val lineBaseX = definition.baseX + definition.offsetX * first.toDouble()
                val lineBaseY = definition.baseY + definition.offsetY * first.toDouble()
                // Clip the segment along its direction as well as limiting the
                // perpendicular line family to the viewport above.
                var viewMinT = Double.POSITIVE_INFINITY
                var viewMaxT = Double.NEGATIVE_INFINITY
                for (corner in viewCorners) {
                    val t = (corner.first - lineBaseX) * dx + (corner.second - lineBaseY) * dy
                    viewMinT = min(viewMinT, t)
                    viewMaxT = max(viewMaxT, t)
                }
                intersections.clear()

                for (loop in validLoops) {
                    var j = loop.size - 2
                    var i = 0
                    while (i < loop.size) {
                        work++
                        if (work >= maxWork) break
                        val x1 = loop[j]
                        val y1 = loop[j + 1]
                        val x2 = loop[i]
                        val y2 = loop[i + 1]
                        val p1 = (x1 - lineBaseX) * nx + (y1 - lineBaseY) * ny
                        val p2 = (x2 - lineBaseX) * nx + (y2 - lineBaseY) * ny
                        if ((p1 <= 0.0 && p2 > 0.0) || (p2 <= 0.0 && p1 > 0.0)) {
                            val t = -p1 / (p2 - p1)
                            intersections.add((x1 + t * (x2 - x1) - lineBaseX) * dx +
                                (y1 + t * (y2 - y1) - lineBaseY) * dy)
                        }
                        j = i
                        i += 2
                    }
                }
                intersections.sort()
                var k = 0
                while (k + 1 < intersections.size && result.size < maxSegments) {
                    val start = max(intersections[k], viewMinT)
                    val end = min(intersections[k + 1], viewMaxT)
                    if (end - start > 1e-12) {
                        appendDashed(result, lineBaseX, lineBaseY, dx, dy, start, end,
                            definition.dashLengths, maxSegments)
                    }
                    k += 2
                }
                first += actualStride
            }
        }
        return result
    }

    private fun appendDashed(
        out: MutableList<HatchSegment>,
        bx: Double, by: Double, dx: Double, dy: Double,
        start: Double, end: Double, dashInput: List<Double>, maxSegments: Int
    ) {
        val dashes = dashInput.filter { it.isFinite() }
        val cycle = dashes.sumOf { abs(it) }
        if (dashes.isEmpty() || cycle <= 1e-12) {
            out.add(HatchSegment(bx + dx * start, by + dy * start, bx + dx * end, by + dy * end))
            return
        }
        var cursor = floor(start / cycle) * cycle
        var index = 0
        var guard = 0
        while (cursor < end && out.size < maxSegments && guard++ < 100_000) {
            val raw = dashes[index]
            val length = abs(raw)
            if (length <= 1e-12) {
                val dotLength = min(0.02, max(0.001, (end - start) * 0.001))
                if (cursor >= start && cursor < end) {
                    out.add(HatchSegment(bx + dx * cursor, by + dy * cursor,
                        bx + dx * min(end, cursor + dotLength), by + dy * min(end, cursor + dotLength)))
                }
                // A zero dash is a point mark; it consumes no pattern length.
            } else {
                val next = cursor + length
                if (raw > 0.0) {
                    val a = max(start, cursor)
                    val b = min(end, next)
                    if (b - a > 1e-12) {
                        out.add(HatchSegment(bx + dx * a, by + dy * a, bx + dx * b, by + dy * b))
                    }
                }
                cursor = next
            }
            index = (index + 1) % dashes.size
        }
    }
}
