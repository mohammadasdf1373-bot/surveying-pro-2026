package com.surveyingpro.dwg

/**
 * Native LibreDWG conversion bridge. The native library is packaged for
 * arm64-v8a as libsurveyingpro_dwg.so and its Android shared dependencies
 * are packaged beside it.
 */
object NativeDwgBridge {
    init {
        System.loadLibrary("surveyingpro_dwg")
    }

    /**
     * Converts DWG to an ASCII DXF file using LibreDWG.
     * Returns JSON: ok, read_error, write_error.
     */
    @JvmStatic
    external fun convertDwg(inputPath: String, outputPath: String): String
}
