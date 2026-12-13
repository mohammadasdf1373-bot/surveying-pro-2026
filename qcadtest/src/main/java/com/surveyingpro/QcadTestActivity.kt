package com.surveyingpro

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File

class QcadTestActivity : Activity() {
    private lateinit var report: TextView
    private var initialized = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 24, 20, 20)
            setBackgroundColor(0xFF101827.toInt())
        }
        val title = TextView(this).apply {
            text = "آزمایش مستقل موتور واقعی QCAD"
            textSize = 21f
            setTextColor(0xFFFFFFFF.toInt())
        }
        root.addView(title)
        report = TextView(this).apply {
            textSize = 14f
            setTextColor(0xFFE2EDF8.toInt())
            setPadding(0, 20, 0, 20)
        }
        root.addView(ScrollView(this).apply { addView(report) },
            LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(Button(this).apply {
            text = "۱) بررسی بارگذاری کتابخانه‌های QCAD"
            setOnClickListener { showLoadReport() }
        })
        root.addView(Button(this).apply {
            text = "۲) راه‌اندازی Qt و هسته QCAD"
            setOnClickListener { initializeQcad() }
        })
        root.addView(Button(this).apply {
            text = "۳) انتخاب DXF و استخراج هندسه با QCAD"
            setOnClickListener { chooseDxf() }
        })
        setContentView(root)
        showLoadReport()
    }

    private fun showLoadReport() {
        val abi = android.os.Build.SUPPORTED_ABIS.joinToString()
        val nativeDir = applicationInfo.nativeLibraryDir
        val lib = File(nativeDir, "libsurveying_qcad.so")
        report.text = buildString {
            appendLine("معماری گوشی: $abi")
            appendLine("مسیر کتابخانه‌های استخراج‌شده: $nativeDir")
            appendLine("فایل در مسیر استخراج‌شده: ${lib.exists()} (${lib.length()} bytes)")
            appendLine("بارگذاری واقعی توسط Android linker: ${QcadNative.loaded}")
            appendLine()
            if (QcadNative.loaded) {
                appendLine("نتیجه: کتابخانه اصلی و وابستگی‌های مستقیم آن بارگذاری شدند.")
                appendLine("نکته: در حالت بارگذاری مستقیم از APK، نبود فایل در مسیر استخراج‌شده طبیعی است.")
            } else {
                appendLine("خطای دقیق بارگذاری:")
                appendLine(QcadNative.loadError ?: "نامشخص")
            }
            if (initialized) appendLine("وضعیت Qt/QCAD: راه‌اندازی موفق")
        }
    }

    private fun initializeQcad() {
        if (!QcadNative.loaded) {
            showLoadReport()
            return
        }
        if (initialized) {
            report.text = "Qt/QCAD قبلاً راه‌اندازی شده است. اکنون می‌توانی فایل DXF را آزمایش کنی."
            return
        }
        report.text = "در حال راه‌اندازی Qt و هسته QCAD روی نخ اصلی Android..."
        // QCoreApplication must be created on Android's main/UI thread.
        try {
            initialized = QcadNative.initializeNative()
            report.text = if (initialized) {
                "موفق: QCoreApplication و هسته QCAD راه‌اندازی شدند."
            } else {
                "ناموفق: initializeNative مقدار false برگرداند."
            }
        } catch (t: Throwable) {
            report.text = "خطای راه‌اندازی:\\n" + android.util.Log.getStackTraceString(t)
        }
    }

    private fun chooseDxf() {
        if (!QcadNative.loaded) {
            showLoadReport()
            return
        }
        if (!initialized) {
            report.text = "ابتدا گزینه ۲ را اجرا کن تا Qt/QCAD راه‌اندازی شود."
            return
        }
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/dxf", "application/octet-stream", "text/plain"))
        }, 501)
    }

    @Deprecated("Deprecated Android callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 501 || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        report.text = "در حال کپی DXF و اجرای واردکنندهٔ واقعی QCAD..."
        Thread {
            try {
                val input = File(cacheDir, "qcad_test_input.dxf")
                contentResolver.openInputStream(uri)!!.use { src ->
                    input.outputStream().use { dst -> src.copyTo(dst) }
                }
                val geometry = File(cacheDir, "qcad_geometry.jsonl")
                val result = QcadNative.importToFile(input.absolutePath, geometry.absolutePath)
                val details = buildString {
                    appendLine("گزارش واردکننده: $result")
                    appendLine("حجم DXF ورودی: ${input.length()} بایت")
                    appendLine("فایل هندسه ساخته شد: ${geometry.exists()}")
                    appendLine("حجم خروجی هندسه: ${if (geometry.exists()) geometry.length() else 0} بایت")
                    if (geometry.exists()) appendLine("مسیر خروجی: ${geometry.absolutePath}")
                }
                runOnUiThread { report.text = details }
            } catch (t: Throwable) {
                runOnUiThread { report.text = "خطای اجرای واردکننده:\\n" + android.util.Log.getStackTraceString(t) }
            }
        }.start()
    }
}
