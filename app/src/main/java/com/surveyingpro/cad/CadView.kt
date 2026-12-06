package com.surveyingpro.cad

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import java.util.Locale
import kotlin.math.*

/** Double-precision CAD viewport with shared DXF, hatch, drawing and measurement geometry. */
class CadView(context: Context) : View(context) {
    enum class Tool { PAN, POLYLINE, LINE, CIRCLE, ARC, ANGLE, DIMENSION, AREA }

    private val store = GeometryStore()
    private val history = ArrayList<CadEntity>()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var centerX = 0.0
    private var centerY = 0.0
    private var scale = 1.0
    private var lastX = 0f
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var moved = false
    private var tool = Tool.PAN
    private val picks = ArrayList<Pair<Double,Double>>()
    private val draftPolyline = ArrayList<Pair<Double,Double>>()
    private val draftArea = ArrayList<Pair<Double,Double>>()
    private val layerVisibility = HashMap<String, Boolean>()

    var onToolMessage: ((String) -> Unit)? = null

    /**
     * Production bridge: render the same indexed CAD geometry through the new
     * CadView renderer while the host surveying viewport owns pan/zoom and input.
     * This keeps the main map's existing survey tools intact during migration.
     */
    fun renderExternalCad(
        canvas: Canvas,
        source: GeometryStore,
        visibleRect: WorldRect,
        project: (Double, Double) -> PointF,
        multiTouch: Boolean = false,
        layerVisible: (String) -> Boolean = { true }
    ) {
        val visible = source.query(visibleRect)
        for (entity in visible) {
            if (!layerVisible(entity.layer)) continue
            paint.color = entity.colorArgb ?: Color.rgb(220, 225, 230)
            paint.strokeWidth = 1.4f
            paint.style = Paint.Style.STROKE
            val coords = entity.xy
            if (coords.size < 2) continue
            val path = Path()
            val first = project(coords[0], coords[1])
            path.moveTo(first.x, first.y)
            var i = 2
            while (i + 1 < coords.size) {
                val p = project(coords[i], coords[i + 1])
                path.lineTo(p.x, p.y)
                i += 2
            }
            if (entity.textContent != null) {
                val anchor = project(coords[0], coords[1])
                paint.style = Paint.Style.FILL
                paint.textSize = (entity.textHeight * kotlin.math.sqrt(
                    (project(1.0, 0.0).x - project(0.0, 0.0).x).let { it * it } +
                    (project(1.0, 0.0).y - project(0.0, 0.0).y).let { it * it }
                )).toFloat().coerceIn(8f, 128f)
                paint.textScaleX = entity.textWidthFactor.toFloat().coerceIn(0.1f, 10f)
                canvas.save()
                canvas.rotate(-entity.textRotationDegrees.toFloat(), anchor.x, anchor.y)
                canvas.drawText(entity.textContent, anchor.x, anchor.y, paint)
                canvas.restore()
                continue
            }
            if (entity.closed) path.close()
            if (entity.hatchLoops.isNotEmpty()) {
                if (!multiTouch) drawExternalHatch(canvas, entity, path, project)
                else {
                    paint.style = Paint.Style.STROKE
                    canvas.drawPath(path, paint)
                }
            } else if (coords.size == 2) {
                val p = project(coords[0], coords[1])
                paint.style = Paint.Style.FILL
                canvas.drawCircle(p.x, p.y, 3.5f, paint)
            } else {
                paint.style = Paint.Style.STROKE
                canvas.drawPath(path, paint)
            }
        }
    }

    private fun drawExternalHatch(
        canvas: Canvas,
        entity: CadEntity,
        boundary: Path,
        project: (Double, Double) -> PointF
    ) {
        val fill = Path().apply { fillType = Path.FillType.EVEN_ODD }
        val boundaries = ArrayList<Path>(entity.hatchLoops.size)
        entity.hatchLoops.forEach { loop ->
            if (loop.size >= 6) {
                val p = Path()
                val first = project(loop[0], loop[1])
                p.moveTo(first.x, first.y)
                var i = 2
                while (i + 1 < loop.size) {
                    val q = project(loop[i], loop[i + 1])
                    p.lineTo(q.x, q.y)
                    i += 2
                }
                p.close()
                fill.addPath(p)
                boundaries.add(p)
            }
        }
        if (entity.hatchSolid) {
            paint.style = Paint.Style.FILL
            paint.alpha = 70
            canvas.drawPath(fill, paint)
            paint.alpha = 255
        } else {
            drawExternalPattern(canvas, entity, project)
        }
        paint.style = Paint.Style.STROKE
        boundaries.forEach { canvas.drawPath(it, paint) }
    }

