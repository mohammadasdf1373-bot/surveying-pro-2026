package com.surveyingpro.cad.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class GeometryModelTest {
    @Test fun vectorDistanceUsesDrawingUnits() {
        assertEquals(5.0, Vec2(0.0, 0.0).distanceTo(Vec2(3.0, 4.0)), 1e-9)
    }

    @Test fun lineRejectsZeroLength() {
        assertThrows(IllegalArgumentException::class.java) {
            LineEntity(EntityId("L1"), Vec3(1.0, 2.0, 0.0), Vec3(1.0, 2.0, 0.0))
        }
    }

    @Test fun polylineRequiresEnoughVertices() {
        assertThrows(IllegalArgumentException::class.java) {
            PolylineEntity(EntityId("P1"), listOf(PolylineVertex(Vec2(0.0, 0.0)), PolylineVertex(Vec2(1.0, 0.0))), true)
        }
    }
}
