package com.surveyingpro

/**
 * JNI bridge to the embedded QCAD importer. The native library is packaged
 * only for arm64-v8a; other ABIs continue using the existing app importers.
 */
object QcadNative {
    private var loadFailure: String? = null
    private val loaded: Boolean = try {
        System.loadLibrary("surveying_qcad")
        true
    } catch (error: Throwable) {
        loadFailure = error.message ?: error.javaClass.simpleName
        false
    }

    fun isAvailable(): Boolean = loaded
    fun unavailableReason(): String = loadFailure ?: "کتابخانه QCAD برای این دستگاه بسته‌بندی نشده است"

    external fun initializeNative(): Boolean

    /** Lightweight diagnostic retained for the CAD engine demo screen. */
    external fun importProbe(path: String): String

    /** Imports with QCAD and writes bounded, line-delimited geometry records to outputPath. */
    external fun importToFile(inputPath: String, outputPath: String): String
}
