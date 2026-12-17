package com.surveyingpro

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.ucad.mobile.NativeBridge
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Native-only workspace. The native uCAD surface remains the sole drawing renderer.
 * Multiple tabs are document snapshots: one native document is active at a time.
 */
class NativeCanvasActivity : Activity(), NativeCadCanvasView.Listener {

    private lateinit var canvas: NativeCadCanvasView
    private lateinit var status: TextView
    private lateinit var tabsStrip: LinearLayout
    private lateinit var layerButton: Button
    private lateinit var newDrawingButton: Button
    private val drawings = mutableListOf<DrawingTab>()
    private var activeTabId: String? = null
    private var pendingTabName: String? = null
    private var pendingTabFile: File? = null
    private var pendingExistingTabId: String? = null
    private var switchingDocument = false
    private var registeringLoadedDocument = false

    private data class DrawingTab(val id: String, val name: String, val snapshot: File)

    companion object {
        private const val REQUEST_OPEN_DRAWING = 4101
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
        val title = TextView(this).apply {
            text = "SURVEYING PRO"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            letterSpacing = 0.04f
        }
        header.addView(title, LinearLayout.LayoutParams(0, dp(46), 1f))
        newDrawingButton = actionButton("NEW DRAWING", Color.rgb(0, 112, 132)) { createDrawingTab() }.apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
        }
        header.addView(newDrawingButton, LinearLayout.LayoutParams(dp(104), dp(42)).apply { marginEnd = dp(5) })
        layerButton = actionButton("LAYERS", Color.rgb(48, 82, 112)) { showLayerProperties() }
        header.addView(layerButton, LinearLayout.LayoutParams(-2, dp(42)).apply { marginEnd = dp(5) })
        val openButton = actionButton("OPEN FILE", Color.rgb(0, 130, 166)) { chooseDrawingFile() }
        header.addView(openButton, LinearLayout.LayoutParams(-2, dp(42)))
        root.addView(header, LinearLayout.LayoutParams(-1, -2))

        tabsStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(5), 0, dp(2))
        }
        root.addView(tabsStrip, LinearLayout.LayoutParams(-1, dp(48)))

        status = TextView(this).apply {
            text = "برای بازکردن نقشه، OPEN FILE را انتخاب کن."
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
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun addCanvasTool(label: String, color: Int, action: () -> Unit) {
            val button = actionButton(label, color, action).apply {
                textSize = 10f
                maxLines = 1
            }
            toolBar.addView(button, LinearLayout.LayoutParams(0, dp(40), 1f).apply {
                marginEnd = dp(4)
            })
        }
        addCanvasTool("LINE", Color.rgb(25, 105, 145)) {
            canvas.activateDrawTool(NativeBridge.DRAW_LINE)
        }
        addCanvasTool("POLYLINE", Color.rgb(25, 125, 135)) {
            canvas.activateDrawTool(NativeBridge.DRAW_POLYLINE)
        }
        addCanvasTool("AREA", Color.rgb(85, 105, 145)) {
            canvas.activateMeasureTool(NativeBridge.MEASURE_AREA)
        }
        addCanvasTool("FINISH", Color.rgb(0, 125, 95)) {
            if (canvas.isNativeMeasureToolActive()) canvas.finishNativeMeasurement()
            else canvas.finishNativeDraw()
        }
        addCanvasTool("CANCEL", Color.rgb(145, 65, 65)) {
            if (canvas.isNativeMeasureToolActive()) canvas.clearNativeMeasurements()
            else canvas.cancelNativeDraw()
        }
        root.addView(toolBar, LinearLayout.LayoutParams(-1, dp(44)).apply {
            bottomMargin = dp(5)
        })

        val mapFrame = FrameLayout(this).apply {
            background = rounded(Color.rgb(7, 12, 20), Color.rgb(28, 48, 66))
            clipToOutline = true
        }
        canvas = NativeCadCanvasView(this, this)
        mapFrame.addView(canvas, FrameLayout.LayoutParams(-1, -1))
        root.addView(mapFrame, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        refreshTabs()
    }

    private fun createDrawingTab() {
        val nameInput = EditText(this).apply {
            hint = "نام نقشه جدید"
            setText("Drawing ${drawings.size + 1}")
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("ساخت Drawing جدید")
            .setView(nameInput)
            .setNegativeButton("انصراف", null)
            .setPositiveButton("ایجاد") { _, _ ->
                val name = nameInput.text.toString().trim().ifEmpty { "Drawing ${drawings.size + 1}" }
                preserveActiveDocument {
                    if (canvas.createNativeDrawing(name)) {
                        val tab = DrawingTab(UUID.randomUUID().toString(), name, snapshotFile())
                        drawings.add(tab)
                        activeTabId = tab.id
                        refreshTabs()
                        status.text = "Drawing «$name» ساخته شد."
                    }
                }
            }.show()
    }

    private fun preserveActiveDocument(afterSave: () -> Unit) {
        if (!canvas.isDrawingLoaded()) {
            afterSave()
            return
        }
        val current = drawings.firstOrNull { it.id == activeTabId }
        val target = current?.snapshot ?: snapshotFile()
        status.text = "در حال ذخیره وضعیت Drawing فعال…"
        canvas.saveNativeSnapshot(target) { success, message ->
            if (!success) {
                status.text = "برای جلوگیری از ازدست‌رفتن اطلاعات، عملیات متوقف شد: $message"
                return@saveNativeSnapshot
            }
            if (current == null && !switchingDocument) {
                val tab = DrawingTab(UUID.randomUUID().toString(), "Drawing", target)
                drawings.add(tab)
                activeTabId = tab.id
                refreshTabs()
            }
            afterSave()
        }
    }

    private fun switchTo(tab: DrawingTab) {
        if (tab.id == activeTabId || switchingDocument) return
        switchingDocument = true
        preserveActiveDocument {
            if (!tab.snapshot.isFile || tab.snapshot.length() == 0L) {
                switchingDocument = false
                status.text = "نسخه ذخیره‌شده این Drawing پیدا نشد؛ نقشه فعلی حفظ شد."
                return@preserveActiveDocument
            }
            pendingExistingTabId = tab.id
            pendingTabName = null
            pendingTabFile = null
            canvas.openDrawingFile(tab.snapshot, tab.name)
        }
    }

    private fun snapshotFile(): File {
        val dir = File(filesDir, "native_drawings")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, "drawing_${UUID.randomUUID()}.dwg")
    }

    private fun refreshTabs() {
        if (!::tabsStrip.isInitialized) return
        tabsStrip.removeAllViews()
        val selectedDrawing = drawings.firstOrNull { it.id == activeTabId }
        newDrawingButton.text = selectedDrawing?.name ?: "NEW DRAWING"
        newDrawingButton.contentDescription = selectedDrawing?.name ?: "NEW DRAWING"
        drawings.forEach { tab ->
            val selected = tab.id == activeTabId
            val chip = TextView(this).apply {
                text = (if (selected) "● " else "") + tab.name
                textSize = 12f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(if (selected) Color.WHITE else Color.rgb(178, 202, 218))
                gravity = Gravity.CENTER
                setPadding(dp(13), 0, dp(13), 0)
                background = rounded(
                    if (selected) Color.rgb(0, 105, 132) else Color.rgb(25, 40, 56),
                    if (selected) Color.rgb(60, 190, 204) else Color.rgb(48, 70, 90)
                )
                setOnClickListener { switchTo(tab) }
            }
            tabsStrip.addView(chip, LinearLayout.LayoutParams(-2, dp(38)).apply {
                marginEnd = dp(6)
            })
        }
    }

    private fun showLayerProperties() {
        if (!canvas.isDrawingLoaded()) {
            status.text = "ابتدا یک Drawing باز کن."
            return
        }
        val raw = canvas.getNativeLayers()
        if (raw.isNullOrBlank()) {
            status.text = "موتور uCAD فهرست لایه‌ها را برنگرداند."
            return
        }
        val parsed = parseLayers(raw)
        if (parsed.isEmpty()) {
            AlertDialog.Builder(this).setTitle("Layer Properties")
                .setMessage(raw.take(3500))
                .setPositiveButton("بستن", null).show()
            return
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        parsed.forEach { layer ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(5), dp(5), dp(5))
                background = rounded(Color.rgb(25, 39, 54), Color.rgb(53, 76, 96))
            }
            val visible = CheckBox(this).apply {
                isChecked = layer.visible
                buttonTintList = android.content.res.ColorStateList.valueOf(Color.rgb(50, 190, 190))
                setOnCheckedChangeListener { _, checked ->
                    val ok = canvas.setNativeLayerVisibility(layer.name, checked)
                    if (!ok) isChecked = !checked
                    status.text = if (ok) "وضعیت لایه «${layer.name}» تغییر کرد." else "تغییر وضعیت لایه انجام نشد."
                }
            }
            row.addView(visible)
            val label = TextView(this).apply {
                text = buildString {
                    append(layer.name)
                    if (layer.current) append("  (Current)")
                    val details = mutableListOf<String>()
                    if (layer.frozen) details.add("Frozen")
                    if (layer.locked) details.add("Locked")
                    if (layer.colorIndex >= 0) details.add("ACI ${layer.colorIndex}")
                    if (layer.id.isNotBlank()) details.add("#${layer.id}")
                    if (details.isNotEmpty()) append("\n").append(details.joinToString(" · "))
                }
                textSize = 12f
                setTextColor(Color.WHITE)
                setPadding(dp(6), 0, dp(4), 0)
                setOnClickListener {
                    val ok = canvas.setNativeCurrentLayer(layer.name)
                    status.text = if (ok) "لایه جاری: ${layer.name}" else "انتخاب لایه ناموفق بود."
                }
                setOnLongClickListener {
                    showLayerActions(layer.name)
                    true
                }
            }
            row.addView(label, LinearLayout.LayoutParams(0, dp(46), 1f))
            val edit = TextView(this).apply {
                text = "⋮"
                textSize = 23f
                setTextColor(Color.rgb(95, 210, 220))
                gravity = Gravity.CENTER
                setOnClickListener { showLayerActions(layer.name) }
            }
            row.addView(edit, LinearLayout.LayoutParams(dp(36), dp(42)))
            content.addView(row, LinearLayout.LayoutParams(-1, dp(52)).apply {
                bottomMargin = dp(5)
            })
        }
        val scroll = ScrollView(this).apply { addView(content) }
        AlertDialog.Builder(this).setTitle("Layer Properties · ${parsed.size} layers")
            .setView(scroll)
            .setNeutralButton("＋ افزودن لایه") { _, _ -> addLayerDialog() }
            .setPositiveButton("بستن", null)
            .show()
    }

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
                "application/x-dwg", "image/vnd.dwg"
            ))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startActivityForResult(intent, REQUEST_OPEN_DRAWING)
    }

    @Deprecated("Deprecated by Android; retained for compatibility with the current minSdk and project setup.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_OPEN_DRAWING || resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) { }
        val displayName = queryDisplayName(uri) ?: "drawing"
        preserveActiveDocument {
            pendingExistingTabId = null
            pendingTabName = displayName
            pendingTabFile = snapshotFile()
            switchingDocument = false
            status.text = "در حال بازکردن $displayName در موتور native uCAD…"
            canvas.openDrawing(uri, displayName)
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (_: Exception) { null }
    }

    override fun onStatus(message: String) {
        if (::status.isInitialized) status.text = message
        if (!::canvas.isInitialized || !canvas.isDrawingLoaded() || registeringLoadedDocument) return
        val existingId = pendingExistingTabId
        if (existingId != null) {
            activeTabId = existingId
            pendingExistingTabId = null
            switchingDocument = false
            refreshTabs()
            return
        }
        if (pendingTabName == null) return
        registeringLoadedDocument = true
        val name = pendingTabName ?: "Drawing"
        val file = pendingTabFile ?: snapshotFile()
        pendingTabName = null
        pendingTabFile = null
        val tab = DrawingTab(UUID.randomUUID().toString(), name, file)
        drawings.add(tab)
        activeTabId = tab.id
        switchingDocument = false
        refreshTabs()
        // Persist the just-opened document immediately so a later tab switch is safe.
        canvas.saveNativeSnapshot(file) { success, messageText ->
            if (!success) status.text = "نقشه باز شد اما نسخه داخلی تب ذخیره نشد: $messageText"
            registeringLoadedDocument = false
        }
    }

    override fun onResume() {
        super.onResume()
        if (::canvas.isInitialized) canvas.onHostResume()
    }

    override fun onPause() {
        if (::canvas.isInitialized) canvas.onHostPause()
        super.onPause()
    }

    override fun onDestroy() {
        if (::canvas.isInitialized) canvas.releaseEngine()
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
