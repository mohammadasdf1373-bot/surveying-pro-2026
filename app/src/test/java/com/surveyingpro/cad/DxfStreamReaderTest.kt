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
}
