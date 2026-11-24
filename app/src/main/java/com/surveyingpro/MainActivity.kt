package com.surveyingpro

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.text.InputType
import android.widget.Toast
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

private const val USB_PERMISSION_ACTION = "com.surveyingpro.USB_PERMISSION"
private const val COLOR_BACKGROUND = 0xFF080E17.toInt()
private const val COLOR_PANEL = 0xFF121C2A.toInt()
private const val COLOR_BLUE = 0xFF36A8FF.toInt()
private const val COLOR_ACCENT = 0xFF29D8C2.toInt()
private const val COLOR_POINT = 0xFFFF5757.toInt()

/** GSI values are retained exactly as received. 81/82/83 are millimetre words. */
data class SurveyPoint(
    val id: String,
    val e: String,
    val n: String,
    val h: String,
    val raw: String
) {
    fun eastMeters(): Double = (e.toDoubleOrNull() ?: 0.0) / 1000.0
    fun northMeters(): Double = (n.toDoubleOrNull() ?: 0.0) / 1000.0
    fun heightMeters(): Double = (h.toDoubleOrNull() ?: 0.0) / 1000.0
}

data class Vertex(val e: Double, val n: Double, val h: Double = 0.0)
data class DrawLine(val a: Vertex, val b: Vertex)
data class DrawPolyline(val vertices: List<Vertex>)
data class DxfPoint(val name: String, val e: Double, val n: Double, val h: Double)
data class DxfDrawing(val points: List<DxfPoint>, val lines: List<DrawLine>)

/** A crowned road surface: longitudinal grade plus two crossfall planes meeting at the crown. */
data class RoadDesignSurface(
    val startE: Double, val startN: Double, val startH: Double,
    val endE: Double, val endN: Double,
    val longitudinalGradePercent: Double,
    val width: Double,
    val crossSlopePercent: Double
) {
    val length: Double = hypot(endE - startE, endN - startN)
    private val ux: Double = (endE - startE) / length
    private val uy: Double = (endN - startN) / length

    /** Returns station, signed offset (left positive), and design elevation; null outside the road. */
    fun designAt(e: Double, n: Double): Triple<Double, Double, Double>? {
        val de = e - startE
        val dn = n - startN
        val station = de * ux + dn * uy
        val offset = ux * dn - uy * de
        if (station < -0.001 || station > length + 0.001 || abs(offset) > width / 2.0 + 0.001) return null
        val h = startH + station * longitudinalGradePercent / 100.0 - abs(offset) * crossSlopePercent / 100.0
        return Triple(station.coerceIn(0.0, length), offset, h)
    }

    fun pointAt(station: Double, offset: Double): Vertex = Vertex(
        startE + ux * station - uy * offset,
        startN + uy * station + ux * offset,
        startH + station * longitudinalGradePercent / 100.0 - abs(offset) * crossSlopePercent / 100.0
    )
}

data class DesignCheck(val id: String, val e: Double, val n: Double, val h: Double, val station: Double, val offset: Double, val designH: Double, val deltaH: Double)

class MainActivity : Activity() {
    private lateinit var usb: UsbManager
    private lateinit var plot: PlotView
    private lateinit var status: TextView
    private lateinit var snapButton: Button
    private lateinit var usbButton: Button

    private val points = mutableListOf<SurveyPoint>()
    private val lines = mutableListOf<DrawLine>()
    private val polylines = mutableListOf<DrawPolyline>()
    private val activeAutoVertices = mutableListOf<Vertex>()
    private var autoDrawing = false
    private var lineToolEnabled = false
    private var selectedPointIndex = -1
    private var selectedLineIndex = -1
    private var selectedPolylineIndex = -1
    private var lineStart: Vertex? = null
    private var snapEnabled = true
    private var roadDesign: RoadDesignSurface? = null
    private var designDisplayOnly = false
    private val designOnlyPoints = mutableListOf<SurveyPoint>()

    private var serialPort: UsbSerialPort? = null
    private var pendingDriver: UsbSerialDriver? = null
    private var readThread: Thread? = null
    private val serialRunning = AtomicBoolean(false)
    private val serialBuffer = StringBuilder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var receiverRegistered = false

    private val flushLiveRecord = Runnable {
        val parsed = GsiParser.parse(serialBuffer.toString())
        if (parsed.isNotEmpty()) {
            addLivePoints(parsed)
            serialBuffer.clear()
        } else if (serialBuffer.length > 12_000) {
            serialBuffer.delete(0, serialBuffer.length - 2_000)
        }
    }

