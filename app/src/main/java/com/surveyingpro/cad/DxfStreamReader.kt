package com.surveyingpro.cad

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader

/** Reads DXF group-code/value pairs sequentially; only one DXF entity is buffered at a time. */
object DxfStreamReader {
    fun read(input: InputStream, onEntity: (CadEntity) -> Unit, onProgress: (Long) -> Unit = {}) {
        val reader = BufferedReader(InputStreamReader(input, Charsets.US_ASCII), 64 * 1024)
        var codeLine: String?
        var entityType = ""
        val fields = ArrayList<Pair<Int, String>>(32)
        var lines = 0L
        fun flush() {
            if (entityType.isEmpty()) return
            val e = decode(entityType, fields)
            if (e != null) onEntity(e)
            fields.clear()
        }
        while (true) {
            codeLine = reader.readLine() ?: break
            val value = reader.readLine() ?: break
            lines += 2
            val code = codeLine.trim().toIntOrNull() ?: continue
            if (code == 0) {
                flush()
                entityType = value.trim().uppercase()
            } else if (entityType.isNotEmpty()) fields.add(code to value.trim())
            if (lines % 20000L == 0L) onProgress(lines)
        }
        flush()
    }
    private fun decode(type: String, f: List<Pair<Int,String>>): CadEntity? {
        if (type !in setOf("LINE","LWPOLYLINE","POLYLINE","POINT")) return null
        val xs = ArrayList<Double>(); val ys = ArrayList<Double>()
        fun first(code:Int)=f.firstOrNull { it.first==code }?.second?.toDoubleOrNull()
        if (type == "LINE") {
            val x1=first(10) ?: return null; val y1=first(20) ?: return null
            val x2=first(11) ?: return null; val y2=first(21) ?: return null
            return CadEntity(doubleArrayOf(x1,y1,x2,y2))
        }
        if (type == "POINT") {
            val x=first(10) ?: return null; val y=first(20) ?: return null
            return CadEntity(doubleArrayOf(x,y))
        }
        var pendingX: Double? = null
        for ((code,value) in f) {
            if (code == 10) pendingX = value.toDoubleOrNull()
            if (code == 20 && pendingX != null) {
                val y=value.toDoubleOrNull()
                if (y != null) { xs.add(pendingX!!); ys.add(y) }
                pendingX=null
            }
        }
        if (xs.isEmpty()) return null
        val xy=DoubleArray(xs.size*2)
        for(i in xs.indices){ xy[i*2]=xs[i]; xy[i*2+1]=ys[i] }
        val closed = f.any { it.first==70 && ((it.second.toIntOrNull() ?: 0) and 1)==1 }
        return CadEntity(xy, closed)
    }
}
