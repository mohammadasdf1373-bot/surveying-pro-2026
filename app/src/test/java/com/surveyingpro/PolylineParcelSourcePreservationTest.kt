package com.surveyingpro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class PolylineParcelSourcePreservationTest {
    @Test fun generatingParcelsDoesNotAlterSourceBoundaryOrBaseline() {
        val style=0xff33aaff.toInt()
        fun v(e:Double,n:Double)=Vertex(e,n,0.0,style,"TEST")
        val boundary=listOf(v(0.0,0.0),v(20.0,0.0),v(20.0,20.0),v(0.0,20.0))
        val baseline=listOf(v(0.0,0.0),v(10.0,0.0),v(10.0,10.0))
        val originalBoundary=boundary.toList()
        val originalBaseline=baseline.toList()
        val pieces=PolylineParcelLayoutGeometry.fixedWidth(boundary,5.0,baseline,false)
        assertNotNull(pieces)
        assertEquals(originalBoundary,boundary)
        assertEquals(originalBaseline,baseline)
        assertEquals(400.0,pieces!!.sumOf { it.area },1e-4)
    }
}
