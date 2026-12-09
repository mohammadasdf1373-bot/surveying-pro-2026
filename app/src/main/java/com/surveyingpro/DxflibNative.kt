package com.surveyingpro

object DxflibNative {
    init { System.loadLibrary("surveying_dxflib") }
    external fun parseFile(path: String): String
}
