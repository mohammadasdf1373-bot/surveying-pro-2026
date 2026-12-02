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
import org.json.JSONArray
import org.json.JSONObject

data class SurveyPoint(
    val id: String,
    val e: String,       // مقدار خام GSI؛ بدون تقسیم یا تغییر
    val n: String,
    val h: String,
    val raw: String,
    val description: String = "",
    val color: Int = Color.rgb(255, 171, 64)
) {
    // مقادیر Wordهای مختصات در این قالب GSI بر حسب میلی‌متر ذخیره شده‌اند.
    // برای محاسبات نقشه و DXF به متر تبدیل می‌شوند؛ رشته خام در e/n/h حفظ می‌شود.
    fun east() = e.toDoubleOrNull() ?: 0.0
    fun north() = n.toDoubleOrNull() ?: 0.0
    fun elev() = h.toDoubleOrNull() ?: 0.0
}

data class Vertex(val e: Double, val n: Double, val h: Double = 0.0, val color: Int = Color.rgb(52, 164, 255))
data class DxfTextLabel(val e: Double, val n: Double, val height: Double, val rotation: Double, val text: String, val color: Int)
data class DxfCurveEntity(
    val centerE: Double, val centerN: Double,
    val axisUE: Double, val axisUN: Double,
    val axisVE: Double, val axisVN: Double,
    val startAngle: Double, val endAngle: Double,
    val color: Int, val closed: Boolean = false
)

data class AlignGroupSelection(
    val pointIndices: Set<Int>,
    val lineIndices: Set<Int>,
    val includesActiveLine: Boolean,
    val curveIndices: Set<Int> = emptySet(),
    val textLabelIndices: Set<Int> = emptySet()
)

data class DesignSurface(
    val start: Vertex,
    val end: Vertex,
    val leftWidth: Double,
    val rightWidth: Double,
    // Positive grade rises away from the axis; negative grade falls away.
    val leftCrossSlope: Double,
    val rightCrossSlope: Double
)

data class DrawingDocument(
    val id: String,
    var name: String,
    val points: MutableList<SurveyPoint> = mutableListOf(),
    val lines: MutableList<MutableList<Vertex>> = mutableListOf(),
    val activeLine: MutableList<Vertex> = mutableListOf(),
    var surface: DesignSurface? = null,
    val textLabels: MutableList<DxfTextLabel> = mutableListOf(),
    val curves: MutableList<DxfCurveEntity> = mutableListOf()
)

class MainActivity : Activity() {

    private lateinit var usb: UsbManager
    private var usbReceiverRegistered = false
    private lateinit var usbDataReceiver: android.content.BroadcastReceiver
    private lateinit var toolsPanel: LinearLayout

    private val points = mutableListOf<SurveyPoint>()
    private val drawings = mutableListOf<DrawingDocument>()
    private var activeDrawingId: String = ""
    private var loadingDrawing = false
    private val lines = mutableListOf<MutableList<Vertex>>()
    private val dxfTextLabels = mutableListOf<DxfTextLabel>()
    private val dxfCurves = mutableListOf<DxfCurveEntity>()
    // Selected points and complete polylines that move together during ALIGN.
    private val alignmentGroupIndices = mutableSetOf<Int>()
    private val alignmentGroupLineIndices = mutableSetOf<Int>()
    private var alignmentGroupIncludesActiveLine = false
    // Separate storage: changing colors must never replace the ALIGN selection.
    private val quickSelectedCurveIndices = mutableSetOf<Int>()
    private val quickSelectedTextIndices = mutableSetOf<Int>()
    private val colorGroupPointIndices = mutableSetOf<Int>()
    private val colorGroupLineIndices = mutableSetOf<Int>()
    private var colorGroupIncludesActiveLine = false
    private val alignPicked = mutableListOf<Vertex>()
    private var clipboardPoints: List<SurveyPoint> = emptyList()
    private var clipboardLines: List<List<Vertex>> = emptyList()
    private var clipboardAnchor: Vertex? = null
    private var activeLine = mutableListOf<Vertex>()
    private val buffer = StringBuilder()
    private val pendingGsiRecord = StringBuilder()

    // سطح طراحی: محور بین دو نقطه سه‌بعدی؛ تراز در عرض ثابت است.
    private var designSurface: DesignSurface? = null
    private var surfaceControlActive = false

    private lateinit var status: TextView
    private lateinit var pointList: TextView
    private lateinit var plot: PlotView
    private lateinit var mapContainer: FrameLayout

    private enum class DrawMode { POINTS, FREE }
    private var drawMode = DrawMode.POINTS
    // Live measurements are connected automatically until Finish Line is pressed.
    private var autoLineEnabled = true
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

