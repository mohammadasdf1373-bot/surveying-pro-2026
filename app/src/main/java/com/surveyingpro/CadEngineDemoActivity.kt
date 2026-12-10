package com.surveyingpro

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File
import com.surveyingpro.cad.CadView
import com.surveyingpro.cad.DxfStreamReader

/**
 * Production CAD workspace.
 *
 * Unlike the original learning prototype, this screen uses Surveying Pro's
 * streaming DXF reader and indexed CAD renderer. It never reads the complete
 * DXF into a String and keeps the existing Surveying Pro drawing/import tools
 * in MainActivity untouched.
 */
class CadEngineDemoActivity : Activity() {
    private lateinit var cadView: CadView
    private lateinit var info: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(8, 8, 8, 8)
            setBackgroundColor(Color.rgb(10, 16, 28))
        }

        root.addView(TextView(this).apply {
            text = "SURVEYING PRO  |  FAST DWG CAD"
            textSize = 17f
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(Color.WHITE)
            setPadding(12, 12, 12, 12)
        })

        val toolbarScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
        }
        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        toolbarScroll.addView(toolbar)
        root.addView(toolbarScroll, LinearLayout.LayoutParams(-1, -2))

        info = TextView(this).apply {
            text = "آماده | فایل DXF را باز کن؛ برای جابه‌جایی یک انگشت و برای زوم دو انگشت"
            setTextColor(Color.rgb(175, 215, 230))
            textSize = 12f
            setPadding(8, 8, 8, 8)
        }
        root.addView(info, LinearLayout.LayoutParams(-1, -2))

        cadView = CadView(this)
        root.addView(cadView, LinearLayout.LayoutParams(-1, 0, 1f))

        fun tool(label: String, action: () -> Unit) {
            toolbar.addView(Button(this).apply {
                text = label
                isAllCaps = false
                textSize = 11f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.rgb(35, 83, 112))
                setOnClickListener { action() }
            }, LinearLayout.LayoutParams(-2, 44).apply {
                setMargins(3, 2, 3, 2)
            })
        }

        tool("باز کردن DXF") { openDxf() }
        tool("آزمایش واردکننده QCAD") { pickQcadFile() }
        tool("لایه‌ها") { showLayers() }
        tool("نمایش کامل") {
            cadView.fitDrawing()
            info.text = "نمای کامل عوارض قابل‌نمایش"
        }
        tool("نقشه جدید") { confirmNewMap() }
        tool("بازگشت") { finish() }

        setContentView(root)
    }

    private fun openDxf() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf("application/dxf", "application/octet-stream", "text/plain")
            )
        }
        startActivityForResult(intent, REQUEST_OPEN_DXF)
    }

    @Deprecated("Deprecated in Android API, retained for compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_QCAD_PROBE && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            runQcadProbe(uri)
            return
        }
        if (requestCode != REQUEST_OPEN_DXF || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        info.text = "در حال خواندن DXF به‌صورت جریانی..."

        Thread({
            try {
                contentResolver.openInputStream(uri)?.use { input ->
                    DxfStreamReader.read(
                        input,
                        onEntity = { entity -> cadView.addEntity(entity) },
                        onProgress = { pairCount ->
                            runOnUiThread {
                                info.text = "در حال پردازش فایل DXF... " + pairCount + " خط داده"
                            }
                        }
                    )
                } ?: throw IllegalStateException("امکان خواندن فایل وجود ندارد")

                runOnUiThread {
                    val count = cadView.entityCount()
                    cadView.fitDrawing()
                    info.text = if (count > 0) {
                        "$count عارضه در محیط CAD بارگذاری شد."
                    } else {
                        "عارضه پشتیبانی‌شده‌ای پیدا نشد. فرمت ASCII DXF را بررسی کن."
                    }
                }
            } catch (error: Exception) {
                runOnUiThread {
                    info.text = "خطا در ورود DXF: " + (error.message ?: "نامشخص")
                    Toast.makeText(this, info.text, Toast.LENGTH_LONG).show()
                }
            }
        }, "surveying-dxf-stream-import").start()
    }


    private fun pickQcadFile() {
        if (!QcadNative.isAvailable()) {
            info.text = "موتور QCAD در این نسخه در دسترس نیست: " + QcadNative.unavailableReason()
            return
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/dxf", "application/octet-stream", "text/plain"))
        }
        startActivityForResult(intent, REQUEST_QCAD_PROBE)
    }

    private fun runQcadProbe(uri: android.net.Uri) {
        info.text = "در حال راه‌اندازی هسته QCAD..."
        try {
            // QCoreApplication must be created on Android's main/UI thread.
            if (!QcadNative.initializeNative()) {
                info.text = "راه‌اندازی هسته Qt/QCAD ناموفق بود."
                return
            }
        } catch (error: Throwable) {
            info.text = "خطای راه‌اندازی QCAD: " + (error.message ?: error.javaClass.simpleName)
            return
        }

        Thread({
            try {
                val file = File(cacheDir, "qcad_probe_input.dxf")
                contentResolver.openInputStream(uri)?.use { input ->
                    file.outputStream().use { output -> input.copyTo(output) }
                } ?: throw IllegalStateException("امکان خواندن فایل انتخاب‌شده وجود ندارد")
                val report = QcadNative.importProbe(file.absolutePath)
                runOnUiThread {
                    info.text = "نتیجه هسته واقعی QCAD: " + report
                }
            } catch (error: Throwable) {
                runOnUiThread {
                    info.text = "خطای اجرای QCAD: " + (error.message ?: error.javaClass.simpleName)
                }
            }
        }, "surveying-qcad-import-probe").start()
    }

    private fun showLayers() {
        val layers = cadView.availableLayers()
        if (layers.isEmpty()) {
            Toast.makeText(this, "هنوز لایه‌ای وارد نشده است.", Toast.LENGTH_SHORT).show()
            return
        }
        val checked = BooleanArray(layers.size) { index ->
            cadView.isLayerVisible(layers[index])
        }
        AlertDialog.Builder(this)
            .setTitle("مدیریت لایه‌های DXF")
            .setMultiChoiceItems(layers.toTypedArray(), checked) { _, which, visible ->
                cadView.setLayerVisibility(layers[which], visible)
            }
            .setNeutralButton("روشن‌کردن همه") { _, _ ->
                layers.forEach { cadView.setLayerVisibility(it, true) }
            }
            .setPositiveButton("بستن", null)
            .show()
    }

    private fun confirmNewMap() {
        AlertDialog.Builder(this)
            .setTitle("نقشه جدید")
            .setMessage("تمام عوارض واردشده در این محیط پاک می‌شوند. ادامه می‌دهی؟")
            .setNegativeButton("انصراف", null)
            .setPositiveButton("پاک‌کردن نقشه") { _, _ ->
                cadView.clearDrawing()
                info.text = "نقشه جدید آماده است."
            }
            .show()
    }

    companion object {
        private const val REQUEST_OPEN_DXF = 4107
        private const val REQUEST_QCAD_PROBE = 4108
    }
}
