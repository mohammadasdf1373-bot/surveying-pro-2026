package com.surveyingpro

import android.os.Bundle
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
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {
    private lateinit var cad: CadView
    private lateinit var status: TextView
    private val worker = Executors.newSingleThreadExecutor()
    private val openFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            status.text = "در حال خواندن فایل..."
            worker.execute {
                var count = 0
                val batch = ArrayList<CadEntity>(2_000)
                fun flushBatch() {
                    if (batch.isEmpty()) return
                    val chunk = batch.toList()
                    batch.clear()
                    runOnUiThread { cad.addEntities(chunk) }
                }
                try {
                    contentResolver.openInputStream(uri)?.use { stream ->
                        DxfStreamReader.read(stream, { entity ->
                            batch += entity
                            count++
                            if (batch.size >= 2_000) flushBatch()
                        }, { lines ->
                            if (lines % 20_000L == 0L) {
                                runOnUiThread { status.text = "در حال پردازش... $count عارضه" }
                            }
                        })
                    } ?: throw IllegalStateException("فایل قابل خواندن نیست")
                    flushBatch()
                    runOnUiThread {
                        status.text = "تعداد عوارض: $count"
                        cad.fitDrawing()
                        if (count == 0) Toast.makeText(
                            this,
                            "عارضه قابل پشتیبانی پیدا نشد؛ فایل DWG هنوز به مبدل نیاز دارد.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        status.text = "خطا در خواندن فایل"
                        Toast.makeText(this, e.message ?: "DXF error", Toast.LENGTH_LONG).show()
                    }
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
        bar.addView(button("باز کردن DXF") { openFile.launch(arrayOf("*/*")) })
        bar.addView(button("نمایش کامل") { cad.fitDrawing() })
        bar.addView(button("نقشه جدید") { cad.clearDrawing(); status.text = "نقشه خالی است" })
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
