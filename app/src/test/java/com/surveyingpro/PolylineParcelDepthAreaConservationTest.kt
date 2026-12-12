package com.surveyingpro

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertEquals
import org.junit.Test

class PolylineParcelDepthAreaConservationTest {
    @Test fun depthTargetAreaProducesAreaControlledBands() {
        val style=0xff33aaff.toInt()
        fun v(e:Double,n:Double)=Vertex(e,n,0.0,style,"TEST")
        val parcel=listOf(v(0.0,0.0),v(20.0,0.0),v(20.0,10.0),v(0.0,10.0))
        val baseline=listOf(v(0.0,0.0),v(20.0,0.0))
        val pieces=PolylineParcelLayoutGeometry.targetArea(parcel,50.0,0.0,baseline,true)
        assertNotNull(pieces)
        assertEquals(4,pieces!!.size)
        assertEquals(200.0,pieces.sumOf { it.area },1e-4)
        assertEquals(50.0,pieces.first().area,1e-4)
    }
}
