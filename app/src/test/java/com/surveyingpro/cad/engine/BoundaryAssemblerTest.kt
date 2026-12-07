package com.surveyingpro.cad.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BoundaryAssemblerTest {
    @Test fun closesRectangleWithSmallEndpointGaps() {
        val result = BoundaryAssembler.assemble(
            listOf(
                BoundarySegment(Vec2(0.0, 0.0), Vec2(10.0, 0.0)),
                BoundarySegment(Vec2(10.0002, 0.0), Vec2(10.0, 5.0)),
                BoundarySegment(Vec2(10.0, 5.0001), Vec2(0.0, 5.0)),
                BoundarySegment(Vec2(0.0, 5.0), Vec2(0.0001, 0.0))
            ),
            tolerance = 0.001
        )
        assertEquals(1, result.loops.size)
        assertEquals(50.0, kotlin.math.abs(BoundaryGeometry.signedArea(result.loops.single().vertices)), 0.01)
        assertTrue(result.openChains.isEmpty())
    }

    @Test fun leavesOpenPolylineAsOpenChain() {
        val result = BoundaryAssembler.assemble(
            listOf(
                BoundarySegment(Vec2(0.0, 0.0), Vec2(1.0, 0.0)),
                BoundarySegment(Vec2(1.0, 0.0), Vec2(2.0, 0.0))
            ),
            tolerance = 0.0001
        )
        assertTrue(result.loops.isEmpty())
        assertEquals(1, result.openChains.size)
    }

    @Test fun reportsJunctionsInsteadOfGuessing() {
        val result = BoundaryAssembler.assemble(
            listOf(
                BoundarySegment(Vec2(0.0, 0.0), Vec2(1.0, 0.0)),
                BoundarySegment(Vec2(1.0, 0.0), Vec2(2.0, 0.0)),
                BoundarySegment(Vec2(1.0, 0.0), Vec2(1.0, 1.0))
            ),
            tolerance = 0.0001
        )
        assertEquals(1, result.ambiguousJunctions)
    }
}
