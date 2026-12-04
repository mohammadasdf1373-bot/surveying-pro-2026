package com.surveyingpro

/**
 * The single in-memory drawing model consumed by the production PlotView.
 *
 * Survey observations, imported CAD geometry, annotations and the design
 * surface are published as one atomic snapshot. Collections are retained by
 * reference so publishing a large drawing does not duplicate its memory.
 * The UI thread remains the only writer for live survey collections.
 */
class UnifiedDrawingEngine {
    data class Snapshot(
        val points: List<SurveyPoint>,
        val lines: List<List<Vertex>>,
        val activeLine: List<Vertex>,
        val surface: DesignSurface?,
        val texts: List<DxfText>,
        val hatches: List<HatchRegion>,
        val revision: Long
    )

    @Volatile
    private var current = Snapshot(
        emptyList(), emptyList(), emptyList(), null, emptyList(), emptyList(), 0L
    )

    fun publish(
        points: List<SurveyPoint>,
        lines: List<List<Vertex>>,
        activeLine: List<Vertex>,
        surface: DesignSurface?,
        texts: List<DxfText>,
        hatches: List<HatchRegion>
    ): Snapshot {
        val next = Snapshot(
            points, lines, activeLine, surface, texts, hatches,
            current.revision + 1L
        )
        current = next
        return next
    }

    fun snapshot(): Snapshot = current
}
