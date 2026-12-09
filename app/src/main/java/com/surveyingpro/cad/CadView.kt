package com.surveyingpro.cad

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.text.Layout
import android.text.TextPaint
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import java.util.LinkedHashMap
import java.util.HashSet
import java.util.concurrent.Executors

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
    private data class CachedGeometry(
        val originX: Double,
        val originY: Double,
        val boundary: Path,
        val hatchFill: Path?,
        val hatchPattern: Path?
    )
    // Geometry is converted from Double world coordinates to local Float paths once.
    // Pinch frames then transform cached paths instead of rebuilding every vertex.
    private val renderCache = object : LinkedHashMap<CadEntity, CachedGeometry>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CadEntity, CachedGeometry>?): Boolean =
            size > 4096
    }
    // Never tessellate large polylines or generate hatch paths on Android's UI thread.
    private val renderExecutor = Executors.newSingleThreadExecutor()
    private val pendingGeometry = HashSet<CadEntity>() // accessed only on the UI thread
    private var renderGeneration = 0L

    private fun requestCachedGeometry(entity: CadEntity) {
        if (entity in pendingGeometry || pendingGeometry.size >= 64) return
        pendingGeometry.add(entity)
        val generation = renderGeneration
        renderExecutor.execute {
            val result = runCatching { buildCachedGeometry(entity) }.getOrNull()
            post {
                pendingGeometry.remove(entity)
                if (generation == renderGeneration && result != null) {
                    renderCache[entity] = result
                    postInvalidateOnAnimation()
                }
            }
        }
    }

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
        renderGeneration++
        pendingGeometry.clear()
        renderCache.clear()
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
            if (entity.textContent != null) {
                drawCadText(canvas, entity)
                continue
            }
            if (entity.vertexCount == 1) {
                paint.color = entity.colorArgb ?: Color.rgb(220, 225, 230)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1.4f
                canvas.drawCircle(worldToScreenX(entity.xy[0]), worldToScreenY(entity.xy[1]), 3.0f, paint)
                continue
            }

            val cached = renderCache[entity]
            if (cached == null) {
                requestCachedGeometry(entity)
                continue
            }
            paint.color = entity.colorArgb ?: Color.rgb(220, 225, 230)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = (1.4 / scale).toFloat().coerceAtLeast(0.000001f)

            canvas.save()
            canvas.translate(worldToScreenX(cached.originX), worldToScreenY(cached.originY))
            canvas.scale(scale.toFloat(), -scale.toFloat())
            if (entity.hatchLoops.isNotEmpty()) {
                if (entity.hatchSolid && cached.hatchFill != null) {
                    paint.style = Paint.Style.FILL
                    canvas.drawPath(cached.hatchFill, paint)
                } else if (cached.hatchPattern != null) {
                    paint.style = Paint.Style.STROKE
                    canvas.drawPath(cached.hatchPattern, paint)
                }
            }
            paint.style = Paint.Style.STROKE
            canvas.drawPath(cached.boundary, paint)
            canvas.restore()
        }
    }


    /**
     * Draw DXF TEXT/MTEXT in screen space. StaticLayout performs Unicode
     * bidi ordering and Arabic/Persian contextual glyph shaping; geometry
     * rendering remains on its existing cached path and is not modified.
     */
    private fun drawCadText(canvas: Canvas, entity: CadEntity) {
        // SHX text uses byte-indexed stroke glyphs. Render known bundled fonts
        // before the Unicode/StaticLayout fallback; geometry paths are untouched.
        if (ShxFontRenderer.draw(context, canvas, entity, scale, ::worldToScreenX, ::worldToScreenY)) return
        val raw = entity.textContent ?: return
        val content = raw.replace("\\P", "\n").replace("\\~", " ")
        if (content.isBlank()) return

        // Text stays in drawing units and naturally scales with the CAD viewport.
        val pixelHeight = (entity.textHeight * scale).toFloat()
        if (!pixelHeight.isFinite() || pixelHeight < 0.25f) return
        val safeHeight = pixelHeight.coerceAtMost(4096f)
        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = entity.colorArgb ?: Color.rgb(220, 225, 230)
            style = Paint.Style.FILL
            textSize = safeHeight
            textScaleX = entity.textWidthFactor.toFloat().coerceIn(0.05f, 20f)
            if (entity.textObliqueDegrees.isFinite()) {
                textSkewX = -kotlin.math.tan(Math.toRadians(entity.textObliqueDegrees).toDouble()).toFloat()
            }
        }

        // Convert single-line fallback text into cached vector glyph outlines.
        // Multi-line MTEXT keeps the existing StaticLayout path for exact wrapping.
        if (entity.textBoxWidth <= 0.0 && !content.contains('\n')) {
            val anchorX = entity.textAlignmentX ?: entity.xy[0]
            val anchorY = entity.textAlignmentY ?: entity.xy[1]
            if (VectorTextRenderer.draw(
                    canvas = canvas,
                    text = content,
                    paint = textPaint,
                    anchorX = worldToScreenX(anchorX),
                    anchorY = worldToScreenY(anchorY),
                    rotationDegrees = -entity.textRotationDegrees.toFloat(),
                    horizontalAlignment = entity.textHorizontalAlignment,
                    verticalAlignment = entity.textVerticalAlignment,
                    defaultTopOffset = -safeHeight
                )
            ) return
        }

        val measured = textPaint.measureText(content).coerceAtLeast(safeHeight * 0.1f)
        val boxWidthPx = if (entity.textBoxWidth > 0.0 && entity.textBoxWidth.isFinite()) {
            (entity.textBoxWidth * scale).toFloat().coerceIn(1f, 16384f)
        } else {
            (measured + safeHeight).coerceIn(1f, 16384f)
        }
        val alignment = when (entity.textHorizontalAlignment) {
            1, 4 -> Layout.Alignment.ALIGN_CENTER
            2, 5 -> Layout.Alignment.ALIGN_OPPOSITE
            else -> Layout.Alignment.ALIGN_NORMAL
        }
        val layout = PersianTextLayoutEngine.layout(
            content,
            textPaint,
            boxWidthPx.toInt().coerceAtLeast(1),
            alignment,
            entity.textLineSpacingFactor.toFloat()
        )

        val anchorX = entity.textAlignmentX ?: entity.xy[0]
        val anchorY = entity.textAlignmentY ?: entity.xy[1]
        canvas.save()
        canvas.translate(worldToScreenX(anchorX), worldToScreenY(anchorY))
        canvas.rotate(-entity.textRotationDegrees.toFloat())
        val verticalOffset = when (entity.textVerticalAlignment) {
            1 -> -layout.height.toFloat()
            2 -> -layout.height / 2f
            3 -> 0f
            else -> -safeHeight
        }
        canvas.translate(0f, verticalOffset)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun buildCachedGeometry(entity: CadEntity): CachedGeometry {
        val originX = entity.xy[0]
        val originY = entity.xy[1]
        val boundary = buildLocalPath(entity.xy, entity.closed, originX, originY)
        if (entity.hatchLoops.isEmpty()) {
            return CachedGeometry(originX, originY, boundary, null, null)
        }

        val fill = Path().apply { fillType = Path.FillType.EVEN_ODD }
        for (loop in entity.hatchLoops) {
            if (loop.size >= 6) fill.addPath(buildLocalPath(loop, true, originX, originY))
        }
        val pattern = if (entity.hatchSolid) null else buildHatchPatternPath(entity, originX, originY)
        return CachedGeometry(originX, originY, boundary, fill, pattern)
    }

    private fun buildLocalPath(coords: DoubleArray, closed: Boolean, originX: Double, originY: Double): Path {
        val path = Path()
        if (coords.size < 2) return path
        path.moveTo((coords[0] - originX).toFloat(), (coords[1] - originY).toFloat())
        var i = 2
        while (i + 1 < coords.size) {
            path.lineTo((coords[i] - originX).toFloat(), (coords[i + 1] - originY).toFloat())
            i += 2
        }
        if (closed) path.close()
        return path
    }

    private fun buildHatchPatternPath(entity: CadEntity, originX: Double, originY: Double): Path? {
        val loops = entity.hatchLoops.filter { it.size >= 6 }
        if (loops.isEmpty()) return null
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
        val lineCount = ceil((maxProjection - first) / spacing).toInt().coerceIn(0, 20000)
        val intersections = ArrayList<Double>()
        val path = Path()
        for (lineIndex in 0..lineCount) {
            val projection = first + lineIndex * spacing
            intersections.clear()
            for (loop in loops) {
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
                val x1 = dx * a + nx * projection - originX
                val y1 = dy * a + ny * projection - originY
                val x2 = dx * b + nx * projection - originX
                val y2 = dy * b + ny * projection - originY
                path.moveTo(x1.toFloat(), y1.toFloat())
                path.lineTo(x2.toFloat(), y2.toFloat())
                k += 2
            }
        }
        return path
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
