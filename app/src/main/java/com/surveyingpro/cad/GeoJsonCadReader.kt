package com.surveyingpro.cad

import android.graphics.Color
import android.util.JsonReader
import android.util.JsonToken
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader

/**
 * Streaming GeoJSON bridge for geometry exported by the native uCAD engine.
 * It reads one feature at a time and writes directly into GeometryStore, so a
 * large DWG is never expanded into one giant JSONObject tree.
 */
object GeoJsonCadReader {
    private data class Geometry(
        val type: String,
        val coordinates: Any? = null,
        val children: List<Geometry> = emptyList()
    )

    private data class Properties(
        val layer: String = "0",
        val color: Int? = null,
        val text: String? = null,
        val textHeight: Double = 1.0,
        val rotation: Double = 0.0
    )

    fun read(file: File, onProgress: (Long) -> Unit = {}): GeometryStore {
        require(file.isFile && file.length() > 0L) { "خروجی هندسهٔ uCAD خالی است." }
        val store = GeometryStore()
        var features = 0
        FileInputStream(file).use { stream ->
            InputStreamReader(stream, Charsets.UTF_8).use { input ->
                JsonReader(input).use { json ->
                    json.isLenient = false
                    var rootGeometry: Geometry? = null
                    var rootProperties = Properties()
                    json.beginObject()
                    while (json.hasNext()) {
                        when (json.nextName()) {
                            "features" -> {
                                json.beginArray()
                                while (json.hasNext()) {
                                    val feature = readFeature(json)
                                    if (feature != null) {
                                        addGeometry(store, feature.first, feature.second)
                                        features++
                                    }
                                    if (features % 1000 == 0) onProgress(file.length())
                                }
                                json.endArray()
                            }
                            "geometry" -> rootGeometry = readGeometry(json)
                            "properties" -> rootProperties = readProperties(json)
                            else -> json.skipValue()
                        }
                    }
                    json.endObject()
                    rootGeometry?.let { addGeometry(store, it, rootProperties) }
                }
            }
        }
        if (store.size() == 0) {
            throw IllegalArgumentException("هیچ عارضهٔ هندسی قابل انتقال از خروجی uCAD پیدا نشد.")
        }
        return store
    }

    private fun readFeature(json: JsonReader): Pair<Geometry, Properties>? {
        var geometry: Geometry? = null
        var properties = Properties()
        json.beginObject()
        while (json.hasNext()) {
            when (json.nextName()) {
                "geometry" -> geometry = readGeometry(json)
                "properties" -> properties = readProperties(json)
                else -> json.skipValue()
            }
        }
        json.endObject()
        return geometry?.let { it to properties }
    }

    private fun readGeometry(json: JsonReader): Geometry? {
        if (json.peek() == JsonToken.NULL) {
            json.nextNull()
            return null
        }
        var type = ""
        var coordinates: Any? = null
        val children = ArrayList<Geometry>()
        json.beginObject()
        while (json.hasNext()) {
            when (json.nextName()) {
                "type" -> type = json.nextString()
                "coordinates" -> coordinates = readValue(json)
                "geometries" -> {
                    json.beginArray()
                    while (json.hasNext()) readGeometry(json)?.let(children::add)
                    json.endArray()
                }
                else -> json.skipValue()
            }
        }
        json.endObject()
        if (type.isBlank()) return null
        return Geometry(type, coordinates, children)
    }

    private fun readProperties(json: JsonReader): Properties {
        if (json.peek() != JsonToken.BEGIN_OBJECT) {
            json.skipValue()
            return Properties()
        }
        var layer = "0"
        var color: Int? = null
        var text: String? = null
        var height = 1.0
        var rotation = 0.0
        json.beginObject()
        while (json.hasNext()) {
            val key = json.nextName()
            when (key.lowercase()) {
                "layer", "layername", "layer_name" -> {
                    if (json.peek() == JsonToken.STRING) layer = json.nextString().ifBlank { "0" }
                    else json.skipValue()
                }
                "color", "truecolor", "true_color", "colorargb" -> {
                    color = readColor(json)
                }
                "text", "textcontent", "label", "contents" -> {
                    if (json.peek() == JsonToken.STRING) text = json.nextString()
                    else json.skipValue()
                }
                "textheight", "text_height", "height" -> {
                    if (json.peek() == JsonToken.NUMBER) height = json.nextDouble().takeIf { it.isFinite() } ?: 1.0
                    else json.skipValue()
                }
                "rotation", "rotationdegrees", "textrotationdegrees" -> {
                    if (json.peek() == JsonToken.NUMBER) rotation = json.nextDouble().takeIf { it.isFinite() } ?: 0.0
                    else json.skipValue()
                }
                else -> json.skipValue()
            }
        }
        json.endObject()
        return Properties(layer, color, text, height.coerceAtLeast(0.01), rotation)
    }

