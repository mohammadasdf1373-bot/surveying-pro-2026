package com.surveyingpro

import android.app.Activity
import android.app.PendingIntent
import android.animation.ObjectAnimator
import android.app.AlertDialog
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.view.animation.LinearInterpolator
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.ucad.mobile.NativeBridge
import com.hoho.android.usbserial.driver.UsbSerialProber
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Native-only workspace. The native uCAD surface remains the sole drawing renderer.
 * Every Drawing tab owns an independent native uCAD document handle and surface.
 */
class NativeCanvasActivity : Activity() {

    private lateinit var canvas: NativeCadCanvasView
    private lateinit var mapFrame: FrameLayout
    private lateinit var status: TextView
    private lateinit var tabsStrip: LinearLayout
    private lateinit var layerButton: Button
    private lateinit var newDrawingButton: Button
    private val drawings = mutableListOf<DrawingTab>()
    private var activeTabId: String? = null
    private var pendingTabName: String? = null
    private lateinit var connectionLamp: TextView
    private lateinit var connectionDismiss: TextView
    private var lampAnimator: ObjectAnimator? = null
    private val usbManager by lazy { getSystemService(Context.USB_SERVICE) as android.hardware.usb.UsbManager }
    private val usbPermissionAction by lazy { "$packageName.USB_PERMISSION" }
    private var pendingUsbDevice: android.hardware.usb.UsbDevice? = null
    private var pendingUsbBaud = 9600
    private var usbReceiverRegistered = false
    private var usbBroadcastReceiver: BroadcastReceiver? = null
    private val liveGsiBuffer = StringBuilder()
    private val liveGsiRecord = StringBuilder()
    private val liveGsiPoints = mutableListOf<GsiPoint>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var liveImportScheduled = false
    private var livePointCount = 0
    private var liveAutoLineEnabled = false
    private var liveAutoLineSuppressed = false

    // Each tab owns one independent native uCAD handle/document. Switching tabs
    // only swaps the attached SurfaceView; it never serializes or reopens a DWG.
    private data class DrawingTab(val id: String, val name: String, val canvas: NativeCadCanvasView)

