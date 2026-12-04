package com.surveyingpro.cad

import java.util.Random
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

data class CadEntity(val xy: DoubleArray, val closed: Boolean = false) {
    val vertexCount: Int get() = xy.size / 2
    private val cachedBounds: DoubleArray by lazy(LazyThreadSafetyMode.PUBLICATION) {
        var ax = Double.POSITIVE_INFINITY; var ay = Double.POSITIVE_INFINITY
        var bx = Double.NEGATIVE_INFINITY; var by = Double.NEGATIVE_INFINITY
        var i = 0
        while (i + 1 < xy.size) {
            ax = min(ax, xy[i]); bx = max(bx, xy[i])
            ay = min(ay, xy[i + 1]); by = max(by, xy[i + 1]); i += 2
        }
        doubleArrayOf(ax, ay, bx, by)
    }
    val minX: Double get() = cachedBounds[0]
    val minY: Double get() = cachedBounds[1]
    val maxX: Double get() = cachedBounds[2]
    val maxY: Double get() = cachedBounds[3]
    fun bounds(): DoubleArray = cachedBounds
}

data class WorldRect(val minX: Double, val minY: Double, val maxX: Double, val maxY: Double)

class GeometryStore(private val cellSize: Double = 1000.0) {
    private data class FitSample(val minX: Double, val minY: Double, val maxX: Double, val maxY: Double) {
        val centerX get() = (minX + maxX) / 2.0
        val centerY get() = (minY + maxY) / 2.0
    }
    private val entities = ArrayList<CadEntity>()
    private val cells = HashMap<Long, MutableList<Int>>()
    private val overflow = ArrayList<Int>()
    // A bounded reservoir prevents fit-to-drawing from copying/sorting millions of entities.
    private val fitSamples = ArrayList<FitSample>(MAX_FIT_SAMPLES)
    private val sampler = Random(0x5A17C0DEL)
    private var entitiesSeen = 0L

    @Synchronized fun add(entity: CadEntity) {
        if (entity.vertexCount == 0) return
        val id = entities.size
        entities.add(entity)
        val b = entity.bounds()
        val sample = FitSample(b[0], b[1], b[2], b[3])
        entitiesSeen++
        if (fitSamples.size < MAX_FIT_SAMPLES) {
            fitSamples.add(sample)
        } else {
            val slot = (sampler.nextDouble() * entitiesSeen).toLong()
            if (slot < MAX_FIT_SAMPLES) fitSamples[slot.toInt()] = sample
        }
        val x0 = floor(b[0] / cellSize).toLong(); val x1 = floor(b[2] / cellSize).toLong()
        val y0 = floor(b[1] / cellSize).toLong(); val y1 = floor(b[3] / cellSize).toLong()
        val count = (x1 - x0 + 1) * (y1 - y0 + 1)
        if (count > 4096) { overflow.add(id); return }
        var x = x0
        while (x <= x1) { var y = y0; while (y <= y1) { cells.getOrPut(key(x,y)) { ArrayList() }.add(id); y++ }; x++ }
    }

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

    /** Returns median center X/Y and the 90th-percentile sampled radius, without copying all entities. */
    @Synchronized fun fitTarget(): DoubleArray? {
        if (fitSamples.isEmpty()) return null
        val cxValues = fitSamples.map { it.centerX }.sorted()
        val cyValues = fitSamples.map { it.centerY }.sorted()
        fun median(values: List<Double>) = values[(values.size - 1) / 2]
        val cx = median(cxValues)
        val cy = median(cyValues)
        val radii = fitSamples.map { s ->
            max(max(abs(s.minX - cx), abs(s.maxX - cx)), max(abs(s.minY - cy), abs(s.maxY - cy)))
        }.sorted()
        val radius = radii[((radii.size - 1) * 0.90).toInt()].coerceAtLeast(1.0)
        return doubleArrayOf(cx, cy, radius)
    }

    @Synchronized fun all(): List<CadEntity> = entities.toList()
    @Synchronized fun clear() {
        entities.clear(); cells.clear(); overflow.clear()
        fitSamples.clear(); entitiesSeen = 0L
    }
    @Synchronized fun size(): Int = entities.size
    private fun key(x:Long,y:Long)= (x shl 32) xor (y and 0xffffffffL)
    private fun intersects(e:CadEntity,r:WorldRect):Boolean {
        val b=e.bounds(); return b[2]>=r.minX && b[0]<=r.maxX && b[3]>=r.minY && b[1]<=r.maxY
    }
    private companion object { const val MAX_FIT_SAMPLES = 2048 }
}
