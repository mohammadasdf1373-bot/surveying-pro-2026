package com.surveyingpro

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View
import com.ucad.mobile.NativeBridge
import java.util.Locale
import kotlin.math.hypot

/**
 * Surveying Pro touch/preview layer for the native uCAD DrawSession.
 * This class captures UI input only; the native CAD engine creates geometry.
 */
class NativeSurveyToolOverlay(
    context: Context,
    private val screenToWorldProvider: (Float, Float) -> DoubleArray?,
    private val worldToScreenProvider: (Double, Double) -> FloatArray?,
    private val nativeDynamicWorldPoints: () -> Array<DoubleArray>?,
    private val beginNativeDraw: (Int) -> Boolean,
    private val nativeDrawInput: (Int, Float, Float) -> String,
    private val finishNativeDraw: (Boolean) -> String,
    private val clearNativeDraw: () -> Unit,
    private val undoNativePoint: () -> Boolean,
    private val nativeLineFeatureCount: () -> Int,
    private val nativeLineFeatureSnapshot: () -> Array<String>?,
    private val verifyNativeLine: (Array<String>, Array<DoubleArray>) -> Boolean,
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
    private var baselineLineCount = -1
    private var baselineLineSnapshot: Array<String>? = null
    private var nativeSessionActive = false
    private var pendingVerification = false
    private var acceptedTapCount = 0
    private var lastNativeResponse = ""

    init {
        setBackgroundColor(Color.TRANSPARENT)
        isClickable = true
        isFocusable = true
        visibility = GONE
    }

    fun activateLine() = activate(Tool.LINE, NativeBridge.DRAW_LINE)
    fun activatePolyline() = activate(Tool.POLYLINE, NativeBridge.DRAW_POLYLINE)
    fun activateCoordinate() {
        if (pendingVerification) {
            status("نتیجهٔ LINE/POLYLINE قبلی هنوز تأیید نشده؛ ابتدا FINISH را دوباره بزن.")
            return
        }
        cancel()
        tool = Tool.COORDINATE
        visibility = VISIBLE
        cursorVisible = false
        status("کروزر مختصات فعال شد؛ نشانگر را روی محل موردنظر حرکت بده.")
        invalidate()
    }

    private fun activate(next: Tool, nativeTool: Int) {
        if (nativeSessionActive) clearNativeDraw()
        val before = nativeLineFeatureCount()
        val beforeSnapshot = nativeLineFeatureSnapshot()
        if (before < 0 || beforeSnapshot == null) {
            status("خروجی Drawing موتور برای ثبت خط قابل خواندن نیست؛ فرمان فعال نشد.")
            return
        }
        if (!beginNativeDraw(nativeTool)) {
            status("فرمان ${next.name} به DrawSession موتور uCAD فعال نشد.")
            return
        }
        tool = next
        vertices.clear()
        baselineLineCount = before
        baselineLineSnapshot = beforeSnapshot
        acceptedTapCount = 0
        lastNativeResponse = "TOOL_SELECTED"
        nativeSessionActive = true
        pendingVerification = false
        cursorVisible = false
        liveWorld = null
        visibility = VISIBLE
        bringToFront()
        requestFocus()
        status("DRAW_DIAG TOOL_SELECTED | tool=${next.name} | baselineLineFeatures=$before | overlay=${width}x$height | session=ACTIVE")
        invalidate()
    }

    /**
     * Finish is deliberately two-phase: send FINISH once, then verify the
     * exported native drawing. Failed verification keeps all captured vertices.
     */
    fun finish(closed: Boolean = false): Boolean {
        if (tool != Tool.POLYLINE && tool != Tool.LINE) return false
        if (vertices.size < 2) {
            status("برای ثبت مسیر حداقل دو رأس لازم است؛ رأس‌های فعلی: ${vertices.size}")
            return false
        }
        if (!pendingVerification) {
            if (!nativeSessionActive) {
                status("جلسهٔ DrawSession فعال نیست؛ رأس‌ها حفظ شدند.")
                return false
            }
            val result = finishNativeDraw(closed)
            if (result.startsWith("NATIVE_FINISH_ERROR:")) {
                status("$result | هیچ موفقیتی اعلام نشد؛ رأس‌ها حفظ شدند.")
                return false
            }
            nativeSessionActive = false
            pendingVerification = true
        }

        val captured = vertices.map { doubleArrayOf(it[0], it[1]) }
        val expected = if (closed && captured.size >= 3) {
            (captured + listOf(doubleArrayOf(captured.first()[0], captured.first()[1]))).toTypedArray()
        } else captured.toTypedArray()
        val beforeCount = baselineLineCount
        val afterCount = nativeLineFeatureCount()
        val snapshot = baselineLineSnapshot
        if (snapshot == null) {
            status("DRAW_DIAG VERIFY_FAILED | baseline snapshot unavailable | رأس‌ها حفظ شدند.")
            return false
        }
        val verified = verifyNativeLine(snapshot, expected)
        if (!verified) {
            val expectedText = expected.joinToString("; ") { "${fmt(it[0])},${fmt(it[1])}" }
            status("DRAW_DIAG VERIFY_FAILED | tool=$tool | taps=$acceptedTapCount | before=$beforeCount | after=$afterCount | expected=[$expectedText] | last=$lastNativeResponse | رأس‌ها حفظ شدند؛ FINISH را دوباره بزن.")
            return false
        }

        val completedTool = tool
        val count = vertices.size
        val length = pathLength(vertices)
        vertices.clear()
        tool = Tool.NONE
        baselineLineCount = -1
        baselineLineSnapshot = null
        pendingVerification = false
        nativeSessionActive = false
        cursorVisible = false
        liveWorld = null
        visibility = GONE
        status("DRAW_DIAG ENTITY_CONFIRMED | tool=$completedTool | vertices=$count | lineFeatures=$beforeCount->$afterCount | length=${fmt(length)}m | taps=$acceptedTapCount")
        invalidate()
        return true
    }

    fun hasPendingVerification(): Boolean = pendingVerification

    fun undo(): Boolean {
        if (tool != Tool.LINE && tool != Tool.POLYLINE) return false
        if (pendingVerification || !nativeSessionActive || vertices.isEmpty()) {
            status("در این مرحله امکان Undo رأس وجود ندارد؛ وضعیت ترسیم حفظ شده است.")
            return false
        }
        if (!undoNativePoint()) {
            status("فرمان Undo به DrawSession نرسید؛ رأس‌ها تغییر نکردند.")
            return false
        }
        vertices.removeAt(vertices.lastIndex)
        invalidate()
        status("آخرین رأس در موتور uCAD برگشت داده شد؛ رأس‌های باقی‌مانده: ${vertices.size} | طول: ${fmt(pathLength(vertices))} متر")
        return true
    }

    fun cancel() {
        if (pendingVerification) {
            status("FINISH قبلاً به موتور ارسال شده اما موجودیت هنوز تأیید نشده؛ رأس‌ها حفظ شدند تا نتیجه بررسی شود.")
            return
        }
        if (nativeSessionActive) clearNativeDraw()
        nativeSessionActive = false
        pendingVerification = false
        baselineLineCount = -1
        baselineLineSnapshot = null
        tool = Tool.NONE
        vertices.clear()
        cursorVisible = false
        liveWorld = null
        visibility = GONE
        invalidate()
        status("جلسهٔ ترسیم native لغو شد؛ هندسهٔ تأییدنشده‌ای به‌عنوان موفقیت گزارش نشد.")
    }

    private fun nativeFailed(response: String): Boolean {
        val lower = response.lowercase(Locale.ROOT)
        return response.startsWith("NATIVE_INPUT_ERROR:") || response.startsWith("NATIVE_FINISH_ERROR:")
            || lower.contains("error") || lower.contains("failed")
            || response.contains("خطا") || response.contains("ناموفق")
    }

    private fun fmt(value: Double) = String.format(Locale.US, "%.3f", value)

    private fun pathLength(points: List<DoubleArray>): Double {
        var total = 0.0
        for (i in 1 until points.size) {
            total += hypot(points[i][0] - points[i - 1][0], points[i][1] - points[i - 1][1])
        }
        return total
    }

    private fun cursorScreenY(y: Float): Float =
        (y - 58f * density).coerceIn(8f * density, (height - 8f * density).coerceAtLeast(8f * density))

    private fun worldAt(x: Float, y: Float): DoubleArray? {
        if (width <= 0 || height <= 0 || !x.isFinite() || !y.isFinite()) return null
        return screenToWorldProvider(x, y)?.takeIf {
            it.size >= 2 && it[0].isFinite() && it[1].isFinite()
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.pointerCount > 1 || event.actionMasked == MotionEvent.ACTION_POINTER_DOWN
            || event.actionMasked == MotionEvent.ACTION_POINTER_UP) return true

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                cursorX = event.x
                cursorY = cursorScreenY(event.y)
                cursorVisible = true
                liveWorld = worldAt(cursorX, cursorY)
                if (nativeSessionActive && (tool == Tool.LINE || tool == Tool.POLYLINE)) {
                    val response = nativeDrawInput(NativeBridge.DRAW_INPUT_HOVER, cursorX, cursorY)
                    if (nativeFailed(response)) status(response)
                }
                if (tool == Tool.COORDINATE && liveWorld != null) {
                    status("E ${fmt(liveWorld!![0])} m   N ${fmt(liveWorld!![1])} m")
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                val x = event.x
                val y = cursorScreenY(event.y)
                var point = worldAt(x, y)
                if (point == null && tool != Tool.COORDINATE) {
                    status("تبدیل مختصات با Viewport واقعی uCAD ناموفق بود؛ نقطه ثبت نشد.")
                    return true
                }
                when (tool) {
                    Tool.LINE, Tool.POLYLINE -> {
                        if (!nativeSessionActive || pendingVerification) {
                            status("DrawSession برای دریافت رأس جدید فعال نیست.")
                            return true
                        }
                        val hover = nativeDrawInput(NativeBridge.DRAW_INPUT_HOVER, x, y)
                        lastNativeResponse = if (hover.isBlank()) "HOVER_OK" else hover
                        if (nativeFailed(hover)) {
                            status(hover)
                            return true
                        }
                        // Native hover runs the engine's SnapCursor. Capture its projected
                        // endpoints and invert them back to world coordinates so the
                        // verifier compares the actual snapped CAD vertices, not raw finger XY.
                        val snapped = nativeDynamicWorldPoints()
                        if (snapped != null && snapped.size >= 2) {
                            val rawPoint = point!!
                            val previous = vertices.lastOrNull()
                            if (previous != null) {
                                val directCost = hypot(previous[0] - snapped[0][0], previous[1] - snapped[0][1]) +
                                    hypot(rawPoint[0] - snapped[1][0], rawPoint[1] - snapped[1][1])
                                val reverseCost = hypot(previous[0] - snapped[1][0], previous[1] - snapped[1][1]) +
                                    hypot(rawPoint[0] - snapped[0][0], rawPoint[1] - snapped[0][1])
                                if (directCost <= reverseCost) {
                                    vertices[vertices.lastIndex] = snapped[0]
                                    point = snapped[1]
                                } else {
                                    vertices[vertices.lastIndex] = snapped[1]
                                    point = snapped[0]
                                }
                            } else {
                                point = if (hypot(rawPoint[0] - snapped[0][0], rawPoint[1] - snapped[0][1]) <=
                                    hypot(rawPoint[0] - snapped[1][0], rawPoint[1] - snapped[1][1])) snapped[0] else snapped[1]
                            }
                        }
                        if (point == null) {
                            status("مختصات رأس از SnapCursor موتور uCAD قابل بازیابی نبود؛ رأس ثبت نشد.")
                            return true
                        }
                        val tap = nativeDrawInput(NativeBridge.DRAW_INPUT_TAP, x, y)
                        lastNativeResponse = if (tap.isBlank()) "TAP_OK" else tap
                        if (nativeFailed(tap)) {
                            status("$tap | رأس به فهرست موقت اضافه نشد.")
                            return true
                        }
                        vertices.add(point)
                        acceptedTapCount++
                        status("DRAW_DIAG TAP_ACCEPTED | tool=$tool | tap=$acceptedTapCount | screen=${fmt(x.toDouble())},${fmt(y.toDouble())} | world=${fmt(point!![0])},${fmt(point!![1])} | vertices=${vertices.size} | length=${fmt(pathLength(vertices))}m | native=${if (tap.isBlank()) "OK" else tap}")
                        if (tool == Tool.LINE && vertices.size == 2) finish(false)
                    }
                    Tool.COORDINATE -> if (point != null) status("مختصات: E ${fmt(point[0])} m | N ${fmt(point[1])} m")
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
        fun toScreen(world: DoubleArray): Pair<Float, Float> {
            val p = worldToScreenProvider(world[0], world[1])
            return if (p != null && p.size >= 2 && p[0].isFinite() && p[1].isFinite())
                p[0] to p[1] else cursorX to cursorY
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
                val extra = if (vertices.isNotEmpty() && target != null)
                    hypot(target[0] - vertices.last()[0], target[1] - vertices.last()[1]) else 0.0
                paint.textSize = 12f * density
                canvas.drawText("L ${fmt(pathLength(vertices) + extra)} m",
                    cursorX + 18f * density, cursorY - 18f * density, paint)
            }
        }
        if (tool == Tool.COORDINATE || tool == Tool.LINE || tool == Tool.POLYLINE) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2f * density
            paint.color = Color.rgb(0, 225, 190)
            canvas.drawCircle(cursorX, cursorY + 60f * density, 10f * density, paint)
            canvas.drawLine(cursorX + 15f * density, cursorY + 13f * density,
                cursorX + 15f * density, cursorY + 50f * density, paint)
            paint.color = Color.WHITE
            canvas.drawCircle(cursorX + 15f * density, cursorY + 60f * density, 10f * density, paint)
        }
    }
}
