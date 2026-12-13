package com.surveyingpro

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log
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
        root.addView(Button(this).apply {
            text = "۴) اجرای آزمون خودکار DXF نمونه"
            setOnClickListener { runAutomatedSmokeTest() }
        })
        setContentView(root)
        showLoadReport()
        report.post { runAutomatedSmokeTest() }
    }

    private fun showLoadReport() {
        val abi = android.os.Build.SUPPORTED_ABIS.joinToString()
        val nativeDir = applicationInfo.nativeLibraryDir
        val lib = File(nativeDir, "libsurveying_qcad.so")
        report.text = buildString {
            appendLine("معماری گوشی: $abi")
            appendLine("مسیر کتابخانه‌ها: $nativeDir")
            appendLine("فایل کتابخانه: ${lib.exists()} (${lib.length()} bytes)")
            appendLine("بارگذاری توسط Android linker: ${QcadNative.loaded}")
            if (!QcadNative.loaded) {
                appendLine("خطای بارگذاری:")
                appendLine(QcadNative.loadError ?: "نامشخص")
            }
            if (initialized) appendLine("وضعیت Qt/QCAD: راه‌اندازی موفق")
        }
    }

    private fun initializeQcad(): Boolean {
        if (!QcadNative.loaded) {
            showLoadReport()
            return false
        }
        if (initialized) return true
        report.text = "در حال راه‌اندازی Qt و هسته QCAD..."
        return try {
            initialized = QcadNative.initializeNative()
            initialized
        } catch (t: Throwable) {
            report.text = "خطای راه‌اندازی:\\n" + Log.getStackTraceString(t)
            Log.e("QCAD_SMOKE_RESULT", "INITIALIZE_EXCEPTION", t)
            false
        }
    }

    private fun runAutomatedSmokeTest() {
        if (!QcadNative.loaded) {
            val msg = "LOAD_FAILED: ${QcadNative.loadError}"
            report.text = msg
            Log.e("QCAD_SMOKE_RESULT", msg)
            return
        }
        if (!initializeQcad()) {
            val msg = "INITIALIZE_FAILED"
            report.text = msg
            Log.e("QCAD_SMOKE_RESULT", msg)
            return
        }
        report.text = "کتابخانه بارگذاری شد؛ در حال واردکردن DXF نمونه با QCAD..."
        Thread {
            try {
                val input = File(cacheDir, "qcad_smoke.dxf")
                assets.open("qcad_smoke.dxf").use { src ->
                    input.outputStream().use { dst -> src.copyTo(dst) }
                }
                val output = File(cacheDir, "qcad_smoke_geometry.jsonl")
                val result = QcadNative.importToFile(input.absolutePath, output.absolutePath)
                val success = result.contains("\"ok\":true") && output.exists() && output.length() > 0
                val msg = "IMPORT_${if (success) "PASS" else "FAIL"} result=$result inputBytes=${input.length()} outputBytes=${if (output.exists()) output.length() else 0}"
                Log.i("QCAD_SMOKE_RESULT", msg)
                runOnUiThread { report.text = msg }
            } catch (t: Throwable) {
                val msg = "IMPORT_EXCEPTION: ${Log.getStackTraceString(t)}"
                Log.e("QCAD_SMOKE_RESULT", msg, t)
                runOnUiThread { report.text = msg }
            }
        }.start()
    }

    private fun chooseDxf() {
        if (!QcadNative.loaded) {
            showLoadReport()
            return
        }
        if (!initialized && !initializeQcad()) return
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
        report.text = "در حال اجرای واردکنندهٔ QCAD..."
        Thread {
            try {
                val input = File(cacheDir, "qcad_test_input.dxf")
                contentResolver.openInputStream(uri)!!.use { src ->
                    input.outputStream().use { dst -> src.copyTo(dst) }
                }
                val geometry = File(cacheDir, "qcad_geometry.jsonl")
                val result = QcadNative.importToFile(input.absolutePath, geometry.absolutePath)
                val details = "گزارش واردکننده: $result\\nحجم DXF: ${input.length()} بایت\\nحجم هندسه: ${if (geometry.exists()) geometry.length() else 0} بایت"
                runOnUiThread { report.text = details }
            } catch (t: Throwable) {
                runOnUiThread { report.text = "خطای واردکننده:\\n" + Log.getStackTraceString(t) }
            }
        }.start()
    }
}