        val header = TextView(this).apply {
            text = "SURVEYING PRO  |  نقشه‌برداری"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.rgb(0, 145, 190), Color.rgb(24, 64, 105))
            ).apply { cornerRadius = dp(12).toFloat() }
        }
        root.addView(header, LinearLayout.LayoutParams(-1, -2))

        status = TextView(this).apply {
            text = "آماده | برای نمایش ابزارها یکی از گروه‌ها را انتخاب کن"
            textSize = 12f
            setTextColor(Color.rgb(190, 225, 238))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.rgb(21, 34, 52))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.rgb(38, 83, 112))
            }
        }
        val statusParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(7) }
        root.addView(status, statusParams)

        val categoryScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            setPadding(0, dp(7), 0, dp(5))
        }
        val categoryRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        categoryScroll.addView(categoryRow)
        root.addView(categoryScroll, LinearLayout.LayoutParams(-1, -2))

        toolsPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(7), dp(5), dp(7), dp(5))
            background = GradientDrawable().apply {
                setColor(Color.rgb(19, 30, 46))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.rgb(39, 72, 99))
            }
            visibility = View.GONE
        }
        root.addView(toolsPanel, LinearLayout.LayoutParams(-1, -2))

        fun toolGroup(title: String, actions: List<Pair<String, () -> Unit>>) {
            val active = toolsPanel.tag == title
            toolsPanel.removeAllViews()
            if (active) {
                toolsPanel.visibility = View.GONE
                toolsPanel.tag = null
                return
            }
            toolsPanel.tag = title
            toolsPanel.visibility = View.VISIBLE
            val heading = TextView(this).apply {
                text = "ابزارهای $title"
                setTextColor(Color.rgb(0, 210, 190))
                textSize = 12f
                setPadding(dp(5), dp(2), dp(5), dp(6))
            }
            toolsPanel.addView(heading)
            actions.chunked(3).forEach { group ->
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                group.forEach { item ->
                    row.addView(Button(this).apply {
                        text = item.first
                        textSize = 11f
                        isAllCaps = false
                        minHeight = dp(42)
                        setTextColor(Color.WHITE)
                        backgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(34, 91, 126))
                        setOnClickListener { item.second.invoke() }
                    }, LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                        setMargins(dp(3), dp(2), dp(3), dp(2))
                    })
                }
                repeat(3 - group.size) {
                    row.addView(View(this), LinearLayout.LayoutParams(0, dp(44), 1f))
                }
                toolsPanel.addView(row)
            }
        }
        fun category(title: String, color: Int, actions: List<Pair<String, () -> Unit>>) {
            categoryRow.addView(Button(this).apply {
                text = title
                textSize = 12f
                isAllCaps = false
                minHeight = dp(44)
                setTextColor(Color.WHITE)
                backgroundTintList = android.content.res.ColorStateList.valueOf(color)
                setOnClickListener { toolGroup(title, actions) }
            }, LinearLayout.LayoutParams(dp(92), dp(44)).apply {
                setMargins(dp(3), 0, dp(3), 0)
            })
        }

        category("نقاط", Color.rgb(26, 116, 132), listOf(
            "انتخاب نقاط" to {
                drawMode = DrawMode.POINTS
                plot.mode = PlotView.Mode.POINTS
                status.text = "حالت انتخاب نقاط فعال است."
            },
            "حذف نقطه" to {
                drawMode = DrawMode.POINTS
                plot.mode = PlotView.Mode.DELETE_POINT
                status.text = "حالت حذف فعال شد؛ روی علامت نقطه موردنظر بزن."
            },
            "نمایش همه" to { plot.fitToDataPublic() },
            "Snap روشن/خاموش" to {
                snapEnabled = !snapEnabled
                plot.snapEnabled = snapEnabled
                status.text = if (snapEnabled) "اسنپ به نقاط روشن است." else "اسنپ خاموش است."
            }
        ))
        category("خطوط", Color.rgb(44, 105, 151), listOf(
            "ترسیم خودکار" to {
                drawMode = DrawMode.POINTS
                plot.mode = PlotView.Mode.POINTS
                autoLineEnabled = true
                status.text = "ترسیم خودکار فعال شد؛ برداشت‌های توتال‌استیشن به خط جاری وصل می‌شوند."
            },
            "ترسیم پلی‌لاین" to {
                autoLineEnabled = false
                drawMode = DrawMode.POINTS
                plot.mode = PlotView.Mode.POLYLINE
                status.text = "ترسیم آزاد فعال است؛ هر جای صفحه لمس کنی رأس ساخته می‌شود و اسنپ به نقاط و رأس‌های خطوط اولویت دارد."
            },
            "قطع پلی‌لاین" to {
                if (plot.mode == PlotView.Mode.POLYLINE) finishLine()
                plot.mode = PlotView.Mode.POINTS
                status.text = "پلی‌لاین قطع و ذخیره شد. برای مسیر بعدی «ترسیم پلی‌لاین» را بزن."
            },
            "قطع ترسیم خودکار" to {
                autoLineEnabled = false
                status.text = "ترسیم خودکار متوقف شد؛ خط ناتمام و تمام رأس‌های آن حفظ شدند."
            },
            "پایان خط" to { finishLine() },
            "بستن محدوده" to { closeLine() },
            "Undo" to { undo() },
            "پاک‌کردن خطوط" to {
                lines.clear()
                activeLine.clear()
                plot.setData(points, lines, activeLine, designSurface, dxfTextLabels, dxfCurves)
                status.text = "خطوط پاک شدند؛ نقاط حفظ شدند."
            }
        ))
        category("سطح", Color.rgb(105, 83, 155), listOf(
            "تعریف سطح طراحی" to { configureDesignSurface() },
            "شروع کنترل سطح" to { startSurfaceControl() },
            "توقف کنترل" to { stopSurfaceControl() }
        ))
        category("توتال", Color.rgb(26, 130, 102), listOf(
            "اتصال توتال‌استیشن" to { connectUsb() },
            "قطع اتصال" to { disconnectUsb() }
        ))
        category("فایل", Color.rgb(133, 91, 42), listOf(
            "Copy گروه" to { copyDrawingSelection() },
            "Move گروه" to { startMoveSelectedGroup() },
            "Paste" to { startPaste(false) },
            "Paste to Original Coordinates" to { startPaste(true) },
            "نمایش طول قطعات" to {
                plot.showSegmentLengths = !plot.showSegmentLengths
                plot.invalidate()
                status.text = if (plot.showSegmentLengths) "نمایش طول هر قطعه فعال شد." else "نمایش طول قطعات غیرفعال شد؛ برای نقشه خلوت‌تر."
            },
            "انتخاب محدوده برای حذف" to {
                plot.mode = PlotView.Mode.DELETE_SELECT
                status.text = "کادر را دور داده اضافی بکش؛ خطوط، پلی‌لاین‌ها، دایره‌ها، قوس‌ها و متن‌های داخل محدوده انتخاب می‌شوند."
            },
            "باز کردن GSI" to { openGsi() },
            "ورود DXF" to { openDxf() },
            "خروجی DXF" to { requestDxf() },
            "خروجی CSV" to { requestCsv() },
            "نقشه جدید" to { newDrawing() },
            "مدیریت نقشه‌ها" to { showDrawingManager() },
            "GPS" to { openGpsMap() },
            "بازگشت به CAD" to { showCadView() }
        ))
        category("ALIGN", Color.rgb(116, 83, 150), listOf(
            "ساخت گروه برداشت" to { selectAlignmentGroup() },
            "انتخاب گروه با کادر" to {
                plot.mode = PlotView.Mode.SELECT_GROUP
                status.text = "کادر سبز را دور نقاط و پلی‌لاین‌های موردنظر بکش."
            },
            "تغییر رنگ" to {
                plot.mode = PlotView.Mode.COLOR_SELECT
                status.text = "کادر را دور نقاط و پلی‌لاین‌هایی بکش که می‌خواهی رنگشان تغییر کند."
            },
            "اجرای ALIGN" to { alignSelectedGroup() },
            "لغو انتخاب گروه" to {
                alignmentGroupIndices.clear()
                alignmentGroupLineIndices.clear()
                alignmentGroupIncludesActiveLine = false
                persistAlignmentGroup()
                status.text = "گروه ALIGN لغو شد؛ مختصات هیچ عارضه‌ای تغییر نکرد."
            }
        ))

        plot = PlotView(this)
        plot.snapEnabled = snapEnabled
        plot.onPasteTap = { target -> pasteClipboardAt(target) }
        plot.onAlignPointTap = { vertex -> handleAlignPointPicked(vertex) }
        plot.onPointTap = { point ->
            if (plot.mode == PlotView.Mode.DELETE_POINT) {
                confirmDeletePoint(point)
            } else if (drawMode == DrawMode.POINTS) {
                addVertex(Vertex(point.east(), point.north(), point.elev()))
            }
        }
        plot.onFreeTap = { vertex ->
            if (drawMode == DrawMode.FREE) addVertex(vertex)
        }
        plot.onPolylineTap = { vertex ->
            if (plot.mode == PlotView.Mode.POLYLINE) addVertex(vertex)
        }
        plot.onQuickSelection = { selection -> showSelectionActions(selection) }
        // Keep the original ALIGN/COPY group-selection path unchanged.
        plot.onGroupBoxSelected = { selection ->
            val wasCopySelection = plot.mode == PlotView.Mode.COPY_SELECT
            alignmentGroupIndices.clear()
            alignmentGroupIndices.addAll(selection.pointIndices)
            alignmentGroupLineIndices.clear()
            alignmentGroupLineIndices.addAll(selection.lineIndices)
            alignmentGroupIncludesActiveLine = selection.includesActiveLine
            persistAlignmentGroup()
            plot.mode = PlotView.Mode.POINTS
            val lineCount = alignmentGroupLineIndices.size + if (alignmentGroupIncludesActiveLine) 1 else 0
            if (wasCopySelection) captureDrawingSelection()
            else status.text = "گروه انتخاب شد: ${alignmentGroupIndices.size} نقطه و ${lineCount} پلی‌لاین. برای جابه‌جایی «Move گروه» را بزن."
        }
        // COLOR selection is isolated and does not alter the stored ALIGN group.
        plot.onColorGroupBoxSelected = { selection ->
            colorGroupPointIndices.clear()
            colorGroupPointIndices.addAll(selection.pointIndices)
            colorGroupLineIndices.clear()
            colorGroupLineIndices.addAll(selection.lineIndices)
            colorGroupIncludesActiveLine = selection.includesActiveLine
            plot.mode = PlotView.Mode.POINTS
            chooseGroupColor()
        }
        plot.onMoveGroup = { de, dn -> moveSelectedGroupBy(de, dn) }
        mapContainer = FrameLayout(this)
        mapContainer.addView(plot, FrameLayout.LayoutParams(-1, -1))
        root.addView(mapContainer, LinearLayout.LayoutParams(-1, 0, 1f))

        pointList = TextView(this).apply { textSize = 11f; setTextColor(Color.LTGRAY); setPadding(8, 8, 8, 8) }
        val scroll = ScrollView(this).apply { addView(pointList) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, dp(66)))

        setContentView(root)
        restoreDrawingsAsync()
        usbDataReceiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    UsbSerialService.ACTION_DATA -> {
                        val data = intent.getStringExtra(UsbSerialService.EXTRA_DATA) ?: return
                        consume(data)
                    }
                    UsbSerialService.ACTION_STATE -> {
                        val message = intent.getStringExtra(UsbSerialService.EXTRA_MESSAGE) ?: return
                        status.text = message
                    }
                }
            }
        }
        val usbFilter = android.content.IntentFilter().apply {
            addAction(UsbSerialService.ACTION_DATA)
            addAction(UsbSerialService.ACTION_STATE)
        }
        registerReceiver(usbDataReceiver, usbFilter)
        usbReceiverRegistered = true
    }

    private fun showSelectionActions(selection: AlignGroupSelection) {
        plot.mode = PlotView.Mode.POINTS
        alignmentGroupIndices.clear(); alignmentGroupIndices.addAll(selection.pointIndices)
        alignmentGroupLineIndices.clear(); alignmentGroupLineIndices.addAll(selection.lineIndices)
        alignmentGroupIncludesActiveLine = selection.includesActiveLine
        colorGroupPointIndices.clear(); colorGroupPointIndices.addAll(selection.pointIndices)
        colorGroupLineIndices.clear(); colorGroupLineIndices.addAll(selection.lineIndices)
        quickSelectedCurveIndices.clear(); quickSelectedCurveIndices.addAll(selection.curveIndices)
        quickSelectedTextIndices.clear(); quickSelectedTextIndices.addAll(selection.textLabelIndices)
        colorGroupIncludesActiveLine = selection.includesActiveLine
        persistAlignmentGroup()
        val lineCount = selection.lineIndices.size + if (selection.includesActiveLine) 1 else 0
        val options = arrayOf("گروه‌بندی و آماده‌سازی Copy", "تغییر رنگ", "حذف محدوده")
        android.app.AlertDialog.Builder(this)
            .setTitle("انتخاب: " + selection.pointIndices.size + " نقطه، " + lineCount + " خط/پلی‌لاین، " + selection.curveIndices.size + " دایره/قوس و " + selection.textLabelIndices.size + " متن/بعد")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> { captureDrawingSelection(); status.text = "گروه‌بندی انجام شد؛ گروه برای Move و Copy آماده است." }
                    1 -> chooseGroupColor()
                    2 -> confirmDeleteSelectedGroup()
                }
            }
            .setNegativeButton("انصراف", null).show()
    }

    private fun confirmDeleteSelectedGroup() {
        val pointIndices = alignmentGroupIndices.filter { it in points.indices }.sortedDescending()
        val lineIndices = alignmentGroupLineIndices.filter { it in lines.indices }.sortedDescending()
        val includesActive = alignmentGroupIncludesActiveLine
        val curveIndices = quickSelectedCurveIndices.filter { it in dxfCurves.indices }.sortedDescending()
        val textIndices = quickSelectedTextIndices.filter { it in dxfTextLabels.indices }.sortedDescending()
        android.app.AlertDialog.Builder(this)
            .setTitle("حذف محدوده انتخاب‌شده")
            .setMessage("نقاط: ${pointIndices.size} | خطوط و پلی‌لاین‌ها: ${lineIndices.size + (if (includesActive) 1 else 0)} | دایره/قوس: ${curveIndices.size} | متن/ابعاد: ${textIndices.size}\nفقط موارد داخل کادر حذف می‌شوند.")
            .setNegativeButton("انصراف", null)
            .setPositiveButton("حذف") { _, _ ->
                lineIndices.forEach { lines.removeAt(it) }
                if (includesActive) activeLine.clear()
                pointIndices.forEach { points.removeAt(it) }
                curveIndices.forEach { dxfCurves.removeAt(it) }
                textIndices.forEach { dxfTextLabels.removeAt(it) }
                quickSelectedCurveIndices.clear(); quickSelectedTextIndices.clear()
                alignmentGroupIndices.clear(); alignmentGroupLineIndices.clear()
                alignmentGroupIncludesActiveLine = false
                colorGroupPointIndices.clear(); colorGroupLineIndices.clear()
                plot.highlightedLineIndices = emptySet()
                persistAlignmentGroup(); persistPoints(); persistDrawings(); refresh()
                status.text = "محدوده انتخاب‌شده حذف شد."
            }.show()
    }

    private fun chooseGroupColor() {
        val names = arrayOf("قرمز", "سبز", "آبی", "صورتی")
        val colors = intArrayOf(
            Color.rgb(229, 57, 53),
            Color.rgb(67, 160, 71),
            Color.rgb(30, 136, 229),
            Color.rgb(236, 64, 122)
        )
        android.app.AlertDialog.Builder(this)
            .setTitle("انتخاب رنگ گروه")
            .setItems(names) { _, which -> applyColorToSelectedGroup(colors[which], names[which]) }
            .setNegativeButton("انصراف", null)
            .show()
    }

    private fun applyColorToSelectedGroup(color: Int, colorName: String) {
        colorGroupPointIndices.forEach { index ->
            if (index in points.indices) points[index] = points[index].copy(color = color)
        }
        colorGroupLineIndices.forEach { index ->
            if (index in lines.indices) lines[index] = lines[index].map { it.copy(color = color) }.toMutableList()
        }
        if (colorGroupIncludesActiveLine) {
            activeLine.indices.forEach { index -> activeLine[index] = activeLine[index].copy(color = color) }
        }
        persistDrawings()
        plot.setData(points, lines, activeLine, designSurface, dxfTextLabels, dxfCurves)
        val selectedLineCount = colorGroupLineIndices.size + if (colorGroupIncludesActiveLine) 1 else 0
        status.text = "رنگ گروه انتخاب‌شده به $colorName تغییر کرد؛ ${colorGroupPointIndices.size} نقطه و $selectedLineCount پلی‌لاین."
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun configureDesignSurface() {
        // صفحه اول: مختصات محور و عرض‌های سطح
        val baseFields = listOf(
            "E نقطه اول (متر)", "N نقطه اول (متر)", "Z نقطه اول (متر)",
            "E نقطه دوم (متر)", "N نقطه دوم (متر)", "Z نقطه دوم (متر)",
            "عرض سطح به سمت چپ محور (متر)", "عرض سطح به سمت راست محور (متر)"
        )
        fun makePageLayout(): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(6), dp(18), dp(6))
        }
        fun addCaption(parent: LinearLayout, label: String) {
            parent.addView(TextView(this).apply {
                text = label
                setTextColor(Color.DKGRAY)
                textSize = 13f
                setPadding(0, dp(7), 0, dp(2))
            })
        }
        val baseLayout = makePageLayout()
        val baseEditors = baseFields.map { label ->
            addCaption(baseLayout, label)
            makeNumberField(label).also {
                baseLayout.addView(it, LinearLayout.LayoutParams(-1, dp(46)))
            }
        }
        val baseScroll = ScrollView(this).apply {
            isFillViewport = false
            addView(baseLayout)
        }

        val pageOne = android.app.AlertDialog.Builder(this)
            .setTitle("تعریف سطح طراحی سه‌بعدی | صفحه ۱ از ۲")
            .setMessage("ابتدا مختصات دو نقطه محور و عرض سطح در سمت چپ و راست را وارد کن.")
            .setView(baseScroll)
            .setNegativeButton("انصراف", null)
            .setPositiveButton("بعدی", null)
            .create()

        pageOne.setOnShowListener {
            pageOne.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val baseValues = baseEditors.map {
                    it.text.toString().trim().replace(',', '.').toDoubleOrNull()
                }
                val bad = baseValues.indexOfFirst { it == null || !it.isFinite() }
                if (bad >= 0) {
                    baseEditors[bad].error = "عدد معتبر وارد کن"
                    return@setOnClickListener
                }
                val v = baseValues.map { it!! }
                val length = hypot(v[3] - v[0], v[4] - v[1])
                if (length < 0.001) {
                    baseEditors[3].error = "دو نقطه نباید مختصات افقی یکسان داشته باشند"
                    return@setOnClickListener
                }
                if (v[6] < 0.0 || v[7] < 0.0 || v[6] + v[7] <= 0.0) {
                    baseEditors[6].error = "عرض‌ها باید مثبت یا صفر باشند و مجموعشان بیشتر از صفر باشد"
                    return@setOnClickListener
                }

                // صفحه دوم: شیب عرضی چپ و راست و جهت هرکدام
                val slopeLayout = makePageLayout()
                val slopeEditors = listOf(
                    "درصد شیب عرضی سمت چپ (%)",
                    "درصد شیب عرضی سمت راست (%)"
                ).map { label ->
                    addCaption(slopeLayout, label)
                    makeNumberField(label).also {
                        slopeLayout.addView(it, LinearLayout.LayoutParams(-1, dp(46)))
                    }
                }
                fun directionPicker(label: String): Spinner {
                    addCaption(slopeLayout, label)
                    return Spinner(this).also { spinner ->
                        val adapter = ArrayAdapter(
                            this,
                            android.R.layout.simple_spinner_item,
                            listOf("نزولی از محور به بیرون", "صعودی از محور به بیرون")
                        )
                        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
                        spinner.adapter = adapter
                        slopeLayout.addView(spinner, LinearLayout.LayoutParams(-1, dp(48)))
                    }
                }
                val leftDirection = directionPicker("جهت شیب عرضی سمت چپ")
                val rightDirection = directionPicker("جهت شیب عرضی سمت راست")
                val slopeScroll = ScrollView(this).apply {
                    isFillViewport = false
                    addView(slopeLayout)
                }

                val pageTwo = android.app.AlertDialog.Builder(this)
                    .setTitle("تعریف شیب عرضی | صفحه ۲ از ۲")
                    .setMessage("درصد شیب و جهت صعودی یا نزولی هر طرف را جداگانه مشخص کن.")
                    .setView(slopeScroll)
                    .setNegativeButton("بازگشت", null)
                    .setPositiveButton("تأیید و ذخیره سطح", null)
                    .create()

                pageTwo.setOnShowListener {
                    pageTwo.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                        pageTwo.dismiss()
                    }
                    pageTwo.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        val slopes = slopeEditors.map {
                            it.text.toString().trim().replace(',', '.').toDoubleOrNull()
                        }
                        val badSlope = slopes.indexOfFirst { it == null || !it.isFinite() }
                        if (badSlope >= 0) {
                            slopeEditors[badSlope].error = "عدد معتبر وارد کن"
                            return@setOnClickListener
                        }
                        val leftPercent = slopes[0]!!
                        val rightPercent = slopes[1]!!
                        if (leftPercent < 0.0 || rightPercent < 0.0) {
                            val badEditor = if (leftPercent < 0.0) slopeEditors[0] else slopeEditors[1]
                            badEditor.error = "درصد شیب را مثبت وارد کن و جهت را از فهرست انتخاب کن"
                            return@setOnClickListener
                        }
                        val leftSign = if (leftDirection.selectedItemPosition == 1) 1.0 else -1.0
                        val rightSign = if (rightDirection.selectedItemPosition == 1) 1.0 else -1.0

                        designSurface = DesignSurface(
                            Vertex(v[0], v[1], v[2]),
                            Vertex(v[3], v[4], v[5]),
                            v[6], v[7],
                            leftPercent * leftSign,
                            rightPercent * rightSign
                        )
                        surfaceControlActive = false
                        persistDrawings()
                        plot.setData(points, lines, activeLine, designSurface, dxfTextLabels, dxfCurves)
                        plot.resetView()
                        pageTwo.dismiss()
                        pageOne.dismiss()
                        val leftText = if (leftSign > 0) "صعودی" else "نزولی"
                        val rightText = if (rightSign > 0) "صعودی" else "نزولی"
                        status.text = "سطح ذخیره شد | طول محور: ${formatMeters(length)} متر | چپ: ${formatMeters(leftPercent)}% $leftText | راست: ${formatMeters(rightPercent)}% $rightText"
                    }
                }
                pageTwo.show()
            }
        }
        pageOne.show()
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
        val axisZ = a.h + stationRatio * (b.h - a.h)
        val crossSlope = when {
            leftOffset > 0.005 -> surface.leftCrossSlope
            leftOffset < -0.005 -> surface.rightCrossSlope
            else -> 0.0
        }
        val designZ = axisZ + abs(leftOffset) * crossSlope / 100.0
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
        return "برداشت نقطه ${point.id}\nموقعیت طولی از ابتدای محور: ${formatMeters(station)} متر\nفاصله عمود از محور: ${formatMeters(abs(leftOffset))} متر به سمت $side\nتراز محور: ${formatMeters(axisZ)} متر\nشیب عرضی طراحی: ${formatMeters(abs(crossSlope))}% ${if (crossSlope >= 0.0) "صعودی" else "نزولی"}\nتراز طراحی در محل نقطه: ${formatMeters(designZ)} متر\nتراز برداشت: ${formatMeters(point.elev())} متر\nاختلاف اصلاح: ${formatMeters(abs(correctionCm))} سانتی‌متر\n$correctionText$boundaryWarning"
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

    // Large DXF files are parsed away from the UI thread so opening them does not freeze
    // touch handling, zooming, or the Android window.
    private fun importDxf(uri: Uri) {
        status.text = "در حال خواندن و پردازش DXF؛ لطفاً صبر کن..."
        thread(name = "DXF-import") {
            try {
                importDxfBlocking(uri)
            } catch (e: OutOfMemoryError) {
                runOnUiThread { status.text = "حافظه برای این فایل DXF کافی نیست. فایل را به چند بخش یا چند نقشه کوچک‌تر تقسیم کن." }
            } catch (e: Exception) {
                runOnUiThread { status.text = "خطا در ورود DXF: ${e.message ?: "ساختار فایل قابل‌خواندن نیست."}" }
            }
        }
    }

    private fun importDxfBlocking(uri: Uri) {
        // Read only the DXF sections that can produce geometry. The previous
        // implementation retained every code/value pair and then copied the
        // ENTITIES/BLOCKS sections again, multiplying memory use on large files.
        // ENTITIES are spooled to disk instead of being retained as millions of
        // Kotlin Pair/String objects. This keeps peak parser memory bounded for
        // large drawings. BLOCKS remain indexed for INSERT resolution.
        val sections = mutableMapOf<String, MutableList<Pair<Int, String>>>()
        val entitySpool = java.io.File.createTempFile("surveyingpro-dxf-", ".entities", cacheDir)
        var hasEntityData = false
        try {
            val input = contentResolver.openInputStream(uri)
                ?: throw Exception("فایل DXF خوانده نشد.")
            input.use { raw ->
                val buffered = java.io.BufferedInputStream(raw)
                val sample = ByteArray(64 * 1024)
                buffered.mark(sample.size + 1)
                val sampleSize = buffered.read(sample)
                buffered.reset()
                if (sampleSize < 10) throw Exception("فایل DXF خالی یا ناقص است.")
                val signature = String(sample, 0, minOf(sampleSize, 6), Charsets.US_ASCII)
                if (signature.startsWith("AC10")) {
                    throw Exception("این فایل DWG باینری است، نه DXF متنی. ابتدا آن را به DXF متنی تبدیل کن.")
                }
                val sampleText = String(sample, 0, sampleSize, Charsets.UTF_8)
                val charset = if (sampleText.count { it == '\uFFFD' } > 3)
                    java.nio.charset.Charset.forName("windows-1256") else Charsets.UTF_8
                val reader = buffered.reader(charset).buffered()
                fun nextPair(): Pair<Int, String>? {
                    val codeLine = reader.readLine() ?: return null
                    val valueLine = reader.readLine() ?: return null
                    val code = codeLine.trim().removePrefix("\uFEFF").trim().toIntOrNull() ?: return null
                    return code to valueLine.trim()
                }
                java.io.BufferedWriter(java.io.OutputStreamWriter(entitySpool.outputStream(), Charsets.UTF_8), 64 * 1024).use { spool ->
                    var currentSection = ""
                    while (true) {
                        val pair = nextPair() ?: break
                        if (pair.first == 0 && pair.second.equals("SECTION", true)) {
                            val sectionHeader = nextPair()
                            currentSection = if (sectionHeader?.first == 2) sectionHeader.second.uppercase(Locale.US) else ""
                            continue
                        }
                        if (pair.first == 0 && pair.second.equals("ENDSEC", true)) {
                            currentSection = ""
                            continue
                        }
                        when (currentSection) {
                            "BLOCKS" -> sections.getOrPut("BLOCKS") { mutableListOf() }.add(pair)
                            "ENTITIES" -> {
                                spool.write(pair.first.toString())
                                spool.newLine()
                                spool.write(pair.second)
                                spool.newLine()
                                hasEntityData = true
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            entitySpool.delete()
            throw e
        }
        if (!hasEntityData && sections["BLOCKS"].isNullOrEmpty()) {
            entitySpool.delete()
            throw Exception("در فایل DXF بخش هندسی ENTITIES پیدا نشد؛ فرمت فایل را بررسی کن.")
        }
        var i = 0
        data class DxfEntity(val type: String, val data: List<Pair<Int, String>>, val children: List<DxfEntity> = emptyList())
        data class Affine(val a: Double = 1.0, val b: Double = 0.0, val c: Double = 0.0, val d: Double = 1.0, val tx: Double = 0.0, val ty: Double = 0.0) {
            fun apply(e: Double, n: Double): Pair<Double, Double> = Pair(a*e + c*n + tx, b*e + d*n + ty)
            fun then(child: Affine): Affine = Affine(
                a*child.a + c*child.b, b*child.a + d*child.b,
                a*child.c + c*child.d, b*child.c + d*child.d,
                a*child.tx + c*child.ty + tx, b*child.tx + d*child.ty + ty
            )
        }
        fun parseEntities(data: List<Pair<Int, String>>): List<DxfEntity> {
            val result = mutableListOf<DxfEntity>()
            var at = 0
            while (at < data.size) {
                if (data[at].first != 0) { at++; continue }
                val type = data[at].second.uppercase(Locale.US); at++
                val body = mutableListOf<Pair<Int, String>>()
                while (at < data.size && data[at].first != 0) body.add(data[at++])
                val children = mutableListOf<DxfEntity>()
                if (type == "POLYLINE") {
                    while (at < data.size && data[at].first == 0 && data[at].second.equals("VERTEX", true)) {
                        at++
                        val vd = mutableListOf<Pair<Int, String>>()
                        while (at < data.size && data[at].first != 0) vd.add(data[at++])
                        children.add(DxfEntity("VERTEX", vd))
                    }
                    if (at < data.size && data[at].first == 0 && data[at].second.equals("SEQEND", true)) {
                        at++; while (at < data.size && data[at].first != 0) at++
                    }
                }
                result.add(DxfEntity(type, body, children))
            }
            return result
        }
        data class DxfBlock(val entities: List<DxfEntity>, val baseX: Double, val baseY: Double)
        val blocks = mutableMapOf<String, DxfBlock>()
        val blockData = sections["BLOCKS"] ?: emptyList()
        var bi = 0
        while (bi < blockData.size) {
            if (blockData[bi].first == 0 && blockData[bi].second.equals("BLOCK", true)) {
                bi++
                val header = mutableListOf<Pair<Int, String>>()
                while (bi < blockData.size && blockData[bi].first != 0) header.add(blockData[bi++])
                val name = header.firstOrNull { it.first == 2 }?.second ?: header.firstOrNull { it.first == 3 }?.second
                val contents = mutableListOf<Pair<Int, String>>()
                while (bi < blockData.size && !(blockData[bi].first == 0 && blockData[bi].second.equals("ENDBLK", true))) contents.add(blockData[bi++])
                if (bi < blockData.size) { bi++; while (bi < blockData.size && blockData[bi].first != 0) bi++ }
                if (!name.isNullOrBlank()) {
                    val baseX = header.firstOrNull { it.first == 10 }?.second?.toDoubleOrNull() ?: 0.0
                    val baseY = header.firstOrNull { it.first == 20 }?.second?.toDoubleOrNull() ?: 0.0
                    blocks[name.uppercase(Locale.US)] = DxfBlock(parseEntities(contents), baseX, baseY)
                }
            } else bi++
        }
        val importedPoints = mutableListOf<SurveyPoint>()
        val importedLines = mutableListOf<MutableList<Vertex>>()
        val importedTextLabels = mutableListOf<DxfTextLabel>()
        val importedCurves = mutableListOf<DxfCurveEntity>()
        var pointNumber = 1
        var expandedCount = 0
        fun emit(entity: DxfEntity, transform: Affine, depth: Int) {
            if (depth > 12 || expandedCount >= 250000) return
            expandedCount++
            fun value(code: Int): Double? = entity.data.firstOrNull { it.first == code }?.second?.toDoubleOrNull()
            fun all(code: Int): List<Double> = entity.data.filter { it.first == code }.mapNotNull { it.second.toDoubleOrNull() }
            fun entityColor(): Int {
                val rgb = entity.data.firstOrNull { it.first == 420 }?.second?.toLongOrNull()
                if (rgb != null) return Color.rgb(((rgb shr 16) and 255).toInt(), ((rgb shr 8) and 255).toInt(), (rgb and 255).toInt())
                return when (entity.data.firstOrNull { it.first == 62 }?.second?.toIntOrNull() ?: 5) {
                    1 -> Color.RED; 2 -> Color.YELLOW; 3 -> Color.GREEN; 4 -> Color.CYAN
                    5 -> Color.rgb(52,164,255); 6 -> Color.MAGENTA; 7 -> Color.WHITE
                    8 -> Color.GRAY; 9 -> Color.LTGRAY
                    else -> Color.rgb(110,160,205)
                }
            }
            fun vertex(x: Double, y: Double, z: Double = 0.0): Vertex {
                // Preserve DXF model-space X/Y exactly for top-level entities.
                // Only entities expanded from INSERT/DIMENSION blocks receive
                // the standard block placement transform; never normalize,
                // recenter, scale, round, or swap the source XY coordinates.
                if (depth == 0) return Vertex(x, y, 0.0, entityColor())
                val q = transform.apply(x, y)
                return Vertex(q.first, q.second, 0.0, entityColor())
            }
            when (entity.type) {
                // Diagnostic DXF mode: skip POINT entities entirely.
                // This prevents DXF point objects from entering the survey point store.
                "POINT" -> { /* intentionally ignored for crash isolation */ }
                "LINE" -> {
                    val x1=value(10); val y1=value(20); val x2=value(11); val y2=value(21)
                    if (x1!=null && y1!=null && x2!=null && y2!=null)
                        importedLines.add(mutableListOf(vertex(x1,y1,value(30) ?: 0.0),vertex(x2,y2,value(31) ?: 0.0)))
                }
                "LWPOLYLINE", "POLYLINE" -> {
                    // Preserve bulge values (DXF group 42) so curved polyline
                    // segments are tessellated as arcs instead of straight chords.
                    val rawVertices: List<Triple<Double, Double, Double>> =
                        if (entity.type == "LWPOLYLINE") {
                            // LWPOLYLINE group 42 (bulge) is optional per vertex.
                            // Read it in sequence with its owning 10/20 vertex;
                            // collecting all 42 values separately shifts bulges
                            // onto the wrong vertices and creates false arcs/lines.
                            val raw = mutableListOf<Triple<Double, Double, Double>>()
                            var currentX: Double? = null
                            var currentY: Double? = null
                            var currentBulge = 0.0
                            fun flushVertex() {
                                val x = currentX
                                val y = currentY
                                if (x != null && y != null) raw.add(Triple(x, y, currentBulge))
                            }
                            entity.data.forEach { (code, rawValue) ->
                                when (code) {
                                    10 -> {
                                        flushVertex()
                                        currentX = rawValue.toDoubleOrNull()
                                        currentY = null
                                        currentBulge = 0.0
                                    }
                                    20 -> if (currentX != null && currentY == null) {
                                        currentY = rawValue.toDoubleOrNull()
                                    }
                                    42 -> if (currentX != null) {
                                        currentBulge = rawValue.toDoubleOrNull() ?: 0.0
                                    }
                                }
                            }
                            flushVertex()
                            raw
                        } else {
                            entity.children.filter { it.type == "VERTEX" }.mapNotNull { child ->
                                val x = child.data.firstOrNull { it.first == 10 }?.second?.toDoubleOrNull()
                                val y = child.data.firstOrNull { it.first == 20 }?.second?.toDoubleOrNull()
                                val bulge = child.data.firstOrNull { it.first == 42 }?.second?.toDoubleOrNull() ?: 0.0
                                if (x != null && y != null) Triple(x, y, bulge) else null
                            }
                        }
                    if (rawVertices.size >= 2) {
                        val closed = ((entity.data.firstOrNull { it.first == 70 }?.second?.toIntOrNull() ?: 0) and 1) != 0
                        val z = if (entity.type == "LWPOLYLINE") value(38) ?: 0.0 else value(30) ?: 0.0
                        val line = mutableListOf<Vertex>()
                        val segmentCount = if (closed) rawVertices.size else rawVertices.size - 1
                        for (segment in 0 until segmentCount) {
                            val a = rawVertices[segment]
                            val b = rawVertices[(segment + 1) % rawVertices.size]
                            line.add(vertex(a.first, a.second, z))
                            val bulge = a.third
                            val dx = b.first - a.first
                            val dy = b.second - a.second
                            val chord = hypot(dx, dy)
                            if (abs(bulge) > 1e-8 && chord > 1e-9) {
                                val sweep = 4.0 * atan(bulge)
                                val centerOffset = chord * (1.0 - bulge * bulge) / (4.0 * bulge)
                                val centerX = (a.first + b.first) / 2.0 - (dy / chord) * centerOffset
                                val centerY = (a.second + b.second) / 2.0 + (dx / chord) * centerOffset
                                val radius = hypot(a.first - centerX, a.second - centerY)
                                val startAngle = atan2(a.second - centerY, a.first - centerX)
                                val steps = ceil(abs(sweep) / (Math.PI / 36.0)).toInt().coerceIn(2, 180)
                                for (step in 1 until steps) {
                                    val angle = startAngle + sweep * step / steps
                                    line.add(vertex(centerX + radius * cos(angle), centerY + radius * sin(angle), z))
                                }
                            }
                        }
                        if (!closed) {
                            val last = rawVertices.last()
                            line.add(vertex(last.first, last.second, z))
                        } else if (line.isNotEmpty()) {
                            line.add(line.first())
                        }
                        if (line.size >= 2) importedLines.add(line)
                    }
                }
                "CIRCLE", "ARC" -> {
                    val x=value(10); val y=value(20); val radius=value(40)
                    if (x!=null && y!=null && radius!=null && radius>0) {
                        val startAngle=if(entity.type=="ARC") Math.toRadians(value(50) ?: 0.0) else 0.0
                        var endAngle=if(entity.type=="ARC") Math.toRadians(value(51) ?: 360.0) else 2.0*Math.PI
                        while(endAngle<=startAngle) endAngle+=2.0*Math.PI
                        val center=transform.apply(x,y)
                        val ux=transform.apply(x+radius,y)
                        val uy=transform.apply(x,y+radius)
                        importedCurves.add(DxfCurveEntity(center.first,center.second,
                            ux.first-center.first,ux.second-center.second,
                            uy.first-center.first,uy.second-center.second,
                            startAngle,endAngle,entityColor(),entity.type=="CIRCLE"))
                    }
                }
                "ELLIPSE" -> {
                    val cx=value(10); val cy=value(20); val mx=value(11); val my=value(21)
                    val ratio=(value(40) ?: 1.0).coerceIn(0.0001,1.0)
                    if(cx!=null && cy!=null && mx!=null && my!=null) {
                        val start=value(41) ?: 0.0; var end=value(42) ?: (2.0*Math.PI)
                        while(end<=start) end+=2.0*Math.PI
                        val center=transform.apply(cx,cy)
                        val u=transform.apply(cx+mx,cy+my)
                        val v=transform.apply(cx-my*ratio,cy+mx*ratio)
                        importedCurves.add(DxfCurveEntity(center.first,center.second,
                            u.first-center.first,u.second-center.second,
                            v.first-center.first,v.second-center.second,
                            start,end,entityColor(),abs((end-start)-2.0*Math.PI)<1e-6))
                    }
                }
                "SPLINE" -> {
                    // Evaluate the DXF NURBS definition from its actual degree,
                    // knot vector and optional weights. Treating control points
                    // as Catmull-Rom interpolation points draws geometry that
                    // is not present in the source drawing.
                    val xs = all(10)
                    val ys = all(20)
                    val control = xs.zip(ys)
                    val degree = (value(71)?.toInt() ?: 3).coerceIn(1, 8)
                    val knots = all(40)
                    val weights = all(41)
                    val last = control.lastIndex
                    if (last >= degree && knots.size == control.size + degree + 1 &&
                        knots.all { it.isFinite() } && knots.zipWithNext().all { it.first <= it.second }) {
                        fun evaluateSpline(u: Double): Pair<Double, Double> {
                            var span = when {
                                u >= knots[last + 1] -> last
                                u <= knots[degree] -> degree
                                else -> {
                                    var low = degree
                                    var high = last + 1
                                    var mid = (low + high) / 2
                                    while (u < knots[mid] || u >= knots[mid + 1]) {
                                        if (u < knots[mid]) high = mid else low = mid
                                        mid = (low + high) / 2
                                    }
                                    mid
                                }
                            }
                            val d = Array(degree + 1) { j ->
                                val index = span - degree + j
                                val w = weights.getOrElse(index) { 1.0 }
                                doubleArrayOf(control[index].first * w, control[index].second * w, w)
                            }
                            for (r in 1..degree) {
                                for (j in degree downTo r) {
                                    val index = span - degree + j
                                    val denominator = knots[index + degree - r + 1] - knots[index]
                                    val alpha = if (abs(denominator) > 1e-12)
                                        ((u - knots[index]) / denominator).coerceIn(0.0, 1.0) else 0.0
                                    for (axis in 0..2)
                                        d[j][axis] = (1.0 - alpha) * d[j - 1][axis] + alpha * d[j][axis]
                                }
                            }
                            val w = d[degree][2]
                            return if (abs(w) > 1e-12)
                                (d[degree][0] / w) to (d[degree][1] / w)
                            else control[span]
                        }
                        val splineLine = mutableListOf<Vertex>()
                        for (span in degree..last) {
                            val start = knots[span]
                            val end = knots[span + 1]
                            if (end <= start) continue
                            if (splineLine.isEmpty()) {
                                val first = evaluateSpline(start)
                                splineLine.add(vertex(first.first, first.second, value(30) ?: 0.0))
                            }
                            // Eight samples per non-zero knot span; retain every
                            // span boundary so the original spline remains connected.
                            for (step in 1..8) {
                                val u = start + (end - start) * step / 8.0
                                val point = evaluateSpline(u)
                                splineLine.add(vertex(point.first, point.second, value(30) ?: 0.0))
                            }
                        }
                        if (splineLine.size >= 2) importedLines.add(splineLine)
                    }
                }
                // Keep CAD annotations in their own collection. They must never be
                // converted into survey points: doing so pollutes point counts, snapping,
                // GSI exports and survey calculations. This also restores the text carried
                // by anonymous DIMENSION blocks.
                "TEXT", "MTEXT", "ATTRIB" -> {
                    val x = value(10)
                    val y = value(20)
                    if (x != null && y != null) {
                        val rawText = if (entity.type == "MTEXT") {
                            entity.data.filter { it.first == 3 || it.first == 1 }
                                .joinToString("") { it.second }
                        } else {
                            entity.data.firstOrNull { it.first == 1 }?.second.orEmpty()
                        }
                        if (rawText.isNotBlank()) {
                            val clean = rawText
                                .replace("\\P", "\n")
                                .replace("{", "")
                                .replace("}", "")
                            val anchor = vertex(x, y, value(30) ?: 0.0)
                            val blockScale = if (depth == 0) 1.0 else hypot(transform.a, transform.b)
                            val blockRotation = if (depth == 0) 0.0 else Math.toDegrees(atan2(transform.b, transform.a))
                            val height = ((value(40) ?: 2.5) * blockScale).coerceAtLeast(0.01)
                            val rotation = (value(50) ?: 0.0) + blockRotation
                            importedTextLabels.add(
                                DxfTextLabel(anchor.e, anchor.n, height, rotation, clean, entityColor())
                            )
                        }
                    }
                }
                "DIMENSION" -> {
                    // Prefer the anonymous dimension block: it contains the
                    // actual dimension line, extension lines, arrowheads and text.
                    val beforeBlockLines = importedLines.size
                    val blockName = entity.data.firstOrNull { it.first == 2 }?.second?.uppercase(Locale.US)
                    val dimensionBlock = blockName?.let { blocks[it] }
                    if (dimensionBlock != null && dimensionBlock.entities.isNotEmpty()) {
                        val defX=value(10) ?: 0.0
                        val defY=value(20) ?: 0.0
                        val dimensionTransform=Affine(tx=defX-dimensionBlock.baseX,ty=defY-dimensionBlock.baseY)
                        dimensionBlock.entities.forEach { emit(it, transform.then(dimensionTransform), depth + 1) }
                    }
                    // Fallback for DXFs whose dimension block is absent or empty.
                    if (importedLines.size == beforeBlockLines) {
                        val x1=value(13); val y1=value(23); val x2=value(14); val y2=value(24)
                        if(x1!=null && y1!=null && x2!=null && y2!=null)
                            importedLines.add(mutableListOf(vertex(x1,y1,value(30) ?: 0.0),vertex(x2,y2,value(30) ?: 0.0)))
                        val dx1=value(10); val dy1=value(20); val dx2=value(11); val dy2=value(21)
                        if(dx1!=null && dy1!=null && dx2!=null && dy2!=null)
                            importedLines.add(mutableListOf(vertex(dx1,dy1,value(30) ?: 0.0),vertex(dx2,dy2,value(30) ?: 0.0)))
                    }
                }
                "INSERT" -> {
                    val name=entity.data.firstOrNull { it.first==2 }?.second?.uppercase(Locale.US)
                    val block=name?.let { blocks[it] }
                    val x=value(10) ?: 0.0; val y=value(20) ?: 0.0
                    val sx=value(41) ?: 1.0; val sy=value(42) ?: sx
                    val angle=Math.toRadians(value(50) ?: 0.0)
                    val c=cos(angle); val sn=sin(angle)
                    if(block!=null) {
                        val cols=(value(70)?.toInt() ?: 1).coerceIn(1,100)
                        val rowsCount=(value(71)?.toInt() ?: 1).coerceIn(1,100)
                        val colSpace=value(44) ?: 0.0; val rowSpace=value(45) ?: 0.0
                        val baseOffsetX=c*sx*block.baseX-sn*sy*block.baseY
                        val baseOffsetY=sn*sx*block.baseX+c*sy*block.baseY
                        for(row in 0 until rowsCount) for(col in 0 until cols) {
                            // Array columns and rows are offset along their own
                            // rotated local axes; subtract the BLOCK base point.
                            val arrayX=c*col*colSpace*sx-sn*row*rowSpace*sy
                            val arrayY=sn*col*colSpace*sx+c*row*rowSpace*sy
                            val local=Affine(c*sx,sn*sx,-sn*sy,c*sy,
                                x+arrayX-baseOffsetX,y+arrayY-baseOffsetY)
                            val combined=transform.then(local)
                            block.entities.forEach { emit(it,combined,depth+1) }
                        }
                    }
                }
                "SOLID", "TRACE", "3DFACE" -> {
                    val verts=listOf(10 to 20,11 to 21,12 to 22,13 to 23).mapNotNull { (cx,cy) ->
                        val x=value(cx); val y=value(cy); if(x!=null&&y!=null) vertex(x,y,value(30) ?: 0.0) else null
                    }
                    if(verts.size>=2) importedLines.add((verts+if(verts.size>=3) listOf(verts.first()) else emptyList()).toMutableList())
                }
                "HATCH" -> {
                    // HATCH group 10/20 values belong to separate boundary
                    // loops. Never join all loops into one accidental zig-zag.
                    val data = entity.data
                    var hi = 0
                    while (hi < data.size) {
                        if (data[hi].first != 92) { hi++; continue }
                        val pathFlags = data[hi].second.toIntOrNull() ?: 0
                        hi++
                        while (hi < data.size && data[hi].first != 93 && data[hi].first != 92) hi++
                        if (hi >= data.size || data[hi].first != 93) continue
                        val itemCount = data[hi].second.toIntOrNull()?.coerceIn(0, 100000) ?: 0
                        hi++
                        if ((pathFlags and 2) != 0) {
                            var closed = false
                            var hasBulge = false
                            for (k in hi until minOf(data.size, hi + 4)) {
                                if (data[k].first == 73) closed = data[k].second.toIntOrNull() == 1
                                if (data[k].first == 72) hasBulge = data[k].second.toIntOrNull() == 1
                                if (data[k].first == 10) break
                            }
                            val vertices = mutableListOf<Triple<Double, Double, Double>>()
                            while (hi < data.size && vertices.size < itemCount) {
                                if (data[hi].first == 10) {
                                    val x = data[hi].second.toDoubleOrNull()
                                    var y: Double? = null
                                    var bulge = 0.0
                                    var k = hi + 1
                                    while (k < data.size && data[k].first != 10 && data[k].first != 92 && data[k].first != 93) {
                                        if (data[k].first == 20) y = data[k].second.toDoubleOrNull()
                                        if (data[k].first == 42) bulge = data[k].second.toDoubleOrNull() ?: 0.0
                                        k++
                                    }
                                    if (x != null && y != null) vertices.add(Triple(x,y,if(hasBulge) bulge else 0.0))
                                    hi = k
                                } else if (data[hi].first == 92 || data[hi].first == 93) break else hi++
                            }
                            if (vertices.size >= 2) {
                                val loop = mutableListOf<Vertex>()
                                val segmentCount = if (closed) vertices.size else vertices.size - 1
                                for (segment in 0 until segmentCount) {
                                    val a = vertices[segment]
                                    val b = vertices[(segment + 1) % vertices.size]
                                    loop.add(vertex(a.first,a.second,value(30) ?: 0.0))
                                    val dx=b.first-a.first; val dy=b.second-a.second
                                    val chord=hypot(dx,dy); val bulge=a.third
                                    if (abs(bulge)>1e-8 && chord>1e-9) {
                                        val sweep=4.0*atan(bulge)
                                        val offset=chord*(1.0-bulge*bulge)/(4.0*bulge)
                                        val cx=(a.first+b.first)/2.0-(dy/chord)*offset
                                        val cy=(a.second+b.second)/2.0+(dx/chord)*offset
                                        val radius=hypot(a.first-cx,a.second-cy)
                                        val start=atan2(a.second-cy,a.first-cx)
                                        val steps=ceil(abs(sweep)/(Math.PI/36.0)).toInt().coerceIn(2,180)
                                        for(step in 1 until steps) {
                                            val angle=start+sweep*step/steps
                                            loop.add(vertex(cx+radius*cos(angle),cy+radius*sin(angle),value(30) ?: 0.0))
                                        }
                                    }
                                }
                                if (!closed) {
                                    val last=vertices.last()
                                    loop.add(vertex(last.first,last.second,value(30) ?: 0.0))
                                } else if(loop.isNotEmpty()) loop.add(loop.first())
                                if(loop.size>=2) importedLines.add(loop)
                            }
                        } else {
                            // Edge-based loops: support straight and circular edges.
                            var edgesRead = 0
                            while (hi < data.size && edgesRead < itemCount) {
                                if (data[hi].first == 92 || data[hi].first == 93) break
                                if (data[hi].first != 72) { hi++; continue }
                                val edgeType=data[hi].second.toIntOrNull() ?: 0
                                hi++; edgesRead++
                                val edgeData=mutableListOf<Pair<Int,String>>()
                                while(hi<data.size && data[hi].first!=72 && data[hi].first!=92 && data[hi].first!=93) {
                                    edgeData.add(data[hi]); hi++
                                }
                                fun edgeValue(code:Int):Double?=edgeData.firstOrNull{it.first==code}?.second?.toDoubleOrNull()
                                if(edgeType==1) {
                                    val x1=edgeValue(10); val y1=edgeValue(20); val x2=edgeValue(11); val y2=edgeValue(21)
                                    if(x1!=null&&y1!=null&&x2!=null&&y2!=null)
                                        importedLines.add(mutableListOf(vertex(x1,y1,value(30)?:0.0),vertex(x2,y2,value(30)?:0.0)))
                                } else if(edgeType==2) {
                                    val cx=edgeValue(10); val cy=edgeValue(20); val radius=edgeValue(40)
                                    val start=edgeValue(50); val end=edgeValue(51)
                                    if(cx!=null&&cy!=null&&radius!=null&&start!=null&&end!=null) {
                                        val ccw=edgeValue(73)?.toInt()==1
                                        var sweep=if(ccw) end-start else start-end
                                        while(sweep<0) sweep+=360.0
                                        while(sweep>=360.0) sweep-=360.0
                                        if(!ccw) sweep=-sweep
                                        val steps=ceil(abs(sweep)/5.0).toInt().coerceIn(2,180)
                                        val arc=mutableListOf<Vertex>()
                                        for(step in 0..steps) {
                                            val angle=Math.toRadians(start+sweep*step/steps)
                                            arc.add(vertex(cx+radius*cos(angle),cy+radius*sin(angle),value(30)?:0.0))
                                        }
                                        if(arc.size>=2) importedLines.add(arc)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        // Parse one DXF entity at a time. A POLYLINE is kept together with
        // its VERTEX/SEQEND records; all other entities are released after emit.
        try {
            entitySpool.bufferedReader(Charsets.UTF_8).use { entityReader ->
                fun readEntityPair(): Pair<Int, String>? {
                    val codeLine = entityReader.readLine() ?: return null
                    val valueLine = entityReader.readLine() ?: return null
                    val code = codeLine.trim().toIntOrNull() ?: return null
                    return code to valueLine
                }
                var pending: Pair<Int, String>? = null
                var entityCount = 0
                while (true) {
                    val first = pending ?: readEntityPair() ?: break
                    pending = null
                    if (first.first != 0) continue
                    val type = first.second.uppercase(Locale.US)
                    val entityData = ArrayList<Pair<Int, String>>(64)
                    entityData.add(first)
                    var pair = readEntityPair()
                    if (type == "POLYLINE") {
                        while (pair != null) {
                            if (pair.first == 0 &&
                                !pair.second.equals("VERTEX", true) &&
                                !pair.second.equals("SEQEND", true)) {
                                pending = pair
                                break
                            }
                            entityData.add(pair)
                            if (pair.first == 0 && pair.second.equals("SEQEND", true)) break
                            pair = readEntityPair()
                        }
                    } else {
                        while (pair != null && pair.first != 0) {
                            entityData.add(pair)
                            pair = readEntityPair()
                        }
                        pending = pair
                    }
                    if (entityData.size > 500000) {
                        throw Exception("یک عارضه DXF بیش از حد بزرگ است؛ فایل احتمالاً خراب یا دارای HATCH غیرعادی است.")
                    }
                    parseEntities(entityData).forEach { emit(it, Affine(), 0) }
                    entityCount++
                    if (entityCount % 10000 == 0) {
                        // Yield periodically so cancellation/GC can run during very large imports.
                        Thread.yield()
                    }
                    if (expandedCount >= 250000) break
                }
            }
        } finally {
            entitySpool.delete()
        }
        if (importedPoints.isEmpty() && importedLines.isEmpty()) {
            throw Exception("در بخش ENTITIES هیچ عارضه قابل‌نمایشی پیدا نشد. فایل باینری یا عوارض خاص پشتیبانی‌نشده ممکن است نیاز به تبدیل به DXF ASCII داشته باشد.")
        }
        // Publish in small UI-thread batches so a huge addAll does not block Android's main thread.
        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        val batchSize = 400
        val batchCount = maxOf(
            (importedPoints.size + batchSize - 1) / batchSize,
            (importedLines.size + 99) / 100,
            (importedTextLabels.size + batchSize - 1) / batchSize,
            (importedCurves.size + batchSize - 1) / batchSize
        )
        for (batch in 0 until batchCount) {
            val from = batch * batchSize
            val pointTo = minOf(from + batchSize, importedPoints.size)
            val lineFrom = batch * 100
            val lineTo = minOf(lineFrom + 100, importedLines.size)
            val textTo = minOf(from + batchSize, importedTextLabels.size)
            val curveTo = minOf(from + batchSize, importedCurves.size)
            val latch = java.util.concurrent.CountDownLatch(1)
            mainHandler.post {
                try {
                    if (from < pointTo) points.addAll(importedPoints.subList(from, pointTo))
                    if (lineFrom < lineTo) lines.addAll(importedLines.subList(lineFrom, lineTo))
                    if (from < textTo) dxfTextLabels.addAll(importedTextLabels.subList(from, textTo))
                    if (from < curveTo) dxfCurves.addAll(importedCurves.subList(from, curveTo))
                    status.text = "در حال آماده‌سازی نقشه: ${batch + 1}/${batchCount}"
                } finally {
                    latch.countDown()
                }
            }
            latch.await()
        }
        val finished = java.util.concurrent.CountDownLatch(1)
        mainHandler.post {
            try {
                refresh(false)
                persistDrawingsAsync()
                plot.fitToImportedData(importedPoints, importedLines, importedCurves)
                status.text = "DXF وارد شد | POINT واقعی: ${importedPoints.size} | LINE/POLYLINE: ${importedLines.size} | متن: ${importedTextLabels.size} | قوس/دایره/بیضی: ${importedCurves.size}"
            } finally {
                finished.countDown()
            }
        }
        finished.await()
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
        mapContainer.post { web.evaluateJavascript("map.invalidateSize();", null) }
        startGpsUpdates()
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

    // پشتیبانی از Leica GSI و فایل جدولی ID, X, Y, Z, Description
    // شناسه واقعی حفظ می‌شود؛ مختصات GSI طبق مقیاس نمونه به متر تبدیل و رکورد خام نگهداری می‌شود.
    private fun importGsi(uri: Uri) {
        val source = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            ?: throw Exception("فایل خوانده نشد.")
        // AA.gsi: یک رکورد نقطه از Word 11 شروع می‌شود و Wordهای 21/22/31/81/82/83
        // ممکن است در خط‌های جداگانه باشند. هرگز هر خط را جداگانه به‌عنوان نقطه تفسیر نکن.
        val normalized = source.replace("\r\n", "\n").replace('\r', '\n')
        val records = mutableListOf<String>()
        val current = StringBuilder()
        for (line in normalized.lineSequence()) {
            val part = line.trim().trim { it == '\uFEFF' || it == '\u0000' || it == '\uFFFD' }
            if (part.isBlank()) continue
            if (part.contains("*11") && current.isNotEmpty()) {
                records.add(current.toString())
                current.setLength(0)
            }
            if (current.isNotEmpty()) current.append(' ')
            current.append(part)
        }
        if (current.isNotEmpty()) records.add(current.toString())

        val imported = mutableListOf<SurveyPoint>()
        for (record in records) {
            parseSurveyPoint(record)?.let { imported.add(it) }
        }
        if (imported.isEmpty()) {
            status.text = "در فایل AA هیچ رکورد کامل دارای شناسه Word 11 و مختصات 81/82/83 پیدا نشد."
            return
        }
        points.addAll(imported)
        persistPoints()
        surfaceControlActive = false
        refresh()
        plot.resetView()
        status.text = "${imported.size} نقطه از AA.gsi ثبت شد | مجموع نقاط: ${points.size}"
    }
    private fun newDrawing() {
        saveActiveDrawing()
        val nextNumber = (drawings.size + 1).coerceAtLeast(1)
        val doc = DrawingDocument(
            id = java.util.UUID.randomUUID().toString(),
            name = "نقشه $nextNumber"
        )
        drawings.add(doc)
        activateDrawing(doc.id)
        status.text = "نقشه جدید ساخته شد؛ نقشه‌های قبلی محفوظ هستند."
    }

    private fun showDrawingManager() {
        saveActiveDrawing()
        if (drawings.isEmpty()) {
            val first = DrawingDocument(java.util.UUID.randomUUID().toString(), "نقشه 1")
            drawings.add(first)
            activeDrawingId = first.id
        }
        val labels = drawings.map { doc ->
            val activeMark = if (doc.id == activeDrawingId) "  ✓ فعال" else ""
            "${doc.name}$activeMark   |   نقاط: ${doc.points.size}   خطوط: ${doc.lines.size}"
        }.toTypedArray()
        android.app.AlertDialog.Builder(this)
            .setTitle("مدیریت نقشه‌ها")
            .setItems(labels) { _, which ->
                val selected = drawings.getOrNull(which) ?: return@setItems
                activateDrawing(selected.id)
            }
            .setPositiveButton("نقشه جدید") { _, _ -> newDrawing() }
            .setNeutralButton("تغییر نام") { _, _ -> renameActiveDrawing() }
            .setNegativeButton("بستن", null)
            .show()
    }

    private fun renameActiveDrawing() {
        val doc = drawings.firstOrNull { it.id == activeDrawingId } ?: return
        val editor = EditText(this).apply {
            setSingleLine(true)
            setText(doc.name)
            setSelection(text.length)
            hint = "نام نقشه"
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("تغییر نام نقشه فعال")
            .setView(editor)
            .setNegativeButton("انصراف", null)
            .setPositiveButton("ذخیره") { _, _ ->
                val name = editor.text.toString().trim()
                if (name.isNotBlank()) {
                    doc.name = name
                    persistDrawings()
                    status.text = "نام نقشه به «$name» تغییر کرد."
                }
            }
            .show()
    }

    private fun activateDrawing(id: String) {
        saveActiveDrawing()
        val doc = drawings.firstOrNull { it.id == id } ?: return
        loadingDrawing = true
        activeDrawingId = doc.id
        points.clear(); points.addAll(doc.points)
        lines.clear(); doc.lines.forEach { lines.add(it.toMutableList()) }
        dxfTextLabels.clear(); dxfTextLabels.addAll(doc.textLabels)
        dxfCurves.clear(); dxfCurves.addAll(doc.curves)
        activeLine = doc.activeLine.toMutableList()
        designSurface = doc.surface
        alignmentGroupIndices.clear()
        alignmentGroupLineIndices.clear()
        alignmentGroupIncludesActiveLine = false
        alignPicked.clear()
        // Clipboard is app-wide: keep it when switching drawing documents.
        buffer.clear()
        pendingGsiRecord.clear()
        surfaceControlActive = false
        plot.clearPastePreview()
        plot.alignRubberAnchor = null
        plot.alignInstruction = ""
        plot.mode = PlotView.Mode.POINTS
        autoLineEnabled = false
        drawMode = DrawMode.POINTS
        loadingDrawing = false
        persistDrawings()
        persistPoints()
        refresh()
        plot.resetView()
        status.text = "نقشه «${doc.name}» فعال شد | نقاط: ${points.size} | خطوط: ${lines.size}"
    }

    private fun saveActiveDrawing() {
        if (loadingDrawing || activeDrawingId.isBlank()) return
        val doc = drawings.firstOrNull { it.id == activeDrawingId } ?: return
        doc.points.clear(); doc.points.addAll(points)
        doc.lines.clear(); lines.forEach { doc.lines.add(it.toMutableList()) }
        doc.activeLine.clear(); doc.activeLine.addAll(activeLine)
        doc.surface = designSurface
        doc.textLabels.clear(); doc.textLabels.addAll(dxfTextLabels)
        doc.curves.clear(); doc.curves.addAll(dxfCurves)
        persistDrawings()
    }

    private fun persistDrawings() {
        if (loadingDrawing) return
        if (activeDrawingId.isNotBlank()) {
            val doc = drawings.firstOrNull { it.id == activeDrawingId }
            if (doc != null) {
                doc.points.clear(); doc.points.addAll(points)
                doc.lines.clear(); lines.forEach { doc.lines.add(it.toMutableList()) }
                doc.activeLine.clear(); doc.activeLine.addAll(activeLine)
                doc.surface = designSurface
                doc.textLabels.clear(); doc.textLabels.addAll(dxfTextLabels)
                doc.curves.clear(); doc.curves.addAll(dxfCurves)
            }
        }
        val array = JSONArray()
        drawings.forEach { doc ->
            val obj = JSONObject()
            obj.put("id", doc.id); obj.put("name", doc.name)
            val pa = JSONArray()
            doc.points.forEach { p -> pa.put(JSONObject().apply {
                put("id", p.id); put("e", p.e); put("n", p.n); put("h", p.h)
                put("raw", p.raw); put("description", p.description); put("color", p.color)
            }) }
            obj.put("points", pa)
            fun vertexJson(v: Vertex) = JSONObject().apply { put("e",v.e); put("n",v.n); put("h",v.h); put("color",v.color) }
            val la = JSONArray()
            doc.lines.forEach { line -> val arr=JSONArray(); line.forEach { arr.put(vertexJson(it)) }; la.put(arr) }
            obj.put("lines", la)
            val aa = JSONArray(); doc.activeLine.forEach { aa.put(vertexJson(it)) }; obj.put("activeLine", aa)
            val ta = JSONArray()
            doc.textLabels.forEach { t -> ta.put(JSONObject().apply {
                put("e",t.e); put("n",t.n); put("height",t.height); put("rotation",t.rotation)
                put("text",t.text); put("color",t.color)
            }) }
            obj.put("textLabels", ta)
            val ca = JSONArray()
            doc.curves.forEach { c -> ca.put(JSONObject().apply {
                put("ce",c.centerE); put("cn",c.centerN); put("uxe",c.axisUE); put("uxn",c.axisUN)
                put("vxe",c.axisVE); put("vxn",c.axisVN); put("start",c.startAngle); put("end",c.endAngle)
                put("color",c.color); put("closed",c.closed)
            }) }
            obj.put("curves", ca)
            val ds = doc.surface
            if (ds != null) obj.put("surface", JSONObject().apply {
                put("start",vertexJson(ds.start)); put("end",vertexJson(ds.end))
                put("leftWidth",ds.leftWidth); put("rightWidth",ds.rightWidth)
                put("leftCrossSlope",ds.leftCrossSlope); put("rightCrossSlope",ds.rightCrossSlope)
            })
            array.put(obj)
        }
        getSharedPreferences("surveying_drawings", MODE_PRIVATE).edit()
            .putString("documents", array.toString())
            .putString("active_id", activeDrawingId)
            .apply()
    }

    // Serialize large imported drawings away from the UI thread.
    // The active document is synchronized and snapshotted before the worker starts.
    private fun persistDrawingsAsync() {
        if (loadingDrawing) return
        val active = drawings.firstOrNull { it.id == activeDrawingId }
        if (active != null) {
            active.points.clear(); active.points.addAll(points)
            active.lines.clear(); lines.forEach { active.lines.add(it.toMutableList()) }
            active.activeLine.clear(); active.activeLine.addAll(activeLine)
            active.surface = designSurface
            active.textLabels.clear(); active.textLabels.addAll(dxfTextLabels)
            active.curves.clear(); active.curves.addAll(dxfCurves)
        }
        val snapshot = drawings.map { doc ->
            doc.copy(
                points = doc.points.toMutableList(),
                lines = doc.lines.map { it.toMutableList() }.toMutableList(),
                activeLine = doc.activeLine.toMutableList(),
                textLabels = doc.textLabels.toMutableList(),
                curves = doc.curves.toMutableList()
            )
        }
        val activeId = activeDrawingId
        thread(name = "DXF-save") {
            try {
                val array = JSONArray()
                snapshot.forEach { doc ->
                    val obj = JSONObject()
                    obj.put("id", doc.id); obj.put("name", doc.name)
                    val pa = JSONArray()
                    doc.points.forEach { p -> pa.put(JSONObject().apply {
                        put("id", p.id); put("e", p.e); put("n", p.n); put("h", p.h)
                        put("raw", p.raw); put("description", p.description); put("color", p.color)
                    }) }
                    obj.put("points", pa)
                    fun vertexJson(v: Vertex) = JSONObject().apply {
                        put("e",v.e); put("n",v.n); put("h",v.h); put("color",v.color)
                    }
                    val la = JSONArray()
                    doc.lines.forEach { line ->
                        val arr = JSONArray()
                        line.forEach { arr.put(vertexJson(it)) }
                        la.put(arr)
                    }
                    obj.put("lines", la)
                    val aa = JSONArray()
                    doc.activeLine.forEach { aa.put(vertexJson(it)) }
                    obj.put("activeLine", aa)
                    val ta = JSONArray()
                    doc.textLabels.forEach { t -> ta.put(JSONObject().apply {
                        put("e",t.e); put("n",t.n); put("height",t.height); put("rotation",t.rotation)
                        put("text",t.text); put("color",t.color)
                    }) }
                    obj.put("textLabels", ta)
                    val ca = JSONArray()
                    doc.curves.forEach { c -> ca.put(JSONObject().apply {
                        put("ce",c.centerE); put("cn",c.centerN); put("uxe",c.axisUE); put("uxn",c.axisUN)
                        put("vxe",c.axisVE); put("vxn",c.axisVN); put("start",c.startAngle); put("end",c.endAngle)
                        put("color",c.color); put("closed",c.closed)
                    }) }
                    obj.put("curves", ca)
                    val ds = doc.surface
                    if (ds != null) obj.put("surface", JSONObject().apply {
                        put("start",vertexJson(ds.start)); put("end",vertexJson(ds.end))
                        put("leftWidth",ds.leftWidth); put("rightWidth",ds.rightWidth)
                        put("leftCrossSlope",ds.leftCrossSlope); put("rightCrossSlope",ds.rightCrossSlope)
                    })
                    array.put(obj)
                }
                getSharedPreferences("surveying_drawings", MODE_PRIVATE).edit()
                    .putString("documents", array.toString())
                    .putString("active_id", activeId)
                    .apply()
            } catch (e: Exception) {
                runOnUiThread { status.text = "نقشه وارد شد، اما ذخیره خودکار فایل سنگین کامل نشد: ${e.message}" }
            }
        }
    }

    // Restoring a large CAD document must never run on the UI thread.
    // This also prevents a previously imported heavy drawing from making the
    // app appear permanently white after the user force-closes and reopens it.
    private fun restoreDrawingsAsync() {
        status.text = "در حال بازیابی نقشه‌ها؛ لطفاً صبر کن..."
        plot.isEnabled = false
        thread(name = "DXF-restore") {
            try {
                restoreDrawingsBlocking()
                runOnUiThread {
                    restoreAlignmentGroup()
                    refresh(false)
                    plot.isEnabled = true
                    status.text = "نقشه‌ها بازیابی شدند."
                }
            } catch (e: OutOfMemoryError) {
                points.clear()
                lines.clear()
                dxfTextLabels.clear()
                dxfCurves.clear()
                activeLine.clear()
                drawings.clear()
                runOnUiThread {
                    refresh(false)
                    plot.isEnabled = true
                    status.text = "فایل ذخیره‌شده بسیار سنگین است و حافظه کافی نیست؛ داده ذخیره‌شده حذف نشده. برای بازیابی کامل، باید فایل را بهینه‌سازی و دوباره وارد کنیم."
                }
            } catch (e: Exception) {
                runOnUiThread {
                    plot.isEnabled = true
                    status.text = "بازیابی نقشه ناموفق بود: ${e.message ?: "خطای نامشخص"}"
                }
            }
        }
    }

    private fun restoreDrawingsBlocking() {
        val prefs = getSharedPreferences("surveying_drawings", MODE_PRIVATE)
        val saved = prefs.getString("documents", null)
        if (saved.isNullOrBlank()) {
            restorePoints()
            val first = DrawingDocument(
                id = java.util.UUID.randomUUID().toString(),
                name = "نقشه 1",
                points = points.toMutableList()
            )
            drawings.add(first)
            activeDrawingId = first.id
            persistDrawings()
            return
        }
        try {
            val array = JSONArray(saved)
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val doc = DrawingDocument(obj.optString("id"), obj.optString("name", "نقشه ${i+1}"))
                val pa = obj.optJSONArray("points") ?: JSONArray()
                for (j in 0 until pa.length()) {
                    val p = pa.getJSONObject(j)
                    doc.points.add(SurveyPoint(p.optString("id"),p.optString("e"),p.optString("n"),
                        p.optString("h"),p.optString("raw"),p.optString("description"),p.optInt("color", Color.rgb(255,171,64))))
                }
                fun readVertex(v: JSONObject) = Vertex(v.optDouble("e"),v.optDouble("n"),v.optDouble("h"),v.optInt("color", Color.rgb(52,164,255)))
                val la = obj.optJSONArray("lines") ?: JSONArray()
                for (j in 0 until la.length()) {
                    val arr = la.optJSONArray(j) ?: JSONArray()
                    val line = mutableListOf<Vertex>()
                    for (k in 0 until arr.length()) line.add(readVertex(arr.getJSONObject(k)))
                    doc.lines.add(line)
                }
                val aa = obj.optJSONArray("activeLine") ?: JSONArray()
                for (j in 0 until aa.length()) doc.activeLine.add(readVertex(aa.getJSONObject(j)))
                val ta = obj.optJSONArray("textLabels") ?: JSONArray()
                for (j in 0 until ta.length()) {
                    val t = ta.getJSONObject(j)
                    doc.textLabels.add(DxfTextLabel(t.optDouble("e"),t.optDouble("n"),
                        t.optDouble("height",2.5),t.optDouble("rotation"),t.optString("text"),
                        t.optInt("color", Color.WHITE)))
                }
                val ca = obj.optJSONArray("curves") ?: JSONArray()
                for (j in 0 until ca.length()) {
                    val c = ca.getJSONObject(j)
                    doc.curves.add(DxfCurveEntity(c.optDouble("ce"),c.optDouble("cn"),
                        c.optDouble("uxe"),c.optDouble("uxn"),c.optDouble("vxe"),c.optDouble("vxn"),
                        c.optDouble("start"),c.optDouble("end"),c.optInt("color",Color.WHITE),c.optBoolean("closed")))
                }
                val ds = obj.optJSONObject("surface")
                if (ds != null) doc.surface = DesignSurface(
                    readVertex(ds.getJSONObject("start")), readVertex(ds.getJSONObject("end")),
                    ds.optDouble("leftWidth"), ds.optDouble("rightWidth"),
                    ds.optDouble("leftCrossSlope"), ds.optDouble("rightCrossSlope")
                )
                drawings.add(doc)
            }
            activeDrawingId = prefs.getString("active_id", null)
                ?.takeIf { id -> drawings.any { it.id == id } } ?: drawings.firstOrNull()?.id.orEmpty()
            if (activeDrawingId.isBlank()) {
                val first = DrawingDocument(java.util.UUID.randomUUID().toString(), "نقشه 1")
                drawings.add(first); activeDrawingId = first.id
            }
            val active = drawings.first { it.id == activeDrawingId }
            points.clear(); points.addAll(active.points)
            lines.clear(); active.lines.forEach { lines.add(it.toMutableList()) }
            activeLine = active.activeLine.toMutableList()
            dxfTextLabels.clear(); dxfTextLabels.addAll(active.textLabels)
            dxfCurves.clear(); dxfCurves.addAll(active.curves)
            designSurface = active.surface
        } catch (_: Exception) {
            drawings.clear()
            points.clear()
            restorePoints()
            val first = DrawingDocument(java.util.UUID.randomUUID().toString(), "نقشه 1", points.toMutableList())
            drawings.add(first); activeDrawingId = first.id
            persistDrawings()
            runOnUiThread { status.text = "بازیابی فهرست نقشه‌ها ناموفق بود؛ نقشه قبلی در نقشه ۱ نگهداری شد." }
        }
    }

    private fun addVertex(vertex: Vertex) {
        // جلوگیری از افزودن دوباره همان رأس پشت سر هم
        val previous = activeLine.lastOrNull()
        if (previous == null || previous.e != vertex.e || previous.n != vertex.n) {
            activeLine.add(vertex)
            // PlotView keeps its own immutable drawing snapshot; refresh it now
            // so every confirmed segment appears immediately, not only on Finish.
            plot.setData(points, lines, activeLine, designSurface, dxfTextLabels, dxfCurves)
        }
        persistDrawings()
        status.text = "رأس‌های خط جاری: ${activeLine.size} — برای قطع خط «پایان خط» را بزن."
    }

    private fun finishLine() {
        autoLineEnabled = false
        if (activeLine.size >= 2) lines.add(activeLine.toMutableList())
        val count = activeLine.size
        activeLine = mutableListOf()
        plot.setData(points, lines, activeLine, designSurface, dxfTextLabels, dxfCurves)
        persistDrawings()
        status.text = if (count >= 2) {
            "ترسیم خط متوقف شد؛ ${count} رأس و تمام نقاط برداشت‌شده حفظ شدند. برای مسیر بعدی «شروع ترسیم خودکار» را بزن."
        } else {
            "ترسیم خودکار متوقف شد؛ نقاط برداشت‌شده حفظ شدند."
        }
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
        plot.setData(points, lines, activeLine, designSurface, dxfTextLabels, dxfCurves)
        persistDrawings()
        status.text = "محدوده بسته شد."
    }

    private fun undo() {
        when {
            activeLine.isNotEmpty() -> activeLine.removeAt(activeLine.lastIndex)
            lines.isNotEmpty() -> lines.removeAt(lines.lastIndex)
        }
        plot.setData(points, lines, activeLine, designSurface, dxfTextLabels, dxfCurves)
        status.text = "آخرین رأس یا خط برگشت داده شد."
    }

    private fun refresh(persist: Boolean = true) {
        if (persist) persistDrawings()
        pointList.text = points.takeLast(80).joinToString("\n") {
            "●  ${it.id}  |  X=${formatMeters(it.east())}  Y=${formatMeters(it.north())}  Z=${formatMeters(it.elev())}" + if (it.description.isNotBlank()) " | ${it.description}" else ""
        }
        plot.setData(points, lines, activeLine, designSurface, dxfTextLabels, dxfCurves)
        status.text = "تعداد نقاط: ${points.size} | خطوط تمام‌شده: ${lines.size}"
    }

    private fun persistAlignmentGroup() {
        val prefs = getSharedPreferences("surveying_points", MODE_PRIVATE)
        val pointArray = JSONArray()
        alignmentGroupIndices.sorted().forEach { pointArray.put(it) }
        val lineArray = JSONArray()
        alignmentGroupLineIndices.sorted().forEach { lineArray.put(it) }
        prefs.edit()
            .putString("align_group_indices", pointArray.toString())
            .putString("align_group_line_indices", lineArray.toString())
            .putBoolean("align_group_active_line", alignmentGroupIncludesActiveLine)
            .apply()
    }

    private fun restoreAlignmentGroup() {
        val prefs = getSharedPreferences("surveying_points", MODE_PRIVATE)
        alignmentGroupIndices.clear()
        alignmentGroupLineIndices.clear()
        alignmentGroupIncludesActiveLine = false
        try {
            val pointArray = JSONArray(prefs.getString("align_group_indices", "[]"))
            for (i in 0 until pointArray.length()) {
                val index = pointArray.optInt(i, -1)
                if (index in points.indices) alignmentGroupIndices.add(index)
            }
            val lineArray = JSONArray(prefs.getString("align_group_line_indices", "[]"))
            for (i in 0 until lineArray.length()) {
                val index = lineArray.optInt(i, -1)
                if (index in lines.indices) alignmentGroupLineIndices.add(index)
            }
            alignmentGroupIncludesActiveLine = prefs.getBoolean("align_group_active_line", false) && activeLine.isNotEmpty()
        } catch (_: Exception) {
            alignmentGroupIndices.clear()
            alignmentGroupLineIndices.clear()
            alignmentGroupIncludesActiveLine = false
        }
    }

    private fun alignPointLabel(index: Int): String {
        val p = points[index]
        return "${p.id} | E=${formatMeters(p.east())} | N=${formatMeters(p.north())}"
    }

    private fun selectAlignmentGroup() {
        if (points.size < 2) {
            status.text = "برای ساخت گروه ALIGN حداقل دو نقطه لازم است."
            return
        }
        val labels = points.indices.map { alignPointLabel(it) }.toTypedArray()
        val checked = BooleanArray(points.size) { alignmentGroupIndices.contains(it) }
        android.app.AlertDialog.Builder(this)
            .setTitle("انتخاب دستی نقاط گروه")
            .setMessage("این روش فقط برای انتخاب دستی نقاط است؛ برای گروه‌بندی خودکار نقاط و پلی‌لاین‌ها از «انتخاب گروه با کادر» استفاده کن.")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked -> checked[which] = isChecked }
            .setNegativeButton("انصراف", null)
            .setPositiveButton("ذخیره گروه") { _, _ ->
                alignmentGroupIndices.clear()
                checked.forEachIndexed { index, selected -> if (selected) alignmentGroupIndices.add(index) }
                if (alignmentGroupIndices.size < 2) {
                    alignmentGroupIndices.clear()
                    persistAlignmentGroup()
                    status.text = "گروه ذخیره نشد؛ حداقل دو نقطه برداشت انتخاب کن."
                } else {
                    persistAlignmentGroup()
                    status.text = "گروه نقاط ذخیره شد: ${alignmentGroupIndices.size} نقطه."
                }
            }
            .show()
    }

    private fun copyDrawingSelection() {
        plot.mode = PlotView.Mode.COPY_SELECT
        status.text = "محدوده کپی را با کشیدن کادر روی نقشه مشخص کن؛ پس‌زمینه ثابت می‌ماند."
    }

    private fun captureDrawingSelection() {
        val selectedPoints = alignmentGroupIndices.filter { it in points.indices }.map { points[it] }
        val selectedLines = alignmentGroupLineIndices.filter { it in lines.indices }.map { lines[it].toList() }
        val selectedActive = if (alignmentGroupIncludesActiveLine && activeLine.size >= 2) listOf(activeLine.toList()) else emptyList()
        if (selectedPoints.isEmpty() && selectedLines.isEmpty() && selectedActive.isEmpty()) {
            status.text = "ابتدا با ابزار انتخاب گروه، نقاط و خطوط موردنظر را انتخاب کن."
            return
        }
        clipboardPoints = selectedPoints
        clipboardLines = selectedLines + selectedActive
        clipboardAnchor = selectedPoints.firstOrNull()?.let { Vertex(it.east(), it.north(), it.elev()) }
            ?: clipboardLines.firstOrNull()?.firstOrNull()
        status.text = "گروه کپی شد: ${clipboardPoints.size} نقطه و ${clipboardLines.size} خط/پلی‌لاین."
    }

    private fun startMoveSelectedGroup() {
        val hasPoints = alignmentGroupIndices.any { it in points.indices }
        val hasLines = alignmentGroupLineIndices.any { it in lines.indices } ||
            (alignmentGroupIncludesActiveLine && activeLine.isNotEmpty())
        if (!hasPoints && !hasLines) {
            status.text = "ابتدا با «انتخاب گروه با کادر» محدوده موردنظر را انتخاب کن."
            return
        }
        plot.mode = PlotView.Mode.MOVE_GROUP
        status.text = "MOVE فعال است؛ انگشت را روی نقشه بکش و در محل جدید رها کن. فقط گروه انتخاب‌شده حرکت می‌کند."
    }

    private fun moveSelectedGroupBy(de: Double, dn: Double) {
        if (abs(de) < 1e-12 && abs(dn) < 1e-12) { plot.mode = PlotView.Mode.POINTS; return }
        alignmentGroupIndices.filter { it in points.indices }.forEach { index ->
            val p = points[index]
            points[index] = p.copy(e = (p.east() + de).toString(), n = (p.north() + dn).toString())
        }
        alignmentGroupLineIndices.filter { it in lines.indices }.forEach { index ->
            lines[index].indices.forEach { i ->
                val v = lines[index][i]
                lines[index][i] = v.copy(e = v.e + de, n = v.n + dn)
            }
        }
        if (alignmentGroupIncludesActiveLine) activeLine.indices.forEach { i ->
            val v = activeLine[i]
            activeLine[i] = v.copy(e = v.e + de, n = v.n + dn)
        }
        plot.mode = PlotView.Mode.POINTS
        persistPoints(); persistDrawings(); refresh()
        status.text = "MOVE انجام شد؛ فقط گروه انتخاب‌شده جابه‌جا شد و پس‌زمینه ثابت ماند."
    }

    private fun startPaste(originalCoordinates: Boolean) {
        val anchor = clipboardAnchor
        if (anchor == null || (clipboardPoints.isEmpty() && clipboardLines.isEmpty())) {
            status.text = "ابتدا یک گروه را Copy کن."
            return
        }
        if (originalCoordinates) {
            pasteClipboardAt(anchor)
            status.text = "Paste to Original Coordinates انجام شد؛ مختصات اصلی حفظ شدند."
        } else {
            plot.setPastePreview(
                clipboardPoints.map { Vertex(it.east(), it.north(), it.elev()) },
                clipboardLines,
                anchor
            )
            plot.mode = PlotView.Mode.PASTE
            status.text = "Paste فعال است؛ پیش‌نمایش را حرکت بده و محل قرارگیری را روی صفحه لمس کن."
        }
    }

    private fun pasteClipboardAt(target: Vertex) {
        val anchor = clipboardAnchor ?: return
        val de = target.e - anchor.e
        val dn = target.n - anchor.n
        val firstNewPointIndex = points.size
        val firstNewLineIndex = lines.size
        val usedIds = points.map { it.id }.toMutableSet()
        clipboardPoints.forEachIndexed { index, p ->
            var id = p.id
            if (id in usedIds) {
                var suffix = 1
                while ("${p.id}_COPY${suffix}" in usedIds) suffix++
                id = "${p.id}_COPY${suffix}"
            }
            usedIds.add(id)
            points.add(p.copy(id = id, e = (p.east()+de).toString(), n = (p.north()+dn).toString()))
        }
        clipboardLines.forEach { line ->
            lines.add(line.map { it.copy(e = it.e+de, n = it.n+dn) }.toMutableList())
        }
        alignmentGroupIndices.clear()
        alignmentGroupIndices.addAll(firstNewPointIndex until points.size)
        alignmentGroupLineIndices.clear()
        alignmentGroupLineIndices.addAll(firstNewLineIndex until lines.size)
        alignmentGroupIncludesActiveLine = false
        persistAlignmentGroup()
        plot.highlightedLineIndices = alignmentGroupLineIndices.toSet()
        plot.clearPastePreview()
        plot.mode = PlotView.Mode.POINTS
        persistPoints()
        persistDrawings()
        refresh()
        status.text = "Paste انجام شد؛ گروه جدید برای Move انتخاب شد."
    }

    private fun alignSelectedGroup() {
        val hasPoints = alignmentGroupIndices.any { it in points.indices }
        val hasLines = alignmentGroupLineIndices.any { it in lines.indices } ||
            (alignmentGroupIncludesActiveLine && activeLine.size >= 2)
        if (!hasPoints && !hasLines) {
            status.text = "ابتدا محدوده گروه را با کادر انتخاب کن؛ گروه باید دست‌کم دو رأس داشته باشد."
            return
        }
        val vertices = mutableListOf<Vertex>()
        alignmentGroupIndices.filter { it in points.indices }.forEach { i ->
            val p = points[i]
            vertices.add(Vertex(p.east(), p.north(), p.elev()))
        }
        alignmentGroupLineIndices.filter { it in lines.indices }.forEach { i -> vertices.addAll(lines[i]) }
        if (alignmentGroupIncludesActiveLine) vertices.addAll(activeLine)
        if (vertices.distinctBy { Pair((it.e * 1000).roundToLong(), (it.n * 1000).roundToLong()) }.size < 2) {
            status.text = "گروه انتخاب‌شده حداقل به دو رأس متفاوت نیاز دارد."
            return
        }
        alignPicked.clear()
        plot.alignCursorInitialized = false
        plot.mode = PlotView.Mode.ALIGN_PICK
        plot.alignRubberAnchor = null
        status.text = "مرحله ۱ از ۴ ـ انتخاب نقطه اول: روی رأس اولِ گروه مبدأ بزنید."
        plot.alignInstruction = "مرحله ۱ از ۴: نقطه اولِ گروه مبدأ را انتخاب کنید"
        plot.invalidate()
    }

    private fun isVertexInAlignmentGroup(vertex: Vertex): Boolean {
        val tolerance = 0.001
        val inPoints = alignmentGroupIndices.any { i ->
            if (i !in points.indices) false else {
                val p = points[i]
                abs(p.east() - vertex.e) <= tolerance && abs(p.north() - vertex.n) <= tolerance
            }
        }
        if (inPoints) return true
        val selectedLines = alignmentGroupLineIndices.filter { it in lines.indices }.map { lines[it] } +
            if (alignmentGroupIncludesActiveLine) listOf(activeLine) else emptyList()
        return selectedLines.any { line ->
            // ALIGN may snap to any position along a selected polyline segment,
            // not only to its stored endpoints. The snapped projection lies on
            // the segment, so validate it geometrically before accepting it.
            if (line.any { abs(it.e - vertex.e) <= tolerance && abs(it.n - vertex.n) <= tolerance }) {
                true
            } else {
                (0 until line.size - 1).any { index ->
                    val a = line[index]
                    val b = line[index + 1]
                    val dx = b.e - a.e
                    val dy = b.n - a.n
                    val lengthSquared = dx * dx + dy * dy
                    if (lengthSquared <= 1e-18) false else {
                        val t = ((vertex.e - a.e) * dx + (vertex.n - a.n) * dy) / lengthSquared
                        val cross = abs((vertex.e - a.e) * dy - (vertex.n - a.n) * dx)
                        val perpendicularDistance = cross / sqrt(lengthSquared)
                        t >= -1e-8 && t <= 1.0 + 1e-8 && perpendicularDistance <= tolerance
                    }
                }
            }
        }
    }

    private fun handleAlignPointPicked(vertex: Vertex) {
        fun same(a: Vertex, b: Vertex) =
            hypot(a.e - b.e, a.n - b.n) <= 0.001
        when (alignPicked.size) {
            0 -> {
                if (!isVertexInAlignmentGroup(vertex)) {
                    status.text = "نقطه اول باید از رأس‌های داخل گروه انتخاب‌شده باشد."
                    return
                }
                alignPicked.add(vertex)
                plot.alignRubberAnchor = vertex
                status.text = "مرحله ۲ از ۴ ـ انتخاب نقطه متناظر اول: روی نقطه مقصد بزنید."
                plot.alignInstruction = "مرحله ۲ از ۴: نقطه متناظر اول را در شکل مقصد انتخاب کنید"
            }
            1 -> {
                if (same(vertex, alignPicked[0])) {
                    status.text = "نقطه مقصد اول باید با نقطه اول گروه متفاوت باشد."
                    return
                }
                alignPicked.add(vertex)
                plot.alignRubberAnchor = vertex
                status.text = "مرحله ۳ از ۴ ـ انتخاب نقطه دوم: روی رأس دومِ گروه مبدأ بزنید."
                plot.alignInstruction = "مرحله ۳ از ۴: نقطه دومِ گروه مبدأ را انتخاب کنید"
            }
            2 -> {
                if (!isVertexInAlignmentGroup(vertex) || same(vertex, alignPicked[0])) {
                    status.text = "نقطه دوم باید رأس متفاوتی از داخل گروه انتخاب‌شده باشد."
                    return
                }
                alignPicked.add(vertex)
                plot.alignRubberAnchor = vertex
                status.text = "مرحله ۴ از ۴ ـ انتخاب نقطه متناظر دوم: روی نقطه مقصد بزنید."
                plot.alignInstruction = "مرحله ۴ از ۴: نقطه متناظر دوم را در شکل مقصد انتخاب کنید"
            }
            3 -> {
                if (same(vertex, alignPicked[1])) {
                    status.text = "نقطه مقصد دوم باید با نقطه مقصد اول متفاوت باشد."
                    return
                }
                alignPicked.add(vertex)
                applyGraphicalAlignment()
            }
        }
        plot.invalidate()
    }

    private fun applyGraphicalAlignment() {
        val sourceA = alignPicked[0]
        val targetA = alignPicked[1]
        val sourceB = alignPicked[2]
        val targetB = alignPicked[3]
        val sx = sourceB.e - sourceA.e
        val sy = sourceB.n - sourceA.n
        val tx = targetB.e - targetA.e
        val ty = targetB.n - targetA.n
        val sourceLength = hypot(sx, sy)
        val targetLength = hypot(tx, ty)
        if (sourceLength < 1e-8 || targetLength < 1e-8) {
            cancelGraphicalAlignment()
            status.text = "دو نقطه هر جفت نباید مختصات افقی یکسان داشته باشند."
            return
        }
        val angle = atan2(sx * ty - sy * tx, sx * tx + sy * ty)
        val c = cos(angle)
        val sn = sin(angle)
        fun transform(v: Vertex): Vertex {
            val dx = v.e - sourceA.e
            val dy = v.n - sourceA.n
            return Vertex(targetA.e + dx * c - dy * sn, targetA.n + dx * sn + dy * c, v.h, v.color)
        }
        val group = alignmentGroupIndices.filter { it in points.indices }
        group.forEach { i ->
            val p = points[i]
            val v = transform(Vertex(p.east(), p.north(), p.elev()))
            points[i] = p.copy(e = v.e.toString(), n = v.n.toString())
        }
        alignmentGroupLineIndices.filter { it in lines.indices }.forEach { lineIndex ->
            val line = lines[lineIndex]
            for (i in line.indices) line[i] = transform(line[i])
        }
        if (alignmentGroupIncludesActiveLine) for (i in activeLine.indices) activeLine[i] = transform(activeLine[i])
        val mappedB = transform(sourceB)
        val residual = hypot(mappedB.e - targetB.e, mappedB.n - targetB.n)
        val degrees = Math.toDegrees(angle)
        val movedVertexCount = alignmentGroupLineIndices.filter { it in lines.indices }.sumOf { lines[it].size } +
            if (alignmentGroupIncludesActiveLine) activeLine.size else 0
        cancelGraphicalAlignment()
        persistPoints()
        refresh()
        status.text = "ALIGN انجام شد؛ ${group.size} نقطه و ${movedVertexCount} رأس پلی‌لاین منتقل و چرخانده شدند. زاویه ${String.format(Locale.US, "%.4f", degrees)}° | اختلاف جفت دوم ${formatMeters(residual)} متر. مقیاس و ارتفاع حفظ شدند."
    }

    private fun cancelGraphicalAlignment() {
        alignPicked.clear()
        plot.alignRubberAnchor = null
        plot.mode = PlotView.Mode.POINTS
        plot.invalidate()
    }

    private fun confirmDeletePoint(point: SurveyPoint) {
        val pointIndex = points.indexOfFirst { it === point }.let { index ->
            if (index >= 0) index else points.indexOf(point)
        }
        if (pointIndex < 0) {
            status.text = "نقطه موردنظر دیگر در فهرست وجود ندارد."
            return
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("حذف نقطه")
            .setMessage("آیا نقطه «${point.id}» حذف شود؟\nاین عملیات فقط همین نقطه را از فهرست و نقشه حذف می‌کند.")
            .setNegativeButton("انصراف", null)
            .setPositiveButton("حذف") { _, _ ->
                val currentIndex = points.indexOfFirst { it === point }.let { index ->
                    if (index >= 0) index else points.indexOf(point)
                }
                if (currentIndex >= 0) {
                    points.removeAt(currentIndex)
                    val updatedGroup = alignmentGroupIndices.mapNotNull { index ->
                        when {
                            index == currentIndex -> null
                            index > currentIndex -> index - 1
                            else -> index
                        }
                    }.toSet()
                    alignmentGroupIndices.clear()
                    alignmentGroupIndices.addAll(updatedGroup)
                    persistAlignmentGroup()
                    persistPoints()
                    pointList.text = points.takeLast(80).joinToString("\\n") {
                        "●  ${it.id}  |  X=${formatMeters(it.east())}  Y=${formatMeters(it.north())}  Z=${formatMeters(it.elev())}" +
                            if (it.description.isNotBlank()) " | ${it.description}" else ""
                    }
                    plot.setData(points, lines, activeLine, designSurface, dxfTextLabels, dxfCurves)
                    status.text = "نقطه ${point.id} حذف شد؛ سایر نقاط و خطوط حفظ شدند."
                }
                plot.mode = PlotView.Mode.POINTS
            }
            .setOnCancelListener { plot.mode = PlotView.Mode.POINTS }
            .show()
    }

    private fun formatMeters(value: Double): String = String.format(Locale.US, "%.3f", value)

    private fun makeCsv(): String {
        return buildString {
            append("Point,Easting,Northing,Elevation,Description\n")
            points.forEach {
                val desc = it.description.replace("\\", "\\\\").replace("\"", "\"\"")
                append("\"${it.id}\",${formatMeters(it.east())},${formatMeters(it.north())},${formatMeters(it.elev())},\"$desc\"\n")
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
        val numericPoints = points.filterNot { it.description.startsWith("DXF_TEXT") }.mapNotNull { p ->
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

        // Keep imported CAD text as TEXT entities when exporting again.
        points.filter { it.description.startsWith("DXF_TEXT\u001F") }.forEach { p ->
            val fields = p.description.split('\u001F', limit = 4)
            val h = fields.getOrNull(1)?.toDoubleOrNull() ?: 2.5
            val rotation = fields.getOrNull(2)?.toDoubleOrNull() ?: 0.0
            val label = fields.getOrNull(3).orEmpty().replace("\n", "\\P")
            out.append("0\nTEXT\n8\nTEXT\n")
            out.append("10\n${dxfNumber(p.east())}\n20\n${dxfNumber(p.north())}\n30\n${dxfNumber(p.elev())}\n")
            out.append("40\n${dxfNumber(h)}\n50\n${dxfNumber(rotation)}\n1\n$label\n")
        }

        // هر پلی‌لاین یک موجودیت مستقل است؛ خطوط به هم وصل نمی‌شوند.
        val allLines = lines.toList() + if (activeLine.size >= 2) listOf(activeLine) else emptyList()
        allLines.forEach { line ->
            val color = line.firstOrNull()?.color ?: Color.rgb(52,164,255)
            val rgb = (Color.red(color) shl 16) or (Color.green(color) shl 8) or Color.blue(color)
            out.append("0\nLWPOLYLINE\n8\nLINES\n420\n$rgb\n")
            out.append("90\n${line.size}\n")
            out.append("70\n0\n")
            line.forEach { v ->
                out.append("10\n${dxfNumber(v.e)}\n20\n${dxfNumber(v.n)}\n")
            }
        }

        out.append("0\nENDSEC\n0\nEOF\n")
        return out.toString()
    }

    // USB serial connection is owned by a foreground service so it survives app switching.
    private fun connectUsb() {
        val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usb)
        if (drivers.isEmpty()) {
            status.text = "مبدل USB-Serial پیدا نشد."
            return
        }
        val driver = drivers[0]
        val dev = driver.device
        val usbInfo = "USB VID=%04X PID=%04X | %s".format(
            dev.vendorId, dev.productId, driver.javaClass.simpleName
        )
        if (!usb.hasPermission(dev)) {
            val pi = android.app.PendingIntent.getBroadcast(
                this, 0, Intent(action),
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_MUTABLE
            )
            val receiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    unregisterReceiver(this)
                    if (intent?.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) == true) {
                        startUsbSerialService(dev)
                    } else status.text = "مجوز USB داده نشد."
                }
            }
            registerReceiver(receiver, android.content.IntentFilter(action))
            usb.requestPermission(dev, pi)
        } else startUsbSerialService(dev)
        status.text = "در حال راه‌اندازی ارتباط پایدار: $usbInfo"
    }

    private fun startUsbSerialService(device: android.hardware.usb.UsbDevice) {
        val serviceIntent = Intent(this, UsbSerialService::class.java).apply {
            action = UsbSerialService.ACTION_START
            putExtra(UsbSerialService.EXTRA_DEVICE, device)
        }
        if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(serviceIntent)
        else startService(serviceIntent)
    }

    private fun disconnectUsb() {
        stopService(Intent(this, UsbSerialService::class.java))
        status.text = "درخواست قطع ارتباط ارسال شد."
    }

    // داده سریال ممکن است با CR، LF یا CRLF تمام شود؛ هر سه حالت پشتیبانی می‌شوند.
    // GSI live stream framing:
    // A new *11 starts a new point record. Some instruments send CR/LF,
    // while others stream several records together without line separators.
    // Split on every new point marker before processing, so IDs and XYZ words
    // from neighboring points can never be mixed.
    private fun consume(s: String) {
        buffer.append(s)
        while (true) {
            val firstStart = buffer.indexOf("*11")
            val nextStart = if (firstStart >= 0) buffer.indexOf("*11", firstStart + 3) else -1

            // A second *11 is an unambiguous boundary, even when no CR/LF exists.
            if (nextStart > firstStart) {
                val completeRecord = buffer.substring(0, nextStart).trim()
                buffer.delete(0, nextStart)
                if (completeRecord.isNotBlank()) processRecord(completeRecord)
                continue
            }

            // Also support instruments that terminate each GSI word/record with CR, LF or CRLF.
            val cr = buffer.indexOf("\r")
            val lf = buffer.indexOf("\n")
            val index = when {
                cr < 0 -> lf
                lf < 0 -> cr
                else -> minOf(cr, lf)
            }
            if (index >= 0) {
                val line = buffer.substring(0, index).trim()
                val delimiter = buffer[index]
                buffer.delete(0, index + 1)
                if (delimiter == '\r' && buffer.startsWith("\n")) buffer.deleteCharAt(0)
                if (line.isNotBlank()) processRecord(line)
                continue
            }
            break
        }

        if (buffer.length > 12000) {
            val preview = buffer.take(100).toString()
            buffer.delete(0, buffer.length)
            status.text = "داده دریافتی بیش از حد طولانی است؛ نمونه: ${preview}"
        }
    }

    // Flush a complete record when the instrument does not send CR/LF.
    private fun flushPendingRecord() {
        val record = buffer.toString().trim()
        if (record.isBlank()) return

        // A USB read can split the "*11" marker across packets. Do not flush
        // arbitrary fragments until a point marker has arrived, unless a
        // previous packet already started a GSI point record.
        if (!record.contains("*11") && pendingGsiRecord.isEmpty()) return

        buffer.clear()
        processRecord(record)
    }

    private fun parseSurveyPoint(record: String): SurveyPoint? {
        parseDelimitedPoint(record)?.let { return it }
        return parseLeicaGsiPoint(record)
    }

    // فرمت جدولی نمونه: شناسه, X, Y, Z, توضیحات
    private fun parseDelimitedPoint(record: String): SurveyPoint? {
        // Accept common delimited serial exports: comma, tab, or semicolon.
        val fields = when {
            record.contains(",") -> record.split(",")
            record.contains('\t') -> record.split('\t')
            record.contains(";") -> record.split(";")
            else -> return null
        }
        if (fields.size < 4) return null
        val id = fields[0].trim().trim { it == '\uFEFF' || it == '\u0000' || it == '\uFFFD' }
        if (id.isBlank() || id.equals("id", true) || id.equals("point", true) || id.equals("pointid", true)) return null
        fun number(value: String): String? {
            val v = value.trim()
            return if (v.toDoubleOrNull()?.isFinite() == true) v else null
        }
        val x = number(fields[1]) ?: return null
        val y = number(fields[2]) ?: return null
        val z = number(fields[3]) ?: return null
        return SurveyPoint(id, x, y, z, record, fields.getOrNull(4)?.trim().orEmpty())
    }

    // GSI parser tolerant to spaces, CR/LF, and '*' separators between words.
    // Word 11 is the original point ID; 81/82/83 are E/N/Z in millimetres.
    // Word 31 is reflector height and is deliberately NOT used as elevation.
    private fun parseLeicaGsiPoint(record: String): SurveyPoint? {
        val recordText = record
            .replace('\u0000', ' ')
            .replace('\uFEFF', ' ')
            .replace('\uFFFD', ' ')
            .trim()

        val words = mutableMapOf<Int, String>()
        val wordRegex = Regex("""(?:^|[\s*])\*?(11|21|22|31|71|81|82|83)[A-Z0-9.]*?([+\-])([^\s*]+)""")
        wordRegex.findAll(recordText).forEach { match ->
            val code = match.groupValues[1].toIntOrNull() ?: return@forEach
            val sign = if (match.groupValues[2] == "-") "-" else ""
            words[code] = sign + match.groupValues[3]
        }

        // Fallback for serial variants that encode an alphanumeric point name.
        val classicId = Regex("""\*11\d{4}[+\-]([^\s*]+)""")
            .find(recordText)?.groupValues?.get(1)
        val serialId = Regex("""(?:^|\s)0*([A-Za-z][A-Za-z0-9_.-]*)\+[^\s]*11\*""")
            .find(recordText)?.groupValues?.get(1)
        val idRaw = words[11] ?: classicId ?: serialId ?: return null
        val id = idRaw.trim().trimStart('0').ifBlank { "0" }

        val eRaw = words[81]?.toDoubleOrNull() ?: return null
        val nRaw = words[82]?.toDoubleOrNull() ?: return null
        val hRaw = words[83]?.toDoubleOrNull() ?: return null
        if (!eRaw.isFinite() || !nRaw.isFinite() || !hRaw.isFinite()) return null
        if (eRaw == 0.0 && nRaw == 0.0 && hRaw == 0.0) return null

        return SurveyPoint(
            id = id,
            e = (eRaw / 1000.0).toString(),
            n = (nRaw / 1000.0).toString(),
            h = (hRaw / 1000.0).toString(),
            raw = record,
            description = words[71]?.trimStart('0').orEmpty()
        )
    }

    private fun persistPoints() {
        val array = JSONArray()
        points.forEach { p ->
            array.put(JSONObject().apply {
                put("id", p.id); put("e", p.e); put("n", p.n); put("h", p.h); put("raw", p.raw); put("description", p.description)
            })
        }
        getSharedPreferences("surveying_points", MODE_PRIVATE).edit()
            .putString("points", array.toString()).apply()
        persistDrawings()
    }

    private fun restorePoints() {
        val saved = getSharedPreferences("surveying_points", MODE_PRIVATE).getString("points", null) ?: return
        try {
            val array = JSONArray(saved)
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                points.add(SurveyPoint(item.optString("id"), item.optString("e"),
                    item.optString("n"), item.optString("h"), item.optString("raw"), item.optString("description")))
            }
        } catch (_: Exception) {
            status.text = "بازیابی نقاط ذخیره‌شده ناموفق بود؛ داده جدید همچنان قابل ثبت است."
        }
    }

    private fun processRecord(line: String) {
        val incoming = line.trim().trimStart('\u0000', '\uFEFF', '\uFFFD')
        if (incoming.isBlank()) return
        // If a fresh point starts before the previous record became complete,
        // discard only that incomplete buffer. Never combine two point IDs/XYZ sets.
        if (incoming.contains("*11") && pendingGsiRecord.isNotEmpty() &&
            pendingGsiRecord.contains("*11")) {
            pendingGsiRecord.clear()
        }
        // AA.gsi and live output start the point identifier with *11.
        // Some instruments send each GSI Word on a separate serial line.
        val looksLikeGsi = incoming.contains("*11") || incoming.contains("11*") ||
            Regex("""(?:^|[\s*])(21|22|31|71|81|82|83)[A-Z0-9.]*?[+\-]""").containsMatchIn(incoming)
        val candidate = if (looksLikeGsi || pendingGsiRecord.isNotEmpty()) {
            if (pendingGsiRecord.isNotEmpty()) pendingGsiRecord.append(' ')
            pendingGsiRecord.append(incoming)
            pendingGsiRecord.toString()
        } else incoming

        val measuredPoint = parseSurveyPoint(candidate)
        if (measuredPoint == null) {
            val hasAllXYZ = listOf(81, 82, 83).all { code ->
                Regex("""(?:^|[\s*])$code[A-Z0-9.]*?[+\-]\d+""").containsMatchIn(candidate)
            }
            if (looksLikeGsi || pendingGsiRecord.isNotEmpty()) {
                if (hasAllXYZ) {
                    val preview = candidate.take(150)
                    pendingGsiRecord.clear()
                    runOnUiThread { status.text = "مختصات GSI دریافت شد، اما شناسه واقعی نقطه پیدا نشد؛ نقطه ثبت نشد.\n$preview" }
                }
                return
            }
            runOnUiThread {
                val preview = candidate.take(150).map { ch ->
                    if (ch.code in 32..126) ch.toString() else "[%02X]".format(ch.code and 0xFF)
                }.joinToString("")
                status.text = "داده از توتال‌استیشن رسید اما قالبش شناسایی نشد.\nنمونه دریافتی: $preview"
            }
            return
        }
        pendingGsiRecord.clear()
        // Append only: never clear previously surveyed points.
        points.add(measuredPoint)
        // Each live measurement becomes the next vertex without manual point selection.
        if (autoLineEnabled) {
            val vertex = Vertex(measuredPoint.east(), measuredPoint.north(), measuredPoint.elev())
            val previous = activeLine.lastOrNull()
            if (previous == null || previous.e != vertex.e || previous.n != vertex.n) activeLine.add(vertex)
        }
        persistPoints()
        val surfaceMessage = if (surfaceControlActive) surfaceResultFor(measuredPoint) else null
        runOnUiThread {
            pointList.text = points.takeLast(80).joinToString("\n") {
                "●  ${it.id}  |  X=${formatMeters(it.east())}  Y=${formatMeters(it.north())}  Z=${formatMeters(it.elev())}" + if (it.description.isNotBlank()) " | ${it.description}" else ""
            }
            plot.setData(points, lines, activeLine, designSurface, dxfTextLabels, dxfCurves)
            status.text = surfaceMessage ?: if (autoLineEnabled) {
                "نقطه ${measuredPoint.id} ثبت و به خط جاری وصل شد | رأس‌های خط: ${activeLine.size}"
            } else {
                "نقطه ${measuredPoint.id} ثبت شد | مجموع نقاط: ${points.size}"
            }
        }
    }

    override fun onPause() {
        saveActiveDrawing()
        super.onPause()
    }

    override fun onDestroy() {
        saveActiveDrawing()
        if (usbReceiverRegistered) {
            try { unregisterReceiver(usbDataReceiver) } catch (_: Exception) {}
            usbReceiverRegistered = false
        }
        super.onDestroy()
        stopGpsUpdates()
        gpsWebView?.destroy()
        // Do not stop the USB foreground service here: it must remain connected
        // while the user temporarily switches to another app.
    }
}

class PlotView(context: Context) : View(context) {

    enum class Mode { POINTS, FREE, DELETE_POINT, POLYLINE, SELECT_GROUP, COLOR_SELECT, COPY_SELECT, DELETE_SELECT, MOVE_GROUP, ALIGN_PICK, PASTE }
    var mode = Mode.POINTS
    var snapEnabled = true
    var showSegmentLengths = false
    var onPointTap: ((SurveyPoint) -> Unit)? = null
    var onFreeTap: ((Vertex) -> Unit)? = null
    var onPolylineTap: ((Vertex) -> Unit)? = null
    var onGroupBoxSelected: ((AlignGroupSelection) -> Unit)? = null
    var onQuickSelection: ((AlignGroupSelection) -> Unit)? = null
    var onColorGroupBoxSelected: ((AlignGroupSelection) -> Unit)? = null
    var highlightedLineIndices: Set<Int> = emptySet()
        set(value) { field = value; invalidate() }
    var onAlignPointTap: ((Vertex) -> Unit)? = null
    var alignRubberAnchor: Vertex? = null
    var alignInstruction: String = "برای شروع، نقطه اولِ گروه مبدأ را انتخاب کنید"
    var pastePreviewPoints: List<Vertex> = emptyList()
    var pastePreviewLines: List<List<Vertex>> = emptyList()
    var pasteAnchor: Vertex? = null
    var onPasteTap: ((Vertex) -> Unit)? = null
    var onMoveGroup: ((Double, Double) -> Unit)? = null
    private var pointerX = 0f
    private var pointerY = 0f
    // Cursor is deliberately offset above the finger, like CAD touch drafting.
    private val cursorOffsetY get() = dpLocal(58f)
    private fun cursorX(x: Float) = x
    private fun cursorY(y: Float) = (y - cursorOffsetY).coerceIn(dpLocal(8f), height - dpLocal(8f))
    private var snapPreview: Vertex? = null
    private var snapKind: String = ""
    // Live rubber-band preview while drawing a polyline.
    private var polylinePreview: Vertex? = null
    // Keep the last picked location visibly highlighted after finger release.
    private var selectedVertex: Vertex? = null
    private var selectedPointId: String? = null
    // First ALIGN touch only places the cursor; a later touch confirms a snap target.
    var alignCursorInitialized = false

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var surveyPoints: List<SurveyPoint> = emptyList()
    private var finishedLines: List<List<Vertex>> = emptyList()
    private var currentLine: List<Vertex> = emptyList()
    private var designSurface: DesignSurface? = null
    private var dxfTextLabels: List<DxfTextLabel> = emptyList()
    private var dxfCurves: List<DxfCurveEntity> = emptyList()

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
    private var downTime = 0L
    private val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var boxSelecting = false
    private var boxStartX = 0f
    private var boxStartY = 0f
    private var boxEndX = 0f
    private var boxEndY = 0f
    // A stationary 2-second press starts a rectangular selection gesture.
    private val longPressHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var longPressRunnable: Runnable? = null
    private var longPressTriggered = false
    private var multiTouchGesture = false
    // During pinch gestures draw a coarse preview; restore every vertex on release.
    private var fastZoomGesture = false

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean { fastZoomGesture = true; return true }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val oldZoom = zoom
                val safeScale = 1_000_000f
                val maxSafeZoom = (safeScale / baseScale.coerceAtLeast(1e-9f)).coerceIn(1f, 100_000_000f)
                // Keep pinch response strong but bounded. Raising scaleFactor to
                // the 20th power caused exponential jumps near the drawing, which
                // made the viewport appear to lock or the app to crash at high zoom.
                // A squared, per-event-clamped factor remains responsive while
                // preserving precise control for detailed CAD inspection.
                val boundedScale = detector.scaleFactor.coerceIn(0.85f, 1.18f)
                val responsiveFactor = boundedScale.toDouble().pow(2.0).toFloat()
                zoom = (zoom * responsiveFactor).coerceIn(0.0001f, maxSafeZoom)
                val factor = zoom / oldZoom
                panX = detector.focusX - (detector.focusX - panX) * factor
                panY = detector.focusY - (detector.focusY - panY) * factor
                postInvalidateOnAnimation()
                return true
            }
        }
    )

    fun setData(points: List<SurveyPoint>, lines: List<List<Vertex>>, active: List<Vertex>, surface: DesignSurface? = null, textLabels: List<DxfTextLabel> = emptyList(), curves: List<DxfCurveEntity> = emptyList()) {
        // Keep read-only views of the live collections; copying every vertex
        // on each refresh doubles memory use for large imported DXF drawings.
        surveyPoints = points
        finishedLines = lines
        currentLine = active
        designSurface = surface
        dxfTextLabels = textLabels
        dxfCurves = curves

        // Keep the current pan/zoom while incoming points remain visible.
        // If a newly received point falls outside the current CAD viewport,
        // refit all data so the point is actually drawn instead of being off-screen.
        val latest = surveyPoints.lastOrNull()
        val latestVisible = if (latest == null || !initialized || width <= 0 || height <= 0) {
            false
        } else {
            val e = latest.e.toDoubleOrNull()
            val n = latest.n.toDoubleOrNull()
            if (e == null || n == null) false else {
                val p = screen(Vertex(e, n))
                p.x >= 24f && p.x <= width - 24f && p.y >= 24f && p.y <= height - 24f
            }
        }
        if (!initialized || ((surveyPoints.isNotEmpty() || designSurface != null) && !latestVisible)) {
            fitToData()
        }
        invalidate()
    }

    fun setPastePreview(points: List<Vertex>, lines: List<List<Vertex>>, anchor: Vertex) {
        pastePreviewPoints = points
        pastePreviewLines = lines
        pasteAnchor = anchor
        invalidate()
    }

    fun clearPastePreview() {
        pastePreviewPoints = emptyList()
        pastePreviewLines = emptyList()
        pasteAnchor = null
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

    // Fit the viewport to the geometry from the most recent DXF import.
    // Existing survey points/drawings remain stored and are not deleted, but
    // unrelated old coordinates must not force the new drawing to appear tiny.
    fun fitToImportedData(
        importedPoints: List<SurveyPoint>,
        importedLines: List<List<Vertex>>,
        importedCurves: List<DxfCurveEntity>
    ) {
        if (width <= 0 || height <= 0) {
            post { fitToImportedData(importedPoints, importedLines, importedCurves) }
            return
        }
        val xs = ArrayList<Double>(12000)
        val ys = ArrayList<Double>(12000)
        var seen = 0
        val total = importedLines.sumOf { it.size } + importedPoints.size + importedCurves.size * 32
        val stride = (total / 12000).coerceAtLeast(1)
        fun add(e: Double, n: Double) {
            if (!e.isFinite() || !n.isFinite()) return
            if (seen % stride == 0 && xs.size < 12000) {
                xs.add(e)
                ys.add(n)
            }
            seen++
        }
        // LINE/POLYLINE/BLOCK-derived geometry is authoritative for CAD framing.
        // POINT entities are used only when the file contains no linework.
        if (importedLines.isNotEmpty()) {
            importedLines.forEach { line -> line.forEach { add(it.e, it.n) } }
        } else {
            importedPoints.forEach { p ->
                val e = p.e.toDoubleOrNull()
                val n = p.n.toDoubleOrNull()
                if (e != null && n != null) add(e, n)
            }
        }
        importedCurves.forEach { curve ->
            for (step in 0..32) {
                val angle = curve.startAngle + (curve.endAngle - curve.startAngle) * step / 32.0
                add(
                    curve.centerE + curve.axisUE * kotlin.math.cos(angle) + curve.axisVE * kotlin.math.sin(angle),
                    curve.centerN + curve.axisUN * kotlin.math.cos(angle) + curve.axisVN * kotlin.math.sin(angle)
                )
            }
        }
        if (xs.isEmpty()) {
            fitToData()
            invalidate()
            return
        }
        xs.sort()
        ys.sort()
        fun percentile(values: List<Double>, p: Double): Double =
            values[((values.size - 1) * p).toInt().coerceIn(0, values.lastIndex)]
        var minE = percentile(xs, 0.002)
        var maxE = percentile(xs, 0.998)
        var minN = percentile(ys, 0.002)
        var maxN = percentile(ys, 0.998)
        // For small drawings retain every extent; for dense drawings ignore
        // isolated extreme vertices for the initial view only. Nothing is removed.
        if (xs.size < 500) {
            minE = xs.first(); maxE = xs.last()
            minN = ys.first(); maxN = ys.last()
        }
        centerE = (minE + maxE) / 2.0
        centerN = (minN + maxN) / 2.0
        var rangeE = maxE - minE
        var rangeN = maxN - minN
        val span = max(rangeE, rangeN).coerceAtLeast(0.001)
        if (rangeE < 1e-9) rangeE = span * 0.02
        if (rangeN < 1e-9) rangeN = span * 0.02
        baseScale = min(
            (width - 100f).coerceAtLeast(80f) / rangeE.toFloat(),
            (height - 100f).coerceAtLeast(80f) / rangeN.toFloat()
        ).coerceAtLeast(0.0000001f)
        zoom = 1f
        panX = 0f
        panY = 0f
        initialized = true
        invalidate()
    }

    private fun fitToData() {
        if (width <= 0 || height <= 0) return

        // Compute exact extents in one pass. Keep only a bounded sample for
        // robust framing; never flatten every polyline into another huge list.
        var fullMinE = Double.POSITIVE_INFINITY
        var fullMaxE = Double.NEGATIVE_INFINITY
        var fullMinN = Double.POSITIVE_INFINITY
        var fullMaxN = Double.NEGATIVE_INFINITY
        val sampleE = ArrayList<Double>(12000)
        val sampleN = ArrayList<Double>(12000)
        var coordinateCount = 0
        val totalVertices = surveyPoints.size + finishedLines.sumOf { it.size } + currentLine.size + dxfCurves.size * 16
        val sampleStride = (totalVertices / 12000).coerceAtLeast(1)
        fun include(e: Double, n: Double) {
            if (!e.isFinite() || !n.isFinite()) return
            fullMinE = min(fullMinE, e); fullMaxE = max(fullMaxE, e)
            fullMinN = min(fullMinN, n); fullMaxN = max(fullMaxN, n)
            if (coordinateCount % sampleStride == 0 && sampleE.size < 12000) {
                sampleE.add(e); sampleN.add(n)
            }
            coordinateCount++
        }
        surveyPoints.forEach { p ->
            val e = p.e.toDoubleOrNull(); val n = p.n.toDoubleOrNull()
            if (e != null && n != null) include(e, n)
        }
        finishedLines.forEach { line -> line.forEach { include(it.e, it.n) } }
        currentLine.forEach { include(it.e, it.n) }
        if (!fastZoomGesture) dxfCurves.forEach { curve ->
            for (step in 0..16) {
                val angle = curve.startAngle + (curve.endAngle - curve.startAngle) * step / 16.0
                include(curve.centerE + curve.axisUE * kotlin.math.cos(angle) + curve.axisVE * kotlin.math.sin(angle),
                    curve.centerN + curve.axisUN * kotlin.math.cos(angle) + curve.axisVN * kotlin.math.sin(angle))
            }
        }
        surfaceCorners().forEach { include(it.e, it.n) }
        if (coordinateCount == 0) return
        sampleE.sort(); sampleN.sort()
        fun percentile(values: List<Double>, p: Double): Double =
            values[((values.size - 1) * p).toInt().coerceIn(0, values.lastIndex)]
        // Auto-frame the dense/main drawing instead of letting one distant
        // stray entity shrink the entire CAD view. Outliers remain in the
        // document and can be framed with "نمایش همه" then removed by box.
        var minE = percentile(sampleE, 0.005)
        var maxE = percentile(sampleE, 0.995)
        var minN = percentile(sampleN, 0.005)
        var maxN = percentile(sampleN, 0.995)
        val coreRangeE = (maxE-minE).coerceAtLeast(1.0)
        val coreRangeN = (maxN-minN).coerceAtLeast(1.0)
        if ((fullMaxE-fullMinE) <= coreRangeE*4.0) { minE=fullMinE; maxE=fullMaxE }
        if ((fullMaxN-fullMinN) <= coreRangeN*4.0) { minN=fullMinN; maxN=fullMaxN }
        centerE = (minE + maxE) / 2.0
        centerN = (minN + maxN) / 2.0

        // Preserve real drawing units: a 10 mm drawing must be framed
        // as a 10 mm drawing, not artificially expanded to a 1 m range.
        var rangeE = maxE - minE
        var rangeN = maxN - minN
        val nonZeroSpan = max(rangeE, rangeN).coerceAtLeast(0.001)
        if (rangeE < 1e-9) rangeE = nonZeroSpan * 0.02
        if (rangeN < 1e-9) rangeN = nonZeroSpan * 0.02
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

    private fun fmt(value: Double): String = String.format(Locale.US, "%.2f", value)

    private fun surfaceCorners(): List<Vertex> {
        val s = designSurface ?: return emptyList()
        val dx = s.end.e-s.start.e
        val dy = s.end.n-s.start.n
        val len = hypot(dx,dy)
        if (len < 1e-6) return emptyList()
        val le = -dy/len
        val ln = dx/len
        return listOf(
            Vertex(s.start.e+le*s.leftWidth,s.start.n+ln*s.leftWidth,s.start.h + s.leftWidth*s.leftCrossSlope/100.0),
            Vertex(s.end.e+le*s.leftWidth,s.end.n+ln*s.leftWidth,s.end.h + s.leftWidth*s.leftCrossSlope/100.0),
            Vertex(s.end.e-le*s.rightWidth,s.end.n-ln*s.rightWidth,s.end.h + s.rightWidth*s.rightCrossSlope/100.0),
            Vertex(s.start.e-le*s.rightWidth,s.start.n-ln*s.rightWidth,s.start.h + s.rightWidth*s.rightCrossSlope/100.0)
        )
    }

    private fun drawMapLabel(canvas: Canvas, text: String, x: Float, y: Float) {
        paint.style = Paint.Style.FILL
        paint.textSize = 23f
        paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        val bounds = Rect()
        paint.getTextBounds(text,0,text.length,bounds)
        val pad = 7f
        paint.color = Color.argb(210,5,14,26)
        canvas.drawRoundRect(x-pad,y+bounds.top-pad,x+bounds.width()+pad,y+bounds.bottom+pad,7f,7f,paint)
        paint.color = Color.WHITE
        canvas.drawText(text,x,y,paint)
        paint.typeface = Typeface.DEFAULT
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

    private fun appendConicPath(path: Path, curve: DxfCurveEntity) {
        val scale = baseScale * zoom
        fun point(t: Double): PointF {
            val e = curve.centerE + curve.axisUE * cos(t) + curve.axisVE * sin(t)
            val n = curve.centerN + curve.axisUN * cos(t) + curve.axisVN * sin(t)
            return PointF(width / 2f + ((e-centerE)*scale).toFloat() + panX,
                height / 2f - ((n-centerN)*scale).toFloat() + panY)
        }
        fun derivative(t: Double): PointF {
            val de = -curve.axisUE * sin(t) + curve.axisVE * cos(t)
            val dn = -curve.axisUN * sin(t) + curve.axisVN * cos(t)
            return PointF((de*scale).toFloat(), (-dn*scale).toFloat())
        }
        val span = curve.endAngle - curve.startAngle
        val pieces = ceil(abs(span) / (Math.PI / 2.0)).toInt().coerceIn(1, 4096)
        var t0 = curve.startAngle
        val first = point(t0)
        path.moveTo(first.x, first.y)
        for (i in 0 until pieces) {
            val t1 = curve.startAngle + span * (i + 1) / pieces
            val p0 = point(t0); val p1 = point(t1)
            val d0 = derivative(t0); val d1 = derivative(t1)
            val delta = t1 - t0
            val k = (4.0 / 3.0 * kotlin.math.tan(delta / 4.0)).toFloat()
            path.cubicTo(
                p0.x + k*d0.x, p0.y + k*d0.y,
                p1.x - k*d1.x, p1.y - k*d1.y,
                p1.x, p1.y
            )
            t0 = t1
        }
        if (curve.closed) path.close()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.rgb(13, 22, 37))
        if (!initialized) fitToData()

        paint.color = Color.rgb(38, 55, 76)
        paint.strokeWidth = 1f
        canvas.drawLine(width / 2f + panX, 0f, width / 2f + panX, height.toFloat(), paint)
        canvas.drawLine(0f, height / 2f + panY, width.toFloat(), height / 2f + panY, paint)

        val surface = designSurface
        if (surface != null) {
            val corners = surfaceCorners()
            if (corners.size == 4) {
                val pts = corners.map { screen(it) }
                val plane = Path().apply {
                    moveTo(pts[0].x, pts[0].y)
                    for (i in 1 until pts.size) lineTo(pts[i].x, pts[i].y)
                    close()
                }
                paint.style = Paint.Style.FILL
                paint.color = Color.argb(58, 35, 145, 235)
                canvas.drawPath(plane, paint)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 3f
                paint.color = Color.rgb(55, 169, 255)
                canvas.drawPath(plane, paint)
                val a = screen(surface.start)
                val b = screen(surface.end)
                paint.strokeWidth = 2f
                paint.color = Color.rgb(255, 205, 75)
                canvas.drawLine(a.x, a.y, b.x, b.y, paint)
                val len = hypot(surface.end.e - surface.start.e, surface.end.n - surface.start.n)
                val grade = if (len > 1e-6) (surface.end.h - surface.start.h) / len * 100.0 else 0.0
                drawMapLabel(canvas, "L=${fmt(len)} m  شیب طولی=${fmt(grade)}%", (a.x+b.x)/2f, (a.y+b.y)/2f - 18f)
                val lm = screen(Vertex((corners[0].e+corners[1].e)/2, (corners[0].n+corners[1].n)/2))
                val rm = screen(Vertex((corners[2].e+corners[3].e)/2, (corners[2].n+corners[3].n)/2))
                drawMapLabel(canvas, "عرض چپ ${fmt(surface.leftWidth)} m", lm.x, lm.y)
                drawMapLabel(canvas, "عرض راست ${fmt(surface.rightWidth)} m", rm.x, rm.y)
                drawMapLabel(canvas, "چپ ${fmt(abs(surface.leftCrossSlope))}% ${if (surface.leftCrossSlope >= 0.0) "صعودی" else "نزولی"} | راست ${fmt(abs(surface.rightCrossSlope))}% ${if (surface.rightCrossSlope >= 0.0) "صعودی" else "نزولی"}", (a.x+b.x)/2f + 12f, (a.y+b.y)/2f + 28f)
            }
        }

        // High-density CAD rendering: batch thousands of independent DXF
        // segments into a small number of color paths. Cull geometry outside the
        // current viewport before converting coordinates to screen pixels.
        val viewportPad = 48f
        val leftEdge = -viewportPad
        val rightEdge = width + viewportPad
        val topEdge = -viewportPad
        val bottomEdge = height + viewportPad
        val pathsByColor = HashMap<Int, Path>()
        val selectedPath = Path()
        // Segment-length labels are expensive: keep them for ordinary drawings,
        // but avoid creating thousands of text backgrounds on dense CAD files.
        val totalLineVertices = finishedLines.sumOf { it.size } + currentLine.size
        val drawLengths = !fastZoomGesture && showSegmentLengths && finishedLines.size <= 1500 && totalLineVertices <= 12000
        // Never decimate vertices inside a polyline: connecting sampled
        // vertices creates false diagonals and corrupts the visible drawing.
        // During pinch preview we may omit complete entities, but every
        // rendered entity keeps its original vertex sequence.
        // During pinch, render only complete entities within a strict vertex
        // budget. Never skip vertices inside a rendered polyline (that creates
        // false diagonal connections on CAD drawings).
        val previewVertexBudget = 12000
        var previewVerticesUsed = 0
        val previewEntityStride = if (fastZoomGesture && finishedLines.size > 1)
            max(1, ceil(finishedLines.sumOf { it.size }.toDouble() / previewVertexBudget).toInt()) else 1
        val renderStride = 1
        fun appendVisibleLine(line: List<Vertex>, selected: Boolean) {
            if (line.size < 2) return
            val path = if (selected) selectedPath else pathsByColor.getOrPut(line[0].color) { Path() }
            var anchorX = 0f
            var anchorY = 0f
            var anchorVertex: Vertex? = null
            var hasAnchor = false
            val scale = baseScale * zoom
            val pixelTolerance = 0.0f
            // Clip each candidate segment to the viewport before adding it to
            // Path. This prevents enormous off-screen coordinates at deep zoom
            // from overflowing native Canvas/GPU path processing.
            // Liang-Barsky clipping without per-segment arrays. The previous
            // floatArrayOf allocations created millions of short-lived objects
            // on dense DXF files and triggered GC pauses / memory pressure.
            fun clipTest(p: Float, q: Float, t: FloatArray): Boolean {
                if (abs(p) < 1e-12f) return q >= 0f
                val r = q / p
                if (p < 0f) {
                    if (r > t[1]) return false
                    if (r > t[0]) t[0] = r
                } else {
                    if (r < t[0]) return false
                    if (r < t[1]) t[1] = r
                }
                return true
            }
            val clipT = floatArrayOf(0f, 1f)
            fun clipAndAppend(x0: Float, y0: Float, x1: Float, y1: Float): Boolean {
                if (!x0.isFinite() || !y0.isFinite() || !x1.isFinite() || !y1.isFinite()) return false
                val dx = x1 - x0
                val dy = y1 - y0
                clipT[0] = 0f
                clipT[1] = 1f
                if (!clipTest(-dx, x0 - leftEdge, clipT) ||
                    !clipTest(dx, rightEdge - x0, clipT) ||
                    !clipTest(-dy, y0 - topEdge, clipT) ||
                    !clipTest(dy, bottomEdge - y0, clipT)) return false
                val t0 = clipT[0]
                val t1 = clipT[1]
                if (t0 > t1) return false
                path.moveTo((x0 + t0 * dx).coerceIn(leftEdge, rightEdge),
                    (y0 + t0 * dy).coerceIn(topEdge, bottomEdge))
                path.lineTo((x0 + t1 * dx).coerceIn(leftEdge, rightEdge),
                    (y0 + t1 * dy).coerceIn(topEdge, bottomEdge))
                return true
            }
            var previousIndex = -1
            for (index in line.indices step renderStride) {
                val v = line[index]
                val x = width / 2f + ((v.e - centerE) * scale).toFloat() + panX
                val y = height / 2f - ((v.n - centerN) * scale).toFloat() + panY
                if (!hasAnchor) {
                    anchorX = x; anchorY = y; anchorVertex = v
                    hasAnchor = true
                    previousIndex = index
                    continue
                }
                val lastVertex = index + renderStride >= line.size
                val pixelDistance = hypot(x - anchorX, y - anchorY)
                if (pixelTolerance == 0.0f || pixelDistance >= pixelTolerance || lastVertex) {
                    val clipped = clipAndAppend(anchorX, anchorY, x, y)
                    if (clipped && drawLengths && anchorVertex != null) {
                        val length = hypot(v.e - anchorVertex!!.e, v.n - anchorVertex.n)
                        drawMapLabel(canvas, "${fmt(length)} m", (anchorX+x)/2f+5f, (anchorY+y)/2f-8f)
                    }
                    anchorX = x; anchorY = y
                    anchorVertex = v
                    previousIndex = index
                }
            }
            // Ensure the exact final vertex is represented even when stride
            // does not land on the last index.
            if (hasAnchor && previousIndex != line.lastIndex) {
                val v = line.last()
                val x = width / 2f + ((v.e - centerE) * scale).toFloat() + panX
                val y = height / 2f - ((v.n - centerN) * scale).toFloat() + panY
                clipAndAppend(anchorX, anchorY, x, y)
            }
        }
        finishedLines.forEachIndexed { index, line ->
            // Preview may omit whole polylines, never vertices within one.
            val selected = index in highlightedLineIndices
            val eligible = !fastZoomGesture || selected || index % previewEntityStride == 0
            if (eligible && (!fastZoomGesture || selected ||
                    (line.size <= previewVertexBudget &&
                     previewVerticesUsed + line.size <= previewVertexBudget))) {
                appendVisibleLine(line, selected)
                if (fastZoomGesture && !selected) previewVerticesUsed += line.size
            }
        }
        appendVisibleLine(currentLine, false)
        canvas.save()
        canvas.clipRect(0f, 0f, width.toFloat(), height.toFloat())
        if (!fastZoomGesture) dxfCurves.forEach { curve ->
            val samples = (0..8).map { step ->
                val t = curve.startAngle + (curve.endAngle - curve.startAngle) * step / 8.0
                val e = curve.centerE + curve.axisUE*cos(t) + curve.axisVE*sin(t)
                val n = curve.centerN + curve.axisUN*cos(t) + curve.axisVN*sin(t)
                screen(Vertex(e,n))
            }
            if (samples.any { it.x >= leftEdge && it.x <= rightEdge && it.y >= topEdge && it.y <= bottomEdge }) {
                val path = pathsByColor.getOrPut(curve.color) { Path() }
                appendConicPath(path, curve)
            }
        }
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 3f
        paint.pathEffect = null
        pathsByColor.forEach { (color, path) ->
            paint.color = color
            canvas.drawPath(path, paint)
        }
        if (!selectedPath.isEmpty) {
            paint.color = Color.WHITE
            paint.strokeWidth = 5f
            paint.pathEffect = DashPathEffect(floatArrayOf(dpLocal(9f), dpLocal(7f)), 0f)
            canvas.drawPath(selectedPath, paint)
            paint.pathEffect = null
        }
        canvas.restore()

        // Live polyline segment: visible before pressing Break/Finish.
        val polylineStart = currentLine.lastOrNull()
        val liveTarget = polylinePreview
        if (mode == Mode.POLYLINE && liveTarget != null) {
            // Cursor is rendered at the actual finger coordinates, independently
            // from any snapped world coordinate, preventing visual jumps.
            val fingerX = pointerX
            val fingerY = pointerY
            val targetScreen = PointF(cursorX(fingerX), cursorY(fingerY))
            val snapScreen = snapPreview?.let { screen(it) }
            val lineTargetScreen = snapScreen ?: targetScreen
            val startScreen = polylineStart?.let { screen(it) }
            paint.style = Paint.Style.STROKE
            paint.color = Color.rgb(255, 196, 55)
            paint.strokeWidth = 3.4f
            paint.pathEffect = null
            if (startScreen != null) {
                // CAD rubber-band: always visible, solid while the finger moves.
                canvas.drawLine(startScreen.x, startScreen.y, lineTargetScreen.x, lineTargetScreen.y, paint)
                val lineTarget = snapPreview ?: liveTarget
                val de = lineTarget.e - polylineStart!!.e
                val dn = lineTarget.n - polylineStart.n
                val length = hypot(de, dn)
                val angle = (Math.toDegrees(kotlin.math.atan2(dn, de)) + 360.0) % 360.0
                val midX = (startScreen.x + lineTargetScreen.x) / 2f
                val midY = (startScreen.y + lineTargetScreen.y) / 2f
                val label = "L ${fmt(length)} m   ∠ ${String.format(Locale.US, "%.2f", angle)}°"
                drawMapLabel(canvas, label, midX + 12f, midY - 16f)
            } else {
                drawMapLabel(canvas, "نقطه شروع را انتخاب کنید", targetScreen.x + 18f, targetScreen.y - 22f)
            }
            // Large, clear CAD cursor, offset from the fingertip by a fixed distance.
            // Its screen position changes only by the same delta as the finger.
            paint.color = Color.WHITE
            paint.strokeWidth = 3.2f
            canvas.drawCircle(targetScreen.x, targetScreen.y, dpLocal(19f), paint)
            canvas.drawCircle(targetScreen.x, targetScreen.y, dpLocal(5f), paint)
            canvas.drawLine(targetScreen.x - dpLocal(29f), targetScreen.y, targetScreen.x + dpLocal(29f), targetScreen.y, paint)
            canvas.drawLine(targetScreen.x, targetScreen.y - dpLocal(29f), targetScreen.x, targetScreen.y + dpLocal(29f), paint)
            // Small tether makes the fixed offset from the finger obvious.
            paint.color = Color.LTGRAY
            paint.strokeWidth = dpLocal(1.5f)
            canvas.drawLine(fingerX, fingerY - dpLocal(5f), targetScreen.x, targetScreen.y + dpLocal(22f), paint)
            canvas.drawCircle(fingerX, fingerY, dpLocal(3f), paint)
            // If snapping is active, show a separate larger cyan target at the true snap location.
            snapScreen?.let { sp ->
                paint.color = Color.rgb(65, 245, 205)
                paint.strokeWidth = 3f
                canvas.drawCircle(sp.x, sp.y, dpLocal(13f), paint)
                canvas.drawLine(sp.x-dpLocal(19f),sp.y,sp.x+dpLocal(19f),sp.y,paint)
                canvas.drawLine(sp.x,sp.y-dpLocal(19f),sp.x,sp.y+dpLocal(19f),paint)
            }
        }

        if (snapEnabled && mode != Mode.SELECT_GROUP && mode != Mode.ALIGN_PICK && mode != Mode.POLYLINE && snapPreview != null) {
            val p = screen(snapPreview!!)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2.8f
            paint.color = Color.rgb(65, 245, 205)
            when (snapKind) {
                "END", "NODE" -> canvas.drawRect(p.x-9f,p.y-9f,p.x+9f,p.y+9f,paint)
                "MID" -> {
                    val glyph=Path().apply { moveTo(p.x,p.y-11f); lineTo(p.x+11f,p.y); lineTo(p.x,p.y+11f); lineTo(p.x-11f,p.y); close() }
                    canvas.drawPath(glyph,paint)
                }
                "INT" -> {
                    canvas.drawCircle(p.x,p.y,11f,paint)
                    canvas.drawLine(p.x-15f,p.y-15f,p.x+15f,p.y+15f,paint)
                    canvas.drawLine(p.x-15f,p.y+15f,p.x+15f,p.y-15f,paint)
                }
                else -> canvas.drawCircle(p.x,p.y,10f,paint)
            }
            paint.strokeWidth = 1.5f
            canvas.drawLine(p.x-17f,p.y,p.x+17f,p.y,paint)
            canvas.drawLine(p.x,p.y-17f,p.x,p.y+17f,paint)
            paint.style = Paint.Style.FILL
            val snapLabel = when(snapKind) { "END" -> "انتهای خط"; "NODE" -> "نقطه"; "MID" -> "وسط خط"; "INT" -> "تقاطع"; "NEAR" -> "روی خط"; else -> "نزدیک‌ترین نقطه" }
            drawMapLabel(canvas,snapLabel,p.x+13f,p.y-15f)
        }
        if (mode == Mode.PASTE && pasteAnchor != null) {
            val target = world(pointerX, pointerY)
            val anchor = pasteAnchor!!
            val de = target.e-anchor.e; val dn = target.n-anchor.n
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2.2f
            paint.color = Color.rgb(80, 225, 180)
            pastePreviewLines.forEach { line ->
                if (line.isNotEmpty()) {
                    val path = Path()
                    line.forEachIndexed { i, v -> val p = screen(Vertex(v.e+de,v.n+dn,v.h)); if (i==0) path.moveTo(p.x,p.y) else path.lineTo(p.x,p.y) }
                    canvas.drawPath(path, paint)
                }
            }
            pastePreviewPoints.forEach { v -> val p=screen(Vertex(v.e+de,v.n+dn,v.h)); canvas.drawCircle(p.x,p.y,7f,paint) }
        }
        if (mode == Mode.ALIGN_PICK) {
            drawMapLabel(canvas, alignInstruction, dpLocal(12f), dpLocal(30f))
            val anchor = alignRubberAnchor?.let { screen(it) }
            val cursorY = pointerY - dpLocal(48f)
            snapPreview?.let { snap ->
                val sp = screen(snap)
                paint.style = Paint.Style.STROKE
                paint.color = Color.rgb(65, 245, 205)
                paint.strokeWidth = 3.2f
                canvas.drawCircle(sp.x, sp.y, dpLocal(15f), paint)
                canvas.drawLine(sp.x-dpLocal(20f), sp.y, sp.x+dpLocal(20f), sp.y, paint)
                canvas.drawLine(sp.x, sp.y-dpLocal(20f), sp.x, sp.y+dpLocal(20f), paint)
                paint.style = Paint.Style.FILL
                drawMapLabel(canvas, "SNAP", sp.x+dpLocal(16f), sp.y-dpLocal(16f))
            }
            if (anchor != null) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2.5f
            paint.color = Color.rgb(255, 220, 70)
            paint.pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
            canvas.drawLine(anchor.x, anchor.y, pointerX, cursorY, paint)
            paint.pathEffect = null
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3f
            canvas.drawCircle(pointerX, cursorY, dpLocal(13f), paint)
            canvas.drawLine(pointerX-dpLocal(19f),cursorY,pointerX+dpLocal(19f),cursorY,paint)
            canvas.drawLine(pointerX,cursorY-dpLocal(19f),pointerX,cursorY+dpLocal(19f),paint)
            paint.style = Paint.Style.FILL
            paint.color = Color.WHITE
            paint.textSize = dpLocal(25f)
            canvas.drawText("⌖", pointerX-dpLocal(9f), cursorY+dpLocal(8f), paint)
            }
        }

        if (boxSelecting || ((mode == Mode.SELECT_GROUP || mode == Mode.COLOR_SELECT || mode == Mode.COPY_SELECT) && moved)) {
            val left = min(boxStartX, boxEndX)
            val top = min(boxStartY, boxEndY)
            val right = max(boxStartX, boxEndX)
            val bottom = max(boxStartY, boxEndY)
            paint.style = Paint.Style.FILL
            paint.color = Color.argb(55, 35, 220, 130)
            canvas.drawRect(left, top, right, bottom, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2.5f
            paint.color = Color.rgb(55, 230, 150)
            canvas.drawRect(left, top, right, bottom, paint)
        }

        // DXF labels are annotations, never survey points; persist separately from measured POINT entities.
        dxfTextLabels.forEach { label ->
            val pt = screen(Vertex(label.e, label.n))
            if (pt.x < -200f || pt.x > width + 200f || pt.y < -200f || pt.y > height + 200f) return@forEach
            canvas.save()
            canvas.rotate(-label.rotation.toFloat(), pt.x, pt.y)
            paint.style = Paint.Style.FILL
            paint.color = label.color
            paint.textSize = (label.height.toFloat() * baseScale * zoom).coerceIn(8f, 90f)
            paint.typeface = Typeface.DEFAULT
            label.text.split('\n').forEachIndexed { index, line ->
                canvas.drawText(line, pt.x, pt.y + index * paint.textSize * 1.15f, paint)
            }
            canvas.restore()
        }
        // DXF POINT entities are visual markers only: render tiny dots without
        // allocating labels, text backgrounds, or heavyweight CAD point symbols.
        // During pinch, thin the marker pass further for a stable frame rate.
        paint.style = Paint.Style.FILL
        val pointRenderStride = if (fastZoomGesture) (surveyPoints.size / 5000).coerceAtLeast(1) else 1
        var renderedPointIndex = 0
        surveyPoints.forEach { point ->
            val currentPointIndex = renderedPointIndex++
            if (currentPointIndex % pointRenderStride != 0) return@forEach
            val e = point.e.toDoubleOrNull() ?: return@forEach
            val n = point.n.toDoubleOrNull() ?: return@forEach
            val pt = screen(Vertex(e, n))
            if (point.description.startsWith("DXF_TEXT\u001F")) {
                val fields = point.description.split('\u001F', limit = 4)
                val textValue = fields.getOrNull(3).orEmpty()
                val worldHeight = fields.getOrNull(1)?.toFloatOrNull() ?: 2.5f
                val rotation = fields.getOrNull(2)?.toFloatOrNull() ?: 0f
                if (textValue.isNotBlank()) {
                    canvas.save()
                    canvas.rotate(-rotation, pt.x, pt.y)
                    paint.style = Paint.Style.FILL
                    paint.color = point.color
                    paint.textSize = (worldHeight * baseScale * zoom).coerceIn(8f, 90f)
                    paint.typeface = Typeface.DEFAULT
                    textValue.split('\n').forEachIndexed { index, line ->
                        canvas.drawText(line, pt.x, pt.y + index * paint.textSize * 1.15f, paint)
                    }
                    canvas.restore()
                }
                return@forEach
            }
            // DXF imported POINTs are deliberately graphics-only on the canvas.
            // Their source XY remains unchanged; they are not expanded into labels.
            if (point.id.startsWith("DXF")) {
                paint.style = Paint.Style.FILL
                paint.color = point.color
                canvas.drawCircle(pt.x, pt.y, 2.0f, paint)
                return@forEach
            }
            // Dense point clouds use compact dots at overview scale. All original
            // points remain available for zoom, snap, selection and export.
            if (surveyPoints.size > 5000) {
                paint.style = Paint.Style.FILL
                paint.color = point.color
                canvas.drawCircle(pt.x, pt.y, 2.2f, paint)
                return@forEach
            }
            // نقشه‌نگار استاندارد نقطه: دایره مرکزی + علامت بعلاوه؛
            // موقعیت دقیق از مختصات شرقی/شمالی همین نقطه محاسبه می‌شود.
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2.5f
            paint.color = point.color
            canvas.drawCircle(pt.x, pt.y, 8f, paint)
            canvas.drawLine(pt.x - 13f, pt.y, pt.x + 13f, pt.y, paint)
            canvas.drawLine(pt.x, pt.y - 13f, pt.x, pt.y + 13f, paint)
            paint.style = Paint.Style.FILL
            paint.color = point.color
            canvas.drawCircle(pt.x, pt.y, 2.8f, paint)
            drawMapLabel(canvas, point.id, pt.x + 15f, pt.y - 12f)
            val ds = designSurface
            if (ds != null) {
                val dx = ds.end.e - ds.start.e
                val dy = ds.end.n - ds.start.n
                val den = dx * dx + dy * dy
                if (den > 1e-12) {
                    val t = ((e-ds.start.e)*dx + (n-ds.start.n)*dy) / den
                    val zDesign = ds.start.h + t*(ds.end.h-ds.start.h)
                    val diff = (zDesign-point.elev())*100.0
                    val label = if (diff >= 0.0) "FILL ${fmt(abs(diff))} cm" else "CUT ${fmt(abs(diff))} cm"
                    drawMapLabel(canvas, label, pt.x+12f, pt.y+24f)
                }
            }
        }

        // Persistent highlight shows exactly which point/vertex was last selected.
        selectedVertex?.let { picked ->
            val p = screen(picked)
            paint.style = Paint.Style.STROKE
            paint.color = Color.rgb(255, 235, 70)
            paint.strokeWidth = 3.5f
            canvas.drawCircle(p.x, p.y, 16f, paint)
            canvas.drawLine(p.x - 21f, p.y, p.x + 21f, p.y, paint)
            canvas.drawLine(p.x, p.y - 21f, p.x, p.y + 21f, paint)
            paint.style = Paint.Style.FILL
            drawMapLabel(canvas, selectedPointId?.let { "انتخاب شد: $it" } ?: "رأس انتخاب‌شده", p.x + 18f, p.y - 20f)
        }

        paint.color = currentLine.firstOrNull()?.color ?: Color.rgb(75, 220, 160)
        currentLine.forEach { v ->
            val pt = screen(v)
            canvas.drawCircle(pt.x, pt.y, 5f, paint)
        }
    }

    private fun dpLocal(v: Float): Float = v * resources.displayMetrics.density

    private fun pointInsideRect(p: PointF, left: Float, top: Float, right: Float, bottom: Float): Boolean =
        p.x >= left && p.x <= right && p.y >= top && p.y <= bottom

    private fun segmentIntersectsRect(a: PointF, b: PointF, left: Float, top: Float, right: Float, bottom: Float): Boolean {
        if (pointInsideRect(a, left, top, right, bottom) || pointInsideRect(b, left, top, right, bottom)) return true
        fun orient(p1: PointF, p2: PointF, p3: PointF): Double =
            (p2.x - p1.x).toDouble() * (p3.y - p1.y) - (p2.y - p1.y).toDouble() * (p3.x - p1.x)
        fun intersects(p1: PointF, p2: PointF, p3: PointF, p4: PointF): Boolean {
            val o1 = orient(p1, p2, p3)
            val o2 = orient(p1, p2, p4)
            val o3 = orient(p3, p4, p1)
            val o4 = orient(p3, p4, p2)
            return (o1 == 0.0 || o2 == 0.0 || (o1 > 0) != (o2 > 0)) &&
                   (o3 == 0.0 || o4 == 0.0 || (o3 > 0) != (o4 > 0))
        }
        val tl = PointF(left, top)
        val tr = PointF(right, top)
        val br = PointF(right, bottom)
        val bl = PointF(left, bottom)
        return intersects(a, b, tl, tr) || intersects(a, b, tr, br) ||
            intersects(a, b, br, bl) || intersects(a, b, bl, tl)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pointerX = event.x
                pointerY = event.y
                lastX = event.x
                lastY = event.y
                boxStartX = event.x
                boxStartY = event.y
                boxEndX = event.x
                boxEndY = event.y
                downTime = System.currentTimeMillis()
                moved = false
                longPressTriggered = false
                multiTouchGesture = false
                longPressRunnable?.let { longPressHandler.removeCallbacks(it) }
                if (mode == Mode.POINTS) {
                    val startX = event.x
                    val startY = event.y
                    val pending = Runnable {
                        if (mode == Mode.POINTS && !moved && !multiTouchGesture) {
                            longPressTriggered = true
                            boxSelecting = true
                            boxEndX = startX
                            boxEndY = startY
                            invalidate()
                        }
                    }
                    longPressRunnable = pending
                    longPressHandler.postDelayed(pending, 2000L)
                }
                if (mode == Mode.ALIGN_PICK) {
                    snapPreview = if (snapEnabled) findSnapVertex(event.x, event.y - dpLocal(48f)) else null
                    invalidate()
                }
                if (mode == Mode.POLYLINE) {
                    // Show the cursor immediately on entering a drawing gesture.
                    val cx = cursorX(event.x); val cy = cursorY(event.y)
                    snapPreview = if (snapEnabled) findSnapVertex(cx, cy) else null
                    polylinePreview = snapPreview ?: world(cx, cy)
                    invalidate()
                }
                boxSelecting = mode == Mode.SELECT_GROUP || mode == Mode.COLOR_SELECT || mode == Mode.COPY_SELECT || mode == Mode.DELETE_SELECT
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                longPressRunnable?.let { longPressHandler.removeCallbacks(it) }
                longPressRunnable = null
                multiTouchGesture = true
                moved = true
                boxSelecting = false
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                multiTouchGesture = true
                moved = true
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                pointerX = event.x
                pointerY = event.y
                if (event.pointerCount >= 2 || multiTouchGesture) {
                    moved = true
                    postInvalidateOnAnimation()
                    return true
                }
                val cx = cursorX(event.x)
                val cy = when (mode) { Mode.POLYLINE -> cursorY(event.y); Mode.ALIGN_PICK -> event.y - dpLocal(48f); else -> event.y }
                val needsSnapPreview = mode == Mode.POLYLINE || mode == Mode.ALIGN_PICK || mode == Mode.FREE
                snapPreview = if (snapEnabled && needsSnapPreview) findSnapVertex(cx, cy) else null
                if (!snapEnabled || !needsSnapPreview) snapKind = ""
                if (mode == Mode.POLYLINE) {
                    // Fixed finger-to-cursor offset: cursor follows every finger movement
                    // one-for-one; snapping is accepted only inside the small capture radius.
                    polylinePreview = snapPreview ?: world(cx, cy)
                    invalidate()
                }
                if (mode == Mode.ALIGN_PICK || mode == Mode.PASTE || mode == Mode.POLYLINE || snapPreview != null) invalidate()
                if (event.pointerCount == 1 && !scaleDetector.isInProgress) {
                    val dx = event.x - lastX
                    val dy = event.y - lastY
                    if (abs(event.x - boxStartX) > touchSlop || abs(event.y - boxStartY) > touchSlop) moved = true
                    if (longPressTriggered) {
                        boxEndX = event.x
                        boxEndY = event.y
                        boxSelecting = true
                        postInvalidateOnAnimation()
                    } else if (mode == Mode.SELECT_GROUP || mode == Mode.COLOR_SELECT || mode == Mode.COPY_SELECT || mode == Mode.DELETE_SELECT) {
                        boxEndX = event.x; boxEndY = event.y
                        boxSelecting = true
                        invalidate()
                    } else if (mode == Mode.POINTS && moved) {
                        panX += dx; panY += dy
                        invalidate()
                    } else if (mode == Mode.ALIGN_PICK || mode == Mode.PASTE || mode == Mode.MOVE_GROUP) invalidate()
                    lastX = event.x
                    lastY = event.y
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                longPressRunnable?.let { longPressHandler.removeCallbacks(it) }
                longPressRunnable = null
                pointerX = event.x
                pointerY = event.y
                fastZoomGesture = false
                if (multiTouchGesture) {
                    multiTouchGesture = false
                    longPressTriggered = false
                    boxSelecting = false
                    snapPreview = null
                    snapKind = ""
                    postInvalidateOnAnimation()
                    return true
                }
                // Re-evaluate at the actual release coordinate, not the last MOVE event.
                val releaseX = cursorX(event.x)
                val releaseY = if (mode == Mode.POLYLINE) cursorY(event.y) else event.y
                snapPreview = if (snapEnabled) findSnapVertex(releaseX, releaseY) else null
                if (longPressTriggered || mode == Mode.SELECT_GROUP || mode == Mode.COLOR_SELECT || mode == Mode.COPY_SELECT || mode == Mode.DELETE_SELECT) {
                    boxEndX = event.x
                    boxEndY = event.y
                    val left = min(boxStartX, boxEndX)
                    val right = max(boxStartX, boxEndX)
                    val top = min(boxStartY, boxEndY)
                    val bottom = max(boxStartY, boxEndY)
                    val selectedPoints = surveyPoints.mapIndexedNotNull { index, p ->
                        val e = p.e.toDoubleOrNull() ?: return@mapIndexedNotNull null
                        val n = p.n.toDoubleOrNull() ?: return@mapIndexedNotNull null
                        if (pointInsideRect(screen(Vertex(e, n)), left, top, right, bottom)) index else null
                    }.toMutableSet()
                    // Select the whole polyline when any vertex or segment touches the box.
                    fun lineTouchesBox(line: List<Vertex>): Boolean {
                        if (line.isEmpty()) return false
                        if (line.any { pointInsideRect(screen(it), left, top, right, bottom) }) return true
                        return (0 until line.size - 1).any { i ->
                            segmentIntersectsRect(screen(line[i]), screen(line[i + 1]), left, top, right, bottom)
                        }
                    }
                    val selectedLines = finishedLines.mapIndexedNotNull { index, line ->
                        if (lineTouchesBox(line)) index else null
                    }.toSet()
                    val includeActive = lineTouchesBox(currentLine)
                    fun curveTouchesBox(curve: DxfCurveEntity): Boolean {
                        var previous: PointF? = null
                        for (step in 0..48) {
                            val angle = curve.startAngle + (curve.endAngle - curve.startAngle) * step / 48.0
                            val e = curve.centerE + curve.axisUE * cos(angle) + curve.axisVE * sin(angle)
                            val n = curve.centerN + curve.axisUN * cos(angle) + curve.axisVN * sin(angle)
                            val current = screen(Vertex(e, n))
                            if (pointInsideRect(current, left, top, right, bottom)) return true
                            val prior = previous
                            if (prior != null && segmentIntersectsRect(prior, current, left, top, right, bottom)) return true
                            previous = current
                        }
                        return false
                    }
                    val selectedCurves = dxfCurves.mapIndexedNotNull { index, curve ->
                        if (curveTouchesBox(curve)) index else null
                    }.toSet()
                    val selectedTextLabels = dxfTextLabels.mapIndexedNotNull { index, label ->
                        if (pointInsideRect(screen(Vertex(label.e, label.n)), left, top, right, bottom)) index else null
                    }.toSet()

                    // When a polyline is selected, include every surveyed point
                    // that is one of its vertices, not only vertices inside the box.
                    val selectedLineVertices = selectedLines.flatMap { finishedLines[it] } +
                        if (includeActive) currentLine.toList() else emptyList()
                    selectedLineVertices.forEach { vertex ->
                        surveyPoints.forEachIndexed { index, point ->
                            val e = point.e.toDoubleOrNull() ?: return@forEachIndexed
                            val n = point.n.toDoubleOrNull() ?: return@forEachIndexed
                            if (abs(e - vertex.e) <= 0.001 && abs(n - vertex.n) <= 0.001) {
                                selectedPoints.add(index)
                            }
                        }
                    }
                    boxSelecting = false
                    val wasColorSelection = mode == Mode.COLOR_SELECT
                    val wasLongPressSelection = longPressTriggered
                    longPressTriggered = false
                    postInvalidateOnAnimation()
                    val selection = AlignGroupSelection(selectedPoints, selectedLines, includeActive, selectedCurves, selectedTextLabels)
                    highlightedLineIndices = selectedLines
                    if (wasLongPressSelection || mode == Mode.DELETE_SELECT) onQuickSelection?.invoke(selection)
                    else if (wasColorSelection) onColorGroupBoxSelected?.invoke(selection)
                    else onGroupBoxSelected?.invoke(selection)
                } else if (mode == Mode.PASTE) handleTap(event.x, event.y - dpLocal(48f))
                else if (mode == Mode.MOVE_GROUP) {
                    val dx = event.x - boxStartX
                    val dy = event.y - boxStartY
                    onMoveGroup?.invoke((dx / (baseScale * zoom)).toDouble(), (-dy / (baseScale * zoom)).toDouble())
                } else if (mode == Mode.ALIGN_PICK) {
                    // First contact only establishes cursor control. Never auto-pick on entry.
                    if (!alignCursorInitialized) {
                        alignCursorInitialized = true
                    } else {
                        handleTap(event.x, event.y - dpLocal(48f))
                    }
                } else if (mode == Mode.POLYLINE && !scaleDetector.isInProgress) {
                    // Commit exactly at the offset CAD cursor, not at the fingertip.
                    handleTap(releaseX, releaseY)
                } else if (!moved && !scaleDetector.isInProgress) {
                    handleTap(event.x, event.y)
                }
                snapPreview = null
                snapKind = ""
                polylinePreview = null
                invalidate()
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                longPressRunnable?.let { longPressHandler.removeCallbacks(it) }
                longPressRunnable = null
                longPressTriggered = false
                multiTouchGesture = false
                fastZoomGesture = false
                boxSelecting = false
                snapPreview = null
                snapKind = ""
                postInvalidateOnAnimation()
                return true
            }
        }
        return true
    }

    private fun findSnapVertex(x: Float, y: Float): Vertex? {
        // Snap is evaluated while the cursor moves. Keep the work proportional
        // to the visible neighbourhood, not to every possible segment pair.
        data class Candidate(val vertex: Vertex, val kind: String)
        data class Segment(val a: Vertex, val b: Vertex, val pa: PointF, val pb: PointF)
        val candidates = ArrayList<Candidate>()
        val radius = dpLocal(42f)
        val cursorWorld = world(x, y)

        // Only actual DXF POINT entities and surveyed points appear here.
        // LINE/POLYLINE vertices are never converted into synthetic point records.
        surveyPoints.forEach { point ->
            val e = point.e.toDoubleOrNull() ?: return@forEach
            val n = point.n.toDoubleOrNull() ?: return@forEach
            val v = Vertex(e, n, point.elev())
            val p = screen(v)
            if (abs(p.x - x) <= radius && abs(p.y - y) <= radius) {
                candidates.add(Candidate(v, "NODE"))
            }
        }

        val nearbySegments = ArrayList<Segment>()
        for (line in finishedLines) {
            if (line.isEmpty()) continue
            for (i in line.indices) {
                val v = line[i]
                val p = screen(v)
                if (abs(p.x - x) <= radius && abs(p.y - y) <= radius) {
                    candidates.add(Candidate(v, "END"))
                }
                if (i == 0) continue
                val a = line[i - 1]
                val b = v
                val pa = screen(a)
                val pb = p
                val minX = min(pa.x, pb.x); val maxX = max(pa.x, pb.x)
                val minY = min(pa.y, pb.y); val maxY = max(pa.y, pb.y)
                if (maxX < x-radius || minX > x+radius || maxY < y-radius || minY > y+radius) continue
                nearbySegments.add(Segment(a, b, pa, pb))

                val dx = b.e-a.e; val dy = b.n-a.n
                val len2 = dx*dx+dy*dy
                if (len2 > 1e-18) {
                    val t = (((cursorWorld.e-a.e)*dx+(cursorWorld.n-a.n)*dy)/len2).coerceIn(0.0,1.0)
                    val nearest = Vertex(a.e+t*dx, a.n+t*dy, a.h+t*(b.h-a.h))
                    val np = screen(nearest)
                    if (hypot(np.x-x,np.y-y) <= radius) candidates.add(Candidate(nearest,"NEAR"))
                    val mid = Vertex((a.e+b.e)/2.0,(a.n+b.n)/2.0,(a.h+b.h)/2.0)
                    val mp = screen(mid)
                    if (hypot(mp.x-x,mp.y-y) <= radius) candidates.add(Candidate(mid,"MID"))
                }
            }
        }
        // Include the in-progress line without copying all line lists.
        for (i in currentLine.indices) {
            val v = currentLine[i]
            val p = screen(v)
            if (abs(p.x-x)<=radius && abs(p.y-y)<=radius) candidates.add(Candidate(v,"END"))
            if (i==0) continue
            val a=currentLine[i-1]; val b=v
            val pa=screen(a); val pb=p
            if (max(pa.x,pb.x)<x-radius || min(pa.x,pb.x)>x+radius ||
                max(pa.y,pb.y)<y-radius || min(pa.y,pb.y)>y+radius) continue
            nearbySegments.add(Segment(a,b,pa,pb))
            val dx=b.e-a.e; val dy=b.n-a.n; val len2=dx*dx+dy*dy
            if (len2>1e-18) {
                val t=(((cursorWorld.e-a.e)*dx+(cursorWorld.n-a.n)*dy)/len2).coerceIn(0.0,1.0)
                val nearest=Vertex(a.e+t*dx,a.n+t*dy,a.h+t*(b.h-a.h))
                val np=screen(nearest)
                if(hypot(np.x-x,np.y-y)<=radius) candidates.add(Candidate(nearest,"NEAR"))
                val mid=Vertex((a.e+b.e)/2.0,(a.n+b.n)/2.0,(a.h+b.h)/2.0)
                val mp=screen(mid)
                if(hypot(mp.x-x,mp.y-y)<=radius) candidates.add(Candidate(mid,"MID"))
            }
        }

        fun intersection(a: Vertex,b: Vertex,c: Vertex,d: Vertex): Vertex? {
            val rx=b.e-a.e; val ry=b.n-a.n; val sx=d.e-c.e; val sy=d.n-c.n
            val den=rx*sy-ry*sx
            if(abs(den)<1e-10) return null
            val t=((c.e-a.e)*sy-(c.n-a.n)*sx)/den
            val u=((c.e-a.e)*ry-(c.n-a.n)*rx)/den
            if(t !in 0.0..1.0 || u !in 0.0..1.0) return null
            return Vertex(a.e+t*rx,a.n+t*ry,a.h+t*(b.h-a.h))
        }
        // Intersections are checked only between segments whose screen-space
        // bounds overlap the cursor's snap window (not all N² segment pairs).
        for (i in nearbySegments.indices) for (j in i+1 until nearbySegments.size) {
            val a=nearbySegments[i]; val b=nearbySegments[j]
            if (max(min(a.pa.x,a.pb.x),min(b.pa.x,b.pb.x)) > min(max(a.pa.x,a.pb.x),max(b.pa.x,b.pb.x)) ||
                max(min(a.pa.y,a.pb.y),min(b.pa.y,b.pb.y)) > min(max(a.pa.y,a.pb.y),max(b.pa.y,b.pb.y))) continue
            intersection(a.a,a.b,b.a,b.b)?.let { v ->
                val p=screen(v)
                if(hypot(p.x-x,p.y-y)<=radius) candidates.add(Candidate(v,"INT"))
            }
        }
        val best=candidates.mapNotNull { candidate ->
            val p=screen(candidate.vertex)
            val d=hypot(p.x-x,p.y-y)
            if(d<=radius) Triple(candidate.vertex,d,candidate.kind) else null
        }.minByOrNull { it.second }
        snapKind=best?.third ?: ""
        return best?.first
    }

    private fun handleTap(x: Float, y: Float) {
        // Snap to the nearest surveyed point within 36 screen pixels.
        val snappedVertex = if (snapEnabled) findSnapVertex(x, y) else null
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
            Mode.POLYLINE -> {
                // In polyline mode, accept only the explicit snap resolver result.
                // Never use the wider generic tap radius here: that caused cursor jumps
                // to unrelated DXF points when the user was aiming elsewhere.
                val picked = snappedVertex ?: world(x, y)
                selectedVertex = picked
                selectedPointId = surveyPoints.firstOrNull { p ->
                    val e = p.e.toDoubleOrNull() ?: return@firstOrNull false
                    val n = p.n.toDoubleOrNull() ?: return@firstOrNull false
                    abs(e - picked.e) <= 0.001 && abs(n - picked.n) <= 0.001
                }?.id
                onPolylineTap?.invoke(picked)
                invalidate()
            }
            Mode.SELECT_GROUP, Mode.COLOR_SELECT, Mode.COPY_SELECT, Mode.DELETE_SELECT, Mode.MOVE_GROUP -> Unit
            Mode.PASTE -> onPasteTap?.invoke(world(x, y))
            Mode.ALIGN_PICK -> {
                // ALIGN confirms only a real snap target. No wide-radius nearest-point fallback.
                val picked = if (snapEnabled) findSnapVertex(x, y) else null
                if (picked != null) {
                    selectedVertex = picked
                    selectedPointId = surveyPoints.firstOrNull { p ->
                        abs(p.east() - picked.e) <= 0.001 && abs(p.north() - picked.n) <= 0.001
                    }?.id
                    onAlignPointTap?.invoke(picked)
                    invalidate()
                }
            }
            Mode.FREE -> {
                if (snappedVertex != null) {
                    onFreeTap?.invoke(snappedVertex)
                } else if (snapped != null) {
                    onFreeTap?.invoke(Vertex(snapped.east(), snapped.north(), snapped.elev()))
                } else {
                    onFreeTap?.invoke(world(x, y))
                }
            }
            Mode.DELETE_POINT -> {
                val point = snapped ?: surveyPoints.mapNotNull { p ->
                    val e = p.e.toDoubleOrNull() ?: return@mapNotNull null
                    val n = p.n.toDoubleOrNull() ?: return@mapNotNull null
                    val pt = screen(Vertex(e, n))
                    val d = hypot(pt.x - x, pt.y - y)
                    if (d <= 48f) p to d else null
                }.minByOrNull { it.second }?.first
                point?.let { onPointTap?.invoke(it) }
            }
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}