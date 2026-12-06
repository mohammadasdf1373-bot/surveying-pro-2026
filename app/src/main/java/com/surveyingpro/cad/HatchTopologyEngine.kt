package com.surveyingpro.cad

import kotlin.math.abs
import kotlin.math.hypot

/**
 * Topology utilities for unordered HATCH edge fragments.
 * The algorithm joins either endpoint, reverses fragments when needed, rejects
 * open chains, and keeps every closed loop (outer boundaries and islands).
 */
object HatchTopologyEngine {
    fun stitch(fragments: List<List<Pair<Double, Double>>>, tolerance: Double = 1e-6): List<List<Pair<Double, Double>>> {
        val remaining = fragments.filter { it.size >= 2 }.map { it.toMutableList() }.toMutableList()
        val closed = ArrayList<List<Pair<Double, Double>>>()
        val tol = tolerance.coerceAtLeast(1e-12)
        fun same(a: Pair<Double,Double>, b: Pair<Double,Double>) = hypot(a.first-b.first,a.second-b.second) <= tol
        var outerGuard = 0
        while (remaining.isNotEmpty() && outerGuard++ < fragments.size + 1) {
            val chain = remaining.removeAt(0)
            var changed = true
            var guard = 0
            while (changed && guard++ < fragments.size * 3 + 8) {
                changed = false
                if (chain.size >= 3 && same(chain.first(), chain.last())) break
                var best = -1; var reverse = false; var bestDistance = Double.POSITIVE_INFINITY
                val tail = chain.last()
                remaining.forEachIndexed { i, candidate ->
                    val d0 = hypot(tail.first-candidate.first().first, tail.second-candidate.first().second)
                    val d1 = hypot(tail.first-candidate.last().first, tail.second-candidate.last().second)
                    if (d0 <= tol && d0 < bestDistance) { best=i; reverse=false; bestDistance=d0 }
                    if (d1 <= tol && d1 < bestDistance) { best=i; reverse=true; bestDistance=d1 }
                }
                if (best >= 0) {
                    val next=remaining.removeAt(best)
                    if (reverse) next.reverse()
                    for (i in 1 until next.size) chain.add(next[i])
                    changed=true
                    continue
                }
                best=-1; reverse=false; bestDistance=Double.POSITIVE_INFINITY
                val head=chain.first()
                remaining.forEachIndexed { i, candidate ->
                    val d0=hypot(head.first-candidate.first().first,head.second-candidate.first().second)
                    val d1=hypot(head.first-candidate.last().first,head.second-candidate.last().second)
                    if (d1<=tol && d1<bestDistance) { best=i; reverse=false; bestDistance=d1 }
                    if (d0<=tol && d0<bestDistance) { best=i; reverse=true; bestDistance=d0 }
                }
                if(best>=0) {
                    val next=remaining.removeAt(best)
                    if(reverse) next.reverse()
                    for(i in next.lastIndex-1 downTo 0) chain.add(0,next[i])
                    changed=true
                }
            }
            if(chain.size>=3 && same(chain.first(),chain.last())) {
                chain[chain.lastIndex]=chain.first()
                closed.add(chain.toList())
            }
        }
        return closed.sortedByDescending { abs(signedArea(it)) }
    }

    fun signedArea(loop: List<Pair<Double,Double>>): Double {
        if(loop.size<3) return 0.0
        var area=0.0
        for(i in 0 until loop.lastIndex) {
            val a=loop[i]; val b=loop[i+1]
            area += a.first*b.second-b.first*a.second
        }
        return area/2.0
    }

    fun contains(loop: List<Pair<Double,Double>>, point: Pair<Double,Double>): Boolean {
        if(loop.size<3) return false
        var inside=false
        var j=loop.lastIndex
        for(i in loop.indices) {
            val a=loop[i]; val b=loop[j]
            if((a.second>point.second)!=(b.second>point.second)) {
                val x=(b.first-a.first)*(point.second-a.second)/(b.second-a.second)+a.first
                if(point.first<x) inside=!inside
            }
            j=i
        }
        return inside
    }

    /** Even/odd nesting depth: even=outer/island, odd=hole. */
    fun nestingDepths(loops: List<List<Pair<Double,Double>>>): List<Int> =
        loops.mapIndexed { i, loop ->
            val probe=loop.firstOrNull() ?: return@mapIndexed 0
            loops.indices.count { j -> j!=i && abs(signedArea(loops[j]))>abs(signedArea(loop)) && contains(loops[j],probe) }
        }
}
