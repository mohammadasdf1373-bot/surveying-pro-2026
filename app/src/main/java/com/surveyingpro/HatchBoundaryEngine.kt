package com.surveyingpro

import kotlin.math.hypot

/**
 * Reassembles unordered DXF HATCH edge fragments into closed boundary loops.
 * Fragments may be supplied in either direction; tiny endpoint gaps are snapped
 * together without changing the original drawing coordinates beyond tolerance.
 */
object HatchBoundaryEngine {
    fun stitch(
        fragments: List<List<Vertex>>,
        tolerance: Double = 1e-6
    ): List<List<Vertex>> {
        val remaining = fragments.filter { it.size >= 2 }.map { it.toMutableList() }.toMutableList()
        val result = mutableListOf<List<Vertex>>()
        val tol = tolerance.coerceAtLeast(1e-10)

        fun distance(a: Vertex, b: Vertex): Double = hypot(a.e - b.e, a.n - b.n)
        fun same(a: Vertex, b: Vertex) = distance(a, b) <= tol

        while (remaining.isNotEmpty()) {
            val chain = remaining.removeAt(0)
            var changed = true
            var guard = 0
            while (changed && guard++ <= fragments.size + 2) {
                changed = false
                val end = chain.last()
                if (chain.size > 2 && same(end, chain.first())) break

                var bestIndex = -1
                var bestReverse = false
                var bestDistance = Double.POSITIVE_INFINITY
                for (i in remaining.indices) {
                    val candidate = remaining[i]
                    val dStart = distance(end, candidate.first())
                    val dEnd = distance(end, candidate.last())
                    if (dStart <= tol && dStart < bestDistance) {
                        bestIndex = i; bestReverse = false; bestDistance = dStart
                    }
                    if (dEnd <= tol && dEnd < bestDistance) {
                        bestIndex = i; bestReverse = true; bestDistance = dEnd
                    }
                }
                if (bestIndex >= 0) {
                    val next = remaining.removeAt(bestIndex)
                    if (bestReverse) next.reverse()
                    for (j in 1 until next.size) chain.add(next[j])
                    changed = true
                }
            }

            if (chain.size >= 3) {
                if (!same(chain.first(), chain.last())) {
                    // Accept only genuinely closed paths; an open fragment chain
                    // must not be converted into a fabricated straight boundary.
                    continue
                }
                chain[chain.lastIndex] = chain.first()
                result.add(chain.toList())
            }
        }
        return result
    }
}
