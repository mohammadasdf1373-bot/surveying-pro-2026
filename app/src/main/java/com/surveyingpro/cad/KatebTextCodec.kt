package com.surveyingpro.cad

import java.nio.charset.Charset

/**
 * Exact byte-for-byte port of the character shaping routine in KATEB1.LSP
 * (function taviz). It is intentionally opt-in: imported DXF text that already
 * contains SHX glyph codes must NOT be passed through this encoder again.
 */
object KatebTextCodec {
    private val charm1 = setOf(
        104,151,152,153,78,110,169,170,171,66,98,133,134,135,67,99,136,137,138,
        70,92,124,211,212,213,44,226,227,228,60,229,230,231,62,232,233,234,235,
        236,237,32,71,72,86,118,193,194,195,167,168
    )
    private val charm2 = setOf(
        32,33,35,36,37,38,40,41,42,43,45,46,47,48,49,50,51,52,53,54,55,56,57,
        61,63,64,94,127,128,129
    )
    private val charm = charm1 + charm2
    private val charn = charm2 + setOf(32,70,71,72)
    private val charo = mapOf(96 to 126, 58 to 127, 59 to 127, 34 to 128, 39 to 128,
        44 to 129, 60 to 131, 62 to 132)
    private val charp = charo.keys
    private val charq = setOf(104,110,98,99,118,124,129,130,131)
    private val excluded = setOf(32,95,70,71,72)

    /** Applies the original LISP taviz rules to a legacy single-byte input string. */
    fun encode(input: String): ByteArray {
        val src = input.map { it.code and 0xFF }
        val out = ByteArray(src.size)
        for (i in src.indices) {
            val previous = if (i == 0) 32 else src[i - 1]
            val original = src[i]
            val next = if (i == src.lastIndex) 32 else src[i + 1]
            var value = original
            var originalLower = original

            if (value !in charm2 && value !in excluded) {
                if (value > 64 && value < 94) {
                    originalLower = value + 32
                    value = originalLower
                }
                if (value in charp) value = charo[value] ?: value

                if (previous in charm) {
                    if (next in charn) {
                        value = if (value !in charq) ((value - 97) * 3) + 132 else originalLower
                    } else {
                        value = originalLower
                    }
                } else {
                    value = if (next in charn) {
                        if (value !in charq) ((value - 97) * 3) + 131
                        else ((value - 97) * 3) + 130
                    } else {
                        ((value - 97) * 3) + 130
                    }
                }
            }
            out[i] = value.toByte()
        }
        return out
    }

    /** Re-encodes text read with Windows-1256 to the original DXF glyph bytes. */
    fun legacyBytes(text: String): ByteArray = try {
        text.toByteArray(Charset.forName("windows-1256"))
    } catch (_: Exception) {
        text.map { (it.code and 0xFF).toByte() }.toByteArray()
    }
}
