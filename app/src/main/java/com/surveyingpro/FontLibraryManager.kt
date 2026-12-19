package com.surveyingpro

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Imports supported CAD fonts from a user-selected SAF folder into a stable
 * app-readable directory. The original user folder is never modified.
 * Import is explicit (select/update), not repeated whenever the font screen opens.
 */
class FontLibraryManager(private val context: Context) {
    data class Result(val copied: Int, val skipped: Int, val unsupported: Int, val directory: File)

    private val prefs = context.getSharedPreferences("cad_font_library", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private val root = File(context.getExternalFilesDir(null) ?: context.filesDir, "Fonts").apply { mkdirs() }
    private val supported = setOf("shx", "ttf", "otf", "ttc", "fon", "fnt")

    fun directoryPath(): String = root.absolutePath

    /**
     * DWG font tables may store SHX filenames in uppercase even when the
     * selected font pack uses lowercase filenames. Android's filesystem is
     * case-sensitive, so publish a harmless uppercase alias while retaining
     * the original font file and basename.
     */
    private fun createUppercaseShxAliases() {
        root.listFiles()?.filter { it.isFile && it.extension.equals("shx", ignoreCase = true) }?.forEach { source ->
            val alias = File(root, source.name.uppercase(Locale.ROOT))
            if (alias.name != source.name && !alias.exists()) {
                try {
                    source.inputStream().use { input ->
                        FileOutputStream(alias).use { output -> input.copyTo(output) }
                    }
                } catch (_: Exception) {
                    // Keep the original font available if an optional alias cannot be created.
                }
            }
        }
    }

    fun savedTreeUri(): Uri? = prefs.getString("tree_uri", null)?.let {
        try { Uri.parse(it) } catch (_: Exception) { null }
    }

    fun importTree(treeUri: Uri, callback: (Result?, String?) -> Unit) {
        thread(name = "cad-font-import") {
            var copied = 0
            var skipped = 0
            var unsupported = 0
            try {
                val resolver = context.contentResolver
                val treeId = DocumentsContract.getTreeDocumentId(treeUri)
                val visited = HashSet<String>()
                val seenNames = HashSet<String>()
                fun walk(parentId: String) {
                    if (!visited.add(parentId)) return
                    val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
                    resolver.query(
                        children,
                        arrayOf(
                            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                            DocumentsContract.Document.COLUMN_MIME_TYPE,
                            DocumentsContract.Document.COLUMN_SIZE,
                            DocumentsContract.Document.COLUMN_LAST_MODIFIED
                        ),
                        null, null, null
                    )?.use { cursor ->
                        val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                        val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                        val mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                        val sizeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                        val modifiedCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                        while (cursor.moveToNext()) {
                            val id = cursor.getString(idCol) ?: continue
                            val name = cursor.getString(nameCol) ?: continue
                            val mime = if (mimeCol >= 0) cursor.getString(mimeCol) else null
                            if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                                walk(id)
                                continue
                            }
                            val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                            if (ext !in supported) {
                                unsupported++
                                continue
                            }
                            // Preserve the original basename because DWG text styles refer to it.
                            if (!seenNames.add(name.lowercase(Locale.ROOT))) {
                                skipped++
                                continue
                            }
                            val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else -1L
                            val modified = if (modifiedCol >= 0 && !cursor.isNull(modifiedCol)) cursor.getLong(modifiedCol) else 0L
                            val key = "font_" + id.hashCode().toUInt().toString(16)
                            val stamp = "$size:$modified"
                            val target = File(root, name)
                            if (target.isFile && (size < 0L || target.length() == size) &&
                                prefs.getString(key, null) == stamp) {
                                skipped++
                                continue
                            }
                            val documentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                            val temp = File(root, name + ".importing")
                            resolver.openInputStream(documentUri)?.use { input ->
                                FileOutputStream(temp).use { output -> input.copyTo(output) }
                            } ?: throw IllegalStateException("خواندن فونت $name ممکن نشد.")
                            if (target.exists() && !target.delete()) throw IllegalStateException("جایگزینی فونت $name ممکن نشد.")
                            if (!temp.renameTo(target)) throw IllegalStateException("ذخیره فونت $name ممکن نشد.")
                            prefs.edit().putString(key, stamp).apply()
                            copied++
                        }
                    } ?: throw IllegalStateException("پوشه فونت قابل خواندن نیست.")
                }
                walk(treeId)
                createUppercaseShxAliases()
                prefs.edit().putString("tree_uri", treeUri.toString()).apply()
                main.post { callback(Result(copied, skipped, unsupported, root), null) }
            } catch (error: Exception) {
                main.post { callback(null, error.message ?: "ورود فونت‌ها ناموفق بود.") }
            }
        }
    }
}
