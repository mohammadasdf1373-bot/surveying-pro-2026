package com.surveyingpro.cad

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import com.surveyingpro.cad.engine.HatchDefinition
import com.surveyingpro.cad.engine.HatchRenderer
import com.surveyingpro.cad.engine.HatchSegment
import com.surveyingpro.cad.engine.Vec2
import kotlin.math.max
import kotlin.math.min

class CadView(context: Context) : View(context) {
    private val store = GeometryStore()
    private data class HatchDrawItem(val definition: HatchDefinition, val segments: List<HatchSegment>)
    private val hatches = ArrayList<HatchDrawItem>()
    private val hiddenLayers = HashSet<String>()
    // Reuse render scratch buffers between frames; pan/zoom must not allocate a
    // fresh HashMap, Path collection and line arrays on every invalidate().
    private val lineBatches = HashMap<Int, FloatBatch>()
    private val pathBatches = HashMap<Int, Path>()
    private val textItems = ArrayList<CadEntity>()
    private val visibleBuffer = ArrayList<CadEntity>()
    fun layerNames(): List<String> = store.all().map { it.layer }.distinct().sorted()
    fun setLayerVisible(layer: String, visible: Boolean) { if (visible) hiddenLayers.remove(layer) else hiddenLayers.add(layer); invalidate() }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color=Color.rgb(220,225,230); style=Paint.Style.STROKE; strokeWidth=1.4f }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color=Color.rgb(42,49,58); strokeWidth=1f }
    private var centerX=0.0; private var centerY=0.0; private var scale=1.0
    private var lastX=0f; private var lastY=0f
    private var dragging=false
    private val scaleDetector = ScaleGestureDetector(context, object: ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d:ScaleGestureDetector):Boolean {
            val beforeX=screenToWorldX(d.focusX); val beforeY=screenToWorldY(d.focusY)
            scale=(scale*d.scaleFactor).coerceIn(1e-8,1e8)
            centerX=beforeX-(d.focusX-width/2f)/scale
            centerY=beforeY+(d.focusY-height/2f)/scale
            invalidate(); return true
        }
    })
    fun addEntity(e:CadEntity){ store.add(e); postInvalidateOnAnimation() }
    fun addEntities(batch: Collection<CadEntity>){ if(batch.isNotEmpty()){ store.addAll(batch); postInvalidateOnAnimation() } }
    /** Call from a background worker for complex patterned hatches. */
    fun addHatch(definition: HatchDefinition){
        addHatch(definition, HatchRenderer.generateSegments(definition))
    }
    /** Accept precomputed pattern geometry so large hatches never block the UI thread. */
    fun addHatch(definition: HatchDefinition, segments: List<HatchSegment>){
        synchronized(hatches){ hatches.add(HatchDrawItem(definition, segments)) }
        postInvalidateOnAnimation()
    }
    fun clearDrawing(){ store.clear(); synchronized(hatches){hatches.clear()}; hiddenLayers.clear(); centerX=0.0; centerY=0.0; scale=1.0; invalidate() }
    fun entityCount()=store.size()
    fun fitDrawing() {
        // Use the store's running bounds. Never copy/sort every entity on the UI thread.
        var minX = Double.POSITIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        var maxY = Double.NEGATIVE_INFINITY
        store.bounds()?.let { b ->
            minX = b[0]; minY = b[1]; maxX = b[2]; maxY = b[3]
        }
        synchronized(hatches) {
            for (item in hatches) {
                for (loop in item.definition.boundaryLoops) {
                    for (point in loop.vertices) {
                        if (point.x < minX) minX = point.x
                        if (point.y < minY) minY = point.y
                        if (point.x > maxX) maxX = point.x
                        if (point.y > maxY) maxY = point.y
                    }
                }
            }
        }
        if (!minX.isFinite() || !minY.isFinite() || !maxX.isFinite() || !maxY.isFinite()) return
        centerX = minX + (maxX - minX) / 2.0
        centerY = minY + (maxY - minY) / 2.0
        val radius = max(maxX - minX, maxY - minY).coerceAtLeast(2.0) / 2.0
        scale = (min(width.toDouble(), height.toDouble()) / (radius * 2.2)).coerceIn(1e-8, 1e8)
        invalidate()
    }
    private fun screenToWorldX(x:Float)=centerX+(x-width/2f)/scale
    private fun screenToWorldY(y:Float)=centerY-(y-height/2f)/scale
    private class FloatBatch(initialCapacity: Int = 1024) {
        private var values = FloatArray(initialCapacity)
        var size: Int = 0
            private set

        fun add(x1: Float, y1: Float, x2: Float, y2: Float) {
            ensure(4)
            values[size++] = x1
            values[size++] = y1
            values[size++] = x2
            values[size++] = y2
        }

        fun reset() { size = 0 }
        fun values(): FloatArray = values

        private fun ensure(extra: Int) {
            val required = size + extra
            if (required > values.size) {
                var capacity = values.size.coerceAtLeast(16)
                while (capacity < required) capacity = (capacity * 2).coerceAtMost(Int.MAX_VALUE / 2)
                values = values.copyOf(capacity)
            }
        }
    }

    override fun onDraw(c:Canvas){
        super.onDraw(c)
        c.drawColor(Color.rgb(17,21,27))
        val halfW=width/2.0/scale
        val halfH=height/2.0/scale
        store.queryInto(WorldRect(centerX-halfW,centerY-halfH,centerX+halfW,centerY+halfH), visibleBuffer)
        visibleBuffer.let { visible ->
            lineBatches.values.forEach { it.reset() }
            pathBatches.values.forEach { it.reset() }
            textItems.clear()
        }

        c.save()
        c.translate(width/2f,height/2f)
        c.scale(scale.toFloat(),-scale.toFloat())
        c.translate(-centerX.toFloat(),-centerY.toFloat())
        paint.strokeWidth=(1.4/scale).toFloat().coerceIn(.00001f,10000f)

        // Batch independent line segments by color. This replaces one Canvas
        // draw call per LINE (and per patterned hatch stroke) with a handful
        // of drawLines calls, similar to a CAD graphics system's geometry batches.
        fun addLine(color: Int, x1: Double, y1: Double, x2: Double, y2: Double) {
            lineBatches.getOrPut(color) { FloatBatch() }.add(
                x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat()
            )
        }

        synchronized(hatches) {
        for(item in hatches){
            val hatchColor = item.definition.colorArgb
            if(item.definition.solid){
                val hatchPath=Path().apply { fillType=Path.FillType.EVEN_ODD }
                item.definition.boundaryLoops.forEach { loop ->
                    val vertices = loop.vertices
                    if(vertices.isNotEmpty()){
                        hatchPath.moveTo(vertices[0].x.toFloat(),vertices[0].y.toFloat())
                        for (i in 1 until vertices.size) {
                            hatchPath.lineTo(vertices[i].x.toFloat(),vertices[i].y.toFloat())
                        }
                        hatchPath.close()
                    }
                }
                paint.color = hatchColor
                paint.style = Paint.Style.FILL
                c.drawPath(hatchPath,paint)
                paint.style = Paint.Style.STROKE
            } else {
                for (seg in item.segments) {
                    addLine(hatchColor,seg.start.x,seg.start.y,seg.end.x,seg.end.y)
                }
            }
        }
        }

        for(e in visibleBuffer){
            if (e.layer in hiddenLayers) continue
            val color = e.colorArgb ?: Color.rgb(220,225,230)
            if (e.kind == "DIMENSION") {
                if (e.xy.size >= 8) {
                    addLine(color,e.xy[0],e.xy[1],e.xy[4],e.xy[5])
                    addLine(color,e.xy[2],e.xy[3],e.xy[6],e.xy[7])
                    addLine(color,e.xy[4],e.xy[5],e.xy[6],e.xy[7])
                }
                if (e.text.isNotBlank() && e.xy.size >= 10) textItems.add(e)
                continue
            }
            if (e.text.isNotBlank()) {
                textItems.add(e)
                continue
            }
            if(e.vertexCount==1){
                paint.color = color
                c.drawCircle(e.xy[0].toFloat(),e.xy[1].toFloat(),(3.0/scale).toFloat(),paint)
                continue
            }
            if (e.vertexCount == 2) {
                addLine(color,e.xy[0],e.xy[1],e.xy[2],e.xy[3])
                continue
            }

            val path = pathBatches.getOrPut(color) { Path() }
            path.moveTo(e.xy[0].toFloat(),e.xy[1].toFloat())
            var i=2
            while(i+1<e.xy.size){
                path.lineTo(e.xy[i].toFloat(),e.xy[i+1].toFloat())
                i+=2
            }
            if(e.closed) path.close()
        }

        paint.style = Paint.Style.STROKE
        for ((color, batch) in lineBatches) {
            if (batch.size == 0) continue
            paint.color = color
            c.drawLines(batch.values(),0,batch.size,paint)
        }
        for ((color, path) in pathBatches) {
            paint.color = color
            c.drawPath(path,paint)
        }
        for (entity in textItems) {
            paint.color = entity.colorArgb ?: Color.rgb(220,225,230)
            if (entity.kind == "DIMENSION" && entity.xy.size >= 10) {
                drawCadText(c,entity.text,entity.xy[8],entity.xy[9],entity.textHeight,entity.rotationDegrees)
            } else if (entity.xy.size >= 2) {
                drawCadText(c,entity.text,entity.xy[0],entity.xy[1],entity.textHeight,entity.rotationDegrees)
            }
        }
        c.restore()
    }
    private fun drawCadText(canvas: Canvas, value: String, x: Double, y: Double, height: Double, rotation: Double) {
        val lines = value.split('\n')
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = paint.color
            style = Paint.Style.FILL
            textSize = height.toFloat().coerceIn(0.1f, 100000f)
        }
        canvas.save()
        canvas.rotate(-rotation.toFloat(), x.toFloat(), y.toFloat())
        canvas.scale(1f, -1f, x.toFloat(), y.toFloat())
        lines.forEachIndexed { index, line ->
            canvas.drawText(line, x.toFloat(), (y - index * height * 1.25).toFloat(), textPaint)
        }
        canvas.restore()
    }
    override fun onTouchEvent(event:MotionEvent):Boolean{
        scaleDetector.onTouchEvent(event)
        when(event.actionMasked){
            MotionEvent.ACTION_DOWN->{lastX=event.x;lastY=event.y;dragging=true}
            MotionEvent.ACTION_MOVE->if(dragging && !scaleDetector.isInProgress && event.pointerCount==1){
                val dx=event.x-lastX; val dy=event.y-lastY
                centerX-=dx/scale; centerY+=dy/scale
                lastX=event.x;lastY=event.y;invalidate()
            }
            MotionEvent.ACTION_POINTER_DOWN->{dragging=false}
            MotionEvent.ACTION_UP,MotionEvent.ACTION_CANCEL->{dragging=false;performClick()}
        }
        return true
    }
    override fun performClick():Boolean{super.performClick();return true}
}
