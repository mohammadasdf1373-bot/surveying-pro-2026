package com.surveyingpro.cad

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

data class CadEntity(
    val xy: DoubleArray,
    val closed: Boolean = false,
    val layer: String = "0",
    val colorArgb: Int? = null,
    val kind: String = "GEOMETRY",
    val text: String = "",
    val textHeight: Double = 2.5,
    val rotationDegrees: Double = 0.0
) {
    val vertexCount: Int get() = xy.size / 2
    val minX: Double get() = bounds()[0]
    val minY: Double get() = bounds()[1]
    val maxX: Double get() = bounds()[2]
    val maxY: Double get() = bounds()[3]
    fun bounds(): DoubleArray {
        var ax = Double.POSITIVE_INFINITY; var ay = Double.POSITIVE_INFINITY
        var bx = Double.NEGATIVE_INFINITY; var by = Double.NEGATIVE_INFINITY
        var i = 0
        while (i + 1 < xy.size) {
            ax = min(ax, xy[i]); bx = max(bx, xy[i])
            ay = min(ay, xy[i + 1]); by = max(by, xy[i + 1]); i += 2
        }
        return doubleArrayOf(ax, ay, bx, by)
    }
}

data class WorldRect(val minX: Double, val minY: Double, val maxX: Double, val maxY: Double)

class GeometryStore(private val cellSize: Double = 1000.0) {
    private val entities = ArrayList<CadEntity>()
    private val cells = HashMap<Long, MutableList<Int>>()
    private val overflow = ArrayList<Int>()
    @Synchronized fun add(entity: CadEntity) {
        if (entity.vertexCount == 0) return
        val id = entities.size
        entities.add(entity)
        val b = entity.bounds()
        val x0 = floor(b[0] / cellSize).toLong(); val x1 = floor(b[2] / cellSize).toLong()
        val y0 = floor(b[1] / cellSize).toLong(); val y1 = floor(b[3] / cellSize).toLong()
        val count = (x1 - x0 + 1) * (y1 - y0 + 1)
        if (count > 4096) { overflow.add(id); return }
        var x = x0
        while (x <= x1) { var y = y0; while (y <= y1) { cells.getOrPut(key(x,y)) { ArrayList() }.add(id); y++ }; x++ }
    }
    @Synchronized fun addAll(batch: Collection<CadEntity>) { batch.forEach { add(it) } }
    @Synchronized fun query(r: WorldRect): List<CadEntity> {
        val found = LinkedHashSet<Int>()
        val x0 = floor(r.minX / cellSize).toLong(); val x1 = floor(r.maxX / cellSize).toLong()
        val y0 = floor(r.minY / cellSize).toLong(); val y1 = floor(r.maxY / cellSize).toLong()
        if ((x1-x0+1)*(y1-y0+1) > 10000) return entities.filter { intersects(it, r) }
        var x=x0
        while(x<=x1){ var y=y0; while(y<=y1){ cells[key(x,y)]?.let { found.addAll(it) }; y++ }; x++ }
        found.addAll(overflow)
        return found.asSequence().map { entities[it] }.filter { intersects(it,r) }.toList()
    }
    @Synchronized fun all(): List<CadEntity> = entities.toList()
    @Synchronized fun clear() { entities.clear(); cells.clear(); overflow.clear() }
    @Synchronized fun size(): Int = entities.size
    private fun key(x:Long,y:Long)= (x shl 32) xor (y and 0xffffffffL)
    private fun intersects(e:CadEntity,r:WorldRect):Boolean {
        val b=e.bounds(); return b[2]>=r.minX && b[0]<=r.maxX && b[3]>=r.minY && b[1]<=r.maxY
    }
}
