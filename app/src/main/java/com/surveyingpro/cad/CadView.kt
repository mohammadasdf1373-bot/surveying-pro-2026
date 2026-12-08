package com.surveyingpro.cad

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * CAD renderer. Geometry is transformed in Double precision before converting to
 * Canvas floats; this avoids losing detail when zooming into large survey coordinates.
 */
class CadView(context: Context) : View(context) {
    private val store = GeometryStore()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(220, 225, 230)
        style = Paint.Style.STROKE
        strokeWidth = 1.4f
    }
    private var centerX = 0.0
    private var centerY = 0.0
    private var scale = 1.0
    private var lastX = 0f
    private var lastY = 0f
    private var dragging = false
    private val layerVisibility = HashMap<String, Boolean>()

    fun availableLayers(): List<String> = store.all().asSequence()
        .map { it.layer }.filter { it.isNotBlank() }.distinct().sorted().toList()

    fun isLayerVisible(layer: String): Boolean = layerVisibility[layer] != false

    fun setLayerVisibility(layer: String, visible: Boolean) {
        layerVisibility[layer] = visible
        invalidate()
    }

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            // Keep the world coordinate under the pinch focus fixed.
            val anchorX = screenToWorldX(detector.focusX)
            val anchorY = screenToWorldY(detector.focusY)
            scale = (scale * detector.scaleFactor).coerceIn(1e-10, 1e10)
            centerX = anchorX - (detector.focusX.toDouble() - width / 2.0) / scale
            centerY = anchorY + (detector.focusY.toDouble() - height / 2.0) / scale
            invalidate()
            return true
        }
    })

    fun addEntity(entity: CadEntity) {
        store.add(entity)
        postInvalidateOnAnimation()
    }

    fun clearDrawing() {
        store.clear()
        layerVisibility.clear()
        centerX = 0.0
        centerY = 0.0
        scale = 1.0
        invalidate()
    }

    fun entityCount() = store.size()

    fun fitDrawing() {
        val target = store.fitTarget() ?: return
        centerX = target[0]
        centerY = target[1]
        scale = (min(width.toDouble(), height.toDouble()) / (target[2] * 2.4)).coerceIn(1e-10, 1e10)
        invalidate()
    }

    private fun screenToWorldX(x: Float) = centerX + (x.toDouble() - width / 2.0) / scale
    private fun screenToWorldY(y: Float) = centerY - (y.toDouble() - height / 2.0) / scale
    private fun worldToScreenX(x: Double) = ((x - centerX) * scale + width / 2.0).toFloat()
    private fun worldToScreenY(y: Double) = (height / 2.0 - (y - centerY) * scale).toFloat()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.rgb(17, 21, 27))
        if (width <= 0 || height <= 0) return

        // A tiny world-space margin prevents hairline entities on the viewport edge
        // from disappearing due to rounding in the spatial-index query.
        val margin = 2.0 / scale
        val halfW = width / 2.0 / scale
        val halfH = height / 2.0 / scale
        val visible = store.query(
            WorldRect(centerX - halfW - margin, centerY - halfH - margin,
                centerX + halfW + margin, centerY + halfH + margin)
        )

        for (entity in visible) {
            if (!isLayerVisible(entity.layer)) continue
            paint.color = entity.colorArgb ?: Color.rgb(220, 225, 230)
            paint.strokeWidth = 1.4f
            paint.style = Paint.Style.STROKE

            if (entity.vertexCount == 1) {
                canvas.drawCircle(worldToScreenX(entity.xy[0]), worldToScreenY(entity.xy[1]), 3.0f, paint)
                continue
            }

            val boundary = buildScreenPath(entity.xy, entity.closed)
            if (entity.hatchLoops.isNotEmpty()) {
                drawHatch(canvas, entity, boundary)
            } else {
                canvas.drawPath(boundary, paint)
            }
        }
    }

    private fun buildScreenPath(coords: DoubleArray, closed: Boolean): Path {
        val path = Path()
        if (coords.size < 2) return path
        path.moveTo(worldToScreenX(coords[0]), worldToScreenY(coords[1]))
        var i = 2
        while (i + 1 < coords.size) {
            path.lineTo(worldToScreenX(coords[i]), worldToScreenY(coords[i + 1]))
            i += 2
        }
        if (closed) path.close()
        return path
    }

    private fun drawHatch(canvas: Canvas, entity: CadEntity, outerBoundary: Path) {
        val fillPath = Path()
        fillPath.fillType = Path.FillType.EVEN_ODD
        val loops = entity.hatchLoops
        for (loop in loops) {
            if (loop.size >= 6) fillPath.addPath(buildScreenPath(loop, true))
        }

        if (entity.hatchSolid) {
            paint.style = Paint.Style.FILL
            canvas.drawPath(fillPath, paint)
        } else {
            drawPatternLines(canvas, entity)
        }
        // Always draw the hatch boundary above its fill/pattern.
        paint.style = Paint.Style.STROKE
        canvas.drawPath(outerBoundary, paint)
    }

    /**
     * Draws parallel hatch lines clipped to polygon loops using even/odd edge
     * intersections. This handles the common single- and multi-loop DXF hatch case.
     */
    /**
     * Render the actual DXF pattern definition (all line families, offsets and
     * dash arrays). The lightweight single-angle renderer is retained only for
     * legacy HATCH records that contain no group-78 pattern definitions.
     */
    private fun drawPatternLines(canvas: Canvas, entity: CadEntity) {
        val loops = entity.hatchLoops
        if (loops.isEmpty()) return
        paint.style = Paint.Style.STROKE

        if (entity.hatchPatternLines.isNotEmpty()) {
            val margin = 2.0 / scale
            val halfW = width / 2.0 / scale + margin
            val halfH = height / 2.0 / scale + margin
            val viewport = WorldRect(
                centerX - halfW, centerY - halfH,
                centerX + halfW, centerY + halfH
            )
            val segments = HatchPatternEngine.generate(
                loops = loops,
                definitions = entity.hatchPatternLines,
                viewport = viewport,
                maxLinesPerDefinition = 1600,
                maxSegments = 100_000,
                maxWork = 3_000_000L
            )
            for (segment in segments) {
                canvas.drawLine(
                    worldToScreenX(segment.x1), worldToScreenY(segment.y1),
                    worldToScreenX(segment.x2), worldToScreenY(segment.y2), paint
                )
            }
            return
        }

        // Compatibility path for older/simple HATCH records without pattern lines.
        val angle = Math.toRadians(entity.hatchAngleDegrees)
        val dx = kotlin.math.cos(angle)
        val dy = kotlin.math.sin(angle)
        val nx = -dy
        val ny = dx
        var minProjection = Double.POSITIVE_INFINITY
        var maxProjection = Double.NEGATIVE_INFINITY
        for (loop in loops) {
            var i = 0
            while (i + 1 < loop.size) {
                val projection = loop[i] * nx + loop[i + 1] * ny
                minProjection = min(minProjection, projection)
                maxProjection = max(maxProjection, projection)
                i += 2
            }
        }
        val spacing = entity.hatchSpacing.takeIf { it.isFinite() && it > 0.0 } ?: 1.0
        val first = floor(minProjection / spacing) * spacing
        val lineCount = ceil((maxProjection - first) / spacing).toInt().coerceIn(0, 4000)
        val intersections = ArrayList<Double>()
        for (lineIndex in 0..lineCount) {
            val projection = first + lineIndex * spacing
            intersections.clear()
            for (loop in loops) {
                if (loop.size < 6 || loop.size % 2 != 0) continue
                var i = 0
                var j = loop.size - 2
                while (i < loop.size) {
                    val x1 = loop[j]
                    val y1 = loop[j + 1]
                    val x2 = loop[i]
                    val y2 = loop[i + 1]
                    val p1 = x1 * nx + y1 * ny
                    val p2 = x2 * nx + y2 * ny
                    if ((p1 <= projection && p2 > projection) || (p2 <= projection && p1 > projection)) {
                        val t = (projection - p1) / (p2 - p1)
                        intersections.add((x1 + t * (x2 - x1)) * dx + (y1 + t * (y2 - y1)) * dy)
                    }
                    j = i
                    i += 2
                }
            }
            intersections.sort()
            var k = 0
            while (k + 1 < intersections.size) {
                val a = intersections[k]
                val b = intersections[k + 1]
                canvas.drawLine(
                    worldToScreenX(dx * a + nx * projection),
                    worldToScreenY(dy * a + ny * projection),
                    worldToScreenX(dx * b + nx * projection),
                    worldToScreenY(dy * b + ny * projection), paint
                )
                k += 2
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = event.x
                lastY = event.y
                dragging = true
            }
            MotionEvent.ACTION_MOVE -> if (dragging && !scaleDetector.isInProgress && event.pointerCount == 1) {
                val dx = event.x - lastX
                val dy = event.y - lastY
                centerX -= dx / scale
                centerY += dy / scale
                lastX = event.x
                lastY = event.y
                invalidate()
            }
            MotionEvent.ACTION_POINTER_DOWN -> dragging = false
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                performClick()
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
