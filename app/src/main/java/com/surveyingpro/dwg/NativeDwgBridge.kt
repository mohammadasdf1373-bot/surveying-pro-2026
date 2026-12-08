package com.surveyingpro.dwg

/**
 * Native LibreDWG DWG-to-DXF bridge.
 * The caller supplies Context.cacheDir.absolutePath; native output is created there.
 */
object NativeDwgBridge {
    init {
        System.loadLibrary("surveyingpro_dwg")
    }

    /**
     * Converts DWG to DXF in the supplied app-private cache directory.
     * JSON includes stage, read_error, write_error, errno, system_error and output_path.
     */
    @JvmStatic
    external fun convertDwg(inputPath: String, cacheDirPath: String): String
}
