package com.surveyingpro

/** Same JNI class and symbols as the production QCAD bridge, isolated in a separate APK. */
object QcadNative {
    var loadError: String? = null
        private set

    val loaded: Boolean = try {
        System.loadLibrary("surveying_qcad")
        true
    } catch (t: Throwable) {
        loadError = t.javaClass.name + ": " + (t.message ?: "no message") +
            "\\n" + android.util.Log.getStackTraceString(t)
        false
    }

    external fun initializeNative(): Boolean
    external fun importProbe(path: String): String
    external fun importToFile(inputPath: String, outputPath: String): String
}
