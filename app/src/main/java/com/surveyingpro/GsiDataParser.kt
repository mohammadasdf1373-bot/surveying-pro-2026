package com.surveyingpro

/**
 * Parser for Leica GSI observations and common delimited point exports.
 * Leica coordinate words 81/82/83 in the supported legacy format are millimetres.
 */
data class GsiPoint(
    val id: String,
    val easting: Double,
    val northing: Double,
    val elevation: Double,
    val description: String = "",
    val raw: String = ""
)

object GsiDataParser {
    fun parseFile(source: String): List<GsiPoint> {
        val normalized = source.replace("\r\n", "\n").replace('\r', '\n')
            .trim { it == '\uFEFF' || it == '\u0000' || it == '\uFFFD' || it.isWhitespace() }
        if (normalized.isEmpty()) return emptyList()
        val records = Regex("(?=\\*11)").split(normalized).filter { it.contains("*11") }
        val parsed = records.mapNotNull { parseRecord(it) }
        if (parsed.isNotEmpty()) return parsed.distinctBy { it.id to it.raw }
        return normalized.lineSequence().mapNotNull { parseRecord(it) }.toList().distinctBy { it.id to it.raw }
    }

    fun parseRecord(record: String): GsiPoint? {
        parseDelimited(record)?.let { return it }
        val text = record.replace('\u0000', ' ').replace('\uFEFF', ' ')
            .replace('\uFFFD', ' ').trim()
        val words = mutableMapOf<Int, String>()
        val wordRegex = Regex("""(?:^|[\s*])\*?(11|21|22|31|71|81|82|83)[A-Z0-9.]*?([+\-])([^\s*]+)""")
        wordRegex.findAll(text).forEach { match ->
            val code = match.groupValues[1].toIntOrNull() ?: return@forEach
            val sign = if (match.groupValues[2] == "-") "-" else ""
            words[code] = sign + match.groupValues[3]
        }
        val classicId = Regex("""\*11\d{4}[+\-]([^\s*]+)""").find(text)?.groupValues?.get(1)
        val serialId = Regex("""(?:^|\s)0*([A-Za-z][A-Za-z0-9_.-]*)\+[^\s]*11\*""").find(text)?.groupValues?.get(1)
        val rawId = words[11] ?: classicId ?: serialId ?: return null
        val id = rawId.trim().trimStart('0').ifBlank { return null }
        if (id == "0") return null
        val e = words[81]?.toDoubleOrNull() ?: return null
        val n = words[82]?.toDoubleOrNull() ?: return null
        val h = words[83]?.toDoubleOrNull() ?: return null
        if (!e.isFinite() || !n.isFinite() || !h.isFinite() || (e == 0.0 && n == 0.0)) return null
        return GsiPoint(id, e / 1000.0, n / 1000.0, h / 1000.0,
            words[71]?.trimStart('0').orEmpty(), record)
    }

    private fun parseDelimited(record: String): GsiPoint? {
        val fields = when {
            record.contains(',') -> record.split(',')
            record.contains('\t') -> record.split('\t')
            record.contains(';') -> record.split(';')
            else -> return null
        }
        if (fields.size < 4) return null
        val id = fields[0].trim().trim { it == '\uFEFF' || it == '\u0000' || it == '\uFFFD' }
        if (id.isBlank() || id == "0" || id.equals("id", true) ||
            id.equals("point", true) || id.equals("pointid", true)) return null
        val x = fields[1].trim().toDoubleOrNull() ?: return null
        val y = fields[2].trim().toDoubleOrNull() ?: return null
        val z = fields[3].trim().toDoubleOrNull() ?: return null
        if (!x.isFinite() || !y.isFinite() || !z.isFinite() || (x == 0.0 && y == 0.0)) return null
        return GsiPoint(id, x, y, z, fields.getOrNull(4)?.trim().orEmpty(), record)
    }
}
