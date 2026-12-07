package com.surveyingpro.cad.engine

import kotlin.math.abs
import kotlin.math.hypot

/**
 * Persistent drawing-space model. Coordinates are always Double precision;
 * screen transforms belong to the renderer, never to these entities.
 */
@JvmInline
value class EntityId(val value: String)

data class Vec2(val x: Double, val y: Double) {
    init { require(x.isFinite() && y.isFinite()) { "Coordinates must be finite" } }
    operator fun plus(other: Vec2) = Vec2(x + other.x, y + other.y)
    operator fun minus(other: Vec2) = Vec2(x - other.x, y - other.y)
    operator fun times(scale: Double) = Vec2(x * scale, y * scale)
    fun distanceTo(other: Vec2): Double = hypot(x - other.x, y - other.y)
}

data class Vec3(val x: Double, val y: Double, val z: Double) {
    init { require(x.isFinite() && y.isFinite() && z.isFinite()) }
    fun horizontalDistanceTo(other: Vec3): Double = hypot(x - other.x, y - other.y)
}

data class CadStyle(
    val layer: String = "0",
    val colorArgb: Int? = null,
    val lineWeight: Double? = null,
    val visible: Boolean = true
)

sealed interface CadEntity {
    val id: EntityId
    val style: CadStyle
}

data class PointEntity(
    override val id: EntityId,
    val position: Vec3,
    val description: String = "",
    override val style: CadStyle = CadStyle()
) : CadEntity

data class LineEntity(
    override val id: EntityId,
    val start: Vec3,
    val end: Vec3,
    override val style: CadStyle = CadStyle()
) : CadEntity {
    init { require(start != end) { "A line must have non-zero length" } }
}

data class PolylineVertex(val position: Vec2, val bulge: Double = 0.0) {
    init { require(bulge.isFinite()) }
}

data class PolylineEntity(
    override val id: EntityId,
    val vertices: List<PolylineVertex>,
    val closed: Boolean,
    val elevation: Double = 0.0,
    override val style: CadStyle = CadStyle()
) : CadEntity {
    init {
        require(vertices.size >= if (closed) 3 else 2)
        require(elevation.isFinite())
    }
}

data class ArcEntity(
    override val id: EntityId,
    val center: Vec2,
    val radius: Double,
    val startAngleRadians: Double,
    val endAngleRadians: Double,
    override val style: CadStyle = CadStyle()
) : CadEntity {
    init {
        require(radius > 0.0 && radius.isFinite())
        require(startAngleRadians.isFinite() && endAngleRadians.isFinite())
    }
}

data class CircleEntity(
    override val id: EntityId,
    val center: Vec2,
    val radius: Double,
    override val style: CadStyle = CadStyle()
) : CadEntity {
    init { require(radius > 0.0 && radius.isFinite()) }
}

data class EllipseEntity(
    override val id: EntityId,
    val center: Vec2,
    val majorAxis: Vec2,
    val minorToMajorRatio: Double,
    val startParameter: Double = 0.0,
    val endParameter: Double = 2.0 * Math.PI,
    override val style: CadStyle = CadStyle()
) : CadEntity {
    init {
        require(hypot(majorAxis.x, majorAxis.y) > 0.0)
        require(minorToMajorRatio > 0.0 && minorToMajorRatio <= 1.0)
        require(startParameter.isFinite() && endParameter.isFinite())
    }
}

data class SplineEntity(
    override val id: EntityId,
    val degree: Int,
    val controlPoints: List<Vec3>,
    val knots: List<Double>,
    val weights: List<Double> = emptyList(),
    override val style: CadStyle = CadStyle()
) : CadEntity {
    init {
        require(degree >= 1 && controlPoints.size > degree)
        require(knots.size >= controlPoints.size + degree + 1)
        require(knots.zipWithNext().all { it.first <= it.second })
        require(weights.isEmpty() || weights.size == controlPoints.size)
        require(weights.all { it > 0.0 && it.isFinite() })
    }
}

data class BlockReferenceEntity(
    override val id: EntityId,
    val blockName: String,
    val insertion: Vec3,
    val scaleX: Double = 1.0,
    val scaleY: Double = 1.0,
    val rotationRadians: Double = 0.0,
    override val style: CadStyle = CadStyle()
) : CadEntity {
    init {
        require(blockName.isNotBlank())
        require(scaleX.isFinite() && scaleY.isFinite() && rotationRadians.isFinite())
    }
}

/** Boundary loops are stored separately from hatch styling for reuse by area tools. */
data class BoundaryLoop(
    val vertices: List<Vec2>,
    val isHole: Boolean = false
) {
    init { require(vertices.size >= 3) }
}

data class HatchPatternLine(
    val angleRadians: Double,
    val origin: Vec2,
    val delta: Vec2,
    val dashLengths: List<Double> = emptyList()
) {
    init {
        require(angleRadians.isFinite())
        require(dashLengths.all { it.isFinite() && abs(it) > 0.0 })
    }
}

data class HatchDefinition(
    val boundaryLoops: List<BoundaryLoop>,
    val patternName: String = "SOLID",
    val solid: Boolean = true,
    val patternAngleRadians: Double = 0.0,
    val patternScale: Double = 1.0,
    val patternLines: List<HatchPatternLine> = emptyList(),
    val colorArgb: Int = 0xFF808080.toInt(),
    val backgroundArgb: Int? = null
) {
    init {
        require(boundaryLoops.isNotEmpty())
        require(patternScale > 0.0 && patternScale.isFinite())
        require(patternAngleRadians.isFinite())
    }
}
