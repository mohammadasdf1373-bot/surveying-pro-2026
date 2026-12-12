package com.surveyingpro

import org.junit.Assert.assertNull
import org.junit.Assert.assertEquals
import org.junit.Test

class PolylineParcelBaselineValidationTest {
    private fun v(e: Double, n: Double) = Vertex(e,n,0.0,0xff33aaff.toInt(),"TEST")
    @Test fun zeroLengthBaselineIsRejectedWithoutChangingTheSource() {
        val parcel=listOf(v(0.0,0.0),v(20.0,0.0),v(20.0,10.0),v(0.0,10.0))
        val before=parcel.toList()
        assertNull(PolylineParcelLayoutGeometry.fixedWidth(parcel,5.0,listOf(v(1.0,1.0),v(1.0,1.0))))
        assertNull(PolylineParcelLayoutGeometry.fixedWidth(parcel,0.0,listOf(v(0.0,0.0),v(20.0,0.0))))
        assertEquals(before,parcel)
    }
}
