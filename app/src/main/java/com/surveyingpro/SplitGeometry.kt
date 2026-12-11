package com.surveyingpro

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Geometry helpers for the parcel split command.
 * Coordinates are drawing units (metres in SurveyingPro).
 */
internal object SplitGeometry {
    data class Piece(val vertices: List<Vertex>, val area: Double, val length: Double)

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
            val a = poly[i]; val b = poly[(i + 1) % poly.size]
            hypot(b.e - a.e, b.n - a.n)
        }
    }

    private fun clean(poly: List<Vertex>): List<Vertex> {
        val out = ArrayList<Vertex>()
        poly.forEach { p ->
            if (p.e.isFinite() && p.n.isFinite() &&
                (out.isEmpty() || hypot(p.e - out.last().e, p.n - out.last().n) > 1e-8)) out.add(p)
        }
        if (out.size > 1 && hypot(out.first().e - out.last().e, out.first().n - out.last().n) < 1e-8) out.removeAt(out.lastIndex)
        return out
    }

    private fun clip(poly: List<Vertex>, nx: Double, ny: Double, limit: Double, keepGreater: Boolean): List<Vertex> {
        if (poly.isEmpty()) return emptyList()
        fun value(p: Vertex) = p.e * nx + p.n * ny - limit
        fun inside(v: Double) = if (keepGreater) v >= -1e-8 else v <= 1e-8
        val out = ArrayList<Vertex>()
        var a = poly.last()
        var va = value(a)
        for (b in poly) {
            val vb = value(b)
            val ia = inside(va); val ib = inside(vb)
            if (ia != ib) {
                val den = va - vb
                if (abs(den) > 1e-14) {
                    val t = (va / den).coerceIn(0.0, 1.0)
                    out.add(Vertex(a.e + (b.e - a.e) * t, a.n + (b.n - a.n) * t,
                        a.h + (b.h - a.h) * t, a.color, a.layer))
                }
            }
            if (ib) out.add(b)
            a = b; va = vb
        }
        return clean(out)
    }

    private fun projectionRange(poly: List<Vertex>, nx: Double, ny: Double): Pair<Double, Double> {
        val values = poly.map { it.e * nx + it.n * ny }
        return values.minOrNull()!! to values.maxOrNull()!!
    }

    private fun band(poly: List<Vertex>, nx: Double, ny: Double, low: Double, high: Double): List<Vertex> {
        return clip(clip(poly, nx, ny, low, true), nx, ny, high, false)
    }

    /**
     * Divides a simple closed polygon into approximately equal-area parallel bands.
     * Rejects degenerate outputs and verifies area conservation before returning.
     */
    fun equalArea(polyInput: List<Vertex>, count: Int, axisE: Double, axisN: Double): List<Piece>? {
        val poly = clean(polyInput)
        if (poly.size < 3 || count < 2 || area(poly) <= 1e-8) return null
        val axisLen = hypot(axisE, axisN)
        if (axisLen <= 1e-10) return null
        val nx = -axisN / axisLen
        val ny = axisE / axisLen
        val (lo, hi) = projectionRange(poly, nx, ny)
        if (hi - lo <= 1e-8) return null
        val target = area(poly) / count
        val cuts = ArrayList<Double>()
        cuts.add(lo)
        var previous = lo
        for (i in 1 until count) {
            val wanted = target * i
            var left = previous
            var right = hi
            repeat(64) {
                val mid = (left + right) * 0.5
                val part = band(poly, nx, ny, lo, mid)
                if (area(part) < wanted) left = mid else right = mid
            }
            val cut = (left + right) * 0.5
            if (cut - previous <= 1e-8) return null
            cuts.add(cut)
            previous = cut
        }
        cuts.add(hi)
        val pieces = (0 until count).map { i ->
            val p = band(poly, nx, ny, cuts[i], cuts[i + 1])
            if (p.size < 3 || area(p) <= 1e-8) return null
            Piece(p, area(p), perimeter(p))
        }
        val sum = pieces.sumOf { it.area }
        if (abs(sum - area(poly)) > max(1e-5, area(poly) * 1e-5)) return null
        return pieces
    }

    /** Fixed-width parallel strips; the final strip may be a remainder. */
    fun fixedWidth(polyInput: List<Vertex>, width: Double, axisE: Double, axisN: Double): List<Piece>? {
        val poly = clean(polyInput)
        if (poly.size < 3 || width <= 0.0 || area(poly) <= 1e-8) return null
        val len = hypot(axisE, axisN)
        if (len <= 1e-10) return null
        val nx = -axisN / len; val ny = axisE / len
        val (lo, hi) = projectionRange(poly, nx, ny)
        if (hi - lo <= 1e-8) return null
        val count = kotlin.math.ceil((hi - lo) / width).toInt().coerceIn(1, 1000)
        val pieces = ArrayList<Piece>()
        for (i in 0 until count) {
            val p = band(poly, nx, ny, lo + i * width, min(hi, lo + (i + 1) * width))
            if (p.size >= 3 && area(p) > 1e-8) pieces.add(Piece(p, area(p), perimeter(p)))
        }
        if (pieces.isEmpty()) return null
        val sum = pieces.sumOf { it.area }
        if (abs(sum - area(poly)) > max(1e-5, area(poly) * 1e-5)) return null
        return pieces
    }
}