    /** Even/odd hatch clipping with all outer and inner loops, using the host viewport transform. */
    private fun drawExternalPattern(
        canvas: Canvas,
        entity: CadEntity,
        project: (Double, Double) -> PointF
    ) {
        val loops = entity.hatchLoops.filter { it.size >= 6 }
        if (loops.isEmpty()) return
        val angle = Math.toRadians(entity.hatchAngleDegrees)
        val dx = kotlin.math.cos(angle); val dy = kotlin.math.sin(angle)
        val nx = -dy; val ny = dx
        var minP = Double.POSITIVE_INFINITY
        var maxP = Double.NEGATIVE_INFINITY
        loops.forEach { loop ->
            var i = 0
            while (i + 1 < loop.size) {
                val p = loop[i] * nx + loop[i + 1] * ny
                minP = minOf(minP, p); maxP = maxOf(maxP, p); i += 2
            }
        }
        val spacing = entity.hatchSpacing.takeIf { it.isFinite() && it > 0.0 } ?: 1.0
        val first = kotlin.math.floor(minP / spacing) * spacing
        val count = kotlin.math.ceil((maxP - first) / spacing).toInt().coerceIn(0, 20000)
        val hits = ArrayList<Double>()
        paint.style = Paint.Style.STROKE
        for (line in 0..count) {
            val projection = first + line * spacing
            hits.clear()
            for (loop in loops) {
                var i = 0; var j = loop.size - 2
                while (i < loop.size) {
                    val x1 = loop[j]; val y1 = loop[j + 1]
                    val x2 = loop[i]; val y2 = loop[i + 1]
                    val p1 = x1 * nx + y1 * ny; val p2 = x2 * nx + y2 * ny
                    if ((p1 <= projection && p2 > projection) || (p2 <= projection && p1 > projection)) {
                        val t = (projection - p1) / (p2 - p1)
                        hits.add((x1 + t * (x2 - x1)) * dx + (y1 + t * (y2 - y1)) * dy)
                    }
                    j = i; i += 2
                }
            }
            hits.sort()
            var k = 0
            while (k + 1 < hits.size) {
                val a = hits[k]; val b = hits[k + 1]
                val p1 = project(dx * a + nx * projection, dy * a + ny * projection)
                val p2 = project(dx * b + nx * projection, dy * b + ny * projection)
                canvas.drawLine(p1.x, p1.y, p2.x, p2.y, paint)
                k += 2
            }
        }
    }