    private val usbPermissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != USB_PERMISSION_ACTION) return
            val driver = pendingDriver
            if (driver == null) {
                status.text = "درایور USB در دسترس نیست."
                return
            }
            if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                openUsbDriver(driver)
            } else {
                status.text = "مجوز اتصال USB داده نشد."
            }
            pendingDriver = null
        }
    }

    companion object {
        private const val REQUEST_GSI = 1101
        private const val REQUEST_DXF_OPEN = 1102
        private const val REQUEST_DXF_SAVE = 1103
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = COLOR_BACKGROUND
        window.navigationBarColor = COLOR_BACKGROUND
        usb = getSystemService(USB_SERVICE) as UsbManager
        registerUsbPermissionReceiver()
        buildInterface()
    }

    private fun buildInterface() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BACKGROUND)
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }

        val header = TextView(this).apply {
            text = "SURVEYING PRO  |  GSI  •  LINE  •  DXF"
            textSize = 15f
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setBackgroundColor(COLOR_PANEL)
        }
        root.addView(header, LinearLayout.LayoutParams(-1, dp(42)))

        val importExportRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val fileButtons = addHorizontalButtons(
            importExportRow,
            listOf(
                "وارد کردن GSI" to { openGsi() },
                "باز کردن DXF" to { openDxf() },
                "ذخیره DXF" to { saveDxf() },
                "اتصال دوربین / USB" to { toggleUsbConnection() }
            )
        )
        usbButton = fileButtons[3]
        root.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(importExportRow)
        }, LinearLayout.LayoutParams(-1, dp(52)))

        status = TextView(this).apply {
            text = "آماده | نقاط: ۰ | خطوط: ۰ | SNAP روشن"
            textSize = 11f
            setTextColor(0xFFD7E2EF.toInt())
            setPadding(dp(8), dp(5), dp(8), dp(5))
            setBackgroundColor(0xFF0D1724.toInt())
        }
        root.addView(status, LinearLayout.LayoutParams(-1, -2))

        plot = PlotView(this).apply {
            snapEnabled = this@MainActivity.snapEnabled
            lineToolEnabled = this@MainActivity.lineToolEnabled
            onLineTap = { vertex, snappedName -> handleLineTap(vertex, snappedName) }
            onSelect = { pointIndex, lineIndex, polylineIndex ->
                selectedPointIndex = pointIndex
                selectedLineIndex = lineIndex
                selectedPolylineIndex = polylineIndex
                val selected = when {
                    pointIndex >= 0 -> {
                        val p = points[pointIndex]
                        val surface = roadDesign
                        val result = surface?.designAt(p.eastMeters(), p.northMeters())
                        if (result == null) "نقطه ${p.id} انتخاب شد؛ خارج از محدوده سطح طراحی است."
                        else {
                            val delta = p.heightMeters() - result.third
                            val action = when {
                                delta > 0.005 -> "خاک‌برداری ${format(delta * 100.0)} سانتی‌متر"
                                delta < -0.005 -> "خاک‌ریزی ${format(-delta * 100.0)} سانتی‌متر"
                                else -> "روی سطح طراحی است"
                            }
                            "نقطه ${p.id} | طراحی ${format(result.third)} m | برداشت ${format(p.heightMeters())} m | $action"
                        }
                    }
                    lineIndex >= 0 -> "خط انتخاب شد."
                    polylineIndex >= 0 -> "پلی‌لاین انتخاب شد."
                    else -> "انتخابی وجود ندارد."
                }
                status.text = selected
            }
            onCoordinate = { e, n ->
                if (lineStart == null) {
                    status.text = "E ${format(e)} m   N ${format(n)} m   | نقاط: ${points.size}"
                }
            }
        }
        root.addView(plot, LinearLayout.LayoutParams(-1, 0, 1f))

        val commandRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundColor(COLOR_PANEL)
        }
        val commandButtons = addHorizontalButtons(
            commandRow,
            listOf(
                "LINE" to {
                    lineToolEnabled = true
                    plot.lineToolEnabled = true
                    lineStart = null
                    plot.setLineStart(null)
                    status.text = "فرمان LINE فعال است؛ نقطه شروع را انتخاب کن."
                },
                "SNAP روشن" to { toggleSnap() },
                "نمایش همه" to {
                    plot.fitToDataPublic()
                    status.text = "نمایش همه نقاط و خطوط"
                },
                "برگشت" to { undo() }
            )
        )
        snapButton = commandButtons[1]
        root.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(commandRow)
        }, LinearLayout.LayoutParams(-1, dp(54)))

        val editRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundColor(COLOR_PANEL)
        }
        addHorizontalButtons(
            editRow,
            listOf(
                "طراحی سطح راه" to { configureRoadDesign() },
                "پاک‌کردن سطح" to { clearRoadDesign() },
                "نقشه جدید" to { newMap() },
                "حذف نقطه" to { deleteSelectedPoint() },
                "حذف خط" to { deleteSelectedLine() },
                "شروع ترسیم خودکار" to { startAutoDrawing() },
                "قطع ترسیم" to { stopAutoDrawing() }
            )
        )
        root.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(editRow)
        }, LinearLayout.LayoutParams(-1, dp(54)))

        setContentView(root)
        refreshPlot(fit = true)
    }

    private fun configureRoadDesign() {
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        fun field(label: String, value: String): EditText {
            val caption = TextView(this).apply {
                text = label
                textSize = 13f
                setTextColor(Color.WHITE)
                setPadding(0, dp(7), 0, dp(3))
            }
            form.addView(caption)
            return EditText(this).apply {
                setSingleLine(true)
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
                setText(value)
                textSize = 15f
                setTextColor(Color.WHITE)
                setHintTextColor(0xFF9AA9BA.toInt())
                form.addView(this, LinearLayout.LayoutParams(-1, dp(44)))
            }
        }
        val ae = field("مختصات E نقطه شروع محور A (متر)", "")
        val an = field("مختصات N نقطه شروع محور A (متر)", "")
        val ah = field("ارتفاع طراحی محور در نقطه A (متر)", "")
        val be = field("مختصات E نقطه انتهای محور B (متر)", "")
        val bn = field("مختصات N نقطه انتهای محور B (متر)", "")
        val grade = field("شیب طولی مسیر (درصد؛ منفی یعنی نزولی)", "-4")
        val widthField = field("عرض کل مسیر (متر)", "10")
        val cross = field("شیب عرضی هر طرف از تاج (درصد)", "4")
        val scroll = android.widget.ScrollView(this).apply { addView(form) }
        AlertDialog.Builder(this)
            .setTitle("تعریف سطح تاج‌دار مسیر")
            .setMessage("محور با مختصات A و B تعریف می‌شود. ارتفاع B از روی شیب طولی محاسبه می‌شود.")
            .setView(scroll)
            .setNegativeButton("انصراف", null)
            .setPositiveButton("ادامه", null)
            .create().also { dialog ->
                dialog.setOnShowListener {
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        val values = listOf(ae, an, ah, be, bn, grade, widthField, cross).map { it.text.toString().trim().replace(',', '.') }
                        val nums = values.map { it.toDoubleOrNull() }
                        if (nums.any { it == null }) {
                            Toast.makeText(this, "همه فیلدها باید عدد معتبر داشته باشند.", Toast.LENGTH_LONG).show()
                            return@setOnClickListener
                        }
                        val v = nums.map { it!! }
                        val length = hypot(v[3] - v[0], v[4] - v[1])
                        if (length < 0.01 || v[6] <= 0.0 || v[7] < 0.0 || v[7] >= 100.0) {
                            Toast.makeText(this, "طول محور و عرض باید مثبت باشند و شیب عرضی معتبر باشد.", Toast.LENGTH_LONG).show()
                            return@setOnClickListener
                        }
                        val surface = RoadDesignSurface(v[0], v[1], v[2], v[3], v[4], v[5], v[6], v[7])
                        dialog.dismiss()
                        chooseDesignMode(surface)
                    }
                }
                dialog.show()
            }
    }

    private fun chooseDesignMode(surface: RoadDesignSurface) {
        val choices = arrayOf("فقط نمایش؛ نقاط جدید ذخیره نشوند", "نمایش و ذخیره نقاط در پروژه")
        AlertDialog.Builder(this)
            .setTitle("روش کنترل نقاط برداشت")
            .setSingleChoiceItems(choices, 0) { dialog, which ->
                designDisplayOnly = which == 0
                roadDesign = surface
                designOnlyPoints.clear()
                refreshDesignChecks()
                dialog.dismiss()
                val endHeight = surface.startH + surface.length * surface.longitudinalGradePercent / 100.0
                status.text = "سطح تاج‌دار فعال | طول ${format(surface.length)} m | ارتفاع محور انتها ${format(endHeight)} m | شیب عرضی ${format(surface.crossSlopePercent)}%"
            }
            .setNegativeButton("انصراف", null)
            .show()
    }

    private fun clearRoadDesign() {
        roadDesign = null
        designOnlyPoints.clear()
        plot.setDesignSurface(null, emptyList())
        status.text = "سطح طراحی غیرفعال شد."
    }

    private fun refreshDesignChecks() {
        val surface = roadDesign ?: return
        val candidates: List<SurveyPoint> = points.toList() + (if (designDisplayOnly) designOnlyPoints else emptyList())
        val checks = candidates.mapNotNull { p ->
            val e = p.eastMeters(); val n = p.northMeters(); val h = p.heightMeters()
            val result = surface.designAt(e, n) ?: return@mapNotNull null
            DesignCheck(p.id, e, n, h, result.first, result.second, result.third, h - result.third)
        }
        plot.setDesignSurface(surface, checks)
    }

    private fun addHorizontalButtons(
        row: LinearLayout,
        buttons: List<Pair<String, () -> Unit>>
    ): List<Button> {
        return buttons.map { (label, action) ->
            Button(this).apply {
                text = label
                textSize = 10f
                isAllCaps = false
                minWidth = dp(76)
                minHeight = dp(44)
                setTextColor(Color.WHITE)
                setPadding(dp(5), 0, dp(5), 0)
                setOnClickListener { action() }
            }.also { button ->
                row.addView(button, LinearLayout.LayoutParams(-2, dp(48)))
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    private fun format(value: Double): String = String.format(Locale.US, "%.3f", value)

    private fun openGsi() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, REQUEST_GSI)
    }

    private fun openDxf() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, REQUEST_DXF_OPEN)
    }

    private fun saveDxf() {
        if (points.isEmpty() && lines.isEmpty() && polylines.isEmpty()) {
            status.text = "اطلاعاتی برای خروجی DXF وجود ندارد."
            return
        }
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/dxf"
            putExtra(Intent.EXTRA_TITLE, "SurveyingPro.dxf")
        }
        startActivityForResult(intent, REQUEST_DXF_SAVE)
    }

    @Deprecated("Legacy document picker kept for broad Android compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        try {
            when (requestCode) {
                REQUEST_GSI -> importGsi(uri)
                REQUEST_DXF_OPEN -> importDxf(uri)
                REQUEST_DXF_SAVE -> writeDxf(uri)
            }
        } catch (e: Exception) {
            status.text = "خطا: ${e.message ?: "خطای ناشناخته"}"
        }
    }

    private fun readText(uri: Uri, charset: java.nio.charset.Charset = Charsets.UTF_8): String {
        return contentResolver.openInputStream(uri)
            ?.bufferedReader(charset)
            ?.use { it.readText() }
            ?: throw IllegalStateException("فایل خوانده نشد.")
    }

    private fun importGsi(uri: Uri) {
        val parsed = GsiParser.parse(readText(uri, Charsets.US_ASCII))
        if (parsed.isEmpty()) {
            status.text = "نقطه مختصات‌داری در فایل GSI پیدا نشد؛ قالب 81 و 82 بررسی شود."
            return
        }
        points.clear()
        points.addAll(parsed)
        lines.clear()
        polylines.clear()
        activeAutoVertices.clear()
        autoDrawing = false
        lineToolEnabled = false
        plot.lineToolEnabled = false
        lineStart = null
        plot.setLineStart(null)
        refreshPlot(fit = true)
        status.text = "${parsed.size} نقطه از GSI وارد شد؛ شماره و متن اصلی هر رکورد حفظ شده است."
    }

    private fun importDxf(uri: Uri) {
        val drawing = DxfParser.parse(readText(uri))
        if (drawing.points.isEmpty() && drawing.lines.isEmpty()) {
            status.text = "در DXF موجودیت POINT، TEXT، LINE یا LWPOLYLINE پیدا نشد."
            return
        }
        points.clear()
        drawing.points.forEach { p ->
            points.add(
                SurveyPoint(
                    id = p.name,
                    e = metersToGsiRaw(p.e),
                    n = metersToGsiRaw(p.n),
                    h = metersToGsiRaw(p.h),
                    raw = "DXF POINT ${p.name}"
                )
            )
        }
        lines.clear()
        lines.addAll(drawing.lines)
        polylines.clear()
        activeAutoVertices.clear()
        autoDrawing = false
        lineToolEnabled = false
        plot.lineToolEnabled = false
        lineStart = null
        plot.setLineStart(null)
        refreshPlot(fit = true)
        status.text = "DXF وارد شد: ${points.size} نقطه و ${lines.size} خط. واحد مختصات متر فرض شد."
    }

    private fun metersToGsiRaw(value: Double): String =
        String.format(Locale.US, "%.0f", value * 1000.0)

    private fun writeDxf(uri: Uri) {
        val output = makeDxf()
        contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use {
            it.write(output)
        } ?: throw IllegalStateException("فایل DXF ذخیره نشد.")
        status.text = "خروجی DXF ذخیره شد؛ ${points.size} نقطه و ${lines.size} خط. واحد فایل متر است."
    }

    private fun handleLineTap(vertex: Vertex, snappedName: String?) {
        val first = lineStart
        if (first == null) {
            lineStart = vertex
            plot.setLineStart(vertex)
            val snapText = snappedName?.let { " (Snap: $it)" } ?: ""
            status.text = "LINE: نقطه شروع ثبت شد$snapText؛ نقطه انتهایی را انتخاب کن."
            return
        }

        val length = hypot(vertex.e - first.e, vertex.n - first.n)
        if (length < 0.000001) {
            status.text = "نقطه انتهایی با نقطه شروع یکسان است؛ نقطه دیگری انتخاب کن."
            return
        }
        lines.add(DrawLine(first, vertex))
        lineStart = null
        lineToolEnabled = false
        plot.lineToolEnabled = false
        plot.setLineStart(null)
        refreshPlot(fit = false)
        val snapText = snappedName?.let { "؛ Snap: $it" } ?: ""
        status.text = "خط رسم شد؛ طول ${format(length)} متر$snapText | خطوط: ${lines.size}"
    }

    private fun toggleSnap() {
        snapEnabled = !snapEnabled
        plot.snapEnabled = snapEnabled
        snapButton.text = if (snapEnabled) "SNAP روشن" else "SNAP خاموش"
        status.text = if (snapEnabled) "SNAP روشن: نشانگر به نزدیک‌ترین مارکر نقطه می‌چسبد."
        else "SNAP خاموش است."
    }

    private fun undo() {
        if (lineStart != null) {
            lineStart = null
            plot.setLineStart(null)
            status.text = "نقطه شروع خط لغو شد."
        } else if (polylines.isNotEmpty()) {
            polylines.removeAt(polylines.lastIndex)
            refreshPlot(fit = false)
            status.text = "آخرین پلی‌لاین حذف شد."
        } else if (lines.isNotEmpty()) {
            lines.removeAt(lines.lastIndex)
            refreshPlot(fit = false)
            status.text = "آخرین خط حذف شد. خطوط باقی‌مانده: ${lines.size}"
        } else {
            status.text = "خطی برای برگشت وجود ندارد."
        }
    }

    private fun refreshPlot(fit: Boolean) {
        plot.setData(points, lines, polylines, fit)
        refreshDesignChecks()
    }

    private fun newMap() {
        autoDrawing = false
        activeAutoVertices.clear()
        points.clear()
        lines.clear()
        polylines.clear()
        designOnlyPoints.clear()
        roadDesign = null
        plot.setDesignSurface(null, emptyList())
        lineStart = null
        lineToolEnabled = false
        selectedPointIndex = -1
        selectedLineIndex = -1
        selectedPolylineIndex = -1
        plot.lineToolEnabled = false
        plot.setLineStart(null)
        refreshPlot(fit = true)
        status.text = "نقشه جدید آماده است؛ تمام نقاط و ترسیم‌های قبلی از صفحه پاک شدند."
    }

    private fun startAutoDrawing() {
        if (autoDrawing) {
            status.text = "ترسیم خودکار از قبل فعال است."
            return
        }
        autoDrawing = true
        activeAutoVertices.clear()
        status.text = "ترسیم خودکار فعال شد؛ نقاط برداشت زنده به پلی‌لاین باز اضافه می‌شوند."
    }

    private fun stopAutoDrawing() {
        if (!autoDrawing) {
            status.text = "ترسیم خودکاری برای قطع‌کردن فعال نیست."
            return
        }
        if (activeAutoVertices.size >= 2) {
            polylines.add(DrawPolyline(activeAutoVertices.toList()))
        }
        val count = activeAutoVertices.size
        activeAutoVertices.clear()
        autoDrawing = false
        refreshPlot(fit = false)
        status.text = "ترسیم متوقف شد؛ پلی‌لاین باز با $count رأس ذخیره شد (بدون اتصال به نقطه اول)."
    }

    private fun deleteSelectedPoint() {
        if (selectedPointIndex !in points.indices) {
            status.text = "ابتدا روی مارکر نقطه موردنظر بزن تا انتخاب شود."
            return
        }
        val removed = points.removeAt(selectedPointIndex)
        selectedPointIndex = -1
        refreshPlot(fit = false)
        status.text = "نقطه ${removed.id} از نقشه حذف شد."
    }

    private fun deleteSelectedLine() {
        when {
            selectedPolylineIndex in polylines.indices -> {
                polylines.removeAt(selectedPolylineIndex)
                selectedPolylineIndex = -1
                refreshPlot(fit = false)
                status.text = "پلی‌لاین انتخاب‌شده حذف شد."
            }
            selectedLineIndex in lines.indices -> {
                lines.removeAt(selectedLineIndex)
                selectedLineIndex = -1
                refreshPlot(fit = false)
                status.text = "خط انتخاب‌شده حذف شد."
            }
            else -> status.text = "ابتدا روی خط یا پلی‌لاین موردنظر بزن تا انتخاب شود."
        }
    }

    private fun makeDxf(): String {
        val allE = mutableListOf<Double>()
        val allN = mutableListOf<Double>()
        points.forEach { allE.add(it.eastMeters()); allN.add(it.northMeters()) }
        lines.forEach {
            allE.add(it.a.e); allE.add(it.b.e)
            allN.add(it.a.n); allN.add(it.b.n)
        }
        polylines.flatMap { it.vertices }.forEach { allE.add(it.e); allN.add(it.n) }
        val spanE = if (allE.isEmpty()) 1.0 else (allE.maxOrNull()!! - allE.minOrNull()!!).coerceAtLeast(1.0)
        val spanN = if (allN.isEmpty()) 1.0 else (allN.maxOrNull()!! - allN.minOrNull()!!).coerceAtLeast(1.0)
        val markerRadius = (max(spanE, spanN) * 0.003).coerceAtLeast(0.025)
        val labelHeight = (max(spanE, spanN) * 0.012).coerceAtLeast(0.12)

        return buildString {
            append("0\nSECTION\n2\nHEADER\n9\n\$INSUNITS\n70\n6\n0\nENDSEC\n")
            append("0\nSECTION\n2\nTABLES\n0\nTABLE\n2\nLAYER\n70\n6\n")
            append("0\nLAYER\n2\nPOINTS\n70\n0\n62\n7\n6\nCONTINUOUS\n")
            append("0\nLAYER\n2\nPOINT_MARKERS\n70\n0\n62\n1\n6\nCONTINUOUS\n")
            append("0\nLAYER\n2\nPOINT_LABELS\n70\n0\n62\n7\n6\nCONTINUOUS\n")
            append("0\nLAYER\n2\nLINES\n70\n0\n62\n5\n6\nCONTINUOUS\n")
            append("0\nLAYER\n2\nPOLYLINES\n70\n0\n62\n3\n6\nCONTINUOUS\n")
            append("0\nLAYER\n2\nLINE_LENGTHS\n70\n0\n62\n7\n6\nCONTINUOUS\n")
            append("0\nENDTAB\n0\nENDSEC\n0\nSECTION\n2\nENTITIES\n")

            fun appendLengthLabel(a: Vertex, b: Vertex) {
                val length = hypot(b.e - a.e, b.n - a.n)
                val midE = (a.e + b.e) / 2.0
                val midN = (a.n + b.n) / 2.0
                append("0\nTEXT\n8\nLINE_LENGTHS\n10\n${dxf(midE)}\n20\n${dxf(midN)}\n30\n${dxf((a.h + b.h) / 2.0)}\n40\n${dxf(labelHeight)}\n1\n${dxf(length)} m\n")
            }
            points.forEach { point ->
                val e = point.eastMeters()
                val n = point.northMeters()
                val h = point.heightMeters()
                append("0\nPOINT\n8\nPOINTS\n10\n${dxf(e)}\n20\n${dxf(n)}\n30\n${dxf(h)}\n")
                append("0\nCIRCLE\n8\nPOINT_MARKERS\n10\n${dxf(e)}\n20\n${dxf(n)}\n30\n${dxf(h)}\n40\n${dxf(markerRadius)}\n")
                append("0\nTEXT\n8\nPOINT_LABELS\n10\n${dxf(e + markerRadius * 1.7)}\n20\n${dxf(n + markerRadius * 1.7)}\n30\n${dxf(h)}\n40\n${dxf(labelHeight)}\n1\n${safeDxfText(point.id)}\n")
            }

            lines.forEach { line ->
                append("0\nLINE\n8\nLINES\n")
                append("10\n${dxf(line.a.e)}\n20\n${dxf(line.a.n)}\n30\n${dxf(line.a.h)}\n")
                append("11\n${dxf(line.b.e)}\n21\n${dxf(line.b.n)}\n31\n${dxf(line.b.h)}\n")
                appendLengthLabel(line.a, line.b)
            }
            polylines.forEach { polyline ->
                if (polyline.vertices.size >= 2) {
                    append("0\nLWPOLYLINE\n8\nPOLYLINES\n90\n${polyline.vertices.size}\n70\n0\n")
                    polyline.vertices.forEach { v ->
                        append("10\n${dxf(v.e)}\n20\n${dxf(v.n)}\n")
                    }
                    append("38\n${dxf(polyline.vertices.first().h)}\n")
                    for (i in 0 until polyline.vertices.size - 1) appendLengthLabel(polyline.vertices[i], polyline.vertices[i + 1])
                }
            }
            append("0\nENDSEC\n0\nEOF\n")
        }
    }

    private fun dxf(value: Double): String = String.format(Locale.US, "%.6f", value)
    private fun safeDxfText(value: String): String = value.replace('\n', ' ').replace('\r', ' ')

    private fun registerUsbPermissionReceiver() {
        val filter = IntentFilter(USB_PERMISSION_ACTION)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(usbPermissionReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(usbPermissionReceiver, filter)
        }
        receiverRegistered = true
    }

    private fun toggleUsbConnection() {
        if (serialPort != null) {
            disconnectUsb()
            return
        }
        val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usb)
        if (drivers.isEmpty()) {
            status.text = "مبدل USB-Serial پیدا نشد؛ OTG و مبدل PL2303/CH340 را بررسی کن."
            return
        }
        val driver = drivers.first()
        if (usb.hasPermission(driver.device)) {
            openUsbDriver(driver)
        } else {
            pendingDriver = driver
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val permissionIntent = PendingIntent.getBroadcast(
                this,
                0,
                Intent(USB_PERMISSION_ACTION).setPackage(packageName),
                flags
            )
            status.text = "در انتظار اجازه دسترسی USB..."
            usb.requestPermission(driver.device, permissionIntent)
        }
    }

    private fun openUsbDriver(driver: UsbSerialDriver) {
        try {
            disconnectUsb(closeOnly = true)
            val connection = usb.openDevice(driver.device)
                ?: throw IllegalStateException("باز کردن دستگاه USB ناموفق بود.")
            val selectedPort = driver.ports.firstOrNull()
                ?: throw IllegalStateException("درگاه سریال در مبدل پیدا نشد.")
            selectedPort.open(connection)
            selectedPort.setParameters(9600, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            serialPort = selectedPort
            serialBuffer.clear()
            usbButton.text = "قطع USB"
            status.text = "USB متصل شد؛ 9600 / 8-N-1. آماده دریافت GSI زنده."
            startUsbReading(selectedPort)
        } catch (e: Exception) {
            status.text = "خطای اتصال USB: ${e.message ?: "نامشخص"}"
            try { serialPort?.close() } catch (_: Exception) { }
            serialPort = null
        }
    }

    private fun startUsbReading(port: UsbSerialPort) {
        readThread?.interrupt()
        serialRunning.set(true)
        readThread = thread(name = "SurveyingPro-USB-Reader", start = true) {
            val bytes = ByteArray(2048)
            while (serialRunning.get() && !Thread.currentThread().isInterrupted) {
                try {
                    val count = port.read(bytes, 500)
                    if (count > 0) {
                        val received = String(bytes, 0, count, Charsets.US_ASCII)
                        runOnUiThread { consumeSerialData(received) }
                    }
                } catch (e: Exception) {
                    if (serialRunning.get()) {
                        runOnUiThread { status.text = "ارتباط USB قطع شد: ${e.message ?: "خطای خواندن"}" }
                    }
                    break
                }
            }
        }
    }

    private fun consumeSerialData(received: String) {
        serialBuffer.append(received)
        // If several observations arrive in one USB read, split at the next *11 record.
        while (true) {
            val first = serialBuffer.indexOf("*11")
            if (first < 0) {
                if (serialBuffer.length > 12_000) serialBuffer.delete(0, serialBuffer.length - 2_000)
                break
            }
            if (first > 0) serialBuffer.delete(0, first)
            val next = serialBuffer.indexOf("*11", 3)
            if (next < 0) break
            val completeRecord = serialBuffer.substring(0, next)
            serialBuffer.delete(0, next)
            addLivePoints(GsiParser.parse(completeRecord))
        }
        mainHandler.removeCallbacks(flushLiveRecord)
        mainHandler.postDelayed(flushLiveRecord, 700)
    }

    private fun addLivePoints(incoming: List<SurveyPoint>) {
        if (incoming.isEmpty()) return
        if (roadDesign != null && designDisplayOnly) {
            designOnlyPoints.addAll(incoming)
            refreshDesignChecks()
            status.text = "کنترل موقت: ${incoming.joinToString { it.id }} | نقاط داخل محدوده: ${plot.designCheckCount()} | این برداشت‌ها در پروژه ذخیره نشدند."
            return
        }
        points.addAll(incoming)
        refreshDesignChecks()
        if (autoDrawing) {
            incoming.forEach { point ->
                activeAutoVertices.add(Vertex(point.eastMeters(), point.northMeters(), point.heightMeters()))
            }
            // Preview as an open polyline while collecting; stopping stores it permanently.
            val preview = if (activeAutoVertices.size >= 2) listOf(DrawPolyline(activeAutoVertices.toList())) else emptyList()
            plot.setData(points, lines, polylines + preview, fit = points.size == incoming.size && lines.isEmpty() && polylines.isEmpty())
            status.text = "ترسیم خودکار: ${activeAutoVertices.size} رأس | نقاط کل: ${points.size}"
        } else {
            plot.setData(points, lines, polylines, fit = points.size == incoming.size && lines.isEmpty() && polylines.isEmpty())
            status.text = "دریافت زنده: ${incoming.joinToString { it.id }} | کل نقاط: ${points.size}"
        }
    }

    private fun disconnectUsb(closeOnly: Boolean = false) {
        serialRunning.set(false)
        readThread?.interrupt()
        readThread = null
        mainHandler.removeCallbacks(flushLiveRecord)
        try { serialPort?.close() } catch (_: Exception) { }
        serialPort = null
        if (::usbButton.isInitialized) usbButton.text = "اتصال USB"
        if (!closeOnly && ::status.isInitialized) status.text = "USB قطع شد. نقاط و خطوط حفظ شدند."
    }

    override fun onDestroy() {
        disconnectUsb(closeOnly = true)
        if (receiverRegistered) {
            try { unregisterReceiver(usbPermissionReceiver) } catch (_: Exception) { }
            receiverRegistered = false
        }
        super.onDestroy()
    }
}

