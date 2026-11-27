package com.surveyingpro

import android.app.Activity
import android.os.Bundle
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbManager
import android.graphics.*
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

class MainActivity : Activity() {

    private lateinit var usb: UsbManager
    private var port: UsbSerialPort? = null
    private var readThread: Thread? = null

    private val points = mutableListOf<SurveyPoint>()
    private val lines = mutableListOf<MutableList<Vertex>>()
    private var activeLine = mutableListOf<Vertex>()
    private val buffer = StringBuilder()

    // کنترل زنده شیب: اولین برداشت پس از فعال‌سازی، نقطه مبنا است.
    private var slopeControlActive = false
    private var slopeBasePoint: SurveyPoint? = null
    private var designSlopePercent = 0.0

    private lateinit var status: TextView
    private lateinit var pointList: TextView
    private lateinit var plot: PlotView

    private enum class DrawMode { POINTS, FREE }
    private var drawMode = DrawMode.POINTS
    private var snapEnabled = true
    private val action = "com.surveyingpro.USB_PERMISSION"

    companion object {
        private const val PICK_GSI = 1001
        private const val SAVE_CSV = 1002
        private const val SAVE_DXF = 1003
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
            "باز کردن GSI" to { openGsi() },
            "اتصال USB" to { connectUsb() }
        )
        addRow(root,
            "محاسبه شیب طولی" to { showLongitudinalCalculator() },
            "شیب عرضی دوطرفه" to { showCrossfallCalculator() },
            "تراز در کیلومتراژ" to { showStationCalculator() }
        )
        addRow(root,
            "شروع کنترل شیب" to { startSlopeControl() },
            "توقف کنترل شیب" to { stopSlopeControl() }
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
                plot.setData(points, lines, activeLine)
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
            "خروجی DXF" to { requestDxf() },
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
        root.addView(plot, LinearLayout.LayoutParams(-1, 0, 1f))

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

    /**
     * کاربر فقط درصد شیب را وارد می‌کند. علامت مثبت یعنی صعودی و
     * علامت منفی یعنی نزولی. برداشت بعدی به عنوان نقطه مبنا ثبت می‌شود.
     */
    private fun startSlopeControl() {
        val input = EditText(this).apply {
            hint = "مثلاً 4 یا -4"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                android.text.InputType.TYPE_NUMBER_FLAG_SIGNED or
                android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            setSingleLine(true)
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("تنظیم شیب طراحی")
            .setMessage("درصد شیب را وارد کن؛ مثبت = صعودی، منفی = نزولی\nمثال: 4 یا -4")
            .setView(input)
            .setNegativeButton("انصراف", null)
            .setPositiveButton("ادامه", null)
            .create().also { dialog ->
                dialog.setOnShowListener {
                    dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        val value = input.text.toString().trim().replace(',', '.')
                            .toDoubleOrNull()
                        if (value == null || !value.isFinite() || abs(value) > 100.0) {
                            input.error = "درصد شیب معتبر وارد کن (بین 100- تا 100+)"
                            return@setOnClickListener
                        }
                        designSlopePercent = value
                        slopeBasePoint = null
                        slopeControlActive = true
                        dialog.dismiss()
                        status.text = "شیب ${formatMeters(value)}٪ تنظیم شد. برداشت بعدی را به عنوان نقطه مبنا بگیر."
                    }
                }
                dialog.show()
            }
    }

    private fun stopSlopeControl() {
        slopeControlActive = false
        slopeBasePoint = null
        status.text = "کنترل زنده شیب متوقف شد. نقاط برداشت‌شده حفظ شدند."
    }

    private fun slopeResultFor(point: SurveyPoint): String {
        val base = slopeBasePoint
        if (base == null) {
            slopeBasePoint = point
            return "نقطه مبنا ثبت شد: ${point.id} | H=${formatMeters(point.elev())} m. اکنون نقاط بعدی را برداشت کن."
        }

        // فاصله افقی واقعی بین نقطه مبنا و نقطه جاری؛ مستقل از اختلاف ارتفاع
        val distance = hypot(point.east() - base.east(), point.north() - base.north())
        val designElevation = base.elev() + distance * (designSlopePercent / 100.0)
        // مقدار مثبت: باید بالا برود؛ مقدار منفی: باید پایین بیاید
        val correction = designElevation - point.elev()
        val correctionCm = correction * 100.0
        val directionText = when {
            correctionCm > 0.05 -> "بیا ${formatMeters(abs(correctionCm))} سانتی‌متر بالا"
            correctionCm < -0.05 -> "برو ${formatMeters(abs(correctionCm))} سانتی‌متر پایین"
            else -> "ارتفاع نقطه با شیب طراحی منطبق است"
        }
        return "نقطه ${point.id} | فاصله افقی: ${formatMeters(distance)} m | ارتفاع طراحی: ${formatMeters(designElevation)} m | ارتفاع برداشت: ${formatMeters(point.elev())} m\n$directionText"
    }


    private fun makeNumberField(label: String, hint: String = ""): EditText {
        return EditText(this).apply {
            this.hint = if (hint.isBlank()) label else hint
            setTextColor(Color.WHITE)
            setHintTextColor(Color.LTGRAY)
            textSize = 16f
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                android.text.InputType.TYPE_NUMBER_FLAG_SIGNED or
                android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            backgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(70, 145, 205))
        }
    }

