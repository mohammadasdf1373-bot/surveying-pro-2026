package com.surveyingpro.dwg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream

class DwgVersionDetectorTest {
    @Test
    fun detectsEverySupportedSignature() {
        DwgVersionDetector.Version.values().forEach { expected ->
            val stream = ByteArrayInputStream(expected.signature.toByteArray(Charsets.US_ASCII))
            assertEquals(
                DwgVersionDetector.Result.Detected(expected, expected.signature),
                DwgVersionDetector.detect(stream)
            )
            assertEquals(0, stream.available()) // reset position is byte zero
        }
    }

    @Test
    fun preservesStreamPositionForFollowingParser() {
        val bytes = "AC1018-rest-of-drawing".toByteArray(Charsets.US_ASCII)
        val stream = ByteArrayInputStream(bytes)
        assertTrue(DwgVersionDetector.detect(stream) is DwgVersionDetector.Result.Detected)
        assertEquals(bytes.size, stream.available())
        assertEquals('A'.code, stream.read())
    }

    @Test
    fun distinguishesUnknownDwgVersionFromNonDwg() {
        assertEquals(
            DwgVersionDetector.Result.UnknownDwgVersion("AC1036"),
            DwgVersionDetector.detect(ByteArrayInputStream("AC1036".toByteArray(Charsets.US_ASCII)))
        )
        assertEquals(
            DwgVersionDetector.Result.NotDwg("NOTDWG"),
            DwgVersionDetector.detect(ByteArrayInputStream("NOTDWG".toByteArray(Charsets.US_ASCII)))
        )
    }

    @Test
    fun reportsEmptyAndTruncatedHeaders() {
        assertEquals(
            DwgVersionDetector.Result.Invalid(DwgVersionDetector.InvalidReason.EMPTY_FILE),
            DwgVersionDetector.detect(ByteArrayInputStream(byteArrayOf()))
        )
        assertEquals(
            DwgVersionDetector.Result.Invalid(
                DwgVersionDetector.InvalidReason.TRUNCATED_HEADER,
                "AC10".toByteArray(Charsets.US_ASCII)
            ),
            DwgVersionDetector.detect(ByteArrayInputStream("AC10".toByteArray(Charsets.US_ASCII)))
        )
    }

    @Test
    fun readsShortChunksAndResetsStream() {
        val bytes = "AC1027-trailing".toByteArray(Charsets.US_ASCII)
        val stream = object : InputStream() {
            private var index = 0
            override fun read(): Int =
                if (index >= bytes.size) -1 else bytes[index++].toInt() and 0xff
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (index >= bytes.size) return -1
                val count = minOf(2, length, bytes.size - index)
                System.arraycopy(bytes, index, buffer, offset, count)
                index += count
                return count
            }
        }
        // This stream must support mark/reset; ByteArrayInputStream does, this custom
        // stream deliberately exercises partial reads while retaining that contract.
        val marked = object : ByteArrayInputStream(bytes) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                super.read(buffer, offset, minOf(2, length))
        }
        assertEquals(
            DwgVersionDetector.Result.Detected(DwgVersionDetector.Version.R2013, "AC1027"),
            DwgVersionDetector.detect(marked)
        )
        assertEquals(bytes.size, marked.available())
        assertFalse(stream.markSupported())
    }

    @Test
    fun rejectsNonMarkableStreamWithoutConsumingIt() {
        val stream = object : InputStream() {
            var reads = 0
            override fun read(): Int { reads++; return 'A'.code }
        }
        assertEquals(
            DwgVersionDetector.Result.Invalid(DwgVersionDetector.InvalidReason.STREAM_MARK_NOT_SUPPORTED),
            DwgVersionDetector.detect(stream)
        )
        assertEquals(0, stream.reads)
    }

    @Test
    fun detectsFileAndMissingFile() {
        val file = File.createTempFile("dwg-version-", ".dwg")
        try {
            file.writeBytes("AC1018".toByteArray(Charsets.US_ASCII))
            assertEquals(
                DwgVersionDetector.Result.Detected(DwgVersionDetector.Version.R2004, "AC1018"),
                DwgVersionDetector.detect(file)
            )
        } finally {
            file.delete()
        }
        assertEquals(
            DwgVersionDetector.Result.Invalid(DwgVersionDetector.InvalidReason.FILE_NOT_FOUND),
            DwgVersionDetector.detect(File(file.parentFile, "missing-dwg-version-sample.dwg"))
        )
    }
}
