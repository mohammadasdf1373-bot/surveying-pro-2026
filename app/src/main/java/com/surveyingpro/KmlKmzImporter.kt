package com.surveyingpro

import android.content.ContentResolver
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.*

/** Converts KML/KMZ WGS84 geometry into the active drawing CRS before native import. */
object KmlKmzImporter {
    data class Result(val geoJson: String, val featureCount: Int)

    fun read(resolver: ContentResolver, uri: Uri, targetEpsg: Int): Result {
        require(targetEpsg == 4326 || targetEpsg == 3857 ||
            targetEpsg in 32601..32660 || targetEpsg in 32701..32760) {
            "سیستم مختصات نقشه (EPSG:$targetEpsg) برای ورود KML/KMZ پشتیبانی نمی‌شود. ابتدا CRS نقشه را تعیین کن."
        }
        val bytes = resolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IllegalArgumentException("فایل KML/KMZ خوانده نشد.")
        require(bytes.isNotEmpty()) { "فایل خالی است." }
        val kmlBytes = if (bytes.size >= 2 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()) {
            var selected: ByteArray? = null
            var first: ByteArray? = null
            ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (!entry.isDirectory && entry.name.endsWith(".kml", true)) {
                        val out = ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        var total = 0
                        while (true) {
                            val n = zip.read(buffer)
                            if (n <= 0) break
                            total += n
                            require(total <= 64 * 1024 * 1024) { "حجم doc.kml بیش از حد مجاز است." }
                            out.write(buffer, 0, n)
                        }
                        val current = out.toByteArray()
                        if (first == null) first = current
                        if (entry.name.substringAfterLast('/').equals("doc.kml", true)) {
                            selected = current
                            break
                        }
                    }
                    zip.closeEntry()
                }
            }
            selected ?: first ?: throw IllegalArgumentException("داخل KMZ فایل KML پیدا نشد.")
        } else bytes

        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            setExpandEntityReferences(false)
        }
        val document = factory.newDocumentBuilder().parse(ByteArrayInputStream(kmlBytes))
        val placemarks = document.getElementsByTagNameNS("*", "Placemark")
        val features = JSONArray()
        for (i in 0 until placemarks.length) {
            val placemark = placemarks.item(i) as? Element ?: continue
            val geometryElements = childElements(placemark).filter {
                localName(it) in setOf("Point", "LineString", "Polygon", "MultiGeometry")
            }
            if (geometryElements.isEmpty()) continue
            val geometries = geometryElements.mapNotNull { parseGeometry(it, targetEpsg) }
            if (geometries.isEmpty()) continue
            val geometry = if (geometries.size == 1) geometries.first()
                else JSONObject().put("type", "GeometryCollection").put("geometries", JSONArray(geometries))
            val properties = JSONObject()
            childElements(placemark).firstOrNull { localName(it) == "name" }?.textContent?.trim()
                ?.takeIf { it.isNotEmpty() }?.let { properties.put("name", it) }
            childElements(placemark).firstOrNull { localName(it) == "description" }?.textContent?.trim()
                ?.takeIf { it.isNotEmpty() }?.let { properties.put("description", it) }
            features.put(JSONObject().put("type", "Feature")
                .put("properties", properties).put("geometry", geometry))
        }
        require(features.length() > 0) { "هیچ Point، LineString یا Polygon قابل‌ورودی در فایل پیدا نشد." }
        val root = JSONObject().put("type", "FeatureCollection").put("features", features)
        return Result(root.toString(), features.length())
    }

    private fun parseGeometry(element: Element, epsg: Int): JSONObject? {
        return when (localName(element)) {
            "Point" -> {
                val coords = coordinateText(element) ?: return null
                val point = parsePosition(coords, epsg) ?: return null
                JSONObject().put("type", "Point").put("coordinates", point)
            }
            "LineString" -> {
                val coords = coordinateText(element) ?: return null
                val points = parsePositions(coords, epsg)
                if (points.length() < 2) null else JSONObject().put("type", "LineString").put("coordinates", points)
            }
            "Polygon" -> {
                val rings = JSONArray()
                val boundaries = descendants(element, "LinearRing")
                for (ring in boundaries) {
                    val coords = coordinateText(ring) ?: continue
                    val points = parsePositions(coords, epsg)
                    if (points.length() >= 4) rings.put(points)
                }
                if (rings.length() == 0) null else JSONObject().put("type", "Polygon").put("coordinates", rings)
            }
            "MultiGeometry" -> {
                val geometries = childElements(element).mapNotNull { parseGeometry(it, epsg) }
                if (geometries.isEmpty()) null else JSONObject().put("type", "GeometryCollection")
                    .put("geometries", JSONArray(geometries))
            }
            else -> null
        }
    }

    private fun coordinateText(element: Element): String? =
        descendants(element, "coordinates").firstOrNull()?.textContent?.trim()?.takeIf { it.isNotEmpty() }

    private fun parsePositions(text: String, epsg: Int): JSONArray {
        val result = JSONArray()
        text.trim().split(Regex("\\s+")).forEach { token ->
            parsePosition(token, epsg)?.let { result.put(it) }
        }
        return result
    }

    private fun parsePosition(token: String, epsg: Int): JSONArray? {
        val parts = token.trim().split(',')
        if (parts.size < 2) return null
        val lon = parts[0].toDoubleOrNull() ?: return null
        val lat = parts[1].toDoubleOrNull() ?: return null
        val z = parts.getOrNull(2)?.toDoubleOrNull() ?: 0.0
        if (!lon.isFinite() || !lat.isFinite() || !z.isFinite() || lon !in -180.0..180.0 || lat !in -90.0..90.0) return null
        val xy = when (epsg) {
            4326 -> lon to lat
            3857 -> {
                val r = 6378137.0
                val safeLat = lat.coerceIn(-85.05112878, 85.05112878)
                r * Math.toRadians(lon) to (r * ln(tan(Math.PI / 4.0 + Math.toRadians(safeLat) / 2.0)))
            }
            else -> wgs84ToUtm(lon, lat, epsg % 100, epsg in 32701..32760)
        }
        return JSONArray().put(xy.first).put(xy.second).put(z)
    }

    private fun wgs84ToUtm(lon: Double, lat: Double, zone: Int, south: Boolean): Pair<Double, Double> {
        require(zone in 1..60) { "زون UTM نامعتبر است." }
        val a = 6378137.0
        val eccSq = 0.0066943799901413165
        val k0 = 0.9996
        val phi = Math.toRadians(lat)
        val lambda = Math.toRadians(lon)
        val lambda0 = Math.toRadians(((zone - 1) * 6 - 180 + 3).toDouble())
        val eccPrimeSq = eccSq / (1.0 - eccSq)
        val n = a / sqrt(1.0 - eccSq * sin(phi).pow(2))
        val t = tan(phi).pow(2)
        val c = eccPrimeSq * cos(phi).pow(2)
        val aa = cos(phi) * (lambda - lambda0)
        val e2 = eccSq
        val e4 = e2 * e2
        val e6 = e4 * e2
        val m = a * ((1 - e2 / 4 - 3 * e4 / 64 - 5 * e6 / 256) * phi
            - (3 * e2 / 8 + 3 * e4 / 32 + 45 * e6 / 1024) * sin(2 * phi)
            + (15 * e4 / 256 + 45 * e6 / 1024) * sin(4 * phi)
            - (35 * e6 / 3072) * sin(6 * phi))
        val easting = 500000.0 + k0 * n * (aa + (1 - t + c) * aa.pow(3) / 6
            + (5 - 18 * t + t * t + 72 * c - 58 * eccPrimeSq) * aa.pow(5) / 120)
        var northing = k0 * (m + n * tan(phi) * (aa.pow(2) / 2
            + (5 - t + 9 * c + 4 * c * c) * aa.pow(4) / 24
            + (61 - 58 * t + t * t + 600 * c - 330 * eccPrimeSq) * aa.pow(6) / 720))
        if (south) northing += 10000000.0
        return easting to northing
    }

    private fun descendants(parent: Element, wanted: String): List<Element> {
        val result = mutableListOf<Element>()
        val nodes = parent.getElementsByTagNameNS("*", wanted)
        for (i in 0 until nodes.length) (nodes.item(i) as? Element)?.let { result.add(it) }
        return result
    }

    private fun childElements(parent: Element): List<Element> {
        val result = mutableListOf<Element>()
        val nodes = parent.childNodes
        for (i in 0 until nodes.length) (nodes.item(i) as? Element)?.let { result.add(it) }
        return result
    }

    private fun localName(element: Element): String =
        (element.localName ?: element.tagName.substringAfter(':')).substringAfter(':')
}