    private fun calculatorDialog(title: String, fields: List<Pair<String, String>>, calculate: (List<Double>) -> String) {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        val editors = fields.map { (label, hint) ->
            val caption = TextView(this).apply {
                text = label
                setTextColor(Color.LTGRAY)
                textSize = 12f
                setPadding(0, dp(8), 0, dp(2))
            }
            val edit = makeNumberField(label, hint)
            layout.addView(caption)
            layout.addView(edit, LinearLayout.LayoutParams(-1, dp(48)))
            edit
        }
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle(title)
            .setView(ScrollView(this).apply { addView(layout) })
            .setNegativeButton("بستن", null)
            .setPositiveButton("محاسبه", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val values = editors.map { it.text.toString().trim().replace(',', '.').toDoubleOrNull() }
                val bad = values.indexOfFirst { it == null || !it.isFinite() }
                if (bad >= 0) {
                    editors[bad].error = "عدد معتبر وارد کن"
                    return@setOnClickListener
                }
                val result = try { calculate(values.map { it!! }) } catch (e: Exception) {
                    "خطا در محاسبه: ${e.message ?: "ورودی‌ها را بررسی کن"}"
                }
                android.app.AlertDialog.Builder(this)
                    .setTitle("نتیجه محاسبه")
                    .setMessage(result)
                    .setPositiveButton("تأیید", null)
                    .show()
            }
        }
        dialog.show()
    }

    private fun showLongitudinalCalculator() {
        calculatorDialog("محاسبه شیب طولی محور", listOf(
            "مختصات E نقطه ابتدا (متر)" to "E1",
            "مختصات N نقطه ابتدا (متر)" to "N1",
            "تراز نقطه ابتدا (متر)" to "H1",
            "مختصات E نقطه انتها (متر)" to "E2",
            "مختصات N نقطه انتها (متر)" to "N2",
            "تراز نقطه انتها (متر)" to "H2"
        )) { v ->
            val distance = hypot(v[3] - v[0], v[4] - v[1])
            require(distance > 0.0) { "فاصله افقی دو نقطه صفر است." }
            val dh = v[5] - v[2]
            val slope = dh / distance * 100.0
            val azimuth = (Math.toDegrees(atan2(v[3] - v[0], v[4] - v[1])) + 360.0) % 360.0
            "طول افقی: ${formatMeters(distance)} متر\nاختلاف تراز: ${formatMeters(dh)} متر\nشیب طولی: ${formatMeters(slope)}٪\nآزیموت از شمال، ساعت‌گرد: ${formatMeters(azimuth)} درجه"
        }
    }

    private fun showCrossfallCalculator() {
        calculatorDialog("شیب عرضی دوطرفه از تاج", listOf(
            "تراز تاج وسط (متر)" to "H تاج",
            "عرض سمت چپ از تاج (متر)" to "عرض چپ",
            "عرض سمت راست از تاج (متر)" to "عرض راست",
            "درصد شیب عرضی (مثلاً 4)" to "درصد شیب"
        )) { v ->
            require(v[1] >= 0.0 && v[2] >= 0.0) { "عرض‌ها نمی‌توانند منفی باشند." }
            val dropLeft = v[1] * abs(v[3]) / 100.0
            val dropRight = v[2] * abs(v[3]) / 100.0
            val left = v[0] - dropLeft
            val right = v[0] - dropRight
            "تراز تاج: ${formatMeters(v[0])} متر\nتراز لبه چپ: ${formatMeters(left)} متر\nتراز لبه راست: ${formatMeters(right)} متر\nافت سمت چپ: ${formatMeters(dropLeft)} متر\nافت سمت راست: ${formatMeters(dropRight)} متر\n\nقرارداد: تاج وسط بالاتر است و هر دو طرف با قدرمطلق شیب واردشده پایین می‌روند."
        }
    }

    private fun showStationCalculator() {
        calculatorDialog("تراز در فاصله از نقطه مبنا", listOf(
            "تراز نقطه مبنا (متر)" to "H0",
            "فاصله افقی از مبنا (متر)" to "فاصله",
            "شیب طولی با علامت (درصد)" to "+4 یا -4"
        )) { v ->
            require(v[1] >= 0.0) { "فاصله نمی‌تواند منفی باشد." }
            val change = v[1] * v[2] / 100.0
            val result = v[0] + change
            "تراز مبنا: ${formatMeters(v[0])} متر\nتغییر تراز: ${formatMeters(change)} متر\nتراز طراحی: ${formatMeters(result)} متر\n\nشیب مثبت = صعود در جهت حرکت؛ شیب منفی = نزول."
        }
    }

    private fun openGsi() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, PICK_GSI)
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
        slopeControlActive = false
        slopeBasePoint = null
        lines.clear()
        activeLine.clear()
        refresh()
        plot.resetView()
        status.text = "تعداد ${points.size} نقطه از GSI وارد شد."
    }

    private fun newDrawing() {
        points.clear()
        slopeControlActive = false
        slopeBasePoint = null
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
            append("Point,Easting,Northing,Elevation\n")
            points.forEach {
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

    private fun consume(s: String) {
        buffer.append(s)
        while (true) {
            val index = buffer.indexOf("\n")
            if (index < 0) break
            val line = buffer.substring(0, index).trim()
            buffer.delete(0, index + 1)
            if (line.isNotBlank()) processRecord(line)
        }
        if (buffer.length > 12000) buffer.delete(0, buffer.length - 2000)
    }

    private fun processRecord(line: String) {
        if (!line.trimStart().startsWith("*11")) return
        val tokens = line.trim().split(Regex("\\s+"))
        val idMatch = tokens.firstOrNull()?.let {
            Regex("""^\*11\d{4}[+-](\d+)$""").find(it)
        } ?: return
        val id = idMatch.groupValues[1].trimStart('0').ifEmpty { "0" }
        if (id == "0") return

        val words = mutableMapOf<Int, String>()
        tokens.drop(1).forEach { token ->
            val m = Regex("""^(\d{2})[^+-]*([+-])(\d+)$""").find(token) ?: return@forEach
            val code = m.groupValues[1].toInt()
            words[code] = (if (m.groupValues[2] == "-") "-" else "") + m.groupValues[3]
        }
        val e = words[81] ?: return
        val n = words[82] ?: return
        val h = words[83] ?: return

        val measuredPoint = SurveyPoint(id, e, n, h, line)
        points.add(measuredPoint)
        val slopeMessage = if (slopeControlActive) slopeResultFor(measuredPoint) else null
        runOnUiThread {
            pointList.text = points.takeLast(30).joinToString("\n") {
                "نقطه ${it.id}   E=${formatMeters(it.east())} m   N=${formatMeters(it.north())} m   H=${formatMeters(it.elev())} m"
            }
            plot.setData(points, lines, activeLine)
            status.text = slopeMessage ?: "تعداد نقاط زنده: ${points.size}"
        }
    }

    override fun onDestroy() {
        super.onDestroy()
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

    fun setData(points: List<SurveyPoint>, lines: List<List<Vertex>>, active: List<Vertex>) {
        val hadNoPoints = surveyPoints.isEmpty()
        surveyPoints = points.toList()
        finishedLines = lines.map { it.toList() }
        currentLine = active.toList()
        if (!initialized && surveyPoints.isNotEmpty()) fitToData()
        if (hadNoPoints && surveyPoints.isNotEmpty()) fitToData()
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

    private fun fitToData() {
        val coords = surveyPoints.mapNotNull {
            val e = it.e.toDoubleOrNull()
            val n = it.n.toDoubleOrNull()
            if (e != null && n != null) Vertex(e, n) else null
        } + finishedLines.flatten() + currentLine

        if (coords.isEmpty() || width <= 0 || height <= 0) return

        val minE = coords.minOf { it.e }
        val maxE = coords.maxOf { it.e }
        val minN = coords.minOf { it.n }
        val maxN = coords.maxOf { it.n }
        centerE = (minE + maxE) / 2.0
        centerN = (minN + maxN) / 2.0

        val rangeE = (maxE - minE).coerceAtLeast(1.0)
        val rangeN = (maxN - minN).coerceAtLeast(1.0)
        baseScale = min(
            (width - 90f) / rangeE.toFloat(),
            (height - 90f) / rangeN.toFloat()
        ).coerceAtLeast(0.0000001f)

        zoom = 1f
        panX = 0f
        panY = 0f
        initialized = true
        invalidate()
    }

    private fun screen(v: Vertex): PointF = PointF(
        width / 2f + ((v.e - centerE) * baseScale * zoom).toFloat() + panX,
        height / 2f - ((v.n - centerN) * baseScale * zoom).toFloat() + panY
    )

    private fun world(x: Float, y: Float): Vertex = Vertex(
        centerE + ((x - width / 2f - panX) / (baseScale * zoom)).toDouble(),
        centerN - ((y - height / 2f - panY) / (baseScale * zoom)).toDouble(),
        0.0
    )

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (!initialized) fitToData()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.rgb(13, 22, 37))
        if (!initialized) fitToData()

        paint.color = Color.rgb(38, 55, 76)
        paint.strokeWidth = 1f
        canvas.drawLine(width / 2f + panX, 0f, width / 2f + panX, height.toFloat(), paint)
        canvas.drawLine(0f, height / 2f + panY, width.toFloat(), height / 2f + panY, paint)

        paint.color = Color.rgb(52, 164, 255)
        paint.strokeWidth = 3f
        paint.style = Paint.Style.STROKE
        (finishedLines + listOf(currentLine)).forEach { line ->
            if (line.size >= 2) {
                val path = Path()
                line.forEachIndexed { i, v ->
                    val pt = screen(v)
                    if (i == 0) path.moveTo(pt.x, pt.y) else path.lineTo(pt.x, pt.y)
                }
                canvas.drawPath(path, paint)
            }
        }

        // Red point markers with original point numbers
        paint.style = Paint.Style.FILL
        surveyPoints.forEach { point ->
            val e = point.e.toDoubleOrNull() ?: return@forEach
            val n = point.n.toDoubleOrNull() ?: return@forEach
            val pt = screen(Vertex(e, n))
            paint.color = Color.rgb(255, 171, 64)
            canvas.drawCircle(pt.x, pt.y, 7f, paint)
            paint.color = Color.WHITE
            paint.textSize = 25f
            canvas.drawText(point.id, pt.x + 10f, pt.y - 9f, paint)
        }

        paint.color = Color.rgb(75, 220, 160)
        currentLine.forEach { v ->
            val pt = screen(v)
            canvas.drawCircle(pt.x, pt.y, 5f, paint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = event.x
                lastY = event.y
                moved = false
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                moved = true
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount == 1 && !scaleDetector.isInProgress) {
                    val dx = event.x - lastX
                    val dy = event.y - lastY
                    if (abs(dx) > 2f || abs(dy) > 2f) moved = true
                    if (moved) {
                        panX += dx
                        panY += dy
                        invalidate()
                    }
                    lastX = event.x
                    lastY = event.y
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (!moved && !scaleDetector.isInProgress) handleTap(event.x, event.y)
                performClick()
                return true
            }
        }
        return true
    }

    private fun handleTap(x: Float, y: Float) {
        // Snap to the nearest surveyed point within 36 screen pixels.
        val snapped = if (snapEnabled) {
            surveyPoints.mapNotNull { point ->
                val e = point.e.toDoubleOrNull() ?: return@mapNotNull null
                val n = point.n.toDoubleOrNull() ?: return@mapNotNull null
                val pt = screen(Vertex(e, n))
                val d = hypot(pt.x - x, pt.y - y)
                if (d <= 36f) point to d else null
            }.minByOrNull { it.second }?.first
        } else null

        when (mode) {
            Mode.POINTS -> {
                val point = snapped ?: surveyPoints.mapNotNull { p ->
                    val e = p.e.toDoubleOrNull() ?: return@mapNotNull null
                    val n = p.n.toDoubleOrNull() ?: return@mapNotNull null
                    val pt = screen(Vertex(e, n))
                    val d = hypot(pt.x - x, pt.y - y)
                    if (d <= 48f) p to d else null
                }.minByOrNull { it.second }?.first
                point?.let { onPointTap?.invoke(it) }
            }
            Mode.FREE -> {
                if (snapped != null) {
                    onFreeTap?.invoke(Vertex(snapped.east(), snapped.north(), snapped.elev()))
                } else {
                    onFreeTap?.invoke(world(x, y))
                }
            }
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