/** Reads classic Leica-style GSI records, even when a record spans several lines. */
object GsiParser {
    private val pointWord = Regex("""^\*11(.{4})[+-](.*)$""")
    private val numericWord = Regex("""^(\d{2})[^+-]*([+-])(\d+)$""")

    fun parse(source: String): List<SurveyPoint> {
        val result = mutableListOf<SurveyPoint>()
        var record = mutableListOf<String>()
        fun flush() {
            if (record.isEmpty()) return
            parseRecord(record)?.let { result.add(it) }
            record = mutableListOf()
        }

        source.replace('\u0000', ' ').split(Regex("\\s+")).filter { it.isNotBlank() }.forEach { token ->
            if (token.startsWith("*11")) {
                flush()
                record.add(token)
            } else if (record.isNotEmpty()) {
                record.add(token)
            }
        }
        flush()
        return result
    }

    private fun parseRecord(tokens: List<String>): SurveyPoint? {
        val first = tokens.firstOrNull() ?: return null
        val pointMatch = pointWord.find(first) ?: return null
        val rawName = pointMatch.groupValues[2].trim()
        val id = rawName.trimStart('0').ifEmpty { "0" }

        val words = mutableMapOf<Int, String>()
        tokens.drop(1).forEach { token ->
            val match = numericWord.find(token) ?: return@forEach
            val code = match.groupValues[1].toIntOrNull() ?: return@forEach
            val value = (if (match.groupValues[2] == "-") "-" else "") + match.groupValues[3]
            words[code] = value
        }

        val e = words[81] ?: return null
        val n = words[82] ?: return null
        // 31 is reflector height, not point elevation. Elevation is Word 83.
        val h = words[83] ?: "0"
        if (e.toDoubleOrNull() == null || n.toDoubleOrNull() == null || h.toDoubleOrNull() == null) return null
        return SurveyPoint(id, e, n, h, tokens.joinToString(" "))
    }
}

