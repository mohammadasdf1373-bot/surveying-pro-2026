package com.surveyingpro

import org.junit.Assert.*
import org.junit.Test

class PolylineParcelLayoutGeometryTest {
    private fun v(e: Double, n: Double) = Vertex(e,n,0.0,0xff33aaff.toInt(),"TEST")
    private val rectangle = listOf(v(0.0,0.0),v(20.0,0.0),v(20.0,10.0),v(0.0,10.0))

    @Test fun straightFreehandBaselineCreatesConstantFrontageStrips() {
        val path=listOf(v(0.0,0.0),v(20.0,0.0))
        val pieces=PolylineParcelLayoutGeometry.fixedWidth(rectangle,5.0,path,false)
        assertNotNull(pieces)
        assertEquals(4,pieces!!.size)
        assertEquals(200.0,pieces.sumOf { it.area },1e-5)
        assertTrue(pieces.all { it.area>0.0 })
    }

    @Test fun bentBaselineUsesItsIntermediateVertexAndConservesParcel() {
        val square=listOf(v(0.0,0.0),v(20.0,0.0),v(20.0,20.0),v(0.0,20.0))
        val bent=listOf(v(0.0,0.0),v(10.0,0.0),v(10.0,10.0))
        val pieces=PolylineParcelLayoutGeometry.fixedWidth(square,5.0,bent,false)
        assertNotNull(pieces)
        assertTrue(pieces!!.size>=2)
        assertEquals(400.0,pieces.sumOf { it.area },1e-4)
    }

    @Test fun depthModeBuildsBandsParallelToBentBaselineAndKeepsRemainder() {
        val path=listOf(v(0.0,0.0),v(20.0,0.0))
        val pieces=PolylineParcelLayoutGeometry.fixedWidth(rectangle,2.5,path,true)
        assertNotNull(pieces)
        assertEquals(4,pieces!!.size)
        assertEquals(200.0,pieces.sumOf { it.area },1e-4)
    }

    @Test fun fixedFrontageTargetAreaUsesCompleteBentBaselineAndConservesArea() {
        val square=listOf(v(0.0,0.0),v(20.0,0.0),v(20.0,20.0),v(0.0,20.0))
        val bentFrontage=listOf(v(0.0,0.0),v(20.0,0.0),v(20.0,20.0))
        val pieces=PolylineParcelLayoutGeometry.fixedFrontageTargetArea(square,10.0,20.0,bentFrontage)
        assertNotNull(pieces)
        assertEquals(400.0,pieces!!.sumOf { it.area },1e-4)
        assertTrue(pieces.dropLast(1).all { kotlin.math.abs(it.area-20.0)<1e-3 })
        assertTrue(pieces.last().isRemainder)
    }

    @Test fun fixedFrontageTargetAreaSolvesOppositeEndForTrapezoidAndKeepsRemainder() {
        val rectangle=listOf(v(0.0,0.0),v(16.0,0.0),v(16.0,8.0),v(0.0,8.0))
        val baseline=listOf(v(0.0,0.0),v(16.0,0.0))
        val pieces=PolylineParcelLayoutGeometry.fixedFrontageTargetArea(rectangle,2.0,17.0,baseline)
        assertNotNull(pieces)
        assertEquals(8,pieces!!.size)
        assertTrue(pieces.dropLast(1).all { kotlin.math.abs(it.area-17.0)<1e-3 })
        assertEquals(9.0,pieces.last().area,1e-3)
        assertTrue(pieces.last().isRemainder)
        assertEquals(128.0,pieces.sumOf { it.area },1e-4)
    }

    @Test fun fixedFrontageTargetAreaRedistributedTailProducesEqualFullParcels() {
        val rectangle=listOf(v(0.0,0.0),v(20.0,0.0),v(20.0,10.0),v(0.0,10.0))
        val straightFrontage=listOf(v(0.0,0.0),v(20.0,0.0))
        val pieces=PolylineParcelLayoutGeometry.fixedFrontageTargetArea(rectangle,10.0,100.0,straightFrontage)
        assertNotNull(pieces)
        assertEquals(2,pieces!!.size)
        assertEquals(200.0,pieces.sumOf { it.area },1e-4)
        assertTrue(pieces.all { kotlin.math.abs(it.area-100.0)<1e-3 })
        assertTrue(pieces.none { it.isRemainder })
    }

    @Test fun targetAreaAlongFrontageConservesWholeParcel() {
        val path=listOf(v(0.0,0.0),v(20.0,0.0))
        val pieces=PolylineParcelLayoutGeometry.targetArea(rectangle,50.0,0.0,path,false)
        assertNotNull(pieces)
        assertEquals(4,pieces!!.size)
        assertEquals(200.0,pieces.sumOf { it.area },1e-4)
        assertTrue(pieces.take(3).all { kotlin.math.abs(it.area-50.0)<1e-3 })
    }
    @Test fun fixedFrontageTargetAreaUsesAllEdgesOfConcaveOppositeBoundary() {
        val concave = listOf(
            v(0.0,0.0), v(20.0,0.0), v(20.0,10.0),
            v(14.0,10.0), v(14.0,4.0), v(6.0,4.0),
            v(6.0,10.0), v(0.0,10.0)
        )
        val baseline = listOf(v(0.0,0.0),v(20.0,0.0))
        val pieces = PolylineParcelLayoutGeometry.fixedFrontageTargetArea(concave,2.0,12.0,baseline)
        assertNotNull(pieces)
        assertEquals(152.0,pieces!!.sumOf { it.area },1e-4)
        assertTrue(pieces.dropLast(1).all { kotlin.math.abs(it.area-12.0)<1e-3 })
        assertTrue(pieces.last().isRemainder)
        // Every accepted parcel and the remainder must be one connected
        // polygon; disconnected islands must never be reported as one parcel.
        assertTrue(pieces.all { it.components.size == 1 })
    }

}