    private fun readColor(json: JsonReader): Int? {
        return when (json.peek()) {
            JsonToken.STRING -> parseColor(json.nextString())
            JsonToken.NUMBER -> parseColor(json.nextString())
            else -> { json.skipValue(); null }
        }
    }

    private fun parseColor(raw: String): Int? {
        val value = raw.trim()
        return try {
            when {
                value.startsWith("#") -> {
                    val hex = value.removePrefix("#")
                    when (hex.length) {
                        6 -> (0xFF000000L or hex.toLong(16)).toInt()
                        8 -> hex.toLong(16).toInt()
                        else -> null
                    }
                }
                value.startsWith("0x", true) -> value.substring(2).toLong(16).toInt()
                else -> {
                    val number = value.toLong()
                    when (number) {
                        1L -> Color.RED
                        2L -> Color.YELLOW
                        3L -> Color.GREEN
                        4L -> Color.CYAN
                        5L -> Color.BLUE
                        6L -> Color.MAGENTA
                        7L -> Color.WHITE
                        else -> if (number > 255L || number < 0L) number.toInt() else null
                    }
                }
            }
        } catch (_: Exception) { null }
    }

    private fun readValue(json: JsonReader): Any? = when (json.peek()) {
        JsonToken.BEGIN_ARRAY -> {
            val values = ArrayList<Any?>()
            json.beginArray()
            while (json.hasNext()) values.add(readValue(json))
            json.endArray()
            values
        }
        JsonToken.NUMBER -> json.nextDouble()
        JsonToken.STRING -> json.nextString()
        JsonToken.BOOLEAN -> json.nextBoolean()
        JsonToken.NULL -> { json.nextNull(); null }
        else -> { json.skipValue(); null }
    }

    private fun addGeometry(store: GeometryStore, geometry: Geometry, properties: Properties) {
        when (geometry.type.uppercase()) {
            "POINT" -> position(geometry.coordinates)?.let {
                store.add(entity(doubleArrayOf(it[0], it[1]), false, properties))
            }
            "MULTIPOINT" -> list(geometry.coordinates).forEach { point ->
                position(point)?.let { store.add(entity(doubleArrayOf(it[0], it[1]), false, properties)) }
            }
            "LINESTRING" -> addLine(store, positions(geometry.coordinates), false, properties)
            "MULTILINESTRING" -> list(geometry.coordinates).forEach { line ->
                addLine(store, positions(line), false, properties)
            }
            "POLYGON" -> addPolygon(store, list(geometry.coordinates), properties)
            "MULTIPOLYGON" -> list(geometry.coordinates).forEach { polygon ->
                addPolygon(store, list(polygon), properties)
            }
            "GEOMETRYCOLLECTION" -> geometry.children.forEach { addGeometry(store, it, properties) }
        }
    }

    private fun addPolygon(store: GeometryStore, rawRings: List<Any?>, properties: Properties) {
        val rings = rawRings.mapNotNull { ring -> positions(ring).takeIf { it.size >= 3 } }
        if (rings.isEmpty()) return
        val loops = rings.map { closeAndFlatten(it) }
        val outer = loops.first()
        store.add(CadEntity(
            xy = outer,
            closed = true,
            layer = properties.layer,
            colorArgb = properties.color,
            hatchLoops = loops,
            hatchSolid = true
        ))
    }

    private fun addLine(store: GeometryStore, points: List<DoubleArray>, closed: Boolean, properties: Properties) {
        if (points.size < 2) return
        store.add(entity(closeAndFlatten(points), closed, properties))
    }

    private fun entity(xy: DoubleArray, closed: Boolean, properties: Properties) = CadEntity(
        xy = xy,
        closed = closed,
        layer = properties.layer,
        colorArgb = properties.color,
        textContent = properties.text,
        textHeight = properties.textHeight,
        textRotationDegrees = properties.rotation
    )

    private fun closeAndFlatten(points: List<DoubleArray>): DoubleArray {
        val clean = ArrayList<DoubleArray>(points.size)
        points.forEach { point ->
            if (clean.isEmpty() || point[0] != clean.last()[0] || point[1] != clean.last()[1]) clean.add(point)
        }
        return DoubleArray(clean.size * 2).also { result ->
            clean.forEachIndexed { index, point ->
                result[index * 2] = point[0]
                result[index * 2 + 1] = point[1]
            }
        }
    }

    private fun positions(value: Any?): List<DoubleArray> =
        list(value).mapNotNull(::position)

    private fun position(value: Any?): DoubleArray? {
        val values = list(value)
        if (values.size < 2) return null
        val x = (values[0] as? Number)?.toDouble() ?: return null
        val y = (values[1] as? Number)?.toDouble() ?: return null
        if (!x.isFinite() || !y.isFinite()) return null
        return doubleArrayOf(x, y)
    }

    @Suppress("UNCHECKED_CAST")
    private fun list(value: Any?): List<Any?> = value as? List<Any?> ?: emptyList()
}
