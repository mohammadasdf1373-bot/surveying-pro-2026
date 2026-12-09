package com.surveyingpro.cad

import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.util.LruCache

/**
 * Isolated Unicode text layout/cache layer.
 *
 * It deliberately delegates shaping and bidi resolution to Android's text stack.
 * It does not decode KATEB bytes, parse DXF, or alter CAD/world coordinates.
 */
internal object PersianTextLayoutEngine {
    private data class Key(
        val text: String,
        val widthPx: Int,
        val textSize: Float,
        val scaleX: Float,
        val skewX: Float,
        val color: Int,
        val alignment: Layout.Alignment,
        val lineSpacing: Float
    )

    // Layouts are immutable after construction and safe to reuse while drawing.
    // Keep the cache bounded because MTEXT can contain long strings.
    private val cache = object : LruCache<Key, StaticLayout>(96) {}

    @Synchronized
    fun layout(
        text: String,
        paint: TextPaint,
        widthPx: Int,
        alignment: Layout.Alignment,
        lineSpacing: Float
    ): StaticLayout {
        val safeWidth = widthPx.coerceIn(1, 16384)
        val safeSpacing = lineSpacing.coerceIn(0.5f, 4f)
        val key = Key(
            text = text,
            widthPx = safeWidth,
            textSize = paint.textSize,
            scaleX = paint.textScaleX,
            skewX = paint.textSkewX,
            color = paint.color,
            alignment = alignment,
            lineSpacing = safeSpacing
        )
        cache.get(key)?.let { return it }

        val built = StaticLayout.Builder.obtain(text, 0, text.length, paint, safeWidth)
            .setAlignment(alignment)
            .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_RTL)
            .setIncludePad(false)
            .setLineSpacing(0f, safeSpacing)
            .build()
        cache.put(key, built)
        return built
    }

    @Synchronized
    fun clear() {
        cache.evictAll()
    }
}