    fun availableLayers(): List<String> = store.all().asSequence().map { it.layer }
        .filter { it.isNotBlank() }.distinct().sorted().toList()
    fun isLayerVisible(layer: String): Boolean = layerVisibility[layer] != false
    fun setLayerVisibility(layer: String, visible: Boolean) { layerVisibility[layer] = visible; invalidate() }

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val anchorX = screenToWorldX(detector.focusX)
            val anchorY = screenToWorldY(detector.focusY)
            scale = (scale * detector.scaleFactor).coerceIn(1e-10, 1e10)
            centerX = anchorX - (detector.focusX.toDouble() - width / 2.0) / scale
            centerY = anchorY + (detector.focusY.toDouble() - height / 2.0) / scale
            invalidate()
            return true
        }
    })

    fun setTool(next: Tool) {
        if (tool == Tool.POLYLINE && next != Tool.POLYLINE && draftPolyline.size >= 2) finishPolyline()
        tool = next
        picks.clear()
        if (next != Tool.POLYLINE) draftPolyline.clear()
        if (next != Tool.AREA) draftArea.clear()
        onToolMessage?.invoke(when(next) {
            Tool.PAN -> "حالت جابه‌جایی نقشه فعال شد."
            Tool.POLYLINE -> "پلی‌لاین قرمز: رأس‌ها را انتخاب کن؛ برای پایان «پایان پلی‌لاین» را بزن."
            Tool.LINE -> "خط قرمز: نقطه شروع و سپس نقطه پایان را انتخاب کن."
            Tool.AREA -> "مساحت قرمز: حداقل سه رأس را انتخاب کن و «ثبت مساحت» را بزن."
            Tool.CIRCLE -> "دایره: ابتدا مرکز و سپس نقطه روی محیط را انتخاب کن."
            Tool.ARC -> "کمان: مرکز، نقطه شروع و نقطه پایان را انتخاب کن."
            Tool.ANGLE -> "زاویه: نقطه اول ضلع، رأس زاویه و نقطه دوم ضلع را انتخاب کن."
            Tool.DIMENSION -> "اندازه‌گیری: دو نقطه را انتخاب کن."
        })
        invalidate()
    }

    fun finishPolyline() {
        if (draftPolyline.size >= 2) {
            addEntity(CadEntity(CadGeometryEngine.polyline(draftPolyline), false, "0", Color.RED))
            onToolMessage?.invoke("پلی‌لاین با ${draftPolyline.size} رأس ثبت شد.")
        } else onToolMessage?.invoke("برای ثبت پلی‌لاین حداقل دو رأس لازم است.")
        draftPolyline.clear()
        tool = Tool.PAN
        picks.clear()
        invalidate()
    }

    fun finishArea() {
        if (draftArea.size < 3) {
            onToolMessage?.invoke("برای محاسبه مساحت حداقل سه رأس لازم است.")
            return
        }
        var twiceArea = 0.0
        for (i in draftArea.indices) {
            val p = draftArea[i]; val q = draftArea[(i + 1) % draftArea.size]
            twiceArea += p.first * q.second - q.first * p.second
        }
        val area = abs(twiceArea) / 2.0
        addEntity(CadEntity(CadGeometryEngine.polyline(draftArea, closed = true), true, "0", Color.RED))
        val labelX = draftArea.map { it.first }.average()
        val labelY = draftArea.map { it.second }.average()
        addEntity(CadEntity(doubleArrayOf(labelX, labelY), false, "0", Color.RED,
            textContent = String.format(Locale.US, "A = %.3f m²", area), textHeight = 0.9))
        onToolMessage?.invoke("مساحت محاسبه شد: " + String.format(Locale.US, "%.3f", area) + " واحد مربع | ترسیم قرمز")
        draftArea.clear(); picks.clear(); tool = Tool.PAN; invalidate()
    }
    fun undo() {
        if (tool == Tool.POLYLINE && draftPolyline.isNotEmpty()) {
            draftPolyline.removeAt(draftPolyline.lastIndex)
            onToolMessage?.invoke("آخرین رأس پلی‌لاین برگشت داده شد.")
        } else if (history.isNotEmpty()) {
            history.removeAt(history.lastIndex)
            store.replaceAll(history)
            onToolMessage?.invoke("آخرین عارضه ترسیمی/واردشده حذف شد.")
        }
        invalidate()
    }

    fun addEntity(entity: CadEntity) {
        history.add(entity)
        store.add(entity)
        postInvalidateOnAnimation()
    }

    fun clearDrawing() {
        history.clear()
        store.clear()
        layerVisibility.clear()
        picks.clear()
        draftPolyline.clear()
        draftArea.clear()
        tool = Tool.PAN
        centerX = 0.0; centerY = 0.0; scale = 1.0
        invalidate()
    }

    fun entityCount() = store.size()

    fun fitDrawing() {
        val target = store.fitTarget() ?: return
        centerX = target[0]; centerY = target[1]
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
        val margin = 2.0 / scale
        val halfW = width / 2.0 / scale
        val halfH = height / 2.0 / scale
        val visible = store.query(WorldRect(centerX-halfW-margin,centerY-halfH-margin,centerX+halfW+margin,centerY+halfH+margin))
        for (entity in visible) {
            if (!isLayerVisible(entity.layer)) continue
            paint.color = entity.colorArgb ?: Color.rgb(220,225,230)
            paint.strokeWidth = 1.4f
            paint.style = Paint.Style.STROKE
            if (entity.textContent != null) {
                paint.style = Paint.Style.FILL
                paint.textSize = (entity.textHeight * scale).toFloat().coerceIn(9f,72f)
                canvas.drawText(entity.textContent,worldToScreenX(entity.xy[0]),worldToScreenY(entity.xy[1]),paint)
                continue
            }
            if (entity.vertexCount == 1) {
                canvas.drawCircle(worldToScreenX(entity.xy[0]),worldToScreenY(entity.xy[1]),3f,paint)
                continue
            }
            val path = buildScreenPath(entity.xy,entity.closed)
            if (entity.hatchLoops.isNotEmpty()) drawHatch(canvas,entity,path) else canvas.drawPath(path,paint)
        }
        drawDraft(canvas)
    }

    private fun buildScreenPath(coords: DoubleArray, closed: Boolean): Path {
        val path=Path()
        if(coords.size<2) return path
        path.moveTo(worldToScreenX(coords[0]),worldToScreenY(coords[1]))
        var i=2
        while(i+1<coords.size) { path.lineTo(worldToScreenX(coords[i]),worldToScreenY(coords[i+1])); i+=2 }
        if(closed) path.close()
        return path
    }

    private fun drawHatch(canvas: Canvas, entity: CadEntity, boundary: Path) {
        val fill=Path().apply { fillType=Path.FillType.EVEN_ODD }
        entity.hatchLoops.forEach { if(it.size>=6) fill.addPath(buildScreenPath(it,true)) }
        if(entity.hatchSolid) {
            paint.style=Paint.Style.FILL
            canvas.drawPath(fill,paint)
        } else drawPatternLines(canvas,entity)
        paint.style=Paint.Style.STROKE
        canvas.drawPath(boundary,paint)
    }

    /** Pattern lines are clipped by even/odd intersections across every outer and inner loop. */
    private fun drawPatternLines(canvas: Canvas, entity: CadEntity) {
        val loops=entity.hatchLoops.filter { it.size>=6 }
        if(loops.isEmpty()) return
        val angle=Math.toRadians(entity.hatchAngleDegrees)
        val dx=cos(angle); val dy=sin(angle); val nx=-dy; val ny=dx
        var minP=Double.POSITIVE_INFINITY; var maxP=Double.NEGATIVE_INFINITY
        loops.forEach { loop ->
            var i=0
            while(i+1<loop.size) { val p=loop[i]*nx+loop[i+1]*ny; minP=min(minP,p); maxP=max(maxP,p); i+=2 }
        }
        val spacing=entity.hatchSpacing.takeIf { it.isFinite() && it>0.0 } ?: 1.0
        val first=floor(minP/spacing)*spacing
        val count=ceil((maxP-first)/spacing).toInt().coerceIn(0,20000)
        val hits=ArrayList<Double>()
        paint.style=Paint.Style.STROKE
        for(line in 0..count) {
            val projection=first+line*spacing
            hits.clear()
            for(loop in loops) {
                var i=0; var j=loop.size-2
                while(i<loop.size) {
                    val x1=loop[j]; val y1=loop[j+1]; val x2=loop[i]; val y2=loop[i+1]
                    val p1=x1*nx+y1*ny; val p2=x2*nx+y2*ny
                    if((p1<=projection && p2>projection)||(p2<=projection && p1>projection)) {
                        val t=(projection-p1)/(p2-p1)
                        hits.add((x1+t*(x2-x1))*dx+(y1+t*(y2-y1))*dy)
                    }
                    j=i; i+=2
                }
            }
            hits.sort()
            var k=0
            while(k+1<hits.size) {
                val a=hits[k]; val b=hits[k+1]
                canvas.drawLine(worldToScreenX(dx*a+nx*projection),worldToScreenY(dy*a+ny*projection),
                    worldToScreenX(dx*b+nx*projection),worldToScreenY(dy*b+ny*projection),paint)
                k+=2
            }
        }
    }

    private fun drawDraft(canvas: Canvas) {
        paint.style=Paint.Style.STROKE
        paint.strokeWidth=2f
        paint.color=Color.RED
        if(draftPolyline.isNotEmpty()) {
            val path=Path()
            draftPolyline.forEachIndexed { i,p -> if(i==0) path.moveTo(worldToScreenX(p.first),worldToScreenY(p.second)) else path.lineTo(worldToScreenX(p.first),worldToScreenY(p.second)) }
            canvas.drawPath(path,paint)
            draftPolyline.forEach { canvas.drawCircle(worldToScreenX(it.first),worldToScreenY(it.second),4f,paint) }
        }
        if (draftArea.isNotEmpty()) {
            val areaPath = Path()
            draftArea.forEachIndexed { i, p ->
                if (i == 0) areaPath.moveTo(worldToScreenX(p.first), worldToScreenY(p.second))
                else areaPath.lineTo(worldToScreenX(p.first), worldToScreenY(p.second))
            }
            canvas.drawPath(areaPath, paint)
            draftArea.forEach { canvas.drawCircle(worldToScreenX(it.first), worldToScreenY(it.second), 4f, paint) }
        }
        picks.forEach { canvas.drawCircle(worldToScreenX(it.first),worldToScreenY(it.second),5f,paint) }
    }

    private fun worldTap(x: Float,y: Float) {
        val point=screenToWorldX(x) to screenToWorldY(y)
        when(tool) {
            Tool.PAN -> Unit
            Tool.POLYLINE -> { draftPolyline.add(point); onToolMessage?.invoke("رأس " + draftPolyline.size + " پلی‌لاین قرمز ثبت شد."); invalidate() }
            Tool.LINE -> {
                picks.add(point)
                if (picks.size == 2) {
                    val a = picks[0]; val b = picks[1]
                    val length = CadGeometryEngine.distance(a, b)
                    addEntity(CadEntity(CadGeometryEngine.polyline(listOf(a, b)), false, "0", Color.RED))
                    onToolMessage?.invoke("خط قرمز ثبت شد | طول: " + String.format(Locale.US, "%.3f", length))
                    picks.clear(); tool = Tool.PAN
                }
            }
            Tool.AREA -> {
                draftArea.add(point)
                onToolMessage?.invoke("رأس " + draftArea.size + " محدوده مساحت ثبت شد؛ پس از آخرین رأس «ثبت مساحت» را بزن.")
                invalidate()
            }
            Tool.CIRCLE -> {
                picks.add(point)
                if(picks.size==2) {
                    val radius=CadGeometryEngine.distance(picks[0],picks[1])
                    if(radius>1e-9) addEntity(CadEntity(CadGeometryEngine.circle(picks[0].first,picks[0].second,radius),true,"0",Color.RED))
                    onToolMessage?.invoke("دایره ثبت شد؛ شعاع ${String.format(Locale.US,"%.3f",radius)}")
                    picks.clear(); tool=Tool.PAN
                }
            }
            Tool.ARC -> {
                picks.add(point)
                if(picks.size==3) {
                    val center=picks[0]; val start=picks[1]; val end=picks[2]
                    val radius=CadGeometryEngine.distance(center,start)
                    val a1=Math.toDegrees(atan2(start.second-center.second,start.first-center.first))
                    val a2=Math.toDegrees(atan2(end.second-center.second,end.first-center.first))
                    if(radius>1e-9) addEntity(CadEntity(CadGeometryEngine.arc(center.first,center.second,radius,a1,a2,true),false,"0",Color.RED))
                    onToolMessage?.invoke("کمان ثبت شد.")
                    picks.clear(); tool=Tool.PAN
                }
            }
            Tool.ANGLE -> {
                picks.add(point)
                if(picks.size==3) {
                    val value=CadGeometryEngine.angleDegrees(picks[0],picks[1],picks[2])
                    if(value.isFinite()) {
                        val arc=CadGeometryEngine.angleArc(picks[1],picks[0],picks[2],max(CadGeometryEngine.distance(picks[1],picks[0]),CadGeometryEngine.distance(picks[1],picks[2]))*0.22)
                        addEntity(CadEntity(arc,false,"0",Color.RED))
                        val mid=arc.size/4
                        addEntity(CadEntity(doubleArrayOf(arc[mid],arc[mid+1]),false,"0",Color.RED,textContent=String.format(Locale.US,"%.3f°",value),textHeight=0.8))
                        onToolMessage?.invoke("زاویه اندازه‌گیری‌شده: ${String.format(Locale.US,"%.3f",value)} درجه")
                    }
                    picks.clear(); tool=Tool.PAN
                }
            }
            Tool.DIMENSION -> {
                picks.add(point)
                if(picks.size==2) {
                    val a=picks[0]; val b=picks[1]; val d=CadGeometryEngine.distance(a,b)
                    addEntity(CadEntity(CadGeometryEngine.polyline(listOf(a,b)),false,"0",Color.RED))
                    addEntity(CadEntity(doubleArrayOf((a.first+b.first)/2,(a.second+b.second)/2),false,"0",Color.RED,
                        textContent=String.format(Locale.US,"%.3f m",d),textHeight=0.8))
                    onToolMessage?.invoke("فاصله: ${String.format(Locale.US,"%.3f",d)}")
                    picks.clear(); tool=Tool.PAN
                }
            }
        }
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        when(event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX=event.x; lastY=event.y; downX=event.x; downY=event.y
                dragging=true; moved=false
            }
            MotionEvent.ACTION_POINTER_DOWN -> { dragging=false; moved=true }
            MotionEvent.ACTION_MOVE -> if(dragging && !scaleDetector.isInProgress && event.pointerCount==1) {
                val dx=event.x-lastX; val dy=event.y-lastY
                if(abs(event.x-downX)>8f || abs(event.y-downY)>8f) moved=true
                if(tool==Tool.PAN) {
                    centerX-=dx/scale; centerY+=dy/scale
                }
                lastX=event.x; lastY=event.y
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                if(dragging && !moved && !scaleDetector.isInProgress && event.pointerCount==1) worldTap(event.x,event.y)
                dragging=false
                performClick()
            }
            MotionEvent.ACTION_CANCEL -> { dragging=false; moved=true }
        }
        return true
    }

    override fun performClick(): Boolean { super.performClick(); return true }
}
