package com.surveyingpro.dwg

/**
 * Native LibreDWG entry point. The library is built only for Android arm64-v8a
 * and is linked statically with the NDK-built libxml2.
 */
object NativeDwgBridge {
    init {
        System.loadLibrary("surveyingpro_dwg")
    }

    /**
     * Opens and parses a DWG file using LibreDWG.
     * Returns a JSON result containing ok, error_code, entity_count and layer_count.
     */
    @JvmStatic
    external fun openDwg(absolutePath: String): String
}
