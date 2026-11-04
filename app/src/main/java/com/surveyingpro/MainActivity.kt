package com.surveyingpro

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.content.Intent
import android.graphics.*
import android.view.*
import android.widget.*
import java.util.Locale
import java.util.ArrayDeque
import kotlin.math.*

private const val BLUE = 0xFF29A8FF.toInt()
private const val BG = 0xFF070D16.toInt()
private const val ACCENT = 0xFF22D3C5.toInt()

data class SurveyPoint(
    val name: String,
    val e: Double,
    val n: Double,
    val z: Double
)

data class WorldPoint(val x: Double, val y: Double)
data class DrawLine(val a: WorldPoint, val b: WorldPoint)
data class DrawCircle(val c: WorldPoint, val radius: Double)
data class DrawText(val p: WorldPoint, val value: String)

enum class ToolMode {
    SELECT, POINT, LINE, POLYLINE,
    CIRCLE, TEXT, PAN, MOVE, MEASURE
}

class MainActivity : Activity() {

    private lateinit var map: SurveyCanvas
    private lateinit var status: TextView

    private var currentFile = "No file"
    private val OPEN_GSI = 10
    private val SAVE_DXF = 11
    private var pendingDxf = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(7), dp(12), dp(7))
            setBackgroundColor(0xFF101318.toInt())
        }

        header.addView(TextView(this).apply {
            text = "♛"
            textSize = 27f
            gravity = Gravity.CENTER
            setTextColor(0xFFFFC928.toInt())
        }, LinearLayout.LayoutParams(dp(42), dp(46)))

        val brand = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }

        brand.addView(TextView(this).apply {
            text = "SURVEYING PRO  |  CAD"
            textSize = 16f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
        })

        brand.addView(TextView(this).apply {
            text = "GSI FIELD • DRAWING EDITOR"
            textSize = 9f
            setTextColor(0xFF9CA8B8.toInt())
            gravity = Gravity.CENTER
        })

        header.addView(brand, LinearLayout.LayoutParams(0, -2, 1f))

        header.addView(topButton("GSI") { openGsi() })
        header.addView(topButton("DXF") { saveDxf() })

        root.addView(header, LinearLayout.LayoutParams(-1, dp(58)))

        root.addView(View(this).apply {
            setBackgroundColor(0xFF2878E8.toInt())
        }, LinearLayout.LayoutParams(-1, dp(2)))

        val commandScroll = horizontalScroller()

        val commandRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(3), dp(4), dp(3))
        }

        listOf(
            "⋯\nMORE" to { showToolsHelp() },
            "⛶\nFIT" to { map.fitAll() },
            "↶\nUNDO" to { map.undo() },
            "▣\nSAVE" to { saveDxf() }
        ).forEach {
            commandRow.addView(commandButton(it.first, it.second))
        }

        commandScroll.addView(commandRow)
        root.addView(commandScroll, LinearLayout.LayoutParams(-1, dp(58)))

        map = SurveyCanvas(this)
        map.setBackgroundColor(Color.BLACK)

        map.onSelection = { pt ->
            status.text = if (pt == null) summary()
            else "${pt.name}   E ${fmt(pt.e)}   N ${fmt(pt.n)}   Z ${fmt(pt.z)}"
        }

        map.onMessage = {
            status.text = it
        }

        val drawingArea = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        drawingArea.addView(map, FrameLayout.LayoutParams(-1, -1))

        val paletteScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            background = rounded(0xE6101824.toInt(), 24)
            elevation = dp(8).toFloat()
        }

        val palette = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(3), dp(5), dp(3), dp(5))
        }

        val sideTools = listOf(
            "⌖\nSelect" to ToolMode.SELECT,
            "✎\nPoint" to ToolMode.POINT,
            "／\nLine" to ToolMode.LINE,
            "⌁\nPolyline" to ToolMode.POLYLINE,
            "◯\nCircle" to ToolMode.CIRCLE,
            "T\nText" to ToolMode.TEXT,
            "✋\nPan" to ToolMode.PAN,
            "↔\nMove" to ToolMode.MOVE,
            "📏\nMeasure" to ToolMode.MEASURE
        )

        sideTools.forEach { (label, mode) ->
            palette.addView(sideToolButton(label) {
                map.setMode(mode)
            })
        }

        palette.addView(sideToolButton("↶\nUndo") { map.undo() })
        palette.addView(sideToolButton("⌗\nFit") { map.fitAll() })

        paletteScroll.addView(palette)

        val sideLp = FrameLayout.LayoutParams(
            dp(62), -2,
            Gravity.START or Gravity.CENTER_VERTICAL
        )

        sideLp.setMargins(dp(7), 0, 0, 0)
        drawingArea.addView(paletteScroll, sideLp)

        status = TextView(this).apply {
            text = summary()
            textSize = 10f
            setTextColor(Color.WHITE)
            setPadding(dp(8), dp(5), dp(8), dp(5))
            background = rounded(0xCC111820.toInt(), 8)
        }

        val statusLp = FrameLayout.LayoutParams(
            -2, -2,
            Gravity.TOP or Gravity.END
        )

        statusLp.setMargins(0, dp(7), dp(7), 0)
        drawingArea.addView(status, statusLp)

        root.addView(drawingArea, LinearLayout.LayoutParams(-1, 0, 1f))

        root.addView(View(this).apply {
            setBackgroundColor(0xFF2878E8.toInt())
        }, LinearLayout.LayoutParams(-1, dp(2)))

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xFF101318.toInt())
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }

        val bottomItems = listOf(
            "▤\nPOINTS" to { showPointList() },
            "⚒\nTOOLS" to { showToolsHelp() },
            "◇\n3D" to {
                Toast.makeText(this, "3D planned", Toast.LENGTH_SHORT).show()
            },
            "▱\nLAYER" to {
                Toast.makeText(this, "Default layer: POINTS", Toast.LENGTH_SHORT).show()
            },
            "⌖\nXY" to { map.fitAll() },
            "✎\nDRAW" to { map.setMode(ToolMode.LINE) },
            "↔\nMEASURE" to { map.setMode(ToolMode.MEASURE) }
        )

        bottomItems.forEachIndexed { index, item ->

            val b = Button(this).apply {
                text = item.first
                textSize = 9f
                isAllCaps = false

                setTextColor(
                    if (index == 5) 0xFFFF9B32.toInt()
                    else 0xFFB9C4D0.toInt()
                )

                background = rounded(
                    if (index == 5) 0xFF26374B.toInt()
                    else Color.TRANSPARENT, 12
                )

                minWidth = 0
                minHeight = dp(54)
                setPadding(0, 0, 0, 0)
                setOnClickListener { item.second() }
            }

            bottom.addView(b, LinearLayout.LayoutParams(0, dp(58), 1f))
        }

        root.addView(bottom)
        setContentView(root)
    }

    private fun commandButton(label: String, action: () -> Unit) =
        Button(this).apply {
            text = label
            textSize = 10f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = rounded(0xFF171D27.toInt(), 5)
            minWidth = dp(65)
            minHeight = dp(48)
            setPadding(dp(4), 0, dp(4), 0)
            setOnClickListener { action() }
        }

    private fun sideToolButton(label: String, action: () -> Unit) =
        Button(this).apply {
            text = label
            textSize = 10f
            isAllCaps = false
            setTextColor(0xFFD7E0EA.toInt())
            background = rounded(Color.TRANSPARENT, 8)
            minWidth = dp(54)
            minHeight = dp(57)
            setPadding(0, dp(2), 0, dp(2))
            setOnClickListener { action() }
        }

    private fun horizontalScroller() =
        HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(0xFF0B1523.toInt())
        }

    private fun dp(value: Int) =
        (value * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radius: Int) =
        android.graphics.drawable.GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
        }

    private fun topButton(label: String, action: () -> Unit) =
        Button(this).apply {
            text = label
            textSize = 10f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = rounded(0xFF17618A.toInt(), 12)
            minHeight = dp(42)
            minWidth = dp(66)
            setPadding(dp(8), 0, dp(8), 0)
            setOnClickListener { action() }
        }

    private fun openGsi() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            type = "*/*"
            addCategory(Intent.CATEGORY_OPENABLE)
        }
        startActivityForResult(i, OPEN_GSI)
    }

    private fun saveDxf() {
        if (!::map.isInitialized || map.isEmpty()) {
            Toast.makeText(this, "Nothing to export", Toast.LENGTH_SHORT).show()
            return
        }

        pendingDxf = map.toDxf()

        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/dxf"
            putExtra(Intent.EXTRA_TITLE, "SurveyingPro.dxf")
        }

        startActivityForResult(i, SAVE_DXF)
    }

    @Deprecated("Deprecated Android API")
    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?
    ) {
        super.onActivityResult(requestCode, resultCode, data)

        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return

        try {
            when (requestCode) {

                OPEN_GSI -> {
                    val text = contentResolver.openInputStream(uri)
                        ?.bufferedReader()?.use { it.readText() } ?: ""

                    val parsed = GsiParser.parse(text)
                    map.setPoints(parsed)

                    currentFile = uri.lastPathSegment ?: "GSI file"
                    status.text = "$currentFile | ${parsed.size} points"

                    Toast.makeText(
                        this,
                        "${parsed.size} points loaded",
                        Toast.LENGTH_SHORT
                    ).show()
                }

                SAVE_DXF -> {
                    contentResolver.openOutputStream(uri)
                        ?.bufferedWriter()?.use { it.write(pendingDxf) }

                    Toast.makeText(this, "DXF saved", Toast.LENGTH_SHORT).show()
                }
            }
        } catch (e: Exception) {
            Toast.makeText(this, "Error: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun summary() =
        "$currentFile | ${if (::map.isInitialized) map.pointCount() else 0} points"

    private fun showPointList() {
        val pts = map.getPoints()

        if (pts.isEmpty()) return

        val lines = pts.take(200).joinToString("\n") {
            "${it.name}   E:${fmt(it.e)}   N:${fmt(it.n)}   Z:${fmt(it.z)}"
        }

        AlertDialog.Builder(this)
            .setTitle("Survey points (${pts.size})")
            .setMessage(lines)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun showToolsHelp() {
        AlertDialog.Builder(this)
            .setTitle("راهنمای ابزارها")
            .setMessage("""
                انتخاب: انتخاب نقطه یا عارضه
                نقطه: ایجاد نقطه جدید با لمس صفحه
                خط: با دو لمس خط ایجاد می‌شود
                پلی‌لاین: لمس‌های متوالی؛ لمس طولانی برای پایان
                دایره: مرکز و سپس شعاع را مشخص کنید
                متن: محل درج متن را لمس کنید
                جابه‌جایی: ابزار Move را انتخاب کنید؛ انگشت را روی مارکر نقطه بگذارید و بدون برداشتن انگشت آن را بکشید
                اندازه‌گیری: دو نقطه را لمس کنید تا فاصله نمایش داده شود
                حرکت صفحه: با کشیدن دو انگشت یا انتخاب ابزار Pan
            """.trimIndent())
            .setPositiveButton("باشه", null)
            .show()
    }
}

private fun fmt(v: Double): String = String.format(Locale.US, "%.3f", v)

/** Lightweight GSI reader. Keeps the original point identifier/description word intact. */
object GsiParser {
    fun parse(source: String): List<SurveyPoint> {
        val result = mutableListOf<SurveyPoint>()
        val lines = source.replace("\r", "").split("\n")
        for (line in lines) {
            if (line.isBlank()) continue
            val words = Regex("(\\d{2})\\.{1,2}([A-Za-z0-9]{2,3})\\+([+-]?\\d+)")
                .findAll(line).toList()
            if (words.isEmpty()) continue
            val values = words.associate { m ->
                val key = m.groupValues[1]
                key to m.groupValues[3].toDoubleOrNull()
            }
            fun value(vararg keys: String): Double? = keys.firstNotNullOfOrNull { values[it] }
            val eRaw = value("81", "21") ?: continue
            val nRaw = value("82", "22") ?: continue
            val zRaw = value("83", "31") ?: 0.0
            // Word 11 carries point number and, on many instruments, its description.
            val idMatch = words.firstOrNull { it.groupValues[1] == "11" }
            val idWord = idMatch?.groupValues?.get(3)
            val pointNo = idWord?.trimStart('0')?.ifBlank { "0" } ?: (result.size + 1).toString()
            // Keep the free-text suffix of GSI word 11 (for example M38) as the point description.
            val desc = idMatch?.let { line.substring(it.range.last + 1).trim().takeWhile { ch -> !ch.isWhitespace() } }
            val name = if (!desc.isNullOrBlank()) "$pointNo $desc" else pointNo
            // 81/82/83 and 31 are millimetre-style integer words in this sample format;
            // 21/22 are decimal coordinate words with six implied decimal places.
            val e = if (values.containsKey("81")) eRaw / 1000.0 else eRaw / 1_000_000.0
            val n = if (values.containsKey("82")) nRaw / 1000.0 else nRaw / 1_000_000.0
            val z = if (values.containsKey("83") || values.containsKey("31")) zRaw / 1000.0 else zRaw
            if (e.isFinite() && n.isFinite()) result.add(SurveyPoint(name, e, n, z))
        }
        return result
    }
}

class SurveyCanvas(context: android.content.Context) : View(context) {
    private val points = mutableListOf<SurveyPoint>()
    private val lines = mutableListOf<DrawLine>()
    private val circles = mutableListOf<DrawCircle>()
    private val labels = mutableListOf<DrawText>()
    private val undoStack = ArrayDeque<() -> Unit>()
    var onSelection: ((SurveyPoint?) -> Unit)? = null
    var onMessage: ((String) -> Unit)? = null
    private var mode = ToolMode.SELECT
    private var scale = 1.0
    private var offsetX = 0.0
    private var offsetY = 0.0
    private var selected: Int? = null
    private var first: WorldPoint? = null
    private var preview: WorldPoint? = null
    private var dragStart: WorldPoint? = null
    private var movingIndex: Int? = null
    private var movingOriginal: SurveyPoint? = null
    private var moveChanged = false
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var multiTouch = false
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    fun setMode(value: ToolMode) {
        mode = value; first = null; preview = null; movingIndex = null; movingOriginal = null; moveChanged = false
        onMessage?.invoke("ابزار: $value"); invalidate()
    }
    fun setPoints(items: List<SurveyPoint>) {
        points.clear(); points.addAll(items); lines.clear(); circles.clear(); labels.clear()
        selected = null; first = null; fitAll(); onSelection?.invoke(null)
    }
    fun getPoints() = points.toList()
    fun pointCount() = points.size
    fun isEmpty() = points.isEmpty() && lines.isEmpty() && circles.isEmpty() && labels.isEmpty()

    private fun worldToScreen(p: WorldPoint): PointF = PointF(
        (width / 2.0 + (p.x - offsetX) * scale).toFloat(),
        (height / 2.0 - (p.y - offsetY) * scale).toFloat())
    private fun screenToWorld(x: Float, y: Float) = WorldPoint(
        offsetX + (x - width / 2.0) / scale,
        offsetY - (y - height / 2.0) / scale)
    private fun pointWorld(p: SurveyPoint) = WorldPoint(p.e, p.n)

    fun fitAll() {
        if (width <= 0 || height <= 0) return
        if (points.isEmpty() && lines.isEmpty()) { scale = 1.0; offsetX = 0.0; offsetY = 0.0; invalidate(); return }
        val xs = mutableListOf<Double>(); val ys = mutableListOf<Double>()
        points.forEach { xs.add(it.e); ys.add(it.n) }
        lines.forEach { xs.add(it.a.x); xs.add(it.b.x); ys.add(it.a.y); ys.add(it.b.y) }
        val minX = xs.minOrNull() ?: 0.0; val maxX = xs.maxOrNull() ?: 1.0
        val minY = ys.minOrNull() ?: 0.0; val maxY = ys.maxOrNull() ?: 1.0
        offsetX = (minX + maxX) / 2; offsetY = (minY + maxY) / 2
        val dx = maxX - minX; val dy = maxY - minY
        scale = min((width * .78) / max(dx, 0.01), (height * .78) / max(dy, 0.01)).coerceIn(0.000001, 1e9)
        invalidate()
    }
    fun undo() { if (undoStack.isNotEmpty()) { undoStack.removeLast().invoke(); invalidate() } }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        c.drawColor(Color.rgb(7, 13, 22))
        paint.color = 0xFF172433.toInt(); paint.strokeWidth = 1f
        val step = 50f
        var x = (width / 2f) % step
        while (x < width) { c.drawLine(x, 0f, x, height.toFloat(), paint); x += step }
        var y = (height / 2f) % step
        while (y < height) { c.drawLine(0f, y, width.toFloat(), y, paint); y += step }
        paint.color = 0xFF29A8FF.toInt(); paint.strokeWidth = 2.5f; paint.style = Paint.Style.STROKE
        lines.forEach { val a=worldToScreen(it.a); val b=worldToScreen(it.b); c.drawLine(a.x,a.y,b.x,b.y,paint) }
        circles.forEach { val p=worldToScreen(it.c); c.drawCircle(p.x,p.y,(it.radius*scale).toFloat(),paint) }
        if (first != null && preview != null) {
            val a=worldToScreen(first!!); val b=worldToScreen(preview!!)
            paint.color=ACCENT; paint.strokeWidth=3f; paint.pathEffect=DashPathEffect(floatArrayOf(10f,7f),0f)
            c.drawLine(a.x,a.y,b.x,b.y,paint); paint.pathEffect=null
        }
        paint.style=Paint.Style.FILL; paint.textSize=12f
        points.forEachIndexed { i,p ->
            val s=worldToScreen(pointWorld(p)); paint.color=if (selected==i) 0xFFFFB347.toInt() else 0xFF29A8FF.toInt()
            c.drawCircle(s.x,s.y,if(selected==i) 8f else 5f,paint)
            paint.color=Color.WHITE; c.drawText(p.name,s.x+8f,s.y-8f,paint)
        }
        labels.forEach { val s=worldToScreen(it.p); paint.color=Color.WHITE; c.drawText(it.value,s.x,s.y,paint) }
    }

    private fun nearest(x: Float,y: Float): Int? {
        var best:Int?=null; var dist=22.0
        points.forEachIndexed { i,p -> val s=worldToScreen(pointWorld(p)); val d=hypot((s.x-x).toDouble(),(s.y-y).toDouble()); if(d<dist){dist=d;best=i} }
        return best
    }
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.pointerCount > 1) {
            if(event.actionMasked==MotionEvent.ACTION_MOVE){
                val old=scale; val factor=event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                val dx=event.getX(0)-event.getX(1); val dy=event.getY(0)-event.getY(1)
                val span=hypot(dx.toDouble(),dy.toDouble()).toFloat(); if(!multiTouch){lastTouchX=span;multiTouch=true}
                else if(lastTouchX>0f){val f=(span/lastTouchX).coerceIn(.8f,1.25f); scale=(scale*f).coerceIn(1e-7,1e10); lastTouchX=span}
                val mx=(event.getX(0)+event.getX(1))/2; val my=(event.getY(0)+event.getY(1))/2
                offsetX -= (mx-width/2.0)/old - (mx-width/2.0)/scale
                offsetY += (my-height/2.0)/old - (my-height/2.0)/scale
                invalidate()
            }
            return true
        }
        if(event.actionMasked==MotionEvent.ACTION_UP) multiTouch=false
        when(event.actionMasked){
            MotionEvent.ACTION_DOWN -> {
                lastTouchX=event.x; lastTouchY=event.y
                preview=screenToWorld(event.x,event.y)
                if (mode == ToolMode.MOVE) {
                    movingIndex = nearest(event.x, event.y)
                    movingOriginal = movingIndex?.let { points[it] }
                    moveChanged = false
                    if (movingIndex == null) onMessage?.invoke("برای جابه‌جایی، انگشت را روی مارکر نقطه بگذارید و بکشید")
                    else { selected = movingIndex; onSelection?.invoke(points[movingIndex!!]) }
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                preview=screenToWorld(event.x,event.y)
                if(mode==ToolMode.PAN){
                    val dx=event.x-lastTouchX; val dy=event.y-lastTouchY
                    offsetX-=dx/scale; offsetY+=dy/scale
                    lastTouchX=event.x;lastTouchY=event.y
                }
                if(mode==ToolMode.MOVE && movingIndex!=null){
                    val w=screenToWorld(event.x,event.y); val i=movingIndex!!
                    val old=points[i]; points[i]=old.copy(e=w.x,n=w.y)
                    moveChanged = true
                }
                invalidate(); return true
            }
            MotionEvent.ACTION_UP -> {
                val w=screenToWorld(event.x,event.y)
                when(mode){
                    ToolMode.PAN -> Unit
                    ToolMode.SELECT -> { selected=nearest(event.x,event.y); onSelection?.invoke(selected?.let{points[it]}) }
                    ToolMode.MOVE -> {
                        val i = movingIndex
                        val original = movingOriginal
                        if (i != null && original != null && moveChanged) {
                            val finalPoint = points[i]
                            undoStack.addLast { points[i] = original; selected = i }
                            selected = i
                            onMessage?.invoke("نقطه ${original.name} جابه‌جا شد؛ E ${fmt(finalPoint.e)}  N ${fmt(finalPoint.n)}")
                            onSelection?.invoke(finalPoint)
                        } else if (i != null) {
                            onMessage?.invoke("نقطه ${points[i].name} انتخاب شد؛ برای جابه‌جایی آن را بکشید")
                        }
                        movingIndex = null; movingOriginal = null; moveChanged = false
                    }
                    ToolMode.POINT -> { val p=SurveyPoint("P${points.size+1}",w.x,w.y,0.0); points.add(p); undoStack.addLast{points.removeAt(points.lastIndex)} }
                    ToolMode.LINE, ToolMode.MEASURE, ToolMode.CIRCLE -> {
                        if(first==null) first=w else { val a=first!!; when(mode){
                            ToolMode.LINE -> {lines.add(DrawLine(a,w));undoStack.addLast{lines.removeAt(lines.lastIndex)}}
                            ToolMode.MEASURE -> onMessage?.invoke("فاصله: ${fmt(hypot(w.x-a.x,w.y-a.y))} m")
                            ToolMode.CIRCLE -> {circles.add(DrawCircle(a,hypot(w.x-a.x,w.y-a.y)));undoStack.addLast{circles.removeAt(circles.lastIndex)}}
                            else -> Unit }; first=null }
                    }
                    ToolMode.POLYLINE -> { if(first==null) first=w else {val a=first!!;lines.add(DrawLine(a,w));undoStack.addLast{lines.removeAt(lines.lastIndex)};first=w} }
                    ToolMode.TEXT -> { val edit=EditText(context); AlertDialog.Builder(context).setTitle("متن").setView(edit).setPositiveButton("ثبت"){_,_->labels.add(DrawText(w,edit.text.toString()));invalidate()}.setNegativeButton("لغو",null).show() }
                }
                preview=null; invalidate(); return true
            }
        }
        return true
    }

    fun toDxf(): String {
        val out=StringBuilder("0\nSECTION\n2\nENTITIES\n")
        points.forEach { p -> out.append("0\nPOINT\n8\nPOINTS\n10\n${p.e}\n20\n${p.n}\n30\n${p.z}\n0\nTEXT\n8\nLABELS\n10\n${p.e}\n20\n${p.n}\n30\n${p.z}\n40\n1.5\n1\n${p.name}\n") }
        lines.forEach { l -> out.append("0\nLINE\n8\nLINES\n10\n${l.a.x}\n20\n${l.a.y}\n30\n0\n11\n${l.b.x}\n21\n${l.b.y}\n31\n0\n") }
        circles.forEach { v -> out.append("0\nCIRCLE\n8\nCIRCLES\n10\n${v.c.x}\n20\n${v.c.y}\n30\n0\n40\n${v.radius}\n") }
        labels.forEach { t -> out.append("0\nTEXT\n8\nTEXT\n10\n${t.p.x}\n20\n${t.p.y}\n30\n0\n40\n1.5\n1\n${t.value}\n") }
        out.append("0\nENDSEC\n0\nEOF\n"); return out.toString()
    }
}
