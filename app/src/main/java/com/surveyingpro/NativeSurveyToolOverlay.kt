package com.surveyingpro

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View
import java.util.Locale
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Surveying Pro's proven PlotView drawing workflow hosted directly over the
 * active native uCAD viewport. Finished geometry is imported into uCAD as
 * vector LINE/LWPOLYLINE entities; this view is only the live touch/preview UI.
 */
class NativeSurveyToolOverlay(
    context: Context,
    private val boundsProvider: () -> DoubleArray?,
    private val importGeoJson: (String, String) -> String,
    private val status: (String) -> Unit
) : View(context) {

    enum class Tool { NONE, LINE, POLYLINE, COORDINATE }

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var tool = Tool.NONE
    private val vertices = mutableListOf<DoubleArray>()
    private var cursorX = 0f
    private var cursorY = 0f
    private var cursorVisible = false
    private var liveWorld: DoubleArray? = null
    private var startWorld: DoubleArray? = null
    private var snapBounds: DoubleArray? = null

    init {
        setBackgroundColor(Color.TRANSPARENT)
        isClickable = true
        isFocusable = true
        visibility = GONE
    }

    fun activateLine() = activate(Tool.LINE, "LINE فعال شد؛ نقطه شروع را انتخاب کن.")
    fun activatePolyline() = activate(Tool.POLYLINE, "POLYLINE فعال شد؛ رأس‌ها را یکی‌یکی انتخاب کن.")
    fun activateCoordinate() = activate(Tool.COORDINATE, "کروزر مختصات فعال شد؛ نشانگر را روی محل موردنظر حرکت بده.")

    private fun activate(next: Tool, message: String) {
        tool = next
        vertices.clear()
        startWorld = null
        cursorVisible = false
        liveWorld = null
        visibility = VISIBLE
        status(message)
        invalidate()
    }

    fun finish(closed: Boolean = false): Boolean {
        if (tool != Tool.POLYLINE && tool != Tool.LINE) return false
        if (vertices.size < 2) {
            status("برای ثبت مسیر حداقل دو رأس لازم است.")
            return false
        }
        val points = vertices.toMutableList()
        if (closed && points.size >= 3 && !same(points.first(), points.last())) {
            points.add(points.first())
        }
        val type = if (tool == Tool.LINE) "LINE" else "LWPOLYLINE"
        val coords = points.joinToString(",") { "[${it[0]},${it[1]},${it[2]}]" }
        val geometry = if (tool == Tool.LINE) {
            """{"type":"LineString","coordinates":[$coords]}"""
        } else {
            """{"type":"LineString","coordinates":[$coords]}"""
        }
        val geoJson = """{"type":"FeatureCollection","features":[{"type":"Feature","properties":{"layer":"Surveying Pro $type","entity":"$type"},"geometry":$geometry}]}"""
        val result = importGeoJson(geoJson, "Surveying Pro $type")
        val count = points.size
        val length = pathLength(points)
        if (!result.startsWith("ENTITY_VERIFIED:")) {
            // Fail closed: never discard the user's captured vertices when the
            // native drawing export cannot prove that the new vector exists.
            status(result.ifBlank { "ثبت $type هنوز در خروجی واقعی موتور تأیید نشده است؛ رأس‌ها حفظ شدند." })
            return false
        }
        vertices.clear()
        startWorld = null
        tool = Tool.NONE
        visibility = GONE
        status("$type در خروجی Drawing موتور تأیید شد؛ $count رأس، طول ${fmt(length)} متر.")
        return true
    }

    fun undo(): Boolean {
        if (tool != Tool.LINE && tool != Tool.POLYLINE) return false
        if (vertices.isEmpty()) return false
        vertices.removeAt(vertices.lastIndex)
        startWorld = vertices.lastOrNull()
        invalidate()
        status("آخرین رأس حذف شد؛ رأس‌های باقی‌مانده: ${vertices.size} | طول: ${fmt(pathLength(vertices))} متر")
        return true
    }

    fun cancel() {
        tool = Tool.NONE
        vertices.clear()
        startWorld = null
        cursorVisible = false
        visibility = GONE
        invalidate()
        status("فرمان ترسیم لغو شد؛ هیچ عارضه‌ای به نقشه اضافه نشد.")
    }

    private fun same(a: DoubleArray, b: DoubleArray) =
        kotlin.math.abs(a[0] - b[0]) < 1e-8 && kotlin.math.abs(a[1] - b[1]) < 1e-8

    private fun fmt(value: Double) = String.format(Locale.US, "%.3f", value)

    private fun pathLength(points: List<DoubleArray>): Double {
        var total = 0.0
        for (i in 1 until points.size) {
            total += hypot(points[i][0] - points[i - 1][0], points[i][1] - points[i - 1][1])
        }
        return total
    }

    private fun worldAt(x: Float, y: Float): DoubleArray? {
        val b = boundsProvider() ?: return null
        if (b.size < 4 || width <= 0 || height <= 0) return null
        // nativeVisibleWorld returns the viewport's [minX,minY,maxX,maxY].
        val minX = min(b[0], b[2])
        val maxX = max(b[0], b[2])
        val minY = min(b[1], b[3])
        val maxY = max(b[1], b[3])
        val px = (x / width).coerceIn(0f, 1f).toDouble()
        val py = (y / height).coerceIn(0f, 1f).toDouble()
        return doubleArrayOf(minX + px * (maxX - minX), maxY - py * (maxY - minY), 0.0)
    }

    private fun cursorWorld(x: Float, y: Float): DoubleArray? {
        val offset = if (tool == Tool.COORDINATE) 48f else 58f
        return worldAt(x, (y - offset * density).coerceIn(8f * density, height - 8f * density))
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                cursorX = event.x
                cursorY = (event.y - 58f * density).coerceIn(8f * density, height - 8f * density)
                cursorVisible = true
                liveWorld = cursorWorld(event.x, event.y)
                if (tool == Tool.COORDINATE && liveWorld != null) {
                    status("E ${fmt(liveWorld!![0])} m   N ${fmt(liveWorld!![1])} m")
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                val point = cursorWorld(event.x, event.y)
                if (point == null) {
                    status("محدوده مختصات بوم uCAD در دسترس نیست؛ نقطه ثبت نشد.")
                    return true
                }
                when (tool) {
                    Tool.LINE -> {
                        if (vertices.isEmpty()) {
                            vertices.add(point)
                            startWorld = point
                            status("LINE: نقطه شروع ثبت شد؛ نقطه انتهایی را انتخاب کن.")
                        } else {
                            vertices.add(point)
                            finish(false)
                        }
                    }
                    Tool.POLYLINE -> {
                        vertices.add(point)
                        startWorld = point
                        status("POLYLINE: رأس ${vertices.size} ثبت شد؛ طول تجمعی ${fmt(pathLength(vertices))} متر.")
                    }
                    Tool.COORDINATE -> status("مختصات: E ${fmt(point[0])} m | N ${fmt(point[1])} m")
                    else -> Unit
                }
                invalidate()
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> return true
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!cursorVisible) return
        val target = liveWorld
        val b = boundsProvider()
        fun toScreen(world: DoubleArray): Pair<Float, Float> {
            if (b == null || b.size < 4) return cursorX to cursorY
            val minX = min(b[0], b[2]); val maxX = max(b[0], b[2])
            val minY = min(b[1], b[3]); val maxY = max(b[1], b[3])
            val sx = ((world[0] - minX) / (maxX - minX).coerceAtLeast(1e-12) * width).toFloat()
            val sy = ((maxY - world[1]) / (maxY - minY).coerceAtLeast(1e-12) * height).toFloat()
            return sx to sy
        }
        if (tool == Tool.LINE || tool == Tool.POLYLINE) {
            val pathPoints = vertices.map { toScreen(it) }.toMutableList()
            if (target != null) pathPoints.add(cursorX to cursorY)
            if (pathPoints.size >= 2) {
                paint.color = Color.rgb(255, 196, 55)
                paint.strokeWidth = 3.2f * density
                paint.style = Paint.Style.STROKE
                paint.strokeCap = Paint.Cap.ROUND
                val path = Path().apply {
                    moveTo(pathPoints.first().first, pathPoints.first().second)
                    pathPoints.drop(1).forEach { lineTo(it.first, it.second) }
                }
                canvas.drawPath(path, paint)
                paint.style = Paint.Style.FILL
                val label = "L ${fmt(pathLength(vertices) + (if (vertices.isNotEmpty() && target != null) hypot(target[0]-vertices.last()[0], target[1]-vertices.last()[1]) else 0.0))} m"
                paint.textSize = 12f * density
                canvas.drawText(label, cursorX + 18f * density, cursorY - 18f * density, paint)
            }
        }
        if (tool == Tool.COORDINATE || tool == Tool.LINE || tool == Tool.POLYLINE) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2f * density
            paint.color = Color.rgb(0, 225, 190)
            canvas.drawCircle(cursorX, cursorY + 60f * density, 10f * density, paint)
            canvas.drawLine(cursorX + 15f * density, cursorY + 13f * density,
                cursorX + 15f * density, cursorY + 50f * density, paint)
            val arrow = Path().apply {
                moveTo(cursorX, cursorY)
                lineTo(cursorX + 25f * density, cursorY + 17f * density)
                lineTo(cursorX + 12f * density, cursorY + 19f * density)
                lineTo(cursorX + 8f * density, cursorY + 31f * density)
                close()
            }
            paint.style = Paint.Style.FILL
            canvas.drawPath(arrow, paint)
            paint.style = Paint.Style.STROKE
            paint.color = Color.WHITE
            canvas.drawCircle(cursorX + 15f * density, cursorY + 60f * density, 10f * density, paint)
        }
    }
}
