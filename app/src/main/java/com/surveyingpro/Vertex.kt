package com.surveyingpro

import android.graphics.Color

/** Lightweight survey vertex shared by native-side geometry utilities. */
data class Vertex(
    val e: Double,
    val n: Double,
    val h: Double = 0.0,
    val color: Int = Color.rgb(52, 164, 255),
    val layer: String = "0"
)
