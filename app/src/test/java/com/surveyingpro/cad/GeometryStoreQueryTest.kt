package com.surveyingpro.cad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class GeometryStoreQueryTest {
    @Test
    fun queryIntoDeduplicatesEntitiesAcrossMultipleGridCells() {
        val store = GeometryStore(cellSize = 10.0)
        val crossing = CadEntity(doubleArrayOf(0.0, 0.0, 25.0, 25.0))
        val outside = CadEntity(doubleArrayOf(100.0, 100.0, 110.0, 110.0))
        store.addAll(listOf(crossing, outside))

        val destination = ArrayList<CadEntity>()
        store.queryInto(WorldRect(5.0, 5.0, 20.0, 20.0), destination)

        assertEquals(1, destination.size)
        assertSame(crossing, destination[0])
    }

    @Test
    fun queryIntoClearsAndReusesDestinationForNextViewport() {
        val store = GeometryStore(cellSize = 10.0)
        val first = CadEntity(doubleArrayOf(0.0, 0.0, 5.0, 5.0))
        val second = CadEntity(doubleArrayOf(50.0, 50.0, 55.0, 55.0))
        store.addAll(listOf(first, second))

        val destination = ArrayList<CadEntity>()
        store.queryInto(WorldRect(-1.0, -1.0, 10.0, 10.0), destination)
        assertEquals(1, destination.size)
        assertSame(first, destination[0])

        store.queryInto(WorldRect(45.0, 45.0, 60.0, 60.0), destination)
        assertEquals(1, destination.size)
        assertSame(second, destination[0])
    }

    @Test
    fun queryAndQueryIntoReturnEquivalentResults() {
        val store = GeometryStore(cellSize = 8.0)
        val entities = (0..30).map { i ->
            val x = i * 3.0
            CadEntity(doubleArrayOf(x, x, x + 2.0, x + 2.0))
        }
        store.addAll(entities)

        val rect = WorldRect(12.0, 12.0, 42.0, 42.0)
        val expected = store.query(rect)
        val actual = ArrayList<CadEntity>()
        store.queryInto(rect, actual)

        assertEquals(expected, actual)
    }
}
