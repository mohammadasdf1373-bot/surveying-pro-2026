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
        val segments = HatchRenderer.generateSegments(definition)
        synchronized(hatches){ hatches.add(HatchDrawItem(definition, segments)) }
        postInvalidateOnAnimation()
    }
    fun clearDrawing(){ store.clear(); synchronized(hatches){hatches.clear()}; centerX=0.0; centerY=0.0; scale=1.0; invalidate() }
    fun entityCount()=store.size()
    fun fitDrawing() {
        val all=store.all(); if(all.isEmpty()) return
        // Robust initial framing: use the central 90% of entity centers so isolated remote objects
        // cannot collapse the useful drawing into a tiny speck.
        val cx=all.map { (it.minX+it.maxX)/2 }.sorted()
        val cy=all.map { (it.minY+it.maxY)/2 }.sorted()
        fun percentile(a:List<Double>,p:Double)=a[((a.size-1)*p).toInt()]
        centerX=percentile(cx,.5); centerY=percentile(cy,.5)
        val radii=all.map { max(kotlin.math.abs(it.minX-centerX),kotlin.math.abs(it.maxX-centerX)).coerceAtLeast(max(kotlin.math.abs(it.minY-centerY),kotlin.math.abs(it.maxY-centerY))) }.sorted()
        val radius=percentile(radii,.90).coerceAtLeast(1.0)
        scale=(min(width.toDouble(),height.toDouble())/(radius*2.4)).coerceIn(1e-8,1e8)
        invalidate()
    }
    private fun screenToWorldX(x:Float)=centerX+(x-width/2f)/scale
    private fun screenToWorldY(y:Float)=centerY-(y-height/2f)/scale
    override fun onDraw(c:Canvas){
        super.onDraw(c); c.drawColor(Color.rgb(17,21,27))
        val halfW=width/2.0/scale; val halfH=height/2.0/scale
        val visible=store.query(WorldRect(centerX-halfW,centerY-halfH,centerX+halfW,centerY+halfH))
        c.save(); c.translate(width/2f,height/2f); c.scale(scale.toFloat(),-scale.toFloat()); c.translate(-centerX.toFloat(),-centerY.toFloat())
        paint.strokeWidth=(1.4/scale).toFloat().coerceIn(.00001f,10000f)
        val hatchSnapshot = synchronized(hatches){ hatches.toList() }
        for(item in hatchSnapshot){
            val hatchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color=item.definition.colorArgb; style=Paint.Style.FILL }
            if(item.definition.solid){
                val hatchPath=Path().apply { fillType=Path.FillType.EVEN_ODD }
                item.definition.boundaryLoops.forEach { loop ->
                    if(loop.vertices.isNotEmpty()){
                        hatchPath.moveTo(loop.vertices[0].x.toFloat(),loop.vertices[0].y.toFloat())
                        loop.vertices.drop(1).forEach { hatchPath.lineTo(it.x.toFloat(),it.y.toFloat()) }
                        hatchPath.close()
                    }
                }
                c.drawPath(hatchPath,hatchPaint)
            } else {
                hatchPaint.style=Paint.Style.STROKE
                hatchPaint.strokeWidth=(1.0/scale).toFloat().coerceIn(.00001f,10000f)
                item.segments.forEach { seg -> c.drawLine(seg.start.x.toFloat(),seg.start.y.toFloat(),seg.end.x.toFloat(),seg.end.y.toFloat(),hatchPaint) }
            }
        }
        for(e in visible){
            if(e.vertexCount==1){ c.drawCircle(e.xy[0].toFloat(),e.xy[1].toFloat(),(3.0/scale).toFloat(),paint); continue }
            val path=Path(); path.moveTo(e.xy[0].toFloat(),e.xy[1].toFloat())
            var i=2; while(i+1<e.xy.size){ path.lineTo(e.xy[i].toFloat(),e.xy[i+1].toFloat()); i+=2 }
            if(e.closed) path.close()
            c.drawPath(path,paint)
        }
        c.restore()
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
