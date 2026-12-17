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
import android.provider.OpenableColumns
import android.view.*
import android.widget.*
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import java.util.Locale
import kotlin.concurrent.thread
import java.util.concurrent.Executors
import kotlin.math.*
import org.json.JSONArray
import org.json.JSONObject
import com.ucad.mobile.NativeBridge
import com.surveyingpro.cad.CadEntity
import com.surveyingpro.cad.GeometryStore
import com.surveyingpro.cad.WorldRect
import com.surveyingpro.cad.GeoJsonCadReader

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

data class DrawingDocument(
    val id: String,
    var name: String,
    val points: MutableList<SurveyPoint> = mutableListOf(),
    val lines: MutableList<MutableList<Vertex>> = mutableListOf(),
    val activeLine: MutableList<Vertex> = mutableListOf(),
    var surface: DesignSurface? = null,
    val texts: MutableList<DxfText> = mutableListOf(),
    val hatches: MutableList<HatchRegion> = mutableListOf()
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
    private var selectedBaudRate: Int = 9600
    private var totalStationConnected: Boolean = false
    private var totalStationToolbarItem: LinearLayout? = null
    private var totalStationPulse: android.animation.ObjectAnimator? = null

    private val points = mutableListOf<SurveyPoint>()
    private val generatedSurveyIdCounter = java.util.concurrent.atomic.AtomicInteger(1)
    private val nativeSurveyImportExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "native-live-survey-import").apply { isDaemon = true }
    }
    private var nativeAutoLineEnabled = false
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
    private lateinit var nativeCadCanvas: NativeCadCanvasView
    private lateinit var mapContainer: FrameLayout
    private lateinit var mapTabs: LinearLayout
    private val nativeCanvasesById = linkedMapOf<String, NativeCadCanvasView>()
    private val nativeDrawingNames = linkedMapOf<String, String>()
    private var activeNativeDrawingId: String = ""
    private var pendingPdfPageSize: Pair<Int, Int> = 595 to 842
    private var pendingPrintRect: android.graphics.RectF? = null
    private lateinit var printSelectionOverlay: PrintSelectionOverlay
    private lateinit var polylineLengthPanel: LinearLayout
    private lateinit var polylineLengthText: TextView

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
        private const val GPS_PERMISSION = 1005
        private const val PICK_UCAD_DWG = 1006
        private const val SAVE_NATIVE_DWG = 1007
        private const val SAVE_NATIVE_DXF = 1008
        private const val SAVE_NATIVE_PDF = 1009
        private const val SAVE_NATIVE_KML = 1010
        private const val SAVE_NATIVE_KMZ = 1011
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
            // Keep the selected renderer stable while tool groups are opened.
            // Switching to PlotView here silently hid the native uCAD drawing,
            // making every uCAD command appear to do nothing. Renderer changes
            // are now explicit through the dedicated "بازگشت به نقشه‌برداری" action.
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

        category("نقاط", Color.rgb(26, 116, 132), listOf(
            "کروزر مختصات" to {
                coordinatePanel.visibility = View.VISIBLE
                plot.mode = PlotView.Mode.CURSOR
                status.text = "کروزر فعال است؛ برای بستن آن ضربدر کنار مختصات را بزن."
            },
            "انتخاب نقاط" to {
                if (isNativeCanvasActive()) {
                    nativeCadCanvas.beginNativePickMode()
                } else {
                    drawMode = DrawMode.POINTS
                    plot.mode = PlotView.Mode.POINTS
                    status.text = "حالت انتخاب نقاط فعال است."
                }
            },
            "حذف نقطه" to {
                if (isNativeCanvasActive()) {
                    status.text = "حذف نقطه از مدل عوارض native هنوز به ابزار ویرایش uCAD متصل نشده است؛ هیچ تغییری اعمال نشد."
                } else {
                    drawMode = DrawMode.POINTS
                    plot.mode = PlotView.Mode.DELETE_POINT
                    status.text = "حالت حذف فعال شد؛ روی علامت نقطه موردنظر بزن."
                }
            },
            "نمایش همه" to { if (isNativeCanvasActive()) nativeCadCanvas.fitView() else plot.fitToDataPublic() },
            "Snap روشن/خاموش" to {
                snapEnabled = !snapEnabled
                if (isNativeCanvasActive()) nativeCadCanvas.setPreciseSnap(snapEnabled)
                else plot.snapEnabled = snapEnabled
                status.text = if (snapEnabled) "اسنپ روشن است." else "اسنپ خاموش است."
            }
        ))
        category("خطوط", Color.rgb(44, 105, 151), listOf(
            "ترسیم خودکار" to {
                if (isNativeCanvasActive()) {
                    nativeAutoLineEnabled = true
                    nativeCadCanvas.activateDrawTool(NativeBridge.DRAW_POLYLINE)
                } else {
                    drawMode = DrawMode.POINTS
                    plot.mode = PlotView.Mode.POINTS
                    autoLineEnabled = true
                    status.text = "ترسیم خودکار فعال شد؛ برداشت‌های توتال‌استیشن به خط جاری وصل می‌شوند."
                }
            },
            "ترسیم پلی‌لاین" to {
                if (isNativeCanvasActive()) {
                    nativeAutoLineEnabled = false
                    nativeCadCanvas.activateDrawTool(NativeBridge.DRAW_POLYLINE)
                } else {
                    autoLineEnabled = false
                    drawMode = DrawMode.POINTS
                    plot.mode = PlotView.Mode.POLYLINE
                    polylineLengthPanel.visibility = View.VISIBLE
                    updatePolylineLengthPanel()
                    status.text = "ترسیم پلی‌لاین فعال است؛ طول مسیر در کادر پایین صفحه نمایش داده می‌شود. برای پایان، ضربدر کادر را بزن."
                }
            },
            "قطع ترسیم خودکار" to {
                autoLineEnabled = false
                nativeAutoLineEnabled = false
                if (isNativeCanvasActive()) nativeCadCanvas.finishNativeDraw()
                else status.text = "ترسیم خودکار متوقف شد؛ خط ناتمام و تمام رأس‌های آن حفظ شدند."
            },
            "پایان خط" to {
                autoLineEnabled = false
                nativeAutoLineEnabled = false
                if (isNativeCanvasActive()) nativeCadCanvas.finishNativeDraw()
                else finishLine()
            },
            "بستن محدوده" to {
                if (isNativeCanvasActive()) status.text = "بستن محدوده از ابزارهای native این نسخه هنوز پیاده‌سازی نشده است."
                else closeLine()
            },
            "Undo" to { if (isNativeCanvasActive()) nativeCadCanvas.undoNative(false) else undo() },
            "پاک‌کردن خطوط" to {
                if (isNativeCanvasActive()) {
                    status.text = "پاک‌کردن گروهی خطوط native هنوز به فرمان حذف uCAD متصل نشده است؛ هندسه‌ای تغییر نکرد."
                } else {
                    lines.clear()
                    activeLine.clear()
                    plot.setData(points, lines, activeLine, designSurface)
                    status.text = "خطوط پاک شدند؛ نقاط حفظ شدند."
                }
            }
        ))
        category("اندازه", Color.rgb(83, 117, 151), listOf(
            "Dimension" to {
                if (isNativeCanvasActive()) nativeCadCanvas.activateMeasureTool(NativeBridge.MEASURE_DISTANCE)
                else {
                    plot.mode = PlotView.Mode.DIMENSION
                    status.text = "Dimension فعال است؛ دو نقطه را با Snap انتخاب کن."
                }
            },
            "پاک‌کردن ابعاد" to {
                if (isNativeCanvasActive()) nativeCadCanvas.clearNativeMeasurements()
                else {
                    plot.clearDimensions()
                    status.text = "ابعاد ترسیمی پاک شدند."
                }
            }
        ))
        category("لایه‌ها", Color.rgb(82, 104, 126), listOf(
            "مدیریت لایه‌ها" to { if (isNativeCanvasActive()) showNativeLayerManager() else showCadLayers() }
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
                if (isNativeCanvasActive()) {
                    status.text = "نمایش طول قطعات native هنوز به برچسب‌های هندسه uCAD متصل نشده است."
                } else {
                    plot.showSegmentLengths = !plot.showSegmentLengths
                    plot.invalidate()
                    status.text = if (plot.showSegmentLengths) "نمایش طول هر قطعه فعال شد." else "نمایش طول قطعات غیرفعال شد؛ برای نقشه خلوت‌تر."
                }
            },
            "باز کردن GSI" to { openGsi() },
            "ورود DWG / DXF با uCAD" to { openUcadDwg() },
            "خروجی DXF" to { if (isNativeCanvasActive()) requestNativeSave(false) else requestDxf() },
            "خروجی DWG / DXF / KML / KMZ" to { exportNativeDrawing() },
            "خروجی CSV" to { requestCsv() },
            "نقشه جدید" to { if (isNativeCanvasActive()) createNativeDrawingTab("New Drawing") else newDrawing() },
            "مدیریت نقشه‌ها" to { if (isNativeCanvasActive()) showNativeDrawingManager() else showDrawingManager() },
            "فعال‌سازی GPS گوشی" to { openGpsMap() },
            "غیرفعال‌سازی GPS گوشی" to { stopGpsTracking() }
        ))
        category("ALIGN", Color.rgb(116, 83, 150), listOf(
            "ساخت گروه برداشت" to { selectAlignmentGroup() },
            "انتخاب گروه با کادر" to {
                if (isNativeCanvasActive()) nativeCadCanvas.beginNativePickMode()
                else {
                    plot.mode = PlotView.Mode.SELECT_GROUP
                    status.text = "کادر سبز را دور نقاط و پلی‌لاین‌های موردنظر بکش."
                }
            },
            "تغییر رنگ" to {
                if (isNativeCanvasActive()) status.text = "انتخاب کادری و تغییر رنگ گروهی native هنوز به فرمان ویرایش uCAD متصل نشده است."
                else {
                    plot.mode = PlotView.Mode.COLOR_SELECT
                    status.text = "کادر را دور نقاط و پلی‌لاین‌هایی بکش که می‌خواهی رنگشان تغییر کند."
                }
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

        // uCAD is the single primary reader for both DWG and DXF.
        // Imported vectors are committed to the same GeometryStore used by survey tools.
        category("CAD و نقشه", Color.rgb(35, 115, 145), listOf(
            "باز کردن DWG / DXF در بوم اصلی uCAD" to { openUcadDwg() },
            "بازگشت به نقشه‌برداری" to { showSurveyMap() },
            "نمایش کامل در uCAD" to { nativeCadCanvas.fitView() },
            "مدیریت لایه‌های نقشه" to { if (isNativeCanvasActive()) showNativeLayerManager() else showCadLayerManager() },
            "انتخاب کادری عوارض" to {
                if (isNativeCanvasActive()) {
                    nativeCadCanvas.beginNativePickMode()
                } else {
                    plot.mode = PlotView.Mode.SELECT_GROUP
                    status.text = "کادر انتخاب را دور نقاط و پلی‌لاین‌های موردنظر بکش."
                }
            },
            "اندازه‌گیری فاصله" to {
                if (isNativeCanvasActive()) nativeCadCanvas.activateMeasureTool(NativeBridge.MEASURE_DISTANCE)
                else {
                    plot.mode = PlotView.Mode.DIMENSION
                    status.text = "دو نقطه را روی نقشه انتخاب کن."
                }
            },
            "نمایش کامل نقشه" to {
                if (isNativeCanvasActive()) nativeCadCanvas.fitView() else plot.fitToDataPublic()
                status.text = "درخواست نمایش کامل نقشه ارسال شد."
            }
        ))

        category("uCAD ترسیم", Color.rgb(28, 119, 145), listOf(
            "خط" to { if (isNativeCanvasActive()) nativeCadCanvas.activateDrawTool(NativeBridge.DRAW_LINE) else status.text = "ابتدا یک فایل را در بوم uCAD باز کن." },
            "پلی‌لاین" to {
                nativeAutoLineEnabled = false
                if (isNativeCanvasActive()) nativeCadCanvas.activateDrawTool(NativeBridge.DRAW_POLYLINE)
                else status.text = "ابتدا یک فایل را در بوم uCAD باز کن."
            },
            "دایره" to { if (isNativeCanvasActive()) nativeCadCanvas.activateDrawTool(NativeBridge.DRAW_CIRCLE) else status.text = "ابتدا یک فایل را در بوم uCAD باز کن." },
            "مستطیل" to { if (isNativeCanvasActive()) nativeCadCanvas.activateDrawTool(NativeBridge.DRAW_RECT) else status.text = "ابتدا یک فایل را در بوم uCAD باز کن." },
            "نقطه CAD" to { if (isNativeCanvasActive()) nativeCadCanvas.activateDrawTool(NativeBridge.DRAW_POINT) else status.text = "ابتدا یک فایل را در بوم uCAD باز کن." },
            "متن CAD" to { if (isNativeCanvasActive()) nativeCadCanvas.activateDrawTool(NativeBridge.DRAW_TEXT) else status.text = "ابتدا یک فایل را در بوم uCAD باز کن." },
            "فلش" to { if (isNativeCanvasActive()) nativeCadCanvas.activateDrawTool(NativeBridge.DRAW_ARROW) else status.text = "ابتدا یک فایل را در بوم uCAD باز کن." },
            "ابر بازبینی" to { if (isNativeCanvasActive()) nativeCadCanvas.activateDrawTool(NativeBridge.DRAW_CLOUD) else status.text = "ابتدا یک فایل را در بوم uCAD باز کن." },
            "هاشور" to { if (isNativeCanvasActive()) nativeCadCanvas.activateDrawTool(NativeBridge.DRAW_HATCH) else status.text = "ابتدا یک فایل را در بوم uCAD باز کن." },
            "قلم آزاد" to { if (isNativeCanvasActive()) nativeCadCanvas.activateDrawTool(NativeBridge.DRAW_PEN) else status.text = "ابتدا یک فایل را در بوم uCAD باز کن." }
        ))
        category("uCAD اندازه", Color.rgb(70, 103, 150), listOf(
            "فاصله" to { if (isNativeCanvasActive()) nativeCadCanvas.activateMeasureTool(NativeBridge.MEASURE_DISTANCE) else status.text = "ابتدا یک فایل را در بوم uCAD باز کن." },
            "مساحت" to { if (isNativeCanvasActive()) nativeCadCanvas.activateMeasureTool(NativeBridge.MEASURE_AREA) else status.text = "ابتدا یک فایل را در بوم uCAD باز کن." },
            "زاویه" to { if (isNativeCanvasActive()) nativeCadCanvas.activateMeasureTool(NativeBridge.MEASURE_ANGLE) else status.text = "ابتدا یک فایل را در بوم uCAD باز کن." },
            "نقطه" to { if (isNativeCanvasActive()) nativeCadCanvas.activateMeasureTool(NativeBridge.MEASURE_POINT) else status.text = "ابتدا یک فایل را در بوم uCAD باز کن." },
            "پایان اندازه‌گیری" to { if (isNativeCanvasActive()) nativeCadCanvas.finishNativeMeasurement() else status.text = "ابتدا یک فایل را در بوم uCAD باز کن." },
            "پاک‌کردن اندازه‌ها" to { if (isNativeCanvasActive()) nativeCadCanvas.clearNativeMeasurements() else status.text = "ابتدا یک فایل را در بوم uCAD باز کن." }
        ))
        category("uCAD ویرایش", Color.rgb(105, 78, 142), listOf(
            "Undo" to { if (isNativeCanvasActive()) nativeCadCanvas.undoNative(false) else status.text = "برای Undo، یک فایل را در uCAD باز کن." },
            "Redo" to { if (isNativeCanvasActive()) nativeCadCanvas.undoNative(true) else status.text = "برای Redo، یک فایل را در uCAD باز کن." },
            "انتخاب عارضه" to { if (isNativeCanvasActive()) nativeCadCanvas.beginNativePickMode() else status.text = "برای انتخاب native، یک فایل را در uCAD باز کن." },
            "Snap روشن/خاموش" to {
                snapEnabled = !snapEnabled
                if (isNativeCanvasActive()) nativeCadCanvas.setPreciseSnap(snapEnabled)
                else status.text = "برای تغییر Snap، ابتدا یک فایل را در بوم uCAD باز کن."
            },
            "لایه‌ها" to { if (isNativeCanvasActive()) showNativeLayerManager() else status.text = "برای مدیریت لایه‌ها، یک فایل را در uCAD باز کن." },
            "نمایش کامل" to { if (isNativeCanvasActive()) nativeCadCanvas.fitView() else plot.fitToDataPublic() }
        ))

        plot = PlotView(this)
        plot.snapEnabled = snapEnabled
        plot.onPasteTap = { target -> pasteClipboardAt(target) }
        plot.onAlignPointTap = { vertex -> handleAlignPointPicked(vertex) }
        plot.onMovePointTap = { vertex -> handleMovePointPicked(vertex) }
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
        mapContainer = FrameLayout(this)
        mapContainer.addView(plot, FrameLayout.LayoutParams(-1, -1))
        nativeCadCanvas = NativeCadCanvasView(this, object : NativeCadCanvasView.Listener {
            override fun onStatus(message: String) {
                if (!::status.isInitialized) return
                if (message.startsWith("ORDINATE_RESULT:")) {
                    showOrdinateResultDialog(message.removePrefix("ORDINATE_RESULT:"))
                } else if (message.startsWith("ORDINATE_LIVE:")) {
                    status.text = "Ordinate | " + message.removePrefix("ORDINATE_LIVE:")
                } else status.text = message
            }
        }).apply {
            visibility = View.GONE
        }
        mapContainer.addView(nativeCadCanvas, FrameLayout.LayoutParams(-1, -1))
        printSelectionOverlay = PrintSelectionOverlay(this) { selected ->
            pendingPrintRect = selected
            printSelectionOverlay.visibility = View.GONE
            showPrintPaperDialog()
        }.apply { visibility = View.GONE }
        mapContainer.addView(printSelectionOverlay, 2, FrameLayout.LayoutParams(-1, -1))
        activeNativeDrawingId = java.util.UUID.randomUUID().toString()
        nativeCanvasesById[activeNativeDrawingId] = nativeCadCanvas
        nativeDrawingNames[activeNativeDrawingId] = "New Drawing"
        nativeCadCanvas.createNativeDrawing("New Drawing")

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
            contentDescription = "پایان و ذخیره پلی‌لاین"
            setOnClickListener {
                if (plot.mode == PlotView.Mode.POLYLINE) {
                    plot.mode = PlotView.Mode.POINTS
                    finishLine()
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
        
        // Cruise 1073: visual toolbar inspired by the supplied PDF. (visual-only controls)
        // Only Open File is wired; every other new control is intentionally inert.
        root.removeAllViews()
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Color.rgb(245, 247, 249))

        val brandHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(9), dp(16), dp(9))
            setBackgroundColor(Color.WHITE)
        }
        val brandMark = TextView(this).apply {
            text = "▰"
            textSize = 31f
            setTextColor(Color.rgb(0, 145, 95))
            gravity = Gravity.CENTER
        }
        brandHeader.addView(brandMark, LinearLayout.LayoutParams(dp(42), dp(42)))
        val brandName = TextView(this).apply {
            text = "SURVEYING PRO"
            textSize = 21f
            letterSpacing = 0.08f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Color.rgb(28, 42, 55))
            gravity = Gravity.CENTER_VERTICAL
        }
        brandHeader.addView(brandName, LinearLayout.LayoutParams(0, -2, 1f))
        val layerProperties = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(3), dp(6), dp(3))
            background = GradientDrawable().apply {
                setColor(Color.rgb(48, 61, 77))
                cornerRadius = dp(3).toFloat()
            }
        }
        layerProperties.addView(TextView(this).apply {
            text = "▱  Layer Properties"
            textSize = 9f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(-1, dp(17)))
        layerProperties.addView(TextView(this).apply {
            text = "☼  ◈  ▣  ◉  ▱  ◇"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(210, 222, 231))
        }, LinearLayout.LayoutParams(-1, dp(21)))
        layerProperties.isClickable = true
        layerProperties.isFocusable = true
        layerProperties.setOnClickListener {
            if (isNativeCanvasActive()) showNativeLayerManager()
            else status.text = "برای مدیریت لایه‌ها ابتدا یک نقشه را در بوم اصلی uCAD باز کن."
        }
        brandHeader.addView(layerProperties, LinearLayout.LayoutParams(dp(126), dp(48)))
        root.addView(brandHeader, LinearLayout.LayoutParams(-1, dp(66)))

        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(5), dp(5), dp(5), dp(5))
            setBackgroundColor(Color.rgb(232, 236, 239))
        }
        fun toolbarItem(symbol: String, caption: String, active: Boolean = false, action: (() -> Unit)? = null): LinearLayout {
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(2), dp(5), dp(2), dp(4))
                background = GradientDrawable().apply {
                    setColor(if (active) Color.rgb(0, 117, 153) else Color.WHITE)
                    cornerRadius = dp(7).toFloat()
                    setStroke(dp(1), if (active) Color.rgb(0, 117, 153) else Color.rgb(207, 214, 219))
                }
                isClickable = action != null
                isFocusable = action != null
                if (action != null) setOnClickListener { action() }
            }
            val glyph = TextView(this).apply {
                text = symbol
                textSize = 23f
                gravity = Gravity.CENTER
                setTextColor(if (active) Color.WHITE else Color.rgb(47, 61, 72))
            }
            val label = TextView(this).apply {
                text = caption
                textSize = 10f
                gravity = Gravity.CENTER
                maxLines = 1
                setTextColor(if (active) Color.WHITE else Color.rgb(47, 61, 72))
            }
            item.addView(glyph, LinearLayout.LayoutParams(-1, dp(29)))
            item.addView(label, LinearLayout.LayoutParams(-1, dp(18)))
            return item
        }
        toolbar.addView(toolbarItem("▤", "چاپ", action = { printNativeDrawing() }), LinearLayout.LayoutParams(0, dp(55), 1f).apply { setMargins(dp(2), 0, dp(2), 0) })
        val totalStationItem = toolbarItem("TS", "توتال استیشن", action = {
            if (totalStationConnected) disconnectUsb() else connectUsb()
        })
        totalStationToolbarItem = totalStationItem
        toolbar.addView(totalStationItem, LinearLayout.LayoutParams(0, dp(55), 1.25f).apply { setMargins(dp(2), 0, dp(2), 0) })
        updateTotalStationIndicator(false)
        toolbar.addView(toolbarItem("📂", "Open File", true) { openUcadDwg() }, LinearLayout.LayoutParams(0, dp(55), 1.2f).apply { setMargins(dp(2), 0, dp(2), 0) })
        toolbar.addView(toolbarItem("↶", "Undo", action = {
            if (isNativeCanvasActive()) nativeCadCanvas.undoNative(false) else undo()
        }), LinearLayout.LayoutParams(0, dp(55), 1f).apply { setMargins(dp(2), 0, dp(2), 0) })
        toolbar.addView(toolbarItem("💾", "ذخیره", action = { saveNativeDrawingAs() }), LinearLayout.LayoutParams(0, dp(55), 1f).apply { setMargins(dp(2), 0, dp(2), 0) })
        root.addView(toolbar, LinearLayout.LayoutParams(-1, dp(65)))

        mapTabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(9), dp(3), dp(9), dp(3))
            setBackgroundColor(Color.WHITE)
        }
        root.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(mapTabs)
        }, LinearLayout.LayoutParams(-1, dp(38)))
        renderNativeDrawingTabs()

        plot.visibility = View.GONE
        nativeCadCanvas.visibility = View.VISIBLE
        val rightTools = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(3), dp(3), dp(3), dp(3))
            background = GradientDrawable().apply {
                setColor(Color.rgb(37, 48, 65))
                cornerRadius = dp(5).toFloat()
            }
        }
        fun sideTool(caption: String, symbol: String, action: () -> Unit) {
            val tile = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(5), dp(4), dp(5))
                isClickable = true
                isFocusable = true
                background = android.util.TypedValue().let {
                    val out = android.util.TypedValue()
                    theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)
                    if (out.resourceId != 0) getDrawable(out.resourceId) else null
                }
                setOnClickListener { action() }
            }
            tile.addView(TextView(this).apply {
                text = symbol
                textSize = 19f
                gravity = Gravity.CENTER
                setTextColor(Color.rgb(157, 211, 245))
            }, LinearLayout.LayoutParams(-1, dp(25)))
            tile.addView(TextView(this).apply {
                text = caption
                textSize = 10f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
            }, LinearLayout.LayoutParams(-1, dp(17)))
            rightTools.addView(tile, LinearLayout.LayoutParams(dp(78), dp(51)))
        }
        sideTool("Line", "／") {
            if (!nativeCadCanvas.activateDrawTool(NativeBridge.DRAW_LINE)) {
                status.text = "فرمان Line در بوم uCAD فعال نشد."
            }
        }
        sideTool("Polyline", "⌁") {
            if (!nativeCadCanvas.activateDrawTool(NativeBridge.DRAW_POLYLINE)) {
                status.text = "فرمان Polyline در بوم uCAD فعال نشد."
            }
        }
        sideTool("Aligned", "↗") {
            if (!nativeCadCanvas.activateAlignedDimensionTool()) {
                status.text = "فرمان Aligned در بوم uCAD فعال نشد."
            }
        }
        sideTool("Ordinate", "X Y") {
            if (!nativeCadCanvas.activateOrdinateTool()) {
                status.text = "فرمان Ordinate در بوم uCAD فعال نشد."
            }
        }
        mapContainer.addView(rightTools, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.CENTER_VERTICAL).apply {
            rightMargin = dp(5)
        })
        val gpsBadge = TextView(this).apply {
            text = "🗺️\n📍"
            textSize = 22f
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(3), dp(4), dp(3))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                setStroke(dp(1), Color.rgb(205, 213, 218))
            }
            isClickable = false
            isFocusable = false
        }
        mapContainer.addView(gpsBadge, FrameLayout.LayoutParams(dp(58), dp(58), Gravity.BOTTOM or Gravity.START).apply {
            leftMargin = dp(14)
            bottomMargin = dp(16)
        })
        root.addView(mapContainer, LinearLayout.LayoutParams(-1, 0, 1f))


        setContentView(root)
        restoreNativeDrawingTabs()
        restoreDrawings()
        restoreAlignmentGroup()
        refresh()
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
                        when {
                            message.contains("اتصال پایدار برقرار است") -> updateTotalStationIndicator(true)
                            message.contains("قطع") || message.contains("ناموفق") ||
                                message.contains("متوقف") || message.contains("مجوز") -> updateTotalStationIndicator(false)
                        }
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
        val options = arrayOf("حذف", "کپی", "تغییر رنگ", "انتقال گروه (Move)")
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

    /**
     * Imports delimited survey coordinates into the active native uCAD drawing.
     * Column meaning is always selected by the operator; no fixed E/N/Z order
     * is assumed. The native engine remains the only renderer for this import.
     */
    private fun importDelimitedTextNative(uri: Uri, displayName: String) {
        status.text = "در حال خواندن فایل متنی $displayName…"
        thread(name = "native-text-import") {
            try {
                val source = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    ?: throw Exception("فایل متنی خوانده نشد.")
                val rows = source.replace("\uFEFF", "").lineSequence()
                    .map { it.trim() }.filter { it.isNotBlank() }
                    .map { line ->
                        if (line.contains(",")) line.split(",").map { it.trim() }
                        else if (line.contains(";")) line.split(";").map { it.trim() }
                        else if (line.contains('\t')) line.split('\t').map { it.trim() }
                        else line.split(Regex("\\s+")).map { it.trim() }
                    }.filter { it.size >= 3 }.toList()
                if (rows.isEmpty()) throw Exception("هیچ ردیف معتبر با حداقل سه ستون پیدا نشد.")
                val columnCount = rows.maxOf { it.size }
                runOnUiThread { showTextColumnMapping(rows, columnCount, displayName) }
            } catch (e: Exception) {
                runOnUiThread { status.text = "خواندن فایل متنی ناموفق بود: ${e.message ?: "نامشخص"}" }
            }
        }
    }

    private fun showTextColumnMapping(rows: List<List<String>>, columnCount: Int, displayName: String) {
        val choices = (0 until columnCount).map { "ستون ${it + 1}" }.toTypedArray()
        val fieldNames = listOf("P ـ شماره نقطه", "E ـ مختصات شرقی", "N ـ مختصات شمالی", "Z ـ ارتفاع", "D ـ توضیحات")
        // Prefer common survey-file layouts while leaving optional P/D unassigned
        // for XYZ-only files. Users can still change every mapping explicitly.
        val defaults = when {
            columnCount >= 5 -> intArrayOf(0, 1, 2, 3, 4) // P,E,N,Z,D
            columnCount == 4 -> intArrayOf(0, 1, 2, 3, -1) // P,E,N,Z
            else -> intArrayOf(-1, 0, 1, 2, -1) // E,N,Z
        }
        val spinners = mutableListOf<Spinner>()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(4))
        }
        fieldNames.forEachIndexed { index, field ->
            val label = TextView(this).apply {
                text = field
                textSize = 13f
                setTextColor(Color.DKGRAY)
                setPadding(0, dp(5), 0, dp(2))
            }
            val spinner = Spinner(this).apply {
                adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                    listOf("— انتخاب نشده —") + choices)
                setSelection(if (defaults[index] < columnCount) defaults[index] + 1 else 0)
            }
            container.addView(label)
            container.addView(spinner, LinearLayout.LayoutParams(-1, dp(42)))
            spinners.add(spinner)
        }
        AlertDialog.Builder(this)
            .setTitle("تعیین ستون‌های $displayName")
            .setMessage("ستون‌های E و N الزامی هستند؛ اگر ستون ارتفاع Z وجود ندارد، ارتفاع نقاط به‌صورت خودکار صفر ثبت می‌شود.")
            .setView(ScrollView(this).apply { addView(container) })
            .setNegativeButton("انصراف", null)
            .setPositiveButton("ورود نقاط") { _, _ ->
                val selected = spinners.map { it.selectedItemPosition - 1 }
                val eIndex = selected[1]
                val nIndex = selected[2]
                val zIndex = selected[3]
                if (eIndex < 0 || nIndex < 0 || eIndex == nIndex ||
                    (zIndex >= 0 && (zIndex == eIndex || zIndex == nIndex))) {
                    status.text = "ستون‌های E و N باید جداگانه انتخاب شوند؛ Z اختیاری است."
                    return@setPositiveButton
                }
                val features = JSONArray()
                var accepted = 0
                rows.forEach { row ->
                    fun cell(index: Int): String = row.getOrNull(index)?.trim().orEmpty()
                    val e = cell(eIndex).replace(",", ".").toDoubleOrNull()
                    val n = cell(nIndex).replace(",", ".").toDoubleOrNull()
                    val z = if (zIndex >= 0) cell(zIndex).replace(",", ".").toDoubleOrNull() ?: 0.0 else 0.0
                    if (e != null && n != null && e.isFinite() && n.isFinite() && z.isFinite()) {
                        val props = JSONObject()
                        if (selected[0] >= 0) props.put("P", cell(selected[0]))
                        if (selected[4] >= 0) props.put("D", cell(selected[4]))
                        props.put("easting", e).put("northing", n).put("elevation", z)
                        val geometry = JSONObject().put("type", "Point")
                            .put("coordinates", JSONArray().put(e).put(n).put(z))
                        features.put(JSONObject().put("type", "Feature")
                            .put("properties", props).put("geometry", geometry))
                        accepted++
                    }
                }
                if (accepted == 0) {
                    status.text = "هیچ ردیفی با مقادیر عددی معتبر برای E و N پیدا نشد."
                    return@setPositiveButton
                }
                val geoJson = JSONObject().put("type", "FeatureCollection").put("features", features).toString()
                val result = nativeCadCanvas.importSurveyGeoJson(geoJson, "TXT Points")
                status.text = "درخواست ورود $accepted نقطه از $displayName به بوم native ارسال شد. $result"
            }
            .show()
    }

    private fun openGsi() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, PICK_GSI)
    }

    private fun isNativeCanvasActive(): Boolean =
        ::nativeCadCanvas.isInitialized && nativeCadCanvas.visibility == View.VISIBLE && nativeCadCanvas.isDrawingLoaded()

    private fun clipboardManagerCopyLayerName(name: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Layer", name))
    }

    private fun showNativeLayerManager() {
        val raw = nativeCadCanvas.getNativeLayers()
        if (raw.isNullOrBlank()) {
            status.text = "موتور uCAD فهرست لایه‌ها را برنگرداند."
            return
        }
        fun askLayerName(title: String, onApply: (String) -> Unit) {
            val editor = EditText(this).apply {
                hint = "نام دقیق لایه مطابق فهرست"
                setSingleLine(true)
            }
            AlertDialog.Builder(this).setTitle(title).setView(editor)
                .setNegativeButton("انصراف", null)
                .setPositiveButton("اعمال") { _, _ ->
                    val name = editor.text.toString().trim()
                    if (name.isNotEmpty()) onApply(name)
                }.show()
        }
        val layerNames = run {
            val array = runCatching { JSONArray(raw) }.getOrNull()
                ?: runCatching {
                    val objectValue = JSONObject(raw)
                    objectValue.optJSONArray("layers") ?: objectValue.optJSONArray("items")
                }.getOrNull()
            val fromJson = array?.let { values ->
                (0 until values.length()).mapNotNull { index ->
                    val item = values.opt(index)
                    val name = if (item is JSONObject)
                        item.optString("name", item.optString("layer", item.optString("id")))
                    else item?.toString().orEmpty()
                    name.trim().takeIf { it.isNotEmpty() && it != "null" }
                }
            }.orEmpty()
            if (fromJson.isNotEmpty()) fromJson.distinct()
            else {
                val delimiter = when {
                    raw.contains('\n') || raw.contains('\r') -> Regex("[\\r\\n]+")
                    raw.contains(';') || raw.contains('|') -> Regex("[;|]+")
                    raw.contains(',') -> Regex(",+")
                    else -> null
                }
                (delimiter?.let { raw.split(it) } ?: listOf(raw))
                    .map { it.trim().trim(',', '\t') }
                    .filter { it.isNotEmpty() }
                    .distinct()
            }
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(4))
        }
        panel.addView(TextView(this).apply {
            text = "لایه‌های نقشه  |  تعداد: ${layerNames.size}"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(30, 75, 105))
            setPadding(dp(8), dp(6), dp(8), dp(6))
        })
        val layerRows = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        fun layerCategory(name: String): String {
            val key = name.lowercase(Locale.ROOT)
            return when {
                key == "0" || key.contains("defpoints") -> "لایه‌های پایه"
                listOf("gsi", "survey", "point", "برداشت", "نقطه").any { key.contains(it) } -> "برداشت و نقاط"
                listOf("line", "poly", "boundary", "خط", "مرز", "محدوده").any { key.contains(it) } -> "خطوط و محدوده‌ها"
                listOf("dim", "dimension", "اندازه", "بعد").any { key.contains(it) } -> "اندازه‌گذاری"
                listOf("text", "label", "متن", "برچسب").any { key.contains(it) } -> "متن و برچسب"
                listOf("hatch", "fill", "هاشور", "سطح").any { key.contains(it) } -> "هاشور و سطوح"
                else -> "سایر لایه‌ها"
            }
        }
        val categoryOrder = listOf("لایه‌های پایه", "برداشت و نقاط", "خطوط و محدوده‌ها",
            "اندازه‌گذاری", "متن و برچسب", "هاشور و سطوح", "سایر لایه‌ها")
        val groupedLayers = layerNames.groupBy { layerCategory(it) }
        var layerNumber = 0
        categoryOrder.forEach { categoryName ->
            val names = groupedLayers[categoryName].orEmpty()
            if (names.isNotEmpty()) {
                layerRows.addView(TextView(this).apply {
                    text = "$categoryName  (${names.size})"
                    setTextSize(12f)
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.rgb(25, 112, 145))
                    setPadding(dp(7), dp(8), dp(7), dp(4))
                })
                names.forEach { name ->
                    val index = layerNumber++
                    layerRows.addView(TextView(this).apply {
                        text = "${index + 1}.   $name"
                        setTextSize(13f)
                        setTextColor(Color.DKGRAY)
                        setPadding(dp(10), dp(9), dp(10), dp(9))
                        background = GradientDrawable().apply {
                            setColor(if (index % 2 == 0) Color.rgb(246, 249, 252) else Color.WHITE)
                            cornerRadius = dp(5).toFloat()
                            setStroke(dp(1), Color.rgb(220, 228, 235))
                        }
                        setTextIsSelectable(true)
                        setOnClickListener {
                            clipboardManagerCopyLayerName(name)
                            status.text = "نام لایه «$name» کپی شد."
                        }
                    }, LinearLayout.LayoutParams(-1, -2).apply {
                        bottomMargin = dp(3)
                    })
                }
            }
        }
        panel.addView(ScrollView(this).apply { addView(layerRows) },
            LinearLayout.LayoutParams(-1, dp(220)))
        val visibilityRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        visibilityRow.addView(Button(this).apply {
            text = "روشن کردن لایه"
            setOnClickListener {
                askLayerName("روشن کردن لایه") { name ->
                    val ok = nativeCadCanvas.setNativeLayerVisibility(name, true)
                    if (ok) status.text = "لایه «$name» روشن شد."
                }
            }
        }, LinearLayout.LayoutParams(0, dp(46), 1f))
        visibilityRow.addView(Button(this).apply {
            text = "خاموش کردن لایه"
            setOnClickListener {
                askLayerName("خاموش کردن لایه") { name ->
                    val ok = nativeCadCanvas.setNativeLayerVisibility(name, false)
                    if (ok) status.text = "لایه «$name» خاموش شد."
                }
            }
        }, LinearLayout.LayoutParams(0, dp(46), 1f))
        panel.addView(visibilityRow)
        val propertiesRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        propertiesRow.addView(Button(this).apply {
            text = "نمایش همه"
            setOnClickListener {
                status.text = if (nativeCadCanvas.showAllNativeLayers()) "همه لایه‌ها نمایش داده شدند." else "نمایش همه لایه‌ها انجام نشد."
            }
        }, LinearLayout.LayoutParams(0, dp(44), 1f))
        propertiesRow.addView(Button(this).apply {
            text = "ایزوله"
            setOnClickListener {
                askLayerName("ایزوله کردن لایه") { name ->
                    status.text = if (nativeCadCanvas.isolateNativeLayer(name)) "لایه «$name» ایزوله شد." else "ایزوله‌کردن لایه ناموفق بود."
                }
            }
        }, LinearLayout.LayoutParams(0, dp(44), 1f))
        propertiesRow.addView(Button(this).apply {
            text = "رنگ"
            setOnClickListener {
                askLayerName("تغییر رنگ لایه") { name ->
                    val editor = EditText(this@MainActivity).apply {
                        hint = "شماره رنگ ACI از 1 تا 255"
                        inputType = android.text.InputType.TYPE_CLASS_NUMBER
                    }
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("رنگ لایه $name")
                        .setView(editor)
                        .setNegativeButton("انصراف", null)
                        .setPositiveButton("اعمال") { _, _ ->
                            val aci = editor.text.toString().toIntOrNull()
                            status.text = if (aci != null && nativeCadCanvas.setNativeLayerColor(name, aci))
                                "رنگ لایه «$name» تغییر کرد."
                            else "شماره رنگ باید بین 1 تا 255 باشد یا موتور تغییر رنگ را نپذیرفت."
                        }.show()
                }
            }
        }, LinearLayout.LayoutParams(0, dp(44), 1f))
        propertiesRow.addView(Button(this).apply {
            text = "تغییر نام"
            setOnClickListener {
                askLayerName("انتخاب لایه برای تغییر نام") { oldName ->
                    val editor = EditText(this@MainActivity).apply {
                        setSingleLine(true)
                        setText(oldName)
                        setSelection(text.length)
                    }
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("نام جدید لایه")
                        .setView(editor)
                        .setNegativeButton("انصراف", null)
                        .setPositiveButton("ذخیره") { _, _ ->
                            val newName = editor.text.toString().trim()
                            if (newName.isNotEmpty()) status.text = nativeCadCanvas.renameNativeLayer(oldName, newName)
                        }.show()
                }
            }
        }, LinearLayout.LayoutParams(0, dp(44), 1f))
        propertiesRow.addView(Button(this).apply {
            text = "حذف"
            setOnClickListener {
                askLayerName("انتخاب لایه برای حذف") { name ->
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("حذف لایه")
                        .setMessage("لایه «$name» حذف شود؟")
                        .setNegativeButton("انصراف", null)
                        .setPositiveButton("حذف") { _, _ -> status.text = nativeCadCanvas.deleteNativeLayer(name) }
                        .show()
                }
            }
        }, LinearLayout.LayoutParams(0, dp(44), 1f))
        panel.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(propertiesRow)
        })
        val advancedRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        advancedRow.addView(Button(this).apply {
            text = "قفل / بازکردن"
            setOnClickListener {
                askLayerName("انتخاب لایه برای تغییر قفل") { name ->
                    val ok = nativeCadCanvas.applyNativeLayerAction(name, NativeBridge.LAYER_TOGGLE_LOCKED)
                    status.text = if (ok) "وضعیت قفل لایه «$name» تغییر کرد." else "تغییر قفل لایه انجام نشد."
                }
            }
        }, LinearLayout.LayoutParams(0, dp(44), 1f))
        advancedRow.addView(Button(this).apply {
            text = "Freeze / Thaw"
            setOnClickListener {
                askLayerName("انتخاب لایه برای Freeze / Thaw") { name ->
                    val ok = nativeCadCanvas.applyNativeLayerAction(name, NativeBridge.LAYER_TOGGLE_FROZEN)
                    status.text = if (ok) "وضعیت Freeze لایه «$name» تغییر کرد." else "تغییر Freeze لایه انجام نشد."
                }
            }
        }, LinearLayout.LayoutParams(0, dp(44), 1f))
        advancedRow.addView(Button(this).apply {
            text = "ضخامت خط"
            setOnClickListener {
                askLayerName("انتخاب لایه برای تغییر ضخامت") { name ->
                    val editor = EditText(this@MainActivity).apply {
                        hint = "مقدار ضخامت native (0 تا 211)"
                        inputType = android.text.InputType.TYPE_CLASS_NUMBER
                    }
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("ضخامت لایه «$name»")
                        .setView(editor)
                        .setNegativeButton("انصراف", null)
                        .setPositiveButton("اعمال") { _, _ ->
                            val value = editor.text.toString().toIntOrNull()
                            val ok = value != null && nativeCadCanvas.setNativeLayerLineweight(name, value)
                            status.text = if (ok) "ضخامت لایه «$name» تغییر کرد." else "مقدار باید بین 0 تا 211 باشد یا موتور تغییر را نپذیرفت."
                        }.show()
                }
            }
        }, LinearLayout.LayoutParams(0, dp(44), 1f))
        panel.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(advancedRow)
        })
        AlertDialog.Builder(this)
            .setTitle("لایه‌های موتور اصلی uCAD")
            .setView(panel)
            .setNeutralButton("تغییر لایه جاری") { _, _ ->
                askLayerName("تغییر لایه فعال") { name -> nativeCadCanvas.setNativeCurrentLayer(name) }
            }
            .setPositiveButton("افزودن لایه") { _, _ ->
                askLayerName("افزودن لایه به uCAD") { name -> nativeCadCanvas.addNativeLayer(name, 7) }
            }
            .setNegativeButton("بستن", null)
            .show()
    }



    private fun nativeTabDirectory(): java.io.File =
        java.io.File(filesDir, "native_drawings").apply { if (!exists()) mkdirs() }

    private fun persistNativeTabMetadata() {
        val array = JSONArray()
        nativeCanvasesById.forEach { (id, _) ->
            val file = java.io.File(nativeTabDirectory(), "$id.dwg")
            array.put(JSONObject().put("id", id)
                .put("name", nativeDrawingNames[id] ?: "New Drawing")
                .put("file", file.name))
        }
        getSharedPreferences("native_drawing_tabs", MODE_PRIVATE).edit()
            .putString("tabs", array.toString())
            .putString("active_id", activeNativeDrawingId)
            .apply()
    }

    private fun persistNativeTabs() {
        persistNativeTabMetadata()
        nativeCanvasesById.forEach { (id, canvas) ->
            if (canvas.isDrawingLoaded()) {
                val file = java.io.File(nativeTabDirectory(), "$id.dwg")
                canvas.saveNativeSnapshot(file, object : NativeCadCanvasView.NativeSaveCallback {
                    override fun onComplete(success: Boolean, message: String) {
                        canvas.onHostPause()
                        if (!success && id == activeNativeDrawingId && ::status.isInitialized) {
                            status.text = message
                        }
                    }
                })
            } else canvas.onHostPause()
        }
    }

    private fun restoreNativeDrawingTabs() {
        val prefs = getSharedPreferences("native_drawing_tabs", MODE_PRIVATE)
        val saved = prefs.getString("tabs", null)
        if (saved.isNullOrBlank()) {
            persistNativeTabMetadata()
            return
        }
        try {
            val array = JSONArray(saved)
            val restored = mutableListOf<Triple<String, String, java.io.File>>()
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                val id = item.optString("id")
                val name = item.optString("name", "New Drawing")
                val file = java.io.File(nativeTabDirectory(), item.optString("file", "$id.dwg"))
                if (id.isNotBlank() && file.isFile && file.length() > 0L) restored.add(Triple(id, name, file))
            }
            if (restored.isEmpty()) {
                persistNativeTabMetadata()
                return
            }
            val initialCanvas = nativeCadCanvas
            nativeCanvasesById.clear()
            nativeDrawingNames.clear()
            restored.forEachIndexed { index, entry ->
                val id = entry.first
                val name = entry.second
                val file = entry.third
                val canvas = if (index == 0) initialCanvas else NativeCadCanvasView(this, object : NativeCadCanvasView.Listener {
                    override fun onStatus(message: String) {
                        if (::status.isInitialized && activeNativeDrawingId == id) status.text = message
                    }
                }).also {
                    it.visibility = View.GONE
                    mapContainer.addView(it, 1, FrameLayout.LayoutParams(-1, -1))
                }
                nativeCanvasesById[id] = canvas
                nativeDrawingNames[id] = name
                canvas.openDrawingFile(file, name)
            }
            activeNativeDrawingId = prefs.getString("active_id", restored.first().first)
                ?.takeIf { nativeCanvasesById.containsKey(it) } ?: restored.first().first
            nativeCanvasesById.forEach { (id, canvas) ->
                canvas.visibility = if (id == activeNativeDrawingId) View.VISIBLE else View.GONE
            }
            nativeCadCanvas = nativeCanvasesById.getValue(activeNativeDrawingId)
            plot.visibility = View.GONE
            renderNativeDrawingTabs()
            status.text = "Drawingهای ذخیره‌شده بازیابی شدند."
        } catch (error: Exception) {
            status.text = "بازیابی Drawingهای قبلی ناموفق بود: ${error.message ?: "خطای نامشخص"}"
        }
    }

    private fun renderNativeDrawingTabs() {
        if (!::mapTabs.isInitialized) return
        mapTabs.removeAllViews()
        nativeCanvasesById.forEach { (id, _) ->
            val selected = id == activeNativeDrawingId
            val tab = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(dp(5), dp(2), dp(5), dp(2))
                background = GradientDrawable().apply {
                    setColor(if (selected) Color.rgb(224, 239, 246) else Color.rgb(246, 248, 249))
                    cornerRadius = dp(4).toFloat()
                    setStroke(dp(1), if (selected) Color.rgb(0, 117, 153) else Color.rgb(194, 204, 211))
                }
                isClickable = true
                isFocusable = true
                setOnClickListener { activateNativeDrawingTab(id) }
            }
            val close = TextView(this).apply {
                text = "×"
                textSize = 17f
                gravity = Gravity.CENTER
                setTextColor(Color.rgb(190, 88, 72))
                setPadding(dp(5), 0, dp(5), 0)
                isClickable = true
                setOnClickListener { closeNativeDrawingTab(id) }
            }
            val title = TextView(this).apply {
                text = nativeDrawingNames[id] ?: "New Drawing"
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(Color.rgb(35, 54, 68))
                maxLines = 1
                maxWidth = dp(150)
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(dp(4), 0, dp(7), 0)
                isClickable = true
                setOnClickListener { activateNativeDrawingTab(id) }
            }
            tab.addView(close, LinearLayout.LayoutParams(dp(24), dp(28)))
            tab.addView(title, LinearLayout.LayoutParams(-2, dp(28)))
            mapTabs.addView(tab, LinearLayout.LayoutParams(-2, dp(32)).apply {
                setMargins(dp(2), 0, dp(4), 0)
            })
        }
        mapTabs.addView(TextView(this).apply {
            text = "+"
            textSize = 23f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(62, 78, 89))
            setPadding(dp(10), 0, dp(10), 0)
            isClickable = true
            isFocusable = true
            setOnClickListener { createNativeDrawingTab("New Drawing") }
        }, LinearLayout.LayoutParams(dp(42), dp(32)))
    }

    private fun activateNativeDrawingTab(id: String) {
        val target = nativeCanvasesById[id] ?: return
        nativeAutoLineEnabled = false
        if (id == activeNativeDrawingId) return
        if (::nativeCadCanvas.isInitialized) nativeCadCanvas.visibility = View.GONE
        activeNativeDrawingId = id
        nativeCadCanvas = target
        plot.visibility = View.GONE
        target.visibility = View.VISIBLE
        target.onHostResume()
        renderNativeDrawingTabs()
        status.text = "Drawing «${nativeDrawingNames[id] ?: "New Drawing"}» فعال شد."
    }

    private fun createNativeDrawingTab(name: String) {
        nativeAutoLineEnabled = false
        val previousId = activeNativeDrawingId
        val previousCanvas = if (::nativeCadCanvas.isInitialized) nativeCadCanvas else null
        val id = java.util.UUID.randomUUID().toString()
        val canvas = NativeCadCanvasView(this, object : NativeCadCanvasView.Listener {
            override fun onStatus(message: String) {
                if (!::status.isInitialized || activeNativeDrawingId != id) return
                if (message.startsWith("ORDINATE_RESULT:")) {
                    showOrdinateResultDialog(message.removePrefix("ORDINATE_RESULT:"))
                } else if (message.startsWith("ORDINATE_LIVE:")) {
                    status.text = "Ordinate | " + message.removePrefix("ORDINATE_LIVE:")
                } else status.text = message
            }
        })
        canvas.visibility = View.GONE
        mapContainer.addView(canvas, 1, FrameLayout.LayoutParams(-1, -1))
        nativeCanvasesById[id] = canvas
        nativeDrawingNames[id] = name
        if (::nativeCadCanvas.isInitialized) nativeCadCanvas.visibility = View.GONE
        activeNativeDrawingId = id
        nativeCadCanvas = canvas
        plot.visibility = View.GONE
        canvas.visibility = View.VISIBLE
        if (!canvas.createNativeDrawing(name)) {
            canvas.releaseEngine()
            mapContainer.removeView(canvas)
            nativeCanvasesById.remove(id)
            nativeDrawingNames.remove(id)
            java.io.File(filesDir, "native_drawings/$id.dwg").delete()
            persistNativeTabMetadata()
            if (previousCanvas != null && nativeCanvasesById.containsKey(previousId)) {
                activeNativeDrawingId = previousId
                nativeCadCanvas = previousCanvas
                previousCanvas.visibility = View.VISIBLE
            }
            renderNativeDrawingTabs()
            status.text = "ساخت Drawing مستقل در موتور native ناموفق بود؛ نقشه قبلی حفظ شد."
            return
        }
        renderNativeDrawingTabs()
        persistNativeTabMetadata()
        status.text = "Drawing مستقل «$name» ساخته شد."
    }


    private fun showNativeDrawingManager() {
        val ids = nativeCanvasesById.keys.toList()
        if (ids.isEmpty()) {
            createNativeDrawingTab("New Drawing")
            return
        }
        val labels = ids.map { id ->
            val marker = if (id == activeNativeDrawingId) "  ✓ فعال" else ""
            "${nativeDrawingNames[id] ?: "New Drawing"}$marker"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Drawingهای native")
            .setItems(labels) { _, which -> activateNativeDrawingTab(ids[which]) }
            .setPositiveButton("Drawing جدید") { _, _ -> createNativeDrawingTab("New Drawing") }
            .setNeutralButton("تغییر نام") { _, _ -> renameNativeDrawingTab(activeNativeDrawingId) }
            .setNegativeButton("بستن", null)
            .show()
    }

    private fun renameNativeDrawingTab(id: String) {
        if (!nativeCanvasesById.containsKey(id)) return
        val editor = EditText(this).apply {
            setSingleLine(true)
            setText(nativeDrawingNames[id] ?: "New Drawing")
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("نام Drawing")
            .setView(editor)
            .setNegativeButton("انصراف", null)
            .setPositiveButton("ذخیره") { _, _ ->
                val name = editor.text.toString().trim()
                if (name.isNotEmpty()) {
                    nativeDrawingNames[id] = name
                    renderNativeDrawingTabs()
                    persistNativeTabMetadata()
                    status.text = "نام Drawing به «$name» تغییر کرد."
                }
            }
            .show()
    }

    private fun closeNativeDrawingTab(id: String) {
        val canvas = nativeCanvasesById[id] ?: return
        val closeNow = {
            val wasActive = id == activeNativeDrawingId
            canvas.releaseEngine()
            mapContainer.removeView(canvas)
            nativeCanvasesById.remove(id)
            nativeDrawingNames.remove(id)
            if (nativeCanvasesById.isEmpty()) {
                createNativeDrawingTab("New Drawing")
            } else if (wasActive) {
                val nextId = nativeCanvasesById.keys.last()
                activeNativeDrawingId = nextId
                nativeCadCanvas = nativeCanvasesById.getValue(nextId)
                nativeCadCanvas.visibility = View.VISIBLE
                nativeCadCanvas.onHostResume()
                renderNativeDrawingTabs()
            } else {
                renderNativeDrawingTabs()
            }
            status.text = "Drawing بسته شد."
        }
        if (canvas.isNativeDirty()) {
            AlertDialog.Builder(this)
                .setTitle("بستن Drawing")
                .setMessage("تغییرات این نقشه ذخیره نشده‌اند. اگر ادامه بدهی، این Drawing بسته می‌شود.")
                .setNegativeButton("انصراف", null)
                .setPositiveButton("بستن بدون ذخیره") { _, _ -> closeNow() }
                .show()
        } else closeNow()
    }

    private fun saveNativeDrawingAs() {
        if (!isNativeCanvasActive() || !nativeCadCanvas.isDrawingLoaded()) {
            status.text = "برای ذخیره، ابتدا یک Drawing را در بوم native باز کن."
            return
        }
        AlertDialog.Builder(this)
            .setTitle("ذخیره Drawing")
            .setItems(arrayOf("ذخیره به DWG", "ذخیره به DXF")) { _, which ->
                requestNativeSave(which == 0)
            }
            .setNegativeButton("انصراف", null)
            .show()
    }


    private fun requestNativeSave(asDwg: Boolean) {
        if (!isNativeCanvasActive() || !nativeCadCanvas.isDrawingLoaded()) {
            status.text = "برای ذخیره، ابتدا یک Drawing را در بوم native باز کن."
            return
        }
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (asDwg) "application/acad" else "application/dxf"
            putExtra(Intent.EXTRA_TITLE, if (asDwg) "drawing.dwg" else "drawing.dxf")
        }
        startActivityForResult(intent, if (asDwg) SAVE_NATIVE_DWG else SAVE_NATIVE_DXF)
    }

    private fun exportNativeDrawing() {
        if (!isNativeCanvasActive() || !nativeCadCanvas.isDrawingLoaded()) {
            status.text = "برای خروجی، ابتدا یک Drawing را در بوم native باز کن."
            return
        }
        AlertDialog.Builder(this).setTitle("فرمت خروجی")
            .setItems(arrayOf("DWG", "DXF", "KML", "KMZ", "PDF")) { _, which ->
                when (which) {
                    0 -> requestNativeSave(true)
                    1 -> requestNativeSave(false)
                    2, 3 -> {
                        val kmz = which == 3
                        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = if (kmz) "application/vnd.google-earth.kmz" else "application/vnd.google-earth.kml+xml"
                            putExtra(Intent.EXTRA_TITLE, if (kmz) "drawing.kmz" else "drawing.kml")
                        }
                        startActivityForResult(intent, if (kmz) SAVE_NATIVE_KMZ else SAVE_NATIVE_KML)
                    }
                    4 -> printNativeDrawing()
                }
            }.setNegativeButton("انصراف", null).show()
    }

    private fun writeNativeKml(uri: Uri, asKmz: Boolean) {
        val canvas = nativeCadCanvas
        if (!isNativeCanvasActive() || !canvas.isDrawingLoaded()) {
            status.text = "Drawing native برای خروجی KML/KMZ فعال نیست."
            return
        }
        val epsg = canvas.getNativeCrsEpsg()
        if (epsg != 4326 && epsg != 3857 && epsg !in 32601..32660 && epsg !in 32701..32760) {
            status.text = "EPSG:$epsg برای تبدیل مطمئن KML پشتیبانی نمی‌شود؛ CRS معتبر WGS84 یا UTM تنظیم کن."
            return
        }
        val title = nativeDrawingNames[activeNativeDrawingId] ?: "Surveying Pro"
        status.text = "در حال استخراج عوارض و تبدیل مختصات به WGS84…"
        thread(name = "native-kml-export") {
            val temp = java.io.File(cacheDir, "native-export-${System.currentTimeMillis()}.geojson")
            try {
                val message = canvas.exportNativeGeoJson(temp)
                if (!temp.isFile || temp.length() == 0L) throw Exception(message.ifBlank { "خروجی GeoJSON ساخته نشد." })
                val kml = buildKmlDocument(JSONObject(temp.readText(Charsets.UTF_8)), epsg, title)
                contentResolver.openOutputStream(uri)?.use { output ->
                    if (asKmz) {
                        java.util.zip.ZipOutputStream(output).use { zip ->
                            zip.putNextEntry(java.util.zip.ZipEntry("doc.kml"))
                            zip.write(kml.toByteArray(Charsets.UTF_8))
                            zip.closeEntry()
                        }
                    } else output.write(kml.toByteArray(Charsets.UTF_8))
                } ?: throw Exception("محل ذخیره فایل باز نشد.")
                runOnUiThread { status.text = if (asKmz) "KMZ با مختصات WGS84 ذخیره شد." else "KML با مختصات WGS84 ذخیره شد." }
            } catch (error: Exception) {
                runOnUiThread { status.text = "خروجی KML/KMZ ناموفق بود: ${error.message ?: "خطای نامشخص"}" }
            } finally { temp.delete() }
        }
    }

    private fun buildKmlDocument(root: JSONObject, epsg: Int, title: String): String {
        val features = root.optJSONArray("features") ?: JSONArray().apply {
            if (root.optString("type") == "Feature") put(root)
        }
        if (features.length() == 0) throw Exception("هیچ عارضه‌ای در خروجی GIS پیدا نشد.")
        val out = StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?><kml xmlns=\"http://www.opengis.net/kml/2.2\"><Document><name>")
        out.append(xmlEscape(title)).append("</name>")
        for (i in 0 until features.length()) {
            val feature = features.optJSONObject(i) ?: continue
            val geometry = feature.optJSONObject("geometry") ?: continue
            val props = feature.optJSONObject("properties") ?: JSONObject()
            val name = props.optString("name").ifBlank { props.optString("id").ifBlank { props.optString("P").ifBlank { "Feature ${i + 1}" } } }
            val desc = props.optString("description").ifBlank { props.optString("D") }
            out.append("<Placemark><name>").append(xmlEscape(name)).append("</name>")
            if (desc.isNotBlank()) out.append("<description>").append(xmlEscape(desc)).append("</description>")
            appendKmlGeometry(out, geometry, epsg)
            out.append("</Placemark>")
        }
        out.append("</Document></kml>")
        return out.toString()
    }

    private fun appendKmlGeometry(out: StringBuilder, g: JSONObject, epsg: Int) {
        when (g.optString("type")) {
            "Point" -> out.append("<Point><coordinates>").append(kmlPosition(g.getJSONArray("coordinates"), epsg)).append("</coordinates></Point>")
            "MultiPoint" -> {
                out.append("<MultiGeometry>"); val a = g.getJSONArray("coordinates")
                for (i in 0 until a.length()) out.append("<Point><coordinates>").append(kmlPosition(a.getJSONArray(i), epsg)).append("</coordinates></Point>")
                out.append("</MultiGeometry>")
            }
            "LineString" -> out.append("<LineString><tessellate>1</tessellate><coordinates>").append(kmlLine(g.getJSONArray("coordinates"), epsg)).append("</coordinates></LineString>")
            "MultiLineString" -> {
                out.append("<MultiGeometry>"); val a = g.getJSONArray("coordinates")
                for (i in 0 until a.length()) out.append("<LineString><tessellate>1</tessellate><coordinates>").append(kmlLine(a.getJSONArray(i), epsg)).append("</coordinates></LineString>")
                out.append("</MultiGeometry>")
            }
            "Polygon" -> appendKmlPolygon(out, g.getJSONArray("coordinates"), epsg)
            "MultiPolygon" -> {
                out.append("<MultiGeometry>"); val a = g.getJSONArray("coordinates")
                for (i in 0 until a.length()) appendKmlPolygon(out, a.getJSONArray(i), epsg)
                out.append("</MultiGeometry>")
            }
            "GeometryCollection" -> {
                out.append("<MultiGeometry>"); val a = g.getJSONArray("geometries")
                for (i in 0 until a.length()) a.optJSONObject(i)?.let { appendKmlGeometry(out, it, epsg) }
                out.append("</MultiGeometry>")
            }
            else -> throw Exception("نوع هندسه ${g.optString("type")} پشتیبانی نشده است.")
        }
    }

    private fun appendKmlPolygon(out: StringBuilder, rings: JSONArray, epsg: Int) {
        if (rings.length() == 0) return
        out.append("<Polygon><outerBoundaryIs><LinearRing><coordinates>").append(kmlLine(rings.getJSONArray(0), epsg))
            .append("</coordinates></LinearRing></outerBoundaryIs>")
        for (i in 1 until rings.length()) out.append("<innerBoundaryIs><LinearRing><coordinates>")
            .append(kmlLine(rings.getJSONArray(i), epsg)).append("</coordinates></LinearRing></innerBoundaryIs>")
        out.append("</Polygon>")
    }

    private fun kmlLine(points: JSONArray, epsg: Int): String =
        (0 until points.length()).joinToString(" ") { kmlPosition(points.getJSONArray(it), epsg) }

    private fun kmlPosition(p: JSONArray, epsg: Int): String {
        val x = p.getDouble(0); val y = p.getDouble(1); val z = if (p.length() > 2) p.optDouble(2, 0.0) else 0.0
        val ll = when (epsg) {
            4326 -> x to y
            3857 -> {
                val r = 6378137.0
                Math.toDegrees(x / r) to Math.toDegrees(2.0 * kotlin.math.atan(kotlin.math.exp(y / r)) - Math.PI / 2.0)
            }
            else -> utmToWgs84(x, y, epsg % 100, epsg in 32701..32760)
        }
        if (!ll.first.isFinite() || !ll.second.isFinite() || ll.first !in -180.0..180.0 || ll.second !in -90.0..90.0)
            throw Exception("مختصات تبدیل‌شده خارج از محدوده WGS84 است.")
        return "${String.format(Locale.US, "%.8f", ll.first)},${String.format(Locale.US, "%.8f", ll.second)},${String.format(Locale.US, "%.3f", z)}"
    }

    private fun utmToWgs84(e: Double, n: Double, zone: Int, south: Boolean): Pair<Double, Double> {
        val a = 6378137.0; val ecc = 0.00669437999014; val ep = ecc / (1.0 - ecc); val k = 0.9996
        val x = e - 500000.0; val y = n - if (south) 10000000.0 else 0.0
        val m = y / k
        val mu = m / (a * (1.0 - ecc/4.0 - 3.0*ecc*ecc/64.0 - 5.0*ecc*ecc*ecc/256.0))
        val e1 = (1.0 - kotlin.math.sqrt(1.0-ecc)) / (1.0 + kotlin.math.sqrt(1.0-ecc))
        val e12=e1*e1; val e13=e12*e1; val e14=e13*e1
        val phi = mu + (3.0*e1/2.0-27.0*e13/32.0)*kotlin.math.sin(2.0*mu) +
            (21.0*e12/16.0-55.0*e14/32.0)*kotlin.math.sin(4.0*mu) +
            151.0*e13/96.0*kotlin.math.sin(6.0*mu) + 1097.0*e14/512.0*kotlin.math.sin(8.0*mu)
        val sin=kotlin.math.sin(phi); val cos=kotlin.math.cos(phi); val tan=kotlin.math.tan(phi)
        val nn=a/kotlin.math.sqrt(1.0-ecc*sin*sin); val t=tan*tan; val c=ep*cos*cos
        val rr=a*(1.0-ecc)/Math.pow(1.0-ecc*sin*sin,1.5)
        val d=x/(nn*k); val d2=d*d; val d3=d2*d; val d4=d3*d; val d5=d4*d; val d6=d5*d
        val lat=phi-(nn*tan/rr)*(d2/2.0-(5.0+3.0*t+10.0*c-4.0*c*c-9.0*ep)*d4/24.0+
            (61.0+90.0*t+298.0*c+45.0*t*t-252.0*ep-3.0*c*c)*d6/720.0)
        val lon=(d-(1.0+2.0*t+c)*d3/6.0+(5.0-2.0*t+28.0*c-3.0*c*c+8.0*ep+24.0*t*t)*d5/120.0)/cos
        val lon0=Math.toRadians(((zone-1)*6-180+3).toDouble())
        return Math.toDegrees(lon0+lon) to Math.toDegrees(lat)
    }

    private fun xmlEscape(v: String): String = v.replace("&","&amp;").replace("<","&lt;")
        .replace(">","&gt;").replace("\"", "&quot;").replace("'","&apos;")


    private fun showOrdinateResultDialog(raw: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val jsonObject = runCatching { JSONObject(raw.trim()) }.getOrNull()
        val jsonArray = runCatching { JSONArray(raw.trim()) }.getOrNull()

        fun jsonValue(vararg keys: String): String? {
            val obj = jsonObject ?: return null
            for (key in keys) {
                if (obj.has(key) && !obj.isNull(key)) {
                    val value = obj.opt(key)
                    val text = value?.toString()?.trim().orEmpty()
                    if (text.isNotEmpty() && text != "null") return text
                }
            }
            return null
        }
        val coordinates = jsonObject?.optJSONArray("coordinates")
            ?: jsonObject?.optJSONObject("geometry")?.optJSONArray("coordinates")
            ?: jsonArray
        fun coordinate(index: Int): String? =
            if (coordinates != null && coordinates.length() > index && !coordinates.isNull(index))
                coordinates.opt(index)?.toString() else null
        fun textValue(vararg patterns: String): String? {
            for (pattern in patterns) {
                val match = Regex(pattern, RegexOption.IGNORE_CASE).find(raw)
                val value = match?.groupValues?.getOrNull(1)?.trim()
                if (!value.isNullOrBlank()) return value
            }
            return null
        }

        val east = jsonValue("easting", "east", "E", "x", "X")
            ?: textValue("""\b(?:EASTING|EAST|E|X)\b["']?\s*[:=]\s*([-+]?\d+(?:\.\d+)?)""")
            ?: coordinate(0)
        val north = jsonValue("northing", "north", "N", "y", "Y")
            ?: textValue("""\b(?:NORTHING|NORTH|N|Y)\b["']?\s*[:=]\s*([-+]?\d+(?:\.\d+)?)""")
            ?: coordinate(1)
        val elevation = jsonValue("elevation", "height", "Z", "z", "H", "h")
            ?: textValue("""\b(?:ELEVATION|HEIGHT|Z|H)\b["']?\s*[:=]\s*([-+]?\d+(?:\.\d+)?)""")
            ?: coordinate(2)
            ?: "0"

        if (east != null || north != null) {
            val rows = listOf(
                "مختصات شرقی (E)" to (east ?: "—"),
                "مختصات شمالی (N)" to (north ?: "—"),
                "ارتفاع (Z)" to elevation
            )
            val labels = rows.map { "${it.first}    ${it.second}" }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("مختصات نقطه انتخاب‌شده")
                .setItems(labels) { _, which ->
                    val (axis, value) = rows[which]
                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText(axis, value))
                    status.text = "$axis کپی شد."
                }
                .setPositiveButton("کپی همه") { _, _ ->
                    val all = rows.joinToString("\n") { "${it.first}: ${it.second}" }
                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText("E N Z", all))
                    status.text = "مختصات E، N و Z کپی شد."
                }
                .setNegativeButton("بستن", null)
                .show()
        } else {
            AlertDialog.Builder(this)
                .setTitle("اطلاعات عارضه از موتور native")
                .setMessage(raw)
                .setPositiveButton("کپی متن") { _, _ ->
                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Native point", raw))
                    status.text = "اطلاعات عارضه کپی شد."
                }
                .setNegativeButton("بستن", null)
                .show()
        }
    }

    private fun printNativeDrawing() {
        if (!isNativeCanvasActive() || !nativeCadCanvas.isDrawingLoaded()) {
            status.text = "برای چاپ، ابتدا یک Drawing را در بوم native باز کن."
            return
        }
        pendingPrintRect = null
        printSelectionOverlay.resetSelection()
        printSelectionOverlay.visibility = View.VISIBLE
        printSelectionOverlay.bringToFront()
        status.text = "برای تعیین محدوده چاپ، نیم‌ثانیه روی نقشه نگه دار و سپس کادر را بکش."
    }

    private fun showPrintPaperDialog() {
        val options = arrayOf("A4 عمودی", "A4 افقی", "A5 عمودی", "A5 افقی")
        AlertDialog.Builder(this)
            .setTitle("اندازه کاغذ و جهت چاپ")
            .setItems(options) { _, which ->
                pendingPdfPageSize = when (which) {
                    1 -> 842 to 595
                    2 -> 420 to 595
                    3 -> 595 to 420
                    else -> 595 to 842
                }
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/pdf"
                    putExtra(Intent.EXTRA_TITLE, "survey-map.pdf")
                }
                startActivityForResult(intent, SAVE_NATIVE_PDF)
            }
            .setNegativeButton("انصراف") { _, _ -> pendingPrintRect = null }
            .show()
    }

    private fun writeNativePdf(uri: Uri) {
        val canvas = nativeCadCanvas
        val pageSize = pendingPdfPageSize
        status.text = "در حال آماده‌سازی PDF از محدودهٔ قابل مشاهدهٔ نقشه…"
        thread(name = "native-pdf-export") {
            var document: android.graphics.pdf.PdfDocument? = null
            try {
                val bytes = canvas.renderNativeImage(4096)
                    ?: throw Exception("موتور native تصویر نقشه را برنگرداند.")
                val fullBitmap = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    ?: throw Exception("تصویر خروجی موتور قابل رمزگشایی نیست.")
                val selection = pendingPrintRect
                val bitmap = if (selection != null && printSelectionOverlay.width > 0 && printSelectionOverlay.height > 0) {
                    val sx = fullBitmap.width.toFloat() / printSelectionOverlay.width.toFloat()
                    val sy = fullBitmap.height.toFloat() / printSelectionOverlay.height.toFloat()
                    val left = (selection.left * sx).toInt().coerceIn(0, fullBitmap.width - 1)
                    val top = (selection.top * sy).toInt().coerceIn(0, fullBitmap.height - 1)
                    val right = (selection.right * sx).toInt().coerceIn(left + 1, fullBitmap.width)
                    val bottom = (selection.bottom * sy).toInt().coerceIn(top + 1, fullBitmap.height)
                    android.graphics.Bitmap.createBitmap(fullBitmap, left, top, right - left, bottom - top)
                } else fullBitmap
                document = android.graphics.pdf.PdfDocument()
                val pageInfo = android.graphics.pdf.PdfDocument.PageInfo.Builder(
                    pageSize.first, pageSize.second, 1
                ).create()
                val page = document.startPage(pageInfo)
                page.canvas.drawColor(Color.WHITE)
                val margin = 24f
                val available = android.graphics.RectF(
                    margin, margin,
                    pageSize.first - margin, pageSize.second - margin
                )
                val scale = minOf(available.width() / bitmap.width, available.height() / bitmap.height)
                val width = bitmap.width * scale
                val height = bitmap.height * scale
                val destination = android.graphics.RectF(
                    available.centerX() - width / 2f,
                    available.centerY() - height / 2f,
                    available.centerX() + width / 2f,
                    available.centerY() + height / 2f
                )
                page.canvas.drawBitmap(bitmap, null, destination,
                    android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
                document.finishPage(page)
                contentResolver.openOutputStream(uri)?.use { document.writeTo(it) }
                    ?: throw Exception("محل ذخیره PDF باز نشد.")
                if (bitmap !== fullBitmap) bitmap.recycle()
                fullBitmap.recycle()
                pendingPrintRect = null
                runOnUiThread { status.text = "PDF محدوده انتخاب‌شده با موفقیت ذخیره شد." }
            } catch (error: Exception) {
                runOnUiThread { status.text = "ساخت PDF ناموفق بود: ${error.message ?: "خطای نامشخص"}" }
            } finally {
                try { document?.close() } catch (_: Exception) {}
            }
        }
    }

    private fun showNativeCadCanvas() {
        if (!::nativeCadCanvas.isInitialized) return
        plot.visibility = View.GONE
        nativeCadCanvas.visibility = View.VISIBLE
        status.text = "بوم اصلی uCAD فعال شد؛ در حال آماده‌سازی فایل…"
    }

    private fun showSurveyMap() {
        if (::nativeCadCanvas.isInitialized) nativeCadCanvas.visibility = View.GONE
        plot.visibility = View.VISIBLE
        status.text = "بوم نقشه‌برداری Surveying Pro فعال شد؛ نقاط، GSI، GNSS و ابزارهای قبلی در دسترس‌اند."
    }

    private fun openUcadDwg() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf(
                "application/acad", "application/dxf", "application/octet-stream",
                "text/plain", "text/csv", "application/vnd.google-earth.kml+xml",
                "application/vnd.google-earth.kmz"
            ))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        try {
            startActivityForResult(intent, PICK_UCAD_DWG)
        } catch (error: Exception) {
            status.text = "انتخاب فایل CAD ممکن نشد: ${error.message ?: "خطای نامشخص"}"
        }
    }

    private fun promptKmlImportCrs(uri: Uri, displayName: String) {
        val editor = EditText(this).apply {
            hint = "EPSG (مثلاً 4326 یا 32638)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText("4326")
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("سیستم مختصات مقصد")
            .setMessage("فایل KML/KMZ مختصات جغرافیایی WGS84 دارد. چون نقشهٔ فعلی CRS مشخصی ندارد، EPSG نقشهٔ مقصد را تعیین کن. برای نقشهٔ جغرافیایی 4326 را نگه دار؛ برای UTM کد EPSG زون صحیح را وارد کن.")
            .setView(editor)
            .setNegativeButton("انصراف", null)
            .setPositiveButton("تأیید و ورود") { _, _ ->
                val epsg = editor.text.toString().trim().toIntOrNull()
                if (epsg == null || !nativeCadCanvas.setNativeCrsEpsg(epsg)) {
                    status.text = "EPSG واردشده معتبر نیست یا موتور uCAD آن را نپذیرفت."
                } else importKmlKmzIntoNative(uri, displayName, epsg)
            }
            .show()
    }

    private fun importKmlKmzIntoNative(uri: Uri, displayName: String, targetEpsg: Int) {
        status.text = "در حال خواندن $displayName و تبدیل مختصات به EPSG:$targetEpsg…"
        thread(name = "native-kml-kmz-import") {
            try {
                val imported = KmlKmzImporter.read(contentResolver, uri, targetEpsg)
                val message = nativeCadCanvas.importSurveyGeoJson(imported.geoJson, "KML Import")
                val importFailed = Regex("ناموفق|خطا|failed|error", RegexOption.IGNORE_CASE).containsMatchIn(message)
                if (!importFailed) nativeCadCanvas.fitView()
                runOnUiThread {
                    status.text = if (importFailed) {
                        "ورود $displayName به نقشه انجام نشد: $message"
                    } else {
                        "درخواست ورود ${imported.featureCount} عارضه از $displayName ثبت شد؛ نمایش کامل نقشه انجام شد. $message"
                    }
                }
            } catch (error: Exception) {
                runOnUiThread {
                    status.text = "ورود KML/KMZ ناموفق بود: ${error.message ?: error.javaClass.simpleName}"
                }
            }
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

    private fun promptGpsDrawingCrs() {
        val editor = EditText(this).apply {
            hint = "EPSG (4326 یا UTM مثل 32638)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        AlertDialog.Builder(this)
            .setTitle("سیستم مختصات برای GPS")
            .setMessage("نقشهٔ فعلی CRS ندارد. برای تبدیل صحیح GPS به مختصات نقشه، EPSG واقعی نقشه را وارد کن. اگر نقشه مختصات جغرافیایی دارد 4326 و اگر UTM است کد زون و نیم‌کرهٔ صحیح را وارد کن.")
            .setView(editor)
            .setNegativeButton("انصراف", null)
            .setPositiveButton("ثبت CRS و فعال‌سازی GPS") { _, _ ->
                val epsg = editor.text.toString().trim().toIntOrNull()
                if (epsg == null || !nativeCadCanvas.setNativeCrsEpsg(epsg)) {
                    status.text = "EPSG معتبر نیست یا موتور uCAD آن را نپذیرفت؛ GPS فعال نشد."
                } else showGpsIndicator()
            }
            .show()
    }

    // Start live GPS tracking on the existing CAD canvas; no second map or imagery.
    private fun showGpsIndicator() {
        if (isNativeCanvasActive() && nativeCadCanvas.nativeGpsNeedsCrs()) {
            promptGpsDrawingCrs()
            return
        }
        gpsTrackingEnabled = true
        if (isNativeCanvasActive()) {
            status.text = "GPS فعال شد؛ موقعیت زنده به موتور اصلی uCAD ارسال می‌شود."
        } else {
            plot.visibility = View.VISIBLE
            plot.beginPhoneGpsTracking()
            status.text = "GPS فعال شد؛ موقعیت زنده روی نقشه نمایش داده می‌شود."
        }
        startGpsUpdates()
    }

    private fun stopGpsTracking() {
        gpsTrackingEnabled = false
        stopGpsUpdates()
        latestGpsLocation = null
        if (isNativeCanvasActive()) nativeCadCanvas.clearNativeGps() else plot.endPhoneGpsTracking()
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
                if (isNativeCanvasActive()) {
                    val accepted = nativeCadCanvas.updateNativeGps(location.latitude, location.longitude, location.accuracy.toDouble())
                    status.text = if (accepted) {
                        "GPS زنده به موتور اصلی uCAD ارسال شد | دقت: ${formatMeters(location.accuracy.toDouble())} متر"
                    } else {
                        "GPS دریافت شد؛ موتور uCAD موقعیت را نپذیرفت. سیستم مختصات نقشه را بررسی کن."
                    }
                } else {
                    plot.updatePhoneGps(location)
                    status.text = if (plot.phoneGpsIsCompatibleWithDrawing()) {
                        "GPS زنده فعال | UTM زون ${plot.phoneGpsZoneLabel()} | نقطه آبی روی CAD"
                    } else {
                        "GPS دریافت شد، اما مختصات DXF با UTM موقعیت گوشی هم‌خوان نیست؛ برای انطباق، نقشه باید مختصات جغرافیایی/UTM معتبر داشته باشد."
                    }
                }
            }
        }
        gpsLocationListener?.let { try { manager.removeUpdates(it) } catch (_: Exception) {} }
        gpsLocationListener = listener
        try {
            val fineGranted = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val coarseGranted = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val gpsEnabled = manager.isProviderEnabled(LocationManager.GPS_PROVIDER)
            val networkEnabled = manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
            val provider = when {
                fineGranted && gpsEnabled -> LocationManager.GPS_PROVIDER
                (coarseGranted || fineGranted) && networkEnabled -> LocationManager.NETWORK_PROVIDER
                else -> null
            }
            if (provider == null) {
                status.text = if (!fineGranted && !coarseGranted) {
                    "برای GPS مجوز مکان لازم است."
                } else {
                    "موقعیت‌یابی گوشی خاموش است؛ Location را روشن کن."
                }
                if (fineGranted || coarseGranted) {
                    try { startActivity(Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
                    catch (_: Exception) { }
                }
                return
            }
            manager.getLastKnownLocation(provider)?.let {
                latestGpsLocation = it
                if (isNativeCanvasActive()) nativeCadCanvas.updateNativeGps(it.latitude, it.longitude, it.accuracy.toDouble())
                else plot.updatePhoneGps(it)
            }
            val gpsProvider = provider == LocationManager.GPS_PROVIDER
            manager.requestLocationUpdates(provider, if (gpsProvider) 1000L else 2000L,
                if (gpsProvider) 1f else 2f, listener)
        } catch (_: SecurityException) {
            status.text = "برای ردیابی موقعیت گوشی، مجوز مکان لازم است."
        } catch (error: IllegalArgumentException) {
            status.text = "سرویس موقعیت‌یابی انتخاب‌شده در گوشی در دسترس نیست: ${error.message}"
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

        if (requestCode == SAVE_NATIVE_DWG || requestCode == SAVE_NATIVE_DXF) {
            if (resultCode != RESULT_OK) return
            val uri = data?.data ?: return
            val displayName = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }?.takeIf { !it.isNullOrBlank() } ?: if (requestCode == SAVE_NATIVE_DWG) "drawing.dwg" else "drawing.dxf"
            nativeCadCanvas.saveNativeDrawing(uri, displayName, requestCode == SAVE_NATIVE_DWG) { success, message ->
                status.text = message
                if (success) Toast.makeText(this, "ذخیره انجام شد", Toast.LENGTH_SHORT).show()
            }
            return
        }
        if (requestCode == SAVE_NATIVE_PDF) {
            if (resultCode != RESULT_OK) return
            val uri = data?.data ?: return
            writeNativePdf(uri)
            return
        }

        if (requestCode == SAVE_NATIVE_KML || requestCode == SAVE_NATIVE_KMZ) {
            if (resultCode != RESULT_OK) return
            val uri = data?.data ?: return
            writeNativeKml(uri, requestCode == SAVE_NATIVE_KMZ)
            return
        }

        // DWG/DXF now opens directly in the native uCAD canvas hosted in the main map container.
        if (requestCode == PICK_UCAD_DWG) {
            if (resultCode != RESULT_OK) return
            val uri = data?.data ?: return
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: SecurityException) { }
            val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }?.takeIf { !it.isNullOrBlank() } ?: (uri.lastPathSegment?.substringAfterLast('/') ?: "drawing.dwg")
            val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            nativeAutoLineEnabled = false
            if (extension !in setOf("gsi", "txt", "csv", "asc") && nativeCadCanvas.isNativeDirty()) {
                createNativeDrawingTab(name)
            }
            nativeDrawingNames[activeNativeDrawingId] = name
            renderNativeDrawingTabs()
            when (extension) {
                "gsi" -> {
                    showNativeCadCanvas()
                    if (!nativeCadCanvas.isDrawingLoaded() && !nativeCadCanvas.createNativeDrawing("New Drawing")) {
                        status.text = "برای ورود GSI نقشه native خالی ساخته نشد."
                        return
                    }
                    status.text = "در حال ورود فایل GSI به نقشه native…"
                    thread(name = "native-gsi-import") {
                        try { importGsi(uri) }
                        catch (e: Exception) { runOnUiThread { status.text = "ورود GSI ناموفق بود: ${e.message ?: "نامشخص"}" } }
                    }
                }
                "txt", "csv", "asc" -> {
                    showNativeCadCanvas()
                    if (!nativeCadCanvas.isDrawingLoaded() && !nativeCadCanvas.createNativeDrawing("New Drawing")) {
                        status.text = "برای ورود TXT نقشه native خالی ساخته نشد."
                        return
                    }
                    importDelimitedTextNative(uri, name)
                }
                "kml", "kmz" -> {
                    showNativeCadCanvas()
                    if (!nativeCadCanvas.isDrawingLoaded() &&
                        !nativeCadCanvas.createNativeDrawing("KML Import")) {
                        status.text = "برای ورود KML/KMZ نقشه native خالی ساخته نشد."
                        return
                    }
                    val drawingEpsg = nativeCadCanvas.getNativeCrsEpsg()
                    if (drawingEpsg == 0) promptKmlImportCrs(uri, name)
                    else importKmlKmzIntoNative(uri, name, drawingEpsg)
                }
                else -> {
                    showNativeCadCanvas()
                    nativeCadCanvas.openDrawing(uri, name)
                }
            }
            return
        }

        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        // File parsing and serialization must never run on Android's UI thread.
        when (requestCode) {
            PICK_GSI -> {
                status.text = "در حال خواندن فایل GSI در پس‌زمینه…"
                thread(name = "survey-file-import") {
                    try {
                        importGsi(uri)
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
        // When the native uCAD canvas is active, import the observations into its
        // own drawing model as GeoJSON. Keep the legacy point cache intact for
        // persistence/fallback, but do not draw these points through PlotView.
        if (::nativeCadCanvas.isInitialized &&
            nativeCadCanvas.visibility == View.VISIBLE &&
            nativeCadCanvas.isDrawingLoaded()) {
            val features = JSONArray()
            imported.forEach { point ->
                val properties = JSONObject()
                    .put("id", point.id)
                    .put("description", point.description)
                    .put("elevation", point.elev())
                val geometry = JSONObject()
                    .put("type", "Point")
                    .put("coordinates", JSONArray()
                        .put(point.east())
                        .put(point.north())
                        .put(point.elev()))
                features.put(JSONObject()
                    .put("type", "Feature")
                    .put("properties", properties)
                    .put("geometry", geometry))
            }
            val geoJson = JSONObject()
                .put("type", "FeatureCollection")
                .put("features", features)
                .toString()
            val nativeResult = nativeCadCanvas.importSurveyGeoJson(geoJson, "GSI Points")
            runOnUiThread {
                points.addAll(imported)
                persistPoints()
                status.text = if (nativeResult.isNullOrBlank()) {
                    "${imported.size} نقطه GSI به درخواست ورود در بوم uCAD ارسال شد."
                } else {
                    nativeResult
                }
            }
            return
        }

        // Compatibility path remains unchanged when the legacy map is active.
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
        status.text = "نقشه جدید و خالی ساخته شد؛ نقشه‌های قبلی محفوظ هستند."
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
        activeLine = doc.activeLine.toMutableList()
        designSurface = doc.surface
        dxfTexts.clear(); dxfTexts.addAll(doc.texts)
        dxfHatches.clear(); dxfHatches.addAll(doc.hatches)
        alignmentGroupIndices.clear()
        alignmentGroupLineIndices.clear()
        alignmentGroupIncludesActiveLine = false
        alignPicked.clear()
        // Clipboard is app-wide: keep it when switching drawing documents.
        buffer.clear()
        pendingGsiRecord.clear()
        surfaceControlActive = false
        plot.clearPastePreview()
        plot.clearDrawingState()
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
        doc.texts.clear(); doc.texts.addAll(dxfTexts)
        doc.hatches.clear(); doc.hatches.addAll(dxfHatches)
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
                doc.hatches.map { it.copy(boundary = it.boundary.toList()) }.toMutableList()
            )
        }
        val savedActiveId = activeDrawingId
        persistenceExecutor.execute {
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
                val doc = DrawingDocument(obj.optString("id"), obj.optString("name", "نقشه ${i+1}"))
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
        if (isNativeCanvasActive()) {
            status.text = "کپی گروهی در Drawing native هنوز به API انتخاب/Clipboard موتور uCAD متصل نیست؛ هیچ داده‌ای از نقشهٔ دیگر کپی نشد."
            return
        }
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
        if (isNativeCanvasActive()) {
            status.text = "Move گروهی native هنوز به فرمان ویرایش/انتخاب موتور uCAD متصل نیست؛ نقشه تغییر نکرد."
            return
        }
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
        if (isNativeCanvasActive()) {
            status.text = "Paste در Drawing native تا اتصال Clipboard واقعی uCAD غیرفعال است؛ هندسهٔ نقشه تغییر نکرد."
            return
        }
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
        if (isNativeCanvasActive()) {
            status.text = "ALIGN گروهی native هنوز به API انتخاب گروه موتور uCAD متصل نیست؛ مختصات تغییر نکرد."
            return
        }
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
    // The operator explicitly chooses the total-station serial rate before connecting.
    private fun connectUsb() {
        val rates = arrayOf("9600", "19200")
        AlertDialog.Builder(this)
            .setTitle("نرخ انتقال توتال‌استیشن")
            .setSingleChoiceItems(rates, if (selectedBaudRate == 19200) 1 else 0) { dialog, which ->
                selectedBaudRate = if (which == 1) 19200 else 9600
                dialog.dismiss()
                connectUsbAtSelectedBaud()
            }
            .setNegativeButton("انصراف", null)
            .show()
    }

    // USB serial connection is owned by a foreground service so it survives app switching.
    private fun connectUsbAtSelectedBaud() {
        val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usb)
        if (drivers.isEmpty()) {
            status.text = "مبدل USB-Serial پیدا نشد."
            updateTotalStationIndicator(false)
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
                        startUsbSerialService(dev, selectedBaudRate)
                    } else {
                        status.text = "مجوز USB داده نشد."
                        updateTotalStationIndicator(false)
                    }
                }
            }
            registerReceiver(receiver, android.content.IntentFilter(action))
            usb.requestPermission(dev, pi)
        } else startUsbSerialService(dev, selectedBaudRate)
        status.text = "در حال راه‌اندازی ارتباط پایدار: $usbInfo | نرخ $selectedBaudRate"
    }

    private fun startUsbSerialService(device: android.hardware.usb.UsbDevice, baudRate: Int) {
        val serviceIntent = Intent(this, UsbSerialService::class.java).apply {
            action = UsbSerialService.ACTION_START
            putExtra(UsbSerialService.EXTRA_DEVICE, device)
            putExtra(UsbSerialService.EXTRA_BAUD_RATE, if (baudRate == 19200) 19200 else 9600)
        }
        if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(serviceIntent)
        else startService(serviceIntent)
    }

    private fun disconnectUsb() {
        stopService(Intent(this, UsbSerialService::class.java))
        updateTotalStationIndicator(false)
        status.text = "درخواست قطع دستی ارتباط ارسال شد."
    }

    private fun updateTotalStationIndicator(connected: Boolean) {
        totalStationConnected = connected
        val view = totalStationToolbarItem ?: return
        totalStationPulse?.cancel()
        totalStationPulse = null
        view.alpha = 1f
        view.background = GradientDrawable().apply {
            setColor(if (connected) Color.rgb(205, 244, 222) else Color.rgb(255, 222, 222))
            cornerRadius = dp(7).toFloat()
            setStroke(dp(1), if (connected) Color.rgb(35, 155, 91) else Color.rgb(205, 82, 82))
        }
        if (!connected) {
            totalStationPulse = android.animation.ObjectAnimator.ofFloat(view, "alpha", 1f, 0.35f).apply {
                duration = 650L
                repeatMode = android.animation.ValueAnimator.REVERSE
                repeatCount = android.animation.ValueAnimator.INFINITE
                start()
            }
        }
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

    private fun nextGeneratedSurveyId(): String =
        "TS${System.currentTimeMillis()}-${generatedSurveyIdCounter.getAndIncrement()}"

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
        if (fields.size < 3) return null
        val rawId = fields[0].trim().trim { it == '\uFEFF' || it == '\u0000' || it == '\uFFFD' }
        if (rawId.isBlank() || rawId.equals("id", true) || rawId.equals("point", true) || rawId.equals("pointid", true)) return null
        val id = if (rawId == "0") nextGeneratedSurveyId() else rawId
        fun number(value: String): String? {
            val v = value.trim()
            return if (v.toDoubleOrNull()?.isFinite() == true) v else null
        }
        val x = number(fields[1]) ?: return null
        val y = number(fields[2]) ?: return null
        val z = fields.getOrNull(3)?.let { number(it) } ?: "0"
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
        val idRaw = words[11] ?: classicId ?: serialId
        val id = idRaw?.trim()?.trimStart('0')?.ifBlank { nextGeneratedSurveyId() }
            ?: nextGeneratedSurveyId()

        val eRaw = words[81]?.toDoubleOrNull() ?: return null
        val nRaw = words[82]?.toDoubleOrNull() ?: return null
        val hRaw = words[83]?.toDoubleOrNull() ?: 0.0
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
        val nativeCanvasForSurvey = if (isNativeCanvasActive()) nativeCadCanvas else null
        val connectToNativePolyline = nativeCanvasForSurvey != null &&
            nativeAutoLineEnabled && nativeCanvasForSurvey.isNativePolylineToolActive()
        // Keep the legacy in-memory line only when the legacy renderer is active.
        if (autoLineEnabled && nativeCanvasForSurvey == null) {
            val vertex = Vertex(measuredPoint.east(), measuredPoint.north(), measuredPoint.elev())
            val previous = activeLine.lastOrNull()
            if (previous == null || previous.e != vertex.e || previous.n != vertex.n) activeLine.add(vertex)
        }
        persistPoints()
        val surfaceMessage = if (surfaceControlActive) surfaceResultFor(measuredPoint) else null
        if (nativeCanvasForSurvey != null) {
            val properties = JSONObject()
                .put("id", measuredPoint.id)
                .put("description", measuredPoint.description)
                .put("easting", measuredPoint.east())
                .put("northing", measuredPoint.north())
                .put("elevation", measuredPoint.elev())
            val geometry = JSONObject().put("type", "Point").put("coordinates",
                JSONArray().put(measuredPoint.east()).put(measuredPoint.north()).put(measuredPoint.elev()))
            val feature = JSONObject().put("type", "Feature")
                .put("properties", properties).put("geometry", geometry)
            val geoJson = JSONObject().put("type", "FeatureCollection")
                .put("features", JSONArray().put(feature)).toString()
            nativeSurveyImportExecutor.execute {
                val pointResult = nativeCanvasForSurvey.importSurveyGeoJson(geoJson, "GSI Points")
                val lineResult = if (connectToNativePolyline)
                    nativeCanvasForSurvey.appendNativeSurveyVertex(measuredPoint.east(), measuredPoint.north()) else ""
                runOnUiThread {
                    if (activeNativeDrawingId.isNotBlank() && nativeCadCanvas === nativeCanvasForSurvey) {
                        status.text = surfaceMessage ?: if (connectToNativePolyline) {
                            "نقطه ${measuredPoint.id} به لایه GSI Points ارسال شد: $pointResult | پلی‌لاین: $lineResult"
                        } else {
                            "نقطه ${measuredPoint.id} دریافت شد و به بوم uCAD ارسال شد. $pointResult"
                        }
                    }
                }
            }
        }
        runOnUiThread {
            pointList.text = points.takeLast(80).joinToString("\n") {
                "●  ${it.id}  |  E=${formatMeters(it.east())}  N=${formatMeters(it.north())}  Z=${formatMeters(it.elev())}" + if (it.description.isNotBlank()) " | ${it.description}" else ""
            }
            if (nativeCanvasForSurvey == null) plot.setData(points, lines, activeLine, designSurface)
            if (nativeCanvasForSurvey == null) {
                status.text = surfaceMessage ?: if (autoLineEnabled) {
                    "نقطه ${measuredPoint.id} ثبت و به خط جاری وصل شد | رأس‌های خط: ${activeLine.size}"
                } else {
                    "نقطه ${measuredPoint.id} ثبت شد | مجموع نقاط: ${points.size}"
                }
            }
        }
    }


    private inner class PrintSelectionOverlay(
        context: Context,
        private val onSelected: (android.graphics.RectF) -> Unit
    ) : View(context) {
        private val border = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(0, 150, 210)
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
        }
        private val shade = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x553080a0
            style = android.graphics.Paint.Style.FILL
        }
        private var downX = 0f
        private var downY = 0f
        private var startedAt = 0L
        private var dragging = false
        private val rect = android.graphics.RectF()

        init {
            setBackgroundColor(Color.TRANSPARENT)
            isClickable = true
            isFocusable = true
        }

        fun resetSelection() {
            dragging = false
            rect.setEmpty()
            invalidate()
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            if (dragging && !rect.isEmpty) {
                canvas.drawRect(rect, shade)
                canvas.drawRect(rect, border)
            }
        }

        override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    startedAt = event.eventTime
                    dragging = false
                    rect.set(downX, downY, downX, downY)
                    return true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (!dragging && event.eventTime - startedAt >= 500L) dragging = true
                    if (dragging) {
                        rect.set(
                            minOf(downX, event.x), minOf(downY, event.y),
                            maxOf(downX, event.x), maxOf(downY, event.y)
                        )
                        invalidate()
                    }
                    return true
                }
                android.view.MotionEvent.ACTION_UP -> {
                    if (dragging && rect.width() >= dp(12) && rect.height() >= dp(12)) {
                        onSelected(android.graphics.RectF(rect))
                    } else {
                        visibility = View.GONE
                        status.text = "انتخاب محدوده چاپ لغو شد؛ برای تلاش دوباره چاپ را بزن."
                    }
                    performClick()
                    return true
                }
                android.view.MotionEvent.ACTION_CANCEL -> {
                    resetSelection()
                    visibility = View.GONE
                    return true
                }
            }
            return true
        }

        override fun performClick(): Boolean {
            super.performClick()
            return true
        }
    }

    override fun onPause() {
        saveActiveDrawing()
        persistNativeTabs()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        nativeCanvasesById.values.forEach { it.onHostResume() }
        if (gpsTrackingEnabled) {
            stopGpsUpdates()
            startGpsUpdates()
        }
    }

    override fun onDestroy() {
        saveActiveDrawing()
        nativeSurveyImportExecutor.shutdownNow()
        nativeCanvasesById.values.toList().forEach { it.releaseEngine() }
        nativeCanvasesById.clear()
        nativeDrawingNames.clear()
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

    enum class Mode { POINTS, FREE, DELETE_POINT, POLYLINE, SELECT_GROUP, COLOR_SELECT, COPY_SELECT, MOVE_GROUP, ALIGN_PICK, PASTE, DIMENSION, CURSOR }
    var mode = Mode.POINTS
    var snapEnabled = false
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
        dimensionMarks.clear()
        dimensionStart = null
        layerVisibility.clear()
        pastePreviewPoints = emptyList()
        pastePreviewLines = emptyList()
        pasteAnchor = null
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
    private fun updateControlledCursor(fingerX: Float, fingerY: Float) {
        cursorScreenX = fingerX
        cursorScreenY = (fingerY - dpLocal(48f)).coerceIn(dpLocal(8f), height - dpLocal(8f))
        cursorInitialized = true

        // Resolve object snaps continuously at the visible arrow tip.
        // Keep the cursor graphic fixed to the finger offset; report the exact
        // snapped world coordinate and render the snap marker separately.
        snapPreview = if (snapEnabled) findSnapVertex(cursorScreenX, cursorScreenY) else null
        if (!snapEnabled) snapKind = ""
        onCursorMoved?.invoke(snapPreview ?: world(cursorScreenX, cursorScreenY))
        invalidate()
    }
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
    private var dxfTexts: List<DxfText> = emptyList()
    private var dxfHatches: List<HatchRegion> = emptyList()

    // Fast CAD geometry remains in its spatial index instead of being expanded
    // into thousands of heavyweight SurveyPoint/Vertex objects.
    @Volatile private var cadGeometry = GeometryStore()

    fun setCadGeometry(store: GeometryStore) {
        cadGeometry = store
        invalidate()
    }

    /** Merge a newly imported DXF into the active map, preserving prior CAD entities. */
    fun appendCadGeometry(store: GeometryStore) {
        if (store.size() == 0) return
        cadGeometry.addAll(store.all())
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
        scheduleLinePathBuild()
        invalidate()
    }

    fun removeCadEntitiesAt(indices: Set<Int>) {
        if (indices.isEmpty()) return
        val all = cadGeometry.all()
        cadGeometry.replaceAll(all.filterIndexed { index, _ -> index !in indices })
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

    private fun lineGeometrySignature(): Long {
        var signature = 1125899906842597L
        signature = signature * 31L + System.identityHashCode(finishedLines).toLong()
        signature = signature * 31L + finishedLines.size.toLong()
        finishedLines.forEach { line ->
            signature = signature * 31L + System.identityHashCode(line).toLong()
            signature = signature * 31L + line.size.toLong()
            val first = line.firstOrNull()
            val middle = line.getOrNull(line.size / 2)
            val last = line.lastOrNull()
            signature = signature * 31L + (first?.color ?: 0).toLong()
            signature = signature * 31L + (first?.layer?.hashCode() ?: 0).toLong()
            signature = signature * 31L + (middle?.hashCode() ?: 0).toLong()
            signature = signature * 31L + (last?.hashCode() ?: 0).toLong()
        }
        return signature
    }

    private fun scheduleLinePathBuild() {
        val selection = highlightedLineIndices.toSet()
        val originE = centerE
        val originN = centerN
        val snapshot = finishedLines
        val version = synchronized(pathCacheLock) {
            pathBuildVersion += 1
            pathBuildVersion
        }

        // Keep only the newest pending cache request. This prevents rapid GPS,
        // survey, or view updates from creating a backlog of obsolete CAD jobs.
        pathCacheExecutor.queue.clear()
        pathCacheExecutor.execute {
            try {
                val signature = lineGeometrySignature()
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
                        if (!vertex.e.isFinite() || !vertex.n.isFinite()) return@forEach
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
        paint.style = Paint.Style.STROKE
        paint.pathEffect = null
        paint.strokeWidth = 3f / scale
        cachedLinePaths.forEach { (key, path) ->
            if (!isLayerVisible(key.first)) return@forEach
            paint.color = key.second
            canvas.drawPath(path, paint)
        }
        cachedSelectedPaths.forEach { (layer, path) ->
            if (!isLayerVisible(layer)) return@forEach
            paint.color = Color.WHITE
            paint.strokeWidth = 5f / scale
            paint.pathEffect = DashPathEffect(
                floatArrayOf(dpLocal(9f) / scale, dpLocal(7f) / scale), 0f
            )
            canvas.drawPath(path, paint)
            paint.pathEffect = null
        }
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
                zoom = (zoom * detector.scaleFactor).coerceIn(0.15f, 100000f)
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

        paint.color = Color.rgb(38, 55, 76)
        paint.strokeWidth = 1f
        canvas.drawLine(width / 2f + panX, 0f, width / 2f + panX, height.toFloat(), paint)
        canvas.drawLine(0f, height / 2f + panY, width.toFloat(), height / 2f + panY, paint)

        // Query the spatial index for visible CAD entities only.
        val visibleA = world(0f, height.toFloat())
        val visibleB = world(width.toFloat(), 0f)
        val visibleCad = cadGeometry.query(WorldRect(
            min(visibleA.e, visibleB.e), min(visibleA.n, visibleB.n),
            max(visibleA.e, visibleB.e), max(visibleA.n, visibleB.n)
        ))
        visibleCad.forEach { entity ->
            if (!isLayerVisible(entity.layer)) return@forEach
            paint.color = entity.colorArgb ?: Color.rgb(220, 225, 230)
            paint.strokeWidth = 1.5f
            paint.style = Paint.Style.STROKE
            val coords = entity.xy
            if (coords.size >= 2) {
                val path = Path()
                val first = screen(Vertex(coords[0], coords[1]))
                path.moveTo(first.x, first.y)
                var i = 2
                while (i + 1 < coords.size) {
                    val p = screen(Vertex(coords[i], coords[i + 1]))
                    path.lineTo(p.x, p.y)
                    i += 2
                }
                if (entity.textContent != null) {
                    val anchor = screen(Vertex(coords[0], coords[1]))
                    paint.style = Paint.Style.FILL
                    paint.textSize = (entity.textHeight * baseScale * zoom).toFloat().coerceIn(8f, 128f)
                    paint.textScaleX = entity.textWidthFactor.toFloat().coerceIn(0.1f, 10f)
                    canvas.save()
                    canvas.rotate(-entity.textRotationDegrees.toFloat(), anchor.x, anchor.y)
                    canvas.drawText(entity.textContent, anchor.x, anchor.y, paint)
                    canvas.restore()
                } else if (entity.closed) path.close()
                if (entity.textContent != null) {
                    // Text is rendered at its insertion point above; do not draw a point marker.
                } else if (entity.hatchLoops.isNotEmpty()) {
                    // During a two-finger gesture, draw the entity outline only.
                    // The exact hatch fill/pattern is restored on the first full frame
                    // after the gesture; hatch geometry and import data are untouched.
                    if (!multiTouchGesture) {
                        val fill = Path().apply { fillType = Path.FillType.EVEN_ODD }
                        val boundaries = ArrayList<Path>(entity.hatchLoops.size)
                        entity.hatchLoops.forEach { loop ->
                            if (loop.size >= 6) {
                                val loopPath = Path()
                                val p0 = screen(Vertex(loop[0], loop[1]))
                                loopPath.moveTo(p0.x, p0.y)
                                var j = 2
                                while (j + 1 < loop.size) {
                                    val q = screen(Vertex(loop[j], loop[j + 1]))
                                    loopPath.lineTo(q.x, q.y)
                                    j += 2
                                }
                                loopPath.close()
                                fill.addPath(loopPath)
                                boundaries.add(loopPath)
                            }
                        }
                        if (entity.hatchSolid) {
                            paint.style = Paint.Style.FILL
                            paint.alpha = 70
                            canvas.drawPath(fill, paint)
                            paint.alpha = 255
                        } else {
                            drawFastHatchPattern(canvas, entity, fill)
                        }
                        paint.style = Paint.Style.STROKE
                        boundaries.forEach { canvas.drawPath(it, paint) }
                    } else {
                        canvas.drawPath(path, paint)
                    }
                } else if (coords.size == 2) {
                    val point = screen(Vertex(coords[0], coords[1]))
                    paint.style = Paint.Style.FILL
                    canvas.drawCircle(point.x, point.y, 3.5f, paint)
                } else {
                    canvas.drawPath(path, paint)
                }
            }
        }

        // Imported hatch pattern generation is deferred only while fingers move.
        // The original hatch model and rendering algorithm remain unchanged.
        if (!multiTouchGesture) dxfHatches.forEach { hatch ->
            val loops = hatch.loops.ifEmpty { listOf(hatch.boundary) }.filter { it.size >= 3 }
            if (isLayerVisible(hatch.layer) && loops.isNotEmpty()) {
                val screenLoops = loops.map { loop -> loop.map { screen(it) } }
                val clip = Path().apply {
                    fillType = Path.FillType.EVEN_ODD
                    screenLoops.forEach { pts ->
                        if (pts.isNotEmpty()) {
                            moveTo(pts[0].x, pts[0].y)
                            for (k in 1 until pts.size) lineTo(pts[k].x, pts[k].y)
                            close()
                        }
                    }
                }
                canvas.save()
                canvas.clipPath(clip)
                if (hatch.solid) {
                    paint.style = Paint.Style.FILL; paint.color = hatch.color; paint.alpha = 70
                    canvas.drawPath(clip, paint)
                    paint.alpha = 255; paint.style = Paint.Style.STROKE
                    canvas.restore()
                    return@forEach
                }
                val allPts = screenLoops.flatten()
                val a = Math.toRadians(-hatch.angle)
                val dx = cos(a).toFloat(); val dy = sin(a).toFloat()
                val nx = -dy; val ny = dx
                val minP = allPts.minOf { it.x * nx + it.y * ny }
                val maxP = allPts.maxOf { it.x * nx + it.y * ny }
                val span = hypot(width.toDouble(), height.toDouble()).toFloat() * 2f
                val gap = (hatch.spacing * baseScale * zoom).toFloat().coerceAtLeast(dpLocal(4f))
                val count = ceil((maxP - minP) / gap).toInt().coerceIn(1, 2000)
                paint.style = Paint.Style.STROKE; paint.color = hatch.color; paint.strokeWidth = dpLocal(1f)
                for (k in 0..count) {
                    val q = minP + k * gap; val cx = nx * q; val cy = ny * q
                    canvas.drawLine(cx - dx * span, cy - dy * span, cx + dx * span, cy + dy * span, paint)
                }
                canvas.restore()
            }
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
            canvas.drawLine(x + dpLocal(12f), y + dpLocal(13f), x + dpLocal(15f), y + dpLocal(50f), paint)
            paint.style = Paint.Style.FILL
            paint.color = Color.rgb(0, 225, 190)
            canvas.drawCircle(x + dpLocal(15f), y + dpLocal(60f), dpLocal(10f), paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dpLocal(2f)
            paint.color = Color.WHITE
            canvas.drawCircle(x + dpLocal(15f), y + dpLocal(60f), dpLocal(10f), paint)
            paint.style = Paint.Style.FILL
            paint.color = Color.rgb(0, 225, 190)
            canvas.drawPath(marker, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dpLocal(1.5f)
            paint.color = Color.WHITE
            canvas.drawPath(marker, paint)
        }

        // Draw the live phone location above CAD entities and survey annotations.
        drawPhoneGpsMarker(canvas)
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
        scaleUpdatedThisEvent = false
        scaleDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pointerX = event.x
                if (mode == Mode.CURSOR) {
                    updateControlledCursor(event.x, event.y)
                    return true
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
                if (mode != Mode.CURSOR) {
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
                boxSelecting = mode == Mode.SELECT_GROUP || mode == Mode.COLOR_SELECT || mode == Mode.COPY_SELECT
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                longPressRunnable?.let { longPressHandler.removeCallbacks(it) }
                longPressRunnable = null
                multiTouchGesture = true
                moved = true
                boxSelecting = false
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
                if (mode == Mode.CURSOR && event.pointerCount == 1) {
                    updateControlledCursor(event.x, event.y)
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
                val cy = when (mode) { Mode.POLYLINE -> cursorY(event.y); Mode.ALIGN_PICK -> event.y - dpLocal(48f); else -> event.y }
                val needsSnapPreview = mode != Mode.SELECT_GROUP && mode != Mode.COLOR_SELECT && mode != Mode.COPY_SELECT && mode != Mode.CURSOR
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
                    } else if (mode == Mode.SELECT_GROUP || mode == Mode.COLOR_SELECT || mode == Mode.COPY_SELECT) {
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
                val releaseY = if (mode == Mode.POLYLINE) cursorY(event.y) else event.y
                snapPreview = if (snapEnabled) findSnapVertex(releaseX, releaseY) else null
                if (longPressTriggered || mode == Mode.SELECT_GROUP || mode == Mode.COLOR_SELECT || mode == Mode.COPY_SELECT) {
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
                    if (wasLongPressSelection) {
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

        // Survey observations: NODE snap.
        surveyPoints.forEach { point ->
            val e = point.e.toDoubleOrNull() ?: return@forEach
            val n = point.n.toDoubleOrNull() ?: return@forEach
            if (e == 0.0 && n == 0.0) return@forEach
            candidates.add(Candidate(Vertex(e, n, point.elev()), "NODE"))
        }

        // Survey polylines and imported CAD entities share the same snap resolver.
        val visibleA = world(0f, height.toFloat())
        val visibleB = world(width.toFloat(), 0f)
        val visibleCad = cadGeometry.query(WorldRect(
            min(visibleA.e, visibleB.e), min(visibleA.n, visibleB.n),
            max(visibleA.e, visibleB.e), max(visibleA.n, visibleB.n)
        )).filter { isLayerVisible(it.layer) }

        val snapLines = mutableListOf<List<Vertex>>()
        snapLines.addAll((finishedLines + listOf(currentLine)).filter {
            it.size >= 2 && isLayerVisible(it.first().layer)
        })
        visibleCad.forEach { entity ->
            val xy = entity.xy
            if (xy.size == 2) {
                val point = Vertex(xy[0], xy[1], 0.0, entity.colorArgb ?: Color.WHITE, entity.layer)
                candidates.add(Candidate(point, "NODE"))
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
                        snapLines.add(listOf(vertices.last(), vertices.first()))
                    }
                }
            }
        }

        val segments = ArrayList<Pair<Vertex, Vertex>>()
        snapLines.forEach { line ->
            line.forEach { candidates.add(Candidate(it, "END")) }
            for (i in 0 until line.size - 1) {
                val a = line[i]
                val b = line[i + 1]
                candidates.add(Candidate(
                    Vertex((a.e + b.e) / 2.0, (a.n + b.n) / 2.0, (a.h + b.h) / 2.0), "MID"
                ))
                val dx = b.e - a.e
                val dy = b.n - a.n
                val len2 = dx * dx + dy * dy
                if (len2 > 1e-18) {
                    val raw = ((targetWorld.e - a.e) * dx + (targetWorld.n - a.n) * dy) / len2
                    val t = raw.coerceIn(0.0, 1.0)
                    candidates.add(Candidate(Vertex(a.e + t * dx, a.n + t * dy, a.h + t * (b.h - a.h)), "NEAR"))
                }
                segments.add(a to b)
            }
        }

        fun intersection(a: Vertex, b: Vertex, c: Vertex, d: Vertex): Vertex? {
            val rx = b.e - a.e; val ry = b.n - a.n
            val sx = d.e - c.e; val sy = d.n - c.n
            val den = rx * sy - ry * sx
            if (abs(den) < 1e-10) return null
            val t = ((c.e - a.e) * sy - (c.n - a.n) * sx) / den
            val u = ((c.e - a.e) * ry - (c.n - a.n) * rx) / den
            if (t !in 0.0..1.0 || u !in 0.0..1.0) return null
            return Vertex(a.e + t * rx, a.n + t * ry, a.h + t * (b.h - a.h))
        }

        // Check intersections only for segments close to the cursor. This keeps
        // INT snapping responsive even in drawings containing thousands of entities.
        val snapRadius = dpLocal(42f)
        val nearbySegments = segments.filter { (a, b) ->
            val sa = screen(a)
            val sb = screen(b)
            max(sa.x, sb.x) >= x - snapRadius && min(sa.x, sb.x) <= x + snapRadius &&
                max(sa.y, sb.y) >= y - snapRadius && min(sa.y, sb.y) <= y + snapRadius
        }
        for (i in nearbySegments.indices) for (j in i + 1 until nearbySegments.size) {
            intersection(nearbySegments[i].first, nearbySegments[i].second,
                nearbySegments[j].first, nearbySegments[j].second)
                ?.let { candidates.add(Candidate(it, "INT")) }
        }

        val best = candidates.asSequence().mapNotNull { candidate ->
            val p = screen(candidate.vertex)
            val distance = hypot(p.x - x, p.y - y)
            if (distance <= dpLocal(42f)) Triple(candidate.vertex, distance, candidate.kind) else null
        }.minByOrNull { it.second }
        snapKind = best?.third ?: ""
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
            Mode.SELECT_GROUP, Mode.COLOR_SELECT, Mode.COPY_SELECT, Mode.MOVE_GROUP, Mode.CURSOR -> Unit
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