package com.surveyingpro.dwg

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream

/** Peeks at the six-byte DWG signature without consuming a markable stream. */
object DwgVersionDetector {
    enum class Version(val signature: String, val releaseLabel: String) {
        R13("AC1012", "AutoCAD R13"),
        R14("AC1014", "AutoCAD R14"),
        R2000("AC1015", "AutoCAD 2000"),
        R2004("AC1018", "AutoCAD 2004"),
        R2007("AC1021", "AutoCAD 2007"),
        R2010("AC1024", "AutoCAD 2010"),
        R2013("AC1027", "AutoCAD 2013"),
        R2018("AC1032", "AutoCAD 2018 DWG family");

        companion object {
            fun fromSignature(bytes: ByteArray): Version? =
                values().firstOrNull { it.signatureBytes.contentEquals(bytes) }
        }

        val signatureBytes: ByteArray
            get() = signature.map { it.code.toByte() }.toByteArray()
    }

    sealed class Result {
        data class Detected(val version: Version, val signature: String) : Result()
        data class UnknownDwgVersion(val signature: String) : Result()
        data class NotDwg(val signature: String) : Result()
        data class Invalid(val reason: InvalidReason, val partialHeader: ByteArray? = null) : Result()
    }

    enum class InvalidReason {
        FILE_NOT_FOUND, NOT_A_REGULAR_FILE, FILE_NOT_READABLE,
        EMPTY_FILE, TRUNCATED_HEADER, STREAM_MARK_NOT_SUPPORTED, IO_ERROR
    }

    fun detect(file: File): Result {
        if (!file.exists()) return Result.Invalid(InvalidReason.FILE_NOT_FOUND)
        if (!file.isFile) return Result.Invalid(InvalidReason.NOT_A_REGULAR_FILE)
        if (!file.canRead()) return Result.Invalid(InvalidReason.FILE_NOT_READABLE)
        return try {
            FileInputStream(file).use { detect(it) }
        } catch (_: SecurityException) {
            Result.Invalid(InvalidReason.FILE_NOT_READABLE)
        } catch (_: IOException) {
            Result.Invalid(InvalidReason.IO_ERROR)
        }
    }

    /**
     * Requires mark/reset support so the caller can continue parsing from byte zero.
     * The caller-owned stream is never closed. Exactly six bytes at most are inspected.
     */
    fun detect(input: InputStream): Result {
        if (!input.markSupported()) {
            return Result.Invalid(InvalidReason.STREAM_MARK_NOT_SUPPORTED)
        }

        input.mark(6)
        var result: Result
        try {
            val header = ByteArray(6)
            var offset = 0
            while (offset < header.size) {
                val count = input.read(header, offset, header.size - offset)
                if (count < 0) break
                if (count == 0) {
                    val one = input.read()
                    if (one < 0) break
                    header[offset++] = one.toByte()
                } else {
                    offset += count
                }
            }

            result = when {
                offset == 0 -> Result.Invalid(InvalidReason.EMPTY_FILE)
                offset < 6 -> Result.Invalid(
                    InvalidReason.TRUNCATED_HEADER,
                    header.copyOf(offset)
                )
                else -> classify(header)
            }
        } catch (_: IOException) {
            result = Result.Invalid(InvalidReason.IO_ERROR)
        }

        return try {
            input.reset()
            result
        } catch (_: IOException) {
            Result.Invalid(InvalidReason.IO_ERROR)
        }
    }

    private fun classify(header: ByteArray): Result {
        val known = Version.fromSignature(header)
        if (known != null) return Result.Detected(known, ascii(header))

        val isAc10Family = header[0] == 0x41.toByte() &&
            header[1] == 0x43.toByte() &&
            header[2] == 0x31.toByte() &&
            header[3] == 0x30.toByte() &&
            isHex(header[4]) && isHex(header[5])

        return if (isAc10Family) Result.UnknownDwgVersion(ascii(header))
        else Result.NotDwg(ascii(header))
    }

    private fun isHex(value: Byte): Boolean {
        val c = value.toInt() and 0xff
        return c in 0x30..0x39 || c in 0x41..0x46 || c in 0x61..0x66
    }

    private fun ascii(bytes: ByteArray): String =
        bytes.joinToString(separator = "") { b ->
            val c = b.toInt() and 0xff
            if (c in 0x20..0x7e) c.toChar().toString() else "\\x%02X".format(c)
        }
}
