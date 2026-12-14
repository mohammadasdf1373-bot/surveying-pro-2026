package com.surveyingpro

import android.app.Activity
import android.app.AlertDialog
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
import java.io.File
import android.view.*
import android.widget.*
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import java.util.Locale
import java.util.HashSet
import kotlin.concurrent.thread
import java.util.concurrent.Executors
import kotlin.math.*
import org.json.JSONArray
import org.json.JSONObject
import com.surveyingpro.cad.DxfStreamReader
import com.surveyingpro.cad.HatchPatternEngine
import com.surveyingpro.cad.CadEntity
import com.surveyingpro.cad.GeometryStore
import com.surveyingpro.cad.WorldRect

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

data class Vertex(val e: Double, val n: Double, val h: Double = 0.0, val color: Int = Color.rgb(52, 164, 255), val layer: String = "0")

data class DxfText(val text: String, val e: Double, val n: Double, val z: Double, val height: Double, val rotation: Double = 0.0, val widthFactor: Double = 1.0, val horizontalAlign: Int = 0, val verticalAlign: Int = 0, val color: Int = Color.WHITE, val layer: String = "0")
data class HatchRegion(val boundary: List<Vertex>, val angle: Double, val spacing: Double, val color: Int = Color.rgb(190, 150, 235), val layer: String = "0", val loops: List<List<Vertex>> = listOf(boundary), val solid: Boolean = false)

