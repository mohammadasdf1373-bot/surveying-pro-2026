package com.surveyingpro.cad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class DxfStreamReaderTest {
    private fun read(text: String): List<CadEntity> {
        val result = ArrayList<CadEntity>()
        DxfStreamReader.read(ByteArrayInputStream(text.trimIndent().toByteArray(Charsets.UTF_8)), { result.add(it) })
        return result
    }

    @Test fun importsOnlyEntitiesSectionAndPreservesZeroCoordinates() {
        val entities = read("""
            0
            SECTION
            2
            HEADER
            0
            LINE
            10
            999
            20
            999
            11
            1000
            21
            1000
            0
            ENDSEC
            0
            SECTION
            2
            ENTITIES
            0
            LINE
            10
            0
            20
            0
            11
            25
            21
            50
            0
            ENDSEC
            0
            EOF
        """)
        assertEquals(1, entities.size)
        assertEquals(0.0, entities[0].xy[0], 0.0)
        assertEquals(0.0, entities[0].xy[1], 0.0)
        assertEquals(25.0, entities[0].xy[2], 0.0)
        assertEquals(50.0, entities[0].xy[3], 0.0)
    }

    @Test fun importsLegacyPolylineVertexSequence() {
        val entities = read("""
            0
            SECTION
            2
            ENTITIES
            0
            POLYLINE
            70
            1
            0
            VERTEX
            10
            1
            20
            2
            0
            VERTEX
            10
            3
            20
            4
            0
            VERTEX
            10
            5
            20
            6
            0
            SEQEND
            0
            ENDSEC
            0
            EOF
        """)
        assertEquals(1, entities.size)
        assertTrue(entities[0].closed)
        assertEquals(6, entities[0].xy.size)
        assertEquals(5.0, entities[0].xy[4], 0.0)
        assertEquals(6.0, entities[0].xy[5], 0.0)
    }

    @Test fun preservesTrueColorAndLayerColors() {
        val entities = read("""
            0
            SECTION
            2
            TABLES
            0
            TABLE
            2
            LAYER
            0
            LAYER
            2
            ROADS
            70
            0
            62
            3
            0
            LAYER
            2
            WATER
            70
            0
            420
            255
            0
            ENDTAB
            0
            ENDSEC
            0
            SECTION
            2
            ENTITIES
            0
            LINE
            8
            ROADS
            10
            1
            20
            2
            11
            3
            21
            4
            0
            LINE
            8
            WATER
            10
            5
            20
            6
            11
            7
            21
            8
            0
            LINE
            8
            ROADS
            62
            1
            10
            9
            20
            10
            11
            11
            21
            12
            0
            ENDSEC
            0
            EOF
        """)
        assertEquals(3, entities.size)
        assertEquals("ROADS", entities[0].layer)
        assertEquals(0xFF00FF00.toInt(), entities[0].colorArgb)
        assertEquals(0xFF0000FF.toInt(), entities[1].colorArgb)
        assertEquals(0xFFFF0000.toInt(), entities[2].colorArgb)
    }

    @Test fun approximatesCircleAndArcWithoutOriginFallback() {
        val entities = read("""
            0
            SECTION
            2
            ENTITIES
            0
            CIRCLE
            10
            100
            20
            200
            40
            10
            0
            ARC
            10
            500
            20
            600
            40
            20
            50
            0
            51
            90
            0
            ENDSEC
            0
            EOF
        """)
        assertEquals(2, entities.size)
        assertEquals(130, entities[0].xy.size)
        assertEquals(38, entities[1].xy.size)
        assertTrue(entities[0].xy.all { it > 80.0 })
        assertTrue(entities[1].xy.all { it > 450.0 })
    }

    @Test fun ignoresIncompleteLineInsteadOfCreatingZeroGeometry() {
        val entities = read("""
            0
            SECTION
            2
            ENTITIES
            0
            LINE
            10
            100
            20
            200
            0
            ENDSEC
            0
            EOF
        """)
        assertTrue(entities.isEmpty())
    }

    @Test fun importsSolidHatchBoundaryAndLayerColor() {
        val entities = read("""
            0
            SECTION
            2
            ENTITIES
            0
            HATCH
            8
            PARCEL
            62
            3
            70
            1
            91
            1
            92
            2
            72
            0
            73
            1
            93
            4
            10
            0
            20
            0
            10
            20
            20
            0
            10
            20
            20
            10
            10
            0
            20
            10
            0
            ENDSEC
            0
            EOF
        """)
        assertEquals(1, entities.size)
        val hatch = entities.single()
        assertTrue(hatch.closed)
        assertTrue(hatch.hatchSolid)
        assertEquals("PARCEL", hatch.layer)
        assertEquals(0xFF00FF00.toInt(), hatch.colorArgb)
        assertEquals(1, hatch.hatchLoops.size)
        assertEquals(8, hatch.hatchLoops.single().size)
    }

    @Test fun importsPatternHatchAngleAndSpacing() {
        val entities = read("""
            0
            SECTION
            2
            ENTITIES
            0
            HATCH
            70
            0
            91
            1
            92
            2
            72
            0
            73
            1
            93
            4
            10
            0
            20
            0
            10
            30
            20
            0
            10
            30
            20
            20
            10
            0
            20
            20
            75
            0
            76
            1
            52
            0
            53
            45
            43
            0
            44
            0
            45
            0
            46
            5
            0
            ENDSEC
            0
            EOF
        """)
        assertEquals(1, entities.size)
        assertTrue(!entities.single().hatchSolid)
        assertEquals(45.0, entities.single().hatchAngleDegrees, 0.0)
        assertEquals(5.0, entities.single().hatchSpacing, 0.0)
    }

    @Test fun streamsMoreThanOneThousandEntities() {
        val source = buildString {
            append("0\nSECTION\n2\nENTITIES\n")
            repeat(2500) { index ->
                append("0\nLINE\n10\n")
                append(index)
                append("\n20\n0\n11\n")
                append(index + 1)
                append("\n21\n1\n")
            }
            append("0\nENDSEC\n0\nEOF\n")
        }
        val entities = read(source)
        assertEquals(2500, entities.size)
        assertEquals(2499.0, entities.last().xy[0], 0.0)
    }
}
