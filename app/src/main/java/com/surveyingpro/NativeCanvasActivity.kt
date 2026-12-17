package com.surveyingpro

import android.app.Activity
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
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * First clean entry point for the rebuilt native-only drawing workspace.
 *
 * The old MainActivity/PlotView workflow is deliberately not mounted here.
 * NativeCadCanvasView is the only map surface in this activity.
 */
class NativeCanvasActivity : Activity(), NativeCadCanvasView.Listener {

    private lateinit var canvas: NativeCadCanvasView
    private lateinit var status: TextView
    private lateinit var openFileButton: Button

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
            setPadding(dp(14), dp(8), dp(8), dp(8))
            background = rounded(Color.rgb(19, 34, 52), Color.rgb(37, 75, 101))
        }

        val title = TextView(this).apply {
            text = "SURVEYING PRO"
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            letterSpacing = 0.06f
        }
        header.addView(title, LinearLayout.LayoutParams(0, dp(48), 1f))

        openFileButton = Button(this).apply {
            text = "OPEN FILE"
            textSize = 13f
            isAllCaps = false
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = rounded(Color.rgb(0, 130, 166), Color.rgb(57, 190, 202))
            setPadding(dp(14), 0, dp(14), 0)
            setOnClickListener { chooseDrawingFile() }
        }
        header.addView(openFileButton, LinearLayout.LayoutParams(-2, dp(44)))
        root.addView(header, LinearLayout.LayoutParams(-1, -2))

        status = TextView(this).apply {
            text = "برای بازکردن نقشه، OPEN FILE را انتخاب کن."
            textSize = 12f
            setTextColor(Color.rgb(183, 210, 224))
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = rounded(Color.rgb(17, 29, 44), Color.rgb(34, 58, 78))
        }
        root.addView(status, LinearLayout.LayoutParams(-1, dp(40)).apply {
            topMargin = dp(7)
            bottomMargin = dp(7)
        })

        val mapFrame = FrameLayout(this).apply {
            background = rounded(Color.rgb(7, 12, 20), Color.rgb(28, 48, 66))
            clipToOutline = true
        }
        canvas = NativeCadCanvasView(this, this)
        mapFrame.addView(canvas, FrameLayout.LayoutParams(-1, -1))
        root.addView(mapFrame, LinearLayout.LayoutParams(-1, 0, 1f))

        setContentView(root)
    }

    private fun chooseDrawingFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf(
                "application/acad",
                "application/dxf",
                "application/octet-stream",
                "application/x-dwg",
                "image/vnd.dwg"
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
        } catch (_: SecurityException) {
            // Some document providers grant a transient read permission only.
        }
        val displayName = queryDisplayName(uri) ?: "drawing"
        status.text = "در حال بازکردن $displayName در موتور native uCAD…"
        canvas.openDrawing(uri, displayName)
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    override fun onStatus(message: String) {
        if (::status.isInitialized) status.text = message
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

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun rounded(fill: Int, stroke: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(11).toFloat()
            setStroke(dp(1), stroke)
        }
}
