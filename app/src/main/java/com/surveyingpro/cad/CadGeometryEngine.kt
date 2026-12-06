package com.surveyingpro.cad

import kotlin.math.*

/** Pure double-precision geometry shared by DXF decoding and interactive CAD tools. */
object CadGeometryEngine {
    fun polyline(points: List<Pair<Double, Double>>, closed: Boolean = false): DoubleArray {
        val usable = points.filter { it.first.isFinite() && it.second.isFinite() }
        val normalized = if (closed && usable.size > 2 && usable.first() != usable.last()) usable + usable.first() else usable
        return DoubleArray(normalized.size * 2).also { out ->
            normalized.forEachIndexed { i, p -> out[i * 2] = p.first; out[i * 2 + 1] = p.second }
        }
    }

    /** Expand DXF LWPOLYLINE bulge values into sampled circular segments. */
    fun polylineWithBulges(vertices: List<Triple<Double, Double, Double>>, closed: Boolean = false, maxStepDegrees: Double = 4.0): DoubleArray {
        val pts = vertices.filter { it.first.isFinite() && it.second.isFinite() && it.third.isFinite() }
        if (pts.size < 2) return polyline(pts.map { it.first to it.second }, closed)
        val out = ArrayList<Pair<Double, Double>>()
        val segmentCount = if (closed) pts.size else pts.size - 1
        val maxStep = maxStepDegrees.coerceIn(0.25, 30.0)
        for (i in 0 until segmentCount) {
            val a = pts[i]
            val b = pts[(i + 1) % pts.size]
            if (out.isEmpty()) out.add(a.first to a.second)
            val bulge = a.third
            val dx = b.first - a.first
            val dy = b.second - a.second
            val chord = hypot(dx, dy)
            if (abs(bulge) > 1e-12 && chord > 1e-12) {
                val sweep = 4.0 * atan(bulge)
                val offset = chord * (1.0 - bulge * bulge) / (4.0 * bulge)
                val cx = (a.first + b.first) / 2.0 - dy / chord * offset
                val cy = (a.second + b.second) / 2.0 + dx / chord * offset
                val radius = hypot(a.first - cx, a.second - cy)
                val start = atan2(a.second - cy, a.first - cx)
                val steps = ceil(abs(Math.toDegrees(sweep)) / maxStep).toInt().coerceIn(1, 4096)
                for (step in 1..steps) {
                    val angle = start + sweep * step / steps
                    val point = (cx + radius * cos(angle)) to (cy + radius * sin(angle))
                    if (step < steps || !closed || i < segmentCount - 1) out.add(point)
                }
            } else if (!closed || i < segmentCount - 1) {
                out.add(b.first to b.second)
            }
        }
        if (!closed && out.lastOrNull() != (pts.last().first to pts.last().second)) out.add(pts.last().first to pts.last().second)
        return polyline(out, closed)
    }

    fun circle(cx: Double, cy: Double, radius: Double, segments: Int = 96): DoubleArray {
        require(cx.isFinite() && cy.isFinite() && radius.isFinite() && radius > 0.0)
        val count = segments.coerceIn(12, 4096)
        return DoubleArray((count + 1) * 2).also { out ->
            for (i in 0..count) {
                val a = 2.0 * PI * i / count
                out[i * 2] = cx + radius * cos(a)
                out[i * 2 + 1] = cy + radius * sin(a)
            }
        }
    }

    /** Angles are degrees; positive sweep is counter-clockwise. */
    fun arc(cx: Double, cy: Double, radius: Double, startDegrees: Double, endDegrees: Double,
            counterClockwise: Boolean = true, maxStepDegrees: Double = 4.0): DoubleArray {
        require(cx.isFinite() && cy.isFinite() && radius.isFinite() && radius > 0.0)
        require(startDegrees.isFinite() && endDegrees.isFinite())
        val rawSweep = if (counterClockwise) endDegrees - startDegrees else startDegrees - endDegrees
        var sweep = if (abs(rawSweep) >= 360.0 - 1e-9) 360.0 else rawSweep
        if (abs(sweep) < 1e-9) sweep = 360.0
        while (sweep < 0.0) sweep += 360.0
        while (sweep >= 360.0 && rawSweep.absoluteValue < 360.0 - 1e-9) sweep -= 360.0
        if (!counterClockwise) sweep = -sweep
        val count = ceil(abs(sweep) / maxStepDegrees.coerceIn(0.25, 30.0)).toInt().coerceIn(2, 4096)
        return DoubleArray((count + 1) * 2).also { out ->
            for (i in 0..count) {
                val a = Math.toRadians(startDegrees + sweep * i / count)
                out[i * 2] = cx + radius * cos(a)
                out[i * 2 + 1] = cy + radius * sin(a)
            }
        }
    }