/** Minimal ASCII DXF reader for POINT, TEXT, CIRCLE, LINE and LWPOLYLINE entities. */
object DxfParser {
    private data class TextLabel(val text: String, val e: Double, val n: Double, val h: Double)

    fun parse(source: String): DxfDrawing {
        val rawLines = source.removePrefix("\uFEFF").replace("\r", "").lines()
        if (rawLines.size < 4) throw IllegalArgumentException("فایل DXF معتبر یا کامل نیست.")
        val unitScale = dxfUnitScale(rawLines)

        val pointEntities = mutableListOf<DxfPoint>()
        val circleCenters = mutableListOf<DxfPoint>()
        val labels = mutableListOf<TextLabel>()
        val lineEntities = mutableListOf<DrawLine>()
        var entityType = ""
        val groups = mutableListOf<Pair<Int, String>>()

        fun value(code: Int): Double? = groups.firstOrNull { it.first == code }?.second?.toDoubleOrNull()
        fun finishEntity() {
            when (entityType.uppercase(Locale.US)) {
                "POINT" -> {
                    val e = value(10); val n = value(20)
                    if (e != null && n != null) pointEntities.add(DxfPoint("", e, n, value(30) ?: 0.0))
                }
                "CIRCLE" -> {
                    val e = value(10); val n = value(20)
                    if (e != null && n != null) circleCenters.add(DxfPoint("", e, n, value(30) ?: 0.0))
                }
                "TEXT", "MTEXT" -> {
                    val e = value(10); val n = value(20)
                    val label = groups.filter { it.first == 1 || it.first == 3 }.joinToString("") { it.second }
                    if (e != null && n != null && label.isNotBlank()) labels.add(TextLabel(label, e, n, value(30) ?: 0.0))
                }
                "LINE" -> {
                    val x1 = value(10); val y1 = value(20)
                    val x2 = value(11); val y2 = value(21)
                    if (x1 != null && y1 != null && x2 != null && y2 != null) {
                        lineEntities.add(DrawLine(Vertex(x1, y1, value(30) ?: 0.0), Vertex(x2, y2, value(31) ?: 0.0)))
                    }
                }
                "LWPOLYLINE" -> {
                    val vertices = mutableListOf<Vertex>()
                    var pendingX: Double? = null
                    var elevation = 0.0
                    groups.forEach { (code, text) ->
                        when (code) {
                            38 -> elevation = text.toDoubleOrNull() ?: elevation
                            10 -> pendingX = text.toDoubleOrNull()
                            20 -> {
                                val x = pendingX
                                val y = text.toDoubleOrNull()
                                if (x != null && y != null) vertices.add(Vertex(x, y, elevation))
                                pendingX = null
                            }
                        }
                    }
                    for (i in 0 until vertices.size - 1) lineEntities.add(DrawLine(vertices[i], vertices[i + 1]))
                    val flags = groups.firstOrNull { it.first == 70 }?.second?.toIntOrNull() ?: 0
                    if (flags and 1 != 0 && vertices.size > 2) {
                        lineEntities.add(DrawLine(vertices.last(), vertices.first()))
                    }
                }
            }
        }

        var index = 0
        while (index + 1 < rawLines.size) {
            val code = rawLines[index].trim().toIntOrNull()
            val content = rawLines[index + 1].trimEnd()
            if (code == null) {
                index += 2
                continue
            }
            if (code == 0) {
                finishEntity()
                entityType = content
                groups.clear()
            } else if (entityType.isNotEmpty()) {
                groups.add(code to content)
            }
            index += 2
        }
        finishEntity()

        val sourcePointsRaw = if (pointEntities.isNotEmpty()) pointEntities else circleCenters
        val sourcePoints = sourcePointsRaw.map { it.copy(e = it.e * unitScale, n = it.n * unitScale, h = it.h * unitScale) }
        val scaledLabels = labels.map { it.copy(e = it.e * unitScale, n = it.n * unitScale, h = it.h * unitScale) }
        val scaledLines = lineEntities.map { line ->
            DrawLine(
                Vertex(line.a.e * unitScale, line.a.n * unitScale, line.a.h * unitScale),
                Vertex(line.b.e * unitScale, line.b.n * unitScale, line.b.h * unitScale)
            )
        }
        val rangeE = (sourcePoints.maxOfOrNull { it.e } ?: 0.0) - (sourcePoints.minOfOrNull { it.e } ?: 0.0)
        val rangeN = (sourcePoints.maxOfOrNull { it.n } ?: 0.0) - (sourcePoints.minOfOrNull { it.n } ?: 0.0)
        val labelTolerance = (max(rangeE, rangeN) * 0.02).coerceAtLeast(0.50)
        val usedLabels = mutableSetOf<Int>()
        val namedPoints = sourcePoints.mapIndexed { pointIndex, p ->
            val nearest = scaledLabels.mapIndexedNotNull { labelIndex, label ->
                if (labelIndex in usedLabels) return@mapIndexedNotNull null
                val d = hypot(label.e - p.e, label.n - p.n)
                if (d <= labelTolerance) Triple(labelIndex, label, d) else null
            }.minByOrNull { it.third }
            val name = nearest?.let {
                usedLabels.add(it.first)
                it.second.text
            } ?: "P${pointIndex + 1}"
            p.copy(name = name)
        }

        // If a simple DXF has labels but no POINT/CIRCLE entities, retain text positions as points.
        val finalPoints = if (namedPoints.isNotEmpty()) namedPoints else scaledLabels.map { label ->
            DxfPoint(label.text, label.e, label.n, label.h)
        }
        return DxfDrawing(finalPoints, scaledLines)
    }

