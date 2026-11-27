package com.surveyingpro

import android.app.Activity
import android.os.Bundle
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.Manifest
import android.content.pm.PackageManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.JavascriptInterface
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.*
import android.widget.*
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.*

data class SurveyPoint(
    val id: String,
    val e: String,       // مقدار خام GSI؛ بدون تقسیم یا تغییر
    val n: String,
    val h: String,
    val raw: String
) {
    // مقادیر Wordهای مختصات در این قالب GSI بر حسب میلی‌متر ذخیره شده‌اند.
    // برای محاسبات نقشه و DXF به متر تبدیل می‌شوند؛ رشته خام در e/n/h حفظ می‌شود.
    fun east() = e.toDoubleOrNull() ?: 0.0
    fun north() = n.toDoubleOrNull() ?: 0.0
    fun elev() = h.toDoubleOrNull() ?: 0.0
}

data class Vertex(val e: Double, val n: Double, val h: Double = 0.0)

data class DesignSurface(
    val start: Vertex,
    val end: Vertex,
    val leftWidth: Double,
    val rightWidth: Double
)

class MainActivity : Activity() {

    private lateinit var usb: UsbManager
    private var port: UsbSerialPort? = null
    private var readThread: Thread? = null

    private val points = mutableListOf<SurveyPoint>()
    private val lines = mutableListOf<MutableList<Vertex>>()
    private var activeLine = mutableListOf<Vertex>()
    private val buffer = StringBuilder()

    // سطح طراحی: محور بین دو نقطه سه‌بعدی؛ تراز در عرض ثابت است.
    private var designSurface: DesignSurface? = null
    private var surfaceControlActive = false

    private lateinit var status: TextView
    private lateinit var pointList: TextView
    private lateinit var plot: PlotView
    private lateinit var mapContainer: FrameLayout

    private enum class DrawMode { POINTS, FREE }
    private var drawMode = DrawMode.POINTS
    private var snapEnabled = true
    private val action = "com.surveyingpro.USB_PERMISSION"

    companion object {
        private const val PICK_GSI = 1001
        private const val SAVE_CSV = 1002
        private const val SAVE_DXF = 1003
        private const val PICK_DXF = 1004
        private const val GPS_PERMISSION = 1005
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        usb = getSystemService(USB_SERVICE) as UsbManager

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(10, 10, 10, 10)
            setBackgroundColor(Color.rgb(10, 16, 29))
        }

        status = TextView(this).apply {
            text = "Surveying Pro آماده است"
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(12, 14, 12, 14)
            setBackgroundColor(Color.rgb(25, 38, 58))
        }
        root.addView(status)

        addRow(root,
            "باز کردن فایل GSI" to { openGsi() },
            "اتصال توتال‌استیشن" to { connectUsb() },
            "قطع اتصال" to { disconnectUsb() }
        )
        addRow(root,
            "تعریف سطح طراحی" to { configureDesignSurface() },
            "شروع کنترل سطح" to { startSurfaceControl() },
            "توقف کنترل" to { stopSurfaceControl() }
        )
        addRow(root,
            "انتخاب نقاط" to {
                drawMode = DrawMode.POINTS
                plot.mode = PlotView.Mode.POINTS
                status.text = "حالت انتخاب نقاط: نقاط برداشت‌شده را لمس کن."
            },
            "ترسیم آزاد" to {
                drawMode = DrawMode.FREE
                plot.mode = PlotView.Mode.FREE
                status.text = "حالت ترسیم آزاد: برای ایجاد رأس‌ها روی نقشه لمس کن."
            }
        )
        addRow(root,
            "پایان خط" to { finishLine() },
            "بستن محدوده" to { closeLine() },
            "Undo" to { undo() }
        )
        addRow(root,
            "پاک‌کردن خطوط" to {
                lines.clear()
                activeLine.clear()
                plot.setData(points, lines, activeLine, designSurface)
                status.text = "خطوط پاک شدند؛ نقاط حفظ شدند."
            },
            "نقشه جدید" to { newDrawing() },
            "Snap روشن/خاموش" to {
                snapEnabled = !snapEnabled
                plot.snapEnabled = snapEnabled
                status.text = if (snapEnabled) "اسنپ به نقاط روشن است." else "اسنپ خاموش است."
            }
        )
        addRow(root,
            "ورود DXF" to { openDxf() },
            "موقعیت من (GPS)" to { openGpsMap() },
            "بازگشت به نقشه CAD" to { showCadView() },
            "خروجی DXF" to { requestDxf() }
        )
        addRow(root,
            "خروجی CSV" to { requestCsv() },
            "نمایش همه" to { plot.fitToDataPublic() }
        )

