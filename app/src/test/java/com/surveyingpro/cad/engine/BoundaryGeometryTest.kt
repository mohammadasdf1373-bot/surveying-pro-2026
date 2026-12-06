package com.surveyingpro.cad.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BoundaryGeometryTest {
    private val square = listOf(
        Vec2(0.0, 0.0), Vec2(10.0, 0.0),
        Vec2(10.0, 10.0), Vec2(0.0, 10.0)
    )

    @Test fun computesSignedArea() {
        assertEquals(100.0, BoundaryGeometry.signedArea(square), 1e-9)
        assertEquals(-100.0, BoundaryGeometry.signedArea(square.reversed()), 1e-9)
    }

    @Test fun classifiesInsideOutsideAndBoundary() {
        assertTrue(BoundaryGeometry.contains(Vec2(5.0, 5.0), square))
        assertFalse(BoundaryGeometry.contains(Vec2(15.0, 5.0), square))
        assertTrue(BoundaryGeometry.isOnBoundary(Vec2(0.0, 5.0), square, 1e-9))
    }

    @Test fun measuresDistanceToSegment() {
        assertEquals(3.0, BoundaryGeometry.distanceToSegment(
            Vec2(5.0, 3.0), Vec2(0.0, 0.0), Vec2(10.0, 0.0)
        ), 1e-9)
    }

    @Test fun normalizesRepeatedClosingVertex() {
        val normalized = BoundaryGeometry.normalizeLoop(
            BoundaryLoop(square + square.first())
        )
        assertEquals(4, normalized.vertices.size)
    }
}
