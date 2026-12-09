package com.surveyingpro

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.ProgressBar
import android.widget.Toast
import androidx.documentfile.provider.DocumentFile
import java.util.concurrent.Executors

/** SAF-based manager for the user's persistent SurveyingPro/Fonts directory. */
class FontManagerActivity : Activity() {
    companion object {
        private const val PICK_PARENT_FOLDER = 7401
        private const val PICK_FONT_FILES = 7402
        private const val PREFS = "surveying_pro_font_manager"
        private const val KEY_TREE_URI = "font_tree_uri"
    }

    private val io = Executors.newSingleThreadExecutor()
    private lateinit var info: TextView
    private lateinit var fileList: TextView
    private lateinit var addButton: Button
    private lateinit var refreshButton: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var progressStatus: TextView
    @Volatile private var activityDestroyed = false
    private var fontDirectory: DocumentFile? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        restoreDirectory()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(16))
            setBackgroundColor(Color.rgb(12, 20, 33))
        }
        root.addView(TextView(this).apply {
            text = "مدیریت فونت‌های Surveying Pro"
            textSize = 20f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(16))
        })

        info = TextView(this).apply {
            text = "هنوز پوشه فونت‌ها انتخاب نشده است."
            textSize = 14f
            setTextColor(Color.rgb(190, 220, 235))
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setBackgroundColor(Color.rgb(25, 39, 57))
        }
        root.addView(info, LinearLayout.LayoutParams(-1, -2))

        val chooseButton = makeButton("ساخت پوشه SurveyingPro/Fonts")
        chooseButton.setOnClickListener { chooseParentFolder() }
        root.addView(chooseButton, buttonParams())

        addButton = makeButton("افزودن فونت از گوشی")
        addButton.setOnClickListener { chooseFontFiles() }
        root.addView(addButton, buttonParams())

        refreshButton = makeButton("به‌روزرسانی فهرست فونت‌ها")
        refreshButton.setOnClickListener { refreshList() }
        root.addView(refreshButton, buttonParams())

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = android.view.View.GONE
        }
        root.addView(progressBar, LinearLayout.LayoutParams(-1, dp(8)).apply { topMargin = dp(8) })
        progressStatus = TextView(this).apply {
            text = "آماده"
            textSize = 12f
            setTextColor(Color.LTGRAY)
            setPadding(0, dp(4), 0, dp(4))
        }
        root.addView(progressStatus)

        root.addView(TextView(this).apply {
            text = "فونت‌های موجود"
            textSize = 16f
            setTextColor(Color.rgb(0, 210, 190))
            setPadding(0, dp(18), 0, dp(8))
        })
        fileList = TextView(this).apply {
            text = "برای شروع، پوشه فونت‌ها را بساز."
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setBackgroundColor(Color.rgb(20, 31, 47))
        }
        root.addView(ScrollView(this).apply { addView(fileList) }, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(TextView(this).apply {
            text = "فرمت‌های قابل افزودن: SHX، TTF و OTF. دسترسی پوشه پس از بستن برنامه و راه‌اندازی دوباره نیز حفظ می‌شود."
            textSize = 12f
            setTextColor(Color.LTGRAY)
            setPadding(0, dp(12), 0, 0)
        })
        setContentView(root)
    }

    private fun makeButton(label: String) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 14f
        setTextColor(Color.WHITE)
        backgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(31, 105, 135))
    }

    private fun buttonParams() = LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(8) }

    private fun chooseParentFolder() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startActivityForResult(intent, PICK_PARENT_FOLDER)
    }

    private fun chooseFontFiles() {
        if (fontDirectory == null) {
            Toast.makeText(this, "ابتدا پوشه فونت‌ها را بساز.", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            // Do not constrain MIME types: Android file providers often mislabel SHX/TTF/OTF.
            // Validate the actual filename extension after the user selects files.
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivityForResult(intent, PICK_FONT_FILES)
    }

    @Deprecated("Deprecated in Android API; retained for minSdk 23 compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        when (requestCode) {
            PICK_PARENT_FOLDER -> {
                val treeUri = data.data ?: return
                val flags = data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                try {
                    contentResolver.takePersistableUriPermission(treeUri, flags)
                } catch (_: SecurityException) {
                    Toast.makeText(this, "دسترسی پایدار به پوشه داده نشد؛ دوباره انتخاب کن.", Toast.LENGTH_LONG).show()
                    return
                }
                val parent = DocumentFile.fromTreeUri(this, treeUri) ?: return
                val appFolder = parent.findFile("SurveyingPro")?.takeIf { it.isDirectory } ?: parent.createDirectory("SurveyingPro")
                val fonts = appFolder?.findFile("Fonts")?.takeIf { it.isDirectory } ?: appFolder?.createDirectory("Fonts")
                if (fonts == null) {
                    Toast.makeText(this, "ساخت پوشه ممکن نشد. یک پوشه دیگر مثل Documents انتخاب کن.", Toast.LENGTH_LONG).show()
                    return
                }
                fontDirectory = fonts
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_TREE_URI, treeUri.toString()).apply()
                refreshList()
            }
            PICK_FONT_FILES -> {
                val selected = mutableListOf<android.net.Uri>()
                data.data?.let { selected.add(it) }
                data.clipData?.let { clip -> for (i in 0 until clip.itemCount) selected.add(clip.getItemAt(i).uri) }
                copySelectedFonts(selected.distinct())
            }
        }
    }

    private fun restoreDirectory() {
        val value = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_TREE_URI, null) ?: return
        val treeUri = runCatching { android.net.Uri.parse(value) }.getOrNull() ?: return
        val parent = DocumentFile.fromTreeUri(this, treeUri) ?: return
        val appFolder = parent.findFile("SurveyingPro") ?: return
        fontDirectory = appFolder.findFile("Fonts")
        refreshList()
    }

    private fun copySelectedFonts(uris: List<android.net.Uri>) {
        if (uris.isEmpty()) {
            Toast.makeText(this, "هیچ فایلی انتخاب نشد.", Toast.LENGTH_SHORT).show()
            return
        }
        val target = fontDirectory ?: return
        addButton.isEnabled = false
        refreshButton.isEnabled = false
        progressBar.visibility = android.view.View.VISIBLE
        progressBar.max = uris.size.coerceAtLeast(1)
        progressBar.progress = 0
        progressStatus.text = "شروع انتقال ${uris.size} فایل..."
        io.execute {
            var copied = 0
            var ignored = 0
            val supported = setOf("shx", "ttf", "otf")
            for ((index, uri) in uris.withIndex()) {
                val name = displayName(uri)?.trim().orEmpty()
                val ext = name.substringAfterLast('.', "").lowercase()
                if (name.isBlank() || ext !in supported) {
                    ignored++
                    continue
                }
                try {
                    val mime = when (ext) {
                        "ttf" -> "font/ttf"
                        "otf" -> "font/otf"
                        else -> "application/octet-stream"
                    }
                    // Copy to a temporary file first so a failed import never destroys
                    // a previously installed font with the same name.
                    val tempName = ".$name.surveyingpro-tmp"
                    target.findFile(tempName)?.delete()
                    val temp = target.createFile(mime, tempName) ?: throw IllegalStateException("Cannot create temporary font")
                    try {
                        val input = contentResolver.openInputStream(uri)
                            ?: throw IllegalStateException("Cannot read selected font")
                        val output = contentResolver.openOutputStream(temp.uri, "w")
                            ?: throw IllegalStateException("Cannot write font")
                        input.use { src -> output.use { dst -> src.copyTo(dst, 32 * 1024) } }
                        val existing = target.findFile(name)
                        if (existing != null && !existing.delete()) {
                            throw IllegalStateException("Cannot replace existing font")
                        }
                        if (!temp.renameTo(name)) {
                            val finalFile = target.createFile(mime, name)
                                ?: throw IllegalStateException("Cannot create final font")
                            try {
                                val src = contentResolver.openInputStream(temp.uri)
                                    ?: throw IllegalStateException("Cannot read temporary font")
                                val dst = contentResolver.openOutputStream(finalFile.uri, "w")
                                    ?: throw IllegalStateException("Cannot write final font")
                                src.use { inputStream -> dst.use { outputStream -> inputStream.copyTo(outputStream, 32 * 1024) } }
                            } catch (e: Exception) {
                                finalFile.delete()
                                throw e
                            }
                            temp.delete()
                        }
                        copied++
                    } catch (e: Exception) {
                        temp.delete()
                        throw e
                    }
                } catch (_: Exception) {
                    ignored++
                }
                val done = index + 1
                if (done % 5 == 0 || done == uris.size) {
                    runOnUiThread {
                        if (!activityDestroyed && !isFinishing) {
                            progressBar.progress = done
                            progressStatus.text = "انتقال: $done از ${uris.size} | موفق: $copied | ردشده: $ignored"
                        }
                    }
                }
            }
            runOnUiThread {
                if (activityDestroyed || isFinishing) return@runOnUiThread
                progressBar.visibility = android.view.View.GONE
                addButton.isEnabled = true
                refreshButton.isEnabled = true
                progressStatus.text = "انتقال تمام شد: $copied فونت کپی شد."
                Toast.makeText(this, "$copied فونت اضافه شد؛ $ignored فایل رد شد یا کپی نشد.", Toast.LENGTH_LONG).show()
                refreshList()
            }
        }
    }

    private fun displayName(uri: android.net.Uri): String? {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0) return cursor.getString(index)
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }

    /** Enumerate SAF children off the UI thread and show an indeterminate refresh state. */
    private fun refreshList() {
        val dir = fontDirectory
        if (dir == null) {
            info.text = "پوشه فونت‌ها انتخاب نشده یا دسترسی آن از بین رفته است."
            fileList.text = "هنوز فایلی وجود ندارد."
            addButton.isEnabled = false
            refreshButton.isEnabled = false
            return
        }

        // Treat refresh like a background operation too: prevent duplicate taps and
        // show activity while SAF providers enumerate potentially thousands of files.
        addButton.isEnabled = false
        refreshButton.isEnabled = false
        progressBar.visibility = android.view.View.VISIBLE
        progressBar.isIndeterminate = true
        progressStatus.text = "در حال به‌روزرسانی فهرست فونت‌ها؛ لطفاً صبر کن..."

        io.execute {
            val result = runCatching {
                if (!dir.exists()) emptyList() else dir.listFiles()
                    .asSequence()
                    .filter { it.isFile }
                    .mapNotNull { it.name }
                    .filter { it.substringAfterLast('.', "").lowercase() in setOf("shx", "ttf", "otf") }
                    .sortedBy { it.lowercase() }
                    .toList()
            }
            runOnUiThread {
                if (activityDestroyed || isFinishing) return@runOnUiThread
                progressBar.isIndeterminate = false
                progressBar.visibility = android.view.View.GONE
                if (result.isFailure) {
                    progressStatus.text = "خواندن فهرست ناموفق بود؛ دوباره به‌روزرسانی را بزن."
                    addButton.isEnabled = true
                    refreshButton.isEnabled = true
                    Toast.makeText(this, "خواندن پوشه فونت‌ها انجام نشد.", Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                val names = result.getOrDefault(emptyList())
                info.text = "پوشه فعال: SurveyingPro/Fonts\\nتعداد فونت‌ها: ${names.size}"
                fileList.text = if (names.isEmpty()) {
                    "پوشه ساخته شد؛ هنوز فونتی اضافه نکرده‌ای."
                } else {
                    val limit = 60
                    names.take(limit).joinToString("\\n") { "• $it" } +
                        if (names.size > limit) "\\n\\n... و ${names.size - limit} فونت دیگر. برای جلوگیری از کندی فقط ۶۰ مورد اول نمایش داده می‌شود." else ""
                }
                addButton.isEnabled = true
                refreshButton.isEnabled = true
                progressStatus.text = "فهرست به‌روز است؛ ${names.size} فونت شناسایی شد."
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        activityDestroyed = true
        io.shutdownNow()
        super.onDestroy()
    }
}
