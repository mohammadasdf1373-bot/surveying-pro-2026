package com.surveyingpro

import org.junit.Assert.*
import org.junit.Test

class SplitGeometryTest {
    private fun v(e: Double, n: Double) = Vertex(e, n, 0.0, 0xff33aaff.toInt(), "TEST")

    // A concave U-shaped parcel. A horizontal cut through its upper arms
    // produces two disconnected components in the same parcel band.
    private val uShape = listOf(
        v(0.0, 0.0), v(10.0, 0.0), v(10.0, 10.0), v(7.0, 10.0),
        v(7.0, 3.0), v(3.0, 3.0), v(3.0, 10.0), v(0.0, 10.0)
    )

    @Test fun equalAreaSupportsConcaveDisconnectedBandsAndConservesArea() {
        val pieces = SplitGeometry.equalArea(uShape, 2, 1.0, 0.0)
        assertNotNull(pieces)
        assertEquals(2, pieces!!.size)
        assertEquals(2, pieces[1].components.size)
        assertEquals(SplitGeometry.area(uShape), pieces.sumOf { it.area }, 1e-5)
        pieces.forEach { assertEquals(36.0, it.area, 1e-4) }
    }

    @Test fun parcelMeasurementsReturnLengthWidthAndInteriorLabelPoint() {
        val pieces = SplitGeometry.equalArea(uShape, 2, 1.0, 0.0)
        assertNotNull(pieces)
        val first = SplitGeometry.measurements(pieces!![0], 1.0, 0.0)
        val second = SplitGeometry.measurements(pieces[1], 1.0, 0.0)
        assertNotNull(first)
        assertNotNull(second)
        assertEquals(10.0, first!!.length, 1e-4)
        assertEquals(4.0, first.width, 1e-4)
        assertEquals(10.0, second!!.length, 1e-4)
        assertEquals(6.0, second.width, 1e-4)
        assertTrue(second.labelPoint.n > 3.0 && second.labelPoint.n < 10.0)
        assertTrue(second.labelPoint.e < 3.0 || second.labelPoint.e > 7.0)
    }

    @Test fun fixedWidthSupportsConcaveDisconnectedBands() {
        val pieces = SplitGeometry.fixedWidth(uShape, 4.0, 1.0, 0.0)
        assertNotNull(pieces)
        assertEquals(3, pieces!!.size)
        assertTrue(pieces.any { it.components.size == 2 })
        assertEquals(SplitGeometry.area(uShape), pieces.sumOf { it.area }, 1e-5)
    }

    @Test fun fixedFrontageTargetAreaKeepsThreeMeterFrontageAndSolvesTwentySquareMeterDepth() {
        val rectangle = listOf(v(0.0, 0.0), v(29.0, 0.0), v(29.0, 10.0), v(0.0, 10.0))
        val pieces = SplitGeometry.fixedFrontageTargetArea(rectangle, 3.0, 20.0, 1.0, 0.0, v(0.0, 0.0))
        assertNotNull(pieces)
        val result = pieces!!
        assertEquals(10, result.size) // nine target parcels plus one remainder
        result.dropLast(1).forEach { assertEquals(20.0, it.area, 1e-4) }
        assertTrue(result.last().isRemainder)
        assertEquals(110.0, result.last().area, 1e-4)
        assertEquals(290.0, result.sumOf { it.area }, 1e-4)
    }

    @Test fun fixedFrontageTargetAreaClipsIrregularBoundaryAndPreservesRemainder() {
        val pieces = SplitGeometry.fixedFrontageTargetArea(uShape, 4.0, 15.0, 1.0, 0.0, v(0.0, 0.0))
        assertNotNull(pieces)
        val result = pieces!!
        assertTrue(result.size >= 2)
        result.dropLast(1).forEach { assertEquals(15.0, it.area, 1e-4) }
        assertTrue(result.last().isRemainder)
        assertEquals(SplitGeometry.area(uShape), result.sumOf { it.area }, 1e-4)
    }

    @Test fun targetAreaZeroMinimumWidthMeansNoWidthRestriction() {
        val pieces = SplitGeometry.targetArea(uShape, 24.0, 0.0, 1.0, 0.0)
        assertNotNull(pieces)
        assertEquals(SplitGeometry.area(uShape), pieces!!.sumOf { it.area }, 1e-5)
        assertTrue(pieces.size >= 3)
    }

    @Test fun rejectedSeventhTwentySquareMeterParcelBecomesOneThirtySquareMeterTail() {
        val rectangle = listOf(v(0.0, 0.0), v(15.0, 0.0), v(15.0, 10.0), v(0.0, 10.0))
        val acceptedArea = 6.0 * 20.0
        val remainder = SplitGeometry.remainderAfterArea(rectangle, acceptedArea, 1.0, 0.0)
        assertNotNull(remainder)
        assertTrue(remainder!!.isRemainder)
        assertEquals(30.0, remainder.area, 1e-4)
        assertEquals(150.0, acceptedArea + remainder.area, 1e-4)
    }

    @Test fun rejectingFirstCandidateLeavesTheWholeParcelAsOneRemainder() {
        val rectangle = listOf(v(0.0, 0.0), v(15.0, 0.0), v(15.0, 10.0), v(0.0, 10.0))
        val remainder = SplitGeometry.remainderAfterArea(rectangle, 0.0, 1.0, 0.0)
        assertNotNull(remainder)
        assertTrue(remainder!!.isRemainder)
        assertEquals(150.0, remainder.area, 1e-4)
    }

    @Test fun rejectsSelfIntersectingBoundary() {
        val bowTie = listOf(v(0.0, 0.0), v(10.0, 10.0), v(0.0, 10.0), v(10.0, 0.0))
        assertNull(SplitGeometry.equalArea(bowTie, 2, 1.0, 0.0))
    }

    @Test fun refusesMoreThanFiveHundredFixedWidthStripsInsteadOfClamping() {
        assertNull(SplitGeometry.fixedWidth(uShape, 0.01, 1.0, 0.0))
    }
}
