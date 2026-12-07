package com.surveyingpro

import android.app.AlertDialog
import android.graphics.Color
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.widget.Button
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
import java.io.InputStream
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {
    private lateinit var cad: CadView
    private lateinit var status: TextView
    private lateinit var converter: DwgWebViewConverter
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var importing = false

    private val openDwg = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            ?: uri.lastPathSegment.orEmpty()
        if (!name.endsWith(".dwg", ignoreCase = true)) {
            Toast.makeText(this, "نسخه A فقط فایل DWG باز می‌کند.", Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }
        if (importing) {
            Toast.makeText(this, "یک فایل در حال پردازش است.", Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        cad.clearDrawing()
        setStatus("در حال خواندن فایل DWG...")
        importing = true
        worker.execute {
            try {
                val copyStarted = android.os.SystemClock.elapsedRealtime()
                val input = File.createTempFile("surveyingpro-a-input-", ".dwg", cacheDir)
                contentResolver.openInputStream(uri)?.use { source ->
                    input.outputStream().buffered(1024 * 1024).use { target ->
                        source.copyTo(target, 1024 * 1024)
                    }
                } ?: throw IllegalStateException("فایل قابل خواندن نیست")
                val copiedMb = input.length() / (1024.0 * 1024.0)
                val copySeconds = (android.os.SystemClock.elapsedRealtime() - copyStarted) / 1000.0
                runOnUiThread {
                    setStatus("کپی فایل: ${"%.1f".format(java.util.Locale.US, copiedMb)} MB در ${"%.1f".format(java.util.Locale.US, copySeconds)} ثانیه؛ راه‌اندازی موتور...")
                    converter.convert(input)
                }
            } catch (e: Exception) {
                importing = false
                runOnUiThread {
                    setStatus("خواندن فایل ناموفق بود")
                    Toast.makeText(this, e.message ?: "خطا در خواندن فایل", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun setStatus(message: String) {
        if (::status.isInitialized) status.text = message
    }

    private fun importConvertedDxf(input: InputStream) {
        worker.execute {
            var count = 0
            val batch = ArrayList<CadEntity>(8_192)
            cad.beginBulkLoad()
            val parseStarted = android.os.SystemClock.elapsedRealtime()
            var lastProgressAt = parseStarted
            try {
                input.use { stream -> DxfStreamReader.read(
                    stream,
                    onEntity = { entity ->
                        batch.add(entity)
                        count++
                        if (batch.size >= 8_192) {
                            cad.addEntities(batch)
                            batch.clear()
                        }
                    },
                    onProgress = { lines ->
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (now - lastProgressAt >= 1000L) {
                            lastProgressAt = now
                            val parsed = count
                            val seconds = (now - parseStarted) / 1000.0
                            runOnUiThread { setStatus("خواندن عوارض: $parsed — ${"%.1f".format(java.util.Locale.US, seconds)} ثانیه") }
                        }
                    },
                    onHatch = { hatch ->
                        count++
                        val segments = try { HatchRenderer.generateSegments(hatch) } catch (_: Exception) { emptyList() }
                        cad.addHatch(hatch, segments)
                    }
                ) }
                if (batch.isNotEmpty()) cad.addEntities(batch)
                val total = count
                val elapsedSeconds = ((android.os.SystemClock.elapsedRealtime() - parseStarted) / 1000.0)
                runOnUiThread {
                    cad.endBulkLoad()
                    cad.fitDrawing()
                    importing = false
                    setStatus("نسخه A آماده است — $total عارضه در ${"%.1f".format(java.util.Locale.US, elapsedSeconds)} ثانیه")
                    if (total == 0) Toast.makeText(this, "عارضه قابل نمایش در فایل پیدا نشد.", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    cad.endBulkLoad()
                    importing = false
                    setStatus("پردازش DWG ناموفق بود")
                    Toast.makeText(this, e.message ?: "خطای پردازش نقشه", Toast.LENGTH_LONG).show()
                }
            } finally {
                try { input.close() } catch (_: Exception) {}
            }
        }
    }

    private fun showLicense() {
        try {
            val text = assets.open("dwg/LIBREDWG-LICENSE").bufferedReader().use { it.readText() }
            val body = TextView(this).apply {
                setTextColor(Color.DKGRAY)
                setPadding(24, 16, 24, 16)
                textSize = 12f
                this.text = text
            }
            AlertDialog.Builder(this).setTitle("مجوز LibreDWG — GPL v3")
                .setView(android.widget.ScrollView(this).apply { addView(body) })
                .setPositiveButton("بستن", null).show()
        } catch (e: Exception) {
            Toast.makeText(this, "متن مجوز در دسترس نیست", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(17, 21, 27)
        window.navigationBarColor = Color.rgb(17, 21, 27)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(17, 21, 27))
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
        bar.addView(button("باز کردن DWG") { openDwg.launch(arrayOf("*/*")) })
        bar.addView(button("نمایش کامل") { cad.fitDrawing() })
        bar.addView(button("پاک کردن") {
            cad.clearDrawing()
            importing = false
            setStatus("نقشه خالی است")
        })
        bar.addView(button("مجوز") { showLicense() })
        root.addView(bar, LinearLayout.LayoutParams(-1, -2))

        cad = CadView(this)
        root.addView(cad, LinearLayout.LayoutParams(-1, 0, 1f))
        status = TextView(this).apply {
            setTextColor(Color.LTGRAY)
            text = "Surveying Pro A — آماده باز کردن DWG"
            setPadding(12, 8, 12, 8)
        }
        root.addView(status, LinearLayout.LayoutParams(-1, -2))

        converter = DwgWebViewConverter(
            this,
            onConverted = { stream -> importConvertedDxf(stream) },
            onStatus = { message -> setStatus(message) },
            onError = { message ->
                importing = false
                setStatus("تبدیل DWG ناموفق بود")
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            }
        )
        converter.view.alpha = 0.01f
        root.addView(converter.view, LinearLayout.LayoutParams(1, 1))
        setContentView(root)
    }

    override fun onDestroy() {
        converter.destroy()
        worker.shutdown()
        super.onDestroy()
    }
}
