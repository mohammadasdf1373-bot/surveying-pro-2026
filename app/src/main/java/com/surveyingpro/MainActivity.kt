package com.surveyingpro

import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.app.AlertDialog
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.surveyingpro.cad.CadEntity
import com.surveyingpro.cad.CadView
import com.surveyingpro.cad.DxfStreamReader
import com.surveyingpro.cad.engine.HatchRenderer
import com.surveyingpro.dwg.NativeDwgBridge
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {
    private lateinit var cad: CadView
    private lateinit var status: TextView
    private val worker = Executors.newSingleThreadExecutor()

    private val openFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val displayName = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
                ?: (uri.lastPathSegment ?: "")
            if (displayName.endsWith(".dwg", ignoreCase = true)) {
                status.text = "در حال آماده‌سازی نقشه..."
                worker.execute {
                    try {
                        val input = File.createTempFile("surveyingpro-input-", ".dwg", cacheDir)
                        contentResolver.openInputStream(uri)?.use { source ->
                            input.outputStream().use { target -> source.copyTo(target, 1024 * 1024) }
                        } ?: throw IllegalStateException("فایل قابل خواندن نیست")
                        runOnUiThread { status.text = "در حال تبدیل DWG با موتور بومی..." }
                        var output: File? = null
                        try {
                            // Always ask native LibreDWG to write inside this app-private directory.
                            val result = JSONObject(
                                NativeDwgBridge.convertDwg(input.absolutePath, cacheDir.absolutePath)
                            )
                            if (!result.optBoolean("ok", false)) {
                                val detail = buildString {
                                    append("مرحله=")
                                    append(result.optString("stage", "unknown"))
                                    append("؛ read=")
                                    append(result.optInt("read_error", -1))
                                    append("؛ write=")
                                    append(result.optInt("write_error", -1))
                                    append("؛ errno=")
                                    append(result.optInt("errno", 0))
                                    append("؛ ")
                                    append(result.optString("system_error", "خطای نامشخص"))
                                }
                                throw IllegalStateException(detail)
                            }
                            val outputPath = result.optString("output_path")
                            if (outputPath.isBlank()) {
                                throw IllegalStateException("موتور DWG مسیر فایل خروجی را برنگرداند")
                            }
                            output = File(outputPath).canonicalFile
                            if (output.parentFile != cacheDir.canonicalFile ||
                                !output.isFile || output.length() < 16L) {
                                throw IllegalStateException("فایل DXF خروجی در پوشه cache معتبر نیست")
                            }
                            input.delete()
                            onDwgConverted(output)
                        } catch (error: Throwable) {
                            output?.delete()
                            input.delete()
                            throw error
                        }
                    } catch (error: Throwable) {
                        runOnUiThread {
                            status.text = "تبدیل DWG انجام نشد"
                            val detail = error.message ?: error.javaClass.simpleName
                            Toast.makeText(this, "خطای موتور DWG: $detail", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            } else {
                status.text = "در حال بارگذاری نقشه..."
                worker.execute {
                    try {
                        contentResolver.openInputStream(uri)?.use { importDxf(it) }
                            ?: throw IllegalStateException("فایل قابل خواندن نیست")
                    } catch (error: Exception) {
                        runOnUiThread {
                            status.text = "خطا در بارگذاری نقشه"
                            Toast.makeText(this, error.message ?: "خطای نقشه", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }
    }

    private fun importDxf(input: java.io.InputStream, temporaryFile: File? = null) {
        try {
            var count = 0
            val batch = ArrayList<CadEntity>(4_000)
            fun flushBatch() {
                if (batch.isEmpty()) return
                val chunk = batch.toList()
                batch.clear()
                cad.addEntities(chunk)
            }
            DxfStreamReader.read(input, { entity ->
                batch += entity
                count++
                if (batch.size >= 4_000) flushBatch()
            }, { lines ->
                if (lines % 20_000L == 0L) {
                    runOnUiThread { status.text = "در حال پردازش نقشه... $count عارضه" }
                }
            }, onHatch = { definition ->
                count++
                val segments = try { HatchRenderer.generateSegments(definition) } catch (_: Exception) { emptyList() }
                cad.addHatch(definition, segments)
            })
            flushBatch()
            runOnUiThread {
                status.text = "تعداد عوارض: $count"
                cad.fitDrawing()
                if (count == 0) Toast.makeText(
                    this,
                    "عارضه قابل پشتیبانی در فایل پیدا نشد.",
                    Toast.LENGTH_LONG
                ).show()
            }
        } finally {
            try { input.close() } catch (_: Exception) {}
            temporaryFile?.delete()
        }
    }

    private fun showLayers() {
        val layers = cad.layerNames()
        if (layers.isEmpty()) {
            Toast.makeText(this, "فایلی بارگذاری نشده است", Toast.LENGTH_SHORT).show()
            return
        }
        val checked = BooleanArray(layers.size) { true }
        AlertDialog.Builder(this)
            .setTitle("مدیریت لایه‌ها")
            .setMultiChoiceItems(layers.toTypedArray(), checked) { _, which, isChecked ->
                cad.setLayerVisible(layers[which], isChecked)
            }
            .setPositiveButton("بستن", null)
            .setNeutralButton("نمایش همه") { _, _ -> layers.forEach { cad.setLayerVisible(it, true) } }
            .show()
    }

    private fun showOpenSourceLicense() {
        try {
            val licenseText = assets.open("dwg/LIBREDWG-LICENSE").bufferedReader().use { it.readText() }
            val body = TextView(this).apply {
                setTextColor(android.graphics.Color.DKGRAY)
                setPadding(24, 16, 24, 16)
                text = licenseText
                textSize = 12f
            }
            val scroll = android.widget.ScrollView(this).apply { addView(body) }
            AlertDialog.Builder(this).setTitle("مجوز LibreDWG — GNU GPL v3")
                .setView(scroll).setPositiveButton("بستن", null).show()
        } catch (error: Exception) {
            Toast.makeText(this, "متن مجوز در دسترس نیست: " + error.message, Toast.LENGTH_LONG).show()
        }
    }

    private fun onDwgConverted(file: File) {
        runOnUiThread { status.text = "نقشه آماده شد؛ در حال بارگذاری..." }
        worker.execute {
            try {
                importDxf(FileInputStream(file), file)
            } catch (error: Exception) {
                file.delete()
                runOnUiThread {
                    status.text = "خطا در بارگذاری نقشه آماده‌شده"
                    Toast.makeText(this, "بارگذاری نقشه انجام نشد", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = android.graphics.Color.rgb(17, 21, 27)
        window.navigationBarColor = android.graphics.Color.rgb(17, 21, 27)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(android.graphics.Color.rgb(17, 21, 27))
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun button(label: String, action: () -> Unit) = Button(this).apply {
            text = label
            isAllCaps = false
            setOnClickListener { action() }
        }
        bar.addView(button("باز کردن DWG / DXF") { openFile.launch(arrayOf("*/*")) })
        bar.addView(button("نمایش کامل") { cad.fitDrawing() })
        bar.addView(button("نقشه جدید") { cad.clearDrawing(); status.text = "نقشه خالی است" })
        bar.addView(button("لایه‌ها") { showLayers() })
        bar.addView(button("مجوزها") { showOpenSourceLicense() })
        root.addView(bar, LinearLayout.LayoutParams(-1, -2))
        cad = CadView(this)
        root.addView(cad, LinearLayout.LayoutParams(-1, 0, 1f))
        status = TextView(this).apply {
            setTextColor(android.graphics.Color.LTGRAY)
            text = "آماده"
            setPadding(12, 8, 12, 8)
        }
        root.addView(status, LinearLayout.LayoutParams(-1, -2))
        setContentView(root)
    }

    override fun onDestroy() {
        worker.shutdown()
        super.onDestroy()
    }
}
