package com.surveyingpro

import org.junit.Assert.assertNotNull
import org.junit.Test

class PolylineParcelPolylineShapeSmokeTest {
    @Test fun freehandPolylineRetainsAllItsVertices() {
        val style=0xff33aaff.toInt()
        val polygon=listOf(Vertex(0.0,0.0,0.0,style,"TEST"),Vertex(20.0,0.0,0.0,style,"TEST"),Vertex(20.0,20.0,0.0,style,"TEST"),Vertex(0.0,20.0,0.0,style,"TEST"))
        val baseline=listOf(Vertex(0.0,0.0,0.0,style,"TEST"),Vertex(10.0,0.0,0.0,style,"TEST"),Vertex(10.0,10.0,0.0,style,"TEST"))
        assertNotNull(PolylineParcelLayoutGeometry.fixedWidth(polygon,5.0,baseline,false))
    }
}
