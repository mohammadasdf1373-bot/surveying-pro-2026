package com.surveyingpro

/**
 * Smart parcel layout geometry. This module is isolated from the production
 * CAD renderer/document: it only calculates candidate parcels and never
 * mutates source drawing entities.
 *
 * FRONTAGE means strip width measured along the picked baseline.
 * DEPTH means strip depth measured perpendicular to the baseline; the cut
 * lines are therefore parallel to the picked baseline.
 */
internal object SmartParcelLayoutGeometry {
    enum class Direction { FRONTAGE, DEPTH }

    private fun slicingAxis(
        baselineE: Double,
        baselineN: Double,
        direction: Direction
    ): Pair<Double, Double>? {
        val length = kotlin.math.hypot(baselineE, baselineN)
        if (!length.isFinite() || length <= 1e-8) return null
        val e = baselineE / length
        val n = baselineN / length
        return when (direction) {
            Direction.FRONTAGE -> Pair(-n, e)
            Direction.DEPTH -> Pair(e, n)
        }
    }

    fun fixedWidth(
        polygon: List<Vertex>,
        value: Double,
        baselineE: Double,
        baselineN: Double,
        direction: Direction
    ): List<SplitGeometry.Piece>? {
        if (!value.isFinite() || value <= 0.0) return null
        val axis = slicingAxis(baselineE, baselineN, direction) ?: return null
        return SplitGeometry.fixedWidth(polygon, value, axis.first, axis.second)
    }

    fun targetArea(
        polygon: List<Vertex>,
        area: Double,
        minimumWidth: Double,
        baselineE: Double,
        baselineN: Double,
        direction: Direction
    ): List<SplitGeometry.Piece>? {
        if (!area.isFinite() || area <= 0.0 ||
            !minimumWidth.isFinite() || minimumWidth < 0.0) return null
        val axis = slicingAxis(baselineE, baselineN, direction) ?: return null
        return SplitGeometry.targetArea(polygon, area, minimumWidth, axis.first, axis.second)
    }

    fun remainderAfterArea(
        polygon: List<Vertex>,
        acceptedArea: Double,
        baselineE: Double,
        baselineN: Double,
        direction: Direction
    ): SplitGeometry.Piece? {
        val axis = slicingAxis(baselineE, baselineN, direction) ?: return null
        return SplitGeometry.remainderAfterArea(polygon, acceptedArea, axis.first, axis.second)
    }
}
