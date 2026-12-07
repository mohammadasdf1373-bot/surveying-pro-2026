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
    private val cachedBounds: DoubleArray = calculateBounds(xy)
    val minX: Double get() = cachedBounds[0]
    val minY: Double get() = cachedBounds[1]
    val maxX: Double get() = cachedBounds[2]
    val maxY: Double get() = cachedBounds[3]
    fun bounds(): DoubleArray = cachedBounds

    companion object {
        private fun calculateBounds(xy: DoubleArray): DoubleArray {
            var ax = Double.POSITIVE_INFINITY
            var ay = Double.POSITIVE_INFINITY
            var bx = Double.NEGATIVE_INFINITY
            var by = Double.NEGATIVE_INFINITY
            var i = 0
            while (i + 1 < xy.size) {
                val x = xy[i]
                val y = xy[i + 1]
                if (x < ax) ax = x
                if (x > bx) bx = x
                if (y < ay) ay = y
                if (y > by) by = y
                i += 2
            }
            return doubleArrayOf(ax, ay, bx, by)
        }
    }
}

data class WorldRect(val minX: Double, val minY: Double, val maxX: Double, val maxY: Double)

class GeometryStore(private val cellSize: Double = 1000.0) {
    private val entities = ArrayList<CadEntity>()
    private val cells = HashMap<Long, MutableList<Int>>()
    private val overflow = ArrayList<Int>()
    // Generation markers replace LinkedHashSet<Int> allocation on every frame.
    private var queryMarks = IntArray(0)
    private var queryGeneration = 0
    private var minX = Double.POSITIVE_INFINITY
    private var minY = Double.POSITIVE_INFINITY
    private var maxX = Double.NEGATIVE_INFINITY
    private var maxY = Double.NEGATIVE_INFINITY

    @Synchronized fun add(entity: CadEntity) {
        addUnlocked(entity)
    }

    /** One lock for a whole import batch; avoid re-entering add() for every entity. */
    @Synchronized fun addAll(batch: Collection<CadEntity>) {
        for (entity in batch) addUnlocked(entity)
    }

    private fun addUnlocked(entity: CadEntity) {
        if (entity.vertexCount == 0) return
        val id = entities.size
        entities.add(entity)
        val b = entity.bounds()
        if (b[0] < minX) minX = b[0]
        if (b[1] < minY) minY = b[1]
        if (b[2] > maxX) maxX = b[2]
        if (b[3] > maxY) maxY = b[3]

        val x0 = floor(b[0] / cellSize).toLong()
        val x1 = floor(b[2] / cellSize).toLong()
        val y0 = floor(b[1] / cellSize).toLong()
        val y1 = floor(b[3] / cellSize).toLong()
        val nx = x1 - x0 + 1
        val ny = y1 - y0 + 1
        if (nx <= 0L || ny <= 0L || nx > 4096L || ny > 4096L || nx * ny > 4096L) {
            overflow.add(id)
            return
        }
        var x = x0
        while (x <= x1) {
            var y = y0
            while (y <= y1) {
                cells.getOrPut(key(x, y)) { ArrayList() }.add(id)
                y++
            }
            x++
        }
    }

    @Synchronized fun query(r: WorldRect): List<CadEntity> {
        val result = ArrayList<CadEntity>()
        queryIntoUnlocked(r, result)
        return result
    }

    /**
     * Reuses the caller's viewport list and a primitive marker array. This avoids
     * allocating LinkedHashSet/Sequence/List objects for every pan, zoom or frame.
     * The destination must be owned by the calling render thread.
     */
    @Synchronized fun queryInto(r: WorldRect, destination: MutableList<CadEntity>) {
        queryIntoUnlocked(r, destination)
    }

    private fun queryIntoUnlocked(r: WorldRect, destination: MutableList<CadEntity>) {
        destination.clear()
        if (entities.isEmpty()) return
        if (queryMarks.size < entities.size) {
            queryMarks = queryMarks.copyOf(entities.size)
        }
        queryGeneration++
        if (queryGeneration == Int.MAX_VALUE) {
            queryMarks.fill(0)
            queryGeneration = 1
        }
        val stamp = queryGeneration

        val x0 = floor(r.minX / cellSize).toLong()
        val x1 = floor(r.maxX / cellSize).toLong()
        val y0 = floor(r.minY / cellSize).toLong()
        val y1 = floor(r.maxY / cellSize).toLong()
        val nx = x1 - x0 + 1
        val ny = y1 - y0 + 1

        if (nx <= 0L || ny <= 0L || nx > 10000L || ny > 10000L || nx * ny > 10000L) {
            for (entity in entities) {
                if (intersects(entity, r)) destination.add(entity)
            }
            return
        }

        var x = x0
        while (x <= x1) {
            var y = y0
            while (y <= y1) {
                val ids = cells[key(x, y)]
                if (ids != null) {
                    for (id in ids) {
                        if (queryMarks[id] != stamp) {
                            queryMarks[id] = stamp
                            val entity = entities[id]
                            if (intersects(entity, r)) destination.add(entity)
                        }
                    }
                }
                y++
            }
            x++
        }
        for (id in overflow) {
            if (queryMarks[id] != stamp) {
                queryMarks[id] = stamp
                val entity = entities[id]
                if (intersects(entity, r)) destination.add(entity)
            }
        }
    }

    @Synchronized fun all(): List<CadEntity> = entities.toList()
    /** Returns the drawing bounds without copying or scanning millions of entities. */
    @Synchronized fun bounds(): DoubleArray? =
        if (entities.isEmpty()) null else doubleArrayOf(minX, minY, maxX, maxY)

    @Synchronized fun clear() {
        entities.clear()
        cells.clear()
        overflow.clear()
        minX = Double.POSITIVE_INFINITY
        minY = Double.POSITIVE_INFINITY
        maxX = Double.NEGATIVE_INFINITY
        maxY = Double.NEGATIVE_INFINITY
    }

    @Synchronized fun size(): Int = entities.size
    private fun key(x: Long, y: Long) = (x shl 32) xor (y and 0xffffffffL)
    private fun intersects(e: CadEntity, r: WorldRect): Boolean {
        val b = e.bounds()
        return b[2] >= r.minX && b[0] <= r.maxX && b[3] >= r.minY && b[1] <= r.maxY
    }
}
