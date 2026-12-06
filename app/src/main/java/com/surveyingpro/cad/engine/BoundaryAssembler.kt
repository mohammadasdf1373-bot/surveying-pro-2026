package com.surveyingpro.cad.engine

import kotlin.math.floor
import kotlin.math.hypot

data class BoundarySegment(val start: Vec2, val end: Vec2)
data class BoundaryAssemblyResult(
    val loops: List<BoundaryLoop>,
    val openChains: List<List<Vec2>>,
    val ambiguousJunctions: Int
)

/**
 * Joins survey/CAD linework into closed boundary loops.
 *
 * Endpoints are clustered using a drawing-unit tolerance. Only vertices with
 * exactly two incident unused edges are traversed automatically; branch nodes
 * are reported as ambiguous instead of silently producing the wrong parcel.
 */
object BoundaryAssembler {
    private data class Cell(val x: Long, val y: Long)
    private data class Edge(val a: Int, val b: Int)

    fun assemble(segments: List<BoundarySegment>, tolerance: Double): BoundaryAssemblyResult {
        require(tolerance > 0.0 && tolerance.isFinite())
        if (segments.isEmpty()) return BoundaryAssemblyResult(emptyList(), emptyList(), 0)

        val nodes = ArrayList<Vec2>()
        val buckets = HashMap<Cell, MutableList<Int>>()
        fun cell(p: Vec2) = Cell(floor(p.x / tolerance).toLong(), floor(p.y / tolerance).toLong())
        fun nodeFor(p: Vec2): Int {
            val c = cell(p)
            var best = -1
            var bestDistance = tolerance
            for (dx in -1L..1L) for (dy in -1L..1L) {
                for (candidate in buckets[Cell(c.x + dx, c.y + dy)].orEmpty()) {
                    val d = nodes[candidate].distanceTo(p)
                    if (d <= bestDistance) { best = candidate; bestDistance = d }
                }
            }
            if (best >= 0) return best
            val id = nodes.size
            nodes += p
            buckets.getOrPut(c) { ArrayList() }.add(id)
            return id
        }

        val edges = ArrayList<Edge>()
        for (segment in segments) {
            val a = nodeFor(segment.start)
            val b = nodeFor(segment.end)
            if (a != b && nodes[a].distanceTo(nodes[b]) > 1e-12) edges += Edge(a, b)
        }
        val adjacency = Array(nodes.size) { ArrayList<Int>() }
        edges.forEachIndexed { index, edge ->
            adjacency[edge.a] += index
            adjacency[edge.b] += index
        }
        val ambiguous = adjacency.count { it.size > 2 }
        val used = BooleanArray(edges.size)
        val loops = ArrayList<BoundaryLoop>()
        val open = ArrayList<List<Vec2>>()

        fun other(edgeIndex: Int, node: Int): Int {
            val e = edges[edgeIndex]
            return if (e.a == node) e.b else e.a
        }

        for (startEdge in edges.indices) {
            if (used[startEdge]) continue
            val first = edges[startEdge]
            val chain = ArrayList<Int>()
            chain += first.a
            var previous = first.a
            var current = first.b
            used[startEdge] = true
            chain += current
            var closed = false
            var guard = 0
            while (guard++ <= edges.size) {
                if (current == chain.first()) { closed = true; break }
                val candidates = adjacency[current].filter { !used[it] }
                if (candidates.size != 1) break
                val nextEdge = candidates.single()
                val next = other(nextEdge, current)
                // A branch is not resolved by arbitrary edge order.
                if (adjacency[current].size != 2) break
                used[nextEdge] = true
                previous = current
                current = next
                chain += current
            }
            if (closed && chain.size >= 4) {
                val vertices = chain.dropLast(1).map { nodes[it] }
                if (kotlin.math.abs(BoundaryGeometry.signedArea(vertices)) > tolerance * tolerance * 1e-6) {
                    loops += BoundaryLoop(vertices)
                }
            } else if (chain.size >= 2) {
                open += chain.distinct().map { nodes[it] }
            }
        }
        return BoundaryAssemblyResult(loops, open, ambiguous)
    }
}
