package com.surveyingpro

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Geometry helpers for parcel splitting.
 * Coordinates are drawing units (metres in SurveyingPro).
 *
 * A band is returned only when its clipping boundaries produce one
 * connected cross-section. Ambiguous/disconnected concave cases are rejected
 * rather than silently producing a false parcel.
 */
internal object SplitGeometry {
    data class Piece(
        val vertices: List<Vertex>,
        val area: Double,
        val length: Double,
        val isRemainder: Boolean = false
    )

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

    private fun orient(a: Vertex, b: Vertex, c: Vertex): Double =
        (b.e - a.e) * (c.n - a.n) - (b.n - a.n) * (c.e - a.e)

    private fun onSegment(a: Vertex, b: Vertex, p: Vertex): Boolean =
        p.e >= min(a.e, b.e) - EPS && p.e <= max(a.e, b.e) + EPS &&
        p.n >= min(a.n, b.n) - EPS && p.n <= max(a.n, b.n) + EPS

    private fun segmentsIntersect(a: Vertex, b: Vertex, c: Vertex, d: Vertex): Boolean {
        val o1 = orient(a, b, c); val o2 = orient(a, b, d)
        val o3 = orient(c, d, a); val o4 = orient(c, d, b)
        if (((o1 > EPS && o2 < -EPS) || (o1 < -EPS && o2 > EPS)) &&
            ((o3 > EPS && o4 < -EPS) || (o3 < -EPS && o4 > EPS))) return true
        return (abs(o1) <= EPS && onSegment(a, b, c)) ||
            (abs(o2) <= EPS && onSegment(a, b, d)) ||
            (abs(o3) <= EPS && onSegment(c, d, a)) ||
            (abs(o4) <= EPS && onSegment(c, d, b))
    }

    /** Reject self-crossing or degenerate boundaries before any parcel is created. */
    private fun isSimple(poly: List<Vertex>): Boolean {
        if (poly.size < 3 || area(poly) <= EPS) return false
        for (i in poly.indices) {
            val a = poly[i]; val b = poly[(i + 1) % poly.size]
            if (hypot(b.e - a.e, b.n - a.n) <= EPS) return false
            for (j in i + 1 until poly.size) {
                if (j == i || j == (i + 1) % poly.size || (j + 1) % poly.size == i) continue
                val c = poly[j]; val d = poly[(j + 1) % poly.size]
                if (segmentsIntersect(a, b, c, d)) return false
            }
        }
        return true
    }

    private fun crossingCount(poly: List<Vertex>, nx: Double, ny: Double, limit: Double): Int {
        var count = 0
        for (i in poly.indices) {
            val a = poly[i]; val b = poly[(i + 1) % poly.size]
            val va = a.e * nx + a.n * ny
            val vb = b.e * nx + b.n * ny
            // Half-open rule counts a vertex on the scanline exactly once.
            if ((va <= limit && vb > limit) || (vb <= limit && va > limit)) count++
        }
        return count
    }

    private fun safeCut(poly: List<Vertex>, nx: Double, ny: Double, limit: Double): Boolean =
        crossingCount(poly, nx, ny, limit) <= 2

