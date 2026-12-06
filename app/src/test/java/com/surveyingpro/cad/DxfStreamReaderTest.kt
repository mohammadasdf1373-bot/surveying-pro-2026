package com.surveyingpro.cad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class DxfStreamReaderTest {
    private fun read(text: String): List<CadEntity> {
        val output = ArrayList<CadEntity>()
        DxfStreamReader.read(ByteArrayInputStream(text.trimIndent().toByteArray(Charsets.US_ASCII)), { output += it })
        return output
    }

    @Test fun readsLineAndPoint() {
        val result = read("""
            0
            LINE
            10
            1
            20
            2
            11
            5
            21
            6
            0
            POINT
            10
            9
            20
            8
        """)
        assertEquals(2, result.size)
        assertEquals(5.0, result[0].xy[2], 1e-9)
        assertEquals(9.0, result[1].xy[0], 1e-9)
    }

    @Test fun readsLegacyPolylineVerticesUntilSeqend() {
        val result = read("""
            0
            POLYLINE
            70
            1
            0
            VERTEX
            10
            0
            20
            0
            0
            VERTEX
            10
            10
            20
            0
            0
            VERTEX
            10
            10
            20
            10
            0
            SEQEND
        """)
        assertEquals(1, result.size)
        assertTrue(result.single().closed)
        assertEquals(3, result.single().vertexCount)
    }

    @Test fun approximatesCircleAsClosedPolyline() {
        val result = read("""
            0
            CIRCLE
            10
            0
            20
            0
            40
            5
        """)
        assertEquals(1, result.size)
        assertTrue(result.single().closed)
        assertTrue(result.single().vertexCount >= 16)
    }

    @Test fun expandsBlockInsertWithScaleAndRotation() {
        val result = read("""
            0
            SECTION
            2
            BLOCKS
            0
            BLOCK
            2
            SYMBOL
            10
            0
            20
            0
            0
            LINE
            8
            0
            10
            0
            20
            0
            11
            10
            21
            0
            0
            ENDBLK
            0
            ENDSEC
            0
            SECTION
            2
            ENTITIES
            0
            INSERT
            2
            SYMBOL
            10
            100
            20
            200
            41
            2
            42
            2
            50
            90
            0
            ENDSEC
        """)
        assertEquals(1, result.size)
        assertEquals(100.0, result.single().xy[0], 1e-8)
        assertEquals(220.0, result.single().xy[3], 1e-8)
    }

    @Test fun readsTextAndMTextAnnotations() {
        val result = read("""
            0
            TEXT
            8
            NOTES
            10
            5
            20
            7
            40
            2.5
            1
            Survey Point
            0
            MTEXT
            10
            10
            20
            20
            40
            3
            1
            {\fArial|b1;First}\PSecond
        """)
        assertEquals(2, result.size)
        assertEquals("NOTES", result[0].layer)
        assertEquals("Survey Point", result[0].text)
        assertEquals("First\nSecond", result[1].text)
    }

    @Test fun readsDimensionAnnotationGeometryAndLabel() {
        val result = read("""
            0
            DIMENSION
            10
            5
            20
            4
            11
            5
            21
            6
            13
            0
            23
            0
            14
            10
            24
            0
            42
            10
            1
            <>
        """)
        assertEquals(1, result.size)
        assertEquals("DIMENSION", result.single().kind)
        assertEquals("10.000", result.single().text)
        assertEquals(6.0, result.single().xy[9], 1e-8)
    }

    @Test fun readsPolylineHatchBoundary() {
        var hatch: com.surveyingpro.cad.engine.HatchDefinition? = null
        DxfStreamReader.read(ByteArrayInputStream("""
            0
            HATCH
            2
            SOLID
            70
            1
            92
            2
            73
            1
            93
            4
            10
            0
            20
            0
            10
            10
            20
            0
            10
            10
            20
            10
            10
            0
            20
            10
        """.trimIndent().toByteArray(Charsets.US_ASCII)), {}, onHatch = { hatch = it })
        assertEquals(1, hatch?.boundaryLoops?.size)
        assertEquals(4, hatch?.boundaryLoops?.single()?.vertices?.size)
        assertTrue(hatch?.solid == true)
    }

    @Test fun preservesLayerColorByLayer() {
        val result = read("""
            0
            SECTION
            2
            TABLES
            0
            LAYER
            2
            RED_LAYER
            62
            1
            0
            ENDSEC
            0
            SECTION
            2
            ENTITIES
            0
            LINE
            8
            RED_LAYER
            62
            256
            10
            0
            20
            0
            11
            1
            21
            1
        """)
        assertEquals("RED_LAYER", result.single().layer)
        assertEquals(android.graphics.Color.RED, result.single().colorArgb)
    }

}
