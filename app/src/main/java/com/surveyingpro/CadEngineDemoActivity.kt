package com.surveyingpro

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.hypot
import kotlin.math.max

/** CAD interaction learning prototype. This is not the proprietary GstarCAD engine. */
class CadEngineDemoActivity : Activity() {
    private lateinit var cadView: DemoCadView
    private lateinit var info: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(10, 16, 28))
            setPadding(8, 8, 8, 8)
        }
        root.addView(TextView(this).apply {
            text = "SURVEYING PRO  |  CAD ENGINE LAB"
            setTextColor(Color.WHITE); textSize = 17f
            gravity = Gravity.CENTER_VERTICAL; setPadding(12, 12, 12, 12)
        })
        val strip = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val tools = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        strip.addView(tools); root.addView(strip)
        info = TextView(this).apply {
            text = "نمونه آموزشی: LINE • POLYLINE • CIRCLE • BLOCK • TEXT"
            setTextColor(Color.rgb(175, 215, 230)); textSize = 12f; setPadding(8, 8, 8, 8)
        }
        root.addView(info)
        cadView = DemoCadView(this) { message -> runOnUiThread { info.text = message } }
        root.addView(cadView, LinearLayout.LayoutParams(-1, 0, 1f))
        fun tool(label: String, action: () -> Unit) {
            tools.addView(Button(this).apply {
                text = label; isAllCaps = false; textSize = 11f
                setTextColor(Color.WHITE); setBackgroundColor(Color.rgb(35, 83, 112))
                setOnClickListener { action() }
            }, LinearLayout.LayoutParams(-2, 44).apply { setMargins(3, 2, 3, 2) })
        }
        tool("انتخاب") { cadView.setMode(DemoCadView.Mode.SELECT) }
        tool("جابجایی نقشه") { cadView.setMode(DemoCadView.Mode.PAN) }
        tool("اندازه‌گیری") { cadView.setMode(DemoCadView.Mode.MEASURE) }
        tool("لایه‌ها") { showLayers() }
        tool("Zoom Extents") { cadView.fit() }
        tool("پاک‌کردن انتخاب") { cadView.clearSelection() }
        tool("بازگشت") { finish() }
        setContentView(root)
    }

    private fun showLayers() {
        val names = arrayOf("Survey", "Road", "Boundary", "Blocks", "Annotations")
        val enabled = cadView.layerVisibility()
        AlertDialog.Builder(this).setTitle("مدیریت لایه‌ها")
            .setMultiChoiceItems(names, enabled) { _, which, checked -> cadView.setLayer(names[which], checked) }
            .setPositiveButton("بستن", null).show()
    }

    private class DemoCadView(context: android.content.Context, val report: (String) -> Unit) : View(context) {
        enum class Mode { SELECT, PAN, MEASURE }
        private data class CadEntity(val layer: String, val kind: String, val pts: List<Pair<Float, Float>>, val text: String = "")
        private val entities = listOf(
            CadEntity("Road", "poly", listOf(-150f,-25f, 150f,-25f, 150f,25f,-150f,25f,-150f,-25f).chunked(2).map { it[0] to it[1] }),
            CadEntity("Boundary", "poly", listOf(-95f,-85f, 80f,-85f, 115f,95f,-70f,115f,-95f,-85f).chunked(2).map { it[0] to it[1] }),
            CadEntity("Survey", "line", listOf(-120f,0f, 110f,0f).chunked(2).map { it[0] to it[1] }),
            CadEntity("Survey", "line", listOf(0f,-120f, 0f,120f).chunked(2).map { it[0] to it[1] }),
            CadEntity("Blocks", "block", listOf(25f,30f, 65f,70f).chunked(2).map { it[0] to it[1] }),
            CadEntity("Blocks", "circle", listOf(-45f,35f, 18f,0f).chunked(2).map { it[0] to it[1] }),
            CadEntity("Annotations", "text", listOf(-145f,135f).chunked(2).map { it[0] to it[1] }, "CAD / SURVEY DEMO")
        )
        private val visible = mutableMapOf("Survey" to true, "Road" to true, "Boundary" to true, "Blocks" to true, "Annotations" to true)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var scale = 2.2f
        private var tx = 0f
        private var ty = 0f
        private var mode = Mode.PAN
        private var selected = -1
        private var measureStart: Pair<Float, Float>? = null
        private var lastX = 0f
        private var lastY = 0f
        private var moved = false
        private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                scale = (scale * detector.scaleFactor).coerceIn(0.35f, 12f)
                invalidate(); return true
            }
        })

        fun setMode(value: Mode) { mode = value; report("حالت ${if (value == Mode.MEASURE) "اندازه‌گیری" else if (value == Mode.SELECT) "انتخاب" else "جابجایی"} فعال است."); invalidate() }
        fun layerVisibility() = arrayOf("Survey", "Road", "Boundary", "Blocks", "Annotations").map { visible[it] == true }.toBooleanArray()
        fun setLayer(name: String, on: Boolean) { visible[name] = on; invalidate() }
        fun clearSelection() { selected = -1; measureStart = null; report("انتخاب و اندازه‌گیری پاک شد."); invalidate() }
        fun fit() { scale = 2.2f; tx = 0f; ty = 0f; invalidate(); report("Zoom Extents: کل نقشه در نما قرار گرفت.") }
        private fun sx(x: Float) = width / 2f + tx + x * scale
        private fun sy(y: Float) = height / 2f + ty - y * scale
        private fun world(x: Float, y: Float) = Pair((x - width / 2f - tx) / scale, -(y - height / 2f - ty) / scale)

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawColor(Color.rgb(13, 21, 34))
            paint.style = Paint.Style.STROKE; paint.strokeWidth = 1f; paint.color = Color.rgb(35, 49, 66)
            val step = max(20f, scale * 10f)
            var gx = (width / 2f + tx) % step
            while (gx < width) { canvas.drawLine(gx, 0f, gx, height.toFloat(), paint); gx += step }
            var gy = (height / 2f + ty) % step
            while (gy < height) { canvas.drawLine(0f, gy, width.toFloat(), gy, paint); gy += step }
            paint.color = Color.rgb(90, 110, 128); paint.strokeWidth = 1.5f
            canvas.drawLine(0f, height / 2f + ty, width.toFloat(), height / 2f + ty, paint)
            canvas.drawLine(width / 2f + tx, 0f, width / 2f + tx, height.toFloat(), paint)
            entities.forEachIndexed { index, e ->
                if (visible[e.layer] != true) return@forEachIndexed
                paint.style = Paint.Style.STROKE
                paint.color = when (e.layer) {
                    "Road" -> Color.rgb(235, 174, 68)
                    "Boundary" -> Color.rgb(65, 190, 130)
                    "Blocks" -> Color.rgb(175, 125, 235)
                    "Annotations" -> Color.WHITE
                    else -> Color.rgb(45, 180, 245)
                }
                paint.strokeWidth = if (index == selected) 3.5f else 2f
                when (e.kind) {
                    "line", "poly" -> {
                        val path = Path()
                        e.pts.forEachIndexed { i, p -> if (i == 0) path.moveTo(sx(p.first), sy(p.second)) else path.lineTo(sx(p.first), sy(p.second)) }
                        canvas.drawPath(path, paint)
                    }
                    "block" -> {
                        val a = e.pts[0]; val b = e.pts[1]
                        canvas.drawRect(sx(a.first), sy(b.second), sx(b.first), sy(a.second), paint)
                        canvas.drawLine(sx(a.first), sy(a.second), sx(b.first), sy(b.second), paint)
                    }
                    "circle" -> canvas.drawCircle(sx(e.pts[0].first), sy(e.pts[0].second), e.pts[1].first * scale, paint)
                    "text" -> { paint.style = Paint.Style.FILL; paint.textSize = 14f; canvas.drawText(e.text, sx(e.pts[0].first), sy(e.pts[0].second), paint) }
                }
                if (index == selected && e.kind != "text") {
                    paint.color = Color.WHITE; paint.style = Paint.Style.FILL
                    e.pts.forEach { canvas.drawCircle(sx(it.first), sy(it.second), 3.5f, paint) }
                }
            }
            paint.color = Color.rgb(0, 220, 195); paint.style = Paint.Style.FILL; paint.textSize = 12f
            canvas.drawText("CAD DEMO", 12f, 22f, paint)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            scaleDetector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { lastX = event.x; lastY = event.y; moved = false; return true }
                MotionEvent.ACTION_POINTER_DOWN -> return true
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.x - lastX; val dy = event.y - lastY
                    if (hypot(dx, dy) > 1f) moved = true
                    if (event.pointerCount == 1 && mode == Mode.PAN) { tx += dx; ty += dy }
                    lastX = event.x; lastY = event.y; invalidate(); return true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) return true
                    val p = world(event.x, event.y)
                    when (mode) {
                        Mode.SELECT -> {
                            selected = entities.indices.filter { visible[entities[it].layer] == true }
                                .minByOrNull { idx -> entities[idx].pts.minOf { hypot((sx(it.first)-event.x).toDouble(), (sy(it.second)-event.y).toDouble()) } } ?: -1
                            report(if (selected >= 0) "عارضه انتخاب شد: ${entities[selected].kind.uppercase()} روی لایه ${entities[selected].layer}" else "عارضه‌ای انتخاب نشد.")
                        }
                        Mode.MEASURE -> {
                            val start = measureStart
                            if (start == null) { measureStart = p; report("نقطه اول اندازه‌گیری ثبت شد؛ نقطه دوم را انتخاب کن.") }
                            else {
                                val d = hypot((p.first-start.first).toDouble(), (p.second-start.second).toDouble())
                                report("فاصله دو نقطه: ${"%.3f".format(d)} واحد نقشه")
                                measureStart = null
                            }
                        }
                        Mode.PAN -> Unit
                    }
                    invalidate(); return true
                }
            }
            return true
        }
    }
}
