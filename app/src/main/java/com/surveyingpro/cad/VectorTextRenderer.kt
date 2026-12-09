package com.surveyingpro.cad

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.LruCache

/**
 * Converts fallback DXF text to cached vector outlines.
 *
 * This is a display-only renderer: it does not modify DXF entities, world
 * coordinates, text metrics, or the CAD geometry/hatch pipeline.
 */
internal object VectorTextRenderer {
    private data class Key(
        val text: String,
        val sizeBits: Int,
        val scaleXBits: Int,
        val skewXBits: Int,
        val typefaceName: String?
    )

    private data class Outline(val path: Path, val bounds: RectF)

    private val cache = object : LruCache<Key, Outline>(96) {}

    @Synchronized
    fun draw(
        canvas: Canvas,
        text: String,
        paint: Paint,
        anchorX: Float,
        anchorY: Float,
        rotationDegrees: Float,
        horizontalAlignment: Int,
        verticalAlignment: Int,
        defaultTopOffset: Float
    ): Boolean {
        if (text.isBlank() || text.contains('\n')) return false
        val key = Key(
            text,
            java.lang.Float.floatToIntBits(paint.textSize),
            java.lang.Float.floatToIntBits(paint.textScaleX),
            java.lang.Float.floatToIntBits(paint.textSkewX),
            paint.typeface?.toString()
        )
        val outline = cache.get(key) ?: run {
            val path = Path()
            // Android returns the actual glyph outlines, not a bitmap snapshot.
            paint.getTextPath(text, 0, text.length, 0f, 0f, path)
            if (path.isEmpty) return false
            val bounds = RectF()
            path.computeBounds(bounds, true)
            if (bounds.isEmpty) return false
            Outline(path, bounds).also { cache.put(key, it) }
        }

        val b = outline.bounds
        val horizontalOffset = when (horizontalAlignment) {
            1, 4 -> -(b.left + b.right) / 2f
            2, 5 -> -b.right
            else -> 0f
        }
        val verticalOffset = when (verticalAlignment) {
            1 -> -b.bottom
            2 -> -(b.top + b.bottom) / 2f
            3 -> -b.top
            else -> defaultTopOffset - b.top
        }

        canvas.save()
        canvas.translate(anchorX, anchorY)
        canvas.rotate(rotationDegrees)
        canvas.translate(horizontalOffset, verticalOffset)
        canvas.drawPath(outline.path, paint)
        canvas.restore()
        return true
    }

    @Synchronized
    fun clear() {
        cache.evictAll()
    }
}
