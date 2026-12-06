package com.surveyingpro

import kotlin.math.hypot

/**
 * Reassembles unordered DXF HATCH edge fragments into closed boundary loops.
 * Fragments may be supplied in either direction and are joined at either end.
 */
object HatchBoundaryEngine {
    fun stitch(fragments: List<List<Vertex>>, tolerance: Double = 1e-6): List<List<Vertex>> {
        val remaining = fragments.filter { it.size >= 2 }.map { it.toMutableList() }.toMutableList()
        val result = mutableListOf<List<Vertex>>()
        val tol = tolerance.coerceAtLeast(1e-10)
        fun distance(a: Vertex, b: Vertex) = hypot(a.e - b.e, a.n - b.n)
        fun same(a: Vertex, b: Vertex) = distance(a, b) <= tol

        while (remaining.isNotEmpty()) {
            val chain = remaining.removeAt(0)
            var changed = true
            var guard = 0
            while (changed && guard++ <= fragments.size * 2 + 4) {
                changed = false
                if (chain.size > 2 && same(chain.first(), chain.last())) break

                // Extend the tail.
                val tail = chain.last()
                var best = -1
                var reverse = false
                var bestDistance = Double.POSITIVE_INFINITY
                for (i in remaining.indices) {
                    val candidate = remaining[i]
                    val a = distance(tail, candidate.first())
                    val b = distance(tail, candidate.last())
                    if (a <= tol && a < bestDistance) { best=i; reverse=false; bestDistance=a }
                    if (b <= tol && b < bestDistance) { best=i; reverse=true; bestDistance=b }
                }
                if (best >= 0) {
                    val next = remaining.removeAt(best)
                    if (reverse) next.reverse()
                    for (i in 1 until next.size) chain.add(next[i])
                    changed = true
                    continue
                }

                // Also extend the head; input edge order is not significant.
                val head = chain.first()
                best = -1
                reverse = false
                bestDistance = Double.POSITIVE_INFINITY
                for (i in remaining.indices) {
                    val candidate = remaining[i]
                    val a = distance(head, candidate.first())
                    val b = distance(head, candidate.last())
                    if (b <= tol && b < bestDistance) { best=i; reverse=false; bestDistance=b }
                    if (a <= tol && a < bestDistance) { best=i; reverse=true; bestDistance=a }
                }
                if (best >= 0) {
                    val next = remaining.removeAt(best)
                    if (reverse) next.reverse()
                    for (i in next.lastIndex - 1 downTo 0) chain.add(0, next[i])
                    changed = true
                }
            }

            if (chain.size >= 3 && same(chain.first(), chain.last())) {
                chain[chain.lastIndex] = chain.first()
                result.add(chain.toList())
            }
        }
        return result
    }
}