    private fun dxfUnitScale(rawLines: List<String>): Double {
        var i = 0
        while (i + 3 < rawLines.size) {
            val code = rawLines[i].trim().toIntOrNull()
            val value = rawLines[i + 1].trim()
            if (code == 9 && value.equals("\$INSUNITS", ignoreCase = true)) {
                val unitCode = rawLines[i + 2].trim().toIntOrNull()
                val unitValue = rawLines[i + 3].trim().toIntOrNull()
                if (unitCode == 70 && unitValue != null) {
                    return when (unitValue) {
                        1 -> 0.0254       // inches
                        2 -> 0.3048       // feet
                        3 -> 1609.344     // miles
                        4 -> 0.001        // millimetres
                        5 -> 0.01         // centimetres
                        6 -> 1.0          // metres
                        7 -> 0.000001     // micrometres
                        8 -> 1000.0       // kilometres
                        else -> 1.0        // unitless: assume metres
                    }
                }
            }
            i += 2
        }
        return 1.0 // Most surveying DXF files without INSUNITS are treated as metres.
    }
}

class PlotView(context: Context) : View(context) {
    var snapEnabled: Boolean = true
    var onLineTap: ((Vertex, String?) -> Unit)? = null
    var onSelect: ((Int, Int, Int) -> Unit)? = null
    var onCoordinate: ((Double, Double) -> Unit)? = null
    var lineToolEnabled: Boolean = false

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var surveyPoints: List<SurveyPoint> = emptyList()
    private var drawingLines: List<DrawLine> = emptyList()
    private var drawingPolylines: List<DrawPolyline> = emptyList()
    private var designSurface: RoadDesignSurface? = null
    private var designChecks: List<DesignCheck> = emptyList()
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
    private var multiTouch = false
    private var lineStart: Vertex? = null
    private var cursorVertex: Vertex? = null
    private var cursorSnapped = false
    private val density = resources.displayMetrics.density

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val oldZoom = zoom
                zoom = (zoom * detector.scaleFactor).coerceIn(0.10f, 120f)
                val factor = zoom / oldZoom
                panX = detector.focusX - (detector.focusX - panX) * factor
                panY = detector.focusY - (detector.focusY - panY) * factor
                invalidate()
                return true
            }
        }
    )

    fun setData(points: List<SurveyPoint>, lines: List<DrawLine>, polylines: List<DrawPolyline> = emptyList(), fit: Boolean = false) {
        val wasEmpty = surveyPoints.isEmpty() && drawingLines.isEmpty() && drawingPolylines.isEmpty()
        surveyPoints = points.toList()
        drawingLines = lines.toList()
        drawingPolylines = polylines.toList()
        if (fit || (!initialized && (surveyPoints.isNotEmpty() || drawingLines.isNotEmpty()))) {
            fitToData()
        } else if (wasEmpty && (surveyPoints.isNotEmpty() || drawingLines.isNotEmpty())) {
            fitToData()
        }
        invalidate()
    }

    fun setLineStart(vertex: Vertex?) {
        lineStart = vertex
        cursorVertex = null
        cursorSnapped = false
        invalidate()
    }

    fun setDesignSurface(surface: RoadDesignSurface?, checks: List<DesignCheck>) {
        designSurface = surface
        designChecks = checks.toList()
        if (surface != null) fitToData()
        invalidate()
    }

    fun designCheckCount(): Int = designChecks.size

    fun fitToDataPublic() {
        fitToData()
    }

    private fun fitToData() {
        if (width <= 0 || height <= 0) return
        val surface = designSurface
        val designBounds = if (surface == null) emptyList() else listOf(
            surface.pointAt(0.0, surface.width / 2.0), surface.pointAt(0.0, -surface.width / 2.0),
            surface.pointAt(surface.length, surface.width / 2.0), surface.pointAt(surface.length, -surface.width / 2.0)
        )
        val all = surveyPoints.map { Vertex(it.eastMeters(), it.northMeters(), it.heightMeters()) } +
            drawingLines.flatMap { listOf(it.a, it.b) } + drawingPolylines.flatMap { it.vertices } + designBounds
        if (all.isEmpty()) {
            centerE = 0.0
            centerN = 0.0
            baseScale = 1f
            zoom = 1f
            panX = 0f
            panY = 0f
            initialized = true
            invalidate()
            return
        }
        val minE = all.minOf { it.e }
        val maxE = all.maxOf { it.e }
        val minN = all.minOf { it.n }
        val maxN = all.maxOf { it.n }
        centerE = (minE + maxE) / 2.0
        centerN = (minN + maxN) / 2.0
        val rangeE = (maxE - minE).coerceAtLeast(0.5)
        val rangeN = (maxN - minN).coerceAtLeast(0.5)
        val availableWidth = (width - dp(110)).coerceAtLeast(dp(60)).toFloat()
        val availableHeight = (height - dp(70)).coerceAtLeast(dp(60)).toFloat()
        baseScale = min(availableWidth / rangeE.toFloat(), availableHeight / rangeN.toFloat())
            .coerceIn(0.000001f, 1_000_000f)
        zoom = 1f
        panX = 0f
        panY = 0f
        initialized = true
        invalidate()
    }

    private fun dp(value: Int): Int = (value * density).toInt()

    private fun screen(vertex: Vertex): PointF = PointF(
        width / 2f + ((vertex.e - centerE) * baseScale * zoom).toFloat() + panX,
        height / 2f - ((vertex.n - centerN) * baseScale * zoom).toFloat() + panY
    )

    private fun world(x: Float, y: Float): Vertex = Vertex(
        centerE + ((x - width / 2f - panX) / (baseScale * zoom)).toDouble(),
        centerN - ((y - height / 2f - panY) / (baseScale * zoom)).toDouble(),
        0.0
    )

    private fun resolveSnap(x: Float, y: Float): Pair<Vertex, String?> {
        if (snapEnabled) {
            var best: SurveyPoint? = null
            var bestDistance = dp(38).toFloat()
            surveyPoints.forEach { point ->
                val s = screen(Vertex(point.eastMeters(), point.northMeters(), point.heightMeters()))
                val distance = hypot(s.x - x, s.y - y)
                if (distance < bestDistance) {
                    bestDistance = distance
                    best = point
                }
            }
            val point = best
            if (point != null) {
                return Vertex(point.eastMeters(), point.northMeters(), point.heightMeters()) to point.id
            }
        }
        return world(x, y) to null
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (!initialized) fitToData()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(COLOR_BACKGROUND)
        drawGrid(canvas)
        drawRoadDesign(canvas)

        paint.style = Paint.Style.STROKE
        paint.pathEffect = null
        paint.strokeWidth = dp(2).toFloat()
        paint.color = COLOR_BLUE
        drawingLines.forEach { line ->
            val a = screen(line.a)
            val b = screen(line.b)
            canvas.drawLine(a.x, a.y, b.x, b.y, paint)
            drawLengthLabel(canvas, a, b, line.a, line.b)
        }
        drawingPolylines.forEach { polyline ->
            for (i in 0 until polyline.vertices.size - 1) {
                val va = polyline.vertices[i]
                val vb = polyline.vertices[i + 1]
                val a = screen(va)
                val b = screen(vb)
                canvas.drawLine(a.x, a.y, b.x, b.y, paint)
                drawLengthLabel(canvas, a, b, va, vb)
            }
        }

        // Draw survey points as real markers and retain their original GSI identifiers.
        surveyPoints.forEach { point ->
            val marker = screen(Vertex(point.eastMeters(), point.northMeters(), point.heightMeters()))
            paint.style = Paint.Style.FILL
            paint.color = COLOR_POINT
            canvas.drawCircle(marker.x, marker.y, dp(4).toFloat(), paint)
            paint.color = Color.WHITE
            paint.textSize = dp(11).toFloat()
            canvas.drawText(point.id, marker.x + dp(7), marker.y - dp(5), paint)
        }

        designChecks.forEach { check ->
            val p = screen(Vertex(check.e, check.n, check.h))
            paint.style = Paint.Style.FILL
            paint.color = when {
                check.deltaH > 0.005 -> 0xFFFF625F.toInt()
                check.deltaH < -0.005 -> 0xFF45D483.toInt()
                else -> 0xFFFFD166.toInt()
            }
            canvas.drawCircle(p.x, p.y, dp(5).toFloat(), paint)
            paint.textSize = dp(10).toFloat()
            paint.color = Color.WHITE
            val amount = when {
                check.deltaH > 0.005 -> "CUT ${String.format(Locale.US, "%.1f", check.deltaH * 100.0)}cm"
                check.deltaH < -0.005 -> "FILL ${String.format(Locale.US, "%.1f", -check.deltaH * 100.0)}cm"
                else -> "ON DESIGN"
            }
            canvas.drawText("${check.id} $amount", p.x + dp(7), p.y - dp(7), paint)
        }

        val start = lineStart
        val cursor = cursorVertex
        if (start != null && cursor != null) {
            val a = screen(start)
            val b = screen(cursor)
            paint.style = Paint.Style.STROKE
            paint.color = COLOR_ACCENT
            paint.strokeWidth = dp(2).toFloat()
            paint.pathEffect = DashPathEffect(floatArrayOf(dp(8).toFloat(), dp(5).toFloat()), 0f)
            canvas.drawLine(a.x, a.y, b.x, b.y, paint)
            paint.pathEffect = null
        }

        if (cursor != null) {
            val point = screen(cursor)
            paint.style = Paint.Style.STROKE
            paint.color = if (cursorSnapped) COLOR_ACCENT else 0xFFB9C7D8.toInt()
            paint.strokeWidth = 1.5f * density
            canvas.drawCircle(point.x, point.y, dp(if (cursorSnapped) 10 else 7).toFloat(), paint)
            canvas.drawLine(point.x - dp(13), point.y, point.x + dp(13), point.y, paint)
            canvas.drawLine(point.x, point.y - dp(13), point.x, point.y + dp(13), paint)
        }
        paint.pathEffect = null
        paint.style = Paint.Style.FILL
    }

    private fun drawRoadDesign(canvas: Canvas) {
        val surface = designSurface ?: return
        val half = surface.width / 2.0
        val startLeft = screen(surface.pointAt(0.0, half))
        val startRight = screen(surface.pointAt(0.0, -half))
        val endLeft = screen(surface.pointAt(surface.length, half))
        val endRight = screen(surface.pointAt(surface.length, -half))
        val startCrown = screen(surface.pointAt(0.0, 0.0))
        val endCrown = screen(surface.pointAt(surface.length, 0.0))
        val fillPath = Path().apply {
            moveTo(startLeft.x, startLeft.y)
            lineTo(endLeft.x, endLeft.y)
            lineTo(endRight.x, endRight.y)
            lineTo(startRight.x, startRight.y)
            close()
        }
        paint.style = Paint.Style.FILL
        paint.color = 0x3036A8FF
        canvas.drawPath(fillPath, paint)
        paint.style = Paint.Style.STROKE
        paint.pathEffect = null
        paint.strokeWidth = dp(2).toFloat()
        paint.color = 0xFF36A8FF.toInt()
        canvas.drawLine(startLeft.x, startLeft.y, endLeft.x, endLeft.y, paint)
        canvas.drawLine(startRight.x, startRight.y, endRight.x, endRight.y, paint)
        canvas.drawLine(startLeft.x, startLeft.y, startRight.x, startRight.y, paint)
        canvas.drawLine(endLeft.x, endLeft.y, endRight.x, endRight.y, paint)
        paint.color = 0xFFFFD166.toInt()
        paint.strokeWidth = dp(3).toFloat()
        canvas.drawLine(startCrown.x, startCrown.y, endCrown.x, endCrown.y, paint)
        paint.style = Paint.Style.FILL
        paint.textSize = dp(11).toFloat()
        paint.color = 0xFF8CCBFF.toInt()
        canvas.drawText("A", startCrown.x + dp(5), startCrown.y - dp(5), paint)
        canvas.drawText("B", endCrown.x + dp(5), endCrown.y - dp(5), paint)
    }

    private fun drawLengthLabel(canvas: Canvas, a: PointF, b: PointF, va: Vertex, vb: Vertex) {
        val length = hypot(vb.e - va.e, vb.n - va.n)
        val label = String.format(Locale.US, "%.2f m", length)
        val x = (a.x + b.x) / 2f
        val y = (a.y + b.y) / 2f - dp(5)
        paint.style = Paint.Style.FILL
        paint.textSize = dp(10).toFloat()
        paint.textAlign = Paint.Align.CENTER
        paint.color = 0xFF07111D.toInt()
        paint.setShadowLayer(dp(2).toFloat(), 0f, 0f, Color.BLACK)
        canvas.drawText(label, x + 1f, y + 1f, paint)
        paint.clearShadowLayer()
        paint.color = 0xFFEAF4FF.toInt()
        canvas.drawText(label, x, y, paint)
        paint.textAlign = Paint.Align.LEFT
        paint.style = Paint.Style.STROKE
    }

    private fun hitTest(x: Float, y: Float): Triple<Int, Int, Int> {
        var bestPoint = -1
        var bestPointDistance = dp(24).toFloat()
        surveyPoints.forEachIndexed { index, point ->
            val p = screen(Vertex(point.eastMeters(), point.northMeters(), point.heightMeters()))
            val d = hypot(p.x - x, p.y - y)
            if (d < bestPointDistance) { bestPointDistance = d; bestPoint = index }
        }
        if (bestPoint >= 0) return Triple(bestPoint, -1, -1)
        fun distanceToSegment(px: Float, py: Float, a: PointF, b: PointF): Float {
            val dx = b.x - a.x; val dy = b.y - a.y
            val denom = dx * dx + dy * dy
            val t = if (denom <= 0.001f) 0f else (((px - a.x) * dx + (py - a.y) * dy) / denom).coerceIn(0f, 1f)
            return hypot(px - (a.x + t * dx), py - (a.y + t * dy))
        }
        var bestLine = -1
        var bestPolyline = -1
        var bestDistance = dp(18).toFloat()
        drawingLines.forEachIndexed { index, line ->
            val d = distanceToSegment(x, y, screen(line.a), screen(line.b))
            if (d < bestDistance) { bestDistance = d; bestLine = index; bestPolyline = -1 }
        }
        drawingPolylines.forEachIndexed { index, polyline ->
            for (i in 0 until polyline.vertices.size - 1) {
                val d = distanceToSegment(x, y, screen(polyline.vertices[i]), screen(polyline.vertices[i + 1]))
                if (d < bestDistance) { bestDistance = d; bestLine = -1; bestPolyline = index }
            }
        }
        return Triple(-1, bestLine, bestPolyline)
    }

    private fun drawGrid(canvas: Canvas) {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f
        paint.color = 0xFF152235.toInt()
        val step = dp(44).toFloat()
        var x = 0f
        while (x <= width) {
            canvas.drawLine(x, 0f, x, height.toFloat(), paint)
            x += step
        }
        var y = 0f
        while (y <= height) {
            canvas.drawLine(0f, y, width.toFloat(), y, paint)
            y += step
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = event.x
                lastY = event.y
                moved = false
                multiTouch = false
                if (lineToolEnabled && lineStart != null) updateCursor(event.x, event.y)
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                multiTouch = true
                moved = true
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount > 1) {
                    multiTouch = true
                    return true
                }
                if (lineToolEnabled && lineStart != null) {
                    updateCursor(event.x, event.y)
                } else {
                    val dx = event.x - lastX
                    val dy = event.y - lastY
                    if (abs(dx) > dp(2) || abs(dy) > dp(2)) moved = true
                    if (moved && !scaleDetector.isInProgress) {
                        panX += dx
                        panY += dy
                        invalidate()
                    }
                }
                lastX = event.x
                lastY = event.y
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                multiTouch = true
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (multiTouch || scaleDetector.isInProgress) {
                    multiTouch = false
                    return true
                }
                if (lineToolEnabled && !moved) {
                    val (vertex, name) = resolveSnap(event.x, event.y)
                    cursorVertex = vertex
                    cursorSnapped = name != null
                    onCoordinate?.invoke(vertex.e, vertex.n)
                    onLineTap?.invoke(vertex, name)
                } else if (!moved) {
                    val selection = hitTest(event.x, event.y)
                    onSelect?.invoke(selection.first, selection.second, selection.third)
                    if (selection.first < 0 && selection.second < 0 && selection.third < 0) {
                        val (vertex, _) = resolveSnap(event.x, event.y)
                        onCoordinate?.invoke(vertex.e, vertex.n)
                    }
                }
                performClick()
                invalidate()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                multiTouch = false
                return true
            }
        }
        return true
    }

    private fun updateCursor(x: Float, y: Float) {
        val (vertex, name) = resolveSnap(x, y)
        cursorVertex = vertex
        cursorSnapped = name != null
        onCoordinate?.invoke(vertex.e, vertex.n)
        invalidate()
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