        plot = PlotView(this)
        plot.snapEnabled = snapEnabled
        plot.onPointTap = { point ->
            if (drawMode == DrawMode.POINTS) addVertex(Vertex(point.east(), point.north(), point.elev()))
        }
        plot.onFreeTap = { vertex ->
            if (drawMode == DrawMode.FREE) addVertex(vertex)
        }
        mapContainer = FrameLayout(this)
        mapContainer.addView(plot, FrameLayout.LayoutParams(-1, -1))
        root.addView(mapContainer, LinearLayout.LayoutParams(-1, 0, 1f))

        pointList = TextView(this).apply { textSize = 11f; setTextColor(Color.LTGRAY); setPadding(8, 8, 8, 8) }
        val scroll = ScrollView(this).apply { addView(pointList) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, dp(115)))

        setContentView(root)
        refresh()
    }

    private fun addRow(root: LinearLayout, vararg items: Pair<String, () -> Unit>) {
        val row = LinearLayout(this)
        items.forEach { item ->
            row.addView(Button(this).apply {
                text = item.first
                textSize = 10f
                isAllCaps = false
                setTextColor(Color.WHITE)
                backgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(35, 75, 112))
                setPadding(2, 4, 2, 4)
                setOnClickListener { item.second.invoke() }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        root.addView(row)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun configureDesignSurface() {
        val fields = listOf(
            "E نقطه اول (متر)", "N نقطه اول (متر)", "Z نقطه اول (متر)",
            "E نقطه دوم (متر)", "N نقطه دوم (متر)", "Z نقطه دوم (متر)",
            "عرض سطح به سمت چپ محور (متر)", "عرض سطح به سمت راست محور (متر)"
        )
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(6), dp(18), dp(6))
        }
        val editors = fields.map { label ->
            val caption = TextView(this).apply {
                text = label
                setTextColor(Color.LTGRAY)
                textSize = 12f
                setPadding(0, dp(7), 0, dp(2))
            }
            val edit = makeNumberField(label)
            layout.addView(caption)
            layout.addView(edit, LinearLayout.LayoutParams(-1, dp(46)))
            edit
        }
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle("تعریف سطح طراحی سه‌بعدی")
            .setMessage("دو نقطه، محور و شیب طولی را مشخص می‌کنند. سطح در عرض کاملاً افقی است.")
            .setView(ScrollView(this).apply { addView(layout) })
            .setNegativeButton("انصراف", null)
            .setPositiveButton("ذخیره سطح", null)
            .create()        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val values = editors.map { it.text.toString().trim().replace(',', '.').toDoubleOrNull() }
                val bad = values.indexOfFirst { it == null || !it.isFinite() }
                if (bad >= 0) {
                    editors[bad].error = "عدد معتبر وارد کن"
                    return@setOnClickListener
                }
                val v = values.map { it!! }
                val length = hypot(v[3] - v[0], v[4] - v[1])
                if (length < 0.001) {
                    editors[3].error = "دو نقطه نباید مختصات افقی یکسان داشته باشند"
                    return@setOnClickListener
                }
                if (v[6] < 0.0 || v[7] < 0.0 || v[6] + v[7] <= 0.0) {
                    editors[6].error = "عرض‌ها باید مثبت یا صفر باشند و مجموعشان بیشتر از صفر باشد"
                    return@setOnClickListener
                }
                designSurface = DesignSurface(
                    Vertex(v[0], v[1], v[2]),
                    Vertex(v[3], v[4], v[5]),
                    v[6], v[7]
                )
                surfaceControlActive = false
                plot.setData(points, lines, activeLine, designSurface)
                plot.resetView()
                dialog.dismiss()
                status.text = "سطح طراحی ذخیره شد | طول محور: ${formatMeters(length)} متر | چپ: ${formatMeters(v[6])} متر | راست: ${formatMeters(v[7])} متر"
            }
        }
        dialog.show()
    }

    private fun startSurfaceControl() {
        if (designSurface == null) {
            status.text = "ابتدا با گزینه «تعریف سطح طراحی» دو نقطه و عرض‌ها را وارد کن."
            return
        }
        surfaceControlActive = true
        status.text = "کنترل سطح فعال است. برداشت بعدی از توتال‌استیشن با سطح طراحی مقایسه می‌شود."
    }

    private fun stopSurfaceControl() {
        surfaceControlActive = false
        status.text = "کنترل سطح متوقف شد."
    }

    private fun surfaceResultFor(point: SurveyPoint): String {
        val surface = designSurface ?: return "سطح طراحی تعریف نشده است."
        val a = surface.start
        val b = surface.end
        val dx = b.e - a.e
        val dy = b.n - a.n
        val length = hypot(dx, dy)
        if (length < 0.001) return "خطای سطح طراحی: طول محور صفر است."

        val pe = point.east() - a.e
        val pn = point.north() - a.n
        val stationRatio = (pe * dx + pn * dy) / (length * length)
        val leftOffset = pe * (-dy / length) + pn * (dx / length)
        val station = stationRatio * length
        val designZ = a.h + stationRatio * (b.h - a.h)
        val correctionCm = (designZ - point.elev()) * 100.0
        val side = when {
            leftOffset > 0.005 -> "چپ"
            leftOffset < -0.005 -> "راست"
            else -> "روی محور"
        }
        val inLength = stationRatio >= -0.0001 && stationRatio <= 1.0001
        val inWidth = leftOffset <= surface.leftWidth + 0.0001 &&
            leftOffset >= -surface.rightWidth - 0.0001
        val correctionText = when {
            correctionCm > 0.05 -> "باید ${formatMeters(abs(correctionCm))} سانتی‌متر بالا بیاید"
            correctionCm < -0.05 -> "باید ${formatMeters(abs(correctionCm))} سانتی‌متر پایین برود"
            else -> "تراز نقطه با سطح طراحی منطبق است"
        }
        val boundaryWarning = if (!inLength || !inWidth) {
            "\nهشدار: نقطه خارج از محدوده تعریف‌شده سطح است."
        } else ""
        return "برداشت نقطه ${point.id}\nموقعیت طولی از ابتدای محور: ${formatMeters(station)} متر\nفاصله عمود از محور: ${formatMeters(abs(leftOffset))} متر به سمت $side\nتراز طراحی: ${formatMeters(designZ)} متر\nتراز برداشت: ${formatMeters(point.elev())} متر\nاختلاف اصلاح: ${formatMeters(abs(correctionCm))} سانتی‌متر\n$correctionText$boundaryWarning"
    }

    private fun makeNumberField(label: String, hint: String = ""): EditText {
        return EditText(this).apply {
            this.hint = if (hint.isBlank()) label else hint
            setTextColor(Color.BLACK)
            setHintTextColor(Color.DKGRAY)
            textSize = 16f
            setSingleLine(true)
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(6).toFloat()
                setStroke(dp(1), Color.rgb(175, 190, 205))
            }
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                android.text.InputType.TYPE_NUMBER_FLAG_SIGNED or
                android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
    }

    private fun openGsi() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, PICK_GSI)
    }

    private fun openDxf() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, PICK_DXF)
    }

    private fun importDxf(uri: Uri) {
        val source = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            ?: throw Exception("فایل DXF خوانده نشد.")
        val rows = source.replace("\r", "").lines()
        val pairs = mutableListOf<Pair<Int, String>>()
        var i = 0
        while (i + 1 < rows.size) {
            val code = rows[i].trim().toIntOrNull()
            if (code != null) pairs.add(code to rows[i + 1].trim())
            i += 2
        }
        val importedPoints = mutableListOf<SurveyPoint>()
        val importedLines = mutableListOf<MutableList<Vertex>>()
        var index = 0
        var pointNumber = 1
        while (index < pairs.size) {
            if (pairs[index].first != 0) { index++; continue }
            val entity = pairs[index].second.uppercase(Locale.US)
            index++
            val data = mutableListOf<Pair<Int, String>>()
            while (index < pairs.size && pairs[index].first != 0) {
                data.add(pairs[index]); index++
            }
            fun value(code: Int): Double? = data.firstOrNull { it.first == code }?.second?.toDoubleOrNull()
            when (entity) {
                "POINT" -> {
                    val e = value(10); val n = value(20); val z = value(30) ?: 0.0
                    if (e != null && n != null) importedPoints.add(SurveyPoint("DXF${pointNumber++}", e.toString(), n.toString(), z.toString(), "DXF"))
                }
                "LINE" -> {
                    val x1 = value(10); val y1 = value(20); val z1 = value(30) ?: 0.0
                    val x2 = value(11); val y2 = value(21); val z2 = value(31) ?: 0.0
                    if (x1 != null && y1 != null && x2 != null && y2 != null) importedLines.add(mutableListOf(Vertex(x1,y1,z1), Vertex(x2,y2,z2)))
                }
                "LWPOLYLINE" -> {
                    val xs = data.filter { it.first == 10 }.mapNotNull { it.second.toDoubleOrNull() }
                    val ys = data.filter { it.first == 20 }.mapNotNull { it.second.toDoubleOrNull() }
                    val z = value(38) ?: 0.0
                    val vertices = xs.zip(ys).map { Vertex(it.first,it.second,z) }.toMutableList()
                    if (vertices.size >= 2) {
                        val closed = ((data.firstOrNull { it.first == 70 }?.second?.toIntOrNull() ?: 0) and 1) != 0
                        if (closed && vertices.first() != vertices.last()) vertices.add(vertices.first())
                        importedLines.add(vertices)
                    }
                }
            }
        }
        if (importedPoints.isEmpty() && importedLines.isEmpty()) throw Exception("موجودیت پشتیبانی‌شده‌ای پیدا نشد (POINT، LINE، LWPOLYLINE).")
        points.addAll(importedPoints)
        lines.addAll(importedLines)
        refresh()
        plot.resetView()
        status.text = "DXF وارد شد | نقاط: ${importedPoints.size} | خطوط: ${importedLines.size}"
    }

    private var gpsWebView: WebView? = null
    private var latestGpsLocation: Location? = null
    private var gpsLocationListener: LocationListener? = null

    private fun openGpsMap() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), GPS_PERMISSION)
            return
        }
        showGpsMap()
    }

    private fun showGpsMap() {
        val web = gpsWebView ?: WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = WebViewClient()
            addJavascriptInterface(object {
                @JavascriptInterface fun pageReady() {
                    runOnUiThread { latestGpsLocation?.let { updateGpsMap(it) } }
                }
            }, "AndroidBridge")
        }.also { gpsWebView = it }

        if (web.parent == null) mapContainer.addView(web, FrameLayout.LayoutParams(-1, -1))
        val html = """
            <!doctype html><html><head><meta name="viewport" content="width=device-width, initial-scale=1.0">
            <link rel="stylesheet" href="https://unpkg.com/leaflet@1.9.4/dist/leaflet.css">
            <style>html,body,#map{height:100%;width:100%;margin:0;background:#101a2b}</style>
            <script src="https://unpkg.com/leaflet@1.9.4/dist/leaflet.js"></script></head>
            <body><div id="map"></div><script>
            const map=L.map('map').setView([35.7,51.4],5);
            L.tileLayer('https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/{z}/{y}/{x}',{maxZoom:19,attribution:'Tiles © Esri — Source: Esri, Maxar, Earthstar Geographics'}).addTo(map);
            let marker=null,circle=null;
            window.updateUserLocation=function(lat,lon,acc){
              if(marker)map.removeLayer(marker);if(circle)map.removeLayer(circle);
              marker=L.marker([lat,lon]).addTo(map).bindPopup('موقعیت گوشی شما').openPopup();
              circle=L.circle([lat,lon],{radius:acc,color:'#287bff',fillOpacity:0.12}).addTo(map);
              map.setView([lat,lon],17);
            };
            setTimeout(()=>{if(window.AndroidBridge)AndroidBridge.pageReady();},700);
            </script></body></html>
        """.trimIndent()
        plot.visibility = View.GONE
        web.visibility = View.VISIBLE
        web.loadDataWithBaseURL("https://www.openstreetmap.org", html, "text/html", "UTF-8", null)
        mapContainer.post { web.evaluateJavascript("map.invalidateSize();", null) }        startGpsUpdates()
        status.text = "در حال نمایش موقعیت گوشی روی نقشه"
    }

    private fun showCadView() {
        gpsWebView?.visibility = View.GONE
        plot.visibility = View.VISIBLE
        stopGpsUpdates()
        status.text = "نمای نقشه‌برداری CAD"
    }

    private fun updateGpsMap(location: Location) {
        gpsWebView?.evaluateJavascript("window.updateUserLocation(${location.latitude},${location.longitude},${location.accuracy});", null)
        status.text = String.format(Locale.US, "GPS: %.6f, %.6f | دقت %.1f متر", location.latitude, location.longitude, location.accuracy)
    }

    private fun startGpsUpdates() {
        val manager = getSystemService(LOCATION_SERVICE) as LocationManager
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) { latestGpsLocation = location; updateGpsMap(location) }
        }
        gpsLocationListener = listener
        try {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                manager.getLastKnownLocation(LocationManager.GPS_PROVIDER)?.let { latestGpsLocation = it }
                manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 1f, listener)
            }
            if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                manager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)?.let {
                    if (latestGpsLocation == null || it.accuracy < latestGpsLocation!!.accuracy) latestGpsLocation = it
                }
                manager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 2000L, 2f, listener)
            }
            latestGpsLocation?.let { updateGpsMap(it) }
        } catch (_: SecurityException) { status.text = "دسترسی موقعیت داده نشده است." }
    }

    private fun stopGpsUpdates() {
        val manager = getSystemService(LOCATION_SERVICE) as LocationManager
        gpsLocationListener?.let { try { manager.removeUpdates(it) } catch (_: Exception) {} }
        gpsLocationListener = null
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == GPS_PERMISSION) {
            if (grantResults.any { it == PackageManager.PERMISSION_GRANTED }) showGpsMap()
            else status.text = "برای نمایش موقعیت، مجوز GPS لازم است."
        }
    }

    private fun requestCsv() {
        if (points.isEmpty()) {
            status.text = "نقطه‌ای برای خروجی وجود ندارد."
            return
        }
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/csv"
            putExtra(Intent.EXTRA_TITLE, "survey_points.csv")
        }
        startActivityForResult(intent, SAVE_CSV)
    }

    private fun requestDxf() {
        if (points.isEmpty() && lines.isEmpty() && activeLine.isEmpty()) {
            status.text = "اطلاعاتی برای خروجی وجود ندارد."
            return
        }
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/dxf"
            putExtra(Intent.EXTRA_TITLE, "survey_drawing.dxf")
        }
        startActivityForResult(intent, SAVE_DXF)
    }

    @Deprecated("Use Activity Result API in a future update")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        try {
            when (requestCode) {
                PICK_GSI -> importGsi(uri)
                PICK_DXF -> importDxf(uri)
                SAVE_CSV -> writeUri(uri, makeCsv())
                SAVE_DXF -> writeUri(uri, makeDxf())
            }
        } catch (e: Exception) {
            status.text = "خطا: ${e.message}"
        }
    }

    private fun writeUri(uri: Uri, content: String) {
        contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use {
            it.write(content)
        } ?: throw Exception("امکان نوشتن در محل انتخاب‌شده وجود ندارد.")
        status.text = "فایل با موفقیت در محل انتخاب‌شده ذخیره شد."
    }

    // GSI: هر رکورد اندازه‌گیری با *11 شروع می‌شود.
    // شناسه از اولین کلمه و مختصات از Wordهای 81، 82 و 83 استخراج می‌شوند.
    // مقادیر رشته‌ای خام نگه داشته می‌شوند؛ هیچ ضریب مقیاسی اعمال نمی‌شود.
    private fun importGsi(uri: Uri) {
        val text = contentResolver.openInputStream(uri)
            ?.bufferedReader(Charsets.US_ASCII)?.use { it.readText() }
            ?: throw Exception("فایل خوانده نشد.")

        val imported = mutableListOf<SurveyPoint>()
        for (line in text.lineSequence()) {
            val tokens = line.trim().split(Regex("\\s+"))
            if (tokens.isEmpty() || !tokens[0].startsWith("*11")) continue

            val idMatch = Regex("""^\*11\d{4}[+-](\d+)$""").find(tokens[0]) ?: continue
            val id = idMatch.groupValues[1].trimStart('0').ifEmpty { "0" }
            val words = mutableMapOf<Int, String>()

            for (token in tokens.drop(1)) {
                val m = Regex("""^(\d{2})[^+-]*([+-])(\d+)$""").find(token) ?: continue
                val code = m.groupValues[1].toIntOrNull() ?: continue
                val sign = m.groupValues[2]
                val digits = m.groupValues[3]
                words[code] = (if (sign == "-") "-" else "") + digits
            }

            val e = words[81] ?: continue
            val n = words[82] ?: continue
            val h = words[83] ?: continue
            // رکورد S (جهت‌گیری) معمولاً مختصات صفر دارد؛ نقطه برداشت واقعی نیست.
            if (id == "0" || id == "S") continue

            imported.add(SurveyPoint(id, e, n, h, line))
        }

        if (imported.isEmpty()) {
            status.text = "نقطه مختصات‌داری در فایل پیدا نشد."
            return
        }

        points.clear()
        points.addAll(imported)
        surfaceControlActive = false
        
        lines.clear()
        activeLine.clear()
        refresh()
        plot.resetView()
        status.text = "تعداد ${points.size} نقطه از GSI وارد شد."
    }

    private fun newDrawing() {
        points.clear()
        surfaceControlActive = false
        
        lines.clear()
        activeLine.clear()
        buffer.clear()
        refresh()
        plot.resetView()
        status.text = "نقشه جدید ایجاد شد؛ نقاط و خطوط قبلی پاک شدند."
    }

    private fun addVertex(vertex: Vertex) {
        // جلوگیری از افزودن دوباره همان رأس پشت سر هم
        val previous = activeLine.lastOrNull()
        if (previous == null || previous.e != vertex.e || previous.n != vertex.n) {
            activeLine.add(vertex)
            plot.invalidate()
        }
        status.text = "رأس‌های خط جاری: ${activeLine.size} — برای قطع خط «پایان خط» را بزن."
    }

    private fun finishLine() {
        if (activeLine.size < 2) {
            status.text = "برای تشکیل خط حداقل دو رأس لازم است."
            return
        }
        lines.add(activeLine.toMutableList())
        activeLine = mutableListOf()
        plot.setData(points, lines, activeLine)
        status.text = "خط پایان یافت. برای خط بعدی دوباره نقاط را انتخاب یا ترسیم کن."
    }

    private fun closeLine() {
        if (activeLine.size < 3) {
            status.text = "برای بستن محدوده حداقل سه رأس لازم است."
            return
        }
        val first = activeLine.first()
        val last = activeLine.last()
        if (first.e != last.e || first.n != last.n) activeLine.add(first)
        lines.add(activeLine.toMutableList())
        activeLine = mutableListOf()
        plot.setData(points, lines, activeLine)
        status.text = "محدوده بسته شد."
    }

    private fun undo() {
        when {
            activeLine.isNotEmpty() -> activeLine.removeAt(activeLine.lastIndex)
            lines.isNotEmpty() -> lines.removeAt(lines.lastIndex)
        }
        plot.setData(points, lines, activeLine)
        status.text = "آخرین رأس یا خط برگشت داده شد."
    }

    private fun refresh() {
        pointList.text = points.joinToString("\n") {
            "نقطه ${it.id}   E=${formatMeters(it.east())}   N=${formatMeters(it.north())}   H=${formatMeters(it.elev())}"
        }
        plot.setData(points, lines, activeLine)
        status.text = "تعداد نقاط: ${points.size} | خطوط تمام‌شده: ${lines.size}"
    }

    private fun formatMeters(value: Double): String = String.format(Locale.US, "%.3f", value)

    private fun makeCsv(): String {
        return buildString {
            append("Point,Easting,Northing,Elevation\n")            points.forEach {
                append("${it.id},${formatMeters(it.east())},${formatMeters(it.north())},${formatMeters(it.elev())}\n")
            }
        }
    }

    private fun dxfNumber(value: Double): String =
        String.format(Locale.US, "%.6f", value)

    private fun makeDxf(): String {
        val out = StringBuilder()
        out.append("0\nSECTION\n2\nHEADER\n0\nENDSEC\n")
        out.append("0\nSECTION\n2\nENTITIES\n")

        // Visible point marker geometry and point labels on separate DXF layers.
        val numericPoints = points.mapNotNull { p ->
            val e = p.east()
            val n = p.north()
            Triple(p, e, n)
        }
        val spanE = if (numericPoints.isEmpty()) 1.0 else
            (numericPoints.maxOf { it.second } - numericPoints.minOf { it.second }).coerceAtLeast(1.0)
        val spanN = if (numericPoints.isEmpty()) 1.0 else
            (numericPoints.maxOf { it.third } - numericPoints.minOf { it.third }).coerceAtLeast(1.0)
        val markerRadius = max(spanE, spanN) * 0.004
        val labelHeight = max(spanE, spanN) * 0.012

        numericPoints.forEach { item ->
            val p = item.first
            out.append("0\nPOINT\n8\nPOINTS\n")
            out.append("10\n${dxfNumber(item.second)}\n20\n${dxfNumber(item.third)}\n30\n${dxfNumber(p.elev())}\n")
            out.append("0\nCIRCLE\n8\nPOINT_MARKERS\n")
            out.append("10\n${dxfNumber(item.second)}\n20\n${dxfNumber(item.third)}\n30\n${dxfNumber(p.elev())}\n")
            out.append("40\n${dxfNumber(markerRadius)}\n")
            out.append("0\nTEXT\n8\nLABELS\n")
            out.append("10\n${dxfNumber(item.second)}\n20\n${dxfNumber(item.third + markerRadius * 1.5)}\n30\n${dxfNumber(p.elev())}\n")
            out.append("40\n${dxfNumber(labelHeight.coerceAtLeast(markerRadius * 2.0))}\n")
            out.append("1\n${p.id}\n")
        }

        // هر پلی‌لاین یک موجودیت مستقل است؛ خطوط به هم وصل نمی‌شوند.
        val allLines = lines.toList() + if (activeLine.size >= 2) listOf(activeLine) else emptyList()
        allLines.forEach { line ->
            out.append("0\nLWPOLYLINE\n8\nLINES\n")
            out.append("90\n${line.size}\n")
            out.append("70\n0\n")
            line.forEach { v ->
                out.append("10\n${dxfNumber(v.e)}\n20\n${dxfNumber(v.n)}\n")
            }
        }

        out.append("0\nENDSEC\n0\nEOF\n")
        return out.toString()
    }

    // USB SERIAL: دریافت زنده و استخراج Wordهای مختصات بدون تقسیم مقیاس
    private fun connectUsb() {
        val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usb)
        if (drivers.isEmpty()) {
            status.text = "مبدل USB-Serial پیدا نشد."
            return
        }
        val driver = drivers[0]
        if (!usb.hasPermission(driver.device)) {
            val pi = android.app.PendingIntent.getBroadcast(
                this, 0, Intent(action),
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_MUTABLE
            )
            val receiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    unregisterReceiver(this)
                    if (intent?.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) == true) {
                        openDriver(driver)
                    } else status.text = "مجوز USB داده نشد."
                }
            }
            registerReceiver(receiver, android.content.IntentFilter(action))
            usb.requestPermission(driver.device, pi)
        } else openDriver(driver)
    }

    private fun disconnectUsb() {
        readThread?.interrupt()
        readThread = null
        try { port?.close() } catch (_: Exception) {}
        port = null
        status.text = "اتصال توتال‌استیشن قطع شد."
    }

    private fun openDriver(driver: com.hoho.android.usbserial.driver.UsbSerialDriver) {
        try {
            val connection = usb.openDevice(driver.device)
                ?: throw Exception("باز کردن USB ناموفق بود.")
            val p = driver.ports[0]
            p.open(connection)
            p.setParameters(9600, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            port = p
            status.text = "USB متصل شد؛ 9600 / 8-N-1"
            startReading(p)
        } catch (e: Exception) {
            status.text = "خطای اتصال: ${e.message}"
        }
    }

    private fun startReading(p: UsbSerialPort) {
        readThread?.interrupt()
        readThread = thread(start = true) {
            val bytes = ByteArray(512)
            while (!Thread.currentThread().isInterrupted) {
                try {
                    val count = p.read(bytes, 300)
                    if (count > 0) {
                        val received = String(bytes, 0, count, Charsets.US_ASCII)
                        runOnUiThread { consume(received) }
                    }
                } catch (e: Exception) {
                    runOnUiThread { status.text = "ارتباط قطع شد: ${e.message}" }
                    break
                }
            }
        }
    }

    // داده سریال ممکن است با CR، LF یا CRLF تمام شود؛ هر سه حالت پشتیبانی می‌شوند.
    private fun consume(s: String) {
        buffer.append(s)
        while (true) {
            val cr = buffer.indexOf("\r")
            val lf = buffer.indexOf("\n")
            val index = when {
                cr < 0 -> lf
                lf < 0 -> cr
                else -> minOf(cr, lf)
            }
            if (index < 0) break

            val line = buffer.substring(0, index).trim()
            val delimiter = buffer[index]
            buffer.delete(0, index + 1)
            if (delimiter == '\r' && buffer.startsWith("\n")) buffer.deleteCharAt(0)
            if (line.isNotBlank()) processRecord(line)
        }

        // اگر پایان خط ارسال نشود، شروع رکورد بعدی GSI مرز رکورد قبلی است.
        val nextRecord = buffer.indexOf("*11", 1)
        if (nextRecord > 0 && buffer.substring(0, nextRecord).contains("*11")) {
            val previous = buffer.substring(0, nextRecord).trim()
            buffer.delete(0, nextRecord)
            if (previous.isNotBlank()) processRecord(previous)
        }
        if (buffer.length > 12000) {
            val preview = buffer.take(100).toString()
            buffer.delete(0, buffer.length)
            runOnUiThread { status.text = "داده دریافت شد ولی قالب رکورد شناخته نشد: $preview" }
        }
    }

    private fun processRecord(line: String) {
        val record = line.trim()
        val start = record.indexOf("*11")
        if (start < 0) {
            if (record.isNotBlank()) {
                val preview = record.take(90)
                runOnUiThread { status.text = "داده از توتال‌استیشن رسید، اما GSI نیست: $preview" }
            }
            return
        }

        val recordText = record.substring(start)
        val tokens = recordText.split(Regex("\\s+")).filter { it.isNotBlank() }
        val idMatch = Regex("""^\*11\d{4}[+-](\d+)$""").find(tokens.firstOrNull().orEmpty())
        if (idMatch == null) {
            runOnUiThread { status.text = "رکورد GSI دریافت شد؛ قالب شماره نقطه قابل تشخیص نیست: \${record.take(90)}" }
            return
        }
        val id = idMatch.groupValues[1].trimStart('0').ifEmpty { "0" }
        if (id == "0") return

        val words = mutableMapOf<Int, String>()
        val wordRegex = Regex("""(?:^|\s)(81|82|83)[^+\-\s]*([+\-])(\d+)""")
        wordRegex.findAll(recordText).forEach { match ->
            val code = match.groupValues[1].toInt()
            val sign = match.groupValues[2]
            val digits = match.groupValues[3]
            words[code] = (if (sign == "-") "-" else "") + digits
        }

        val e = words[81]
        val n = words[82]
        val h = words[83]
        if (e == null || n == null || h == null) {
            runOnUiThread {
                status.text = "رکورد $id دریافت شد، اما مختصات کامل نیست (81/82/83): \${record.take(110)}"
            }
            return
        }

        val measuredPoint = SurveyPoint(id, e, n, h, record)
        points.add(measuredPoint)
        val surfaceMessage = if (surfaceControlActive) surfaceResultFor(measuredPoint) else null
        runOnUiThread {
            pointList.text = points.takeLast(30).joinToString("\n") {
                "نقطه \${it.id}   E=\${formatMeters(it.east())} m   N=\${formatMeters(it.north())} m   H=\${formatMeters(it.elev())} m"
            }
            plot.setData(points, lines, activeLine)
            status.text = surfaceMessage ?: "نقطه $id ثبت شد | مجموع نقاط: \${points.size}"
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        stopGpsUpdates()
        gpsWebView?.destroy()
        readThread?.interrupt()
        try { port?.close() } catch (_: Exception) {}
    }
}

class PlotView(context: Context) : View(context) {

    enum class Mode { POINTS, FREE }
    var mode = Mode.POINTS
    var snapEnabled = true
    var onPointTap: ((SurveyPoint) -> Unit)? = null
    var onFreeTap: ((Vertex) -> Unit)? = null

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var surveyPoints: List<SurveyPoint> = emptyList()
    private var finishedLines: List<List<Vertex>> = emptyList()
    private var currentLine: List<Vertex> = emptyList()
    private var designSurface: DesignSurface? = null

    // World/screen transform. Coordinates stay raw; only screen rendering is scaled.
    private var centerE = 0.0
    private var centerN = 0.0
    private var baseScale = 1f
    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f
    private var initialized = false
    private var lastX = 0f
    private var lastY = 0f
    private var moved = false

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val oldZoom = zoom
                zoom = (zoom * detector.scaleFactor).coerceIn(0.15f, 100f)
                val factor = zoom / oldZoom
                panX = detector.focusX - (detector.focusX - panX) * factor
                panY = detector.focusY - (detector.focusY - panY) * factor
                invalidate()
                return true
            }
        }
    )

    fun setData(points: List<SurveyPoint>, lines: List<List<Vertex>>, active: List<Vertex>, surface: DesignSurface? = null) {
        val hadNoPoints = surveyPoints.isEmpty()
        surveyPoints = points.toList()
        finishedLines = lines.map { it.toList() }
        currentLine = active.toList()
        designSurface = surface
        if (!initialized && (surveyPoints.isNotEmpty() || designSurface != null)) fitToData()
        if (hadNoPoints && (surveyPoints.isNotEmpty() || designSurface != null)) fitToData()
        invalidate()
    }

    fun resetView() {
        initialized = false
        zoom = 1f
        panX = 0f
        panY = 0f
        fitToData()
        invalidate()
    }

    fun fitToDataPublic() {
        resetView()
    }
