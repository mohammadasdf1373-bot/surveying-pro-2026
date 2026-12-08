package com.surveyingpro.dwg

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream

/**
 * Reads only the six-byte DWG signature. A recognized signature identifies the
 * file format family; it does not prove that the complete drawing is valid.
 */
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
            fun fromSignature(signature: String): Version? =
                values().firstOrNull { it.signature == signature }
        }
    }

    sealed class Result {
        data class Detected(val version: Version, val signature: String) : Result()
        data class UnsupportedSignature(val signature: String) : Result()
        data class Invalid(val reason: InvalidReason, val partialSignature: String? = null) : Result()
    }

    enum class InvalidReason {
        FILE_NOT_FOUND, NOT_A_REGULAR_FILE, FILE_NOT_READABLE,
        EMPTY_FILE, TRUNCATED_HEADER, IO_ERROR
    }

    /** Opens and closes only the stream it creates. */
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

    /** Does not close the caller-owned InputStream; reads at most six bytes. */
    fun detect(input: InputStream): Result {
        val header = ByteArray(6)
        var offset = 0
        return try {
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
            if (offset == 0) return Result.Invalid(InvalidReason.EMPTY_FILE)
            if (offset < header.size) {
                return Result.Invalid(
                    InvalidReason.TRUNCATED_HEADER,
                    String(header, 0, offset, Charsets.US_ASCII)
                )
            }
            val signature = String(header, Charsets.US_ASCII)
            val version = Version.fromSignature(signature)
            if (version == null) Result.UnsupportedSignature(signature)
            else Result.Detected(version, signature)
        } catch (_: IOException) {
            Result.Invalid(InvalidReason.IO_ERROR)
        }
    }
}
