package com.surveyingpro

import android.app.Activity
import android.content.Intent
import android.graphics.*
import android.net.Uri
import android.os.Bundle
import android.view.*
import android.widget.*
import org.json.JSONObject
import java.io.File
import kotlin.concurrent.thread
import kotlin.math.*

class DxflibTestActivity : Activity() {
    private val pickCode = 7412
    private lateinit var root: LinearLayout
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private var drawing: DxfGeometryView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12,12,12,12)
            setBackgroundColor(Color.rgb(12,22,36))
        }
        val title = TextView(this).apply {
            text = "نمایش آزمایشی DXF با dxflib"
            textSize = 19f; setTextColor(Color.WHITE); setPadding(4,8,4,8)
        }
        root.addView(title)
        val choose = Button(this).apply {
            text = "انتخاب فایل DXF از گوشی"
            setOnClickListener {
                val i=Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE); type="*/*"
                }
                startActivityForResult(i,pickCode)
            }
        }
        root.addView(choose)
        progress=ProgressBar(this).apply { visibility=View.GONE }
        root.addView(progress)
        status=TextView(this).apply {
            text="فایل DXF را انتخاب کن. این محیط آزمایشی مستقل است."
            setTextColor(Color.rgb(210,225,238)); textSize=13f; setPadding(4,8,4,8)
        }
        root.addView(status)
        setContentView(root)
    }

    @Deprecated("Deprecated in Android API but supported for this minSdk")
    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if(requestCode!=pickCode || resultCode!=RESULT_OK) return
        val uri:Uri=data?.data ?: return
        progress.visibility=View.VISIBLE
        status.text="در حال خواندن و استخراج مختصات..."
        thread {
            try {
                val file=File(cacheDir,"dxflib_input.dxf")
                contentResolver.openInputStream(uri).use { input ->
                    requireNotNull(input) { "امکان بازکردن فایل وجود ندارد" }.use { src ->
                        file.outputStream().use { dst -> src.copyTo(dst) }
                    }
                }
                val report=JSONObject(DxflibNative.parseFile(file.absolutePath))
                if(!report.optBoolean("ok")) throw IllegalStateException(report.optString("error","خطای پارس DXF"))
                val paths=report.getJSONArray("paths")
                runOnUiThread {
                    progress.visibility=View.GONE
                    drawing?.let { root.removeView(it) }
                    val view=DxfGeometryView(this,report)
                    drawing=view
                    root.addView(view,LinearLayout.LayoutParams(-1,0,1f))
                    status.text="نقشه بارگذاری شد | مسیرهای هندسی: ${report.optInt("pathCount")} | زوم با دو انگشت، جابه‌جایی با یک انگشت"
                }
            } catch(e:Exception) {
                runOnUiThread { progress.visibility=View.GONE; status.text="خطا: ${e.message}" }
            }
        }
    }
}

private class DxfGeometryView(context:Activity, data:JSONObject) : View(context) {
    private data class PathData(val points:List<Pair<Double,Double>>, val closed:Boolean)
    private val paths=mutableListOf<PathData>()
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color=Color.rgb(80,220,190); style=Paint.Style.STROKE; strokeWidth=1.5f
    }
    private val bounds=RectF()
    private var zoom=1f
    private var panX=0f
    private var panY=0f
    private var fitted=false
    private var lastX=0f
    private var lastY=0f
    private val scaleDetector=ScaleGestureDetector(context,object:ScaleGestureDetector.SimpleOnScaleGestureListener(){
        override fun onScale(detector:ScaleGestureDetector):Boolean {
            zoom=(zoom*detector.scaleFactor).coerceIn(0.00001f,100000f)
            invalidate(); return true
        }
    })
    init {
        val arr=data.getJSONArray("paths")
        for(i in 0 until arr.length()) {
            val item=arr.getJSONObject(i); val pts=item.getJSONArray("points")
            val list=ArrayList<Pair<Double,Double>>(pts.length())
            for(j in 0 until pts.length()) { val p=pts.getJSONArray(j); list.add(p.getDouble(0) to p.getDouble(1)) }
            if(list.size>=2) paths.add(PathData(list,item.optBoolean("closed")))
        }
    }
    override fun onDraw(canvas:Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.rgb(7,15,27))
        if(paths.isEmpty()) return
        if(!fitted && width>0 && height>0) fit()
        canvas.save()
        canvas.translate(width/2f+panX,height/2f+panY)
        canvas.scale(zoom,-zoom)
        for(item in paths) {
            val pts=item.points
            val path=Path()
            path.moveTo(pts[0].first.toFloat(),pts[0].second.toFloat())
            for(i in 1 until pts.size) path.lineTo(pts[i].first.toFloat(),pts[i].second.toFloat())
            if(item.closed) path.close()
            canvas.drawPath(path,paint)
        }
        canvas.restore()
    }
    private fun fit() {
        var minX=Double.POSITIVE_INFINITY; var minY=Double.POSITIVE_INFINITY
        var maxX=Double.NEGATIVE_INFINITY; var maxY=Double.NEGATIVE_INFINITY
        for(item in paths) for(p in item.points) {
            minX=min(minX,p.first); maxX=max(maxX,p.first)
            minY=min(minY,p.second); maxY=max(maxY,p.second)
        }
        val w=max(1e-9,maxX-minX); val h=max(1e-9,maxY-minY)
        val sx=(width*0.90f/w).toFloat(); val sy=(height*0.90f/h).toFloat()
        zoom=min(sx,sy).coerceIn(0.000001f,1000000f)
        panX=(((minX+maxX)/2.0).toFloat()*-zoom)
        panY=(((minY+maxY)/2.0).toFloat()*zoom)
        fitted=true
    }
    override fun onTouchEvent(event:MotionEvent):Boolean {
        scaleDetector.onTouchEvent(event)
        when(event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { lastX=event.x; lastY=event.y }
            MotionEvent.ACTION_MOVE -> if(event.pointerCount==1 && !scaleDetector.isInProgress) {
                panX+=event.x-lastX; panY+=event.y-lastY; invalidate()
                lastX=event.x; lastY=event.y
            }
            MotionEvent.ACTION_UP,MotionEvent.ACTION_CANCEL -> performClick()
        }
        return true
    }
    override fun performClick():Boolean { super.performClick(); return true }
}