    companion object {
        private const val REQUEST_OPEN_DRAWING = 4101
        private const val REQUEST_EXPORT_DWG = 4102
        private const val REQUEST_EXPORT_DXF = 4103
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(10, 17, 29)
        window.navigationBarColor = Color.rgb(10, 17, 29)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(8))
            setBackgroundColor(Color.rgb(10, 17, 29))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(6), dp(6))
            background = rounded(Color.rgb(19, 34, 52), Color.rgb(37, 75, 101))
        }
        val logo = TextView(this).apply {
            text = "⌖"
            textSize = 27f
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = rounded(Color.rgb(0, 105, 125), Color.rgb(35, 166, 177))
        }
        header.addView(logo, LinearLayout.LayoutParams(dp(42), dp(42)).apply { marginEnd = dp(9) })
        val brand = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL }
        val title = TextView(this).apply {
            text = "ابوریحان"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            letterSpacing = 0.04f
        }
        val subtitle = TextView(this).apply {
            text = "SURVEYING  ·  NATIVE CAD"
            textSize = 8f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.12f
            setTextColor(Color.rgb(137, 183, 197))
        }
        brand.addView(title, LinearLayout.LayoutParams(-1, dp(24)))
        brand.addView(subtitle, LinearLayout.LayoutParams(-1, dp(15)))
        header.addView(brand, LinearLayout.LayoutParams(0, dp(44), 1f))
        connectionLamp = TextView(this).apply {
            text = "●"; textSize = 20f; gravity = Gravity.CENTER
            setTextColor(Color.RED); visibility = View.GONE
        }
        header.addView(connectionLamp, LinearLayout.LayoutParams(dp(28), dp(42)))
        connectionDismiss = TextView(this).apply {
            text = "×"; textSize = 20f; gravity = Gravity.CENTER
            setTextColor(Color.WHITE); visibility = View.GONE
            setOnClickListener { hideConnectionLamp() }
        }
        header.addView(connectionDismiss, LinearLayout.LayoutParams(dp(25), dp(42)))
        layerButton = actionButton("لایه‌بندی", Color.rgb(48, 82, 112)) { showLayerProperties() }
        header.addView(layerButton, LinearLayout.LayoutParams(-2, dp(42)).apply { marginEnd = dp(5) })
        root.addView(header, LinearLayout.LayoutParams(-1, -2))
        val commandBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(3), dp(4), dp(3), dp(4))
            background = rounded(Color.rgb(232, 236, 240), Color.rgb(215, 221, 226))
        }
        fun addCommand(symbol: String, label: String, action: () -> Unit) {
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setOnClickListener { action() }
            }
            item.addView(TextView(this).apply {
                text = symbol; textSize = 23f; gravity = Gravity.CENTER
                setTextColor(Color.rgb(28, 39, 50))
            }, LinearLayout.LayoutParams(-1, dp(32)))
            item.addView(TextView(this).apply {
                text = label; textSize = 9f; gravity = Gravity.CENTER
                setTextColor(Color.rgb(55, 67, 78))
            }, LinearLayout.LayoutParams(-1, dp(17)))
            commandBar.addView(item, LinearLayout.LayoutParams(0, dp(51), 1f))
        }
        addCommand("▤➜", "Export Data") { exportDrawing() }
        addCommand("↶", "Undo") { if (::canvas.isInitialized) canvas.undoNative(false) }
        addCommand("▤", "Open File") { chooseDrawingFile() }
        addCommand("⌖", "Total Station") { showTotalStationOptions() }
        root.addView(commandBar, LinearLayout.LayoutParams(-1, dp(57)).apply { topMargin = dp(4) })

        tabsStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(5), 0, dp(2))
        }
        newDrawingButton = actionButton("+", Color.rgb(35, 47, 58)) { createDrawingTab() }.apply {
            textSize = 23f
            minWidth = 0
        }
        tabsStrip.addView(newDrawingButton, LinearLayout.LayoutParams(dp(42), dp(38)).apply { marginEnd = dp(6) })
        root.addView(tabsStrip, LinearLayout.LayoutParams(-1, dp(48)))

        status = TextView(this).apply {
            text = "یک Drawing جدید بساز یا فایل DWG، DXF و GSI را باز کن."
            textSize = 12f
            setTextColor(Color.rgb(183, 210, 224))
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = rounded(Color.rgb(17, 29, 44), Color.rgb(34, 58, 78))
        }
        root.addView(status, LinearLayout.LayoutParams(-1, dp(38)).apply {
            bottomMargin = dp(5)
        })

        // Native uCAD drawing and measurement commands; the canvas remains the only renderer.
        val toolBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(6), dp(4), dp(6))
            background = rounded(Color.rgb(27, 43, 62), Color.rgb(45, 70, 92))
        }
        fun addCanvasTool(label: String, color: Int, action: () -> Unit) {
            val button = actionButton(label, color, action).apply {
                textSize = 10f
                maxLines = 1
            }
            toolBar.addView(button, LinearLayout.LayoutParams(-1, dp(58)).apply {
                bottomMargin = dp(3)
            })
        }
        addCanvasTool("LINE", Color.rgb(25, 105, 145)) {
            if (ensureActiveDrawing()) {
                pauseLiveAutoLine()
                canvas.activateDrawTool(NativeBridge.DRAW_LINE)
            }
        }
        addCanvasTool("POLYLINE", Color.rgb(25, 125, 135)) {
            if (ensureActiveDrawing()) {
                pauseLiveAutoLine()
                canvas.activateDrawTool(NativeBridge.DRAW_POLYLINE)
            }
        }
        addCanvasTool("AREA", Color.rgb(85, 105, 145)) {
            if (ensureActiveDrawing()) {
                pauseLiveAutoLine()
                canvas.activateMeasureTool(NativeBridge.MEASURE_AREA)
            }
        }
        addCanvasTool("FINISH", Color.rgb(0, 125, 95)) {
            if (canvas.isNativeMeasureToolActive()) canvas.finishNativeMeasurement()
            else {
                liveAutoLineEnabled = false
                liveAutoLineSuppressed = true
                canvas.finishNativeDraw()
            }
        }
        addCanvasTool("CANCEL", Color.rgb(145, 65, 65)) {
            if (canvas.isNativeMeasureToolActive()) canvas.clearNativeMeasurements()
            else {
                liveAutoLineEnabled = false
                liveAutoLineSuppressed = true
                canvas.cancelNativeDraw()
            }
        }
        mapFrame = FrameLayout(this).apply {
            background = rounded(Color.rgb(7, 12, 20), Color.rgb(28, 48, 66))
            clipToOutline = true
        }
        canvas = createCanvas()
        mapFrame.addView(canvas, FrameLayout.LayoutParams(-1, -1))
        mapFrame.addView(toolBar, FrameLayout.LayoutParams(dp(88), -2, Gravity.START or Gravity.CENTER_VERTICAL).apply {
            leftMargin = dp(6)
        })
        root.addView(mapFrame, LinearLayout.LayoutParams(-1, 0, 1f))
        val bottomTools = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(5), 0, 0)
        }
        fun addBottomTool(label: String, action: () -> Unit) {
            val item = TextView(this).apply {
                text = label
                textSize = 11f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setPadding(dp(3), dp(5), dp(3), dp(5))
                setOnClickListener { action() }
            }
            bottomTools.addView(item, LinearLayout.LayoutParams(0, dp(48), 1f))
        }
        addBottomTool("Dimension") { showDimensionTools() }
        addBottomTool("Measure") { showMeasureTools() }
        addBottomTool("Layer") { showLayerProperties() }
        addBottomTool("Edit") { showEditTools() }
        addBottomTool("Draw") { showDrawTools() }
        addBottomTool("Annotation") { showAnnotationTools() }
        root.addView(bottomTools, LinearLayout.LayoutParams(-1, dp(50)))
        setContentView(root)
        refreshTabs()
        registerUsbBroadcasts()
        updateConnectionLamp(false)
        ensureActiveDrawing()
    }

    private fun ensureActiveDrawing(): Boolean {
        if (canvas.isDrawingLoaded()) return true
        if (drawings.isEmpty() && canvas.createNativeDrawing("New Drawing")) {
            val tab = DrawingTab(UUID.randomUUID().toString(), "New Drawing", canvas)
            drawings.add(tab)
            activeTabId = tab.id
            refreshTabs()
            status.text = "Drawing جدید آماده است."
            return true
        }
        status.text = "برای اجرای ابزار، یک Drawing معتبر لازم است."
        return false
    }

    private fun showDimensionTools() {
        if (!ensureActiveDrawing()) return
        pauseLiveAutoLine()
        val options = arrayOf("Aligned — اندازه‌گذاری طول", "Ordinate — مختصات نقطه", "اندازه‌گذاری مساحت")
        AlertDialog.Builder(this).setTitle("Dimension").setItems(options) { _, which ->
            when (which) {
                0 -> canvas.activateAlignedDimensionTool()
                1 -> canvas.activateOrdinateTool()
                2 -> canvas.activateMeasureTool(NativeBridge.MEASURE_AREA)
            }
        }.show()
    }

    private fun showMeasureTools() {
        if (!ensureActiveDrawing()) return
        pauseLiveAutoLine()
        val options = arrayOf("فاصله", "مساحت", "زاویه", "مختصات نقطه")
        AlertDialog.Builder(this).setTitle("Measure").setItems(options) { _, which ->
            when (which) {
                0 -> canvas.activateMeasureTool(NativeBridge.MEASURE_DISTANCE)
                1 -> canvas.activateMeasureTool(NativeBridge.MEASURE_AREA)
                2 -> canvas.activateMeasureTool(NativeBridge.MEASURE_ANGLE)
                3 -> canvas.activateOrdinateTool()
            }
        }.show()
    }

    private fun showEditTools() {
        if (!ensureActiveDrawing()) return
        pauseLiveAutoLine()
        val options = arrayOf("انتخاب عارضه و ویرایش مشخصات", "حذف عارضه انتخاب‌شده", "Undo", "Redo")
        AlertDialog.Builder(this).setTitle("Edit").setItems(options) { _, which ->
            when (which) {
                0 -> canvas.beginNativePickMode()
                1 -> status.text = canvas.deleteNativeSelection()
                2 -> canvas.undoNative(false)
                3 -> canvas.undoNative(true)
            }
        }.show()
    }

    private fun showNativeSelectionEditor(raw: String) {
        val properties = try {
            if (raw.trim().startsWith("{")) JSONObject(raw) else null
        } catch (_: Exception) { null }
        if (properties == null || properties.length() == 0) {
            AlertDialog.Builder(this).setTitle("مشخصات عارضه انتخاب‌شده")
                .setMessage(raw.take(5000))
                .setPositiveButton("ویرایش دستی") { _, _ -> showManualNativePropertyEditor() }
                .setNeutralButton("حذف عارضه") { _, _ -> status.text = canvas.deleteNativeSelection() }
                .setNegativeButton("بستن", null).show()
            return
        }
        val keys = mutableListOf<String>()
        val iterator = properties.keys()
        while (iterator.hasNext()) keys.add(iterator.next())
        val labels = keys.map { key -> "${key}  =  ${properties.opt(key)}" }.toTypedArray()
        AlertDialog.Builder(this).setTitle("مشخصات عارضه · انتخاب ویژگی")
            .setItems(labels) { _, index ->
                val key = keys[index]
                val input = EditText(this).apply {
                    setSingleLine(true)
                    setText(properties.optString(key))
                    setSelection(text.length)
                }
                AlertDialog.Builder(this).setTitle("ویرایش ${key}").setView(input)
                    .setNegativeButton("انصراف", null)
                    .setNeutralButton("حذف عارضه") { _, _ -> status.text = canvas.deleteNativeSelection() }
                    .setPositiveButton("اعمال") { _, _ ->
                        val accepted = canvas.setNativeSelectionProperty(key, input.text.toString())
                        status.text = if (accepted) canvas.applyNativeSelectionEdits()
                            else "موتور uCAD این ویژگی یا مقدار را نپذیرفت."
                        canvas.refreshNativeFrame()
                    }.show()
            }.setNegativeButton("ویرایش دستی") { _, _ -> showManualNativePropertyEditor() }
            .show()
    }

    private fun showManualNativePropertyEditor() {
        val keyInput = EditText(this).apply { hint = "نام دقیق ویژگی در موتور uCAD"; setSingleLine(true) }
        val valueInput = EditText(this).apply { hint = "مقدار جدید"; setSingleLine(true) }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(4))
            addView(keyInput, LinearLayout.LayoutParams(-1, dp(52)))
            addView(valueInput, LinearLayout.LayoutParams(-1, dp(52)))
        }
        AlertDialog.Builder(this).setTitle("ویرایش ویژگی native").setView(panel)
            .setNegativeButton("انصراف", null)
            .setPositiveButton("اعمال") { _, _ ->
                val key = keyInput.text.toString().trim()
                val value = valueInput.text.toString()
                val accepted = canvas.setNativeSelectionProperty(key, value)
                status.text = if (accepted) canvas.applyNativeSelectionEdits()
                    else "ویرایش انجام نشد؛ نام ویژگی را بررسی کن."
                canvas.refreshNativeFrame()
            }.show()
    }

    private fun showTextAnnotationDialog() {
        val textInput = EditText(this).apply {
            hint = "متن یادداشت"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 2
        }
        val defaultHeight = canvas.nativeDrawTextHeight()
        val heightInput = EditText(this).apply {
            hint = "ارتفاع متن"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL or
                android.text.InputType.TYPE_NUMBER_FLAG_SIGNED
            setText(defaultHeight.toString())
            setSingleLine(true)
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(4))
            addView(textInput, LinearLayout.LayoutParams(-1, dp(82)))
            addView(heightInput, LinearLayout.LayoutParams(-1, dp(52)))
        }
        AlertDialog.Builder(this).setTitle("درج متن روی نقشه").setView(panel)
            .setNegativeButton("انصراف", null)
            .setPositiveButton("انتخاب محل درج") { _, _ ->
                val value = textInput.text.toString().trim()
                val height = heightInput.text.toString().toDoubleOrNull() ?: defaultHeight
                if (value.isBlank()) status.text = "متن یادداشت خالی است."
                else if (height <= 0.0) status.text = "ارتفاع متن باید بزرگ‌تر از صفر باشد."
                else canvas.activateTextPlacement(value, height)
            }.show()
    }

    private fun showDrawTools() {
        if (!ensureActiveDrawing()) return
        pauseLiveAutoLine()
        val options = arrayOf("LINE", "POLYLINE", "POINT", "CIRCLE", "RECTANGLE", "TEXT", "ARROW", "CLOUD", "PEN", "HATCH")
        val tools = intArrayOf(NativeBridge.DRAW_LINE, NativeBridge.DRAW_POLYLINE,
            NativeBridge.DRAW_POINT, NativeBridge.DRAW_CIRCLE, NativeBridge.DRAW_RECT,
            NativeBridge.DRAW_TEXT, NativeBridge.DRAW_ARROW, NativeBridge.DRAW_CLOUD,
            NativeBridge.DRAW_PEN, NativeBridge.DRAW_HATCH)
        AlertDialog.Builder(this).setTitle("Draw").setItems(options) { _, which ->
            if (tools[which] == NativeBridge.DRAW_TEXT) showTextAnnotationDialog()
            else canvas.activateDrawTool(tools[which])
        }.show()
    }

    private fun showAnnotationTools() {
        if (!ensureActiveDrawing()) return
        pauseLiveAutoLine()
        val options = arrayOf("متن (TEXT)", "فلش (ARROW)", "ابر اصلاحات (CLOUD)", "نقطه (POINT)")
        val tools = intArrayOf(NativeBridge.DRAW_TEXT, NativeBridge.DRAW_ARROW,
            NativeBridge.DRAW_CLOUD, NativeBridge.DRAW_POINT)
        AlertDialog.Builder(this).setTitle("Annotation").setItems(options) { _, which ->
            if (tools[which] == NativeBridge.DRAW_TEXT) showTextAnnotationDialog()
            else canvas.activateDrawTool(tools[which])
        }.show()
    }

    private fun showTotalStationOptions() {
        val drivers = try { UsbSerialProber.getDefaultProber().findAllDrivers(usbManager) }
        catch (error: Throwable) {
            status.text = "خواندن دستگاه‌های USB ناموفق بود: ${error.message}"
            return
        }
        if (drivers.isEmpty()) {
            updateConnectionLamp(false)
            AlertDialog.Builder(this).setTitle("Total Station")
                .setMessage("هیچ مبدل USB-Serial شناسایی نشد. کابل OTG و اتصال RS232/USB دستگاه را بررسی کن.")
                .setPositiveButton("تلاش دوباره") { _, _ -> showTotalStationOptions() }
                .setNegativeButton("بستن", null).show()
            return
        }
        val labels = drivers.map { driver ->
            val d = driver.device
            "USB ${d.vendorId.toString(16).uppercase().padStart(4, '0')}:${d.productId.toString(16).uppercase().padStart(4, '0')} · ${driver.javaClass.simpleName}"
        }.toTypedArray()
        AlertDialog.Builder(this).setTitle("انتخاب توتال‌استیشن / مبدل")
            .setItems(labels) { _, index ->
                val device = drivers[index].device
                val baudRates = arrayOf("9600 baud · 8-N-1", "19200 baud · 8-N-1")
                AlertDialog.Builder(this).setTitle("نرخ ارتباط سریال")
                    .setItems(baudRates) { _, baudIndex ->
                        requestUsbConnection(device, if (baudIndex == 1) 19200 else 9600)
                    }.show()
            }.setNegativeButton("قطع ارتباط") { _, _ ->
                stopService(Intent(this, UsbSerialService::class.java))
                if (liveAutoLineEnabled) canvas.finishNativeDraw()
                liveAutoLineEnabled = false
                liveAutoLineSuppressed = false
                updateConnectionLamp(false)
                status.text = "درخواست قطع ارتباط توتال‌استیشن ارسال شد."
            }.show()
    }

    private fun requestUsbConnection(device: android.hardware.usb.UsbDevice, baudRate: Int) {
        pendingUsbDevice = device
        pendingUsbBaud = baudRate
        liveAutoLineSuppressed = false
        if (usbManager.hasPermission(device)) {
            startUsbSerialService(device, baudRate)
            return
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        val permissionIntent = PendingIntent.getBroadcast(
            this, 7303, Intent(usbPermissionAction).setPackage(packageName), flags
        )
        updateConnectionLamp(false)
        status.text = "در انتظار مجوز USB برای توتال‌استیشن…"
        usbManager.requestPermission(device, permissionIntent)
    }

    private fun startUsbSerialService(device: android.hardware.usb.UsbDevice, baudRate: Int) {
        val intent = Intent(this, UsbSerialService::class.java).apply {
            action = UsbSerialService.ACTION_START
            putExtra(UsbSerialService.EXTRA_DEVICE, device)
            putExtra(UsbSerialService.EXTRA_BAUD_RATE, baudRate)
        }
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        updateConnectionLamp(false)
        status.text = "فرمان اتصال ارسال شد؛ در انتظار تأیید سرویس سریال…"
    }

    private fun registerUsbBroadcasts() {
        if (usbReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(usbPermissionAction)
            addAction(UsbSerialService.ACTION_STATE)
            addAction(UsbSerialService.ACTION_DATA)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    usbPermissionAction -> {
                        val granted = intent.getBooleanExtra(android.hardware.usb.UsbManager.EXTRA_PERMISSION_GRANTED, false)
                        val device = pendingUsbDevice
                        if (granted && device != null) startUsbSerialService(device, pendingUsbBaud)
                        else {
                            updateConnectionLamp(false)
                            status.text = "مجوز دسترسی USB داده نشد."
                        }
                    }
                    UsbSerialService.ACTION_STATE -> {
                        val message = intent.getStringExtra(UsbSerialService.EXTRA_MESSAGE).orEmpty()
                        status.text = message
                        val connected = message.contains("اتصال پایدار برقرار است") ||
                            message.contains("دادهٔ سریال دریافت شد") || message.contains("USB متصل است")
                        updateConnectionLamp(connected)
                        if (connected) ensureLiveSurveyPolyline()
                        else {
                            if (liveAutoLineEnabled) canvas.finishNativeDraw()
                            liveAutoLineEnabled = false
                            liveAutoLineSuppressed = false
                        }
                    }
                    UsbSerialService.ACTION_DATA -> {
                        val chunk = intent.getStringExtra(UsbSerialService.EXTRA_DATA).orEmpty()
                        if (chunk.isNotEmpty()) {
                            updateConnectionLamp(true)
                            ensureLiveSurveyPolyline()
                            consumeLiveGsi(chunk)
                        }
                    }
                }
            }
        }
        registerReceiver(receiver, filter)
        usbBroadcastReceiver = receiver
        usbReceiverRegistered = true
    }

    private fun pauseLiveAutoLine() {
        if (liveAutoLineEnabled) canvas.finishNativeDraw()
        liveAutoLineEnabled = false
        liveAutoLineSuppressed = true
    }

    private fun ensureLiveSurveyPolyline() {
        if (liveAutoLineEnabled || liveAutoLineSuppressed) return
        if (!canvas.isDrawingLoaded()) createDrawingTab()
        if (canvas.isDrawingLoaded()) {
            liveAutoLineEnabled = canvas.activateDrawTool(NativeBridge.DRAW_POLYLINE)
        }
    }

    private fun updateConnectionLamp(connected: Boolean) {
        if (!::connectionLamp.isInitialized) return
        connectionLamp.visibility = View.VISIBLE
        connectionDismiss.visibility = View.VISIBLE
        lampAnimator?.cancel()
        if (connected) {
            connectionLamp.setTextColor(Color.rgb(45, 220, 105))
            connectionLamp.alpha = 1f
        } else {
            connectionLamp.setTextColor(Color.RED)
            lampAnimator = ObjectAnimator.ofFloat(connectionLamp, "alpha", 1f, 0.18f).apply {
                duration = 550
                repeatMode = ObjectAnimator.REVERSE
                repeatCount = ObjectAnimator.INFINITE
                interpolator = LinearInterpolator()
                start()
            }
        }
    }

    private fun hideConnectionLamp() {
        lampAnimator?.cancel()
        lampAnimator = null
        connectionLamp.visibility = View.GONE
        connectionDismiss.visibility = View.GONE
    }

    private fun consumeLiveGsi(chunk: String) {
        liveGsiBuffer.append(chunk)
        while (true) {
            if (liveGsiRecord.contains("*11") && liveGsiBuffer.startsWith("*11")) {
                parseLiveRecordIfComplete()
                if (liveGsiRecord.isNotEmpty()) liveGsiRecord.setLength(0)
            }
            val nextPoint = liveGsiBuffer.indexOf("*11", 3)
            if (nextPoint > 0) {
                liveGsiRecord.append(liveGsiBuffer.substring(0, nextPoint))
                liveGsiBuffer.delete(0, nextPoint)
                parseLiveRecordIfComplete()
                // If the previous point was incomplete, never merge its words
                // with the next point's identifier and coordinates.
                if (liveGsiRecord.isNotEmpty()) liveGsiRecord.setLength(0)
                continue
            }
            val cr = liveGsiBuffer.indexOf("\r")
            val lf = liveGsiBuffer.indexOf("\n")
            val end = when {
                cr < 0 -> lf
                lf < 0 -> cr
                else -> minOf(cr, lf)
            }
            if (end >= 0) {
                liveGsiRecord.append(' ').append(liveGsiBuffer.substring(0, end))
                val delimiter = liveGsiBuffer[end]
                liveGsiBuffer.delete(0, end + 1)
                if (delimiter == '\r' && liveGsiBuffer.startsWith("\n")) liveGsiBuffer.deleteCharAt(0)
                parseLiveRecordIfComplete()
                continue
            }
            break
        }
        if (liveGsiBuffer.length > 12000 || liveGsiRecord.length > 12000) {
            liveGsiBuffer.setLength(0)
            liveGsiRecord.setLength(0)
            status.text = "بستهٔ دادهٔ سریال بیش از حد طولانی بود؛ بافر ناقص پاک شد."
            return
        }
        if (liveGsiBuffer.isNotEmpty()) {
            liveGsiRecord.append(liveGsiBuffer)
            liveGsiBuffer.setLength(0)
            parseLiveRecordIfComplete()
        }
    }

    private fun parseLiveRecordIfComplete() {
        val raw = liveGsiRecord.toString().trim()
        if (raw.isEmpty()) return
        val point = GsiDataParser.parseRecord(raw)
        if (point != null) {
            liveGsiPoints.add(point)
            liveGsiRecord.setLength(0)
            if (!liveImportScheduled) {
                liveImportScheduled = true
                mainHandler.postDelayed({
                    liveImportScheduled = false
                    flushLiveGsiPoints()
                }, 350)
            }
        }
    }

    private fun flushLiveGsiPoints() {
        if (liveGsiPoints.isEmpty()) return
        if (!canvas.isDrawingLoaded()) createDrawingTab()
        if (!canvas.isDrawingLoaded()) {
            status.text = "نقشهٔ native آماده نیست؛ نقاط دریافت‌شده در صف باقی ماندند."
            liveImportScheduled = false
            return
        }
        val batch = liveGsiPoints.toList()
        liveGsiPoints.clear()
        val features = JSONArray()
        batch.forEach { point ->
            val properties = JSONObject().put("id", point.id).put("description", point.description)
                .put("elevation", point.elevation)
            val geometry = JSONObject().put("type", "Point")
                .put("coordinates", JSONArray().put(point.easting).put(point.northing).put(point.elevation))
            features.put(JSONObject().put("type", "Feature").put("properties", properties).put("geometry", geometry))
        }
        val collection = JSONObject().put("type", "FeatureCollection").put("features", features).toString()
        val result = canvas.importSurveyGeoJson(collection, "GSI Points")
        val importFailed = result.contains("ناموفق") || result.contains("خطا") ||
            result.contains("failed", true) || result.contains("error", true)
        if (importFailed) {
            liveGsiPoints.addAll(0, batch)
            status.text = result
        } else {
            livePointCount += batch.size
            if (liveAutoLineEnabled) {
                if (!canvas.isNativePolylineToolActive()) {
                    liveAutoLineEnabled = canvas.activateDrawTool(NativeBridge.DRAW_POLYLINE)
                }
                if (liveAutoLineEnabled) {
                    batch.forEach { point ->
                        val lineResult = canvas.appendNativeSurveyVertex(point.easting, point.northing)
                        if (lineResult.contains("ناموفق") || lineResult.contains("فعال نیست")) {
                            status.text = lineResult
                            liveAutoLineEnabled = false
                            liveAutoLineSuppressed = true
                        }
                    }
                }
            }
            status.text = if (result.isBlank())
                "${batch.size} نقطه زنده وارد نقشه شد | مجموع برداشت زنده: $livePointCount"
                else result
        }
        if (liveGsiPoints.isNotEmpty() && !liveImportScheduled && !importFailed) {
            liveImportScheduled = true
            mainHandler.postDelayed({ liveImportScheduled = false; flushLiveGsiPoints() }, 350)
        }
    }

    private fun importGsiFile(uri: Uri, displayName: String) {
        status.text = "در حال پردازش فایل GSI: $displayName"
        Thread {
            try {
                val source = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    ?: throw IllegalStateException("فایل قابل خواندن نیست.")
                val points = GsiDataParser.parseFile(source)
                val features = JSONArray()
                points.forEach { point ->
                    val properties = JSONObject().put("id", point.id).put("description", point.description)
                        .put("elevation", point.elevation)
                    val geometry = JSONObject().put("type", "Point")
                        .put("coordinates", JSONArray().put(point.easting).put(point.northing).put(point.elevation))
                    features.put(JSONObject().put("type", "Feature").put("properties", properties).put("geometry", geometry))
                }
                val geoJson = JSONObject().put("type", "FeatureCollection").put("features", features).toString()
                runOnUiThread {
                    if (points.isEmpty()) {
                        status.text = "هیچ رکورد معتبر GSI با شناسه و مختصات 81/82/83 پیدا نشد."
                        return@runOnUiThread
                    }
                    if (!canvas.isDrawingLoaded()) createDrawingTab()
                    if (!canvas.isDrawingLoaded()) {
                        status.text = "ساخت Drawing برای ورود GSI ناموفق بود."
                        return@runOnUiThread
                    }
                    val result = canvas.importSurveyGeoJson(geoJson, "GSI Points")
                    status.text = if (result.isBlank()) "${points.size} نقطه از $displayName وارد شد." else result
                }
            } catch (error: Throwable) {
                runOnUiThread { status.text = "ورود GSI ناموفق بود: ${error.message ?: error.javaClass.simpleName}" }
            }
        }.start()
    }

    private fun createCanvas(): NativeCadCanvasView {
        // The view reports its initial "engine ready" status from inside its
        // constructor, before the Kotlin variable can receive the instance.
        var created: NativeCadCanvasView? = null
        val listener = object : NativeCadCanvasView.Listener {
            override fun onStatus(message: String) {
                val source = created
                if (source != null) onCanvasStatus(source, message)
                else if (::status.isInitialized) status.text = message
            }
        }
        created = NativeCadCanvasView(this, listener)
        return created!!
    }

    private fun showCanvas(target: NativeCadCanvasView) {
        if (!::mapFrame.isInitialized) return
        if (target.parent is ViewGroup) {
            (target.parent as ViewGroup).removeView(target)
        }
        mapFrame.removeAllViews()
        canvas = target
        mapFrame.addView(target, FrameLayout.LayoutParams(-1, -1))
    }

    private fun createDrawingTab() {
        val base = "New Drawing"
        var name = base
        var suffix = 2
        while (drawings.any { it.name.equals(name, true) }) {
            name = base + " " + suffix
            suffix++
        }
        val previous = canvas
        val previousIsTab = drawings.any { it.canvas === previous }
        val next = createCanvas()
        showCanvas(next)
        if (next.createNativeDrawing(name)) {
            val tab = DrawingTab(UUID.randomUUID().toString(), name, next)
            drawings.add(tab)
            activeTabId = tab.id
            if (!previousIsTab) previous.releaseEngine()
            refreshTabs()
            status.text = "Drawing «" + name + "» ساخته شد."
        } else {
            showCanvas(previous)
            next.releaseEngine()
        }
    }

    private fun switchTo(tab: DrawingTab) {
        if (tab.id == activeTabId) return
        showCanvas(tab.canvas)
        activeTabId = tab.id
        refreshTabs()
        status.text = "Drawing «${tab.name}» از حافظه فعال شد."
        tab.canvas.refreshNativeFrame()
    }

    private fun refreshTabs() {
        if (!::tabsStrip.isInitialized) return
        tabsStrip.removeAllViews()
        newDrawingButton.text = "+"
        newDrawingButton.contentDescription = "New Drawing"
        tabsStrip.addView(newDrawingButton, LinearLayout.LayoutParams(dp(42), dp(38)).apply { marginEnd = dp(6) })
        drawings.forEach { tab ->
            val selected = tab.id == activeTabId
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(
                    if (selected) Color.rgb(0, 105, 132) else Color.rgb(25, 40, 56),
                    if (selected) Color.rgb(60, 190, 204) else Color.rgb(48, 70, 90)
                )
            }
            val label = TextView(this).apply {
                text = tab.name
                textSize = 12f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setPadding(dp(9), 0, dp(4), 0)
                setOnClickListener { switchTo(tab) }
            }
            chip.addView(label, LinearLayout.LayoutParams(dp(110), dp(38)))
            val close = TextView(this).apply {
                text = "×"
                textSize = 18f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setOnClickListener { closeDrawingTab(tab) }
            }
            chip.addView(close, LinearLayout.LayoutParams(dp(27), dp(38)))
            tabsStrip.addView(chip, LinearLayout.LayoutParams(-2, dp(38)).apply { marginEnd = dp(6) })
        }
    }

    private fun exportDrawing() {
        if (!canvas.isDrawingLoaded()) { status.text = "ابتدا یک Drawing باز کن."; return }
        val choices = arrayOf("DWG", "DXF")
        AlertDialog.Builder(this).setTitle("Export Data").setItems(choices) { _, which ->
            val dwg = which == 0
            val ext = if (dwg) "dwg" else "dxf"
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = if (dwg) "application/acad" else "application/dxf"
                val currentName = drawings.firstOrNull { it.id == activeTabId }?.name ?: "drawing"
            val baseName = currentName.substringBeforeLast('.', currentName).ifBlank { "drawing" }
            putExtra(Intent.EXTRA_TITLE, baseName + "." + ext)
            }
            startActivityForResult(intent, if (dwg) REQUEST_EXPORT_DWG else REQUEST_EXPORT_DXF)
        }.show()
    }

    private fun closeDrawingTab(tab: DrawingTab) {
        val index = drawings.indexOf(tab)
        if (index < 0) return
        val active = tab.id == activeTabId
        drawings.removeAt(index)
        if (active) {
            if (drawings.isNotEmpty()) {
                val next = drawings.getOrNull((index - 1).coerceAtLeast(0)) ?: drawings.first()
                showCanvas(next.canvas)
                activeTabId = next.id
            } else {
                val replacement = createCanvas()
                showCanvas(replacement)
                if (replacement.createNativeDrawing("New Drawing")) {
                    val newTab = DrawingTab(UUID.randomUUID().toString(), "New Drawing", replacement)
                    drawings.add(newTab)
                    activeTabId = newTab.id
                } else {
                    replacement.releaseEngine()
                    activeTabId = null
                }
            }
        }
        // Detach the old surface before destroying its native handle.
        tab.canvas.releaseEngine()
        refreshTabs()
        status.text = if (drawings.isEmpty()) "بستن Drawing انجام شد؛ ساخت نقشهٔ جایگزین ناموفق بود."
            else "Drawing بسته شد."
    }

    private fun showLayerProperties() {
        if (!canvas.isDrawingLoaded()) { status.text = "ابتدا یک Drawing باز کن."; return }
        val raw = canvas.getNativeLayers()
        if (raw.isNullOrBlank()) { status.text = "موتور uCAD فهرست لایه‌ها را برنگرداند."; return }
        val parsed = parseLayers(raw)
        if (parsed.isEmpty()) { AlertDialog.Builder(this).setTitle("لایه‌بندی").setMessage(raw.take(3500)).setPositiveButton("بستن",null).show(); return }
        val sheet = android.app.Dialog(this)
        val panel = LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setBackgroundColor(Color.rgb(35,35,37)); setPadding(dp(12),dp(8),dp(12),dp(8)) }
        val handle = View(this).apply { background=rounded(Color.rgb(105,105,108),Color.TRANSPARENT) }
        panel.addView(handle,LinearLayout.LayoutParams(dp(42),dp(4)).apply { gravity=Gravity.CENTER; bottomMargin=dp(12) })
        val heading = LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER_VERTICAL }
        val title = TextView(this).apply { text="لایه‌بندی"; textSize=17f; typeface=Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE) }
        heading.addView(title,LinearLayout.LayoutParams(0,dp(42),1f))
        heading.addView(TextView(this).apply { text=parsed.size.toString()+" LAYERS"; textSize=11f; setTextColor(Color.rgb(160,180,185)) })
        panel.addView(heading)
        val list = LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }
        parsed.forEach { layer ->
            var lockedNow = layer.locked
            var visibleNow = layer.visible
            val row=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER_VERTICAL; setPadding(dp(8),dp(2),dp(4),dp(2)); background=android.graphics.drawable.ColorDrawable(Color.rgb(43,43,45)) }
            val name=TextView(this).apply {
                text=layer.name+(if(layer.current) "  •" else ""); textSize=15f; maxLines=1; ellipsize=android.text.TextUtils.TruncateAt.END
                setTextColor(if(layer.current) Color.rgb(100,220,220) else Color.WHITE); gravity=Gravity.CENTER_VERTICAL; setPadding(dp(8),0,dp(4),0)
                setOnClickListener { val ok=canvas.setNativeCurrentLayer(layer.name); status.text=if(ok) "لایه جاری: "+layer.name else "انتخاب لایه ناموفق بود."; if(ok){sheet.dismiss();showLayerProperties()} }
            }
            row.addView(name,LinearLayout.LayoutParams(0,dp(54),1f))
            val lock=TextView(this).apply {
                text=if(lockedNow) "🔒" else "🔓"; textSize=19f; gravity=Gravity.CENTER
                setOnClickListener { val ok=canvas.toggleNativeLayerLocked(layer.name); if(ok){lockedNow=!lockedNow;text=if(lockedNow) "🔒" else "🔓";status.text=if(lockedNow) "لایه «"+layer.name+"» قفل شد." else "قفل لایه «"+layer.name+"» باز شد."} else status.text="تغییر قفل لایه انجام نشد." }
            }
            row.addView(lock,LinearLayout.LayoutParams(dp(46),dp(50)))
            val bulb=TextView(this).apply {
                text=if(visibleNow) "💡" else "◌"; textSize=21f; gravity=Gravity.CENTER; alpha=if(visibleNow) 1f else .48f
                setOnClickListener { val next=!visibleNow; val ok=canvas.setNativeLayerVisibility(layer.name,next); if(ok){visibleNow=next;text=if(next) "💡" else "◌";alpha=if(next) 1f else .48f} }
            }
            row.addView(bulb,LinearLayout.LayoutParams(dp(46),dp(50)))
            val more=TextView(this).apply { text="▱"; textSize=25f; gravity=Gravity.CENTER; setTextColor(Color.rgb(175,180,185)); setOnClickListener { showLayerActions(layer.name) } }
            row.addView(more,LinearLayout.LayoutParams(dp(42),dp(50)))
            row.addView(View(this).apply { setBackgroundColor(layerColor(layer.colorIndex)) },LinearLayout.LayoutParams(dp(7),dp(50)))
            list.addView(row,LinearLayout.LayoutParams(-1,dp(55)))
            list.addView(View(this).apply { setBackgroundColor(Color.rgb(78,78,80)) },LinearLayout.LayoutParams(-1,dp(1)))
        }
        panel.addView(ScrollView(this).apply { addView(list) },LinearLayout.LayoutParams(-1,0,1f))
        val bottom=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER }
        bottom.addView(actionButton("＋ افزودن لایه",Color.rgb(65,75,78)){sheet.dismiss();addLayerDialog()},LinearLayout.LayoutParams(0,dp(44),1f).apply{marginEnd=dp(5)})
        bottom.addView(actionButton("نمایش همه",Color.rgb(45,105,110)){if(canvas.showAllNativeLayers()){sheet.dismiss();showLayerProperties()}},LinearLayout.LayoutParams(0,dp(44),1f))
        panel.addView(bottom,LinearLayout.LayoutParams(-1,dp(52)))
        sheet.setContentView(panel); sheet.show()
        sheet.window?.apply { setBackgroundDrawableResource(android.R.color.transparent); setLayout(-1,(resources.displayMetrics.heightPixels*.76f).toInt()); setGravity(Gravity.BOTTOM); addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND); attributes=attributes.apply{dimAmount=.45f} }
    }

    private fun layerColor(aci:Int):Int=when(aci){1->Color.RED;2->Color.YELLOW;3->Color.GREEN;4->Color.CYAN;5->Color.BLUE;6->Color.MAGENTA;7->Color.WHITE;30->Color.rgb(255,127,0);else->Color.rgb(110,150,190)}

    private data class LayerRow(
        val name: String,
        val visible: Boolean,
        val current: Boolean,
        val frozen: Boolean = false,
        val locked: Boolean = false,
        val id: String = "",
        val colorIndex: Int = -1
    )

    /**
     * The pinned uCAD serializeLayers() format is:
     * name US flags US layerId US ACI RS (US=0x1f, RS=0x1e).
     * JSON/newline fallbacks are retained for alternate engine builds.
     */
    private fun parseLayers(raw: String): List<LayerRow> {
        val result = mutableListOf<LayerRow>()
        val text = raw.trim()
        if (text.isEmpty()) return emptyList()

        if (text.any { it == '\u001e' } || text.any { it == '\u001f' }) {
            text.split('\u001e').forEach { record ->
                if (record.isBlank()) return@forEach
                val fields = record.split('\u001f')
                val name = fields.getOrNull(0)?.trim().orEmpty()
                if (name.isEmpty()) return@forEach
                val flags = fields.getOrNull(1).orEmpty()
                result.add(
                    LayerRow(
                        name = name,
                        visible = flags.contains('o'),
                        current = flags.contains('c'),
                        frozen = flags.contains('f'),
                        locked = flags.contains('l'),
                        id = fields.getOrNull(2)?.trim().orEmpty(),
                        colorIndex = fields.getOrNull(3)?.trim()?.toIntOrNull() ?: -1
                    )
                )
            }
        }

        if (result.isEmpty()) {
            try {
                val array = when {
                    text.startsWith("[") -> JSONArray(text)
                    text.startsWith("{") -> {
                        val obj = JSONObject(text)
                        obj.optJSONArray("layers") ?: obj.optJSONArray("items")
                    }
                    else -> null
                }
                if (array != null) {
                    for (i in 0 until array.length()) {
                        val item = array.opt(i)
                        if (item is JSONObject) {
                            val name = item.optString("name", item.optString("layer", item.optString("Name", "")))
                            if (name.isNotBlank()) result.add(
                                LayerRow(
                                    name = name,
                                    visible = item.optBoolean("visible", item.optBoolean("on", item.optBoolean("isOn", true))),
                                    current = item.optBoolean("current", item.optBoolean("isCurrent", false)),
                                    frozen = item.optBoolean("frozen", false),
                                    locked = item.optBoolean("locked", false),
                                    id = item.optString("id", ""),
                                    colorIndex = item.optInt("color", item.optInt("aci", -1))
                                )
                            )
                        } else if (item is String && item.isNotBlank()) {
                            result.add(LayerRow(item, true, false))
                        }
                    }
                }
            } catch (_: Exception) { }
        }

        if (result.isEmpty() && !text.startsWith("{") && !text.startsWith("[")) {
            text.lines().map { it.trim() }.filter { it.isNotEmpty() }.forEach {
                result.add(LayerRow(it, true, false))
            }
        }

        return result.distinctBy { it.name }.sortedWith(
            compareByDescending<LayerRow> { it.current }
                .thenBy { if (it.name.equals("0", ignoreCase = true)) 0 else 1 }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
        )
    }

    private fun showLayerActions(name: String) {
        val actions = arrayOf("انتخاب به‌عنوان لایه جاری", "تغییر نام", "تغییر رنگ", "ضخامت خط", "ایزوله‌کردن", "حذف لایه")
        AlertDialog.Builder(this).setTitle(name).setItems(actions) { _, which ->
            when (which) {
                0 -> status.text = if (canvas.setNativeCurrentLayer(name)) "لایه جاری: $name" else "انتخاب لایه انجام نشد."
                1 -> renameLayerDialog(name)
                2 -> colorLayerDialog(name)
                3 -> lineweightLayerDialog(name)
                4 -> status.text = if (canvas.isolateNativeLayer(name)) "لایه «$name» ایزوله شد." else "ایزوله‌کردن لایه ناموفق بود."
                5 -> AlertDialog.Builder(this).setTitle("حذف لایه")
                    .setMessage("لایه «$name» حذف شود؟")
                    .setNegativeButton("انصراف", null)
                    .setPositiveButton("حذف") { _, _ ->
                        status.text = canvas.deleteNativeLayer(name)
                    }.show()
            }
        }.show()
    }

    private fun renameLayerDialog(oldName: String) {
        val input = EditText(this).apply { setText(oldName); setSingleLine(true) }
        AlertDialog.Builder(this).setTitle("تغییر نام لایه").setView(input)
            .setNegativeButton("انصراف", null)
            .setPositiveButton("ثبت") { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isNotEmpty()) status.text = canvas.renameNativeLayer(oldName, newName)
            }.show()
    }

    private fun colorLayerDialog(name: String) {
        val input = EditText(this).apply {
            hint = "ACI 1 تا 255"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText("7")
        }
        AlertDialog.Builder(this).setTitle("رنگ لایه · ACI").setView(input)
            .setNegativeButton("انصراف", null)
            .setPositiveButton("اعمال") { _, _ ->
                val aci = input.text.toString().toIntOrNull() ?: -1
                status.text = if (canvas.setNativeLayerColor(name, aci)) "رنگ لایه تغییر کرد." else "رنگ معتبر نیست یا موتور نپذیرفت."
            }.show()
    }

    private fun lineweightLayerDialog(name: String) {
        val input = EditText(this).apply {
            hint = "مقدار ضخامت (0 تا 211)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText("25")
        }
        AlertDialog.Builder(this).setTitle("ضخامت خط لایه").setView(input)
            .setNegativeButton("انصراف", null)
            .setPositiveButton("اعمال") { _, _ ->
                val value = input.text.toString().toIntOrNull() ?: -1
                status.text = if (canvas.setNativeLayerLineweight(name, value)) "ضخامت خط تغییر کرد." else "مقدار نامعتبر یا عملیات ناموفق بود."
            }.show()
    }

    private fun addLayerDialog() {
        val input = EditText(this).apply { hint = "نام لایه جدید"; setSingleLine(true) }
        AlertDialog.Builder(this).setTitle("افزودن لایه").setView(input)
            .setNegativeButton("انصراف", null)
            .setPositiveButton("افزودن") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) status.text = canvas.addNativeLayer(name, 7)
            }.show()
    }

    private fun chooseDrawingFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf(
                "application/acad", "application/dxf", "application/octet-stream",
                "application/x-dwg", "image/vnd.dwg", "application/gsi", "text/plain", "text/*"
            ))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startActivityForResult(intent, REQUEST_OPEN_DRAWING)
    }

    @Deprecated("Deprecated by Android; retained for compatibility with the current minSdk and project setup.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        if (requestCode == REQUEST_EXPORT_DWG || requestCode == REQUEST_EXPORT_DXF) {
            val name = queryDisplayName(uri) ?: "drawing"
            canvas.saveNativeDrawing(uri, name, requestCode == REQUEST_EXPORT_DWG) { success, message ->
                status.text = if (success) message else "خروجی ذخیره نشد: $message"
            }
            return
        }
        if (requestCode != REQUEST_OPEN_DRAWING) return
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) { }
        val displayName = queryDisplayName(uri) ?: "drawing"
        val extension = displayName.substringAfterLast('.', "").lowercase()
        if (extension == "gsi" || extension == "asc" || extension == "txt") {
            importGsiFile(uri, displayName)
            return
        }
        val previous = canvas
        val previousIsTab = drawings.any { it.canvas === previous }
        val next = createCanvas()
        pendingTabName = displayName
        showCanvas(next)
        if (!previousIsTab) previous.releaseEngine()
        status.text = "در حال بازکردن $displayName در موتور native uCAD…"
        next.openDrawing(uri, displayName)
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (_: Exception) { null }
    }

    private fun localizeNativePrompt(message: String): String {
        val prompts = linkedMapOf(
            "m.draw_line_start" to "نقطه شروع خط را انتخاب کن.",
            "m.draw_line_end" to "نقطه پایان خط را انتخاب کن.",
            "m.draw_poly_first" to "نقطه اول چندخطی را انتخاب کن.",
            "m.draw_poly_more" to "نقطه بعدی چندخطی را انتخاب کن؛ برای پایان Finish را بزن.",
            "m.draw_tentative" to "پیش‌نمایش عارضه در حال تغییر است.",
            "m.draw_circle_center" to "مرکز دایره را انتخاب کن.",
            "m.draw_circle_edge" to "شعاع دایره را با نقطه دوم مشخص کن.",
            "m.draw_rect_first" to "گوشه اول مستطیل را انتخاب کن.",
            "m.draw_rect_second" to "گوشه مقابل مستطیل را انتخاب کن.",
            "m.draw_point_place" to "محل درج نقطه را انتخاب کن.",
            "m.draw_text_place" to "محل درج متن را انتخاب کن.",
            "m.draw_hatch_place" to "مرز بسته یا ناحیه هاشور را انتخاب کن.",
            "m.draw_layer" to "لایه را انتخاب کن.",
            "m.draw_layer_hidden" to "لایه انتخاب‌شده خاموش است.",
            "m.draw_plan_only" to "این ابزار فقط روی نقشه فعال است.",
            "m.edit_multi_hint" to "چند عارضه انتخاب شده‌اند.",
            "m.edit_tap_single" to "روی عارضه موردنظر ضربه بزن.",
            "m.edit_tap_multi" to "برای انتخاب چند عارضه، روی آن‌ها ضربه بزن.",
            "m.edit_plan_select" to "عارضه‌ها را برای ویرایش انتخاب کن.",
            "m.edit_plan_only" to "این فرمان فقط روی نقشه فعال است.",
            "m.edit_single_hint" to "یک عارضه انتخاب شده است.",
            "m.edit_base_at" to "نقطه مبنای جابه‌جایی را انتخاب کن.",
            "m.edit_target" to "نقطه مقصد را انتخاب کن.",
            "m.edit_rotate_base" to "مرکز چرخش را انتخاب کن.",
            "m.edit_rotate_target" to "نقطه یا زاویه مقصد چرخش را انتخاب کن.",
            "m.edit_mirror_base" to "نقطه اول محور آینه‌ای را انتخاب کن.",
            "m.edit_mirror_target" to "نقطه دوم محور آینه‌ای را انتخاب کن.",
            "m.edit_trim_hint" to "لبه برش را انتخاب کن.",
            "m.edit_extend_hint" to "لبه یا مرز امتداد را انتخاب کن.",
            "m.measure_first" to "نقطه اول اندازه‌گیری را انتخاب کن.",
            "m.measure_next" to "نقطه بعدی را انتخاب کن.",
            "m.measure_busy" to "اندازه‌گیری در حال انجام است.",
            "m.measure_area" to "مساحت",
            "m.measure_angle" to "زاویه",
            "m.measure_distance" to "فاصله",
            "m.measure_perimeter" to "محیط",
            "m.measure_total" to "مجموع",
            "m.measure_plan" to "نقشه",
            "m.measure_tap_point" to "نقطه را انتخاب کن.",
            "m.measure_angle_part" to "بخش زاویه را انتخاب کن.",
            "m.measure_slope" to "شیب"
        )
        var localized = message
        prompts.forEach { (key, value) -> localized = localized.replace(key, value) }
        return localized
    }

    private fun onCanvasStatus(source: NativeCadCanvasView, message: String) {
        if (!::status.isInitialized || !::canvas.isInitialized || source !== canvas) return
        if (message.startsWith("NATIVE_SELECTION:")) {
            showNativeSelectionEditor(message.substringAfter("NATIVE_SELECTION:"))
            return
        }
        status.text = localizeNativePrompt(message)
        if (!source.isDrawingLoaded()) return
        val name = pendingTabName ?: return
        pendingTabName = null
        val tab = DrawingTab(UUID.randomUUID().toString(), name, source)
        drawings.add(tab)
        activeTabId = tab.id
        refreshTabs()
        status.text = "فایل «$name» در Drawing مستقل باز شد."
    }

    override fun onResume() {
        super.onResume()
        if (::canvas.isInitialized) {
            drawings.forEach { if (it.canvas !== canvas) it.canvas.onHostPause() }
            canvas.onHostResume()
        }
    }

    override fun onPause() {
        if (::canvas.isInitialized) {
            (drawings.map { it.canvas } + canvas).distinct().forEach { it.onHostPause() }
        }
        super.onPause()
    }

    override fun onDestroy() {
        if (usbReceiverRegistered) {
            try { usbBroadcastReceiver?.let { unregisterReceiver(it) } } catch (_: Exception) { }
            usbReceiverRegistered = false
        }
        lampAnimator?.cancel()
        mainHandler.removeCallbacksAndMessages(null)
        if (::canvas.isInitialized) {
            (drawings.map { it.canvas } + canvas).distinct().forEach { it.releaseEngine() }
        }
        super.onDestroy()
    }

    private fun actionButton(label: String, color: Int, click: () -> Unit) = Button(this).apply {
        text = label
        textSize = 10.5f
        isAllCaps = false
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.WHITE)
        background = rounded(color, Color.rgb(65, 150, 174))
        setPadding(dp(7), 0, dp(7), 0)
        minWidth = 0
        setOnClickListener { click() }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun rounded(fill: Int, stroke: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(10).toFloat()
            setStroke(dp(1), stroke)
        }
}
