package com.surveyingpro

import org.junit.Assert.*
import org.junit.Test

class SmartParcelLayoutGeometryTest {
    private fun v(e: Double, n: Double) = Vertex(e, n, 0.0, 0xff33aaff.toInt(), "TEST")
    private val rectangle = listOf(v(0.0, 0.0), v(20.0, 0.0), v(20.0, 10.0), v(0.0, 10.0))

    @Test fun frontageWidthIsMeasuredAlongThePickedBaseline() {
        val pieces = SmartParcelLayoutGeometry.fixedWidth(
            rectangle, 5.0, 1.0, 0.0, SmartParcelLayoutGeometry.Direction.FRONTAGE, 0.0, 0.0
        )
        assertNotNull(pieces)
        assertEquals(4, pieces!!.size)
        pieces.forEach { piece ->
            val m = SplitGeometry.measurements(piece, 1.0, 0.0)
            assertNotNull(m)
            assertEquals(5.0, m!!.length, 1e-5)
        }
        assertEquals(200.0, pieces.sumOf { it.area }, 1e-5)
    }

    @Test fun depthCreatesCutsParallelToBaseline() {
        val pieces = SmartParcelLayoutGeometry.fixedWidth(
            rectangle, 2.5, 1.0, 0.0, SmartParcelLayoutGeometry.Direction.DEPTH, 0.0, 0.0
        )
        assertNotNull(pieces)
        assertEquals(4, pieces!!.size)
        pieces.forEach { piece ->
            val m = SplitGeometry.measurements(piece, 1.0, 0.0)
            assertNotNull(m)
            assertEquals(2.5, m!!.width, 1e-5)
        }
        assertEquals(200.0, pieces.sumOf { it.area }, 1e-5)
    }

    @Test fun targetAreaFindsFrontageWidthAndConservesWholeParcel() {
        val pieces = SmartParcelLayoutGeometry.targetArea(
            rectangle, 50.0, 0.0, 1.0, 0.0, SmartParcelLayoutGeometry.Direction.FRONTAGE, 0.0, 0.0
        )
        assertNotNull(pieces)
        assertEquals(4, pieces!!.size)
        assertTrue(pieces.all { kotlin.math.abs(it.area - 50.0) < 1e-4 })
        assertEquals(200.0, pieces.sumOf { it.area }, 1e-5)
    }

    @Test fun rejectedSmartParcelLeavesGeometricallyCorrectTail() {
        val remainder = SmartParcelLayoutGeometry.remainderAfterArea(
            rectangle, 50.0, 1.0, 0.0, SmartParcelLayoutGeometry.Direction.FRONTAGE, 0.0, 0.0
        )
        assertNotNull(remainder)
        assertTrue(remainder!!.isRemainder)
        assertEquals(150.0, remainder.area, 1e-5)
    }
}
