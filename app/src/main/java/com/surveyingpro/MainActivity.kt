package com.surveyingpro

import android.app.AlertDialog
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.surveyingpro.cad.CadEntity
import com.surveyingpro.cad.CadView
import com.surveyingpro.cad.DxfStreamReader
import com.surveyingpro.cad.engine.HatchRenderer
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.Executors

/**
 * DWG Lab: a deliberately small, independent DWG/DXF import test application.
 * The UI is new; the converter and streaming geometry reader are reused as
 * explicit engine components so failures can be isolated and measured.
 */
class MainActivity : ComponentActivity() {
    private lateinit var cad: CadView
    private lateinit var converter: DwgWebViewConverter
    private lateinit var status: TextView
    private lateinit var fileInfo: TextView
    private lateinit var countInfo: TextView
    private val worker = Executors.newSingleThreadExecutor()
    private var currentDxf: File? = null
    private var currentName: String = ""

    private val openDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) openSelectedFile(uri)
    }

    private val createDxf = registerForActivityResult(ActivityResultContracts.CreateDocument("application/dxf")) { uri ->
        if (uri != null) exportDxf(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(13, 18, 25)
        window.navigationBarColor = Color.rgb(13, 18, 25)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(13, 18, 25))
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 12, 16, 10)
        }
        header.addView(TextView(this).apply {
            text = "DWG LAB"
            textSize = 21f
            setTextColor(Color.WHITE)
            setTypeface(null, android.graphics.Typeface.BOLD)
        })
        header.addView(TextView(this).apply {
            text = "آزمایشگاه مستقل ورود و بررسی نقشه‌های DWG / DXF"
            textSize = 12f
            setTextColor(Color.rgb(155, 170, 188))
        })
        root.addView(header)

        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val toolbarScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(toolbar)
        }
        root.addView(toolbarScroll, LinearLayout.LayoutParams(-1, -2))

        fun action(label: String, onClick: () -> Unit) {
            val b = Button(this).apply {
                text = label
                isAllCaps = false
                textSize = 12f
                setTextColor(Color.WHITE)
                setBackgroundTintList(android.content.res.ColorStateList.valueOf(Color.rgb(38, 53, 70)))
                setOnClickListener { onClick() }
            }
            toolbar.addView(b, LinearLayout.LayoutParams(-2, 48).apply {
                setMargins(4, 3, 4, 3)
            })
        }
        action("بازکردن DWG / DXF") { openDocument.launch(arrayOf("*/*")) }
        action("نمایش کامل") { cad.fitDrawing() }
        action("لایه‌ها") { showLayers() }
        action("ذخیره DXF") { saveDxf() }
        action("پاک‌کردن نقشه") { clearDrawing() }

        val infoPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(14, 8, 14, 8)
            setBackgroundColor(Color.rgb(22, 30, 40))
        }
        fileInfo = TextView(this).apply {
            text = "فایلی انتخاب نشده است"
            textSize = 12f
            setTextColor(Color.WHITE)
        }
        countInfo = TextView(this).apply {
            text = "عارضه: ۰   |   لایه: ۰"
            textSize = 12f
            setTextColor(Color.rgb(130, 205, 170))
        }
        infoPanel.addView(fileInfo)
        infoPanel.addView(countInfo)
        root.addView(infoPanel)

        cad = CadView(this)
        root.addView(cad, LinearLayout.LayoutParams(-1, 0, 1f))

        status = TextView(this).apply {
            text = "آماده؛ یک فایل DWG یا DXF انتخاب کنید."
            textSize = 12f
            setTextColor(Color.rgb(210, 218, 228))
            setPadding(14, 10, 14, 10)
            setBackgroundColor(Color.rgb(22, 30, 40))
        }
        root.addView(status)

        converter = DwgWebViewConverter(
            this,
            onConverted = { dxf -> onDwgConverted(dxf) },
            onStatus = { message -> status.text = message },
            onError = { message ->
                status.text = "خطای موتور DWG: $message"
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            }
        )
        converter.view.alpha = 0.01f
        root.addView(converter.view, LinearLayout.LayoutParams(1, 1))
        setContentView(root)
    }

    private fun displayName(uri: Uri): String {
        return contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: (uri.lastPathSegment ?: "drawing")
    }

    private fun openSelectedFile(uri: Uri) {
        val name = displayName(uri)
        val isDwg = name.endsWith(".dwg", true)
        val isDxf = name.endsWith(".dxf", true)
        if (!isDwg && !isDxf) {
            Toast.makeText(this, "فقط فایل DWG یا DXF انتخاب کنید.", Toast.LENGTH_LONG).show()
            return
        }
        status.text = "در حال خواندن فایل: $name"
        currentName = name
        fileInfo.text = name
        countInfo.text = "در حال آماده‌سازی..."
        worker.execute {
            var local: File? = null
            try {
                val sourceFile = File.createTempFile("dwglab-input-", if (isDwg) ".dwg" else ".dxf", cacheDir)
                local = sourceFile
                contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(sourceFile).use { output -> input.copyTo(output, 1024 * 1024) }
                } ?: throw IllegalStateException("سیستم نتوانست فایل را باز کند.")
                if (isDwg) {
                    runOnUiThread {
                        status.text = "فایل دریافت شد؛ موتور LibreDWG در حال تبدیل است..."
                        converter.convert(sourceFile)
                    }
                } else {
                    val copy = File.createTempFile("dwglab-output-", ".dxf", cacheDir)
                    sourceFile.copyTo(copy, overwrite = true)
                    sourceFile.delete()
                    importDxf(copy, name)
                }
            } catch (e: Exception) {
                local?.delete()
                runOnUiThread {
                    status.text = "خطا هنگام خواندن فایل: ${e.message ?: e.javaClass.simpleName}"
                    countInfo.text = "عارضه: —   |   لایه: —"
                }
            }
        }
    }

    private fun onDwgConverted(dxf: File) {
        status.text = "تبدیل DWG کامل شد؛ در حال خواندن عوارض DXF..."
        importDxf(dxf, currentName.ifBlank { "DWG converted to DXF" })
    }

    private fun importDxf(file: File, sourceName: String) {
        worker.execute {
            try {
                runOnUiThread {
                    cad.clearDrawing()
                    currentDxf?.delete()
                    currentDxf = file
                    currentName = sourceName
                    fileInfo.text = "$sourceName  •  ${file.length() / 1024} KB DXF"
                    status.text = "در حال تحلیل ساختار DXF و استخراج عوارض..."
                }
                var entityCount = 0
                val layers = HashSet<String>()
                FileInputStream(file).use { input ->
                    val batch = ArrayList<CadEntity>(2500)
                    fun flush() {
                        if (batch.isNotEmpty()) {
                            val snapshot = batch.toList()
                            batch.clear()
                            cad.addEntities(snapshot)
                        }
                    }
                    DxfStreamReader.read(
                        input,
                        onEntity = { entity ->
                            batch.add(entity)
                            entityCount++
                            layers.add(entity.layer)
                            if (batch.size >= 2500) flush()
                        },
                        onProgress = { lines ->
                            if (lines % 40000L == 0L) {
                                runOnUiThread { status.text = "تحلیل DXF: $lines خط خوانده شد؛ $entityCount عارضه..." }
                            }
                        },
                        onHatch = { hatch ->
                            val segments = try { HatchRenderer.generateSegments(hatch) } catch (_: Exception) { emptyList() }
                            cad.addHatch(hatch, segments)
                        }
                    )
                    flush()
                }
                runOnUiThread {
                    cad.fitDrawing()
                    countInfo.text = "عارضه: $entityCount   |   لایه: ${layers.size}"
                    status.text = if (entityCount == 0) {
                        "پردازش تمام شد؛ عارضه قابل‌نمایش پیدا نشد. ممکن است فایل از موجودیت‌های پشتیبانی‌نشده استفاده کند."
                    } else {
                        "موفق: $entityCount عارضه از ${layers.size} لایه خوانده شد."
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    status.text = "خطای تحلیل DXF: ${e.message ?: e.javaClass.simpleName}"
                    Toast.makeText(this, "خواندن نقشه کامل نشد.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun showLayers() {
        val layers = cad.layerNames()
        if (layers.isEmpty()) {
            Toast.makeText(this, "ابتدا یک نقشه بارگذاری کنید.", Toast.LENGTH_SHORT).show()
            return
        }
        val checked = BooleanArray(layers.size) { true }
        AlertDialog.Builder(this)
            .setTitle("لایه‌های نقشه")
            .setMultiChoiceItems(layers.toTypedArray(), checked) { _, index, visible ->
                cad.setLayerVisible(layers[index], visible)
            }
            .setPositiveButton("بستن", null)
            .setNeutralButton("نمایش همه") { _, _ -> layers.forEach { cad.setLayerVisible(it, true) } }
            .show()
    }

    private fun saveDxf() {
        val file = currentDxf
        if (file == null || !file.exists()) {
            Toast.makeText(this, "خروجی DXF برای ذخیره موجود نیست.", Toast.LENGTH_SHORT).show()
            return
        }
        val base = currentName.substringBeforeLast('.', currentName).ifBlank { "DWG-Lab-export" }
        createDxf.launch("$base.dxf")
    }

    private fun exportDxf(destination: Uri) {
        val source = currentDxf ?: return
        worker.execute {
            try {
                contentResolver.openOutputStream(destination, "w")?.use { output ->
                    FileInputStream(source).use { input -> input.copyTo(output, 1024 * 1024) }
                } ?: throw IllegalStateException("مسیر ذخیره‌سازی در دسترس نیست.")
                runOnUiThread { status.text = "فایل DXF با موفقیت ذخیره شد." }
            } catch (e: Exception) {
                runOnUiThread { status.text = "خطا در ذخیره DXF: ${e.message}" }
            }
        }
    }

    private fun clearDrawing() {
        cad.clearDrawing()
        currentDxf?.delete()
        currentDxf = null
        currentName = ""
        fileInfo.text = "فایلی انتخاب نشده است"
        countInfo.text = "عارضه: ۰   |   لایه: ۰"
        status.text = "نقشه پاک شد؛ آماده انتخاب فایل جدید."
    }

    override fun onDestroy() {
        if (::converter.isInitialized) converter.destroy()
        worker.shutdown()
        super.onDestroy()
    }
}
