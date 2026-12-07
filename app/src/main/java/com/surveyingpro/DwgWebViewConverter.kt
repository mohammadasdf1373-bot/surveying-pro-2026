package com.surveyingpro

import android.annotation.SuppressLint
import android.content.Context
import android.util.Base64
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader
import java.io.File
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.RandomAccessFile

/**
 * Offline drawing preparation bridge. The WebAssembly runtime is isolated in
 * a module Worker; Android streams input/output in bounded chunks.
 */
class DwgWebViewConverter(
    context: Context,
    private val onConverted: (InputStream) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onError: (String) -> Unit
) {
    val view: WebView = WebView(context)
    private val appContext = context.applicationContext
    private var inputFile: File? = null
    private var inputHandle: RandomAccessFile? = null
    private var outputInput: PipedInputStream? = null
    private var outputStream: PipedOutputStream? = null
    private var pageReady = false
    private var pendingStart = false

    private val assetLoader = WebViewAssetLoader.Builder()
        .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(appContext))
        .build()

    @SuppressLint("SetJavaScriptEnabled")
    private fun configure() {
        view.settings.javaScriptEnabled = true
        view.settings.allowFileAccess = false
        view.settings.allowContentAccess = false
        view.settings.domStorageEnabled = false
        view.addJavascriptInterface(Bridge(), "AndroidDwgBridge")
        view.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ) = assetLoader.shouldInterceptRequest(request.url)

            override fun onPageFinished(view: WebView, url: String) {
                pageReady = true
                if (pendingStart) launchWorker()
            }
        }
        view.loadUrl(ASSET_URL)
    }

    init { configure() }

    fun convert(file: File) {
        try {
            inputHandle?.close()
            inputFile = file
            inputHandle = RandomAccessFile(file, "r")
            pendingStart = true
            if (pageReady) launchWorker()
        } catch (error: Exception) {
            onError("آماده‌سازی نقشه انجام نشد.")
        }
    }

    private fun launchWorker() {
        pendingStart = false
        view.post { view.evaluateJavascript("window.startDwgConversion()", null) }
    }

    private fun cleanupFiles() {
        try { inputHandle?.close() } catch (_: Exception) {}
        inputHandle = null
        inputFile?.delete()
        inputFile = null
        try { outputStream?.close() } catch (_: Exception) {}
        outputStream = null
        try { outputInput?.close() } catch (_: Exception) {}
        outputInput = null
    }

    fun destroy() {
        cleanupFiles()
        view.removeJavascriptInterface("AndroidDwgBridge")
        view.stopLoading()
        view.destroy()
    }

    inner class Bridge {
        @JavascriptInterface fun inputLength(): Int = inputHandle?.length()?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: 0

        @JavascriptInterface fun readInputChunk(offset: Int, requestedLength: Int): String {
            val handle = inputHandle ?: throw IllegalStateException("فایل ورودی باز نیست")
            require(offset >= 0 && requestedLength in 1..(4 * 1024 * 1024))
            synchronized(this@DwgWebViewConverter) {
                val remaining = (handle.length() - offset).coerceAtLeast(0L)
                val count = minOf(requestedLength.toLong(), remaining).toInt()
                val bytes = ByteArray(count)
                handle.seek(offset.toLong())
                handle.readFully(bytes)
                return Base64.encodeToString(bytes, Base64.NO_WRAP)
            }
        }

        @JavascriptInterface fun beginOutput(size: Int) {
            val pipeIn: PipedInputStream
            synchronized(this@DwgWebViewConverter) {
                try { outputStream?.close() } catch (_: Exception) {}
                try { outputInput?.close() } catch (_: Exception) {}
                pipeIn = PipedInputStream(1024 * 1024)
                outputInput = pipeIn
                outputStream = PipedOutputStream(pipeIn)
            }
            val mb = size.coerceAtLeast(0) / (1024.0 * 1024.0)
            view.post {
                val sizeText = String.format(java.util.Locale.US, "%.1f", mb)
                onStatus("DXF تبدیل‌شده: $sizeText MB؛ پردازش مستقیم و مرحله‌ای...")
                onConverted(pipeIn)
            }
        }

        @JavascriptInterface fun writeOutputChunk(encoded: String) {
            val bytes = Base64.decode(encoded, Base64.NO_WRAP)
            synchronized(this@DwgWebViewConverter) {
                (outputStream ?: throw IllegalStateException("جریان خروجی شروع نشده")).write(bytes)
            }
        }

        @JavascriptInterface fun finishOutput() {
            synchronized(this@DwgWebViewConverter) {
                outputStream?.flush()
                outputStream?.close()
                outputStream = null
                try { inputHandle?.close() } catch (_: Exception) {}
                inputHandle = null
                inputFile?.delete()
                inputFile = null
            }
            view.post { onStatus("انتقال DXF تمام شد؛ تکمیل پردازش...") }
        }

        @JavascriptInterface fun progress(done: Int, total: Int) {
            val percent = if (total > 0) (done.toDouble() * 100.0 / total).toInt() else 0
            view.post { onStatus("آماده‌سازی نقشه: $percent%") }
        }

        @JavascriptInterface fun status(message: String) {
            view.post { onStatus(message.take(180)) }
        }

        @JavascriptInterface fun fail(message: String) {
            synchronized(this@DwgWebViewConverter) { cleanupFiles() }
            view.post { onError(message.take(500)) }
        }
    }

    companion object {
        private const val ASSET_URL =
            "https://appassets.androidplatform.net/assets/dwg/index.html"
    }
}
