package com.surveyingpro.cad.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HatchRendererTest {
    private val square = BoundaryLoop(listOf(
        Vec2(0.0, 0.0), Vec2(10.0, 0.0),
        Vec2(10.0, 10.0), Vec2(0.0, 10.0)
    ))

    @Test fun clipsHorizontalPatternToBoundary() {
        val hatch = HatchDefinition(
            boundaryLoops = listOf(square),
            solid = false,
            patternLines = listOf(
                HatchPatternLine(0.0, Vec2(0.0, 0.0), Vec2(0.0, 2.0))
            )
        )
        val segments = HatchRenderer.generateSegments(hatch)
        assertEquals(4, segments.size)
        segments.forEach {
            assertEquals(0.0, it.start.x, 1e-8)
            assertEquals(10.0, it.end.x, 1e-8)
            assertTrue(it.start.y > 0.0 && it.start.y < 10.0)
        }
    }

    @Test fun excludesInnerIslandAsHoleUsingEvenOddFill() {
        val hole = BoundaryLoop(listOf(
            Vec2(3.0, 3.0), Vec2(7.0, 3.0),
            Vec2(7.0, 7.0), Vec2(3.0, 7.0)
        ), isHole = true)
        val hatch = HatchDefinition(
            boundaryLoops = listOf(square, hole),
            solid = false,
            patternLines = listOf(
                HatchPatternLine(0.0, Vec2(0.0, 0.0), Vec2(0.0, 2.0))
            )
        )
        val segments = HatchRenderer.generateSegments(hatch)
        val y4 = segments.filter { kotlin.math.abs(it.start.y - 4.0) < 1e-8 }
        assertEquals(2, y4.size)
        assertEquals(3.0, y4.first().end.x, 1e-8)
        assertEquals(7.0, y4.last().start.x, 1e-8)
    }
}