    private fun clip(poly: List<Vertex>, nx: Double, ny: Double, limit: Double, keepGreater: Boolean): List<Vertex> {
        if (poly.isEmpty()) return emptyList()
        fun value(p: Vertex) = p.e * nx + p.n * ny - limit
        fun inside(v: Double) = if (keepGreater) v >= -EPS else v <= EPS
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

    private fun band(poly: List<Vertex>, nx: Double, ny: Double, low: Double, high: Double): List<Vertex> =
        clip(clip(poly, nx, ny, low, true), nx, ny, high, false)

    private fun prepare(polyInput: List<Vertex>, axisE: Double, axisN: Double): Triple<List<Vertex>, Double, Double>? {
        val poly = clean(polyInput)
        if (!isSimple(poly)) return null
        val axisLen = hypot(axisE, axisN)
        if (!axisLen.isFinite() || axisLen <= EPS) return null
        val nx = -axisN / axisLen
        val ny = axisE / axisLen
        return Triple(poly, nx, ny)
    }

    private fun verify(poly: List<Vertex>, pieces: List<Piece>): Boolean {
        if (pieces.size < 2 || pieces.any { it.vertices.size < 3 || it.area <= EPS }) return false
        val sum = pieces.sumOf { it.area }
        return abs(sum - area(poly)) <= max(1e-5, area(poly) * 1e-6)
    }

    /** Equal-area parallel bands; only unambiguous single-component cuts are accepted. */
    fun equalArea(polyInput: List<Vertex>, count: Int, axisE: Double, axisN: Double): List<Piece>? {
        if (count !in 2..500) return null
        val prepared = prepare(polyInput, axisE, axisN) ?: return null
        val poly = prepared.first; val nx = prepared.second; val ny = prepared.third
        val (lo, hi) = projectionRange(poly, nx, ny)
        if (hi - lo <= EPS) return null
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
                if (!safeCut(poly, nx, ny, mid)) return null
                val part = band(poly, nx, ny, lo, mid)
                if (area(part) < wanted) left = mid else right = mid
            }
            val cut = (left + right) * 0.5
            if (cut - previous <= EPS || !safeCut(poly, nx, ny, cut)) return null
            cuts.add(cut)
            previous = cut
        }
        cuts.add(hi)
        val pieces = (0 until count).map { i ->
            val p = band(poly, nx, ny, cuts[i], cuts[i + 1])
            if (p.size < 3 || area(p) <= EPS) return null
            Piece(p, area(p), perimeter(p))
        }
        return if (verify(poly, pieces)) pieces else null
    }

    /** Fixed-width parallel strips. The final short strip is explicitly marked as remainder. */
    fun fixedWidth(polyInput: List<Vertex>, width: Double, axisE: Double, axisN: Double): List<Piece>? {
        if (!width.isFinite() || width <= 0.0) return null
        val prepared = prepare(polyInput, axisE, axisN) ?: return null
        val poly = prepared.first; val nx = prepared.second; val ny = prepared.third
        val (lo, hi) = projectionRange(poly, nx, ny)
        if (hi - lo <= EPS) return null
        val count = ceil((hi - lo) / width).toInt().coerceIn(1, 500)
        if (count < 2) return null
        val pieces = ArrayList<Piece>()
        for (i in 0 until count) {
            val low = lo + i * width
            val high = min(hi, lo + (i + 1) * width)
            if (i > 0 && !safeCut(poly, nx, ny, low)) return null
            if (i < count - 1 && !safeCut(poly, nx, ny, high)) return null
            val p = band(poly, nx, ny, low, high)
            if (p.size >= 3 && area(p) > EPS) {
                pieces.add(Piece(p, area(p), perimeter(p), isRemainder = (high - low) < width - 1e-7))
            }
        }
        return if (verify(poly, pieces)) pieces else null
    }

    /**
     * Makes target-area parcels along the selected azimuth. Any final smaller
     * parcel is flagged as a remainder so the UI can ask how to handle it.
     */
    fun targetArea(
        polyInput: List<Vertex>,
        targetArea: Double,
        minimumWidth: Double,
        axisE: Double,
        axisN: Double
    ): List<Piece>? {
        if (!targetArea.isFinite() || targetArea <= EPS || !minimumWidth.isFinite() || minimumWidth < 0.0) return null
        val prepared = prepare(polyInput, axisE, axisN) ?: return null
        val poly = prepared.first; val nx = prepared.second; val ny = prepared.third
        val (lo, hi) = projectionRange(poly, nx, ny)
        val total = area(poly)
        if (hi - lo <= EPS || total <= targetArea + EPS) return null
        val pieces = ArrayList<Piece>()
        var previous = lo
        var remaining = total
        while (remaining > targetArea + max(1e-6, targetArea * 1e-7) && pieces.size < 499) {
            var left = previous
            var right = hi
            repeat(64) {
                val mid = (left + right) * 0.5
                if (!safeCut(poly, nx, ny, mid)) return null
                val candidate = band(poly, nx, ny, previous, mid)
                if (area(candidate) < targetArea) left = mid else right = mid
            }
            val cut = (left + right) * 0.5
            if (cut - previous <= EPS || (minimumWidth > 0.0 && cut - previous + 1e-7 < minimumWidth) ||
                !safeCut(poly, nx, ny, cut)) return null
            val p = band(poly, nx, ny, previous, cut)
            val a = area(p)
            if (p.size < 3 || a <= EPS) return null
            pieces.add(Piece(p, a, perimeter(p)))
            previous = cut
            remaining = total - pieces.sumOf { it.area }
        }
        val tail = band(poly, nx, ny, previous, hi)
        val tailArea = area(tail)
        if (tail.size >= 3 && tailArea > EPS) {
            val tailWidth = hi - previous
            if (minimumWidth > 0.0 && tailWidth + 1e-7 < minimumWidth) return null
            pieces.add(Piece(tail, tailArea, perimeter(tail), isRemainder = tailArea < targetArea - max(1e-5, targetArea * 1e-5)))
        }
        return if (verify(poly, pieces)) pieces else null
    }

    private const val EPS = 1e-9
}