    fun distance(a: Pair<Double, Double>, b: Pair<Double, Double>): Double =
        hypot(b.first - a.first, b.second - a.second)

    /** Included angle at vertex, normalized to 0..180 degrees. */
    fun angleDegrees(a: Pair<Double, Double>, vertex: Pair<Double, Double>, c: Pair<Double, Double>): Double {
        val ax = a.first - vertex.first; val ay = a.second - vertex.second
        val cx = c.first - vertex.first; val cy = c.second - vertex.second
        val denominator = hypot(ax, ay) * hypot(cx, cy)
        if (denominator <= 1e-15) return Double.NaN
        val cosine = ((ax * cx + ay * cy) / denominator).coerceIn(-1.0, 1.0)
        return Math.toDegrees(acos(cosine))
    }

    fun angleArc(vertex: Pair<Double, Double>, a: Pair<Double, Double>, c: Pair<Double, Double>,
                 radius: Double, segments: Int = 32): DoubleArray {
        val start = Math.toDegrees(atan2(a.second - vertex.second, a.first - vertex.first))
        val end = Math.toDegrees(atan2(c.second - vertex.second, c.first - vertex.first))
        var sweep = (end - start + 540.0) % 360.0 - 180.0
        val count = segments.coerceIn(8, 256)
        return DoubleArray((count + 1) * 2).also { out ->
            for (i in 0..count) {
                val angle = Math.toRadians(start + sweep * i / count)
                out[i * 2] = vertex.first + radius * cos(angle)
                out[i * 2 + 1] = vertex.second + radius * sin(angle)
            }
        }
    }

    /** Catmull-Rom sampling for fit-point/control-point fallback curves. */
    fun sampleSpline(points: List<Pair<Double, Double>>, samplesPerSpan: Int = 12): List<Pair<Double, Double>> {
        if (points.size < 3) return points
        val steps = samplesPerSpan.coerceIn(2, 64)
        val out = ArrayList<Pair<Double, Double>>((points.size - 1) * steps + 1)
        for (i in 0 until points.lastIndex) {
            val p0 = points[(i - 1).coerceAtLeast(0)]
            val p1 = points[i]
            val p2 = points[i + 1]
            val p3 = points[(i + 2).coerceAtMost(points.lastIndex)]
            for (j in 0 until steps) {
                val t = j.toDouble() / steps; val t2 = t * t; val t3 = t2 * t
                fun cat(a: Double, b: Double, c: Double, d: Double) =
                    0.5 * (2*b + (-a+c)*t + (2*a-5*b+4*c-d)*t2 + (-a+3*b-3*c+d)*t3)
                out.add(cat(p0.first,p1.first,p2.first,p3.first) to cat(p0.second,p1.second,p2.second,p3.second))
            }
        }
        out.add(points.last())
        return out
    }

    fun lineIntersection(a: Pair<Double, Double>, b: Pair<Double, Double>,
                         c: Pair<Double, Double>, d: Pair<Double, Double>): Pair<Double, Double>? {
        val rx=b.first-a.first; val ry=b.second-a.second
        val sx=d.first-c.first; val sy=d.second-c.second
        val den=rx*sy-ry*sx
        if (abs(den)<1e-12) return null
        val t=((c.first-a.first)*sy-(c.second-a.second)*sx)/den
        val u=((c.first-a.first)*ry-(c.second-a.second)*rx)/den
        if (t !in 0.0..1.0 || u !in 0.0..1.0) return null
        return (a.first+t*rx) to (a.second+t*ry)
    }
}