data class AlignGroupSelection(
    val pointIndices: Set<Int>,
    val lineIndices: Set<Int>,
    val includesActiveLine: Boolean,
    val cadEntityIndices: Set<Int> = emptySet()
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

data class DrawingViewportState(val centerE: Double, val centerN: Double, val baseScale: Float, val zoom: Float, val panX: Float, val panY: Float)

data class DrawingDocument(
    val id: String,
    var name: String,
    val points: MutableList<SurveyPoint> = mutableListOf(),
    val lines: MutableList<MutableList<Vertex>> = mutableListOf(),
    val activeLine: MutableList<Vertex> = mutableListOf(),
    var surface: DesignSurface? = null,
    val texts: MutableList<DxfText> = mutableListOf(),
    val hatches: MutableList<HatchRegion> = mutableListOf(),
    val cadEntities: MutableList<CadEntity> = mutableListOf(),
    var viewport: DrawingViewportState? = null,
    val layerVisibility: MutableMap<String, Boolean> = mutableMapOf(),
    var isOpen: Boolean = true
)

/**
 * The single in-memory drawing model consumed by the production PlotView.
 * Survey observations, imported CAD geometry, annotations and design surface
 * are published as one atomic snapshot. Lists are retained by reference to
 * avoid duplicating large drawings during UI refresh.
 */
class UnifiedDrawingEngine {
    data class Snapshot(
        val points: List<SurveyPoint>,
        val lines: List<List<Vertex>>,
        val activeLine: List<Vertex>,
        val surface: DesignSurface?,
        val texts: List<DxfText>,
        val hatches: List<HatchRegion>,
        val revision: Long
    )

    @Volatile
    private var current = Snapshot(emptyList(), emptyList(), emptyList(), null, emptyList(), emptyList(), 0L)

    fun publish(
        points: List<SurveyPoint>,
        lines: List<List<Vertex>>,
        activeLine: List<Vertex>,
        surface: DesignSurface?,
        texts: List<DxfText>,
        hatches: List<HatchRegion>
    ): Snapshot {
        val next = Snapshot(points, lines, activeLine, surface, texts, hatches, current.revision + 1L)
        current = next
        return next
    }

    fun snapshot(): Snapshot = current
}

class MainActivity : Activity() {

    private lateinit var usb: UsbManager
    private var usbReceiverRegistered = false
    private lateinit var usbDataReceiver: android.content.BroadcastReceiver
    private lateinit var toolsPanel: LinearLayout
    private lateinit var drawingTabsRow: LinearLayout

    private val points = mutableListOf<SurveyPoint>()
    private val drawings = mutableListOf<DrawingDocument>()
    private var activeDrawingId: String = ""
    private var loadingDrawing = false
    private val lines = mutableListOf<MutableList<Vertex>>()
    // Selected points and complete polylines that move together during ALIGN.
    private val alignmentGroupIndices = mutableSetOf<Int>()
    private val alignmentGroupLineIndices = mutableSetOf<Int>()
    private val alignmentGroupCadEntityIndices = mutableSetOf<Int>()
    private var alignmentGroupIncludesActiveLine = false
    // Separate storage: changing colors must never replace the ALIGN selection.
    private val colorGroupPointIndices = mutableSetOf<Int>()
    private val colorGroupLineIndices = mutableSetOf<Int>()
    private var colorGroupIncludesActiveLine = false
    private val alignPicked = mutableListOf<Vertex>()
    private var clipboardPoints: List<SurveyPoint> = emptyList()
    private var clipboardLines: List<List<Vertex>> = emptyList()
    private var clipboardCadEntities: List<CadEntity> = emptyList()
    private var clipboardAnchor: Vertex? = null
    private var activeLine = mutableListOf<Vertex>()
    private val buffer = StringBuilder()
    private val pendingGsiRecord = StringBuilder()
    // Serialize large drawing snapshots away from the UI thread, in order.
    private val persistenceExecutor = Executors.newSingleThreadExecutor()

    // سطح طراحی: محور بین دو نقطه سه‌بعدی؛ تراز در عرض ثابت است.
    private var designSurface: DesignSurface? = null
    private val dxfTexts = mutableListOf<DxfText>()
    private val dxfHatches = mutableListOf<HatchRegion>()
    private var surfaceControlActive = false

    private lateinit var status: TextView
    private lateinit var pointList: TextView
    private lateinit var coordinateReadout: TextView
    private lateinit var coordinatePanel: FrameLayout
    private lateinit var plot: PlotView
    private lateinit var mapContainer: FrameLayout
    private lateinit var snapOverlay: View
    private lateinit var polylineLengthPanel: LinearLayout
    private lateinit var polylineLengthText: TextView
    private lateinit var boundaryCancelButton: Button
    private lateinit var boundaryUndoButton: Button
    private lateinit var boundaryInfoPanel: TextView
    private var splitReviewPanel: View? = null

    private enum class DrawMode { POINTS, FREE }
    private var drawMode = DrawMode.POINTS
    // Live measurements are connected automatically until Finish Line is pressed.
    private var autoLineEnabled = true
    private var snapEnabled = false
    private val action = "com.surveyingpro.USB_PERMISSION"

    companion object {
        private const val PICK_GSI = 1001
        private const val SAVE_CSV = 1002
        private const val SAVE_DXF = 1003
        private const val PICK_DXF = 1004
        private const val GPS_PERMISSION = 1005
        private const val DXF_IMPORT_BATCH_SIZE = 2048
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Qt requires QCoreApplication to be created on Android's main thread.
        // DXF parsing itself remains on the background import worker.
        if (QcadNative.isAvailable()) {
            try { QcadNative.initializeNative() } catch (_: Throwable) { /* legacy importer remains available */ }
        }
        usb = getSystemService(USB_SERVICE) as UsbManager

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(10, 10, 10, 10)
            setBackgroundColor(Color.rgb(10, 16, 29))
        }

        val header = TextView(this).apply {
            text = "SURVEYING PRO  |  نقشه‌برداری + CAD"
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

        val tabsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            setPadding(0, dp(4), 0, dp(2))
        }
        drawingTabsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tabsScroll.addView(drawingTabsRow)
        root.addView(tabsScroll, LinearLayout.LayoutParams(-1, dp(46)))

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
                text = if (title == "آفست") "آفست" else "ابزارهای $title"
                setTextColor(Color.rgb(0, 210, 190))
                textSize = 11f
                setPadding(dp(5), dp(1), dp(5), dp(3))
            }
            toolsPanel.addView(heading)
            val actionScroll = HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                clipToPadding = false
            }
            val actionRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            actions.forEach { item ->
                actionRow.addView(Button(this).apply {
                    text = item.first
                    textSize = 11f
                    isAllCaps = false
                    minHeight = dp(40)
                    setTextColor(Color.WHITE)
                    backgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(34, 91, 126))
                    setOnClickListener { item.second.invoke() }
                }, LinearLayout.LayoutParams(dp(116), dp(42)).apply {
                    setMargins(dp(3), dp(1), dp(3), dp(1))
                })
            }
            actionScroll.addView(actionRow)
            toolsPanel.addView(actionScroll, LinearLayout.LayoutParams(-1, dp(44)))
        }
        fun category(title: String, color: Int, actions: List<Pair<String, () -> Unit>>) {
            categoryRow.addView(Button(this).apply {
                text = title
                textSize = 11f
                isAllCaps = false
                minHeight = dp(48)
                setTextColor(Color.WHITE)
                backgroundTintList = android.content.res.ColorStateList.valueOf(color)
                setOnClickListener { toolGroup(title, actions) }
            }, LinearLayout.LayoutParams(dp(82), dp(50)).apply {
                setMargins(dp(3), 0, dp(3), 0)
            })
        }

        category("CAD و نقشه", Color.rgb(35, 115, 145), listOf(
            "ورود فایل DXF" to { openDxf() },
            "آزمایش DXF جدید (dxflib)" to { startActivity(Intent(this, DxflibTestActivity::class.java)) },
            "مدیریت لایه‌های نقشه" to { showCadLayerManager() },
            "نمایش کامل نقشه" to {
                plot.fitToDataPublic()
                status.text = "نمای کامل نقشه مشترک نمایش داده شد."
            }
        ))
        category("آفست", Color.rgb(18, 132, 122), listOf(
            "آفست اختیاری" to { startCruiseSelectedOffset() },
            "آفست" to { startCruiseRouteOffset() }
        ))
        category("تفکیک", Color.rgb(24, 132, 92), listOf(
            "تفکیک زمین" to { startSplitCommand() },
            "تفکیک هوشمند قطعات" to { startSmartParcelLayout() },
            "پارسل‌بندی" to { startParcelBanding() },
            "انتخاب باندری" to { startBoundarySelection() },
            "باندری اتوماتیک" to { startAutoBoundary() }
        ))
        category("ALIGN", Color.rgb(116, 83, 150), listOf(
            "انتخاب گروه با کادر" to {
                plot.mode = PlotView.Mode.SELECT_GROUP
                status.text = "کادر سبز را دور نقاط و پلی‌لاین‌های موردنظر بکش."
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

        // CAD tools operate on the same production PlotView as survey tools.
        // There is deliberately no separate CAD demo canvas or duplicate document.
        category("فایل", Color.rgb(133, 91, 42), listOf(
            "مدیریت فونت‌ها" to { startActivity(Intent(this, FontManagerActivity::class.java)) },
            "Paste" to { startPaste(false) },
            "Paste to Original Coordinates" to { startPaste(true) },
            "نمایش طول قطعات" to {
                plot.showSegmentLengths = !plot.showSegmentLengths
                plot.invalidate()
                status.text = if (plot.showSegmentLengths) "نمایش طول هر قطعه فعال شد." else "نمایش طول قطعات غیرفعال شد؛ برای نقشه خلوت‌تر."
            },
            "باز کردن GSI" to { openGsi() },
            "ورود DXF" to { openDxf() },
            "خروجی DXF" to { requestDxf() },
            "خروجی CSV" to { requestCsv() },
            "نقشه جدید" to { newDrawing() },
            "مدیریت نقشه‌ها" to { showDrawingManager() },
            "فعال‌سازی GPS گوشی" to { openGpsMap() },
            "غیرفعال‌سازی GPS گوشی" to { stopGpsTracking() }
        ))
        category("نقاط", Color.rgb(26, 116, 132), listOf(
            "کروزر مختصات" to {
                coordinatePanel.visibility = View.VISIBLE
                snapEnabled = true
                plot.snapEnabled = true
                plot.mode = PlotView.Mode.CURSOR
                status.text = "کروزر فعال است؛ برای بستن آن ضربدر کنار مختصات را بزن."
            },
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
                polylineLengthPanel.visibility = View.VISIBLE
                updatePolylineLengthPanel()
                status.text = "ترسیم پلی‌لاین فعال است؛ برای ثبت و پایان، تیک سبز را بزن و برای لغو، ضربدر را."
            },
            "قطع ترسیم خودکار" to {
                autoLineEnabled = false
                status.text = "ترسیم خودکار متوقف شد؛ خط ناتمام و تمام رأس‌های آن حفظ شدند."
            },
            "بستن محدوده" to { closeLine() },
            "Undo" to { undo() },
            "پاک‌کردن خطوط" to {
                lines.clear()
                activeLine.clear()
                plot.setData(points, lines, activeLine, designSurface)
                status.text = "خطوط پاک شدند؛ نقاط حفظ شدند."
            }
        ))
        category("لایه‌ها", Color.rgb(82, 104, 126), listOf(
            "مدیریت لایه‌ها" to { showCadLayers() }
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

        plot = PlotView(this)
        plot.snapEnabled = snapEnabled
        plot.onPasteTap = { target -> pasteClipboardAt(target) }
        plot.onAlignPointTap = { vertex -> handleAlignPointPicked(vertex) }
        plot.onMovePointTap = { vertex -> handleMovePointPicked(vertex) }
        plot.onSplitBoundarySelected = { boundary -> onSplitBoundaryChosen(boundary) }
        plot.onBoundaryAreaSelected = { boundary ->
            boundaryCancelButton.visibility = View.GONE
            boundaryUndoButton.visibility = View.GONE
            boundaryInfoPanel.text = "باندری"
            boundaryInfoPanel.visibility = View.VISIBLE
            plot.snapEnabled = snapEnabled
            onSplitBoundaryChosen(boundary)
        }
        plot.onBoundaryTraceClosed = { measurements ->
            status.text = "مرز بسته شد؛ اکنون داخل محدوده موردنظر را لمس کن."
            boundaryCancelButton.visibility = View.VISIBLE
            boundaryUndoButton.visibility = View.GONE
            boundaryInfoPanel.text = measurements
            boundaryInfoPanel.visibility = View.VISIBLE
            plot.snapEnabled = true
        }
        plot.onBoundaryTraceCancelled = {
            boundaryCancelButton.visibility = View.GONE
            boundaryInfoPanel.text = "باندری"
            boundaryInfoPanel.visibility = View.VISIBLE
            plot.snapEnabled = snapEnabled
            status.text = "عملیات انتخاب باندری لغو شد؛ نقشه اصلی بدون تغییر ماند."
        }
        plot.onBoundaryTraceMessage = { message -> status.text = message }
        plot.onAutoBoundaryResult = { message ->
            status.text = message
            boundaryInfoPanel.text = message
            boundaryInfoPanel.visibility = View.VISIBLE
            boundaryCancelButton.visibility = View.GONE
            boundaryUndoButton.visibility = View.GONE
        }
        // Parcel picking reuses the automatic closed-boundary detector:
        // a single tap inside a parcel resolves the smallest enclosing ring.
        plot.onAutoBoundarySelected = { ring ->
            boundaryInfoPanel.text = "پارسل شناسایی شد؛ مساحت " + String.format(Locale.US, "%.2f", SplitGeometry.area(ring)) + " مترمربع"
            boundaryInfoPanel.visibility = View.VISIBLE
            onSplitBoundaryChosen(ring + ring.first())
        }
        plot.onSplitPointTap = { vertex -> onSplitPointChosen(vertex) }
        plot.onSplitBaselineCompleted = { path -> onSmartBaselineCompleted(path) }
        plot.onSplitBaselineMessage = { message -> status.text = message }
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
            alignmentGroupCadEntityIndices.clear()
            alignmentGroupCadEntityIndices.addAll(selection.cadEntityIndices)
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
        plot.onCruiseTap = { vertex -> handleCruiseTap(vertex) }
        plot.onCruiseMove = { vertex -> updateCruisePreview(vertex) }
        mapContainer = FrameLayout(this)
        mapContainer.addView(plot, FrameLayout.LayoutParams(-1, -1))
        // Keep the live snap glyph in a sibling overlay. Android Magnifier
        // samples PlotView only, so the glyph is never enlarged inside the loupe.
        snapOverlay = object : View(this) {
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                plot.drawSnapOverlay(canvas)
            }
        }.apply {
            isClickable = false
            isFocusable = false
            setWillNotDraw(false)
        }
        plot.onSnapOverlayInvalidated = { snapOverlay.invalidate() }
        mapContainer.addView(snapOverlay, FrameLayout.LayoutParams(-1, -1))

        // Compact live polyline measurement overlay; the close control finishes and saves the line.
        polylineLengthPanel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(5), dp(5), dp(5))
            background = GradientDrawable().apply {
                setColor(Color.rgb(20, 34, 49))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.rgb(0, 190, 170))
            }
            elevation = dp(8).toFloat()
            visibility = View.GONE
        }
        polylineLengthText = TextView(this).apply {
            text = "طول: 0.000 m"
            textSize = 14f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.WHITE)
            setPadding(dp(4), dp(2), dp(10), dp(2))
            textDirection = View.TEXT_DIRECTION_LTR
        }
        polylineLengthPanel.addView(polylineLengthText, LinearLayout.LayoutParams(-2, -2))
        // Undo only the most recently confirmed vertex of the active polyline.
        polylineLengthPanel.addView(Button(this).apply {
            text = "↶"
            textSize = 23f
            isAllCaps = false
            minWidth = dp(38)
            minimumWidth = dp(38)
            minHeight = dp(38)
            minimumHeight = dp(38)
            setPadding(0, 0, 0, dp(3))
            setTextColor(Color.WHITE)
            backgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(45, 112, 150))
            contentDescription = "بازگشت آخرین رأس پلی‌لاین"
            setOnClickListener {
                if (plot.mode == PlotView.Mode.POLYLINE) undoPolylineVertex()
            }
        }, LinearLayout.LayoutParams(dp(42), dp(40)).apply { rightMargin = dp(4) })
        // Green checkmark confirms and saves the active polyline.
        polylineLengthPanel.addView(Button(this).apply {
            text = "✓"
            textSize = 22f
            isAllCaps = false
            minWidth = dp(38)
            minimumWidth = dp(38)
            minHeight = dp(38)
            minimumHeight = dp(38)
            setPadding(0, 0, 0, dp(2))
            setTextColor(Color.WHITE)
            backgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(35, 145, 92))
            contentDescription = "تأیید، پایان و ذخیره پلی‌لاین"
            setOnClickListener {
                if (plot.mode == PlotView.Mode.POLYLINE) {
                    plot.mode = PlotView.Mode.POINTS
                    finishLine()
                }
            }
        }, LinearLayout.LayoutParams(dp(42), dp(40)).apply { rightMargin = dp(4) })
        // Red X cancels only the unfinished polyline; existing lines and points remain untouched.
        polylineLengthPanel.addView(Button(this).apply {
            text = "×"
            textSize = 23f
            isAllCaps = false
            minWidth = dp(38)
            minimumWidth = dp(38)
            minHeight = dp(38)
            minimumHeight = dp(38)
            setPadding(0, 0, 0, dp(3))
            setTextColor(Color.WHITE)
            backgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(185, 62, 67))
            contentDescription = "لغو پلی‌لاین جاری"
            setOnClickListener {
                if (plot.mode == PlotView.Mode.POLYLINE) {
                    activeLine.clear()
                    plot.mode = PlotView.Mode.POINTS
                    plot.setData(points, lines, activeLine, designSurface)
                    persistDrawings()
                    polylineLengthPanel.visibility = View.GONE
                    status.text = "ترسیم پلی‌لاین لغو شد؛ خطوط قبلی و نقاط حفظ شدند."
                } else {
                    polylineLengthPanel.visibility = View.GONE
                }
            }
        }, LinearLayout.LayoutParams(dp(42), dp(40)))
        mapContainer.addView(polylineLengthPanel, FrameLayout.LayoutParams(
            -2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply {
            bottomMargin = dp(12)
        })

        boundaryInfoPanel = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            textDirection = View.TEXT_DIRECTION_LTR
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.argb(225, 15, 29, 43))
                cornerRadius = dp(9).toFloat()
                setStroke(dp(1), Color.rgb(45, 205, 155))
            }
            elevation = dp(8).toFloat()
            visibility = View.GONE
        }
        mapContainer.addView(boundaryInfoPanel, FrameLayout.LayoutParams(
            -2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ).apply {
            topMargin = dp(8)
            leftMargin = dp(8)
            rightMargin = dp(58)
        })
        boundaryInfoPanel.text = "باندری"
        boundaryInfoPanel.isClickable = true
        boundaryInfoPanel.setOnClickListener {
            if (plot.mode != PlotView.Mode.BOUNDARY_TRACE && plot.mode != PlotView.Mode.BOUNDARY_PICK) {
                startBoundarySelection()
            }
        }
        boundaryCancelButton = Button(this).apply {
            text = "×"
            textSize = 25f
            isAllCaps = false
            minWidth = dp(44)
            minimumWidth = dp(44)
            minHeight = dp(44)
            minimumHeight = dp(44)
            setPadding(0, 0, 0, dp(3))
            setTextColor(Color.WHITE)
            backgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(185, 55, 62))
            contentDescription = "لغو عملیات انتخاب باندری"
            elevation = dp(9).toFloat()
            visibility = View.GONE
            setOnClickListener { plot.cancelBoundaryTrace() }
        }
        mapContainer.addView(boundaryCancelButton, FrameLayout.LayoutParams(
            dp(48), dp(48), Gravity.TOP or Gravity.RIGHT
        ).apply {
            topMargin = dp(8)
            rightMargin = dp(8)
        })
        boundaryUndoButton = Button(this).apply {
            text = "↶"
            textSize = 25f
            isAllCaps = false
            minWidth = dp(44)
            minimumWidth = dp(44)
            minHeight = dp(44)
            minimumHeight = dp(44)
            setPadding(0, 0, 0, dp(3))
            setTextColor(Color.WHITE)
            backgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(38, 112, 160))
            contentDescription = "یک مرحله بازگشت در باندری"
            elevation = dp(9).toFloat()
            visibility = View.GONE
            setOnClickListener { plot.undoBoundaryStep() }
        }
        mapContainer.addView(boundaryUndoButton, FrameLayout.LayoutParams(
            dp(48), dp(48), Gravity.TOP or Gravity.RIGHT
        ).apply {
            topMargin = dp(8)
            rightMargin = dp(60)
        })
        root.addView(mapContainer, LinearLayout.LayoutParams(-1, 0, 1f))

        val coordinateRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            textDirection = View.TEXT_DIRECTION_LTR
            gravity = android.view.Gravity.CENTER_VERTICAL
            // Reserve the left edge for the red close button (the panel is LTR).
            // Keep X and Y fully visible to its right.
            setPadding(dp(64), dp(7), dp(8), dp(7))
        }
        fun coordinateCell(axis: String): LinearLayout {
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutDirection = View.LAYOUT_DIRECTION_LTR
                textDirection = View.TEXT_DIRECTION_LTR
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            val axisLabel = TextView(this).apply {
                text = "$axis ="
                textSize = 12f
                textDirection = View.TEXT_DIRECTION_LTR
                typeface = Typeface.MONOSPACE
                setTextColor(Color.WHITE)
            }
            val value = TextView(this).apply {
                text = "—"
                textSize = 12f
                textDirection = View.TEXT_DIRECTION_LTR
                typeface = Typeface.MONOSPACE
                setTextColor(Color.rgb(115, 245, 220))
                setPadding(dp(4), dp(5), dp(6), dp(5))
                isClickable = true
                isFocusable = true
                contentDescription = "کپی مقدار مختصات $axis"
                setOnClickListener {
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Coordinate $axis", text.toString()))
                    status.text = "مختصات $axis کپی شد."
                    Toast.makeText(this@MainActivity, "مختصات $axis کپی شد", Toast.LENGTH_SHORT).show()
                }
            }
            cell.addView(axisLabel)
            cell.addView(value)
            cell.tag = value
            return cell
        }
        val xCell = coordinateCell("X")
        val yCell = coordinateCell("Y")
        // Preserve the original X-then-Y order; both groups are shifted right by the row padding.
        coordinateRow.addView(xCell, LinearLayout.LayoutParams(0, -2, 1f))
        coordinateRow.addView(yCell, LinearLayout.LayoutParams(0, -2, 1f))
        coordinatePanel = FrameLayout(this).apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            visibility = View.GONE
            background = GradientDrawable().apply {
                setColor(Color.rgb(18, 35, 49))
                cornerRadius = dp(7).toFloat()
                setStroke(dp(1), Color.rgb(45, 120, 132))
            }
            addView(coordinateRow, FrameLayout.LayoutParams(-1, -2))
            val closeCursor = TextView(this@MainActivity).apply {
                text = "×"
                textSize = 25f
                gravity = android.view.Gravity.CENTER
                setTextColor(Color.WHITE)
                setPadding(dp(7), 0, dp(7), 0)
                background = GradientDrawable().apply {
                    setColor(Color.rgb(155, 55, 65))
                    cornerRadius = dp(6).toFloat()
                }
                contentDescription = "بستن کروزر مختصات"
                setOnClickListener {
                    plot.mode = PlotView.Mode.POINTS
                    coordinatePanel.visibility = View.GONE
                    plot.invalidate()
                    status.text = "کروزر بسته شد."
                }
            }
            addView(closeCursor, FrameLayout.LayoutParams(dp(42), -1).apply {
                gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
                setMargins(0, dp(2), dp(2), dp(2))
            })
        }
        root.addView(coordinatePanel, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5) })
        plot.onCursorMoved = { vertex ->
            (xCell.tag as TextView).text = String.format(Locale.US, "%.3f", vertex.e)
            (yCell.tag as TextView).text = String.format(Locale.US, "%.3f", vertex.n)
        }
        pointList = TextView(this).apply { textSize = 11f; setTextColor(Color.LTGRAY); setPadding(8, 8, 8, 8) }
        val scroll = ScrollView(this).apply { addView(pointList) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, dp(66)))

        // Version 013: keep the existing tool callbacks and engine intact; dock only the UI controls at the bottom.
        root.removeView(toolsPanel)
        root.removeView(categoryScroll)
        root.addView(toolsPanel, LinearLayout.LayoutParams(-1, -2))
        root.addView(categoryScroll, LinearLayout.LayoutParams(-1, dp(54)))
        
        setContentView(root)
        restoreDrawings()
        restoreAlignmentGroup()
        refresh()
        rebuildDrawingTabs()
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
        alignmentGroupIndices.clear(); alignmentGroupIndices.addAll(selection.pointIndices)
        alignmentGroupLineIndices.clear(); alignmentGroupLineIndices.addAll(selection.lineIndices)
        alignmentGroupCadEntityIndices.clear(); alignmentGroupCadEntityIndices.addAll(selection.cadEntityIndices)
        alignmentGroupIncludesActiveLine = selection.includesActiveLine
        colorGroupPointIndices.clear(); colorGroupPointIndices.addAll(selection.pointIndices)
        colorGroupLineIndices.clear(); colorGroupLineIndices.addAll(selection.lineIndices)
        colorGroupIncludesActiveLine = selection.includesActiveLine
        persistAlignmentGroup()
        val lineCount = selection.lineIndices.size + if (selection.includesActiveLine) 1 else 0
        val cadCount = selection.cadEntityIndices.size
        val options = arrayOf("حذف", "کپی", "تغییر رنگ", "انتقال گروه (Move)", "گروه جهت ALIGN", "Paste در مختصات اصلی")
        android.app.AlertDialog.Builder(this)
            .setTitle("گروه انتخاب شد: " + selection.pointIndices.size + " نقطه، " + lineCount + " خط و " + cadCount + " عارضه CAD")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> confirmDeleteSelectedGroup()
                    1 -> {
                        captureDrawingSelection()
                        status.text = "گروه در حافظه کپی شد؛ هر زمان Paste را بزنی، محل جدید را انتخاب کن."
                    }
                    2 -> chooseGroupColor()
                    3 -> startMoveSelectedGroup()
                    4 -> alignSelectedGroup()
                    5 -> startPaste(true)
                }
            }
            .setNegativeButton("انصراف", null).show()
    }

    private fun confirmDeleteSelectedGroup() {
        val pointIndices = alignmentGroupIndices.filter { it in points.indices }.sortedDescending()
        val lineIndices = alignmentGroupLineIndices.filter { it in lines.indices }.sortedDescending()
        val cadIndices = alignmentGroupCadEntityIndices.toSet()
        val includesActive = alignmentGroupIncludesActiveLine
        lineIndices.forEach { lines.removeAt(it) }
        plot.removeCadEntitiesAt(cadIndices)
        if (includesActive) activeLine.clear()
        pointIndices.forEach { points.removeAt(it) }
        alignmentGroupIndices.clear(); alignmentGroupLineIndices.clear(); alignmentGroupCadEntityIndices.clear()
        alignmentGroupIncludesActiveLine = false
        colorGroupPointIndices.clear(); colorGroupLineIndices.clear()
        colorGroupIncludesActiveLine = false
        plot.highlightedLineIndices = emptySet()
        persistAlignmentGroup(); persistPoints(); persistDrawings(); refresh()
        status.text = "محدوده انتخاب‌شده حذف شد."
    }

    private fun chooseGroupColor() {
        val names = arrayOf("سبز", "صورتی", "آبی", "قرمز", "زرد")
        val colors = intArrayOf(
            Color.rgb(67, 160, 71),
            Color.rgb(236, 64, 122),
            Color.rgb(30, 136, 229),
            Color.rgb(229, 57, 53),
            Color.rgb(253, 216, 53)
        )
        android.app.AlertDialog.Builder(this)
            .setTitle("انتخاب رنگ گروه")
            .setItems(names) { _, which -> applyColorToSelectedGroup(colors[which], names[which]) }
            .setNegativeButton("انصراف", null)
            .show()
    }

    private fun applyColorToSelectedGroup(color: Int, colorName: String) {
        val changedPointCount = colorGroupPointIndices.count { it in points.indices }
        val changedLineCount = colorGroupLineIndices.count { it in lines.indices } +
            if (colorGroupIncludesActiveLine && activeLine.isNotEmpty()) 1 else 0
        val changedCadCount = alignmentGroupCadEntityIndices.size
        plot.updateCadEntitiesAt(alignmentGroupCadEntityIndices) { entity -> entity.copy(colorArgb = color) }

        colorGroupPointIndices.forEach { index ->
            if (index in points.indices) points[index] = points[index].copy(color = color)
        }
        colorGroupLineIndices.forEach { index ->
            if (index in lines.indices) lines[index] = lines[index].map { it.copy(color = color) }.toMutableList()
        }
        if (colorGroupIncludesActiveLine) {
            activeLine.indices.forEach { index -> activeLine[index] = activeLine[index].copy(color = color) }
        }

        // Finish the quick-selection workflow immediately after a color is chosen.
        // Do not leave MOVE_GROUP, box selection, or stale selection highlights active.
        plot.finishQuickSelection()
        colorGroupPointIndices.clear()
        colorGroupLineIndices.clear()
        colorGroupIncludesActiveLine = false
        alignmentGroupIndices.clear()
        alignmentGroupLineIndices.clear()
        alignmentGroupCadEntityIndices.clear()
        alignmentGroupIncludesActiveLine = false

        persistAlignmentGroup()
        persistDrawings()
        plot.setData(points, lines, activeLine, designSurface)
        plot.invalidate()
        status.text = "عملیات انتخاب تمام شد؛ رنگ گروه به $colorName تغییر کرد. $changedPointCount نقطه، $changedLineCount پلی‌لاین و $changedCadCount عارضه CAD."
    }

    private fun showCadLayers() {
        val names = plot.availableLayers()
        if (names.isEmpty()) {
            status.text = "در نقشه فعلی لایه‌ای برای مدیریت وجود ندارد."
            return
        }
        val checked = BooleanArray(names.size) { plot.isLayerVisible(names[it]) }
        android.app.AlertDialog.Builder(this)
            .setTitle("مدیریت لایه‌های DXF")
            .setMultiChoiceItems(names.toTypedArray(), checked) { _, which, visible ->
                plot.setLayerVisibility(names[which], visible)
            }
            .setPositiveButton("بستن", null)
            .show()
    }

    private fun clearSplitReviewPanel() {
        val panel = splitReviewPanel
        if (panel != null && ::mapContainer.isInitialized) mapContainer.removeView(panel)
        splitReviewPanel = null
        if (::plot.isInitialized) {
            plot.splitReviewPiece = null
            plot.invalidate()
        }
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
                        plot.setData(points, lines, activeLine, designSurface)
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

    /**
     * Import DXF using the fast streaming CAD engine as the primary and only
     * automatic geometry path. Unsupported entity types are reported, not used
     * as a reason to silently switch the whole drawing to the legacy importer.
     */
    private fun importDxf(uri: Uri) {
        val staging = GeometryStore()
        var qcadEntityCount: Int? = null
        var qcadGeometryCount: Int? = null
        var qcadDiagnostic: String? = null
        var qcadGeometryLoaded = false

        // QCAD is now the primary geometry source when its native ARM64 runtime is present.
        // Geometry is streamed as JSONL so a large drawing is never materialized as one JSON string.
        if (QcadNative.isAvailable()) {
            val nativeInput = File.createTempFile("survey-qcad-", ".dxf", cacheDir)
            val nativeGeometry = File.createTempFile("survey-qcad-geometry-", ".jsonl", cacheDir)
            try {
                runOnUiThread { status.text = "در حال ورود هندسه با موتور اصلی QCAD…" }
                contentResolver.openInputStream(uri)?.use { source ->
                    nativeInput.outputStream().buffered().use { target -> source.copyTo(target) }
                } ?: throw Exception("فایل DXF خوانده نشد.")
                if (!QcadNative.initializeNative()) throw Exception("راه‌اندازی Qt/QCAD ناموفق بود.")
                val result = JSONObject(QcadNative.importToFile(nativeInput.absolutePath, nativeGeometry.absolutePath))
                if (!result.optBoolean("ok")) {
                    throw Exception(result.optString("error", "ورود QCAD ناموفق بود"))
                }
                qcadEntityCount = result.optInt("entities")
                qcadGeometryCount = result.optInt("geometry")
                val nativeBatch = ArrayList<CadEntity>(DXF_IMPORT_BATCH_SIZE)
                fun flushNativeBatch() {
                    if (nativeBatch.isEmpty()) return
                    staging.addAll(nativeBatch)
                    nativeBatch.clear()
                }
                nativeGeometry.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        if (line.isBlank()) return@forEach
                        val item = JSONObject(line)
                        val xyJson = item.optJSONArray("xy") ?: return@forEach
                        if (xyJson.length() < 4) return@forEach
                        val xy = DoubleArray(xyJson.length()) { index -> xyJson.getDouble(index) }
                        val loopsJson = item.optJSONArray("hatchLoops")
                        val loops = if (loopsJson != null) {
                            (0 until loopsJson.length()).mapNotNull { loopIndex ->
                                val loop = loopsJson.optJSONArray(loopIndex) ?: return@mapNotNull null
                                if (loop.length() < 6) return@mapNotNull null
                                DoubleArray(loop.length()) { pointIndex -> loop.getDouble(pointIndex) }
                            }
                        } else emptyList()
                        nativeBatch.add(
                            CadEntity(
                                xy = xy,
                                closed = item.optBoolean("closed", false),
                                layer = item.optString("layer", "0"),
                                hatchLoops = loops,
                                hatchSolid = item.optBoolean("hatchSolid", false),
                                hatchPatternName = item.optString("hatchPatternName", "")
                            )
                        )
                        if (nativeBatch.size >= DXF_IMPORT_BATCH_SIZE) flushNativeBatch()
                    }
                }
                flushNativeBatch()
                qcadGeometryLoaded = staging.size() > 0
                if (qcadGeometryLoaded) {
                    // Preserve the mature DXF text and HATCH pattern readers. QCAD supplies
                    // the main vector geometry; this bounded pass contributes only these
                    // compatibility entities, so lines and polylines are never duplicated.
                    try {
                        val compatibilityBatch = ArrayList<CadEntity>(128)
                        // QCAD is the primary geometry importer, but some DXF LINE
                        // records are not emitted by its adapter on certain drawings.
                        // Build a millimetre-quantized endpoint index once, then add
                        // only missing two-point entities from the streaming reader.
                        fun lineKey(entity: CadEntity): String? {
                            if (entity.xy.size != 4 || entity.xy.any { !it.isFinite() }) return null
                            val ax = Math.round(entity.xy[0] * 1000.0)
                            val ay = Math.round(entity.xy[1] * 1000.0)
                            val bx = Math.round(entity.xy[2] * 1000.0)
                            val by = Math.round(entity.xy[3] * 1000.0)
                            return if (ax < bx || (ax == bx && ay <= by))
                                "$ax,$ay|$bx,$by" else "$bx,$by|$ax,$ay"
                        }
                        val knownSimpleGeometry = staging.all().mapNotNull { lineKey(it) }.toHashSet()
                        fun flushCompatibilityBatch() {
                            if (compatibilityBatch.isEmpty()) return
                            staging.addAll(compatibilityBatch)
                            compatibilityBatch.clear()
                        }
                        val compatibilityInput = contentResolver.openInputStream(uri)
                            ?: throw Exception("فایل DXF برای حفظ متن و هاشور دوباره خوانده نشد.")
                        compatibilityInput.use { stream ->
                            DxfStreamReader.read(stream, onEntity = { entity ->
                                val isAnnotation = entity.hatchLoops.isNotEmpty() || entity.textContent != null
                                val isSimpleGeometry = !isAnnotation && !entity.closed && entity.xy.size == 4
                                if (isAnnotation) {
                                    compatibilityBatch.add(entity)
                                } else if (isSimpleGeometry) {
                                    val key = lineKey(entity)
                                    // This also safely accepts a 2-vertex LWPOLYLINE;
                                    // exact/reversed duplicates already supplied by QCAD
                                    // are ignored, while missing LINE records are restored.
                                    if (key != null && knownSimpleGeometry.add(key)) {
                                        compatibilityBatch.add(entity)
                                    }
                                }
                                if (compatibilityBatch.size >= 128) flushCompatibilityBatch()
                            })
                        }
                        flushCompatibilityBatch()
                    } catch (compatibilityError: Throwable) {
                        qcadDiagnostic = "هندسه QCAD وارد شد؛ بازیابی متن/هاشور کامل نشد: " +
                            (compatibilityError.message ?: compatibilityError.javaClass.simpleName)
                    }
                }
                if (!qcadGeometryLoaded) {
                    qcadDiagnostic = "QCAD فایل را باز کرد اما هندسه قابل‌نمایش تولید نکرد"
                }
            } catch (error: Throwable) {
                qcadDiagnostic = error.message ?: error.javaClass.simpleName
                staging.clear()
            } finally {
                nativeInput.delete()
                nativeGeometry.delete()
            }
        }

        var fallbackImported = 0
        var fallbackUnsupported = 0
        var fallbackUnsupportedTypes = emptyList<String>()
        if (!qcadGeometryLoaded) {
            // Keep the existing bounded importer as a safe fallback on unsupported devices
            // and for DXF constructs that the current native adapter cannot yet emit.
            val entityBatch = ArrayList<CadEntity>(DXF_IMPORT_BATCH_SIZE)
            fun flushEntityBatch() {
                if (entityBatch.isEmpty()) return
                staging.addAll(entityBatch)
                entityBatch.clear()
            }
            try {
                val input = contentResolver.openInputStream(uri)
                    ?: throw Exception("فایل DXF خوانده نشد.")
                val summary = input.use { stream ->
                    val result = DxfStreamReader.read(stream, onEntity = { entity ->
                        entityBatch.add(entity)
                        if (entityBatch.size >= DXF_IMPORT_BATCH_SIZE) flushEntityBatch()
                    }, onProgress = { bytes ->
                        if (bytes % 1_000_000L < 40_000L) {
                            runOnUiThread {
                                status.text = "ورود با موتور سازگار CAD… ${bytes / 1_000_000L} MB"
                            }
                        }
                    })
                    flushEntityBatch()
                    result
                }
                fallbackImported = summary.importedEntities
                fallbackUnsupported = summary.unsupportedEntities
                fallbackUnsupportedTypes = summary.unsupportedTypes.take(5)
                if (summary.importedEntities == 0) {
                    throw Exception(
                        "هیچ عارضه هندسی پشتیبانی‌شده‌ای پیدا نشد. انواع شناسایی‌شده: " +
                            summary.unsupportedTypes.take(8).joinToString().ifBlank { "نامشخص" }
                    )
                }
            } catch (error: Exception) {
                throw Exception("ورود DXF ناموفق بود: ${error.message}")
            }
        }

        if (staging.size() == 0) throw Exception("هیچ هندسه‌ای برای نمایش تولید نشد.")
        runOnUiThread {
            // DXF import is additive: never clear the active map or its previous geometry.
            plot.appendCadGeometry(staging)
            plot.resetView()
            status.text = if (qcadGeometryLoaded) {
                "ورود واقعی با QCAD انجام شد | موجودیت‌ها: ${qcadEntityCount ?: 0} | هندسه‌های منتقل‌شده: ${staging.size()}"
            } else {
                val qcadStatus = if (QcadNative.isAvailable()) {
                    " | مسیر جایگزین فعال شد: ${qcadDiagnostic ?: "هندسه QCAD در دسترس نبود"}"
                } else {
                    " | QCAD در این دستگاه در دسترس نیست؛ موتور سازگار فعال شد"
                }
                "ورود با موتور سازگار CAD انجام شد | عوارض: $fallbackImported | ردشده: $fallbackUnsupported " +
                    "(${fallbackUnsupportedTypes.joinToString()})" + qcadStatus
            }
        }
    }

    private fun importDxfLegacy(uri: Uri) {
        // Read the DXF as a stream. Keep only BLOCKS and ENTITIES group pairs;
        // never materialize the entire drawing as a String or a second full-file list.
        val rawInput = contentResolver.openInputStream(uri)
            ?: throw Exception("فایل DXF خوانده نشد.")
        val probe = ByteArray(8192)
        val probeCount = rawInput.read(probe).coerceAtLeast(0)
        if (probeCount < 10) {
            rawInput.close()
            throw Exception("فایل DXF خالی یا ناقص است.")
        }
        val probeText = String(probe, 0, probeCount, Charsets.UTF_8)
        val charset = if (probeText.count { it == '\uFFFD' } > 3)
            java.nio.charset.Charset.forName("windows-1256") else Charsets.UTF_8
        val combinedInput = java.io.SequenceInputStream(
            java.io.ByteArrayInputStream(probe, 0, probeCount), rawInput
        )
        val pairReader = combinedInput.bufferedReader(charset)
        data class DxfEntity(val type: String, val data: List<Pair<Int, String>>, val children: List<DxfEntity> = emptyList())
        data class Affine(val a: Double = 1.0, val b: Double = 0.0, val c: Double = 0.0, val d: Double = 1.0, val tx: Double = 0.0, val ty: Double = 0.0) {
            fun apply(e: Double, n: Double): Pair<Double, Double> = Pair(a*e + c*n + tx, b*e + d*n + ty)
            fun then(child: Affine): Affine = Affine(
                a*child.a + c*child.b, b*child.a + d*child.b,
                a*child.c + c*child.d, b*child.c + d*child.d,
                a*child.tx + c*child.ty + tx, b*child.tx + d*child.ty + ty
            )
        }
        val sections = mutableMapOf<String, MutableList<Pair<Int, String>>>()
        // Keep the potentially huge ENTITIES section on disk instead of retaining
        // millions of Kotlin Pair/String objects in the Android heap.
        val entitiesTempFile = java.io.File.createTempFile("surveying-dxf-entities-", ".tmp", cacheDir)
        val entitiesSpool = entitiesTempFile.bufferedWriter(Charsets.UTF_8)
        var sectionName = ""
        var inSection = false
        fun nextPair(): Pair<Int, String>? {
            while (true) {
                val codeLine = pairReader.readLine() ?: return null
                val valueLine = pairReader.readLine() ?: return null
                val code = codeLine.trim().toIntOrNull() ?: continue
                return code to valueLine.trim()
            }
        }
        try {
            var pair = nextPair()
            while (pair != null) {
                if (pair.first == 0 && pair.second.equals("SECTION", true)) {
                    val namePair = nextPair()
                    sectionName = if (namePair?.first == 2) namePair.second.uppercase(Locale.US) else ""
                    inSection = true
                } else if (pair.first == 0 && pair.second.equals("ENDSEC", true)) {
                    inSection = false
                    sectionName = ""
                } else if (inSection && sectionName == "BLOCKS") {
                    sections.getOrPut("BLOCKS") { mutableListOf() }.add(pair)
                } else if (inSection && sectionName == "ENTITIES") {
                    entitiesSpool.write(pair.first.toString())
                    entitiesSpool.newLine()
                    entitiesSpool.write(pair.second)
                    entitiesSpool.newLine()
                }
                pair = nextPair()
            }
            entitiesSpool.flush()
        } finally {
            try { entitiesSpool.close() } catch (_: Exception) {}
            pairReader.close()
        }
        if (entitiesTempFile.length() == 0L && (sections["BLOCKS"]?.isEmpty() != false)) {
            try { entitiesTempFile.delete() } catch (_: Exception) { }
            throw Exception("در فایل DXF بخش‌های ENTITIES یا BLOCKS قابل‌خواندن پیدا نشد.")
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
        val blocks = mutableMapOf<String, List<DxfEntity>>()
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
                if (!name.isNullOrBlank()) blocks[name.uppercase(Locale.US)] = parseEntities(contents)
            } else bi++
        }
        val importedPoints = mutableListOf<SurveyPoint>()
        val importedLines = mutableListOf<MutableList<Vertex>>()
        val importedTexts = mutableListOf<DxfText>()
        val importedHatches = mutableListOf<HatchRegion>()
        var pointNumber = 1
        var expandedCount = 0
        fun directLayerColor(layer: String): Int {
            val palette = intArrayOf(Color.rgb(52,164,255), Color.rgb(255,171,64), Color.rgb(67,190,145),
                Color.rgb(186,120,235), Color.rgb(238,95,125), Color.rgb(225,205,90))
            return palette[(layer.hashCode() and Int.MAX_VALUE) % palette.size]
        }
        fun directVertex(x: Double, y: Double, z: Double, layer: String): Vertex =
            Vertex(x, y, z, directLayerColor(layer), layer)
        fun emit(entity: DxfEntity, transform: Affine, depth: Int) {
            if (depth > 8 || expandedCount > 500000) return
            expandedCount++
            fun value(code: Int): Double? = entity.data.firstOrNull { it.first == code }?.second?.toDoubleOrNull()
            fun all(code: Int): List<Double> = entity.data.filter { it.first == code }.mapNotNull { it.second.toDoubleOrNull() }
            fun vertex(x: Double, y: Double, z: Double = 0.0): Vertex {
                val q = transform.apply(x, y)
                val layerName = entity.data.firstOrNull { it.first == 8 }?.second?.takeIf { it.isNotBlank() } ?: "0"
                val layerPalette = intArrayOf(Color.rgb(52,164,255), Color.rgb(255,171,64), Color.rgb(67,190,145), Color.rgb(186,120,235), Color.rgb(238,95,125), Color.rgb(225,205,90))
                val layerColor = layerPalette[(layerName.hashCode() and Int.MAX_VALUE) % layerPalette.size]
                return Vertex(q.first, q.second, z, layerColor, layerName)
            }
            when (entity.type) {
                "POINT" -> {
                    val x=value(10); val y=value(20)
                    if (x != null && y != null) {
                        val v=vertex(x,y,value(30) ?: 0.0)
                        if (v.e != 0.0 || v.n != 0.0) {
                            importedPoints.add(SurveyPoint("DXF${pointNumber++}",v.e.toString(),v.n.toString(),v.h.toString(),"DXF"))
                        }
                    }
                }
                "LINE" -> {
                    val x1=value(10); val y1=value(20); val x2=value(11); val y2=value(21)
                    if (x1!=null && y1!=null && x2!=null && y2!=null)
                        importedLines.add(mutableListOf(vertex(x1,y1,value(30) ?: 0.0),vertex(x2,y2,value(31) ?: 0.0)))
                }
                "LWPOLYLINE", "POLYLINE" -> {
                    val verts = if (entity.type == "LWPOLYLINE") {
                        val xs=all(10); val ys=all(20); val z=value(38) ?: 0.0
                        xs.zip(ys).map { vertex(it.first,it.second,z) }
                    } else entity.children.filter { it.type=="VERTEX" }.mapNotNull { child ->
                        val x=child.data.firstOrNull { it.first==10 }?.second?.toDoubleOrNull()
                        val y=child.data.firstOrNull { it.first==20 }?.second?.toDoubleOrNull()
                        val z=child.data.firstOrNull { it.first==30 }?.second?.toDoubleOrNull() ?: value(30) ?: 0.0
                        if (x!=null && y!=null) vertex(x,y,z) else null
                    }
                    if (verts.size>=2) {
                        val closed=((entity.data.firstOrNull { it.first==70 }?.second?.toIntOrNull() ?: 0) and 1)!=0
                        val line=verts.toMutableList()
                        if (closed && line.first()!=line.last()) line.add(line.first())
                        importedLines.add(line)
                    }
                }
                "CIRCLE", "ARC" -> {
                    val x=value(10); val y=value(20); val radius=value(40)
                    if (x!=null && y!=null && radius!=null && radius>0) {
                        val startAngle=if(entity.type=="ARC") Math.toRadians(value(50) ?: 0.0) else 0.0
                        var endAngle=if(entity.type=="ARC") Math.toRadians(value(51) ?: 360.0) else 2.0*Math.PI
                        while(endAngle<=startAngle) endAngle+=2.0*Math.PI
                        val steps=max(12,ceil((endAngle-startAngle)/(Math.PI/36.0)).toInt())
                        importedLines.add((0..steps).map { k ->
                            val ang=startAngle+(endAngle-startAngle)*k/steps
                            vertex(x+radius*cos(ang),y+radius*sin(ang),value(30) ?: 0.0)
                        }.toMutableList())
                    }
                }
                "INSERT" -> {
                    val name=entity.data.firstOrNull { it.first==2 }?.second?.uppercase(Locale.US)
                    val block=name?.let { blocks[it] }
                    // INSERT requires an explicit insertion point. Defaulting missing
                    // coordinates to (0,0) creates false geometry at the drawing origin.
                    val x=value(10); val y=value(20)
                    val sx=value(41) ?: 1.0; val sy=value(42) ?: sx
                    val angle=Math.toRadians(value(50) ?: 0.0)
                    val c=cos(angle); val sn=sin(angle)
                    if(block!=null && x!=null && y!=null && sx.isFinite() && sy.isFinite()) {
                        val cols=(value(70)?.toInt() ?: 1).coerceIn(1,100)
                        val rowsCount=(value(71)?.toInt() ?: 1).coerceIn(1,100)
                        val colSpace=value(44) ?: 0.0; val rowSpace=value(45) ?: 0.0
                        for(row in 0 until rowsCount) for(col in 0 until cols) {
                            val ox=x+c*(col*colSpace*sx-row*rowSpace*sy)
                            val oy=y+sn*(col*colSpace*sx-row*rowSpace*sy)
                            val local=Affine(c*sx,sn*sx,-sn*sy,c*sy,ox,oy)
                            val combined=transform.then(local)
                            block.forEach { emit(it,combined,depth+1) }
                        }
                    }
                }
                "SOLID", "TRACE", "3DFACE" -> {
                    val verts=listOf(10 to 20,11 to 21,12 to 22,13 to 23).mapNotNull { (cx,cy) ->
                        val x=value(cx); val y=value(cy); if(x!=null&&y!=null) vertex(x,y,value(30) ?: 0.0) else null
                    }
                    if(verts.size>=2) importedLines.add((verts+if(verts.size>=3) listOf(verts.first()) else emptyList()).toMutableList())
                }
                "TEXT", "ATTRIB" -> {
                    val rawText=entity.data.firstOrNull { it.first==1 }?.second.orEmpty()
                    val hAlign=value(72)?.toInt() ?: 0
                    val vAlign=value(73)?.toInt() ?: 0
                    val x=if(hAlign!=0 || vAlign!=0) value(11) ?: value(10) else value(10)
                    val y=if(hAlign!=0 || vAlign!=0) value(21) ?: value(20) else value(20)
                    if(rawText.isNotBlank() && x!=null && y!=null) {
                        val pos=transform.apply(x,y)
                        val sy=hypot(transform.c,transform.d).coerceAtLeast(1e-9)
                        val sx=hypot(transform.a,transform.b).coerceAtLeast(1e-9)
                        val angle0=Math.toRadians(value(50) ?: 0.0)
                        val angle=Math.toDegrees(atan2(transform.b*cos(angle0)+transform.d*sin(angle0),transform.a*cos(angle0)+transform.c*sin(angle0)))
                        importedTexts.add(DxfText(rawText.replace("\\P"," "),pos.first,pos.second,value(30) ?: 0.0,
                            (value(40) ?: 1.0)*sy,angle,(value(41) ?: 1.0)*sx/sy,
                            hAlign,vAlign,Color.WHITE,
                            entity.data.firstOrNull { it.first==8 }?.second ?: "0"))
                    }
                }
                "MTEXT" -> {
                    val rawText=entity.data.filter { it.first==1 || it.first==3 }.joinToString("") { it.second }
                    val x=value(10); val y=value(20)
                    if(rawText.isNotBlank() && x!=null && y!=null) {
                        val pos=transform.apply(x,y)
                        val sy=hypot(transform.c,transform.d).coerceAtLeast(1e-9)
                        val angle0=Math.toRadians(value(50) ?: 0.0)
                        val angle=Math.toDegrees(atan2(transform.b*cos(angle0)+transform.d*sin(angle0),transform.a*cos(angle0)+transform.c*sin(angle0)))
                        importedTexts.add(DxfText(rawText.replace("\\P"," "),pos.first,pos.second,value(30) ?: 0.0,
                            (value(40) ?: 1.0)*sy,angle,1.0,0,0,Color.WHITE,
                            entity.data.firstOrNull { it.first==8 }?.second ?: "0"))
                    }
                }
                "HATCH" -> {
                    // Parse each HATCH boundary path independently. Pattern-definition
                    // coordinates (including group 10/20 near the entity header) are never
                    // mistaken for boundary vertices.
                    val data = entity.data
                    val hatchLoops = mutableListOf<List<Vertex>>()
                    var hi = 0
                    val hatchZ = value(30) ?: 0.0
                    while (hi < data.size) {
                        if (data[hi].first != 92) { hi++; continue }
                        val pathFlags = data[hi].second.toIntOrNull() ?: 0
                        hi++
                        while (hi < data.size && data[hi].first != 93 && data[hi].first != 92) hi++
                        if (hi >= data.size || data[hi].first != 93) continue
                        val itemCount = (data[hi].second.toIntOrNull() ?: 0).coerceIn(0, 100000)
                        hi++
                        val loop = mutableListOf<Vertex>()
                        if ((pathFlags and 2) != 0) {
                            var closed = false
                            var hasBulge = false
                            while (hi < data.size && data[hi].first != 10 && data[hi].first != 92 && data[hi].first != 93) {
                                if (data[hi].first == 73) closed = data[hi].second.toIntOrNull() == 1
                                if (data[hi].first == 72) hasBulge = data[hi].second.toIntOrNull() == 1
                                hi++
                            }
                            val vertices = mutableListOf<Triple<Double, Double, Double>>()
                            while (hi < data.size && vertices.size < itemCount && data[hi].first == 10) {
                                val x = data[hi].second.toDoubleOrNull()
                                var y: Double? = null
                                var bulge = 0.0
                                hi++
                                while (hi < data.size && data[hi].first != 10 && data[hi].first != 92 && data[hi].first != 93) {
                                    if (data[hi].first == 20) y = data[hi].second.toDoubleOrNull()
                                    if (data[hi].first == 42) bulge = data[hi].second.toDoubleOrNull() ?: 0.0
                                    hi++
                                }
                                if (x != null && y != null) vertices.add(Triple(x, y, if (hasBulge) bulge else 0.0))
                            }
                            if (vertices.size >= 2) {
                                val segmentCount = if (closed) vertices.size else vertices.size - 1
                                for (segment in 0 until segmentCount) {
                                    val a = vertices[segment]
                                    val b = vertices[(segment + 1) % vertices.size]
                                    if (loop.isEmpty()) loop.add(vertex(a.first, a.second, hatchZ))
                                    val dx = b.first - a.first
                                    val dy = b.second - a.second
                                    val chord = hypot(dx, dy)
                                    val bulge = a.third
                                    if (abs(bulge) > 1e-8 && chord > 1e-9) {
                                        val sweep = 4.0 * atan(bulge)
                                        val offset = chord * (1.0 - bulge * bulge) / (4.0 * bulge)
                                        val cx = (a.first + b.first) / 2.0 - (dy / chord) * offset
                                        val cy = (a.second + b.second) / 2.0 + (dx / chord) * offset
                                        val radius = hypot(a.first - cx, a.second - cy)
                                        val start = atan2(a.second - cy, a.first - cx)
                                        val steps = ceil(abs(sweep) / (Math.PI / 36.0)).toInt().coerceIn(2, 180)
                                        for (step in 1 until steps) {
                                            val angle = start + sweep * step / steps
                                            loop.add(vertex(cx + radius * cos(angle), cy + radius * sin(angle), hatchZ))
                                        }
                                    }
                                    loop.add(vertex(b.first, b.second, hatchZ))
                                }
                            }
                        } else {
                            // Build independent edge fragments first, then stitch them by
                            // endpoint topology. DXF does not guarantee edge order/direction.
                            val edgeSegments = mutableListOf<List<Vertex>>()
                            var edgesRead = 0
                            while (hi < data.size && edgesRead < itemCount) {
                                if (data[hi].first == 92 || data[hi].first == 93) break
                                if (data[hi].first != 72) { hi++; continue }
                                val edgeType = data[hi].second.toIntOrNull() ?: 0
                                hi++
                                edgesRead++
                                val edgeData = mutableListOf<Pair<Int, String>>()
                                while (hi < data.size && data[hi].first != 72 &&
                                    data[hi].first != 92 && data[hi].first != 93 && data[hi].first != 78) {
                                    edgeData.add(data[hi++])
                                }
                                fun edgeValue(code: Int): Double? = edgeData.firstOrNull { it.first == code }
                                    ?.second?.toDoubleOrNull()?.takeIf { it.isFinite() }
                                when (edgeType) {
                                    1 -> {
                                        val x1=edgeValue(10); val y1=edgeValue(20)
                                        val x2=edgeValue(11); val y2=edgeValue(21)
                                        if(x1!=null && y1!=null && x2!=null && y2!=null)
                                            edgeSegments.add(listOf(vertex(x1,y1,hatchZ),vertex(x2,y2,hatchZ)))
                                    }
                                    2 -> {
                                        val cx=edgeValue(10); val cy=edgeValue(20); val radius=edgeValue(40)
                                        val start=edgeValue(50); val end=edgeValue(51)
                                        if(cx!=null && cy!=null && radius!=null && start!=null && end!=null && radius>0.0) {
                                            val ccw=edgeValue(73)?.toInt()==1
                                            var sweep=if(ccw) end-start else start-end
                                            while(sweep<0.0) sweep+=360.0
                                            while(sweep>=360.0) sweep-=360.0
                                            if(!ccw) sweep=-sweep
                                            val steps=ceil(abs(sweep)/4.0).toInt().coerceIn(2,720)
                                            edgeSegments.add((0..steps).map { step ->
                                                val a=Math.toRadians(start+sweep*step/steps)
                                                vertex(cx+radius*cos(a),cy+radius*sin(a),hatchZ)
                                            })
                                        }
                                    }
                                    3 -> {
                                        // Elliptical edge: major-axis vector and minor/major ratio.
                                        val cx=edgeValue(10); val cy=edgeValue(20)
                                        val mx=edgeValue(11); val my=edgeValue(21)
                                        val ratio=edgeValue(40); val start=edgeValue(50); val end=edgeValue(51)
                                        if(cx!=null && cy!=null && mx!=null && my!=null &&
                                            ratio!=null && ratio>0.0 && start!=null && end!=null) {
                                            val ccw=edgeValue(73)?.toInt()==1
                                            var sweep=if(ccw) end-start else start-end
                                            while(sweep<0.0) sweep+=2.0*Math.PI
                                            while(sweep>=2.0*Math.PI) sweep-=2.0*Math.PI
                                            if(!ccw) sweep=-sweep
                                            val steps=ceil(abs(sweep)/(Math.PI/90.0)).toInt().coerceIn(4,720)
                                            edgeSegments.add((0..steps).map { step ->
                                                val t=start+sweep*step/steps
                                                vertex(cx+mx*cos(t)-my*ratio*sin(t),
                                                    cy+my*cos(t)+mx*ratio*sin(t),hatchZ)
                                            })
                                        }
                                    }
                                    4 -> {
                                        // Spline edge: prefer fit points; fall back to control points.
                                        fun coordinatePairs(xCode:Int,yCode:Int):List<Pair<Double,Double>> {
                                            val xs=edgeData.filter { it.first==xCode }.mapNotNull { it.second.toDoubleOrNull() }
                                            val ys=edgeData.filter { it.first==yCode }.mapNotNull { it.second.toDoubleOrNull() }
                                            return xs.zip(ys).filter { it.first.isFinite() && it.second.isFinite() }
                                        }
                                        val fit=coordinatePairs(11,21)
                                        val control=coordinatePairs(10,20)
                                        val source=if(fit.size>=2) fit else control
                                        if(source.size>=2) {
                                            val sampled=mutableListOf<Pair<Double,Double>>()
                                            if(source.size==2) sampled.addAll(source) else {
                                                for(k in 0 until source.size-1) {
                                                    val p0=source[(k-1).coerceAtLeast(0)]
                                                    val p1=source[k]
                                                    val p2=source[k+1]
                                                    val p3=source[(k+2).coerceAtMost(source.lastIndex)]
                                                    val steps=12
                                                    for(step in 0 until steps) {
                                                        val t=step.toDouble()/steps; val t2=t*t; val t3=t2*t
                                                        fun cat(a:Double,b:Double,c:Double,d:Double)=0.5*((2*b)+(-a+c)*t+(2*a-5*b+4*c-d)*t2+(-a+3*b-3*c+d)*t3)
                                                        sampled.add(cat(p0.first,p1.first,p2.first,p3.first) to
                                                            cat(p0.second,p1.second,p2.second,p3.second))
                                                    }
                                                }
                                                sampled.add(source.last())
                                            }
                                            edgeSegments.add(sampled.map { vertex(it.first,it.second,hatchZ) })
                                        }
                                    }
                                }
                            }
                            val stitched = HatchBoundaryEngine.stitch(edgeSegments, 1e-5)
                            val closedBoundary = stitched.maxByOrNull { it.size }
                            if (closedBoundary != null) loop.addAll(closedBoundary)
                        }
                        if (loop.size >= 3) {
                            if (loop.first() != loop.last()) loop.add(loop.first())
                            hatchLoops.add(loop)
                        }
                    }
                    if (hatchLoops.isNotEmpty()) {
                        val scale=hypot(transform.a,transform.b).coerceAtLeast(1e-9)
                        val angle0=Math.toRadians(value(53) ?: value(52) ?: 45.0)
                        val angle=Math.toDegrees(atan2(transform.b*cos(angle0)+transform.d*sin(angle0),transform.a*cos(angle0)+transform.c*sin(angle0)))
                        val spacing=hypot(value(45) ?: 0.0,value(46) ?: 0.0)*(value(41) ?: 1.0)*scale
                        val layerName=entity.data.firstOrNull { it.first==8 }?.second ?: "0"
                        // Keep all outer/inner loops together so EVEN_ODD clipping preserves holes.
                        importedHatches.add(HatchRegion(hatchLoops.first(),angle,spacing.coerceAtLeast(0.05),
                            Color.rgb(190,150,235),layerName,hatchLoops,value(70)?.toInt()==1))
                    }
                }
            }
        }
        // Parse the large ENTITIES spool one record at a time. This avoids
        // constructing a second full in-memory entity tree before geometry creation.
        entitiesTempFile.bufferedReader(Charsets.UTF_8).use { reader ->
            var pendingPair: Pair<Int, String>? = null
            fun readPair(): Pair<Int, String>? {
                val codeLine = reader.readLine() ?: return null
                val valueLine = reader.readLine() ?: return null
                val code = codeLine.trim().toIntOrNull() ?: return null
                return code to valueLine.trim()
            }
            fun takePair(): Pair<Int, String>? {
                val result = pendingPair ?: readPair()
                pendingPair = null
                return result
            }
            while (true) {
                val start = takePair() ?: break
                if (start.first != 0) continue
                val type = start.second.uppercase(Locale.US)
                if (type == "ENDSEC" || type == "EOF") break

                // LWPOLYLINE is commonly the largest single DXF entity. Read its
                // coordinates directly into final Vertex objects instead of
                // retaining a second giant List<Pair<Int,String>> for that entity.
                if (type == "LWPOLYLINE") {
                    var layer = "0"
                    var elevation = 0.0
                    var flags = 0
                    var pendingX: Double? = null
                    var pendingY: Double? = null
                    val vertices = mutableListOf<Vertex>()
                    while (true) {
                        val pair = readPair() ?: break
                        if (pair.first == 0) { pendingPair = pair; break }
                        when (pair.first) {
                            8 -> layer = pair.second.ifBlank { "0" }
                            38 -> elevation = pair.second.toDoubleOrNull() ?: elevation
                            70 -> flags = pair.second.toIntOrNull() ?: flags
                            10 -> pendingX = pair.second.toDoubleOrNull()
                            20 -> pendingY = pair.second.toDoubleOrNull()
                        }
                        if (pendingX != null && pendingY != null) {
                            vertices.add(directVertex(pendingX!!, pendingY!!, elevation, layer))
                            pendingX = null
                            pendingY = null
                        }
                    }
                    if (vertices.size >= 2) {
                        if ((flags and 1) != 0 && vertices.first() != vertices.last()) vertices.add(vertices.first())
                        importedLines.add(vertices)
                    }
                    continue
                }

                val body = mutableListOf<Pair<Int, String>>()
                while (true) {
                    val next = readPair() ?: break
                    if (next.first == 0) { pendingPair = next; break }
                    body.add(next)
                }

                // Legacy POLYLINE stores each coordinate as a separate VERTEX
                // entity. Stream those records one at a time; don't retain a
                // second entity tree containing every vertex.
                if (type == "POLYLINE") {
                    val layer = body.firstOrNull { it.first == 8 }?.second?.ifBlank { "0" } ?: "0"
                    val elevation = body.firstOrNull { it.first == 30 }?.second?.toDoubleOrNull() ?: 0.0
                    val flags = body.firstOrNull { it.first == 70 }?.second?.toIntOrNull() ?: 0
                    val vertices = mutableListOf<Vertex>()
                    while (true) {
                        val next = takePair() ?: break
                        if (next.first != 0 || !next.second.equals("VERTEX", true)) {
                            if (next.first == 0 && next.second.equals("SEQEND", true)) {
                                while (true) {
                                    val tail = readPair() ?: break
                                    if (tail.first == 0) { pendingPair = tail; break }
                                }
                            } else pendingPair = next
                            break
                        }
                        var x: Double? = null
                        var y: Double? = null
                        var z = elevation
                        while (true) {
                            val part = readPair() ?: break
                            if (part.first == 0) { pendingPair = part; break }
                            when (part.first) {
                                10 -> x = part.second.toDoubleOrNull()
                                20 -> y = part.second.toDoubleOrNull()
                                30 -> z = part.second.toDoubleOrNull() ?: z
                            }
                        }
                        if (x != null && y != null) vertices.add(directVertex(x!!, y!!, z, layer))
                    }
                    if (vertices.size >= 2) {
                        if ((flags and 1) != 0 && vertices.first() != vertices.last()) vertices.add(vertices.first())
                        importedLines.add(vertices)
                    }
                    continue
                }

                emit(DxfEntity(type, body), Affine(), 0)
            }
        }
        try { entitiesTempFile.delete() } catch (_: Exception) { }
        if (importedPoints.isEmpty() && importedLines.isEmpty() && importedTexts.isEmpty() && importedHatches.isEmpty()) {
            throw Exception("در بخش ENTITIES هیچ عارضه قابل‌نمایشی پیدا نشد. فایل باینری یا عوارض خاص پشتیبانی‌نشده ممکن است نیاز به تبدیل به DXF ASCII داشته باشد.")
        }
        // Parsing above is worker-thread only. Commit the completed drawing atomically on UI.
        runOnUiThread {
            points.addAll(importedPoints)
            lines.addAll(importedLines)
            dxfTexts.addAll(importedTexts)
            dxfHatches.addAll(importedHatches)
            persistPoints()
            refresh()
            plot.resetView()
            status.text = "DXF وارد شد | نقاط: ${importedPoints.size} | خطوط: ${importedLines.size} | متن‌ها: ${importedTexts.size} | هاشورها: ${importedHatches.size}"
        }
    }

    private var latestGpsLocation: Location? = null
    private var gpsLocationListener: LocationListener? = null
    private var gpsTrackingEnabled: Boolean = false

    private fun openGpsMap() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), GPS_PERMISSION)
            return
        }
        showGpsIndicator()
    }

    // Start live GPS tracking on the existing CAD canvas; no second map or imagery.
    private fun showGpsIndicator() {
        gpsTrackingEnabled = true
        plot.visibility = View.VISIBLE
        plot.beginPhoneGpsTracking()
        startGpsUpdates()
        status.text = "GPS فعال شد؛ موقعیت زنده روی نقشه نمایش داده می‌شود. برای توقف از «غیرفعال‌سازی GPS گوشی» استفاده کن."
    }

    private fun stopGpsTracking() {
        gpsTrackingEnabled = false
        stopGpsUpdates()
        latestGpsLocation = null
        plot.endPhoneGpsTracking()
        status.text = "GPS غیرفعال شد؛ دریافت موقعیت و دنبال‌کردن خودکار نقشه متوقف شد."
    }

    private fun showCadView() {
        plot.visibility = View.VISIBLE
        status.text = "نمای نقشه‌برداری CAD"
    }

    private fun startGpsUpdates() {
        val manager = getSystemService(LOCATION_SERVICE) as LocationManager
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                latestGpsLocation = location
                plot.updatePhoneGps(location)
                status.text = if (plot.phoneGpsIsCompatibleWithDrawing()) {
                    "GPS زنده فعال | UTM زون ${plot.phoneGpsZoneLabel()} | نقطه آبی روی CAD"
                } else {
                    "GPS دریافت شد، اما مختصات DXF با UTM موقعیت گوشی هم‌خوان نیست؛ برای انطباق، نقشه باید مختصات جغرافیایی/UTM معتبر داشته باشد."
                }
            }
        }
        gpsLocationListener?.let { try { manager.removeUpdates(it) } catch (_: Exception) {} }
        gpsLocationListener = listener
        try {
            // Prefer the handset's actual GPS fix. Use network location only when
            // Android has granted coarse location but not fine/GNSS location.
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                manager.getLastKnownLocation(LocationManager.GPS_PROVIDER)?.let {
                    latestGpsLocation = it
                    plot.updatePhoneGps(it)
                }
                manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 1f, listener)
            } else if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                manager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)?.let {
                    latestGpsLocation = it
                    plot.updatePhoneGps(it)
                }
                manager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 2000L, 2f, listener)
            }
        } catch (_: SecurityException) {
            status.text = "برای ردیابی موقعیت گوشی، مجوز مکان لازم است."
        }
    }

    private fun stopGpsUpdates() {
        val manager = getSystemService(LOCATION_SERVICE) as LocationManager
        gpsLocationListener?.let { try { manager.removeUpdates(it) } catch (_: Exception) {} }
        gpsLocationListener = null
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == GPS_PERMISSION) {
            if (grantResults.any { it == PackageManager.PERMISSION_GRANTED }) showGpsIndicator()
            else status.text = "برای نمایش موقعیت گوشی، مجوز GPS لازم است."
        }
    }

    /**
     * Layer controls from the Fast DWG learning workspace, applied to the
     * production Surveying Pro PlotView. This keeps DXF import and survey
     * geometry in the same drawing instead of opening the demo's separate,
     * simplified DXF parser.
     */
    private fun showCadLayerManager() {
        val layers = plot.availableLayers()
        if (layers.isEmpty()) {
            status.text = "هنوز لایه‌ای برای مدیریت در نقشه وجود ندارد."
            Toast.makeText(this, "ابتدا یک فایل DXF وارد کن.", Toast.LENGTH_SHORT).show()
            return
        }
        val checked = BooleanArray(layers.size) { index ->
            plot.isLayerVisible(layers[index])
        }
        AlertDialog.Builder(this)
            .setTitle("مدیریت لایه‌های CAD")
            .setMultiChoiceItems(layers.toTypedArray(), checked) { _, which, visible ->
                plot.setLayerVisibility(layers[which], visible)
            }
            .setNeutralButton("روشن‌کردن همه") { _, _ ->
                layers.forEach { plot.setLayerVisibility(it, true) }
            }
            .setPositiveButton("بستن", null)
            .show()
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
        // File parsing and serialization must never run on Android's UI thread.
        when (requestCode) {
            PICK_GSI, PICK_DXF -> {
                status.text = if (requestCode == PICK_DXF) "در حال خواندن و پردازش DXF در پس‌زمینه…" else "در حال خواندن فایل GSI در پس‌زمینه…"
                thread(name = "survey-file-import") {
                    try {
                        if (requestCode == PICK_DXF) importDxf(uri) else importGsi(uri)
                    } catch (e: Exception) {
                        runOnUiThread {
                            status.text = "خطا در ورود فایل: ${e.message ?: "نامشخص"}"
                        }
                    }
                }
            }
            SAVE_CSV, SAVE_DXF -> {
                status.text = "در حال آماده‌سازی خروجی در پس‌زمینه…"
                thread(name = "survey-file-export") {
                    try {
                        val content = if (requestCode == SAVE_CSV) makeCsv() else makeDxf()
                        contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use {
                            it.write(content)
                        } ?: throw Exception("امکان نوشتن در محل انتخاب‌شده وجود ندارد.")
                        runOnUiThread { status.text = "فایل با موفقیت ذخیره شد." }
                    } catch (e: Exception) {
                        runOnUiThread { status.text = "خطا در خروجی: ${e.message ?: "نامشخص"}" }
                    }
                }
            }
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
            runOnUiThread { status.text = "در فایل AA هیچ رکورد کامل دارای شناسه Word 11 و مختصات 81/82/83 پیدا نشد." }
            return
        }
        runOnUiThread {
            points.addAll(imported)
            persistPoints()
            surfaceControlActive = false
            refresh()
            plot.resetView()
            status.text = "${imported.size} نقطه از AA.gsi ثبت شد | مجموع نقاط: ${points.size}"
        }
    }
    private fun newDrawing() {
        // Save the current document first; a new map must never inherit its geometry.
        saveActiveDrawing()
        val nextNumber = (drawings.size + 1).coerceAtLeast(1)
        val doc = DrawingDocument(
            id = java.util.UUID.randomUUID().toString(),
            name = "نقشه $nextNumber"
        )
        drawings.add(doc)
        activateDrawing(doc.id)
        // Hard reset the active drawing collections as a final guard against stale overlays.
        points.clear()
        lines.clear()
        activeLine.clear()
        designSurface = null
        plot.clearDrawingState()
        refresh()
        plot.resetView()
        boundaryInfoPanel.text = "باندری"
        boundaryInfoPanel.visibility = View.VISIBLE
        boundaryCancelButton.visibility = View.GONE
        status.text = "نقشه جدید و خالی ساخته شد؛ نقشه‌های قبلی محفوظ هستند."
        rebuildDrawingTabs()
    }

    private fun rebuildDrawingTabs() {
        if (!::drawingTabsRow.isInitialized) return
        drawingTabsRow.removeAllViews()
        drawings.filter { it.isOpen }.forEach { doc ->
            val active = doc.id == activeDrawingId
            val tab = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(7), 0, dp(4), 0)
                background = GradientDrawable().apply {
                    setColor(if (active) Color.rgb(22, 111, 130) else Color.rgb(29, 43, 61))
                    cornerRadius = dp(8).toFloat()
                    setStroke(dp(1), if (active) Color.rgb(70, 220, 205) else Color.rgb(62, 83, 105))
                }
            }
            val title = TextView(this).apply {
                text = (if (active) "● " else "") + doc.name
                textSize = 12f
                setTextColor(Color.WHITE)
                maxLines = 1
                setPadding(dp(5), dp(8), dp(7), dp(8))
                setOnClickListener { if (!active) activateDrawing(doc.id) }
            }
            tab.addView(title)
            val close = TextView(this).apply {
                text = "×"
                textSize = 19f
                gravity = Gravity.CENTER
                setTextColor(Color.rgb(255, 190, 190))
                contentDescription = "بستن ${doc.name}"
                setPadding(dp(6), 0, dp(5), 0)
                setOnClickListener { closeDrawingTab(doc.id) }
            }
            tab.addView(close, LinearLayout.LayoutParams(dp(30), dp(34)))
            drawingTabsRow.addView(tab, LinearLayout.LayoutParams(-2, dp(36)).apply { rightMargin = dp(5) })
        }
        val add = TextView(this).apply {
            text = "+"
            textSize = 23f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.rgb(35, 115, 92)); cornerRadius = dp(8).toFloat()
            }
            contentDescription = "نقشه جدید"
            setOnClickListener { newDrawing() }
        }
        drawingTabsRow.addView(add, LinearLayout.LayoutParams(dp(42), dp(36)))
    }

    private fun closeDrawingTab(id: String) {
        val closing = drawings.firstOrNull { it.id == id && it.isOpen } ?: return
        val next = if (id == activeDrawingId) drawings.firstOrNull { it.id != id && it.isOpen } else null
        if (id == activeDrawingId && next == null) {
            status.text = "حداقل یک زبانه باید باز بماند؛ برای نقشه جدید از «+» استفاده کن."
            return
        }
        AlertDialog.Builder(this)
            .setTitle("بستن زبانه نقشه")
            .setMessage("زبانه «${closing.name}» بسته شود؟ خود نقشه حذف نمی‌شود و از مدیریت نقشه‌ها دوباره قابل بازکردن است.")
            .setNegativeButton("انصراف", null)
            .setPositiveButton("بستن") { _, _ ->
                if (id == activeDrawingId) saveActiveDrawing()
                closing.isOpen = false
                if (next != null) activateDrawing(next.id)
                persistDrawings()
                rebuildDrawingTabs()
                status.text = "زبانه «${closing.name}» بسته شد؛ برای بازکردن دوباره از مدیریت نقشه‌ها استفاده کن."
            }
            .show()
    }

    private fun showDrawingManager() {
        saveActiveDrawing()
        if (drawings.isEmpty()) {
            val first = DrawingDocument(java.util.UUID.randomUUID().toString(), "نقشه 1")
            drawings.add(first)
            activeDrawingId = first.id
        }
        val labels = drawings.map { doc ->
            val activeMark = if (doc.id == activeDrawingId) "  ✓ فعال" else if (doc.isOpen) "  ● باز" else "  (بسته)"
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
                    rebuildDrawingTabs()
                    status.text = "نام نقشه به «$name» تغییر کرد."
                }
            }
            .show()
    }

    private fun activateDrawing(id: String) {
        saveActiveDrawing()
        val doc = drawings.firstOrNull { it.id == id } ?: return
        doc.isOpen = true
        loadingDrawing = true
        activeDrawingId = doc.id
        points.clear(); points.addAll(doc.points)
        lines.clear(); doc.lines.forEach { lines.add(it.toMutableList()) }
        activeLine = doc.activeLine.toMutableList()
        designSurface = doc.surface
        dxfTexts.clear(); dxfTexts.addAll(doc.texts)
        dxfHatches.clear(); dxfHatches.addAll(doc.hatches)
        alignmentGroupIndices.clear()
        alignmentGroupLineIndices.clear()
        alignmentGroupCadEntityIndices.clear()
        alignmentGroupIncludesActiveLine = false
        alignPicked.clear()
        // Clipboard is app-wide: keep it when switching drawing documents.
        buffer.clear()
        pendingGsiRecord.clear()
        surfaceControlActive = false
        plot.clearPastePreview()
        plot.clearDrawingState()
        plot.setCadEntities(doc.cadEntities)
        plot.restoreLayerVisibility(doc.layerVisibility)
        plot.alignRubberAnchor = null
        plot.alignInstruction = ""
        plot.mode = PlotView.Mode.POINTS
        autoLineEnabled = false
        drawMode = DrawMode.POINTS
        loadingDrawing = false
        persistDrawings()
        persistPoints()
        refresh()
        val savedViewport = doc.viewport
        if (savedViewport != null) plot.restoreViewportState(savedViewport) else plot.resetView()
        rebuildDrawingTabs()
        status.text = "نقشه «${doc.name}» فعال شد | نقاط: ${points.size} | خطوط: ${lines.size}"
    }

    private fun saveActiveDrawing() {
        if (loadingDrawing || activeDrawingId.isBlank()) return
        val doc = drawings.firstOrNull { it.id == activeDrawingId } ?: return
        doc.points.clear(); doc.points.addAll(points)
        doc.lines.clear(); lines.forEach { doc.lines.add(it.toMutableList()) }
        doc.activeLine.clear(); doc.activeLine.addAll(activeLine)
        doc.surface = designSurface
        doc.texts.clear(); doc.texts.addAll(dxfTexts)
        doc.hatches.clear(); doc.hatches.addAll(dxfHatches)
        doc.cadEntities.clear(); doc.cadEntities.addAll(plot.allCadEntities())
        doc.viewport = plot.captureViewportState()
        doc.layerVisibility.clear(); doc.layerVisibility.putAll(plot.captureLayerVisibility())
        persistDrawings()
    }

    private fun persistDrawings() {
        if (loadingDrawing) return
        // Copy mutable UI state now; JSON encoding and disk scheduling happen
        // serially on a worker so large DXFs cannot freeze the map screen.
        if (activeDrawingId.isNotBlank()) {
            val active = drawings.firstOrNull { it.id == activeDrawingId }
            if (active != null) {
                active.points.clear(); active.points.addAll(points)
                active.lines.clear(); lines.forEach { active.lines.add(it.toMutableList()) }
                active.activeLine.clear(); active.activeLine.addAll(activeLine)
                active.surface = designSurface
                active.texts.clear(); active.texts.addAll(dxfTexts)
                active.hatches.clear(); active.hatches.addAll(dxfHatches)
                active.cadEntities.clear(); active.cadEntities.addAll(plot.allCadEntities())
                active.viewport = plot.captureViewportState()
                active.layerVisibility.clear(); active.layerVisibility.putAll(plot.captureLayerVisibility())
            }
        }
        val snapshot = drawings.map { doc ->
            DrawingDocument(
                doc.id, doc.name,
                doc.points.toMutableList(),
                doc.lines.map { it.toMutableList() }.toMutableList(),
                doc.activeLine.toMutableList(),
                doc.surface,
                doc.texts.toMutableList(),
                doc.hatches.map { it.copy(boundary = it.boundary.toList()) }.toMutableList(),
                doc.cadEntities.toMutableList(),
                doc.viewport,
                doc.layerVisibility.toMutableMap(),
                doc.isOpen
            )
        }
        val savedActiveId = activeDrawingId
        persistenceExecutor.execute {
            val array = JSONArray()
            snapshot.forEach { doc ->
                val obj = JSONObject()
                obj.put("id", doc.id); obj.put("name", doc.name); obj.put("open", doc.isOpen)
                val pa = JSONArray()
                doc.points.forEach { p -> pa.put(JSONObject().apply {
                    put("id", p.id); put("e", p.e); put("n", p.n); put("h", p.h)
                    put("raw", p.raw); put("description", p.description); put("color", p.color)
                }) }
                obj.put("points", pa)
                fun vertexJson(v: Vertex) = JSONObject().apply { put("e",v.e); put("n",v.n); put("h",v.h); put("color",v.color); put("layer",v.layer) }
                val la = JSONArray()
                doc.lines.forEach { line -> val arr=JSONArray(); line.forEach { arr.put(vertexJson(it)) }; la.put(arr) }
                obj.put("lines", la)
                val aa = JSONArray(); doc.activeLine.forEach { aa.put(vertexJson(it)) }; obj.put("activeLine", aa)
                val ta = JSONArray()
                doc.texts.forEach { t -> ta.put(JSONObject().apply {
                    put("text",t.text); put("e",t.e); put("n",t.n); put("z",t.z); put("height",t.height)
                    put("rotation",t.rotation); put("widthFactor",t.widthFactor); put("hAlign",t.horizontalAlign)
                    put("vAlign",t.verticalAlign); put("color",t.color); put("layer",t.layer)
                }) }
                obj.put("texts",ta)
                val ha = JSONArray()
                doc.hatches.forEach { h -> ha.put(JSONObject().apply {
                    val ba=JSONArray(); h.boundary.forEach { ba.put(vertexJson(it)) }; put("boundary",ba); val la=JSONArray(); h.loops.forEach { loop -> val l=JSONArray(); loop.forEach { l.put(vertexJson(it)) }; la.put(l) }; put("loops",la); put("angle",h.angle); put("spacing",h.spacing); put("color",h.color); put("layer",h.layer); put("solid",h.solid)
                }) }
                obj.put("hatches",ha)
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
                .putString("active_id", savedActiveId)
                .apply()
        }
    }

    private fun restoreDrawings() {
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
                val doc = DrawingDocument(obj.optString("id"), obj.optString("name", "نقشه ${i+1}"), isOpen = obj.optBoolean("open", true))
                val pa = obj.optJSONArray("points") ?: JSONArray()
                for (j in 0 until pa.length()) {
                    val p = pa.getJSONObject(j)
                    val px = p.optString("e").toDoubleOrNull()
                    val py = p.optString("n").toDoubleOrNull()
                    if (px != null && py != null && (px != 0.0 || py != 0.0)) {
                        doc.points.add(SurveyPoint(p.optString("id"),p.optString("e"),p.optString("n"),
                            p.optString("h"),p.optString("raw"),p.optString("description"),p.optInt("color", Color.rgb(255,171,64))))
                    }
                }
                fun readVertex(v: JSONObject) = Vertex(v.optDouble("e"),v.optDouble("n"),v.optDouble("h"),v.optInt("color", Color.rgb(52,164,255)),v.optString("layer","0"))
                val la = obj.optJSONArray("lines") ?: JSONArray()
                for (j in 0 until la.length()) {
                    val arr = la.optJSONArray(j) ?: JSONArray()
                    val line = mutableListOf<Vertex>()
                    for (k in 0 until arr.length()) line.add(readVertex(arr.getJSONObject(k)))
                    doc.lines.add(line)
                }
                val aa = obj.optJSONArray("activeLine") ?: JSONArray()
                for (j in 0 until aa.length()) doc.activeLine.add(readVertex(aa.getJSONObject(j)))
                val ta = obj.optJSONArray("texts") ?: JSONArray()
                for (j in 0 until ta.length()) {
                    val t=ta.getJSONObject(j)
                    doc.texts.add(DxfText(t.optString("text"),t.optDouble("e"),t.optDouble("n"),t.optDouble("z"),
                        t.optDouble("height",1.0),t.optDouble("rotation"),t.optDouble("widthFactor",1.0),
                        t.optInt("hAlign"),t.optInt("vAlign"),t.optInt("color",Color.WHITE),t.optString("layer","0")))
                }
                val ha = obj.optJSONArray("hatches") ?: JSONArray()
                for (j in 0 until ha.length()) {
                    val h=ha.getJSONObject(j); val ba=h.optJSONArray("boundary") ?: JSONArray()
                    val boundary=(0 until ba.length()).map { readVertex(ba.getJSONObject(it)) }
                    val la=h.optJSONArray("loops")
                    val loops=if(la!=null && la.length()>0) (0 until la.length()).map { li ->
                        val l=la.getJSONArray(li); (0 until l.length()).map { readVertex(l.getJSONObject(it)) }
                    }.filter { it.size>=3 } else listOf(boundary)
                    if(boundary.size>=3) doc.hatches.add(HatchRegion(boundary,h.optDouble("angle"),h.optDouble("spacing",1.0),
                        h.optInt("color",Color.rgb(190,150,235)),h.optString("layer","0"),loops,h.optBoolean("solid",false)))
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
            active.isOpen = true
            points.clear(); points.addAll(active.points)
            lines.clear(); active.lines.forEach { lines.add(it.toMutableList()) }
            activeLine = active.activeLine.toMutableList()
            designSurface = active.surface
        } catch (_: Exception) {
            drawings.clear()
            points.clear()
            restorePoints()
            val first = DrawingDocument(java.util.UUID.randomUUID().toString(), "نقشه 1", points.toMutableList())
            drawings.add(first); activeDrawingId = first.id
            persistDrawings()
            status.text = "بازیابی فهرست نقشه‌ها ناموفق بود؛ نقشه قبلی در نقشه ۱ نگهداری شد."
        }
    }

    private fun addVertex(vertex: Vertex) {
        // جلوگیری از افزودن دوباره همان رأس پشت سر هم
        val previous = activeLine.lastOrNull()
        if (previous == null || previous.e != vertex.e || previous.n != vertex.n) {
            activeLine.add(vertex)
            // PlotView keeps its own immutable drawing snapshot; refresh it now
            // so every confirmed segment appears immediately, not only on Finish.
            plot.setData(points, lines, activeLine, designSurface)
        }
        persistDrawings()
        updatePolylineLengthPanel()
        status.text = if (plot.mode == PlotView.Mode.POLYLINE) {
            "رأس‌های پلی‌لاین: ${activeLine.size} — برای پایان و ذخیره، ضربدر کادر پایین صفحه را بزن."
        } else {
            "رأس‌های خط جاری: ${activeLine.size} — برای پایان خط از ابزار مربوطه استفاده کن."
        }
    }

    private fun undoPolylineVertex() {
        if (activeLine.isEmpty()) {
            status.text = "رأسی برای بازگشت وجود ندارد."
            return
        }
        activeLine.removeAt(activeLine.lastIndex)
        plot.setData(points, lines, activeLine, designSurface)
        persistDrawings()
        updatePolylineLengthPanel()
        status.text = "آخرین رأس پلی‌لاین برگشت داده شد؛ " + activeLine.size + " رأس باقی ماند."
    }

    private fun updatePolylineLengthPanel() {
        if (!::polylineLengthText.isInitialized) return
        var totalLength = 0.0
        for (index in 1 until activeLine.size) {
            val previous = activeLine[index - 1]
            val current = activeLine[index]
            totalLength += hypot(current.e - previous.e, current.n - previous.n)
        }
        polylineLengthText.text = "طول: ${String.format(Locale.US, "%.3f", totalLength)} m"
    }

    private fun finishLine() {
        autoLineEnabled = false
        if (activeLine.size >= 2) lines.add(activeLine.toMutableList())
        val count = activeLine.size
        activeLine = mutableListOf()
        if (::polylineLengthPanel.isInitialized) polylineLengthPanel.visibility = View.GONE
        plot.setData(points, lines, activeLine, designSurface)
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
        plot.setData(points, lines, activeLine)
        persistDrawings()
        status.text = "محدوده بسته شد."
    }

    private fun undo() {
        when {
            activeLine.isNotEmpty() -> activeLine.removeAt(activeLine.lastIndex)
            lines.isNotEmpty() -> lines.removeAt(lines.lastIndex)
        }
        plot.setData(points, lines, activeLine)
        updatePolylineLengthPanel()
        status.text = "آخرین رأس یا خط برگشت داده شد."
    }

    private fun refresh() {
        // Persistence is scheduled by editing operations; never serialize the
        // entire drawing as a side effect of a visual refresh.
        pointList.text = points.takeLast(80).joinToString("\n") {
            "●  ${it.id}  |  X=${formatMeters(it.east())}  Y=${formatMeters(it.north())}  Z=${formatMeters(it.elev())}" + if (it.description.isNotBlank()) " | ${it.description}" else ""
        }
        // Publish every geometry family together: survey + CAD + surface.
        plot.setDocument(points, lines, activeLine, designSurface, dxfTexts, dxfHatches)
        status.text = "تعداد نقاط: ${points.size} | خطوط تمام‌شده: ${lines.size} | متن‌ها: ${dxfTexts.size} | هاشورها: ${dxfHatches.size}"
    }

    private var cruiseSourceLine: List<Vertex>? = null
    private var cruiseStartProjection: CruiseOffsetGeometry.Projection? = null
    private var cruiseRoute: List<Vertex>? = null

    private fun updateCruisePreview(cursor: Vertex) {
        // Offset cursor is rail-snapped during movement, not only after the tap.
        // This is shared by the optional Offset picker and the route-start picker.
        if (plot.mode == PlotView.Mode.CRUISE_PICK ||
            plot.mode == PlotView.Mode.CRUISE_TRACE_START) {
            val candidate = plot.nearestCruiseLineAt(cursor)
            val snapped = candidate?.let { source ->
                CruiseOffsetGeometry.project(
                    CruiseOffsetGeometry.Point(cursor.e, cursor.n),
                    source.map { CruiseOffsetGeometry.Point(it.e, it.n) }
                )?.point?.let { p ->
                    val template = source.first()
                    Vertex(p.x, p.y, template.h, template.color, template.layer)
                }
            }
            plot.setCruiseOverlay(snapped ?: cursor, emptyList())
            return
        }
        if (plot.mode == PlotView.Mode.CRUISE_TRACE_END) {
            val source = cruiseSourceLine ?: return
            val start = cruiseStartProjection ?: return
            val end = CruiseOffsetGeometry.project(
                CruiseOffsetGeometry.Point(cursor.e, cursor.n),
                source.map { CruiseOffsetGeometry.Point(it.e, it.n) }
            ) ?: return
            val route = CruiseOffsetGeometry.sliceBetween(
                source.map { CruiseOffsetGeometry.Point(it.e, it.n) }, start, end
            )
            val template = source.first()
            val preview = route.map { Vertex(it.x, it.y, template.h, template.color, template.layer) }
            val travelled = route.zipWithNext().sumOf { (a, b) -> hypot(b.x - a.x, b.y - a.y) }
            plot.setCruiseOverlay(
                Vertex(start.point.x, start.point.y, template.h, template.color, template.layer),
                preview,
                "طول حرکت: ${String.format(Locale.US, "%.2f", travelled)} متر"
            )
        }
    }


    // Parcel split command: independent selection and picking modes; source geometry is never edited.
    private var splitBoundary: List<Vertex>? = null
    private var splitPointStart: Vertex? = null
    private var splitCount = 0
    private var splitManual = false
    private var experimentalManualSplitActive = false
    // Isolated Parcel Banding workflow; legacy split state remains independent.
    private var parcelBandingActive = false
    private var splitRequestedWidth = 0.0
    private var splitMinimumWidth = 0.0
    private var splitTargetArea = 0.0
    private var splitAxisE = 0.0
    private var splitAxisN = 0.0
    private var smartParcelLayoutActive = false
    private var smartParcelLayoutMethod = 0
    private var smartParcelLayoutDirection = SmartParcelLayoutGeometry.Direction.DEPTH
    private var smartParcelBaseline: List<Vertex> = emptyList()

    private fun startBoundarySelection() {
        smartParcelLayoutActive = false
        splitBoundary = null
        splitPointStart = null
        plot.snapEnabled = true
        boundaryInfoPanel.text = "باندری فعال"
        boundaryInfoPanel.visibility = View.VISIBLE
        boundaryCancelButton.visibility = View.VISIBLE
        boundaryUndoButton.visibility = View.VISIBLE
        plot.startBoundaryTrace()
        status.text = "اسنپ باندری به‌صورت خودکار فعال است؛ نقطه شروع را روی LINE یا POLYLINE انتخاب کن."
    }

    private fun startAutoBoundary() {
        smartParcelLayoutActive = false
        splitBoundary = null
        splitPointStart = null
        boundaryCancelButton.visibility = View.GONE
        boundaryUndoButton.visibility = View.GONE
        boundaryInfoPanel.text = "باندری اتوماتیک: داخل محدوده لمس کن"
        boundaryInfoPanel.visibility = View.VISIBLE
        plot.startAutoBoundaryPick()
        status.text = "داخل یک محدوده بسته لمس کن تا مرز واقعی آن به‌صورت پلی‌لاین مستقل ساخته شود."
    }

    private fun startSmartParcelLayout() {
        smartParcelLayoutActive = true
        smartParcelBaseline = emptyList()
        splitBoundary = null
        splitPointStart = null
        boundaryCancelButton.visibility = View.GONE
        boundaryUndoButton.visibility = View.GONE
        boundaryInfoPanel.text = "تشخیص پارسل: داخل محدوده زمین کلیک کن"
        boundaryInfoPanel.visibility = View.VISIBLE
        plot.startAutoBoundaryPick()
        status.text = "داخل پارسل موردنظر کلیک کن؛ کوچک‌ترین مرز بسته‌ای که نقطه را دربر می‌گیرد انتخاب می‌شود."
    }

    private fun startExperimentalManualSplit() {
        experimentalManualSplitActive = true
        smartParcelLayoutActive = false
        splitManual = true
        startSplitCommand()
        status.text = "تفکیک آزمایشی: مرز زمین را انتخاب کن."
    }

    private fun startParcelBanding() {
        parcelBandingActive = true
        plot.parcelBandingCursor = true
        smartParcelLayoutActive = false
        experimentalManualSplitActive = false
        splitManual = true
        splitBoundary = null
        splitPointStart = null
        smartParcelBaseline = emptyList()
        plot.setSplitPickBoundary(null)
        boundaryCancelButton.visibility = View.GONE
        boundaryUndoButton.visibility = View.GONE
        boundaryInfoPanel.text = "پارسل‌بندی: داخل محدوده بسته زمین لمس کن"
        boundaryInfoPanel.visibility = View.VISIBLE
        plot.startAutoBoundaryPick()
        status.text = "پارسل‌بندی مستقل فعال شد؛ ابتدا داخل مرز بسته زمین لمس کن."
    }

    private fun startSplitCommand() {
        smartParcelLayoutActive = false
        splitBoundary = null
        splitPointStart = null
        boundaryCancelButton.visibility = View.GONE
        boundaryUndoButton.visibility = View.GONE
        boundaryInfoPanel.text = "تشخیص پارسل: داخل محدوده زمین کلیک کن"
        boundaryInfoPanel.visibility = View.VISIBLE
        plot.startAutoBoundaryPick()
        status.text = "داخل پارسل موردنظر کلیک کن؛ مرز بسته واقعی آن به‌صورت باندری مستقل ساخته و برای تفکیک انتخاب می‌شود."
    }

    private fun onSplitBoundaryChosen(raw: List<Vertex>) {
        val boundary = raw.toMutableList()
        if (boundary.size < 4 ||
            hypot(boundary.first().e - boundary.last().e, boundary.first().n - boundary.last().n) > 1e-6) {
            status.text = "برای تفکیک، دقیقاً یک مرز بسته را انتخاب کن؛ اگر چند مرز داخل کادر است، کادر را کوچک‌تر کن."
            plot.mode = PlotView.Mode.POINTS
            return
        }
        boundary.removeAt(boundary.lastIndex)
        if (boundary.size < 3 || SplitGeometry.area(boundary) <= 1e-8) {
            status.text = "مرز بسته انتخاب‌شده مساحت معتبر ندارد."
            plot.mode = PlotView.Mode.POINTS
            return
        }
        splitBoundary = boundary
        if (parcelBandingActive) {
            beginSplitAxisPick()
            status.text = "دو نقطه برای تعیین آزیموت جهت پارسل‌بندی انتخاب کن."
            return
        }
        if (experimentalManualSplitActive) {
            splitManual = true
            beginSplitAxisPick()
            return
        }
        if (smartParcelLayoutActive) {
            AlertDialog.Builder(this).setTitle("روش تفکیک هوشمند")
                .setItems(arrayOf(
                    "عرض قطعه در امتداد ضلع مبنا",
                    "عمق قطعه؛ برش‌های موازی ضلع مبنا",
                    "مساحت هدف هر قطعه"
                )) { _, which ->
                    smartParcelLayoutMethod = which
                    beginSplitAxisPick()
                }.setNegativeButton("لغو") { _, _ ->
                    smartParcelLayoutActive = false
                    plot.mode = PlotView.Mode.POINTS
                }.show()
            return
        }
        AlertDialog.Builder(this).setTitle("روش تفکیک")
            .setItems(arrayOf("تفکیک بصورت اتوماتیک", "تفکیک بصورت دستی")) { _, which ->
                splitManual = which == 1
                if (splitManual) beginSplitAxisPick() else askSplitCount()
            }.setNegativeButton("لغو") { _, _ -> plot.mode = PlotView.Mode.POINTS }.show()
    }

    private fun askSplitCount() {
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = "تعداد قطعات"
            setTextColor(Color.BLACK)
        }
        AlertDialog.Builder(this).setTitle("تعداد تقسیم؟").setView(input)
            .setPositiveButton("ادامه") { _, _ ->
                val n = input.text.toString().toIntOrNull()
                if (n == null || n < 2 || n > 500) status.text = "تعداد قطعات باید بین ۲ تا ۵۰۰ باشد."
                else { splitCount = n; beginSplitAxisPick() }
            }.setNegativeButton("لغو", null).show()
    }

    private fun askManualWidth() {
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            hint = "عرض مبنا بر حسب متر"
            setTextColor(Color.BLACK)
        }
        AlertDialog.Builder(this).setTitle("عرض تفکیک").setView(input)
            .setPositiveButton("ادامه") { _, _ ->
                val w = input.text.toString().toDoubleOrNull()
                if (w == null || w <= 0.0) status.text = "عرض باید بزرگ‌تر از صفر باشد."
                else { splitRequestedWidth = w; calculateSplit(false) }
            }.setNegativeButton("لغو", null).show()
    }

    private fun askManualAzimuthChoice() {
        AlertDialog.Builder(this).setTitle("روش تفکیک دستی")
            .setItems(arrayOf(
                "تقسیم بر اساس آزیموت و مساحت",
                "تقسیم با عرض ثابت",
                "تفکیک آزمایشی: بر ثابت + مساحت هدف"
            )) { _, which ->
                when (which) {
                    0 -> askManualAzimuthParameters()
                    1 -> askManualWidth()
                    2 -> {
                        experimentalManualSplitActive = true
                        askExperimentalFrontageArea()
                    }
                }
            }.setNegativeButton("لغو") { _, _ -> plot.mode = PlotView.Mode.POINTS }.show()
    }

    private fun askManualAzimuthParameters() {
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(8), dp(18), 0) }
        val minWidthInput = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            hint = "حداقل عرض دلخواه (متر)؛ صفر = بدون محدودیت"
            setTextColor(Color.BLACK)
        }
        val areaInput = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            hint = "مساحت هدف هر قطعه (مترمربع)"
            setTextColor(Color.BLACK)
        }
        panel.addView(minWidthInput); panel.addView(areaInput)
        AlertDialog.Builder(this).setTitle("پارامترهای تفکیک آزیموتی").setView(panel)
            .setPositiveButton("محاسبه") { _, _ ->
                val minW = minWidthInput.text.toString().toDoubleOrNull()
                val target = areaInput.text.toString().toDoubleOrNull()
                if (minW == null || minW < 0.0 || target == null || target <= 0.0) {
                    status.text = "حداقل عرض باید صفر یا بیشتر و مساحت هدف باید بزرگ‌تر از صفر باشد."
                } else {
                    splitMinimumWidth = minW
                    splitTargetArea = target
                    calculateSplit(true)
                }
            }.setNegativeButton("لغو", null).show()
    }

    private fun beginSplitAxisPick() {
        splitPointStart = null
        if (smartParcelLayoutActive || experimentalManualSplitActive) {
            plot.startSplitBaselineDrawing()
            status.text = "نقاط آزیموت جهت تفکیک را انتخاب کن؛ مرکز کروزِر ۱۷۰ پیکسل بالاتر از انگشت است. با یک حرکت پیوسته روی خط یا پلی‌لاین مبنا برو و برای ثبت مسیر انگشت را رها کن."
            return
        }
        plot.setSplitPickBoundary(splitBoundary)
        plot.mode = PlotView.Mode.SPLIT_START
        status.text = "نقطه شروع جهت تفکیک را انتخاب کن."
    }

    private fun onSmartBaselineCompleted(path: List<Vertex>) {
        if (path.size < 2) {
            status.text = "مسیر مبنا باید حداقل دو نقطه داشته باشد."
            plot.startSplitBaselineDrawing()
            return
        }
        smartParcelBaseline = path
        splitPointStart = path.first()
        splitAxisE = path.last().e - path.first().e
        splitAxisN = path.last().n - path.first().n
        val length = path.zipWithNext().sumOf { (a,b) -> hypot(b.e-a.e,b.n-a.n) }
        AlertDialog.Builder(this).setTitle("تأیید مسیر مبنای تفکیک")
            .setMessage("مسیر دنبال‌شده با کروزِر، شامل ${path.size} رأس و طول واقعی ${String.format(Locale.US, "%.2f", length)} متر ثبت شود؟ تمام شکستگی‌ها حفظ می‌شوند.")
            .setPositiveButton("تأیید مسیر") { _, _ ->
                if (parcelBandingActive) {
                    askParcelBandingParameters()
                } else if (experimentalManualSplitActive) {
                    askExperimentalFrontageArea()
                } else if (smartParcelLayoutMethod == 0) {
                    smartParcelLayoutDirection = SmartParcelLayoutGeometry.Direction.FRONTAGE
                    askSmartParcelWidth("عرض هر قطعه در امتداد مسیر مبنا (متر)")
                } else if (smartParcelLayoutMethod == 1) {
                    smartParcelLayoutDirection = SmartParcelLayoutGeometry.Direction.DEPTH
                    askSmartParcelWidth("عمق هر قطعه نسبت به مسیر مبنا (متر)")
                } else {
                    AlertDialog.Builder(this).setTitle("جهت مساحت هدف")
                        .setItems(arrayOf("عرض در امتداد مسیر مبنا", "عمق نسبت به مسیر مبنا")) { _, which ->
                            smartParcelLayoutDirection = if (which == 0) SmartParcelLayoutGeometry.Direction.FRONTAGE
                                else SmartParcelLayoutGeometry.Direction.DEPTH
                            askSmartParcelTargetArea()
                        }.setNegativeButton("لغو") { _, _ -> smartParcelLayoutActive = false; plot.mode = PlotView.Mode.POINTS }.show()
                }
            }
            .setNegativeButton("ترسیم مجدد") { _, _ -> plot.startSplitBaselineDrawing(); status.text = "کروزِر را روی مسیر بر حرکت بده و دوباره با یک حرکت پیوسته ثبت کن." }
            .setNeutralButton("لغو") { _, _ ->
                smartParcelLayoutActive = false
                experimentalManualSplitActive = false
                if (parcelBandingActive) cancelParcelBanding()
                smartParcelBaseline = emptyList()
                plot.mode = PlotView.Mode.POINTS
            }
            .show()
    }

    private fun onSplitPointChosen(point: Vertex) {
        if (plot.mode == PlotView.Mode.SPLIT_START) {
            splitPointStart = point
            plot.mode = PlotView.Mode.SPLIT_END
            status.text = "نقطه پایان جهت تفکیک را انتخاب کن."
            return
        }
        if (plot.mode != PlotView.Mode.SPLIT_END) return
        val start = splitPointStart ?: return
        val dx = point.e - start.e
        val dy = point.n - start.n
        if (hypot(dx, dy) <= 1e-8) { status.text = "نقطه شروع و پایان باید متفاوت باشند."; return }
        splitAxisE = dx
        splitAxisN = dy
        if (parcelBandingActive) {
            plot.startSplitBaselineDrawing()
            status.text = "آزیموت ثبت شد؛ نقطه شروع را روی LINE/POLYLINE مبنا قرار بده و مسیر را با حرکت انگشت دنبال کن."
            return
        }
        if (smartParcelLayoutActive) {
            if (smartParcelLayoutMethod == 0) {
                smartParcelLayoutDirection = SmartParcelLayoutGeometry.Direction.FRONTAGE
                askSmartParcelWidth("عرض هر قطعه روی ضلع مبنا (متر)")
            } else if (smartParcelLayoutMethod == 1) {
                smartParcelLayoutDirection = SmartParcelLayoutGeometry.Direction.DEPTH
                askSmartParcelWidth("عمق هر قطعه، موازی ضلع مبنا (متر)")
            } else {
                AlertDialog.Builder(this).setTitle("مساحت هدف را در کدام جهت تنظیم کنم؟")
                    .setItems(arrayOf(
                        "محاسبه عرض در امتداد ضلع مبنا",
                        "محاسبه عمق موازی ضلع مبنا"
                    )) { _, which ->
                        smartParcelLayoutDirection = if (which == 0)
                            SmartParcelLayoutGeometry.Direction.FRONTAGE
                        else SmartParcelLayoutGeometry.Direction.DEPTH
                        askSmartParcelTargetArea()
                    }.setNegativeButton("لغو") { _, _ ->
                        smartParcelLayoutActive = false
                        plot.mode = PlotView.Mode.POINTS
                    }.show()
            }
        } else {
            if (experimentalManualSplitActive) askExperimentalFrontageArea()
            else if (splitManual) askManualAzimuthChoice() else calculateSplit(false)
        }
    }

    private fun askParcelBandingParameters() {
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(8), dp(18), 0) }
        val frontage = EditText(this).apply { inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL; hint = "عرض ثابت هر قطعه (متر)"; setTextColor(Color.BLACK) }
        val area = EditText(this).apply { inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL; hint = "مساحت هدف هر قطعه (مترمربع)"; setTextColor(Color.BLACK) }
        panel.addView(frontage); panel.addView(area)
        AlertDialog.Builder(this).setTitle("پارامترهای پارسل‌بندی").setView(panel)
            .setPositiveButton("ساخت پیش‌نمایش") { _, _ ->
                val w = frontage.text.toString().replace(',', '.').toDoubleOrNull()
                val a = area.text.toString().replace(',', '.').toDoubleOrNull()
                if (w == null || !w.isFinite() || w <= 0.0 || a == null || !a.isFinite() || a <= 0.0) { status.text = "عرض ثابت و مساحت هدف باید بزرگ‌تر از صفر باشند."; return@setPositiveButton }
                splitRequestedWidth = w; splitTargetArea = a; calculateSplit(true)
            }.setNegativeButton("لغو") { _, _ -> cancelParcelBanding() }.show()
    }

    private fun cancelParcelBanding() {
        parcelBandingActive = false; plot.parcelBandingCursor = false; splitBoundary = null; splitPointStart = null; smartParcelBaseline = emptyList()
        plot.setSplitPickBoundary(null); plot.splitReviewPiece = null; clearSplitReviewPanel(); plot.mode = PlotView.Mode.POINTS
        boundaryInfoPanel.visibility = View.GONE
        status.text = "پارسل‌بندی لغو شد؛ نقشه اصلی بدون تغییر ماند."
    }

    private fun askExperimentalFrontageArea() {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), 0)
        }
        val frontageInput = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            hint = "بر ثابت هر قطعه (متر)"
            setTextColor(Color.BLACK)
        }
        val areaInput = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            hint = "مساحت هدف هر قطعه (مترمربع)"
            setTextColor(Color.BLACK)
        }
        panel.addView(frontageInput)
        panel.addView(areaInput)
        AlertDialog.Builder(this).setTitle("تفکیک آزمایشی؛ بر ثابت و مساحت هدف")
            .setView(panel)
            .setPositiveButton("نمایش قطعات") { _, _ ->
                val frontage = frontageInput.text.toString().replace(',', '.').toDoubleOrNull()
                val target = areaInput.text.toString().replace(',', '.').toDoubleOrNull()
                if (frontage == null || !frontage.isFinite() || frontage <= 0.0 ||
                    target == null || !target.isFinite() || target <= 0.0) {
                    status.text = "بر و مساحت هدف باید عددهای بزرگ‌تر از صفر باشند."
                    return@setPositiveButton
                }
                splitRequestedWidth = frontage
                splitTargetArea = target
                calculateSplit(true)
            }.setNegativeButton("لغو") { _, _ ->
                experimentalManualSplitActive = false
                plot.mode = PlotView.Mode.POINTS
            }.show()
    }

    private fun askSmartParcelWidth(prompt: String) {
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            hint = prompt
            setTextColor(Color.BLACK)
        }
        AlertDialog.Builder(this).setTitle("اندازه قطعات").setView(input)
            .setPositiveButton("تولید قطعات") { _, _ ->
                val value = input.text.toString().replace(',', '.').toDoubleOrNull()
                if (value == null || !value.isFinite() || value <= 0.0) {
                    status.text = "اندازه باید عددی بزرگ‌تر از صفر باشد."
                    return@setPositiveButton
                }
                splitRequestedWidth = value
                calculateSplit(false)
            }.setNegativeButton("لغو") { _, _ ->
                smartParcelLayoutActive = false
                plot.mode = PlotView.Mode.POINTS
            }.show()
    }

    private fun askSmartParcelTargetArea() {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), 0)
        }
        val areaInput = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            hint = "مساحت هدف هر قطعه (مترمربع)"
            setTextColor(Color.BLACK)
        }
        val minWidthInput = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            hint = "حداقل عرض/عمق (متر)؛ صفر = بدون محدودیت"
            setTextColor(Color.BLACK)
        }
        panel.addView(areaInput)
        panel.addView(minWidthInput)
        AlertDialog.Builder(this).setTitle("تنظیم مساحت هدف").setView(panel)
            .setPositiveButton("محاسبه هوشمند") { _, _ ->
                val target = areaInput.text.toString().replace(',', '.').toDoubleOrNull()
                val minimum = minWidthInput.text.toString().replace(',', '.').toDoubleOrNull() ?: 0.0
                if (target == null || !target.isFinite() || target <= 0.0 ||
                    !minimum.isFinite() || minimum < 0.0) {
                    status.text = "مساحت هدف باید مثبت و حداقل عرض/عمق صفر یا بیشتر باشد."
                    return@setPositiveButton
                }
                splitTargetArea = target
                splitMinimumWidth = minimum
                calculateSplit(true)
            }.setNegativeButton("لغو") { _, _ ->
                smartParcelLayoutActive = false
                plot.mode = PlotView.Mode.POINTS
            }.show()
    }


    private fun calculateSplit(useAzimuthArea: Boolean, remainderDecisionHandled: Boolean = false) {
        val polygon = splitBoundary ?: return
        val pieces = if (parcelBandingActive) {
            if (smartParcelBaseline.size >= 2) PolylineParcelLayoutGeometry.fixedFrontageTargetArea(polygon, splitRequestedWidth, splitTargetArea, smartParcelBaseline) else null
        } else if (smartParcelLayoutActive) {
            if (smartParcelBaseline.size >= 2) {
                if (useAzimuthArea) PolylineParcelLayoutGeometry.targetArea(
                    polygon, splitTargetArea, splitMinimumWidth, smartParcelBaseline,
                    smartParcelLayoutDirection == SmartParcelLayoutGeometry.Direction.DEPTH
                ) else PolylineParcelLayoutGeometry.fixedWidth(
                    polygon, splitRequestedWidth, smartParcelBaseline,
                    smartParcelLayoutDirection == SmartParcelLayoutGeometry.Direction.DEPTH
                )
            } else null
        } else if (experimentalManualSplitActive) {
            if (smartParcelBaseline.size >= 2) PolylineParcelLayoutGeometry.fixedFrontageTargetArea(
                polygon, splitRequestedWidth, splitTargetArea, smartParcelBaseline
            ) else null
        } else if (!splitManual) {
            SplitGeometry.equalArea(polygon, splitCount, splitAxisE, splitAxisN)
        } else if (useAzimuthArea) {
            SplitGeometry.targetArea(polygon, splitTargetArea, splitMinimumWidth, splitAxisE, splitAxisN)
        } else {
            SplitGeometry.fixedWidth(polygon, splitRequestedWidth, splitAxisE, splitAxisN)
        }
        if (pieces.isNullOrEmpty() || pieces.size < 2) {
            smartParcelLayoutActive = false
            experimentalManualSplitActive = false
            if (parcelBandingActive) cancelParcelBanding()
            plot.mode = PlotView.Mode.POINTS
            status.text = "با این جهت یا مقادیر واردشده، تقسیم معتبر به دست نیامد؛ مرز اصلی بدون تغییر حفظ شد."
            return
        }

        // Keep the requested frontage fixed and ask how to handle any leftover area.
        if ((experimentalManualSplitActive || parcelBandingActive) && !remainderDecisionHandled) {
            val regularCount = pieces.count { !it.isRemainder }
            val remainder = pieces.lastOrNull()?.takeIf { it.isRemainder }
            if (remainder != null && regularCount > 0) {
                val totalArea = SplitGeometry.area(polygon)
                val redistributedTarget = totalArea / regularCount
                val message = "تعداد قطعات با مساحت هدف " +
                    String.format(Locale.US, "%.2f", splitTargetArea) + " مترمربع: " + regularCount +
                    "\nمساحت باقی‌مانده: " + String.format(Locale.US, "%.2f", remainder.area) + " مترمربع" +
                    "\nبر ثابت هر قطعه همان " + String.format(Locale.US, "%.2f", splitRequestedWidth) + " متر باقی می‌ماند."
                AlertDialog.Builder(this).setTitle("تعیین تکلیف مساحت باقی‌مانده")
                    .setMessage(message)
                    .setPositiveButton("سرشکن بین قطعات") { _, _ ->
                        if (redistributedTarget.isFinite() && redistributedTarget > 0.0) {
                            splitTargetArea = redistributedTarget
                            calculateSplit(true, true)
                        } else {
                            status.text = "سرشکن کردن مساحت باقی‌مانده ممکن نشد؛ مرز اصلی تغییر نکرد."
                        }
                    }
                    .setNegativeButton("یک قطعه مستقل") { _, _ -> calculateSplit(true, true) }
                    .setNeutralButton("لغو") { _, _ ->
                        smartParcelLayoutActive = false
                        experimentalManualSplitActive = false
                        plot.mode = PlotView.Mode.POINTS
                    }
                    .show()
                return
            }
        }

        // Nothing is written to the drawing until the user has reviewed every
        // proposed parcel. A rejection converts the entire unaccepted tail into
        // one final parcel, while previously accepted parcels remain unchanged.
        val accepted = ArrayList<SplitGeometry.Piece>()
        val rejected = ArrayList<SplitGeometry.Piece>()

        val commitPieces: (List<SplitGeometry.Piece>) -> Unit = { result ->
            val template = polygon.first()
            result.forEachIndexed { index, piece ->
                val rings = piece.components.ifEmpty { listOf(piece.vertices) }
                rings.forEach { ring ->
                    val created = ring.map { Vertex(it.e, it.n, it.h, template.color, template.layer) }.toMutableList()
                    if (created.size >= 3) {
                        created.add(created.first())
                        lines.add(created)
                    }
                }
                val measures = SplitGeometry.measurements(piece, splitAxisE, splitAxisN)
                if (measures != null) {
                    val areaText = String.format(Locale.US, "%.2f", piece.area)
                    val labelHeight = (minOf(measures.length, measures.width) * 0.05).coerceIn(0.15, 1.8)
                    dxfTexts.add(DxfText(
                        text = "قطعه ${index + 1} | مساحت ${areaText} m²",
                        e = measures.labelPoint.e,
                        n = measures.labelPoint.n,
                        z = measures.labelPoint.h,
                        height = labelHeight,
                        horizontalAlign = 1,
                        verticalAlign = 2,
                        color = Color.YELLOW,
                        layer = template.layer
                    ))
                }
            }
            plot.setData(points, lines, activeLine, designSurface)
            persistDrawings()
            clearSplitReviewPanel()
            plot.splitReviewPiece = null
            plot.mode = PlotView.Mode.POINTS
            val rows = result.mapIndexed { i, piece ->
                val m = SplitGeometry.measurements(piece, splitAxisE, splitAxisN)
                "قطعه " + (i + 1) + ": مساحت " + String.format(Locale.US, "%.2f", piece.area) +
                    " مترمربع، طول " + String.format(Locale.US, "%.2f", m?.length ?: 0.0) +
                    " متر، " + (if ((experimentalManualSplitActive || parcelBandingActive) && !piece.isRemainder) "بر ثابت " else "عرض ") +
                    String.format(Locale.US, "%.2f", if ((experimentalManualSplitActive || parcelBandingActive) && !piece.isRemainder) splitRequestedWidth else m?.width ?: 0.0) +
                    " متر، محیط " + String.format(Locale.US, "%.2f", piece.length) + " متر" +
                    if (piece.isRemainder) " (باقی‌مانده)" else ""
            }.joinToString("\n")
            AlertDialog.Builder(this).setTitle("گزارش نهایی تفکیک")
                .setMessage(rows + "\n\nمساحت کل: " + String.format(Locale.US, "%.2f", result.sumOf { it.area }) + " مترمربع")
                .setPositiveButton("تأیید", null).show()
            status.text = result.size.toString() + " قطعه ساخته شد؛ قطعات تأییدشده و باقی‌مانده ثبت شدند."
            splitBoundary = null
            splitPointStart = null
            smartParcelLayoutActive = false
            experimentalManualSplitActive = false
            parcelBandingActive = false
            plot.parcelBandingCursor = false
            plot.setSplitPickBoundary(null)
        }

        fun reviewNext(index: Int) {
            clearSplitReviewPanel()
            plot.splitReviewPiece = null
            if (index >= pieces.size) {
                if (parcelBandingActive && rejected.isNotEmpty()) {
                    val components = rejected.flatMap { it.components.ifEmpty { listOf(it.vertices) } }
                    val rest = SplitGeometry.Piece(components.first(), rejected.sumOf { it.area }, rejected.sumOf { it.length }, true, components)
                    commitPieces(accepted + rest)
                } else commitPieces(accepted)
                return
            }
            val candidate = pieces[index]
            plot.splitReviewPiece = candidate
            plot.invalidate()
            val measures = SplitGeometry.measurements(candidate, splitAxisE, splitAxisN)
            val areaText = String.format(Locale.US, "%.2f", candidate.area)
            val lengthText = String.format(Locale.US, "%.2f", measures?.length ?: 0.0)
            val reviewWidth = if ((experimentalManualSplitActive || parcelBandingActive) && !candidate.isRemainder)
                splitRequestedWidth else measures?.width ?: 0.0
            val widthText = String.format(Locale.US, "%.2f", reviewWidth)

            // Cardinal side report is derived from each actual edge in survey
            // East/North coordinates. Each edge length is retained separately.
            val reportRing = candidate.components.maxByOrNull { SplitGeometry.area(it) }
                ?: candidate.vertices
            val centerE = reportRing.map { it.e }.average()
            val centerN = reportRing.map { it.n }.average()
            val cardinal = linkedMapOf("شمال" to mutableListOf<String>(), "شرق" to mutableListOf<String>(),
                "جنوب" to mutableListOf<String>(), "غرب" to mutableListOf<String>())
            reportRing.indices.forEach { edgeIndex ->
                val a = reportRing[edgeIndex]
                val b = reportRing[(edgeIndex + 1) % reportRing.size]
                val midE = (a.e + b.e) * 0.5
                val midN = (a.n + b.n) * 0.5
                val side = if (abs(midN - centerN) >= abs(midE - centerE)) {
                    if (midN >= centerN) "شمال" else "جنوب"
                } else {
                    if (midE >= centerE) "شرق" else "غرب"
                }
                cardinal[side]?.add(String.format(Locale.US, "%.2f", hypot(b.e - a.e, b.n - a.n)))
            }
            status.text = cardinal.entries.joinToString(" | ") { (side, lengths) ->
                "$side: " + if (lengths.isEmpty()) "—" else lengths.joinToString(" + ") + " m"
            }

            // Keep the map visible: review controls are overlaid at the top of the map.
            val panel = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(7), dp(8), dp(7))
                background = GradientDrawable().apply {
                    setColor(Color.rgb(20, 35, 49))
                    cornerRadius = dp(12).toFloat()
                    setStroke(dp(1), Color.rgb(0, 190, 170))
                }
                elevation = dp(12).toFloat()
            }
            val details = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
            }
            details.addView(TextView(this).apply {
                text = "بررسی قطعه پیشنهادی ${accepted.size + 1}"
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
            })
            details.addView(TextView(this).apply {
                text = "مساحت: $areaText مترمربع | طول: $lengthText متر | عرض: $widthText متر"
                textSize = 12f
                setTextColor(Color.rgb(140, 245, 220))
            })
            panel.addView(details, LinearLayout.LayoutParams(0, -2, 1f))

            fun actionButton(label: String, color: Int, onClick: () -> Unit): Button =
                Button(this).apply {
                    text = label
                    textSize = 12f
                    isAllCaps = false
                    setTextColor(Color.WHITE)
                    backgroundTintList = android.content.res.ColorStateList.valueOf(color)
                    minWidth = dp(48)
                    minimumWidth = dp(48)
                    setPadding(dp(5), 0, dp(5), 0)
                    setOnClickListener { onClick() }
                }

            panel.addView(actionButton("تأیید تفکیک", Color.rgb(35, 145, 92)) {
                clearSplitReviewPanel()
                accepted.add(candidate)
                reviewNext(index + 1)
            }, LinearLayout.LayoutParams(dp(58), dp(46)).apply { leftMargin = dp(4) })

            panel.addView(actionButton("رد تفکیک", Color.rgb(185, 62, 67)) {
                clearSplitReviewPanel()
                if (parcelBandingActive) { rejected.add(candidate); reviewNext(index + 1); return@actionButton }
                val remainder = if (smartParcelLayoutActive || experimentalManualSplitActive) {
                    val tail = pieces.drop(index)
                    if (tail.isEmpty()) null else {
                        val components = tail.flatMap { it.components.ifEmpty { listOf(it.vertices) } }
                        SplitGeometry.Piece(
                            vertices = components.first(),
                            area = tail.sumOf { it.area },
                            length = tail.sumOf { it.length },
                            isRemainder = true,
                            components = components
                        )
                    }
                } else {
                    SplitGeometry.remainderAfterArea(
                        polygon, accepted.sumOf { it.area },
                        splitAxisE, splitAxisN
                    )
                }
                if (remainder == null || remainder.area <= 1e-8) {
                    status.text = "محاسبه هندسی باقی‌مانده ممکن نشد؛ نقشه بدون تغییر حفظ شد."
                    plot.mode = PlotView.Mode.POINTS
                    splitBoundary = null
                    splitPointStart = null
                    smartParcelLayoutActive = false
                    experimentalManualSplitActive = false
                    plot.setSplitPickBoundary(null)
                } else {
                    accepted.add(remainder)
                    commitPieces(accepted)
                }
            }, LinearLayout.LayoutParams(dp(58), dp(46)).apply { leftMargin = dp(4) })

            panel.addView(actionButton("لغو", Color.rgb(75, 88, 102)) {
                clearSplitReviewPanel()
                status.text = "تفکیک لغو شد؛ هیچ قطعه‌ای ثبت نشد."
                plot.mode = PlotView.Mode.POINTS
                splitBoundary = null
                splitPointStart = null
                smartParcelLayoutActive = false
                experimentalManualSplitActive = false
                plot.setSplitPickBoundary(null)
            }, LinearLayout.LayoutParams(dp(58), dp(46)))

            splitReviewPanel = panel
            mapContainer.addView(panel, FrameLayout.LayoutParams(
                -1, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                leftMargin = dp(8)
                rightMargin = dp(8)
                topMargin = dp(8)
            })
        }
        reviewNext(0)
    }

    private fun startCruiseSelectedOffset() {
        plot.clearCruiseOverlay()
        cruiseSourceLine = null
        cruiseStartProjection = null
        cruiseRoute = null
        plot.mode = PlotView.Mode.CRUISE_PICK
        status.text = "آفست اختیاری: روی یک LINE یا POLYLINE موجود بزن."
    }

    private fun startCruiseRouteOffset() {
        cruiseSourceLine = null
        cruiseStartProjection = null
        cruiseRoute = null
        plot.clearCruiseOverlay()
        plot.mode = PlotView.Mode.CRUISE_TRACE_START
        status.text = "آفست: نقطه شروع مسیر را روی LINE یا POLYLINE انتخاب کن."
    }

    private fun handleCruiseTap(point: Vertex) {
        when (plot.mode) {
            PlotView.Mode.CRUISE_PICK -> {
                val source = plot.nearestCruiseLineAt(point)
                if (source == null) {
                    status.text = "در این محل LINE یا POLYLINE قابل آفست پیدا نشد."
                    return
                }
                cruiseSourceLine = source.toList()
                cruiseRoute = source.toList()
                requestCruiseDistance { distance ->
                    if (cruiseRoute != null) {
                        cruiseDistancePending = distance
                        plot.mode = PlotView.Mode.CRUISE_SIDE
                        status.text = "سمت چپ یا راست خط را انتخاب کن؛ خط اصلی بدون تغییر می‌ماند."
                    }
                }
            }
            PlotView.Mode.CRUISE_TRACE_START -> {
                val source = plot.nearestCruiseLineAt(point)
                if (source == null) {
                    plot.clearCruiseOverlay()
                    status.text = "نقطه شروع باید روی یک LINE یا POLYLINE موجود باشد."
                    return
                }
                val projection = CruiseOffsetGeometry.project(
                    CruiseOffsetGeometry.Point(point.e, point.n),
                    source.map { CruiseOffsetGeometry.Point(it.e, it.n) }
                )
                if (projection == null) {
                    status.text = "شروع مسیر روی این عارضه قابل تعیین نیست."
                    return
                }
                cruiseSourceLine = source.toList()
                cruiseStartProjection = projection
                val center = Vertex(projection.point.x, projection.point.y, source.first().h, source.first().color, source.first().layer)
                plot.setCruiseOverlay(center, listOf(center))
                plot.mode = PlotView.Mode.CRUISE_TRACE_END
                status.text = "حالا نقطه پایان را روی همان LINE یا POLYLINE انتخاب کن."
            }
            PlotView.Mode.CRUISE_TRACE_END -> {
                val source = cruiseSourceLine ?: return
                val end = CruiseOffsetGeometry.project(
                    CruiseOffsetGeometry.Point(point.e, point.n),
                    source.map { CruiseOffsetGeometry.Point(it.e, it.n) }
                )
                val start = cruiseStartProjection
                if (end == null || start == null) {
                    status.text = "نقطه پایان مسیر معتبر نیست."
                    return
                }
                val routePoints = CruiseOffsetGeometry.sliceBetween(
                    source.map { CruiseOffsetGeometry.Point(it.e, it.n) }, start, end
                )
                if (routePoints.size < 2) {
                    status.text = "مسیر انتخابی کوتاه یا نامعتبر است؛ دوباره فرمان آفست را اجرا کن."
                    plot.mode = PlotView.Mode.POINTS
                    clearCruiseState()
                    return
                }
                plot.clearCruiseOverlay()
                cruiseRoute = routePoints.map { CruiseOffsetGeometry.Point(it.x, it.y) }.mapIndexed { index, p ->
                    val sourceVertex = source.getOrNull((start.segmentIndex + index).coerceIn(0, source.lastIndex))
                    Vertex(p.x, p.y, sourceVertex?.h ?: 0.0, sourceVertex?.color ?: Color.rgb(52,164,255), sourceVertex?.layer ?: "0")
                }
                requestCruiseDistance { distance ->
                    if (cruiseRoute != null) {
                        cruiseDistancePending = distance
                        plot.mode = PlotView.Mode.CRUISE_SIDE
                        status.text = "سمت چپ یا راست مسیر را انتخاب کن تا عارضه جدید ساخته شود."
                    }
                }
            }
            PlotView.Mode.CRUISE_SIDE -> {
                val route = cruiseRoute ?: return
                val projection = CruiseOffsetGeometry.project(
                    CruiseOffsetGeometry.Point(point.e, point.n),
                    route.map { CruiseOffsetGeometry.Point(it.e, it.n) }
                )
                if (projection == null) {
                    status.text = "برای تعیین سمت، نزدیک مسیر انتخاب کن."
                    return
                }
                val a = route[projection.segmentIndex]
                val b = route[projection.segmentIndex + 1]
                val cross = (b.e - a.e) * (point.n - projection.point.y) -
                    (b.n - a.n) * (point.e - projection.point.x)
                if (abs(cross) < 1e-10) {
                    status.text = "برای تعیین سمت، کمی دورتر و در چپ یا راست مسیر بزن."
                    return
                }
                val side = if (cross > 0.0) 1 else -1
                val created = CruiseOffsetGeometry.offset(
                    route.map { CruiseOffsetGeometry.Point(it.e, it.n) },
                    cruiseDistancePending, side
                )
                if (created.size < 2 || created.any { !it.x.isFinite() || !it.y.isFinite() }) {
                    status.text = "محاسبه آفست برای این هندسه ممکن نشد؛ عارضه اصلی حفظ شد."
                    plot.mode = PlotView.Mode.POINTS
                    clearCruiseState()
                    return
                }
                val template = route.first()
                // Append a new independent entity. The source list is never edited.
                lines.add(created.map { Vertex(it.x, it.y, template.h, template.color, template.layer) }.toMutableList())
                plot.setData(points, lines, activeLine, designSurface)
                persistDrawings()
                plot.mode = PlotView.Mode.POINTS
                status.text = "آفست جدید ساخته و ذخیره شد؛ عارضه اصلی دست‌نخورده باقی ماند."
                clearCruiseState()
            }
            else -> Unit
        }
    }

    private var cruiseDistancePending: Double = 0.0

    private fun requestCruiseDistance(onAccepted: (Double) -> Unit) {
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL or
                android.text.InputType.TYPE_NUMBER_FLAG_SIGNED
            setSingleLine(true)
            hint = "فاصله آفست بر حسب متر"
            setTextColor(Color.BLACK)
            setHintTextColor(Color.GRAY)
        }
        AlertDialog.Builder(this)
            .setTitle("فاصله آفست (متر)")
            .setView(input)
            .setNegativeButton("انصراف") { _, _ ->
                clearCruiseState()
                plot.mode = PlotView.Mode.POINTS
            }
            .setPositiveButton("ادامه") { _, _ ->
                val distance = input.text.toString().trim().replace(',', '.').toDoubleOrNull()
                if (distance == null || !distance.isFinite() || distance <= 0.0) {
                    status.text = "فاصله باید یک عدد مثبت و معتبر باشد."
                    clearCruiseState()
                    plot.mode = PlotView.Mode.POINTS
                } else onAccepted(distance)
            }
            .show()
    }

    private fun clearCruiseState() {
        cruiseSourceLine = null
        cruiseStartProjection = null
        cruiseRoute = null
        cruiseDistancePending = 0.0
        plot.clearCruiseOverlay()
    }

    private fun persistAlignmentGroup() {
        val prefs = getSharedPreferences("surveying_points", MODE_PRIVATE)
        val pointArray = JSONArray()
        alignmentGroupIndices.sorted().forEach { pointArray.put(it) }
        val lineArray = JSONArray()
        alignmentGroupLineIndices.sorted().forEach { lineArray.put(it) }
        val cadArray = JSONArray()
        alignmentGroupCadEntityIndices.sorted().forEach { cadArray.put(it) }
        prefs.edit()
            .putString("align_group_indices", pointArray.toString())
            .putString("align_group_line_indices", lineArray.toString())
            .putString("align_group_cad_indices", cadArray.toString())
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
            val cadArray = JSONArray(prefs.getString("align_group_cad_indices", "[]"))
            for (i in 0 until cadArray.length()) {
                val index = cadArray.optInt(i, -1)
                if (index >= 0) alignmentGroupCadEntityIndices.add(index)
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
        val selectedCad = plot.cadEntitiesAt(alignmentGroupCadEntityIndices)
        if (selectedPoints.isEmpty() && selectedLines.isEmpty() && selectedActive.isEmpty() && selectedCad.isEmpty()) {
            status.text = "ابتدا با ابزار انتخاب گروه، نقاط و خطوط موردنظر را انتخاب کن."
            return
        }
        clipboardPoints = selectedPoints.toList()
        clipboardLines = (selectedLines + selectedActive).map { it.toList() }
        clipboardCadEntities = selectedCad.map { entity -> entity.copy(xy = entity.xy.copyOf(), hatchLoops = entity.hatchLoops.map { it.copyOf() }) }
        clipboardAnchor = selectedPoints.firstOrNull()?.let { Vertex(it.east(), it.north(), it.elev()) }
            ?: clipboardLines.firstOrNull()?.firstOrNull()
            ?: clipboardCadEntities.firstOrNull()?.xy?.takeIf { it.size >= 2 }?.let { Vertex(it[0], it[1]) }
        plot.finishQuickSelection()
        status.text = "کپی کامل شد: ${clipboardPoints.size} نقطه، ${clipboardLines.size} خط/پلی‌لاین و ${clipboardCadEntities.size} عارضه CAD (شامل هاشور)."
    }

    private var moveAnchor: Vertex? = null

    private fun startMoveSelectedGroup() {
        val hasPoints = alignmentGroupIndices.any { it in points.indices }
        val hasLines = alignmentGroupLineIndices.any { it in lines.indices } ||
            (alignmentGroupIncludesActiveLine && activeLine.isNotEmpty())
        val hasCad = alignmentGroupCadEntityIndices.isNotEmpty()
        if (!hasPoints && !hasLines && !hasCad) {
            status.text = "ابتدا محدوده موردنظر را با نگه‌داشتن انگشت انتخاب کن."
            return
        }
        moveAnchor = null
        plot.mode = PlotView.Mode.MOVE_GROUP
        status.text = "MOVE: ابتدا یک نقطه مبنا روی گروه انتخاب کن؛ سپس نقطه مقصد را لمس کن."
    }

    private fun handleMovePointPicked(vertex: Vertex) {
        val first = moveAnchor
        if (first == null) {
            moveAnchor = vertex
            plot.movePickAnchor = vertex
            status.text = "نقطه مبنا ثبت شد؛ حالا نقطه مقصد را روی نقشه لمس کن."
        } else {
            moveAnchor = null
            plot.movePickAnchor = null
            moveSelectedGroupBy(vertex.e - first.e, vertex.n - first.n)
        }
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
        plot.updateCadEntitiesAt(alignmentGroupCadEntityIndices) { entity ->
            entity.copy(
                xy = entity.xy.copyOf().also { coords ->
                    for (i in coords.indices step 2) {
                        coords[i] += de
                        if (i + 1 < coords.size) coords[i + 1] += dn
                    }
                },
                hatchLoops = entity.hatchLoops.map { loop ->
                    loop.copyOf().also { coords ->
                        for (i in coords.indices step 2) {
                            coords[i] += de
                            if (i + 1 < coords.size) coords[i + 1] += dn
                        }
                    }
                }
            )
        }
        plot.mode = PlotView.Mode.POINTS
        plot.movePickAnchor = null
        persistPoints(); persistDrawings(); refresh()
        status.text = "MOVE انجام شد؛ فقط گروه انتخاب‌شده جابه‌جا شد و پس‌زمینه ثابت ماند."
    }

    private fun startPaste(originalCoordinates: Boolean) {
        val anchor = clipboardAnchor
        if (anchor == null || (clipboardPoints.isEmpty() && clipboardLines.isEmpty() && clipboardCadEntities.isEmpty())) {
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
        val translatedCad = clipboardCadEntities.map { entity ->
            entity.copy(
                xy = entity.xy.copyOf().also { coords -> for (i in coords.indices step 2) { coords[i] += de; if (i + 1 < coords.size) coords[i + 1] += dn } },
                hatchLoops = entity.hatchLoops.map { loop -> loop.copyOf().also { coords -> for (i in coords.indices step 2) { coords[i] += de; if (i + 1 < coords.size) coords[i + 1] += dn } } }
            )
        }
        plot.appendCadEntities(translatedCad)
        alignmentGroupIndices.clear()
        alignmentGroupIndices.addAll(firstNewPointIndex until points.size)
        alignmentGroupLineIndices.clear()
        alignmentGroupLineIndices.addAll(firstNewLineIndex until lines.size)
        alignmentGroupCadEntityIndices.clear()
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
        val selectedCad = plot.cadEntitiesAt(alignmentGroupCadEntityIndices)
        val hasPoints = alignmentGroupIndices.any { it in points.indices }
        val hasLines = alignmentGroupLineIndices.any { it in lines.indices } ||
            (alignmentGroupIncludesActiveLine && activeLine.size >= 2)
        val hasCad = selectedCad.isNotEmpty()
        if (!hasPoints && !hasLines && !hasCad) {
            status.text = "گروهی برای ALIGN انتخاب نشده است؛ ابتدا محدوده را انتخاب کن."
            return
        }
        val vertices = mutableListOf<Vertex>()
        alignmentGroupIndices.filter { it in points.indices }.forEach { i ->
            val p = points[i]
            vertices.add(Vertex(p.east(), p.north(), p.elev()))
        }
        alignmentGroupLineIndices.filter { it in lines.indices }.forEach { i -> vertices.addAll(lines[i]) }
        if (alignmentGroupIncludesActiveLine) vertices.addAll(activeLine)
        selectedCad.forEach { entity ->
            for (i in 0 until entity.xy.size - 1 step 2) vertices.add(Vertex(entity.xy[i], entity.xy[i + 1]))
            entity.hatchLoops.forEach { loop ->
                for (i in 0 until loop.size - 1 step 2) vertices.add(Vertex(loop[i], loop[i + 1]))
            }
        }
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
        val onSelectedLine = selectedLines.any { line ->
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
        if (onSelectedLine) return true
        val cadEntities = plot.cadEntitiesAt(alignmentGroupCadEntityIndices)
        return cadEntities.any { entity ->
            val paths = listOf(entity.xy) + entity.hatchLoops
            paths.any { coords ->
                if (coords.size < 4) false else {
                    val vertices = (0 until coords.size - 1 step 2).map { Vertex(coords[it], coords[it + 1]) }
                    vertices.any { abs(it.e - vertex.e) <= tolerance && abs(it.n - vertex.n) <= tolerance } ||
                        (0 until vertices.size - 1).any { index ->
                            val a = vertices[index]; val b = vertices[index + 1]
                            val dx = b.e - a.e; val dy = b.n - a.n
                            val lengthSquared = dx * dx + dy * dy
                            if (lengthSquared <= 1e-18) false else {
                                val t = ((vertex.e - a.e) * dx + (vertex.n - a.n) * dy) / lengthSquared
                                val cross = abs((vertex.e - a.e) * dy - (vertex.n - a.n) * dx)
                                t >= -1e-8 && t <= 1.0 + 1e-8 && cross / sqrt(lengthSquared) <= tolerance
                            }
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
        val selectedCadIndices = alignmentGroupCadEntityIndices.toSet()
        plot.updateCadEntitiesAt(selectedCadIndices) { entity ->
            fun transformCoords(coords: DoubleArray): DoubleArray {
                val out = coords.copyOf()
                for (i in 0 until out.size - 1 step 2) {
                    val mapped = transform(Vertex(out[i], out[i + 1]))
                    out[i] = mapped.e
                    out[i + 1] = mapped.n
                }
                return out
            }
            entity.copy(
                xy = transformCoords(entity.xy),
                hatchLoops = entity.hatchLoops.map { transformCoords(it) }
            )
        }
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
                    plot.setData(points, lines, activeLine, designSurface)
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
            val exportLayer = line.firstOrNull()?.layer?.takeIf { it.isNotBlank() } ?: "LINES"
            out.append("0\nLWPOLYLINE\n8\n$exportLayer\n")
            out.append("90\n${line.size}\n")
            out.append("70\n0\n")
            line.forEach { v ->
                out.append("10\n${dxfNumber(v.e)}\n20\n${dxfNumber(v.n)}\n")
            }
        }

        plot.appendDimensionEntities(out)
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
        // Never import a survey point at the artificial (0, 0) map origin.
        if ((x.toDoubleOrNull() ?: Double.NaN) == 0.0 &&
            (y.toDoubleOrNull() ?: Double.NaN) == 0.0) return null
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
        // Reject the map origin regardless of elevation; it must never become a survey point.
        if (eRaw == 0.0 && nRaw == 0.0) return null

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
        val pointSnapshot = points.toList()
        persistenceExecutor.execute {
            val array = JSONArray()
            pointSnapshot.forEach { p ->
                array.put(JSONObject().apply {
                    put("id", p.id); put("e", p.e); put("n", p.n); put("h", p.h); put("raw", p.raw); put("description", p.description)
                })
            }
            getSharedPreferences("surveying_points", MODE_PRIVATE).edit()
                .putString("points", array.toString()).apply()
        }
        persistDrawings()
    }

    private fun restorePoints() {
        val saved = getSharedPreferences("surveying_points", MODE_PRIVATE).getString("points", null) ?: return
        try {
            val array = JSONArray(saved)
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                val px = item.optString("e").toDoubleOrNull()
                val py = item.optString("n").toDoubleOrNull()
                if (px != null && py != null && (px != 0.0 || py != 0.0)) {
                    points.add(SurveyPoint(item.optString("id"), item.optString("e"),
                        item.optString("n"), item.optString("h"), item.optString("raw"), item.optString("description")))
                }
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
            plot.setData(points, lines, activeLine, designSurface)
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
        // Do not stop the USB foreground service here: it must remain connected
        // while the user temporarily switches to another app.
    }
}

class PlotView(context: Context) : View(context) {

    enum class Mode { POINTS, FREE, DELETE_POINT, POLYLINE, SELECT_GROUP, COLOR_SELECT, COPY_SELECT, MOVE_GROUP, ALIGN_PICK, PASTE, DIMENSION, CURSOR, CRUISE_PICK, CRUISE_TRACE_START, CRUISE_TRACE_END, CRUISE_SIDE, SPLIT_SELECT, SPLIT_START, SPLIT_END, SPLIT_BASELINE, BOUNDARY_TRACE, BOUNDARY_PICK, AUTO_BOUNDARY_PICK }
    var mode = Mode.POINTS
    var onSnapOverlayInvalidated: (() -> Unit)? = null
    var snapEnabled = false
    var parcelBandingCursor = false
    var showSegmentLengths = false
    var onPointTap: ((SurveyPoint) -> Unit)? = null
    var onFreeTap: ((Vertex) -> Unit)? = null
    var onPolylineTap: ((Vertex) -> Unit)? = null
    var onGroupBoxSelected: ((AlignGroupSelection) -> Unit)? = null
    var onQuickSelection: ((AlignGroupSelection) -> Unit)? = null
    var onColorGroupBoxSelected: ((AlignGroupSelection) -> Unit)? = null
    var highlightedLineIndices: Set<Int> = emptySet()
        set(value) {
            field = value
            scheduleLinePathBuild()
            invalidate()
        }
    var onAlignPointTap: ((Vertex) -> Unit)? = null
    var onMovePointTap: ((Vertex) -> Unit)? = null
    var movePickAnchor: Vertex? = null
    var alignRubberAnchor: Vertex? = null
    var alignInstruction: String = "برای شروع، نقطه اولِ گروه مبدأ را انتخاب کنید"
    var pastePreviewPoints: List<Vertex> = emptyList()
    var pastePreviewLines: List<List<Vertex>> = emptyList()
    var pasteAnchor: Vertex? = null
    var onPasteTap: ((Vertex) -> Unit)? = null
    var onMoveGroup: ((Double, Double) -> Unit)? = null
    var onDimensionCreated: ((Double) -> Unit)? = null
    var onCruiseTap: ((Vertex) -> Unit)? = null
    var onSplitBoundarySelected: ((List<Vertex>) -> Unit)? = null
    var onBoundaryAreaSelected: ((List<Vertex>) -> Unit)? = null
    var onBoundaryTraceClosed: ((String) -> Unit)? = null
    var onBoundaryTraceCancelled: (() -> Unit)? = null
    var onBoundaryTraceMessage: ((String) -> Unit)? = null
    var onAutoBoundaryResult: ((String) -> Unit)? = null
    var onAutoBoundarySelected: ((List<Vertex>) -> Unit)? = null
    private val boundaryTracePoints = mutableListOf<Vertex>()
    private var boundaryTraceCursor: Vertex? = null
    private data class BoundaryTraceSegment(val a: Vertex, val b: Vertex, val owner: String, val index: Int)
    private data class BoundaryTraceProjection(val segment: BoundaryTraceSegment, val point: Vertex, val t: Double, val distancePx: Float)
    private var boundaryActiveSegment: BoundaryTraceSegment? = null
    // Build the source rail list once when Boundary starts; never query the CAD spatial
    // index on every finger-move frame.
    private var boundaryCachedSegments: List<BoundaryTraceSegment> = emptyList()
    private var boundaryStartProgress = 0.0
    private var boundaryActiveProgress = 0.0
    private var boundaryTravelDirection = 0
    private var boundaryPendingJunction: Vertex? = null
    private var boundaryLastRawScreenX = 0f
    private var boundaryLastRawScreenY = 0f
    private var boundaryTraceClosed = false
    private var boundaryCreatedEntity: CadEntity? = null
    private var boundaryCursorScreenX = 0f
    private var boundaryCursorScreenY = 0f
    private var autoBoundaryGapMarkers: List<Vertex> = emptyList()
    private var autoBoundaryBlinkVisible = false
    private var autoBoundaryBlinkCount = 0
    private var autoBoundaryBlinkTask: Runnable? = null
    var onSplitPointTap: ((Vertex) -> Unit)? = null
    var onSplitBaselineCompleted: ((List<Vertex>) -> Unit)? = null
    var onSplitBaselineMessage: ((String) -> Unit)? = null
    private val splitBaselinePoints = mutableListOf<Vertex>()
    private var splitBaselineCursor: Vertex? = null
    // First gesture only positions the cursor; ACTION_UP locks the start vertex.
    private var splitBaselineStartLocked = false
    // The second gesture is armed only after a deliberate 500 ms press.
    private var splitBaselineTraceArmed = false
    private var splitBaselineTraceStartRunnable: Runnable? = null
    // Screen-space cursor remains visible and finger-controlled even when no rail is snapped.
    private var splitBaselinePointerActive = false
    private var splitBaselineActiveSegment: BoundaryTraceSegment? = null
    private var splitBaselineLastScreenX = 0f
    private var splitBaselineLastScreenY = 0f
    private var splitBaselineCursorScreenX = 0f
    private var splitBaselineCursorScreenY = 0f
    // One-way rail tracing state; previously traversed segments cannot be revisited.
    private var splitBaselineTravelDirection = 0
    private var splitBaselineLastProjectionT = 0.0
    private val splitBaselineVisitedSegments = HashSet<String>()
    private var splitPickBoundary: List<Vertex>? = null
    private var splitSnapPreview: Vertex? = null

    fun setSplitPickBoundary(boundary: List<Vertex>?) {
        splitPickBoundary = boundary
        splitSnapPreview = null
        invalidate()
    }

    private fun resolveSplitPick(x: Float, y: Float): Vertex? {
        val boundary = splitPickBoundary ?: return null
        if (boundary.size < 3) return null
        val radius = dpLocal(18f)
        var bestDistance = radius * radius
        var best: Vertex? = null
        for (i in boundary.indices) {
            val a = boundary[i]
            val b = boundary[(i + 1) % boundary.size]
            val sa = screen(a)
            val sb = screen(b)
            val dx = sb.x - sa.x
            val dy = sb.y - sa.y
            val length2 = dx * dx + dy * dy
            if (length2 <= 1e-8f) continue
            val t = (((x - sa.x) * dx + (y - sa.y) * dy) / length2).coerceIn(0f, 1f)
            val px = sa.x + t * dx
            val py = sa.y + t * dy
            val ddx = x - px
            val ddy = y - py
            val distance2 = ddx * ddx + ddy * ddy
            if (distance2 <= bestDistance) {
                bestDistance = distance2
                val td = t.toDouble()
                best = Vertex(a.e + (b.e - a.e) * td, a.n + (b.n - a.n) * td,
                    a.h + (b.h - a.h) * td, a.color, a.layer)
            }
        }
        return best
    }
    var onCruiseMove: ((Vertex) -> Unit)? = null
    // Cruise cursor is anchored exactly 180 physical screen pixels above the finger.
    private fun cruiseCursorY(fingerY: Float): Float = (fingerY - 180f).coerceIn(0f, height.toFloat())
    private var cruiseCircleCenter: Vertex? = null
    private var cruisePreviewLine: List<Vertex> = emptyList()
    private var cruiseDistanceLabel: String? = null

    fun setCruiseOverlay(center: Vertex?, preview: List<Vertex>, distanceLabel: String? = null) {
        cruiseCircleCenter = center
        cruisePreviewLine = preview.toList()
        cruiseDistanceLabel = distanceLabel
        invalidate()
    }

    fun clearCruiseOverlay() {
        cruiseCircleCenter = null
        cruisePreviewLine = emptyList()
        cruiseDistanceLabel = null
        invalidate()
    }

    /** Finds the nearest existing survey LINE/POLYLINE within the CAD pick aperture. */
    fun nearestCruiseLineAt(point: Vertex): List<Vertex>? {
        val surveyCandidates = (finishedLines + listOf(currentLine)).filter { line ->
            line.size >= 2 && line.all { it.e.isFinite() && it.n.isFinite() }
        }
        val pickRadiusWorld = (dpLocal(48f) / (baseScale * zoom).coerceAtLeast(1e-9f)).toDouble()
        val minE = point.e - pickRadiusWorld
        val minN = point.n - pickRadiusWorld
        val maxE = point.e + pickRadiusWorld
        val maxN = point.n + pickRadiusWorld
        val queryRect = WorldRect(minE, minN, maxE, maxN)
        val nearbyCad = cadGeometry.query(queryRect)
        // Some spatial-index implementations omit zero-width/zero-height LINE
        // bounds. Recover only two-vertex entities intersecting this tiny pick
        // window; the full drawing is scanned once per pick, never per MOVE.
        val indexedIds = nearbyCad.mapTo(HashSet()) { System.identityHashCode(it) }
        val missedLines = cadGeometry.all().asSequence().filter { entity ->
            entity.xy.size == 4 && System.identityHashCode(entity) !in indexedIds &&
                entity.textContent == null && entity.hatchLoops.isEmpty() && isLayerVisible(entity.layer) &&
                entity.xy.all { it.isFinite() } &&
                maxOf(entity.xy[0], entity.xy[2]) >= minE && minOf(entity.xy[0], entity.xy[2]) <= maxE &&
                maxOf(entity.xy[1], entity.xy[3]) >= minN && minOf(entity.xy[1], entity.xy[3]) <= maxN
        }.toList()
        val cadCandidates = (nearbyCad + missedLines).asSequence()
            .filter { it.textContent == null && it.hatchLoops.isEmpty() && it.xy.size >= 4 && isLayerVisible(it.layer) }
            .map { entity ->
                val vertices = ArrayList<Vertex>(entity.xy.size / 2)
                var i = 0
                while (i + 1 < entity.xy.size) {
                    val e = entity.xy[i]
                    val n = entity.xy[i + 1]
                    if (!e.isFinite() || !n.isFinite()) break
                    vertices.add(Vertex(e, n, 0.0, entity.colorArgb ?: Color.WHITE, entity.layer))
                    i += 2
                }
                vertices
            }.filter { it.size >= 2 }.toList()
        val candidates = surveyCandidates + cadCandidates
        var bestLine: List<Vertex>? = null
        var bestDistance = Double.POSITIVE_INFINITY
        val target = screen(point)
        candidates.forEach { line ->
            val projection = CruiseOffsetGeometry.project(
                CruiseOffsetGeometry.Point(point.e, point.n),
                line.map { CruiseOffsetGeometry.Point(it.e, it.n) }
            ) ?: return@forEach
            val projectedScreen = screen(Vertex(projection.point.x, projection.point.y))
            val distance = hypot((target.x - projectedScreen.x).toDouble(), (target.y - projectedScreen.y).toDouble())
            if (distance < bestDistance) {
                bestDistance = distance
                bestLine = line
            }
        }
        return bestLine?.takeIf { bestDistance <= dpLocal(48f).toDouble() }
    }
    /** Start a temporary boundary trace. Source LINE/POLYLINE entities are never modified. */
    /** Undo the last accepted Boundary vertex without modifying source CAD entities. */
    fun undoBoundaryStep() {
        if (mode != Mode.BOUNDARY_TRACE) {
            onBoundaryTraceMessage?.invoke("بازگشت فقط هنگام ترسیم باندری فعال است.")
            return
        }
        if (boundaryTracePoints.isEmpty()) {
            onBoundaryTraceMessage?.invoke("مرحله‌ای برای بازگشت وجود ندارد.")
            return
        }
        boundaryTracePoints.removeAt(boundaryTracePoints.lastIndex)
        boundaryPendingJunction = null
        boundaryTraceCursor = boundaryTracePoints.lastOrNull()
        boundaryActiveSegment = null
        boundaryActiveProgress = 0.0
        boundaryStartProgress = 0.0
        if (boundaryTracePoints.size >= 2) {
            val a = boundaryTracePoints[boundaryTracePoints.lastIndex - 1]
            val b = boundaryTracePoints.last()
            boundaryActiveSegment = boundaryCachedSegments.firstOrNull { segment ->
                (sameBoundaryNode(segment.a, a) && sameBoundaryNode(segment.b, b)) ||
                    (sameBoundaryNode(segment.a, b) && sameBoundaryNode(segment.b, a))
            }
        }
        if (boundaryTracePoints.isEmpty()) {
            boundaryLastRawScreenX = 0f
            boundaryLastRawScreenY = 0f
        }
        onBoundaryTraceMessage?.invoke("یک مرحله به عقب برگشتی؛ " + boundaryTracePoints.size + " رأس باقی ماند.")
        invalidate()
    }

    fun startBoundaryTrace() {
        boundaryTracePoints.clear()
        boundaryTraceCursor = null
        boundaryTraceClosed = false
        boundaryCreatedEntity = null
        boundaryActiveSegment = null
        boundaryStartProgress = 0.0
        boundaryActiveProgress = 0.0
        boundaryTravelDirection = 0
        boundaryPendingJunction = null
        boundaryLastRawScreenX = 0f
        boundaryLastRawScreenY = 0f
        rebuildBoundaryTraceSegmentCache()
        mode = Mode.BOUNDARY_TRACE
        invalidate()
    }

    /**
     * Collect only real source LINE/POLYLINE segments near the cursor or the
     * currently active segment endpoint. This deliberately does not search for
     * an arbitrary nearest line after tracing has started.
     */
    private fun rebuildBoundaryTraceSegmentCache() {
        val result = ArrayList<BoundaryTraceSegment>()
        (finishedLines + listOf(currentLine)).forEachIndexed { lineIndex, line ->
            if (line.size >= 2 && line.all { it.e.isFinite() && it.n.isFinite() && isLayerVisible(it.layer) }) {
                for (i in 0 until line.size - 1) {
                    result.add(BoundaryTraceSegment(line[i], line[i + 1], "SURVEY:$lineIndex", i))
                }
            }
        }

        // One viewport query per Boundary command, not one spatial-index query per
        // touch event. This is the main responsiveness improvement for large DXF maps.
        val visibleA = world(0f, height.toFloat())
        val visibleB = world(width.toFloat(), 0f)
        val minE = min(visibleA.e, visibleB.e)
        val minN = min(visibleA.n, visibleB.n)
        val maxE = max(visibleA.e, visibleB.e)
        val maxN = max(visibleA.n, visibleB.n)
        val nearby = cadGeometry.query(WorldRect(minE, minN, maxE, maxN))
        val indexedIds = nearby.mapTo(HashSet()) { System.identityHashCode(it) }
        // Keep the spatial query for complex polylines, and explicitly recover
        // simple LINE entities whose degenerate bounds may not be indexed.
        val missedLines = cadGeometry.all().asSequence().filter { entity ->
            entity.xy.size == 4 && System.identityHashCode(entity) !in indexedIds &&
                entity.textContent == null && entity.hatchLoops.isEmpty() && isLayerVisible(entity.layer) &&
                entity.xy.all { it.isFinite() } &&
                maxOf(entity.xy[0], entity.xy[2]) >= minE && minOf(entity.xy[0], entity.xy[2]) <= maxE &&
                maxOf(entity.xy[1], entity.xy[3]) >= minN && minOf(entity.xy[1], entity.xy[3]) <= maxN
        }.toList()
        (nearby + missedLines).forEach { entity ->
            if (entity.textContent != null || entity.hatchLoops.isNotEmpty() ||
                entity.xy.size < 4 || !isLayerVisible(entity.layer)) return@forEach
            val vertices = ArrayList<Vertex>(entity.xy.size / 2 + 1)
            var i = 0
            while (i + 1 < entity.xy.size) {
                val e = entity.xy[i]
                val n = entity.xy[i + 1]
                if (!e.isFinite() || !n.isFinite()) break
                vertices.add(Vertex(e, n, 0.0, entity.colorArgb ?: Color.WHITE, entity.layer))
                i += 2
            }
            if (entity.closed && vertices.size > 2 &&
                hypot(vertices.first().e - vertices.last().e, vertices.first().n - vertices.last().n) > 1e-8) {
                vertices.add(vertices.first())
            }
            val owner = "CAD:${System.identityHashCode(entity)}"
            for (segmentIndex in 0 until vertices.size - 1) {
                result.add(BoundaryTraceSegment(
                    vertices[segmentIndex], vertices[segmentIndex + 1], owner, segmentIndex
                ))
            }
        }
        boundaryCachedSegments = result
    }

    /**
     * Reuses the cached LINE/POLYLINE rails. Initial acquisition follows the same
     * 48dp pick aperture as Offset; at junctions only true shared endpoints qualify.
     */
    private fun boundaryTraceSegmentsNear(point: Vertex, around: Vertex? = null): List<BoundaryTraceSegment> {
        if (around != null) {
            return boundaryCachedSegments.filter {
                sameBoundaryNode(it.a, around) || sameBoundaryNode(it.b, around)
            }
        }
        return boundaryCachedSegments
    }

    private fun projectBoundarySegment(segment: BoundaryTraceSegment, target: PointF): BoundaryTraceProjection? {
        val sa = screen(segment.a)
        val sb = screen(segment.b)
        val dx = sb.x - sa.x
        val dy = sb.y - sa.y
        val length2 = dx * dx + dy * dy
        if (length2 <= 1e-8f) return null
        val t = (((target.x - sa.x) * dx + (target.y - sa.y) * dy) / length2).coerceIn(0f, 1f)
        val px = sa.x + t * dx
        val py = sa.y + t * dy
        val td = t.toDouble()
        return BoundaryTraceProjection(
            segment,
            Vertex(
                segment.a.e + (segment.b.e - segment.a.e) * td,
                segment.a.n + (segment.b.n - segment.a.n) * td,
                segment.a.h + (segment.b.h - segment.a.h) * td,
                segment.a.color,
                segment.a.layer
            ),
            td,
            hypot(target.x - px, target.y - py)
        )
    }

    // Survey drawings use metre coordinates. A 1 mm tolerance means that
    // nearby parallel lines, including lines 2 cm apart, are never connected.
    private fun sameBoundaryNode(a: Vertex, b: Vertex): Boolean =
        hypot(a.e - b.e, a.n - b.n) <= 0.001

    private fun boundaryPointAt(segment: BoundaryTraceSegment, t: Double): Vertex =
        Vertex(
            segment.a.e + (segment.b.e - segment.a.e) * t,
            segment.a.n + (segment.b.n - segment.a.n) * t,
            segment.a.h + (segment.b.h - segment.a.h) * t,
            segment.a.color,
            segment.a.layer
        )

    /**
     * Rail-locked tracking: acquire one source segment, then progress monotonically
     * along it. Switch only at its real endpoint and only to a segment sharing that
     * endpoint within 1 mm. Nearby/parallel geometry is never considered a route.
     */
    /**
     * Finger-driven rail tracking.
     *
     * The cursor is projected onto the active source segment on every MOVE.
     * Progress is deliberately NOT monotonic: moving the finger backwards must
     * move the guide backwards too. At a real shared endpoint, the next segment
     * is selected from the actual screen-space finger movement direction.
     */
    private fun nearestBoundaryPoint(point: Vertex, allowAdvance: Boolean = false, maxDistanceDp: Float = 38f): Vertex? {
        val target = screen(point)
        if (boundaryActiveSegment == null) {
            val best = boundaryTraceSegmentsNear(point)
                .mapNotNull { projectBoundarySegment(it, target) }
                .filter { it.distancePx <= dpLocal(48f) }
                .minByOrNull { it.distancePx } ?: return null
            boundaryActiveSegment = best.segment
            boundaryStartProgress = best.t
            boundaryActiveProgress = best.t
            boundaryTravelDirection = 0
            boundaryPendingJunction = null
            boundaryLastRawScreenX = target.x
            boundaryLastRawScreenY = target.y
            return best.point
        }

        var active = boundaryActiveSegment ?: return null
        var projection = projectBoundarySegment(active, target) ?: return null
        val moveX = target.x - boundaryLastRawScreenX
        val moveY = target.y - boundaryLastRawScreenY
        val moveLength = hypot(moveX, moveY)

        // The finger controls the preview on every frame. Reversible projection
        // means there is no remembered direction or delayed monotonic rail lock.
        val progressDelta = projection.t - boundaryActiveProgress
        val direction = when {
            progressDelta > 0.00001 -> 1
            progressDelta < -0.00001 -> -1
            else -> 0
        }

        // Find only genuine finite-segment intersections close to the cursor.
        // This allows mid-segment crossings to behave like connected junctions,
        // without ever joining lines that merely pass close to one another.
        if (allowAdvance && moveLength >= dpLocal(0.35f)) {
            val a0 = screen(active.a)
            val a1 = screen(active.b)
            val search = dpLocal(48f)
            fun cross(ax: Double, ay: Double, bx: Double, by: Double) = ax * by - ay * bx
            data class JunctionChoice(
                val segment: BoundaryTraceSegment,
                val point: Vertex,
                val projection: BoundaryTraceProjection,
                val alignment: Double,
                val cursorDistance: Double
            )
            val choices = ArrayList<JunctionChoice>()
            for (candidate in boundaryCachedSegments) {
                if (candidate === active ||
                    (candidate.owner == active.owner && candidate.index == active.index)) continue
                val c0 = screen(candidate.a)
                val c1 = screen(candidate.b)
                if (max(c0.x, c1.x) < target.x - search || min(c0.x, c1.x) > target.x + search ||
                    max(c0.y, c1.y) < target.y - search || min(c0.y, c1.y) > target.y + search) continue
                val rx = (a1.x - a0.x).toDouble()
                val ry = (a1.y - a0.y).toDouble()
                val sx = (c1.x - c0.x).toDouble()
                val sy = (c1.y - c0.y).toDouble()
                val den = cross(rx, ry, sx, sy)
                if (abs(den) < 1e-8) continue
                val qx = (c0.x - a0.x).toDouble()
                val qy = (c0.y - a0.y).toDouble()
                val t = cross(qx, qy, sx, sy) / den
                val u = cross(qx, qy, rx, ry) / den
                if (t < 0.0 || t > 1.0 || u < 0.0 || u > 1.0) continue

                val junction = Vertex(
                    active.a.e + (active.b.e - active.a.e) * t,
                    active.a.n + (active.b.n - active.a.n) * t,
                    active.a.h + (active.b.h - active.a.h) * t,
                    active.a.color, active.a.layer
                )
                val js = screen(junction)
                val cursorDistance = hypot(target.x - js.x, target.y - js.y).toDouble()
                if (cursorDistance > search) continue

                // Select the outgoing side of the crossing using the actual finger
                // vector. The candidate must be a true intersection, not a near miss.
                val candidateT = u.coerceIn(0.0, 1.0)
                val outX = if (candidateT < 0.5) c1.x - js.x else c0.x - js.x
                val outY = if (candidateT < 0.5) c1.y - js.y else c0.y - js.y
                val outLength = hypot(outX, outY).coerceAtLeast(1f)
                val alignment = (outX * moveX + outY * moveY) /
                    (outLength * moveLength.coerceAtLeast(1f))
                if (alignment < 0.22) continue
                val candidateProjection = projectBoundarySegment(candidate, target) ?: continue
                if (candidateProjection.distancePx > dpLocal(76f)) continue
                choices.add(JunctionChoice(candidate, junction, candidateProjection, alignment.toDouble(), cursorDistance))
            }

            val next = choices.maxByOrNull {
                it.alignment * 100.0 - it.cursorDistance * 0.35 -
                    it.projection.distancePx.toDouble() * 0.15
            }
            if (next != null) {
                boundaryPendingJunction = next.point
                active = next.segment
                boundaryActiveSegment = active
                projection = next.projection
                boundaryTravelDirection = if (projection.t >= 0.5) 1 else -1
            } else {
                // Preserve the familiar endpoint hand-off for connected rails.
                val endpoint = when (direction) {
                    1 -> active.b
                    -1 -> active.a
                    else -> null
                }
                if (endpoint != null) {
                    val endpointScreen = screen(endpoint)
                    val endpointDistance = hypot(target.x - endpointScreen.x, target.y - endpointScreen.y)
                    val reached = if (direction > 0) projection.t >= 0.999 else projection.t <= 0.001
                    if (reached && endpointDistance <= dpLocal(76f)) {
                        val nextEnd = boundaryTraceSegmentsNear(point, endpoint).asSequence()
                            .filterNot { it.owner == active.owner && it.index == active.index }
                            .mapNotNull { candidate ->
                                val joinsA = sameBoundaryNode(candidate.a, endpoint)
                                val joinsB = sameBoundaryNode(candidate.b, endpoint)
                                if (!joinsA && !joinsB) return@mapNotNull null
                                val other = if (joinsA) candidate.b else candidate.a
                                val os = screen(other)
                                val vx = os.x - endpointScreen.x
                                val vy = os.y - endpointScreen.y
                                val alignment = (vx * moveX + vy * moveY) /
                                    (hypot(vx, vy).coerceAtLeast(1f) * moveLength.coerceAtLeast(1f))
                                if (alignment < 0.15) return@mapNotNull null
                                val p = projectBoundarySegment(candidate, target) ?: return@mapNotNull null
                                if (p.distancePx > dpLocal(76f)) return@mapNotNull null
                                Triple(p, alignment, endpoint)
                            }.maxByOrNull { it.second * 100.0 - it.first.distancePx }
                        if (nextEnd != null) {
                            boundaryPendingJunction = nextEnd.third
                            active = nextEnd.first.segment
                            boundaryActiveSegment = active
                            projection = nextEnd.first
                        }
                    }
                }
            }
        }

        boundaryActiveProgress = projection.t
        boundaryLastRawScreenX = target.x
        boundaryLastRawScreenY = target.y
        return if (projection.distancePx <= dpLocal(maxDistanceDp)) projection.point else null
    }

    private fun updateBoundaryTraceCursor(fingerX: Float, fingerY: Float, append: Boolean, advance: Boolean = append) {
        boundaryCursorScreenX = cursorX(fingerX)
        boundaryCursorScreenY = cruiseCursorY(fingerY)
        val raw = world(boundaryCursorScreenX, boundaryCursorScreenY)
        boundaryTraceCursor = nearestBoundaryPoint(raw, allowAdvance = advance)
        val snapped = boundaryTraceCursor
        // Boundary snap is mandatory and independent of the global Snap toggle.
        snapPreview = snapped
        snapKind = if (snapped != null) "BOUNDARY" else ""
        onSnapOverlayInvalidated?.invoke()
        if (append && mode == Mode.BOUNDARY_TRACE && snapped != null && boundaryTracePoints.isNotEmpty()) {
            boundaryPendingJunction?.let { junction ->
                val last = boundaryTracePoints.last()
                if (hypot(junction.e - last.e, junction.n - last.n) >= 0.001) boundaryTracePoints.add(junction)
            }
            boundaryPendingJunction = null
            val first = boundaryTracePoints.first()
            val closeDistance = hypot(snapped.e - first.e, snapped.n - first.n)
            if (boundaryTracePoints.size >= 3 && closeDistance <= 0.15) {
                closeBoundaryTraceAsPolyline()
            } else {
                val last = boundaryTracePoints.last()
                if (hypot(snapped.e - last.e, snapped.n - last.n) >= 0.005) boundaryTracePoints.add(snapped)
            }
        }
        invalidate()
    }


    private fun clearAutoBoundaryGapMarkers() {
        autoBoundaryBlinkTask?.let { removeCallbacks(it) }
        autoBoundaryBlinkTask = null
        autoBoundaryGapMarkers = emptyList()
        autoBoundaryBlinkVisible = false
        autoBoundaryBlinkCount = 0
        invalidate()
    }

    private fun showAutoBoundaryGapMarkers(markers: List<Vertex>) {
        clearAutoBoundaryGapMarkers()
        if (markers.isEmpty()) return
        autoBoundaryGapMarkers = markers.distinctBy {
            (it.e * 1000.0).roundToLong().toString() + ":" +
                (it.n * 1000.0).roundToLong().toString()
        }
        autoBoundaryBlinkVisible = true
        val task = object : Runnable {
            override fun run() {
                if (autoBoundaryBlinkCount >= 10) {
                    clearAutoBoundaryGapMarkers()
                    return
                }
                autoBoundaryBlinkVisible = !autoBoundaryBlinkVisible
                autoBoundaryBlinkCount++
                invalidate()
                postDelayed(this, 300L)
            }
        }
        autoBoundaryBlinkTask = task
        invalidate()
        postDelayed(task, 300L)
    }

    fun startAutoBoundaryPick() {
        clearAutoBoundaryGapMarkers()
        boundaryTracePoints.clear()
        boundaryTraceCursor = null
        boundaryTraceClosed = false
        boundaryCreatedEntity = null
        mode = Mode.AUTO_BOUNDARY_PICK
        snapPreview = null
        snapKind = ""
        invalidate()
    }

    private fun autoBoundaryRingsAndGaps(pick: Vertex): Pair<List<List<Vertex>>, List<Vertex>> {
        val rings = ArrayList<List<Vertex>>()
        data class Edge(val a: Vertex, val b: Vertex)
        val edges = ArrayList<Edge>()

        fun nodeKey(v: Vertex): String =
            (v.e * 1000.0).roundToLong().toString() + ":" +
                (v.n * 1000.0).roundToLong().toString()

        fun addOpenLine(line: List<Vertex>) {
            if (line.size < 2) return
            for (i in 0 until line.lastIndex) {
                val a = line[i]
                val b = line[i + 1]
                if (a.e.isFinite() && a.n.isFinite() && b.e.isFinite() && b.n.isFinite() &&
                    hypot(a.e - b.e, a.n - b.n) > 1e-8) edges.add(Edge(a, b))
            }
        }

        fun addClosedRing(raw: List<Vertex>) {
            val ring = raw.toMutableList()
            if (ring.size > 1 && sameBoundaryNode(ring.first(), ring.last())) ring.removeAt(ring.lastIndex)
            if (ring.size >= 3) rings.add(ring)
        }

        finishedLines.forEach { line ->
            if (line.size >= 4 && sameBoundaryNode(line.first(), line.last())) addClosedRing(line)
            else addOpenLine(line)
        }
        if (currentLine.size >= 2) addOpenLine(currentLine)

        cadGeometry.all().forEach { entity ->
            if (entity.textContent != null || entity.hatchLoops.isNotEmpty() ||
                entity.xy.size < 4 || !isLayerVisible(entity.layer)) return@forEach
            val vertices = ArrayList<Vertex>(entity.xy.size / 2)
            var i = 0
            while (i + 1 < entity.xy.size) {
                val e = entity.xy[i]
                val n = entity.xy[i + 1]
                if (!e.isFinite() || !n.isFinite()) break
                vertices.add(Vertex(e, n, 0.0, entity.colorArgb ?: Color.WHITE, entity.layer))
                i += 2
            }
            if (vertices.size < 2) return@forEach
            if (entity.closed) addClosedRing(vertices) else addOpenLine(vertices)
        }

        val adjacency = HashMap<String, MutableList<Int>>()
        val nodeVertices = HashMap<String, Vertex>()
        edges.forEachIndexed { index, edge ->
            val ka = nodeKey(edge.a)
            val kb = nodeKey(edge.b)
            adjacency.getOrPut(ka) { ArrayList() }.add(index)
            adjacency.getOrPut(kb) { ArrayList() }.add(index)
            nodeVertices.putIfAbsent(ka, edge.a)
            nodeVertices.putIfAbsent(kb, edge.b)
        }

        // Accept connected source linework only when every node in its loop
        // has exactly two incident segments. No endpoint gap is ever bridged.
        val used = BooleanArray(edges.size)
        for (startEdge in edges.indices) {
            if (used[startEdge]) continue
            val first = edges[startEdge].a
            val firstKey = nodeKey(first)
            var current = edges[startEdge].b
            var previousEdge = startEdge
            val route = ArrayList<Vertex>()
            route.add(first)
            route.add(current)
            used[startEdge] = true
            var closed = false
            var valid = true
            var steps = 0
            while (steps++ <= edges.size) {
                val key = nodeKey(current)
                if (key == firstKey) {
                    closed = true
                    route.removeAt(route.lastIndex)
                    break
                }
                val incident = adjacency[key]
                if (incident == null || incident.size != 2) {
                    valid = false
                    break
                }
                val nextEdge = incident.firstOrNull { it != previousEdge }
                if (nextEdge == null || (used[nextEdge] && nextEdge != startEdge)) {
                    valid = false
                    break
                }
                used[nextEdge] = true
                val edge = edges[nextEdge]
                val next = if (nodeKey(edge.a) == key) edge.b else edge.a
                previousEdge = nextEdge
                current = next
                if (nodeKey(current) != firstKey) route.add(current)
            }
            if (valid && closed && route.size >= 3) addClosedRing(route)
        }

        // Diagnose only the connected source component nearest the user's tap.
        // This prevents unrelated open endpoints elsewhere in the drawing from
        // being reported as obstacles for the selected parcel.
        val componentOf = IntArray(edges.size) { -1 }
        val components = ArrayList<MutableList<Int>>()
        for (seed in edges.indices) {
            if (componentOf[seed] >= 0) continue
            val componentId = components.size
            val componentEdges = ArrayList<Int>()
            val queue = ArrayDeque<Int>()
            queue.add(seed)
            componentOf[seed] = componentId
            while (queue.isNotEmpty()) {
                val edgeIndex = queue.removeFirst()
                componentEdges.add(edgeIndex)
                val edge = edges[edgeIndex]
                listOf(nodeKey(edge.a), nodeKey(edge.b)).forEach { key ->
                    adjacency[key].orEmpty().forEach { neighbor ->
                        if (componentOf[neighbor] < 0) {
                            componentOf[neighbor] = componentId
                            queue.add(neighbor)
                        }
                    }
                }
            }
            components.add(componentEdges)
        }
        fun pointToSegmentDistance(p: Vertex, edge: Edge): Double {
            val dx = edge.b.e - edge.a.e
            val dy = edge.b.n - edge.a.n
            val length2 = dx * dx + dy * dy
            val t = if (length2 <= 1e-18) 0.0 else
                (((p.e - edge.a.e) * dx + (p.n - edge.a.n) * dy) / length2).coerceIn(0.0, 1.0)
            return hypot(p.e - (edge.a.e + t * dx), p.n - (edge.a.n + t * dy))
        }
        val selectedComponent = components.indices.minByOrNull { id ->
            components[id].minOfOrNull { edgeIndex ->
                pointToSegmentDistance(pick, edges[edgeIndex])
            } ?: Double.POSITIVE_INFINITY
        }
        val selectedEdgeSet = selectedComponent?.let { components[it].toHashSet() }.orEmpty()
        val selectedNodeKeys = selectedEdgeSet.flatMap { index ->
            listOf(nodeKey(edges[index].a), nodeKey(edges[index].b))
        }.toSet()
        val openEnds = selectedNodeKeys.asSequence()
            .filter { key -> adjacency[key]?.size == 1 }
            .mapNotNull { nodeVertices[it] }
            .toList()
        val gaps = LinkedHashMap<String, Vertex>()
        openEnds.forEachIndexed { i, a ->
            var nearest: Vertex? = null
            var nearestDistance = Double.POSITIVE_INFINITY
            openEnds.forEachIndexed { j, b ->
                if (j == i) return@forEachIndexed
                val distance = hypot(a.e - b.e, a.n - b.n)
                if (distance > 0.001 && distance <= 2.0 && distance < nearestDistance) {
                    nearest = b
                    nearestDistance = distance
                }
            }
            nearest?.let { b ->
                gaps[nodeKey(a)] = a
                gaps[nodeKey(b)] = b
            }
        }
        return rings to gaps.values.toList()
    }

    private fun performAutoBoundaryPick(point: Vertex) {
        clearAutoBoundaryGapMarkers()
        val (rings, gaps) = autoBoundaryRingsAndGaps(point)
        val selected = rings.asSequence()
            .filter { ring -> pointInBoundary(point, ring + ring.first()) }
            .minByOrNull { ring ->
                abs(ring.indices.sumOf { i ->
                    val a = ring[i]
                    val b = ring[(i + 1) % ring.size]
                    a.e * b.n - b.e * a.n
                }) * 0.5
            }
        if (selected == null) {
            if (gaps.isNotEmpty()) showAutoBoundaryGapMarkers(gaps)
            onAutoBoundaryResult?.invoke(
                if (gaps.isNotEmpty()) "محدوده بسته پیدا نشد؛ دایره‌های قرمز محل سرخط‌های متصل‌نشده را نشان می‌دهند."
                else "در نقطه انتخاب‌شده مرز بسته‌ای پیدا نشد؛ خطوط منبع بدون تغییر باقی ماندند."
            )
            return
        }

        val xy = DoubleArray(selected.size * 2)
        selected.forEachIndexed { index, vertex ->
            xy[index * 2] = vertex.e
            xy[index * 2 + 1] = vertex.n
        }
        val created = CadEntity(
            xy = xy,
            closed = true,
            layer = "BOUNDARY",
            colorArgb = Color.rgb(40, 210, 120)
        )
        boundaryCreatedEntity = null
        cadGeometry.add(created)
        invalidateCadRenderCache()
        invalidateVisibleCadQuery()
        scheduleLinePathBuild()
        mode = Mode.POINTS
        onAutoBoundaryResult?.invoke("باندری اتوماتیک ساخته شد؛ " + boundaryTraceStats(selected))
        onAutoBoundarySelected?.invoke(selected)
        invalidate()
    }

    private fun pointInBoundary(point: Vertex, ring: List<Vertex>): Boolean {
        if (ring.size < 4) return false
        var inside = false
        var j = ring.lastIndex
        for (i in ring.indices) {
            val a = ring[i]
            val b = ring[j]
            val crosses = (a.n > point.n) != (b.n > point.n) &&
                point.e < (b.e - a.e) * (point.n - a.n) / ((b.n - a.n).let { if (abs(it) < 1e-15) 1e-15 else it }) + a.e
            if (crosses) inside = !inside
            j = i
        }
        return inside
    }

    /**
     * Finalizes the user-traced route as a real closed CAD POLYLINE.
     * The duplicate closing vertex is omitted from xy because CadEntity.closed
     * carries the closure flag. Existing source entities are left untouched.
     */
    private fun closeBoundaryTraceAsPolyline(): Boolean {
        if (boundaryTraceClosed || boundaryTracePoints.size < 3) return false
        val ring = boundaryTracePoints.toList().let { points ->
            if (points.size > 1 && hypot(points.first().e - points.last().e, points.first().n - points.last().n) <= 0.15)
                points.dropLast(1) else points
        }
        if (ring.size < 3) return false
        val area = abs(ring.indices.sumOf { i ->
            val a = ring[i]
            val b = ring[(i + 1) % ring.size]
            a.e * b.n - b.e * a.n
        }) * 0.5
        if (!area.isFinite() || area <= 1e-8) {
            onBoundaryTraceMessage?.invoke("مسیر بسته مساحت معتبر ندارد؛ دوباره مرز را انتخاب کن.")
            return false
        }

        // Add a distinct CAD entity to the active geometry store. This is a new
        // boundary object, not an edit to any imported LINE/POLYLINE.
        val xy = DoubleArray(ring.size * 2)
        ring.forEachIndexed { index, vertex ->
            xy[index * 2] = vertex.e
            xy[index * 2 + 1] = vertex.n
        }
        val boundaryEntity = CadEntity(
            xy = xy,
            closed = true,
            layer = "BOUNDARY",
            colorArgb = Color.rgb(40, 210, 120)
        )
        boundaryCreatedEntity = boundaryEntity
        cadGeometry.add(boundaryEntity)
        invalidateCadRenderCache()
        invalidateVisibleCadQuery()
        scheduleLinePathBuild()

        boundaryTracePoints.clear()
        boundaryTracePoints.addAll(ring)
        boundaryTracePoints.add(ring.first())
        boundaryTraceClosed = true
        mode = Mode.BOUNDARY_PICK
        onBoundaryTraceClosed?.invoke(boundaryTraceStats(ring))
        invalidate()
        return true
    }

    private fun boundaryTraceStats(ring: List<Vertex>): String {
        if (ring.size < 3) return ""
        val area = abs(ring.indices.sumOf { i ->
            val p = ring[i]
            val q = ring[(i + 1) % ring.size]
            p.e * q.n - q.e * p.n
        }) * 0.5
        val perimeter = ring.indices.sumOf { i ->
            val p = ring[i]
            val q = ring[(i + 1) % ring.size]
            hypot(q.e - p.e, q.n - p.n)
        }
        val width = ring.maxOf { it.e } - ring.minOf { it.e }
        val height = ring.maxOf { it.n } - ring.minOf { it.n }
        return String.format(
            Locale.US,
            "ابعاد محدوده: %.2f × %.2f m   |   محیط: %.2f m   |   مساحت: %.2f m²",
            width, height, perimeter, area
        )
    }

    fun cancelBoundaryTrace() {
        if (mode != Mode.BOUNDARY_TRACE && mode != Mode.BOUNDARY_PICK) return
        boundaryCreatedEntity?.let { created ->
            val indices = cadGeometry.all().mapIndexedNotNull { index, entity ->
                if (entity === created) index else null
            }.toSet()
            removeCadEntitiesAt(indices)
        }
        boundaryCreatedEntity = null
        boundaryTracePoints.clear()
        boundaryTraceCursor = null
        boundaryTraceClosed = false
        boundaryActiveSegment = null
        boundaryStartProgress = 0.0
        boundaryActiveProgress = 0.0
        boundaryTravelDirection = 0
        boundaryPendingJunction = null
        snapPreview = null
        snapKind = ""
        mode = Mode.POINTS
        onBoundaryTraceCancelled?.invoke()
        onSnapOverlayInvalidated?.invoke()
        invalidate()
    }

    private fun finishBoundaryTraceIfNearStart(candidate: Vertex?): Boolean {
        if (mode != Mode.BOUNDARY_TRACE || candidate == null || boundaryTracePoints.size < 3) return false
        val first = boundaryTracePoints.first()
        if (hypot(candidate.e - first.e, candidate.n - first.n) > 0.15) return false
        return closeBoundaryTraceAsPolyline()
    }

    private data class DimensionMark(val a: Vertex, val b: Vertex, val distance: Double)
    private val dimensionMarks = mutableListOf<DimensionMark>()
    private var dimensionStart: Vertex? = null
    private val layerVisibility = mutableMapOf<String, Boolean>()

    fun availableLayers(): List<String> =
        (finishedLines.flatMap { it.map { vertex -> vertex.layer } } + currentLine.map { it.layer } +
            dxfTexts.map { it.layer } + dxfHatches.map { it.layer } + cadGeometry.all().map { it.layer })
            .filter { it.isNotBlank() }.distinct().sorted()
    fun isLayerVisible(name: String): Boolean = layerVisibility[name] != false
    fun setLayerVisibility(name: String, visible: Boolean) { layerVisibility[name] = visible; invalidate() }
    fun clearDimensions() { dimensionMarks.clear(); dimensionStart = null; invalidate() }

    fun clearDrawingState() {
        // A new/switching drawing must not retain CAD entities from the previous document.
        cadGeometry = GeometryStore()
        invalidateVisibleCadQuery()
        invalidateCadRenderCache()
        dimensionMarks.clear()
        dimensionStart = null
        layerVisibility.clear()
        pastePreviewPoints = emptyList()
        pastePreviewLines = emptyList()
        pasteAnchor = null
        clearCruiseOverlay()
        highlightedLineIndices = emptySet()
        selectedVertex = null
        selectedPointId = null
        snapPreview = null
        snapKind = ""
        polylinePreview = null
        boxSelecting = false
        longPressTriggered = false
        alignRubberAnchor = null
        alignCursorInitialized = false
        invalidate()
    }

    fun appendDimensionEntities(out: StringBuilder) {
        dimensionMarks.forEach { mark ->
            val dx = mark.b.e - mark.a.e
            val dy = mark.b.n - mark.a.n
            val length = hypot(dx, dy).coerceAtLeast(1e-9)
            val offset = max(length * 0.025, 0.15)
            val nx = -dy / length * offset
            val ny = dx / length * offset
            val ax = mark.a.e + nx; val ay = mark.a.n + ny
            val bx = mark.b.e + nx; val by = mark.b.n + ny
            fun line(x1: Double, y1: Double, x2: Double, y2: Double) {
                out.append("0\nLINE\n8\nDIMENSIONS\n10\n")
                out.append(String.format(Locale.US, "%.6f", x1)).append("\n20\n")
                out.append(String.format(Locale.US, "%.6f", y1)).append("\n11\n")
                out.append(String.format(Locale.US, "%.6f", x2)).append("\n21\n")
                out.append(String.format(Locale.US, "%.6f", y2)).append("\n")
            }
            line(mark.a.e, mark.a.n, ax, ay)
            line(mark.b.e, mark.b.n, bx, by)
            line(ax, ay, bx, by)
            out.append("0\nTEXT\n8\nDIMENSIONS\n10\n")
            out.append(String.format(Locale.US, "%.6f", (ax + bx) / 2.0)).append("\n20\n")
            out.append(String.format(Locale.US, "%.6f", (ay + by) / 2.0 + offset * 0.35)).append("\n40\n")
            out.append(String.format(Locale.US, "%.6f", max(offset * 0.45, 0.08))).append("\n1\n")
            out.append(String.format(Locale.US, "%.3f m", mark.distance)).append("\n")
        }
    }

    private var pointerX = 0f
    private var pointerY = 0f
    var onCursorMoved: ((Vertex) -> Unit)? = null
    private var cursorScreenX = 0f
    private var cursorScreenY = 0f
    private var cursorInitialized = false
    private val coordinateCursorOffsetY get() = dpLocal(90f)

    // Native Android loupe is retained only for polyline/ALIGN drafting.
    // Coordinate cursor mode intentionally has no magnifier; automatic snaps
    // remain active and are resolved at the visible cursor tip.
    private var polylineMagnifier: Magnifier? = null

    private fun updatePolylineMagnifier(sourceX: Float, sourceY: Float) {
        if (android.os.Build.VERSION.SDK_INT < 28 ||
            (mode != Mode.POLYLINE && mode != Mode.ALIGN_PICK)) return
        runCatching {
            val loupe = polylineMagnifier ?: Magnifier.Builder(this)
                .setSize(dpLocal(104f).toInt(), dpLocal(104f).toInt())
                .setCornerRadius(dpLocal(52f).toFloat())
                .setElevation(dpLocal(10f).toFloat())
                .apply {
                    if (android.os.Build.VERSION.SDK_INT >= 29) setInitialZoom(2.4f)
                }
                .build()
                .also { polylineMagnifier = it }
            // The loupe source follows the finger-controlled CAD cursor only.
            // Never recenter it on a snap candidate: the snap glyph belongs to
            // the separate transparent overlay and must remain on the real feature.
            // This keeps the loupe free of snap markers/crosshair graphics.
            loupe.show(
                sourceX.coerceIn(1f, (width - 1).coerceAtLeast(1).toFloat()),
                sourceY.coerceIn(1f, (height - 1).coerceAtLeast(1).toFloat())
            )
        }
    }

    private fun hidePolylineMagnifier() {
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            runCatching {
                polylineMagnifier?.dismiss()
            }
        }
    }

    private fun updateControlledCursor(fingerX: Float, fingerY: Float) {
        cursorScreenX = fingerX
        // Keep the complete cursor glyph above the finger. Its start circle
        // must never sit underneath the user's fingertip.
        cursorScreenY = (fingerY - coordinateCursorOffsetY).coerceIn(dpLocal(8f), height - dpLocal(8f))
        cursorInitialized = true

        // Resolve every supported object snap continuously at the visible arrow tip.
        // Keep the previous snap briefly while the pointer crosses the capture edge,
        // preventing the coordinate readout from flickering on/off between frames.
        val snapActive = mode == Mode.CURSOR || mode == Mode.POLYLINE || mode == Mode.DIMENSION
        val previousSnap = snapPreview
        val previousKind = snapKind
        val resolvedSnap = if (snapActive) findSnapVertex(cursorScreenX, cursorScreenY) else null
        val retainedSnap = if (snapActive && resolvedSnap == null && previousSnap != null) {
            val previousScreen = screen(previousSnap)
            if (hypot(previousScreen.x - cursorScreenX, previousScreen.y - cursorScreenY) <= dpLocal(58f)) previousSnap else null
        } else resolvedSnap
        snapPreview = retainedSnap
        if (!snapActive || retainedSnap == null) {
            snapKind = ""
        } else if (resolvedSnap == null) {
            snapKind = previousKind
        }
        onCursorMoved?.invoke(retainedSnap ?: world(cursorScreenX, cursorScreenY))
        invalidate()
    }
    // Cursor is deliberately offset above the finger, like CAD touch drafting.
    private val cursorOffsetY get() = dpLocal(58f)
    private fun cursorX(x: Float) = x
    private fun cursorY(y: Float) = (y - cursorOffsetY).coerceIn(dpLocal(8f), height - dpLocal(8f))
    var snapPreview: Vertex? = null
        set(value) {
            field = value
            onSnapOverlayInvalidated?.invoke()
        }
    var snapKind: String = ""
        set(value) {
            field = value
            onSnapOverlayInvalidated?.invoke()
        }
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
    // Temporary review-only geometry; never inserted into the drawing model.
    internal var splitReviewPiece: SplitGeometry.Piece? = null
    private var dxfTexts: List<DxfText> = emptyList()
    private var dxfHatches: List<HatchRegion> = emptyList()

    // Fast CAD geometry remains in its spatial index instead of being expanded
    // into thousands of heavyweight SurveyPoint/Vertex objects.
    @Volatile private var cadGeometry = GeometryStore()
    // Reuse a padded viewport query while the camera remains inside it. Pinch
    // frames no longer allocate a fresh spatial-index result on every redraw.
    private var cachedVisibleCad: List<CadEntity> = emptyList()
    private var cachedVisibleRect: WorldRect? = null
    private var cachedVisibleStore: GeometryStore? = null
    private fun invalidateVisibleCadQuery() {
        cachedVisibleRect = null
        cachedVisibleStore = null
        cachedVisibleCad = emptyList()
    }

    private data class CachedCadRender(
        val originE: Double,
        val originN: Double,
        val boundary: Path,
        val hatchFill: Path?,
        val hatchPattern: Path?
    )
    // UI thread owns this bounded LRU and pending set. Expensive tessellation is
    // performed by one worker; a pinch frame only transforms already-built Paths.
    private val cadRenderCache = object : java.util.LinkedHashMap<CadEntity, CachedCadRender>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CadEntity, CachedCadRender>?): Boolean =
            size > 3072
    }
    private val pendingCadRenders = HashSet<CadEntity>()
    // HatchRegion contains large vertex lists; identity keys avoid hashing every vertex per frame.
    private val hatchRegionCache = java.util.IdentityHashMap<HatchRegion, CachedCadRender>()
    private val pendingHatchRegions = java.util.Collections.newSetFromMap(
        java.util.IdentityHashMap<HatchRegion, Boolean>()
    )
    private val cadRenderExecutor = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
        java.util.concurrent.LinkedBlockingQueue<Runnable>(64),
        java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy()
    )
    private var cadRenderGeneration = 0L

    private fun invalidateCadRenderCache() {
        cadRenderGeneration++
        pendingCadRenders.clear()
        pendingHatchRegions.clear()
        cadRenderCache.clear()
        hatchRegionCache.clear()
        cadRenderExecutor.queue.clear()
    }

    private fun buildCadRender(entity: CadEntity): CachedCadRender {
        val originE = entity.xy.getOrElse(0) { 0.0 }
        val originN = entity.xy.getOrElse(1) { 0.0 }
        fun localPath(coords: DoubleArray, close: Boolean): Path {
            val path = Path()
            if (coords.size >= 2) {
                path.moveTo((coords[0] - originE).toFloat(), (coords[1] - originN).toFloat())
                var i = 2
                while (i + 1 < coords.size) {
                    path.lineTo((coords[i] - originE).toFloat(), (coords[i + 1] - originN).toFloat())
                    i += 2
                }
                if (close) path.close()
            }
            return path
        }
        val boundary = localPath(entity.xy, entity.closed)
        if (entity.hatchLoops.isEmpty()) return CachedCadRender(originE, originN, boundary, null, null)

        val fill = Path().apply { fillType = Path.FillType.EVEN_ODD }
        entity.hatchLoops.forEach { loop -> if (loop.size >= 6) fill.addPath(localPath(loop, true)) }
        val pattern = Path()
        val loops = entity.hatchLoops.filter { it.size >= 6 }
        if (loops.isNotEmpty() && !entity.hatchSolid) {
            if (entity.hatchPatternLines.isNotEmpty()) {
                val b = entity.bounds()
                val segments = HatchPatternEngine.generate(
                    loops, entity.hatchPatternLines,
                    WorldRect(b[0], b[1], b[2], b[3]),
                    maxLinesPerDefinition = 600, maxSegments = 12000, maxWork = 500000L
                )
                segments.forEach { seg ->
                    pattern.moveTo((seg.x1 - originE).toFloat(), (seg.y1 - originN).toFloat())
                    pattern.lineTo((seg.x2 - originE).toFloat(), (seg.y2 - originN).toFloat())
                }
            } else {
                val angle = Math.toRadians(entity.hatchAngleDegrees)
                val dx = kotlin.math.cos(angle); val dy = kotlin.math.sin(angle)
                val nx = -dy; val ny = dx
                var minP = Double.POSITIVE_INFINITY
                var maxP = Double.NEGATIVE_INFINITY
                loops.forEach { loop ->
                    var i = 0
                    while (i + 1 < loop.size) {
                        val p = loop[i] * nx + loop[i + 1] * ny
                        minP = min(minP, p); maxP = max(maxP, p); i += 2
                    }
                }
                val spacing = entity.hatchSpacing.takeIf { it.isFinite() && it > 1e-9 } ?: 0.0
                if (spacing > 0.0 && minP.isFinite() && maxP.isFinite()) {
                    val first = kotlin.math.ceil(minP / spacing).toLong()
                    val last = kotlin.math.floor(maxP / spacing).toLong()
                    val total = (last - first + 1L).coerceAtLeast(0L)
                    val stride = kotlin.math.ceil(total / 1200.0).toLong().coerceAtLeast(1L)
                    val intersections = ArrayList<Double>()
                    var line = first
                    var work = 0L
                    while (line <= last && work < 500000L) {
                        val projection = line.toDouble() * spacing
                        intersections.clear()
                        for (loop in loops) {
                            var i = 0; var j = loop.size - 2
                            while (i < loop.size && work < 500000L) {
                                val x1 = loop[j]; val y1 = loop[j + 1]
                                val x2 = loop[i]; val y2 = loop[i + 1]
                                val p1 = x1 * nx + y1 * ny
                                val p2 = x2 * nx + y2 * ny
                                if ((p1 <= projection && p2 > projection) || (p2 <= projection && p1 > projection)) {
                                    val t = (projection - p1) / (p2 - p1)
                                    intersections.add((x1 + t * (x2 - x1)) * dx + (y1 + t * (y2 - y1)) * dy)
                                }
                                j = i; i += 2; work++
                            }
                        }
                        intersections.sort()
                        var k = 0
                        while (k + 1 < intersections.size) {
                            val a = intersections[k]; val b = intersections[k + 1]
                            pattern.moveTo((dx * a + nx * projection - originE).toFloat(),
                                (dy * a + ny * projection - originN).toFloat())
                            pattern.lineTo((dx * b + nx * projection - originE).toFloat(),
                                (dy * b + ny * projection - originN).toFloat())
                            k += 2
                        }
                        line += stride
                    }
                }
            }
        }
        return CachedCadRender(originE, originN, boundary, fill, if (pattern.isEmpty) null else pattern)
    }

    private fun requestCadRender(entity: CadEntity) {
        if (entity in pendingCadRenders || pendingCadRenders.size + pendingHatchRegions.size >= 64) return
        pendingCadRenders.add(entity)
        val generation = cadRenderGeneration
        cadRenderExecutor.execute {
            val result = runCatching { buildCadRender(entity) }.getOrNull()
            post {
                pendingCadRenders.remove(entity)
                if (generation == cadRenderGeneration && result != null) {
                    cadRenderCache[entity] = result
                    postInvalidateOnAnimation()
                }
            }
        }
    }

    private fun buildHatchRegionRender(hatch: HatchRegion): CachedCadRender {
        val loops = hatch.loops.ifEmpty { listOf(hatch.boundary) }.filter { it.size >= 3 }
        val origin = loops.firstOrNull()?.firstOrNull() ?: Vertex(0.0, 0.0)
        val boundary = Path().apply { fillType = Path.FillType.EVEN_ODD }
        loops.forEach { loop ->
            if (loop.isNotEmpty()) {
                boundary.moveTo((loop[0].e - origin.e).toFloat(), (loop[0].n - origin.n).toFloat())
                for (i in 1 until loop.size) boundary.lineTo((loop[i].e - origin.e).toFloat(), (loop[i].n - origin.n).toFloat())
                boundary.close()
            }
        }
        val pattern = Path()
        if (!hatch.solid && hatch.spacing.isFinite() && hatch.spacing > 1e-9) {
            val angle = Math.toRadians(-hatch.angle)
            val dx = kotlin.math.cos(angle); val dy = kotlin.math.sin(angle)
            val nx = -dy; val ny = dx
            var minP = Double.POSITIVE_INFINITY; var maxP = Double.NEGATIVE_INFINITY
            loops.forEach { loop -> loop.forEach { p ->
                val projection = p.e * nx + p.n * ny
                minP = min(minP, projection); maxP = max(maxP, projection)
            } }
            if (minP.isFinite() && maxP.isFinite()) {
                val first = kotlin.math.ceil(minP / hatch.spacing).toLong()
                val last = kotlin.math.floor(maxP / hatch.spacing).toLong()
                val total = (last - first + 1L).coerceAtLeast(0L)
                val stride = kotlin.math.ceil(total / 1200.0).toLong().coerceAtLeast(1L)
                val intersections = ArrayList<Double>()
                var line = first; var work = 0L
                while (line <= last && work < 500000L) {
                    val projection = line.toDouble() * hatch.spacing
                    intersections.clear()
                    for (loop in loops) {
                        if (loop.size < 3) continue
                        var i = 0; var j = loop.size - 1
                        while (i < loop.size && work < 500000L) {
                            val p1 = loop[j]; val p2 = loop[i]
                            val a = p1.e * nx + p1.n * ny
                            val b = p2.e * nx + p2.n * ny
                            if ((a <= projection && b > projection) || (b <= projection && a > projection)) {
                                val t = (projection - a) / (b - a)
                                intersections.add((p1.e + t * (p2.e - p1.e)) * dx + (p1.n + t * (p2.n - p1.n)) * dy)
                            }
                            j = i; i++; work++
                        }
                    }
                    intersections.sort()
                    var k = 0
                    while (k + 1 < intersections.size) {
                        val a = intersections[k]; val b = intersections[k + 1]
                        pattern.moveTo((dx * a + nx * projection - origin.e).toFloat(),
                            (dy * a + ny * projection - origin.n).toFloat())
                        pattern.lineTo((dx * b + nx * projection - origin.e).toFloat(),
                            (dy * b + ny * projection - origin.n).toFloat())
                        k += 2
                    }
                    line += stride
                }
            }
        }
        return CachedCadRender(origin.e, origin.n, boundary, boundary, if (pattern.isEmpty) null else pattern)
    }

    private fun requestHatchRegion(hatch: HatchRegion) {
        if (hatch in pendingHatchRegions || pendingCadRenders.size + pendingHatchRegions.size >= 64) return
        pendingHatchRegions.add(hatch)
        val generation = cadRenderGeneration
        cadRenderExecutor.execute {
            val result = runCatching { buildHatchRegionRender(hatch) }.getOrNull()
            post {
                pendingHatchRegions.remove(hatch)
                if (generation == cadRenderGeneration && result != null) {
                    if (hatchRegionCache.size >= 1024 && !hatchRegionCache.containsKey(hatch)) {
                        val iterator = hatchRegionCache.keys.iterator()
                        if (iterator.hasNext()) hatchRegionCache.remove(iterator.next())
                    }
                    hatchRegionCache[hatch] = result
                    postInvalidateOnAnimation()
                }
            }
        }
    }

    private fun drawCachedHatchRegion(canvas: Canvas, hatch: HatchRegion, cached: CachedCadRender) {
        val scale = (baseScale * zoom).coerceAtLeast(1e-8f)
        val sx = width / 2f + ((cached.originE - centerE) * scale).toFloat() + panX
        val sy = height / 2f - ((cached.originN - centerN) * scale).toFloat() + panY
        canvas.save()
        canvas.translate(sx, sy)
        canvas.scale(scale, -scale)
        paint.color = hatch.color
        paint.style = Paint.Style.FILL
        paint.alpha = if (hatch.solid) 70 else 45
        canvas.drawPath(cached.boundary, paint)
        paint.alpha = 255
        if (!hatch.solid && !multiTouchGesture && cached.hatchPattern != null) {
            canvas.save()
            canvas.clipPath(cached.hatchFill ?: cached.boundary)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1f / scale
            paint.alpha = 210
            canvas.drawPath(cached.hatchPattern, paint)
            paint.alpha = 255
            canvas.restore()
        }
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.2f / scale
        canvas.drawPath(cached.boundary, paint)
        canvas.restore()
    }

    private fun drawCachedCadEntity(canvas: Canvas, entity: CadEntity, cached: CachedCadRender) {
        val scale = (baseScale * zoom).coerceAtLeast(1e-8f)
        val sx = width / 2f + ((cached.originE - centerE) * scale).toFloat() + panX
        val sy = height / 2f - ((cached.originN - centerN) * scale).toFloat() + panY
        canvas.save()
        canvas.translate(sx, sy)
        canvas.scale(scale, -scale)
        paint.color = entity.colorArgb ?: Color.rgb(220, 225, 230)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.5f / scale
        if (entity.hatchLoops.isNotEmpty() && cached.hatchFill != null) {
            if (entity.hatchSolid) {
                paint.style = Paint.Style.FILL
                paint.alpha = 70
                canvas.drawPath(cached.hatchFill, paint)
                paint.alpha = 255
            } else if (!multiTouchGesture && cached.hatchPattern != null) {
                canvas.save()
                canvas.clipPath(cached.hatchFill)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1.0f / scale
                paint.alpha = 210
                canvas.drawPath(cached.hatchPattern, paint)
                paint.alpha = 255
                canvas.restore()
            }
        }
        paint.style = Paint.Style.STROKE
        canvas.drawPath(cached.boundary, paint)
        canvas.restore()
    }

    fun allCadEntities(): List<CadEntity> = cadGeometry.all()

    fun setCadEntities(entities: List<CadEntity>) {
        val store = GeometryStore()
        store.addAll(entities)
        setCadGeometry(store)
    }

    fun captureViewportState() = DrawingViewportState(centerE, centerN, baseScale, zoom, panX, panY)

    fun restoreViewportState(state: DrawingViewportState) {
        centerE = state.centerE
        centerN = state.centerN
        baseScale = state.baseScale.coerceAtLeast(1e-8f)
        zoom = state.zoom.coerceIn(0.15f, 10000000f)
        panX = state.panX
        panY = state.panY
        initialized = true
        invalidate()
    }

    fun captureLayerVisibility(): Map<String, Boolean> = HashMap(layerVisibility)

    fun restoreLayerVisibility(state: Map<String, Boolean>) {
        layerVisibility.clear()
        layerVisibility.putAll(state)
        invalidate()
    }

    fun setCadGeometry(store: GeometryStore) {
        cadGeometry = store
        invalidateVisibleCadQuery()
        invalidateCadRenderCache()
        invalidate()
    }

    /** Merge a newly imported DXF into the active map, preserving prior CAD entities. */
    fun appendCadGeometry(store: GeometryStore) {
        if (store.size() == 0) return
        cadGeometry.addAll(store.all())
        // Imported QCAD entities change the world-space geometry cache as well
        // as the visible spatial query. Invalidate both before rebuilding paths.
        invalidateCadRenderCache()
        invalidateVisibleCadQuery()
        scheduleLinePathBuild()
        invalidate()
    }

    fun cadEntitiesAt(indices: Set<Int>): List<CadEntity> =
        cadGeometry.all().mapIndexedNotNull { index, entity -> if (index in indices) entity else null }

    fun updateCadEntitiesAt(indices: Set<Int>, transform: (CadEntity) -> CadEntity) {
        if (indices.isEmpty()) return
        val all = cadGeometry.all()
        cadGeometry.replaceAll(all.mapIndexed { index, entity ->
            if (index in indices) transform(entity) else entity
        })
        invalidateCadRenderCache()
        invalidateVisibleCadQuery()
        scheduleLinePathBuild()
        invalidate()
    }

    fun removeCadEntitiesAt(indices: Set<Int>) {
        if (indices.isEmpty()) return
        val all = cadGeometry.all()
        cadGeometry.replaceAll(all.filterIndexed { index, _ -> index !in indices })
        invalidateCadRenderCache()
        invalidateVisibleCadQuery()
        scheduleLinePathBuild()
        invalidate()
    }

    fun appendCadEntities(entities: List<CadEntity>) {
        if (entities.isEmpty()) return
        val store = GeometryStore()
        store.addAll(entities)
        appendCadGeometry(store)
    }

    private val drawingEngine = UnifiedDrawingEngine()

    // Cached world-space paths keep large DXF polylines from being rebuilt on
    // every frame. Path generation runs off the UI thread; rendering only applies
    // the current pan/zoom matrix and draws a small number of cached paths.
    private val pathCacheLock = Any()
    // Isolated paint state for cached geometry: hatch/text/selection drawing
    // must not leak alpha, dash effects, caps, or fill style into map lines.
    private val lineCachePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        alpha = 255
    }
    // One bounded worker owns CAD path-cache construction. New requests replace
    // queued stale work instead of spawning an unbounded number of threads.
    private val pathCacheExecutor = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
        java.util.concurrent.LinkedBlockingQueue()
    )
    @Volatile private var cachedLinePaths: Map<Pair<String, Int>, Path> = emptyMap()
    @Volatile private var cachedSelectedPaths: Map<String, Path> = emptyMap()
    @Volatile private var cachedOriginE = 0.0
    @Volatile private var cachedOriginN = 0.0
    private var pathBuildVersion = 0
    private var lastScheduledLineSignature = Long.MIN_VALUE
    private var lastScheduledSelection: Set<Int> = emptySet()
    private var lastScheduledOriginE = Double.NaN
    private var lastScheduledOriginN = Double.NaN

    /** All survey and CAD entities are published to one shared drawing snapshot. */
    fun setDocument(
        points: List<SurveyPoint>,
        lines: List<List<Vertex>>,
        active: List<Vertex>,
        surface: DesignSurface? = null,
        texts: List<DxfText> = dxfTexts,
        hatches: List<HatchRegion> = dxfHatches
    ) {
        val document = drawingEngine.publish(points, lines, active, surface, texts, hatches)
        surveyPoints = document.points
        finishedLines = document.lines
        currentLine = document.activeLine
        designSurface = document.surface
        dxfTexts = document.texts
        dxfHatches = document.hatches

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
        scheduleLinePathBuild()
        invalidate()
    }

    fun setAnnotations(texts: List<DxfText>, hatches: List<HatchRegion>) {
        setDocument(surveyPoints, finishedLines, currentLine, designSurface, texts, hatches)
    }

    private fun lineGeometrySignature(lines: List<List<Vertex>>): Long {
        // Hash every immutable vertex in the cache snapshot. Sampling only the
        // first/middle/last vertices missed edits in long polylines.
        var signature = 1125899906842597L
        signature = signature * 31L + lines.size.toLong()
        lines.forEach { line ->
            signature = signature * 31L + line.size.toLong()
            line.forEach { vertex ->
                signature = signature * 31L + java.lang.Double.doubleToLongBits(vertex.e)
                signature = signature * 31L + java.lang.Double.doubleToLongBits(vertex.n)
                signature = signature * 31L + vertex.color.toLong()
                signature = signature * 31L + vertex.layer.hashCode().toLong()
            }
        }
        return signature
    }

    private fun scheduleLinePathBuild() {
        val selection = highlightedLineIndices.toSet()
        val originE = centerE
        val originN = centerN
        // Detach the worker from mutable document lists. Vertex is immutable,
        // so copying each line's references is sufficient and avoids copying geometry.
        val snapshot: List<List<Vertex>> = finishedLines.map { it.toList() }
        val version = synchronized(pathCacheLock) {
            pathBuildVersion += 1
            pathBuildVersion
        }

        // Keep only the newest pending cache request. This prevents rapid GPS,
        // survey, or view updates from creating a backlog of obsolete CAD jobs.
        pathCacheExecutor.queue.clear()
        pathCacheExecutor.execute {
            try {
                val signature = lineGeometrySignature(snapshot)
                val alreadyBuilt = synchronized(pathCacheLock) {
                    signature == lastScheduledLineSignature &&
                        selection == lastScheduledSelection &&
                        originE == lastScheduledOriginE &&
                        originN == lastScheduledOriginN
                }
                if (alreadyBuilt) return@execute

                if (snapshot.isEmpty()) {
                    synchronized(pathCacheLock) {
                        if (version == pathBuildVersion) {
                            cachedLinePaths = emptyMap()
                            cachedSelectedPaths = emptyMap()
                            cachedOriginE = originE
                            cachedOriginN = originN
                            lastScheduledLineSignature = signature
                            lastScheduledSelection = selection
                            lastScheduledOriginE = originE
                            lastScheduledOriginN = originN
                        }
                    }
                    postInvalidateOnAnimation()
                    return@execute
                }

                val paths = HashMap<Pair<String, Int>, Path>()
                val selectedPaths = HashMap<String, Path>()
                snapshot.forEachIndexed { index, line ->
                    if (synchronized(pathCacheLock) { version != pathBuildVersion }) return@execute
                    if (line.size < 2) return@forEachIndexed
                    val layer = line.first().layer
                    val target = if (index in selection) {
                        selectedPaths.getOrPut(layer) { Path() }
                    } else {
                        paths.getOrPut(layer to line.first().color) { Path() }
                    }
                    var started = false
                    line.forEach { vertex ->
                        if (!vertex.e.isFinite() || !vertex.n.isFinite()) {
                            // Never bridge across invalid coordinates: that can
                            // create apparent exploded/stray segments.
                            started = false
                            return@forEach
                        }
                        val x = (vertex.e - originE).toFloat()
                        val y = (vertex.n - originN).toFloat()
                        if (!started) {
                            target.moveTo(x, y)
                            started = true
                        } else {
                            target.lineTo(x, y)
                        }
                    }
                }
                synchronized(pathCacheLock) {
                    if (version == pathBuildVersion) {
                        cachedLinePaths = paths
                        cachedSelectedPaths = selectedPaths
                        cachedOriginE = originE
                        cachedOriginN = originN
                        lastScheduledLineSignature = signature
                        lastScheduledSelection = selection
                        lastScheduledOriginE = originE
                        lastScheduledOriginN = originN
                    }
                }
                postInvalidateOnAnimation()
            } catch (_: Exception) {
                // Keep the last complete cache visible if a rebuild is interrupted.
            }
        }
    }

    private fun drawCachedFinishedLines(canvas: Canvas) {
        if (cachedLinePaths.isEmpty() && cachedSelectedPaths.isEmpty()) return
        val scale = (baseScale * zoom).coerceAtLeast(1e-8f)
        canvas.save()
        canvas.translate(
            width / 2f + ((cachedOriginE - centerE) * scale).toFloat() + panX,
            height / 2f - ((cachedOriginN - centerN) * scale).toFloat() + panY
        )
        canvas.scale(scale, -scale)
        lineCachePaint.alpha = 255
        lineCachePaint.style = Paint.Style.STROKE
        lineCachePaint.pathEffect = null
        lineCachePaint.strokeCap = Paint.Cap.ROUND
        lineCachePaint.strokeJoin = Paint.Join.ROUND
        lineCachePaint.strokeWidth = 3f / scale
        cachedLinePaths.forEach { (key, path) ->
            if (!isLayerVisible(key.first)) return@forEach
            lineCachePaint.color = key.second
            canvas.drawPath(path, lineCachePaint)
        }
        cachedSelectedPaths.forEach { (layer, path) ->
            if (!isLayerVisible(layer)) return@forEach
            lineCachePaint.color = Color.WHITE
            lineCachePaint.strokeWidth = 5f / scale
            lineCachePaint.pathEffect = DashPathEffect(
                floatArrayOf(dpLocal(9f) / scale, dpLocal(7f) / scale), 0f
            )
            canvas.drawPath(path, lineCachePaint)
            lineCachePaint.pathEffect = null
        }
        lineCachePaint.alpha = 255
        lineCachePaint.strokeWidth = 3f / scale
        canvas.restore()

        // Preserve the optional segment-length labels without burdening every frame
        // for large drawings; the normal CAD path rendering above remains cached.
        if (showSegmentLengths && finishedLines.size <= 1500) {
            finishedLines.forEach { line ->
                if (!isLayerVisible(line.firstOrNull()?.layer ?: "0")) return@forEach
                for (i in 0 until line.size - 1) {
                    val a = screen(line[i])
                    val b = screen(line[i + 1])
                    val length = hypot(line[i + 1].e - line[i].e, line[i + 1].n - line[i].n)
                    drawMapLabel(canvas, "${fmt(length)} m",
                        (a.x + b.x) / 2f + 5f, (a.y + b.y) / 2f - 8f)
                }
            }
        }
    }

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

    fun finishQuickSelection() {
        mode = Mode.POINTS
        boxSelecting = false
        longPressTriggered = false
        longPressRunnable?.let { longPressHandler.removeCallbacks(it) }
        longPressRunnable = null
        highlightedLineIndices = emptySet()
        postInvalidateOnAnimation()
    }
    private var multiTouchGesture = false
    private var lastMultiTouchFocusX = 0f
    private var lastMultiTouchFocusY = 0f
    private var lastScaleFocusX = 0f
    private var lastScaleFocusY = 0f
    private var scaleUpdatedThisEvent = false

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                lastScaleFocusX = detector.focusX
                lastScaleFocusY = detector.focusY
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                scaleUpdatedThisEvent = true
                val oldZoom = zoom
                // Apply zoom and two-finger centroid movement together. Using the
                // previous focus keeps the world point under the fingers anchored.
                zoom = (zoom * detector.scaleFactor.coerceAtLeast(0.01f).pow(1.20f)).coerceIn(0.15f, 10000000f)
                val factor = zoom / oldZoom
                val centerX = width / 2f
                val centerY = height / 2f
                panX = detector.focusX - centerX - (lastScaleFocusX - centerX - panX) * factor
                panY = detector.focusY - centerY - (lastScaleFocusY - centerY - panY) * factor
                lastScaleFocusX = detector.focusX
                lastScaleFocusY = detector.focusY
                postInvalidateOnAnimation()
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                lastMultiTouchFocusX = detector.focusX
                lastMultiTouchFocusY = detector.focusY
            }
        }
    )

    fun setData(points: List<SurveyPoint>, lines: List<List<Vertex>>, active: List<Vertex>, surface: DesignSurface? = null) {
        // Keep one document model for survey points, polylines, CAD annotations
        // and design surfaces. The engine retains references to avoid large copies.
        setDocument(points, lines, active, surface, dxfTexts, dxfHatches)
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
        scheduleLinePathBuild()
        invalidate()
    }

    fun fitToDataPublic() {
        resetView()
    }

    private fun fitToData() {
        if (width <= 0 || height <= 0) return

        // Compute extents in one pass. Do not flatten every polyline or allocate
        // a second list containing every DXF vertex just to calculate the view.
        var minE = Double.POSITIVE_INFINITY
        var maxE = Double.NEGATIVE_INFINITY
        var minN = Double.POSITIVE_INFINITY
        var maxN = Double.NEGATIVE_INFINITY
        var coordinateCount = 0

        fun include(e: Double, n: Double) {
            if (!e.isFinite() || !n.isFinite()) return
            minE = kotlin.math.min(minE, e)
            maxE = kotlin.math.max(maxE, e)
            minN = kotlin.math.min(minN, n)
            maxN = kotlin.math.max(maxN, n)
            coordinateCount++
        }

        surveyPoints.forEach { point ->
            val e = point.e.toDoubleOrNull()
            val n = point.n.toDoubleOrNull()
            if (e != null && n != null) include(e, n)
        }
        finishedLines.forEach { line -> line.forEach { include(it.e, it.n) } }
        currentLine.forEach { include(it.e, it.n) }
        surfaceCorners().forEach { include(it.e, it.n) }
        // Use a robust CAD fit target: one malformed remote entity must not
        // shrink the entire real drawing to a dot. The entity remains in the
        // spatial index and can still be inspected/panned to; it is not deleted.
        cadGeometry.fitTarget()?.let { target ->
            val cx = target[0]
            val cy = target[1]
            val radius = target[2].coerceAtLeast(1.0)
            include(cx - radius, cy - radius)
            include(cx + radius, cy + radius)
        }

        if (coordinateCount == 0) return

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

    // GPS is projected to real WGS84 / UTM metres. No artificial anchor is
    // created at the CAD screen center: the blue dot uses the drawing's actual
    // map coordinates, so it aligns only when the DXF is georeferenced in UTM.
    private var phoneGpsWorld: Vertex? = null
    private var phoneGpsAccuracyMeters: Float = 0f
    private var phoneGpsBearingDegrees: Float? = null
    private var phoneGpsUtmZone: Int = 0
    private var phoneGpsSouthernHemisphere: Boolean = false
    private var phoneGpsMatchesDrawing: Boolean = false

    private fun screen(v: Vertex): PointF = PointF(
        width / 2f + ((v.e - centerE) * baseScale * zoom).toFloat() + panX,
        height / 2f - ((v.n - centerN) * baseScale * zoom).toFloat() + panY
    )

    private fun world(x: Float, y: Float): Vertex = Vertex(
        centerE + ((x - width / 2f - panX) / (baseScale * zoom)).toDouble(),
        centerN - ((y - height / 2f - panY) / (baseScale * zoom)).toDouble(),
        0.0
    )

    private fun wgs84ToUtm(latitude: Double, longitude: Double): Vertex {
        val a = 6378137.0
        val eccentricitySquared = 0.00669437999014
        val secondEccentricitySquared = eccentricitySquared / (1.0 - eccentricitySquared)
        val k0 = 0.9996
        val zone = floor((longitude + 180.0) / 6.0).toInt() + 1
        val centralMeridian = Math.toRadians((zone - 1) * 6 - 180 + 3.0)
        val lat = Math.toRadians(latitude)
        val lon = Math.toRadians(longitude)
        val sinLat = sin(lat)
        val cosLat = cos(lat)
        val tanLat = tan(lat)
        val n = a / sqrt(1.0 - eccentricitySquared * sinLat * sinLat)
        val t = tanLat * tanLat
        val c = secondEccentricitySquared * cosLat * cosLat
        val aa = cosLat * (lon - centralMeridian)
        val e2 = eccentricitySquared
        val e4 = e2 * e2
        val e6 = e4 * e2
        val m = a * (
            (1.0 - e2 / 4.0 - 3.0 * e4 / 64.0 - 5.0 * e6 / 256.0) * lat -
            (3.0 * e2 / 8.0 + 3.0 * e4 / 32.0 + 45.0 * e6 / 1024.0) * sin(2.0 * lat) +
            (15.0 * e4 / 256.0 + 45.0 * e6 / 1024.0) * sin(4.0 * lat) -
            (35.0 * e6 / 3072.0) * sin(6.0 * lat)
        )
        val easting = 500000.0 + k0 * n * (
            aa + (1.0 - t + c) * aa.pow(3) / 6.0 +
            (5.0 - 18.0 * t + t * t + 72.0 * c - 58.0 * secondEccentricitySquared) * aa.pow(5) / 120.0
        )
        var northing = k0 * (
            m + n * tanLat * (
                aa * aa / 2.0 +
                (5.0 - t + 9.0 * c + 4.0 * c * c) * aa.pow(4) / 24.0 +
                (61.0 - 58.0 * t + t * t + 600.0 * c - 330.0 * secondEccentricitySquared) * aa.pow(6) / 720.0
            )
        )
        val southern = latitude < 0.0
        if (southern) northing += 10000000.0
        phoneGpsUtmZone = zone
        phoneGpsSouthernHemisphere = southern
        return Vertex(easting, northing)
    }

    fun beginPhoneGpsTracking() {
        phoneGpsWorld = null
        phoneGpsAccuracyMeters = 0f
        phoneGpsBearingDegrees = null
        phoneGpsUtmZone = 0
        phoneGpsSouthernHemisphere = false
        phoneGpsMatchesDrawing = false
        invalidate()
    }

    fun endPhoneGpsTracking() {
        phoneGpsWorld = null
        phoneGpsAccuracyMeters = 0f
        phoneGpsBearingDegrees = null
        phoneGpsUtmZone = 0
        phoneGpsSouthernHemisphere = false
        phoneGpsMatchesDrawing = false
        invalidate()
    }

    private fun gpsDrawingReference(): DoubleArray? {
        // The streaming DXF engine supplies a compact spatial-index fit target;
        // use it without expanding or copying the imported CAD entity collection.
        cadGeometry.fitTarget()?.let { return it }
        surveyPoints.lastOrNull()?.let { point ->
            val e = point.e.toDoubleOrNull()
            val n = point.n.toDoubleOrNull()
            if (e != null && n != null) return doubleArrayOf(e, n, 0.0)
        }
        finishedLines.lastOrNull()?.lastOrNull()?.let { return doubleArrayOf(it.e, it.n, 0.0) }
        return null
    }

    fun phoneGpsIsCompatibleWithDrawing(): Boolean = phoneGpsMatchesDrawing

    fun phoneGpsZoneLabel(): String =
        "$phoneGpsUtmZone${if (phoneGpsSouthernHemisphere) "S" else "N"}"

    fun updatePhoneGps(location: Location) {
        val position = wgs84ToUtm(location.latitude, location.longitude)
        phoneGpsWorld = position
        phoneGpsAccuracyMeters = location.accuracy.coerceAtLeast(0f)
        phoneGpsBearingDegrees = if (location.hasBearing() && location.speed >= 0.5f) location.bearing else null

        val reference = gpsDrawingReference()
        if (reference == null) {
            // Empty CAD canvas: center the view on the real GPS coordinate.
            if (!initialized && width > 0 && height > 0) {
                centerE = position.e
                centerN = position.n
                baseScale = 1f
                zoom = 1f
                panX = 0f
                panY = 0f
                initialized = true
            }
            phoneGpsMatchesDrawing = true
        } else {
            val distanceToDrawing = hypot(reference[0] - position.e, reference[1] - position.n)
            val tolerance = max(5000.0, reference[2] * 2.0 + 1000.0)
            phoneGpsMatchesDrawing = distanceToDrawing <= tolerance
            if (phoneGpsMatchesDrawing && width > 0 && height > 0) {
                val marker = screen(position)
                val margin = 72f * resources.displayMetrics.density
                // Follow the user's real position by panning the view only when
                // the marker leaves the safe viewport. CAD entity coordinates
                // and the DXF spatial index are never changed.
                if (marker.x < margin || marker.x > width - margin ||
                    marker.y < margin || marker.y > height - margin) {
                    centerE = position.e
                    centerN = position.n
                    panX = 0f
                    panY = 0f
                    scheduleLinePathBuild()
                }
            }
        }
        postInvalidateOnAnimation()
    }

    private fun drawPhoneGpsMarker(canvas: Canvas) {
        val position = phoneGpsWorld ?: return
        val p = screen(position)
        val density = resources.displayMetrics.density
        val accuracyRadius = (phoneGpsAccuracyMeters * baseScale * zoom)
            .coerceIn(5f * density, 90f * density)

        // Soft accuracy halo and the familiar blue location dot.
        paint.style = Paint.Style.FILL
        paint.color = Color.argb(34, 35, 145, 255)
        canvas.drawCircle(p.x, p.y, accuracyRadius, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.4f * density
        paint.color = Color.argb(125, 105, 190, 255)
        canvas.drawCircle(p.x, p.y, accuracyRadius, paint)

        phoneGpsBearingDegrees?.let { bearing ->
            val radians = Math.toRadians(bearing.toDouble())
            val tipX = p.x + sin(radians).toFloat() * 25f * density
            val tipY = p.y - cos(radians).toFloat() * 25f * density
            val leftX = p.x + sin(radians - 2.45).toFloat() * 15f * density
            val leftY = p.y - cos(radians - 2.45).toFloat() * 15f * density
            val rightX = p.x + sin(radians + 2.45).toFloat() * 15f * density
            val rightY = p.y - cos(radians + 2.45).toFloat() * 15f * density
            val heading = Path().apply {
                moveTo(tipX, tipY)
                lineTo(leftX, leftY)
                lineTo(rightX, rightY)
                close()
            }
            paint.style = Paint.Style.FILL
            paint.color = Color.argb(150, 35, 145, 255)
            canvas.drawPath(heading, paint)
        }

        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        canvas.drawCircle(p.x, p.y, 10f * density, paint)
        paint.color = Color.rgb(35, 135, 255)
        canvas.drawCircle(p.x, p.y, 7.5f * density, paint)
        paint.color = Color.rgb(15, 95, 220)
        canvas.drawCircle(p.x, p.y, 3f * density, paint)
        paint.style = Paint.Style.STROKE
    }

    /**
     * Draw cached-in-world-coordinate hatch spacing only for stripes intersecting
     * the current viewport. Clipping is performed by Canvas; no huge off-screen
     * hatch lines or thousands of per-frame geometry allocations are created.
     */
    private fun drawFastHatchPattern(canvas: Canvas, entity: com.surveyingpro.cad.CadEntity, boundary: Path) {
        val loops = entity.hatchLoops
        if (loops.isEmpty()) return

        // Prefer the complete DXF pattern-definition table (multiple line families,
        // origin offsets and dash arrays). The legacy single-angle renderer remains
        // as a fallback for old drawings that do not contain group 78 definitions.
        if (entity.hatchPatternLines.isNotEmpty()) {
            val a = world(0f, 0f)
            val b = world(width.toFloat(), 0f)
            val c = world(width.toFloat(), height.toFloat())
            val d = world(0f, height.toFloat())
            val viewport = WorldRect(
                min(min(a.e, b.e), min(c.e, d.e)),
                min(min(a.n, b.n), min(c.n, d.n)),
                max(max(a.e, b.e), max(c.e, d.e)),
                max(max(a.n, b.n), max(c.n, d.n))
            )
            val segments = HatchPatternEngine.generate(
                loops, entity.hatchPatternLines, viewport,
                maxLinesPerDefinition = 600,
                maxSegments = 12_000,
                maxWork = 500_000L
            )
            if (segments.isNotEmpty()) {
                canvas.save()
                canvas.clipPath(boundary)
                paint.style = Paint.Style.STROKE
                paint.alpha = 210
                paint.strokeWidth = 1.0f
                for (segment in segments) {
                    val p1 = screen(Vertex(segment.x1, segment.y1))
                    val p2 = screen(Vertex(segment.x2, segment.y2))
                    canvas.drawLine(p1.x, p1.y, p2.x, p2.y, paint)
                }
                canvas.restore()
                paint.alpha = 255
                paint.style = Paint.Style.STROKE
                return
            }
        }
        val angle = Math.toRadians(entity.hatchAngleDegrees)
        val dx = cos(angle)
        val dy = sin(angle)
        val nx = -dy
        val ny = dx
        var boundaryMin = Double.POSITIVE_INFINITY
        var boundaryMax = Double.NEGATIVE_INFINITY
        for (loop in loops) {
            var i = 0
            while (i + 1 < loop.size) {
                val p = loop[i] * nx + loop[i + 1] * ny
                boundaryMin = min(boundaryMin, p)
                boundaryMax = max(boundaryMax, p)
                i += 2
            }
        }
        if (!boundaryMin.isFinite() || !boundaryMax.isFinite()) return

        val viewCorners = arrayOf(world(0f, 0f), world(width.toFloat(), 0f),
            world(width.toFloat(), height.toFloat()), world(0f, height.toFloat()))
        var viewMin = Double.POSITIVE_INFINITY
        var viewMax = Double.NEGATIVE_INFINITY
        viewCorners.forEach { p ->
            val projection = p.e * nx + p.n * ny
            viewMin = min(viewMin, projection)
            viewMax = max(viewMax, projection)
        }
        val minProjection = max(boundaryMin, viewMin)
        val maxProjection = min(boundaryMax, viewMax)
        if (maxProjection < minProjection) return

        val spacing = entity.hatchSpacing.takeIf { it.isFinite() && it > 1e-9 } ?: return
        val screenSpacing = spacing * baseScale.toDouble() * zoom.toDouble()
        // At sub-pixel spacing a translucent fill is visually equivalent and much cheaper.
        if (screenSpacing < 0.8) {
            paint.style = Paint.Style.FILL
            paint.alpha = 55
            canvas.drawPath(boundary, paint)
            paint.alpha = 255
            paint.style = Paint.Style.STROKE
            return
        }

        val firstIndex = kotlin.math.ceil(minProjection / spacing).toLong()
        val lastIndex = kotlin.math.floor(maxProjection / spacing).toLong()
        if (lastIndex < firstIndex) return
        val total = (lastIndex - firstIndex + 1L).coerceAtLeast(0L)
        val stride = kotlin.math.ceil(total / 1200.0).toLong().coerceAtLeast(1L)
        val intersections = ArrayList<Double>()
        canvas.save()
        canvas.clipPath(boundary)
        paint.style = Paint.Style.STROKE
        paint.alpha = 210
        paint.strokeWidth = 1.0f
        var lineIndex = firstIndex
        while (lineIndex <= lastIndex) {
            val projection = lineIndex.toDouble() * spacing
            intersections.clear()
            for (loop in loops) {
                if (loop.size < 6) continue
                var i = 0
                var j = loop.size - 2
                while (i < loop.size) {
                    val x1 = loop[j]
                    val y1 = loop[j + 1]
                    val x2 = loop[i]
                    val y2 = loop[i + 1]
                    val p1 = x1 * nx + y1 * ny
                    val p2 = x2 * nx + y2 * ny
                    if ((p1 <= projection && p2 > projection) || (p2 <= projection && p1 > projection)) {
                        val t = (projection - p1) / (p2 - p1)
                        intersections.add((x1 + t * (x2 - x1)) * dx + (y1 + t * (y2 - y1)) * dy)
                    }
                    j = i
                    i += 2
                }
            }
            intersections.sort()
            var k = 0
            while (k + 1 < intersections.size) {
                val a = intersections[k]
                val b = intersections[k + 1]
                val x1 = dx * a + nx * projection
                val y1 = dy * a + ny * projection
                val x2 = dx * b + nx * projection
                val y2 = dy * b + ny * projection
                val p1 = screen(Vertex(x1, y1))
                val p2 = screen(Vertex(x2, y2))
                canvas.drawLine(p1.x, p1.y, p2.x, p2.y, paint)
                k += 2
            }
            lineIndex += stride
        }
        canvas.restore()
        paint.alpha = 255
        paint.style = Paint.Style.STROKE
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (!initialized) fitToData()
        scheduleLinePathBuild()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.rgb(13, 22, 37))
        if (!initialized) fitToData()

        // The fixed world-axis cross is a UI guide, not drawing geometry.
        // Do not render it while the native loupe samples this view in POLYLINE mode.
        if (mode != Mode.POLYLINE) {
            paint.color = Color.rgb(38, 55, 76)
            paint.strokeWidth = 1f
            canvas.drawLine(width / 2f + panX, 0f, width / 2f + panX, height.toFloat(), paint)
            canvas.drawLine(0f, height / 2f + panY, width.toFloat(), height / 2f + panY, paint)
        }

        // Query a padded world viewport and reuse it across adjacent pinch frames.
        val visibleA = world(0f, height.toFloat())
        val visibleB = world(width.toFloat(), 0f)
        val viewMinE = min(visibleA.e, visibleB.e)
        val viewMinN = min(visibleA.n, visibleB.n)
        val viewMaxE = max(visibleA.e, visibleB.e)
        val viewMaxN = max(visibleA.n, visibleB.n)
        val cachedRect = cachedVisibleRect
        val queryStillCoversView = cachedVisibleStore === cadGeometry && cachedRect != null &&
            cachedRect.minX <= viewMinE && cachedRect.minY <= viewMinN &&
            cachedRect.maxX >= viewMaxE && cachedRect.maxY >= viewMaxN
        if (!queryStillCoversView) {
            val padE = max((viewMaxE - viewMinE) * 0.35, 1.0)
            val padN = max((viewMaxN - viewMinN) * 0.35, 1.0)
            val expanded = WorldRect(viewMinE - padE, viewMinN - padN, viewMaxE + padE, viewMaxN + padN)
            cachedVisibleCad = cadGeometry.query(expanded)
            cachedVisibleRect = expanded
            cachedVisibleStore = cadGeometry
        }
        val visibleCad = cachedVisibleCad
        visibleCad.forEach { entity ->
            if (!isLayerVisible(entity.layer)) return@forEach
            val coords = entity.xy
            if (entity.textContent != null && coords.size >= 2) {
                val anchor = screen(Vertex(coords[0], coords[1]))
                paint.color = entity.colorArgb ?: Color.rgb(220, 225, 230)
                paint.style = Paint.Style.FILL
                paint.textSize = (entity.textHeight * baseScale * zoom).toFloat().coerceIn(8f, 128f)
                paint.textScaleX = entity.textWidthFactor.toFloat().coerceIn(0.1f, 10f)
                canvas.save()
                canvas.rotate(-entity.textRotationDegrees.toFloat(), anchor.x, anchor.y)
                canvas.drawText(entity.textContent, anchor.x, anchor.y, paint)
                canvas.restore()
            } else if (entity.vertexCount == 1) {
                val point = screen(Vertex(coords[0], coords[1]))
                paint.color = entity.colorArgb ?: Color.rgb(220, 225, 230)
                paint.style = Paint.Style.FILL
                canvas.drawCircle(point.x, point.y, 3.5f, paint)
            } else {
                val cached = cadRenderCache[entity]
                if (cached == null) requestCadRender(entity)
                else drawCachedCadEntity(canvas, entity, cached)
            }
        }

        // Legacy HATCH records use the same asynchronous path cache as CAD HATCH entities.
        dxfHatches.forEach { hatch ->
            if (!isLayerVisible(hatch.layer)) return@forEach
            val cached = hatchRegionCache[hatch]
            if (cached == null) requestHatchRegion(hatch)
            else drawCachedHatchRegion(canvas, hatch, cached)
        }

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

        // Finished survey/DXF polylines use the off-thread world-space cache.
        drawCachedFinishedLines(canvas)

        paint.color = Color.rgb(52, 164, 255)
        paint.strokeWidth = 3f
        paint.style = Paint.Style.STROKE
        fun drawSurveyLine(line: List<Vertex>, lineIndex: Int) {
            if (line.size >= 2 && isLayerVisible(line.first().layer)) {
                // Always render imported lines and polylines as outlines.
                // Labels use FILL, so restore STROKE before each new path.
                paint.style = Paint.Style.STROKE
                paint.color = line.first().color
                paint.strokeWidth = 3f
                paint.pathEffect = null
                val path = Path()
                line.forEachIndexed { i, v ->
                    val pt = screen(v)
                    if (i == 0) path.moveTo(pt.x, pt.y) else path.lineTo(pt.x, pt.y)
                }
                canvas.drawPath(path, paint)
                if (lineIndex in highlightedLineIndices) {
                    paint.style = Paint.Style.STROKE
                    paint.color = Color.WHITE
                    paint.strokeWidth = 5f
                    paint.pathEffect = DashPathEffect(floatArrayOf(dpLocal(9f), dpLocal(7f)), 0f)
                    canvas.drawPath(path, paint)
                    paint.pathEffect = null
                }
                // Show the measured length of every consecutive segment.
                if (showSegmentLengths && !multiTouchGesture) {
                    for (i in 0 until line.size - 1) {
                        val p1 = line[i]
                        val p2 = line[i + 1]
                        val s1 = screen(p1)
                        val s2 = screen(p2)
                        val segmentLength = hypot(p2.e - p1.e, p2.n - p1.n)
                        drawMapLabel(canvas, "${fmt(segmentLength)} m",
                            (s1.x + s2.x) / 2f + 5f, (s1.y + s2.y) / 2f - 8f)
                    }
                }
            }
        }
        // The active line is short and changes with every survey observation,
        // so it remains directly rendered while completed lines stay cached.
        drawSurveyLine(currentLine, finishedLines.size)

        if (!multiTouchGesture) dxfTexts.forEach { label ->
            if (!isLayerVisible(label.layer)) return@forEach
            val p=screen(Vertex(label.e,label.n,label.z))
            val px=(label.height*baseScale*zoom).toFloat()
            if(px>=1f && p.x.isFinite() && p.y.isFinite() &&
                p.x >= -width.toFloat() && p.x <= width.toFloat()*2f &&
                p.y >= -height.toFloat() && p.y <= height.toFloat()*2f) {
                canvas.save()
                canvas.translate(p.x,p.y)
                canvas.rotate(-label.rotation.toFloat())
                paint.style=Paint.Style.FILL; paint.color=label.color
                paint.typeface=Typeface.create(Typeface.DEFAULT,Typeface.NORMAL)
                paint.textSize=px.coerceAtMost(dpLocal(2000f))
                val wf=label.widthFactor.toFloat().coerceIn(0.05f,20f)
                val text=label.text.replace("\\P"," ")
                val tw=paint.measureText(text)*wf
                val xo=when(label.horizontalAlign) { 1 -> -tw/2f; 2 -> -tw; else -> 0f }
                val yo=when(label.verticalAlign) { 1 -> -paint.descent(); 2 -> -(paint.ascent()+paint.descent())/2f; 3 -> -paint.ascent(); else -> 0f }
                canvas.scale(wf,1f)
                canvas.drawText(text,xo/wf,yo,paint)
                canvas.restore()
            }
        }

        // Polyline preview and snap graphics are rendered by the transparent
        // sibling overlay, never into PlotView pixels sampled by Android Magnifier.

        // Auto Boundary gap markers are screen-only diagnostics. Radius is 0.30 m
        // in drawing units and scales with the current map zoom.
        if (autoBoundaryBlinkVisible) {
            paint.style = Paint.Style.STROKE
            paint.color = Color.rgb(255, 45, 55)
            paint.strokeWidth = dpLocal(2.4f)
            autoBoundaryGapMarkers.forEach { marker ->
                val p = screen(marker)
                val radius = (0.30 * baseScale * zoom).toFloat().coerceAtLeast(dpLocal(2f))
                canvas.drawCircle(p.x, p.y, radius, paint)
                canvas.drawCircle(p.x, p.y, dpLocal(3f), paint)
            }
        }

        // Boundary trace is a temporary visual guide only; source geometry is untouched.
        if (boundaryTracePoints.isNotEmpty()) {
            val path = Path()
            boundaryTracePoints.forEachIndexed { index, vertex ->
                val p = screen(vertex)
                if (index == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y)
            }
            // Live rubber-band: the yellow guide follows the snapped Offset cursor
            // continuously, while the committed vertices remain unchanged.
            if (!boundaryTraceClosed) {
                boundaryTraceCursor?.let { cursor ->
                    val p = screen(cursor)
                    path.lineTo(p.x, p.y)
                }
            }
            paint.style = Paint.Style.STROKE
            paint.color = if (boundaryTraceClosed) Color.rgb(40, 235, 155) else Color.rgb(255, 195, 45)
            paint.strokeWidth = if (boundaryTraceClosed) dpLocal(2f) else (0.10 * baseScale * zoom).toFloat().coerceAtLeast(0.1f)
            paint.strokeCap = Paint.Cap.ROUND
            paint.strokeJoin = Paint.Join.ROUND
            canvas.drawPath(path, paint)
            paint.strokeCap = Paint.Cap.BUTT
            paint.strokeJoin = Paint.Join.MITER
        }
        boundaryTraceCursor?.let { cursor ->
            if (mode == Mode.BOUNDARY_TRACE || mode == Mode.BOUNDARY_PICK) {
                val p = screen(cursor)
                paint.style = Paint.Style.STROKE
                paint.color = Color.rgb(255, 225, 75)
                paint.strokeWidth = dpLocal(2f)
                val radius = (0.45 * baseScale * zoom).toFloat().coerceAtLeast(dpLocal(2f))
                canvas.drawCircle(p.x, p.y, radius, paint)
                paint.style = Paint.Style.FILL
                canvas.drawCircle(p.x, p.y, dpLocal(2.5f), paint)
            }
        }

        // CRUISE feedback is a temporary view overlay only; it is never added
        // to the document model, DXF entities, or persistence snapshots.
        cruiseCircleCenter?.let { center ->
            val p = screen(center)
            // First-point offset cursor radius: doubled from 45 cm to 90 cm.
            val radius = (0.90 * baseScale * zoom).toFloat().coerceAtLeast(0.1f)
            paint.style = Paint.Style.STROKE
            paint.color = Color.rgb(255, 205, 55)
            paint.strokeWidth = dpLocal(2f)
            canvas.drawCircle(p.x, p.y, radius, paint)
            paint.style = Paint.Style.FILL
            canvas.drawCircle(p.x, p.y, dpLocal(3f), paint)
        }
        if (cruisePreviewLine.size >= 2) {
            val path = Path()
            cruisePreviewLine.forEachIndexed { index, vertex ->
                val p = screen(vertex)
                if (index == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y)
            }
            paint.style = Paint.Style.STROKE
            paint.color = Color.YELLOW
            // Offset guide-line thickness: 30 cm in drawing units.
            paint.strokeWidth = (0.30 * baseScale * zoom).toFloat().coerceAtLeast(0.1f)
            paint.strokeCap = Paint.Cap.ROUND
            paint.strokeJoin = Paint.Join.ROUND
            paint.pathEffect = null
            canvas.drawPath(path, paint)
            paint.strokeCap = Paint.Cap.BUTT
            paint.strokeJoin = Paint.Join.MITER
            // Compact live readout follows the moving endpoint; visual only.
            cruiseDistanceLabel?.let { label ->
                val endpoint = screen(cruisePreviewLine.last())
                drawMapLabel(canvas, label,
                    (endpoint.x + dpLocal(18f)).coerceIn(dpLocal(8f), width.toFloat() - dpLocal(8f)),
                    (endpoint.y - dpLocal(22f)).coerceIn(dpLocal(24f), height.toFloat() - dpLocal(8f)))
            }
        }

        // Snap marker is intentionally drawn in the final overlay pass below,
        // so survey points, CAD annotations, and the loupe cannot visually bury it.
        if (mode == Mode.PASTE && pasteAnchor != null) {
            val target = world(pointerX, pointerY)
            val anchor = pasteAnchor!!
            val de = target.e-anchor.e; val dn = target.n-anchor.n
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2.2f
            paint.color = Color.rgb(80, 225, 180)
            pastePreviewLines.forEach { line ->                if (line.isNotEmpty()) {
                    val path = Path()
                    line.forEachIndexed { i, v -> val p = screen(Vertex(v.e+de,v.n+dn,v.h)); if (i==0) path.moveTo(p.x,p.y) else path.lineTo(p.x,p.y) }
                    canvas.drawPath(path, paint)
                }            }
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

        // Proposed parcel is a temporary translucent overlay. Its geometry is
        // never committed until the user accepts it in the compact review bar.
        splitReviewPiece?.let { proposed ->
            val rings = proposed.components.ifEmpty { listOf(proposed.vertices) }
            rings.forEach { ring ->
                if (ring.size >= 3) {
                    val path = Path()
                    ring.forEachIndexed { index, vertex ->
                        val p = screen(vertex)
                        if (index == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y)
                    }
                    path.close()
                    paint.style = Paint.Style.FILL
                    paint.color = Color.argb(62, 0, 220, 165)
                    canvas.drawPath(path, paint)
                    paint.style = Paint.Style.STROKE
                    paint.color = Color.rgb(0, 245, 190)
                    paint.strokeWidth = dpLocal(3f)
                    paint.strokeJoin = Paint.Join.ROUND
                    canvas.drawPath(path, paint)
                }
            }
            paint.style = Paint.Style.FILL
        }

        // Red point markers with original point numbers
        paint.style = Paint.Style.FILL
        surveyPoints.forEach { point ->
            val e = point.e.toDoubleOrNull() ?: return@forEach
            val n = point.n.toDoubleOrNull() ?: return@forEach
            val pt = screen(Vertex(e, n))
            // Skip off-screen survey points and labels to reduce per-frame work.
            // Keep a wide margin so partially visible labels and cut/fill text remain.
            if (pt.x < -120f || pt.x > width + 120f ||
                pt.y < -120f || pt.y > height + 120f) return@forEach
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
        // Persistent selection halo is intentionally hidden during polyline drafting:
        // otherwise Android Magnifier samples its circle/crosshair as if it were CAD geometry.
        if (mode != Mode.POLYLINE) selectedVertex?.let { picked ->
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

        dimensionMarks.forEach { mark ->
            val dx = mark.b.e - mark.a.e
            val dy = mark.b.n - mark.a.n
            val length = hypot(dx, dy).coerceAtLeast(1e-9)
            val offset = max(length * 0.025, 0.15)
            val nx = -dy / length * offset
            val ny = dx / length * offset
            val a = screen(Vertex(mark.a.e + nx, mark.a.n + ny))
            val b = screen(Vertex(mark.b.e + nx, mark.b.n + ny))
            val a0 = screen(mark.a); val b0 = screen(mark.b)
            paint.style = Paint.Style.STROKE
            paint.color = Color.rgb(255, 205, 80)
            paint.strokeWidth = dpLocal(1.6f)
            canvas.drawLine(a0.x, a0.y, a.x, a.y, paint)
            canvas.drawLine(b0.x, b0.y, b.x, b.y, paint)
            canvas.drawLine(a.x, a.y, b.x, b.y, paint)
            val tick = dpLocal(7f)
            canvas.drawLine(a.x-tick, a.y-tick, a.x+tick, a.y+tick, paint)
            canvas.drawLine(b.x-tick, b.y-tick, b.x+tick, b.y+tick, paint)
            paint.style = Paint.Style.FILL
            drawMapLabel(canvas, String.format(Locale.US, "%.3f m", mark.distance), (a.x+b.x)/2f, (a.y+b.y)/2f-dpLocal(8f))
        }

        // User-controlled coordinate cursor: solid circular body with an arrow tip.
        if (mode == Mode.CURSOR && cursorInitialized) {
            val x = cursorScreenX
            val y = cursorScreenY
            val marker = Path().apply {
                moveTo(x, y)
                lineTo(x + dpLocal(25f), y + dpLocal(17f))
                lineTo(x + dpLocal(12f), y + dpLocal(19f))
                lineTo(x + dpLocal(8f), y + dpLocal(31f))
                close()
            }
            // Draw the connector from the arrow's visual center toward the circle,
            // then repaint the arrow so the line joins its middle without obscuring it.
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dpLocal(2.5f)
            paint.color = Color.rgb(0, 225, 190)
            // The tether starts at the arrow's visual centre and runs into
            // the top of the circular cursor body. Paint it first so the arrow
            // remains crisp and the connector appears to emerge from its centre.
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dpLocal(2.5f)
            paint.strokeCap = Paint.Cap.ROUND
            paint.color = Color.rgb(0, 225, 190)
            canvas.drawLine(x + dpLocal(12f), y + dpLocal(13f), x + dpLocal(15f), y + dpLocal(32f), paint)
            paint.style = Paint.Style.FILL
            paint.color = Color.rgb(0, 225, 190)
            canvas.drawCircle(x + dpLocal(15f), y + dpLocal(42f), dpLocal(14f), paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dpLocal(2f)
            paint.color = Color.WHITE
            canvas.drawCircle(x + dpLocal(15f), y + dpLocal(42f), dpLocal(14f), paint)
            paint.style = Paint.Style.FILL
            paint.color = Color.rgb(0, 225, 190)
            canvas.drawPath(marker, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dpLocal(1.5f)
            paint.color = Color.WHITE
            canvas.drawPath(marker, paint)
        }

        // GPS halo/dot is a screen annotation, not CAD geometry; keep the loupe clean.
        if (mode != Mode.POLYLINE) drawPhoneGpsMarker(canvas)

    }

    // Draw the live snap marker on a transparent sibling layer. The base
    // PlotView remains free of snap graphics, so its native Magnifier shows
    // only the underlying CAD geometry and never a magnified snap symbol.
    fun drawSnapOverlay(canvas: Canvas) {
        if (multiTouchGesture) return

        if (mode == Mode.SPLIT_START || mode == Mode.SPLIT_END) {
            val cx = cursorX(pointerX)
            val cy = if (parcelBandingCursor) splitBaselineCursorY(pointerY) else cursorY(pointerY)
            val snapped = splitSnapPreview
            val target = snapped?.let { screen(it) } ?: PointF(cx, cy)
            val cursorRadius = if (parcelBandingCursor) (0.15 * baseScale * zoom).toFloat() else dpLocal(18f)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dpLocal(1.8f)
            paint.color = Color.rgb(0, 220, 190)
            canvas.drawCircle(target.x, target.y, cursorRadius, paint)
            canvas.drawLine(target.x - dpLocal(23f), target.y, target.x + dpLocal(23f), target.y, paint)
            canvas.drawLine(target.x, target.y - dpLocal(23f), target.x, target.y + dpLocal(23f), paint)
            if (snapped != null) {
                paint.style = Paint.Style.FILL
                canvas.drawCircle(target.x, target.y, dpLocal(4f), paint)
            }
            paint.style = Paint.Style.STROKE
        }

        // Smart parcel baseline: draw the user's screen-space cursor independently
        // from rail snapping. The cursor must remain visible even while it is off LINE/POLYLINE.
        if (mode == Mode.SPLIT_BASELINE) {
            val pathPoints = splitBaselinePoints.toMutableList()
            if (!splitBaselineStartLocked || splitBaselineTraceArmed) {
                splitBaselineCursor?.let { cursor ->
                    val last = pathPoints.lastOrNull()
                    if (last == null || hypot(cursor.e-last.e, cursor.n-last.n) > 1e-5) pathPoints.add(cursor)
                }
            }
            if (pathPoints.size >= 2) {
                val path = Path()
                pathPoints.forEachIndexed { index, vertex ->
                    val p = screen(vertex)
                    if (index == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y)
                }
                paint.style = Paint.Style.STROKE
                paint.color = Color.rgb(255, 190, 25)
                paint.strokeWidth = dpLocal(5f)
                paint.strokeCap = Paint.Cap.ROUND
                paint.strokeJoin = Paint.Join.ROUND
                paint.pathEffect = null
                canvas.drawPath(path, paint)
                val a = screen(pathPoints[pathPoints.lastIndex - 1])
                val b = screen(pathPoints.last())
                val angle = kotlin.math.atan2((b.y-a.y).toDouble(), (b.x-a.x).toDouble())
                val arrow = Path().apply {
                    moveTo(b.x, b.y)
                    lineTo((b.x - dpLocal(18f)*cos(angle-0.55)).toFloat(), (b.y - dpLocal(18f)*sin(angle-0.55)).toFloat())
                    lineTo((b.x - dpLocal(18f)*cos(angle+0.55)).toFloat(), (b.y - dpLocal(18f)*sin(angle+0.55)).toFloat())
                    close()
                }
                paint.style = Paint.Style.FILL
                canvas.drawPath(arrow, paint)
            }
            pathPoints.firstOrNull()?.let { first ->
                val start = screen(first)
                paint.style = Paint.Style.FILL
                paint.color = Color.rgb(255, 190, 25)
                canvas.drawCircle(start.x, start.y, dpLocal(11f), paint)
                paint.color = Color.WHITE
                canvas.drawCircle(start.x, start.y, dpLocal(4f), paint)
            }

            if (splitBaselinePointerActive) {
                // This is the actual controlled target: finger X and the established
                // 170 px upward cursor offset. Do not replace it with a snapped point.
                val cursorX = splitBaselineCursorScreenX
                val cursorY = splitBaselineCursorScreenY
                val radius = (0.15 * baseScale * zoom).toFloat().coerceAtLeast(dpLocal(1f))
                paint.style = Paint.Style.STROKE
                paint.color = Color.rgb(255, 226, 70)
                paint.strokeWidth = dpLocal(2f)
                canvas.drawCircle(cursorX, cursorY, radius, paint)
                // Large screen-space crosshair makes the cursor controllable and visible
                // even when it is not currently over a source LINE/POLYLINE.
                val arm = dpLocal(23f)
                canvas.drawLine(cursorX-arm, cursorY, cursorX+arm, cursorY, paint)
                canvas.drawLine(cursorX, cursorY-arm, cursorX, cursorY+arm, paint)
                paint.style = Paint.Style.FILL
                canvas.drawCircle(cursorX, cursorY, dpLocal(3f), paint)

                // Show the projected rail point separately; it must never pull the
                // visible cursor away from the position controlled by the user's finger.
                splitBaselineCursor?.let { snapped ->
                    val snapPoint = screen(snapped)
                    paint.style = Paint.Style.STROKE
                    paint.color = Color.rgb(0, 235, 190)
                    paint.strokeWidth = dpLocal(2f)
                    canvas.drawCircle(snapPoint.x, snapPoint.y, dpLocal(7f), paint)
                }
            }
            paint.style = Paint.Style.STROKE
        }

        // Polyline rubber-band stays separate from the native magnifier source.
        if (mode == Mode.POLYLINE && polylinePreview != null) {
            val polylineStart = currentLine.lastOrNull()
            val liveTarget = polylinePreview!!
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
                canvas.drawLine(startScreen.x, startScreen.y, lineTargetScreen.x, lineTargetScreen.y, paint)
                val lineTarget = snapPreview ?: liveTarget
                val de = lineTarget.e - polylineStart!!.e
                val dn = lineTarget.n - polylineStart.n
                val length = hypot(de, dn)
                val angle = (Math.toDegrees(kotlin.math.atan2(dn, de)) + 360.0) % 360.0
                val midX = (startScreen.x + lineTargetScreen.x) / 2f
                val midY = (startScreen.y + lineTargetScreen.y) / 2f
                drawMapLabel(canvas, "L ${fmt(length)} m   ∠ ${String.format(Locale.US, "%.2f", angle)}°", midX + 12f, midY - 16f)
            }
            paint.color = Color.LTGRAY
            paint.strokeWidth = dpLocal(1.5f)
            canvas.drawLine(fingerX, fingerY - dpLocal(5f), targetScreen.x, targetScreen.y + dpLocal(22f), paint)
            canvas.drawCircle(fingerX, fingerY, dpLocal(3f), paint)
        }

        if ((mode != Mode.POLYLINE && mode != Mode.DIMENSION && mode != Mode.SPLIT_START &&
                mode != Mode.SPLIT_END && mode != Mode.CURSOR && mode != Mode.BOUNDARY_TRACE &&
                mode != Mode.BOUNDARY_PICK) || snapPreview == null || snapKind.isBlank()) return
        val p = screen(snapPreview!!)
        val r = dpLocal(5.0f)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dpLocal(1.35f)
        paint.strokeCap = Paint.Cap.SQUARE
        paint.pathEffect = null
        paint.color = Color.rgb(35, 205, 145)

        // AutoCAD-style Object Snap glyphs: symbol only, no text and no generic
        // crosshair. Each glyph is centered on the resolved world coordinate.
        when (snapKind) {
            "END" -> canvas.drawRect(p.x-r, p.y-r, p.x+r, p.y+r, paint)
            "MID" -> {
                val glyph = Path().apply {
                    moveTo(p.x, p.y-r)
                    lineTo(p.x+r, p.y+r*0.8f)
                    lineTo(p.x-r, p.y+r*0.8f)
                    close()
                }
                canvas.drawPath(glyph, paint)
            }
            "CEN", "GCEN" -> canvas.drawCircle(p.x, p.y, r, paint)
            "NODE" -> {
                canvas.drawCircle(p.x, p.y, r, paint)
                canvas.drawLine(p.x-r*0.72f, p.y-r*0.72f, p.x+r*0.72f, p.y+r*0.72f, paint)
                canvas.drawLine(p.x-r*0.72f, p.y+r*0.72f, p.x+r*0.72f, p.y-r*0.72f, paint)
            }
            "BOUNDARY" -> {
                canvas.drawCircle(p.x, p.y, r * 1.35f, paint)
                canvas.drawLine(p.x-r*1.8f, p.y, p.x+r*1.8f, p.y, paint)
                canvas.drawLine(p.x, p.y-r*1.8f, p.x, p.y+r*1.8f, paint)
            }
            "QUAD" -> {
                val glyph = Path().apply {
                    moveTo(p.x, p.y-r)
                    lineTo(p.x+r, p.y)
                    lineTo(p.x, p.y+r)
                    lineTo(p.x-r, p.y)
                    close()
                }
                canvas.drawPath(glyph, paint)
            }
            "INT" -> {
                canvas.drawLine(p.x-r, p.y-r, p.x+r, p.y+r, paint)
                canvas.drawLine(p.x-r, p.y+r, p.x+r, p.y-r, paint)
            }
            "APPINT" -> {
                canvas.drawRect(p.x-r, p.y-r, p.x+r, p.y+r, paint)
                canvas.drawLine(p.x-r*0.72f, p.y-r*0.72f, p.x+r*0.72f, p.y+r*0.72f, paint)
                canvas.drawLine(p.x-r*0.72f, p.y+r*0.72f, p.x+r*0.72f, p.y-r*0.72f, paint)
            }
            "EXT" -> {
                paint.pathEffect = android.graphics.DashPathEffect(floatArrayOf(dpLocal(2.2f), dpLocal(1.8f)), 0f)
                canvas.drawLine(p.x-r*1.35f, p.y, p.x+r*1.35f, p.y, paint)
                paint.pathEffect = null
            }
            "PERP" -> {
                val path = Path().apply {
                    moveTo(p.x-r, p.y-r)
                    lineTo(p.x-r, p.y+r)
                    lineTo(p.x+r, p.y+r)
                }
                canvas.drawPath(path, paint)
            }
            "TAN" -> {
                canvas.drawCircle(p.x, p.y-r*0.25f, r*0.72f, paint)
                canvas.drawLine(p.x-r*1.35f, p.y+r*0.72f, p.x+r*1.35f, p.y+r*0.72f, paint)
            }
            "NEAR" -> {
                val path = Path().apply {
                    moveTo(p.x-r, p.y-r)
                    lineTo(p.x+r, p.y-r)
                    lineTo(p.x, p.y)
                    lineTo(p.x+r, p.y+r)
                    lineTo(p.x-r, p.y+r)
                    lineTo(p.x, p.y)
                    close()
                }
                canvas.drawPath(path, paint)
            }
            "PAR" -> {
                canvas.drawLine(p.x-r, p.y+r, p.x+r*0.25f, p.y-r, paint)
                canvas.drawLine(p.x-r*0.25f, p.y+r, p.x+r, p.y-r, paint)
            }
            else -> canvas.drawCircle(p.x, p.y, r, paint)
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

    fun startSplitBaselineDrawing() {
        boundaryActiveSegment = null
        boundaryStartProgress = 0.0
        boundaryActiveProgress = 0.0
        boundaryTravelDirection = 0
        boundaryPendingJunction = null
        boundaryLastRawScreenX = 0f
        boundaryLastRawScreenY = 0f
        splitBaselinePoints.clear()
        splitBaselineCursor = null
        splitBaselineStartLocked = false
        splitBaselineTraceArmed = false
        splitBaselineTraceStartRunnable?.let { longPressHandler.removeCallbacks(it) }
        splitBaselineTraceStartRunnable = null
        splitBaselinePointerActive = false
        splitBaselineActiveSegment = null
        splitBaselineLastScreenX = 0f
        splitBaselineLastScreenY = 0f
        splitBaselineCursorScreenX = 0f
        splitBaselineCursorScreenY = 0f
        splitBaselineTravelDirection = 0
        splitBaselineLastProjectionT = 0.0
        splitBaselineVisitedSegments.clear()
        multiTouchGesture = false
        // Reuse the same source-rail cache as Boundary: only real LINE/POLYLINE
        // segments are eligible. The cursor is never allowed to fall back to world().
        rebuildBoundaryTraceSegmentCache()
        mode = Mode.SPLIT_BASELINE
        onSnapOverlayInvalidated?.invoke()
        invalidate()
    }

    /**
     * Parcel banding deliberately reuses the same finger-driven rail tracker as
     * the Offset/Boundary guide. The finger position is projected on every MOVE;
     * direction is reversible, and a connected next segment is selected from
     * the actual finger movement at a real junction.
     */
    private fun splitBaselineProject(x: Float, y: Float): BoundaryTraceProjection? {
        val target = PointF(x, y)
        val raw = world(x, y)

        // Before the start point is locked, every cursor frame is a fresh pick.
        // Do not inherit an active segment from a previous gesture/tool and do
        // not let the first touch become trapped on the first acquired segment.
        if (!splitBaselineStartLocked) {
            val best = boundaryTraceSegmentsNear(raw)
                .asSequence()
                .mapNotNull { projectBoundarySegment(it, target) }
                .filter { it.distancePx <= dpLocal(48f) }
                .minByOrNull { it.distancePx } ?: run {
                    splitBaselineActiveSegment = null
                    return null
                }
            splitBaselineActiveSegment = best.segment
            return best
        }

        // Once the start is confirmed, continue along connected LINE/POLYLINE
        // segments with the same reversible, finger-driven rail tracker as Offset.
        val snapped = nearestBoundaryPoint(raw, allowAdvance = true, maxDistanceDp = 76f) ?: return null
        val active = boundaryActiveSegment ?: return null
        val projection = projectBoundarySegment(active, target) ?: return null
        return projection.copy(point = snapped)
    }

    // Match the Offset cursor: the map acquisition point stays 170 screen pixels above the finger.
    private fun splitBaselineCursorY(fingerY: Float): Float = (fingerY - 170f).coerceIn(0f, height.toFloat())

    private fun updateSplitBaselineRail(fingerX: Float, fingerY: Float, append: Boolean) {
        val cursorScreenX = cursorX(fingerX)
        val cursorScreenY = splitBaselineCursorY(fingerY)
        splitBaselineCursorScreenX = cursorScreenX
        splitBaselineCursorScreenY = cursorScreenY
        val projection = splitBaselineProject(cursorScreenX, cursorScreenY)
        if (projection == null) {
            // While tracing, a brief deviation around a vertex must not erase the
            // last valid cursor or discard the active rail. Keep the tracker alive
            // so the next MOVE can reacquire the connected LINE/POLYLINE segment.
            if (!splitBaselineStartLocked) {
                splitBaselineCursor = null
                splitBaselineActiveSegment = null
            }
            onSnapOverlayInvalidated?.invoke()
            postInvalidateOnAnimation()
            return
        }
        val picked = projection.point
        splitBaselineCursor = picked
        if (append) {
            val last = splitBaselinePoints.lastOrNull()
            val lastScreen = last?.let { screen(it) }
            if (last == null || lastScreen == null ||
                hypot(lastScreen.x-cursorScreenX, lastScreen.y-cursorScreenY) >= dpLocal(7f)) {
                if (last == null || hypot(picked.e-last.e, picked.n-last.n) >= 0.005) {
                    splitBaselinePoints.add(picked)
                }
            }
        }
        splitBaselineLastScreenX = cursorScreenX
        splitBaselineLastScreenY = cursorScreenY
        onSnapOverlayInvalidated?.invoke()
        postInvalidateOnAnimation()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleUpdatedThisEvent = false
        scaleDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pointerX = event.x
                if (mode == Mode.SPLIT_BASELINE) {
                    splitBaselinePointerActive = true
                    pointerY = event.y
                    multiTouchGesture = false
                    // Do not commit the start point on DOWN. The cursor is only a
                    // preview until the user releases the finger.
                    if (!splitBaselineStartLocked) {
                        splitBaselinePoints.clear()
                        splitBaselineCursor = null
                        splitBaselineActiveSegment = null
                        splitBaselineTravelDirection = 0
                        splitBaselineLastProjectionT = 0.0
                        splitBaselineVisitedSegments.clear()
                    }
                    updateSplitBaselineRail(event.x, event.y, append = false)
                    if (splitBaselineStartLocked) {
                        splitBaselineTraceArmed = false
                        splitBaselineTraceStartRunnable?.let { longPressHandler.removeCallbacks(it) }
                        val arm = Runnable {
                            if (mode == Mode.SPLIT_BASELINE && splitBaselineStartLocked && splitBaselinePointerActive) {
                                splitBaselineTraceArmed = true
                                updateSplitBaselineRail(pointerX, pointerY, append = false)
                                onSplitBaselineMessage?.invoke("ترسیم خط راهنما فعال شد؛ انگشت را روی مسیر حرکت بده.")
                                postInvalidateOnAnimation()
                            }
                        }
                        splitBaselineTraceStartRunnable = arm
                        longPressHandler.postDelayed(arm, 500L)
                    }
                    onSnapOverlayInvalidated?.invoke()
                    invalidate()
                    return true
                }
                if (mode == Mode.CURSOR) {
                    updateControlledCursor(event.x, event.y)
                    return true
                }
                if (mode == Mode.CRUISE_TRACE_START || mode == Mode.CRUISE_TRACE_END) {
                    onCruiseMove?.invoke(world(event.x, cruiseCursorY(event.y)))
                }
                if (mode == Mode.BOUNDARY_TRACE || mode == Mode.BOUNDARY_PICK) {
                    updateBoundaryTraceCursor(event.x, event.y, append = false)
                }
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
                // Long-press box selection is disabled during POLYLINE and ALIGN.
                // ALIGN touch input belongs exclusively to its four-point picker; a
                // stationary finger must never switch the active command to selection.
                if (mode != Mode.CURSOR && mode != Mode.POLYLINE && mode != Mode.ALIGN_PICK &&
                    mode != Mode.CRUISE_PICK && mode != Mode.CRUISE_TRACE_START && mode != Mode.CRUISE_TRACE_END &&
                    mode != Mode.CRUISE_SIDE && mode != Mode.SPLIT_START && mode != Mode.SPLIT_END &&
                    mode != Mode.BOUNDARY_TRACE && mode != Mode.BOUNDARY_PICK &&
                    mode != Mode.AUTO_BOUNDARY_PICK) {
                    val startX = event.x
                    val startY = event.y
                    val startMode = mode
                    val pending = Runnable {
                        if (mode == startMode && !moved && !multiTouchGesture) {
                            longPressTriggered = true
                            boxSelecting = true
                            boxEndX = startX
                            boxEndY = startY
                            invalidate()
                        }
                    }
                    longPressRunnable = pending
                    longPressHandler.postDelayed(pending, 500L)
                }
                if (mode == Mode.ALIGN_PICK) {
                    val alignX = cursorX(event.x)
                    val alignY = event.y - dpLocal(48f)
                    snapPreview = findSnapVertex(alignX, alignY)
                    postInvalidateOnAnimation()
                    post { if (mode == Mode.ALIGN_PICK) updatePolylineMagnifier(alignX, alignY) }
                    invalidate()
                }
                if (mode == Mode.POLYLINE) {
                    // Show the cursor immediately on entering a drawing gesture.
                    val cx = cursorX(event.x); val cy = cursorY(event.y)
                    snapPreview = if (mode == Mode.POLYLINE || mode == Mode.DIMENSION) findSnapVertex(cx, cy) else null
                    polylinePreview = snapPreview ?: world(cx, cy)
                    // Refresh after the next draw pass so the loupe captures
                    // the latest live snap glyph, not the previous frame.
                    postInvalidateOnAnimation()
                    post { if (mode == Mode.POLYLINE) updatePolylineMagnifier(cx, cy) }
                    invalidate()
                }
                boxSelecting = mode == Mode.SELECT_GROUP || mode == Mode.COLOR_SELECT || mode == Mode.COPY_SELECT
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                hidePolylineMagnifier()
                longPressRunnable?.let { longPressHandler.removeCallbacks(it) }
                longPressRunnable = null
                multiTouchGesture = true
                if (mode == Mode.SPLIT_BASELINE) {
                    splitBaselinePoints.clear()
                    splitBaselineCursor = null
                    splitBaselineActiveSegment = null
                    splitBaselineTravelDirection = 0
                    splitBaselineLastProjectionT = 0.0
                    splitBaselineVisitedSegments.clear()
                }
                moved = true
                boxSelecting = false
                // Suspend the rail cursor for the entire pinch. Keep committed
                // vertices intact; the next fresh finger-down reacquires the rail.
                boundaryTraceCursor = null
                boundaryActiveSegment = null
                boundaryPendingJunction = null
                boundaryActiveProgress = 0.0
                boundaryStartProgress = 0.0
                snapPreview = null
                snapKind = ""
                lastMultiTouchFocusX = (0 until event.pointerCount).map { event.getX(it) }.average().toFloat()
                lastMultiTouchFocusY = (0 until event.pointerCount).map { event.getY(it) }.average().toFloat()
                // A pinch is a view gesture, never a snap-picking gesture.
                snapPreview = null
                snapKind = ""
                postInvalidateOnAnimation()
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
                if (mode == Mode.SPLIT_BASELINE && event.pointerCount == 1 && !multiTouchGesture) {
                    updateSplitBaselineRail(event.x, event.y, append = splitBaselineStartLocked && splitBaselineTraceArmed)
                    return true
                }
                if (mode == Mode.CURSOR && event.pointerCount == 1) {
                    updateControlledCursor(event.x, event.y)
                    return true
                }
                if ((mode == Mode.CRUISE_PICK || mode == Mode.CRUISE_TRACE_START ||
                    mode == Mode.CRUISE_TRACE_END) && event.pointerCount == 1 && !multiTouchGesture) {
                    onCruiseMove?.invoke(world(cursorX(event.x), cruiseCursorY(event.y)))
                    postInvalidateOnAnimation()
                }
                // Once a pinch has started, the remaining finger must not resume
                // Boundary tracking after ACTION_POINTER_UP. Wait for a fresh DOWN.
                if (multiTouchGesture && event.pointerCount == 1) {
                    moved = true
                    snapPreview = null
                    snapKind = ""
                    boundaryTraceCursor = null
                    postInvalidateOnAnimation()
                    return true
                }
                if ((mode == Mode.BOUNDARY_TRACE || mode == Mode.BOUNDARY_PICK) && event.pointerCount == 1 && !multiTouchGesture) {
                    // Advance the rail-locked cursor on every MOVE, just like Offset.
                    // Commit a vertex only on ACTION_UP; never freeze the guide between taps.
                    updateBoundaryTraceCursor(
                        event.x, event.y,
                        append = false,
                        advance = mode == Mode.BOUNDARY_TRACE
                    )
                    postInvalidateOnAnimation()
                    return true
                }
                // Exit multi-touch before object-snap search. Previously a pinch
                // could trigger expensive candidate scans on every zoom frame.
                if (event.pointerCount >= 2 || multiTouchGesture || scaleDetector.isInProgress) {
                    moved = true
                    snapPreview = null
                    snapKind = ""
                    if (event.pointerCount >= 2) {
                        val focusX = (0 until event.pointerCount).map { event.getX(it) }.average().toFloat()
                        val focusY = (0 until event.pointerCount).map { event.getY(it) }.average().toFloat()
                        // The scale callback already applies centroid movement when it
                        // fires. Otherwise this is a pure two-finger pan.
                        if (!scaleUpdatedThisEvent) {
                            panX += focusX - lastMultiTouchFocusX
                            panY += focusY - lastMultiTouchFocusY
                        }
                        lastMultiTouchFocusX = focusX
                        lastMultiTouchFocusY = focusY
                    }
                    postInvalidateOnAnimation()
                    return true
                }
                val cx = cursorX(event.x)
                val cy = when (mode) {
                    Mode.POLYLINE, Mode.SPLIT_START, Mode.SPLIT_END -> cursorY(event.y)
                    Mode.ALIGN_PICK -> event.y - dpLocal(48f)
                    else -> event.y
                }
                val splitPicking = mode == Mode.SPLIT_START || mode == Mode.SPLIT_END
                val needsSnapPreview = mode != Mode.SELECT_GROUP && mode != Mode.COLOR_SELECT && mode != Mode.COPY_SELECT
                val autoObjectSnap = mode == Mode.CURSOR || mode == Mode.POLYLINE || mode == Mode.DIMENSION || mode == Mode.ALIGN_PICK || splitPicking
                val resolvedObjectSnap = if (autoObjectSnap && needsSnapPreview) findSnapVertex(cx, cy) else null
                if (splitPicking) {
                    splitSnapPreview = resolvedObjectSnap ?: resolveSplitPick(cx, cy)
                    snapPreview = splitSnapPreview
                    if (resolvedObjectSnap == null && splitSnapPreview != null) snapKind = "NEAR"
                } else {
                    snapPreview = resolvedObjectSnap
                }
                if (!autoObjectSnap || !needsSnapPreview) snapKind = ""
                if (mode == Mode.POLYLINE) {
                    // Fixed finger-to-cursor offset: cursor follows every finger movement
                    // one-for-one; snapping is accepted only inside the small capture radius.
                    polylinePreview = snapPreview ?: world(cx, cy)
                    // Refresh after the next draw pass so the loupe captures
                    // the latest END/MID/INT/etc. glyph, not the previous frame.
                    postInvalidateOnAnimation()
                    post { if (mode == Mode.POLYLINE) updatePolylineMagnifier(cx, cy) }
                    invalidate()
                } else if (mode == Mode.ALIGN_PICK) {
                    // ALIGN uses the same live object-snap resolver and loupe as CAD drafting.
                    postInvalidateOnAnimation()
                    post { if (mode == Mode.ALIGN_PICK) updatePolylineMagnifier(cx, cy) }
                    invalidate()
                }
                if (mode == Mode.ALIGN_PICK || mode == Mode.PASTE || mode == Mode.POLYLINE || snapPreview != null) invalidate()
                if (event.pointerCount == 1 && !scaleDetector.isInProgress) {
                    val dx = event.x - lastX
                    val dy = event.y - lastY
                    if (abs(event.x - boxStartX) > touchSlop || abs(event.y - boxStartY) > touchSlop) moved = true
                    if (longPressTriggered && mode != Mode.POLYLINE && mode != Mode.ALIGN_PICK) {
                        boxEndX = event.x
                        boxEndY = event.y
                        boxSelecting = true
                        postInvalidateOnAnimation()
                    } else if (mode == Mode.SELECT_GROUP || mode == Mode.COLOR_SELECT || mode == Mode.COPY_SELECT || mode == Mode.SPLIT_SELECT) {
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
                hidePolylineMagnifier()
                if (mode == Mode.SPLIT_BASELINE && !multiTouchGesture) {
                    if (splitBaselineStartLocked && !splitBaselineTraceArmed) {
                        splitBaselineTraceStartRunnable?.let { longPressHandler.removeCallbacks(it) }
                        splitBaselineTraceStartRunnable = null
                        splitBaselinePointerActive = false
                        onSplitBaselineMessage?.invoke("برای شروع خط راهنما، لمس دوم را حداقل نیم‌ثانیه نگه دار؛ سپس حرکت بده.")
                        invalidate()
                        return true
                    }
                    splitBaselineTraceStartRunnable?.let { longPressHandler.removeCallbacks(it) }
                    splitBaselineTraceStartRunnable = null
                    if (!splitBaselineStartLocked) {
                        // First release locks exactly the cursor position selected
                        // by the user. It does not finish the guide-line gesture.
                        updateSplitBaselineRail(event.x, event.y, append = false)
                        val start = splitBaselineCursor
                        if (start == null) {
                            onSplitBaselineMessage?.invoke("کروز را روی LINE یا POLYLINE ببر و بعد انگشتت را رها کن.")
                        } else {
                            splitBaselinePoints.clear()
                            splitBaselinePoints.add(start)

                            // Seed the shared rail tracker from the exact segment
                            // selected by the user. The tracing gesture therefore
                            // starts at the chosen point instead of stale tool state.
                            val selectedSegment = splitBaselineActiveSegment
                            val selectedProjection = selectedSegment?.let {
                                projectBoundarySegment(it, PointF(splitBaselineCursorScreenX, splitBaselineCursorScreenY))
                            }
                            if (selectedSegment != null && selectedProjection != null) {
                                boundaryActiveSegment = selectedSegment
                                boundaryStartProgress = selectedProjection.t
                                boundaryActiveProgress = selectedProjection.t
                                boundaryTravelDirection = 0
                                boundaryPendingJunction = null
                                boundaryLastRawScreenX = splitBaselineCursorScreenX
                                boundaryLastRawScreenY = splitBaselineCursorScreenY
                            } else {
                                boundaryActiveSegment = null
                            }
                            splitBaselineStartLocked = true
                            splitBaselineTraceArmed = false
                            onSplitBaselineMessage?.invoke("نقطه شروع ثبت شد؛ برای آغاز خط راهنما لمس بعدی را نیم‌ثانیه نگه دار، سپس حرکت بده.")
                        }
                        onSnapOverlayInvalidated?.invoke()
                        invalidate()
                        return true
                    }
                    updateSplitBaselineRail(event.x, event.y, append = true)
                    val completed = splitBaselinePoints.toList()
                    splitBaselinePoints.clear()
                    splitBaselineCursor = null
                    splitBaselineActiveSegment = null
                    splitBaselineStartLocked = false
                    splitBaselineTraceArmed = false
                    splitBaselinePointerActive = false
                    mode = Mode.POINTS
                    onSnapOverlayInvalidated?.invoke()
                    invalidate()
                    if (completed.size >= 2) onSplitBaselineCompleted?.invoke(completed)
                    else onSplitBaselineMessage?.invoke("مسیر مبنا ثبت نشد؛ بعد از انتخاب نقطه شروع، روی LINE یا POLYLINE حرکت کن.")
                    return true
                }
                if (mode == Mode.CURSOR) {
                    updateControlledCursor(event.x, event.y)
                    performClick()
                    return true
                }
                longPressRunnable?.let { longPressHandler.removeCallbacks(it) }
                longPressRunnable = null
                pointerX = event.x
                pointerY = event.y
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
                val splitPicking = mode == Mode.SPLIT_START || mode == Mode.SPLIT_END
                if (mode == Mode.BOUNDARY_TRACE || mode == Mode.BOUNDARY_PICK) {
                    updateBoundaryTraceCursor(event.x, event.y, append = mode == Mode.BOUNDARY_TRACE)
                }
                val releaseY = if (splitPicking && parcelBandingCursor) splitBaselineCursorY(event.y)
                    else if (mode == Mode.POLYLINE || splitPicking) cursorY(event.y)
                    else if (mode == Mode.BOUNDARY_TRACE || mode == Mode.BOUNDARY_PICK) cruiseCursorY(event.y) else event.y
                if (splitPicking) {
                    val objectSnap = findSnapVertex(releaseX, releaseY)
                    splitSnapPreview = objectSnap ?: resolveSplitPick(releaseX, releaseY)
                    snapPreview = splitSnapPreview
                    if (objectSnap == null && splitSnapPreview != null) snapKind = "NEAR"
                } else if (mode != Mode.BOUNDARY_TRACE && mode != Mode.BOUNDARY_PICK) {
                    splitSnapPreview = null
                    snapPreview = if (mode == Mode.POLYLINE || mode == Mode.DIMENSION || mode == Mode.ALIGN_PICK) findSnapVertex(releaseX, releaseY) else null
                }
                if (mode != Mode.POLYLINE &&
                    ((longPressTriggered && mode != Mode.ALIGN_PICK) ||
                        mode == Mode.SELECT_GROUP || mode == Mode.COLOR_SELECT || mode == Mode.COPY_SELECT || mode == Mode.SPLIT_SELECT)) {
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
                    val wasSplitSelection = mode == Mode.SPLIT_SELECT
                    val wasLongPressSelection = longPressTriggered
                    longPressTriggered = false
                    postInvalidateOnAnimation()
                    val selectedCad = cadGeometry.all().mapIndexedNotNull { index, entity ->
                        fun touches(coords: DoubleArray): Boolean {
                            if (coords.size < 2) return false
                            var i = 0
                            while (i + 1 < coords.size) {
                                if (pointInsideRect(screen(Vertex(coords[i], coords[i + 1])), left, top, right, bottom)) return true
                                if (i + 3 < coords.size && segmentIntersectsRect(screen(Vertex(coords[i], coords[i + 1])), screen(Vertex(coords[i + 2], coords[i + 3])), left, top, right, bottom)) return true
                                i += 2
                            }
                            return false
                        }
                        if (touches(entity.xy) || entity.hatchLoops.any { touches(it) }) index else null
                    }.toSet()
                    val selection = AlignGroupSelection(selectedPoints, selectedLines, includeActive, selectedCad)
                    highlightedLineIndices = selectedLines
                    if (wasSplitSelection) {
                        mode = Mode.POINTS
                        val candidates = ArrayList<List<Vertex>>()
                        selectedLines.mapNotNull { finishedLines.getOrNull(it) }
                            .filter { candidate -> candidate.size >= 4 &&
                                hypot(candidate.first().e - candidate.last().e, candidate.first().n - candidate.last().n) <= 1e-6 }
                            .forEach { candidates.add(it) }
                        if (includeActive && currentLine.size >= 4 &&
                            hypot(currentLine.first().e - currentLine.last().e, currentLine.first().n - currentLine.last().n) <= 1e-6) {
                            candidates.add(currentLine.toList())
                        }
                        selectedCad.forEach { index ->
                            cadGeometry.all().getOrNull(index)?.takeIf { it.closed && it.xy.size >= 6 }?.let { entity ->
                                val coords = entity.xy
                                val vertices = ArrayList<Vertex>(coords.size / 2 + 1)
                                var k = 0
                                while (k + 1 < coords.size) {
                                    vertices.add(Vertex(coords[k], coords[k + 1], 0.0, entity.colorArgb ?: Color.WHITE, entity.layer))
                                    k += 2
                                }
                                if (vertices.size >= 3 && hypot(vertices.first().e - vertices.last().e, vertices.first().n - vertices.last().n) > 1e-6) {
                                    vertices.add(vertices.first())
                                }
                                if (vertices.size >= 4) candidates.add(vertices)
                            }
                        }
                        // A selection rectangle must identify one boundary only. Never
                        // silently split the first of several overlapping/selected parcels.
                        val uniqueCandidates = candidates.distinctBy { ring ->
                            ring.dropLast(1).map { "${(it.e * 1000.0).toLong()},${(it.n * 1000.0).toLong()}" }
                                .sorted().joinToString(";")
                        }
                        if (uniqueCandidates.size == 1) onSplitBoundarySelected?.invoke(uniqueCandidates.first())
                        else onSplitBoundarySelected?.invoke(emptyList())
                    } else if (wasLongPressSelection) {
                        mode = Mode.POINTS
                        onQuickSelection?.invoke(selection)
                    }
                    else if (wasColorSelection) onColorGroupBoxSelected?.invoke(selection)
                    else onGroupBoxSelected?.invoke(selection)
                } else if (mode == Mode.PASTE) handleTap(event.x, event.y - dpLocal(48f))
                else if (mode == Mode.ALIGN_PICK) {
                    // First contact only establishes cursor control. Never auto-pick on entry.
                    if (!alignCursorInitialized) {
                        alignCursorInitialized = true
                    } else {
                        handleTap(event.x, event.y - dpLocal(48f))
                    }
                } else if ((mode == Mode.POLYLINE || splitPicking) && !scaleDetector.isInProgress) {
                    // Split-axis picks use the same offset cursor anchor as CAD drafting.
                    handleTap(releaseX, releaseY)
                } else if ((!moved || mode == Mode.CRUISE_TRACE_START || mode == Mode.CRUISE_TRACE_END ||
                    mode == Mode.CRUISE_PICK || mode == Mode.CRUISE_SIDE || mode == Mode.BOUNDARY_TRACE || mode == Mode.BOUNDARY_PICK) && !scaleDetector.isInProgress) {
                    handleTap(event.x, if (mode == Mode.CRUISE_PICK || mode == Mode.CRUISE_TRACE_START || mode == Mode.CRUISE_TRACE_END || mode == Mode.CRUISE_SIDE || mode == Mode.BOUNDARY_TRACE || mode == Mode.BOUNDARY_PICK) cruiseCursorY(event.y) else event.y)
                }
                snapPreview = null
                snapKind = ""
                polylinePreview = null
                invalidate()
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                hidePolylineMagnifier()
                longPressRunnable?.let { longPressHandler.removeCallbacks(it) }
                longPressRunnable = null
                longPressTriggered = false
                multiTouchGesture = false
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
        data class Candidate(val vertex: Vertex, val kind: String)
        val candidates = mutableListOf<Candidate>()
        val targetWorld = world(x, y)
        val candidateRadius = dpLocal(48f)
        fun addCandidate(vertex: Vertex, kind: String) {
            val p = screen(vertex)
            if (abs(p.x-x) <= candidateRadius && abs(p.y-y) <= candidateRadius) {
                candidates.add(Candidate(vertex, kind))
            }
        }

        // Survey observations: NODE snap. Ignore invalid and placeholder coordinates.
        surveyPoints.forEach { point ->
            val e = point.e.toDoubleOrNull() ?: return@forEach
            val n = point.n.toDoubleOrNull() ?: return@forEach
            if (!e.isFinite() || !n.isFinite() || (e == 0.0 && n == 0.0)) return@forEach
            val p = Vertex(e, n, point.elev())
            val sp = screen(p)
            if (abs(sp.x-x) <= candidateRadius && abs(sp.y-y) <= candidateRadius) addCandidate(p, "NODE")
        }

        // Survey polylines and imported CAD entities share the same snap resolver.
        val visibleA = world(0f, height.toFloat())
        val visibleB = world(width.toFloat(), 0f)
        val visibleCad = cadGeometry.query(WorldRect(
            min(visibleA.e, visibleB.e), min(visibleA.n, visibleB.n),
            max(visibleA.e, visibleB.e), max(visibleA.n, visibleB.n)
        )).filter { isLayerVisible(it.layer) }

        val snapLines = mutableListOf<List<Vertex>>()
        val closedSnapShapes = mutableListOf<List<Vertex>>()
        snapLines.addAll((finishedLines + listOf(currentLine)).filter {
            it.size >= 2 && isLayerVisible(it.first().layer)
        })
        visibleCad.forEach { entity ->
            val xy = entity.xy
            if (xy.size == 2 && entity.textContent == null) {
                val point = Vertex(xy[0], xy[1], 0.0, entity.colorArgb ?: Color.WHITE, entity.layer)
                val sp = screen(point)
                if (abs(sp.x-x) <= candidateRadius && abs(sp.y-y) <= candidateRadius) addCandidate(point, "NODE")
            } else if (xy.size >= 4) {
                val vertices = ArrayList<Vertex>(xy.size / 2)
                var i = 0
                while (i + 1 < xy.size) {
                    vertices.add(Vertex(xy[i], xy[i + 1], 0.0, entity.colorArgb ?: Color.WHITE, entity.layer))
                    i += 2
                }
                if (vertices.size >= 2) {
                    snapLines.add(vertices)
                    if (entity.closed && vertices.size > 2) {
                        closedSnapShapes.add(vertices)
                        snapLines.add(listOf(vertices.last(), vertices.first()))
                    }
                }
            }
        }

        val segments = ArrayList<Pair<Vertex, Vertex>>()
        snapLines.forEach { line ->
            line.forEach { addCandidate(it, "END") }
            for (i in 0 until line.size - 1) {
                val a = line[i]
                val b = line[i + 1]
                addCandidate(Vertex((a.e+b.e)/2.0,(a.n+b.n)/2.0,(a.h+b.h)/2.0), "MID")
                val dx=b.e-a.e; val dy=b.n-a.n
                val len2=dx*dx+dy*dy
                if (len2>1e-18) {
                    val raw=((targetWorld.e-a.e)*dx+(targetWorld.n-a.n)*dy)/len2
                    val t=raw.coerceIn(0.0,1.0)
                    val foot=Vertex(a.e+t*dx,a.n+t*dy,a.h+t*(b.h-a.h))
                    addCandidate(foot,"NEAR")
                    currentLine.lastOrNull()?.let { base ->
                        val perpRaw=((base.e-a.e)*dx+(base.n-a.n)*dy)/len2
                        val perpT=perpRaw.coerceIn(0.0,1.0)
                        addCandidate(Vertex(a.e+perpT*dx,a.n+perpT*dy,a.h+perpT*(b.h-a.h)),"PERP")
                    }
                    if (raw<0.0 || raw>1.0) addCandidate(Vertex(a.e+raw*dx,a.n+raw*dy),"EXT")
                }
                segments.add(a to b)
            }
            if (line.size>=5 && hypot(line.first().e-line.last().e,line.first().n-line.last().n)<1e-6) closedSnapShapes.add(line.dropLast(1))
        }

        // Infer circle snaps only from closed, sufficiently circular sampled boundaries.
        closedSnapShapes.forEach { shape ->
            val minE=shape.minOf { it.e }; val maxE=shape.maxOf { it.e }
            val minN=shape.minOf { it.n }; val maxN=shape.maxOf { it.n }
            val center=Vertex((minE+maxE)/2.0,(minN+maxN)/2.0)
            val radii=shape.map { hypot(it.e-center.e,it.n-center.n) }
            val radius=radii.average()
            if (radius<=1e-9) return@forEach
            val error=radii.map { abs(it-radius) }.average()/radius
            if (error<=0.12) {
                addCandidate(center,"CEN")
                addCandidate(Vertex(center.e,maxN),"QUAD")
                addCandidate(Vertex(maxE,center.n),"QUAD")
                addCandidate(Vertex(center.e,minN),"QUAD")
                addCandidate(Vertex(minE,center.n),"QUAD")
                val tangentOrigin=currentLine.lastOrNull() ?: targetWorld
                val vx=tangentOrigin.e-center.e; val vy=tangentOrigin.n-center.n
                val d2=vx*vx+vy*vy; val r2=radius*radius
                if (d2>r2*1.000001) {
                    val base=r2/d2
                    val side=radius*sqrt((d2-r2).coerceAtLeast(0.0))/d2
                    addCandidate(Vertex(center.e+base*vx-side*vy,center.n+base*vy+side*vx),"TAN")
                    addCandidate(Vertex(center.e+base*vx+side*vy,center.n+base*vy-side*vx),"TAN")
                }
            } else {
                var area2=0.0; var cx=0.0; var cy=0.0
                for (i in shape.indices) {
                    val p=shape[i]; val q=shape[(i+1)%shape.size]
                    val cross=p.e*q.n-q.e*p.n
                    area2+=cross; cx+=(p.e+q.e)*cross; cy+=(p.n+q.n)*cross
                }
                if (abs(area2)>1e-12) addCandidate(Vertex(cx/(3.0*area2),cy/(3.0*area2)),"GCEN")
            }
        }

        // Parallel tracking from the last committed polyline segment.
        if (currentLine.size>=2) {
            val a=currentLine[currentLine.lastIndex-1]; val b=currentLine.last()
            val dx=b.e-a.e; val dy=b.n-a.n; val len2=dx*dx+dy*dy
            if (len2>1e-18) {
                val t=((targetWorld.e-b.e)*dx+(targetWorld.n-b.n)*dy)/len2
                addCandidate(Vertex(b.e+t*dx,b.n+t*dy),"PAR")
            }
        }

        fun intersection(a: Vertex, b: Vertex, c: Vertex, d: Vertex, apparent: Boolean = false): Vertex? {
            val rx = b.e - a.e; val ry = b.n - a.n
            val sx = d.e - c.e; val sy = d.n - c.n
            val den = rx * sy - ry * sx
            if (abs(den) < 1e-10) return null
            val t = ((c.e - a.e) * sy - (c.n - a.n) * sx) / den
            val u = ((c.e - a.e) * ry - (c.n - a.n) * rx) / den
            if (!apparent && (t !in 0.0..1.0 || u !in 0.0..1.0)) return null
            return Vertex(a.e + t * rx, a.n + t * ry, a.h + t * (b.h - a.h))
        }

        fun pointOnSegment(p: Vertex, a: Vertex, b: Vertex, epsilon: Double): Boolean {
            val dx=b.e-a.e; val dy=b.n-a.n
            val len2=dx*dx+dy*dy
            if (len2 <= 1e-18) return hypot(p.e-a.e,p.n-a.n) <= epsilon
            val t=((p.e-a.e)*dx+(p.n-a.n)*dy)/len2
            if (t < -epsilon || t > 1.0+epsilon) return false
            val px=a.e+t*dx; val py=a.n+t*dy
            return hypot(p.e-px,p.n-py) <= epsilon
        }

        // Check intersections only for segments close to the cursor. This keeps
        // INT snapping responsive even in drawings containing thousands of entities.
        val snapRadius = dpLocal(42f)
        val nearbySegments = segments.asSequence().map { segment ->
            val sa = screen(segment.first)
            val sb = screen(segment.second)
            val dx = (sa.x + sb.x) * 0.5f - x
            val dy = (sa.y + sb.y) * 0.5f - y
            Triple(segment, sa, sb) to hypot(dx, dy)
        }.filter { (entry, _) ->
            val sa=entry.second; val sb=entry.third
            max(sa.x,sb.x)>=x-snapRadius && min(sa.x,sb.x)<=x+snapRadius &&
                max(sa.y,sb.y)>=y-snapRadius && min(sa.y,sb.y)<=y+snapRadius
        }.sortedBy { it.second }.take(180).map { it.first.first }.toList()
        for (i in nearbySegments.indices) for (j in i + 1 until nearbySegments.size) {
            val first = nearbySegments[i]
            val second = nearbySegments[j]
            intersection(first.first, first.second, second.first, second.second)
                ?.let { addCandidate(it, "INT") }
            intersection(first.first, first.second, second.first, second.second, apparent = true)
                ?.takeIf { point ->
                    // Apparent intersection is meaningful only when at least one
                    // segment must be extended to reach the crossing.
                    val eps = 1e-8
                    val onFirst = pointOnSegment(point, first.first, first.second, eps)
                    val onSecond = pointOnSegment(point, second.first, second.second, eps)
                    !onFirst || !onSecond
                }?.let { addCandidate(it, "APPINT") }
        }

        // Resolve true Object Snap points before the generic NEAREST projection.
        // Previously NEAR was added for every segment and could win merely because
        // the cursor was a few pixels off the segment, hiding MID/END/INT glyphs.
        val snapPriority = mapOf(
            "END" to 0, "NODE" to 1, "INT" to 2, "MID" to 3,
            "CEN" to 4, "QUAD" to 5, "GCEN" to 6, "APPINT" to 7,
            "PERP" to 8, "TAN" to 9, "EXT" to 10, "PAR" to 11
        )
        val resolved = candidates.mapNotNull { candidate ->
            val p = screen(candidate.vertex)
            val distance = hypot(p.x - x, p.y - y)
            if (distance <= dpLocal(42f)) Triple(candidate.vertex, distance, candidate.kind) else null
        }
        // Exact/topological modes get first refusal inside a tighter acquisition
        // aperture. NEAR is only a fallback when no actual object snap is close.
        val exactSnap = resolved
            .filter { it.third != "NEAR" && it.second <= dpLocal(22f) }
            .minByOrNull { (snapPriority[it.third] ?: 99) * 100000.0 + it.second }
        val nearestFallback = resolved.asSequence()
            .filter { it.third == "NEAR" }
            .minByOrNull { it.second }
        val best = exactSnap ?: nearestFallback ?: resolved.minByOrNull { it.second }
        snapKind = best?.third ?: ""
        return best?.first
    }

    private fun handleTap(x: Float, y: Float) {
        // Snap to the nearest surveyed point within 36 screen pixels.
        val snappingActive = mode == Mode.CURSOR || mode == Mode.POLYLINE || mode == Mode.DIMENSION || mode == Mode.ALIGN_PICK
        val snappedVertex = if (snappingActive) findSnapVertex(x, y) else null
        val snapped = if (snappingActive) {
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
            Mode.CRUISE_PICK, Mode.CRUISE_TRACE_START, Mode.CRUISE_TRACE_END, Mode.CRUISE_SIDE ->
                onCruiseTap?.invoke(world(x, y))
            Mode.AUTO_BOUNDARY_PICK -> performAutoBoundaryPick(world(x, y))
            Mode.BOUNDARY_TRACE -> {
                val candidate = boundaryTraceCursor ?: nearestBoundaryPoint(world(x, y))
                if (boundaryTracePoints.isEmpty()) {
                    if (candidate == null) onBoundaryTraceMessage?.invoke("نشانگر را روی یک LINE یا POLYLINE موجود قرار بده.")
                    else boundaryTracePoints.add(candidate)
                } else if (!finishBoundaryTraceIfNearStart(candidate) && candidate != null) {
                    val last = boundaryTracePoints.last()
                    if (hypot(candidate.e - last.e, candidate.n - last.n) >= 0.025) boundaryTracePoints.add(candidate)
                }
                invalidate()
            }
            Mode.BOUNDARY_PICK -> {
                val candidate = world(x, y)
                if (boundaryTraceClosed && pointInBoundary(candidate, boundaryTracePoints)) {
                    val closedRing = boundaryTracePoints.toList()
                    // Interior tap accepts the generated boundary polyline.
                    boundaryCreatedEntity = null
                    mode = Mode.POINTS
                    onBoundaryAreaSelected?.invoke(closedRing)
                } else {
                    onBoundaryTraceMessage?.invoke("نقطه‌ای داخل مرز بسته انتخاب کن.")
                }
                invalidate()
            }
            Mode.SPLIT_START, Mode.SPLIT_END -> onSplitPointTap?.invoke(splitSnapPreview ?: world(x, y))
            Mode.CURSOR -> {
                // Commit the resolved object-snap coordinate to the coordinate readout
                // on touch release; do not leave CURSOR as preview-only snapping.
                onCursorMoved?.invoke(snappedVertex ?: world(x, y))
                invalidate()
            }
            Mode.SELECT_GROUP, Mode.COLOR_SELECT, Mode.COPY_SELECT, Mode.MOVE_GROUP, Mode.SPLIT_SELECT -> Unit
            Mode.PASTE -> onPasteTap?.invoke(snappedVertex ?: world(x, y))
            Mode.DIMENSION -> {
                val picked = snappedVertex ?: snapped?.let { Vertex(it.east(), it.north(), it.elev()) } ?: world(x, y)
                val first = dimensionStart
                if (first == null) {
                    dimensionStart = picked
                    selectedVertex = picked
                } else {
                    val distance = hypot(picked.e - first.e, picked.n - first.n)
                    if (distance > 1e-9) {
                        dimensionMarks.add(DimensionMark(first, picked, distance))
                        onDimensionCreated?.invoke(distance)
                    }
                    dimensionStart = null
                    selectedVertex = picked
                }
                invalidate()
            }
            Mode.MOVE_GROUP -> {
                val picked = snappedVertex ?: world(x, y)
                onMovePointTap?.invoke(picked)
            }
            Mode.ALIGN_PICK -> {
                // ALIGN confirms only a real snap target. No wide-radius nearest-point fallback.
                val picked = findSnapVertex(x, y)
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
            Mode.SPLIT_BASELINE -> Unit
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}