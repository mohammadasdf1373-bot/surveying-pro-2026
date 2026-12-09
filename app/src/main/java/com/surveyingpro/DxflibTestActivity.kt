package com.surveyingpro

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import kotlin.concurrent.thread

class DxflibTestActivity : Activity() {
    private lateinit var result: TextView
    private lateinit var progress: ProgressBar
    private val pickCode = 7412

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
            setBackgroundColor(Color.rgb(12, 22, 36))
        }
        val title = TextView(this).apply {
            text = "آزمایش موتور DXF اندروید (dxflib)"
            textSize = 20f; setTextColor(Color.WHITE)
        }
        root.addView(title)
        val choose = Button(this).apply {
            text = "انتخاب فایل DXF از گوشی"
            setOnClickListener {
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }
                startActivityForResult(i, pickCode)
            }
        }
        root.addView(choose)
        progress = ProgressBar(this).apply { visibility = android.view.View.GONE }
        root.addView(progress)
        result = TextView(this).apply {
            text = "فایل DXF را انتخاب کن. این آزمایش جدا از موتور اصلی نقشه اجرا می‌شود."
            textSize = 14f; setTextColor(Color.rgb(210, 225, 238))
        }
        val scroll = ScrollView(this).apply { addView(result) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    @Deprecated("Deprecated in Android API but supported for this minSdk")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != pickCode || resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        progress.visibility = android.view.View.VISIBLE
        result.text = "در حال آماده‌سازی و خواندن فایل..."
        thread {
            try {
                val file = File(cacheDir, "dxflib_input.dxf")
                contentResolver.openInputStream(uri).use { input ->
                    requireNotNull(input) { "امکان بازکردن فایل وجود ندارد" }.use { src ->
                        file.outputStream().use { dst -> src.copyTo(dst) }
                    }
                }
                val report = DxflibNative.parseFile(file.absolutePath)
                runOnUiThread {
                    progress.visibility = android.view.View.GONE
                    result.text = "گزارش موتور dxflib:\n$report\n\nاین مرحله فقط شمارش عارضه‌هاست؛ هنوز رندر، متن فارسی و هاشور به موتور اصلی متصل نشده‌اند."
                }
            } catch (e: Exception) {
                runOnUiThread {
                    progress.visibility = android.view.View.GONE
                    result.text = "خطا در آزمایش: ${e.message}"
                }
            }
        }
    }
}
