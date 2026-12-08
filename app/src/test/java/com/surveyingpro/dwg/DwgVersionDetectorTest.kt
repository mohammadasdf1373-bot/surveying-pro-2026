package com.surveyingpro.dwg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream

class DwgVersionDetectorTest {
    @Test
    fun detectsEverySupportedSignature() {
        DwgVersionDetector.Version.values().forEach { expected ->
            assertEquals(
                DwgVersionDetector.Result.Detected(expected, expected.signature),
                DwgVersionDetector.detect(ByteArrayInputStream(expected.signature.toByteArray(Charsets.US_ASCII)))
            )
        }
    }

    @Test
    fun reportsEmptyTruncatedAndUnknownHeaders() {
        assertEquals(
            DwgVersionDetector.Result.Invalid(DwgVersionDetector.InvalidReason.EMPTY_FILE),
            DwgVersionDetector.detect(ByteArrayInputStream(byteArrayOf()))
        )
        assertEquals(
            DwgVersionDetector.Result.Invalid(DwgVersionDetector.InvalidReason.TRUNCATED_HEADER, "AC10"),
            DwgVersionDetector.detect(ByteArrayInputStream("AC10".toByteArray(Charsets.US_ASCII)))
        )
        assertEquals(
            DwgVersionDetector.Result.Invalid(DwgVersionDetector.InvalidReason.UNKNOWN_SIGNATURE, "NOTDWG"),
            DwgVersionDetector.detect(ByteArrayInputStream("NOTDWG".toByteArray(Charsets.US_ASCII)))
        )
    }

    @Test
    fun readsSmallChunksAndLeavesInputStreamOpen() {
        val bytes = "AC1027-extra".toByteArray(Charsets.US_ASCII)
        var closed = false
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
            override fun close() { closed = true }
        }
        assertEquals(
            DwgVersionDetector.Result.Detected(DwgVersionDetector.Version.R2013, "AC1027"),
            DwgVersionDetector.detect(stream)
        )
        assertFalse(closed)
    }

    @Test
    fun detectsFileAndReportsMissingFile() {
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
        val missing = File(file.parentFile, "missing-dwg-version-sample.dwg")
        assertEquals(
            DwgVersionDetector.Result.Invalid(DwgVersionDetector.InvalidReason.FILE_NOT_FOUND),
            DwgVersionDetector.detect(missing)
        )
    }
}
