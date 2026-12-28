package com.local.mangareader.debug

import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import java.io.File
import java.io.FileNotFoundException
import java.util.Locale

/**
 * 仅 debug 构建包含的测试用 DocumentsProvider。
 * 它把 App 私有外部目录下的 testmanga 文件夹暴露成 SAF 目录树，
 * 便于在没有系统文件选择器参与的情况下端到端测试扫描、导入和阅读。
 */
class TestDocsProvider : DocumentsProvider() {

    private lateinit var base: File

    override fun onCreate(): Boolean {
        val ctx = context ?: return false
        base = File(ctx.getExternalFilesDir(null), "testmanga")
        base.mkdirs()
        return true
    }

    private fun fileOf(docId: String): File {
        val rel = docId.removePrefix(ROOT).trimStart('/')
        val f = if (rel.isEmpty()) base else File(base, rel)
        if (!f.canonicalPath.startsWith(base.canonicalPath)) throw FileNotFoundException(docId)
        if (!f.exists()) throw FileNotFoundException(docId)
        return f
    }

    private fun idOf(f: File): String {
        val rel = f.relativeTo(base).path
        return if (rel.isEmpty() || rel == ".") ROOT else "$ROOT/$rel"
    }

    private fun guessMime(name: String): String {
        return when (name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            "bmp" -> "image/bmp"
            else -> "image/jpeg"
        }
    }

    private fun rowFor(c: MatrixCursor, f: File) {
        val row = c.newRow()
        for (col in c.columnNames) {
            row.add(
                when (col) {
                    Document.COLUMN_DOCUMENT_ID -> idOf(f)
                    Document.COLUMN_DISPLAY_NAME -> if (f == base) "testmanga" else f.name
                    Document.COLUMN_MIME_TYPE -> if (f.isDirectory) Document.MIME_TYPE_DIR else guessMime(f.name)
                    Document.COLUMN_FLAGS -> if (f.isDirectory) Document.FLAG_DIR_PREFERS_GRID else 0
                    Document.COLUMN_SIZE -> if (f.isDirectory) null else f.length()
                    Document.COLUMN_LAST_MODIFIED -> f.lastModified()
                    else -> null
                }
            )
        }
    }

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val cols = projection ?: arrayOf(
            Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE,
            Root.COLUMN_FLAGS, Root.COLUMN_ICON, Root.COLUMN_AVAILABLE_BYTES
        )
        val c = MatrixCursor(cols)
        val row = c.newRow()
        for (col in cols) {
            row.add(
                when (col) {
                    Root.COLUMN_ROOT_ID -> ROOT
                    Root.COLUMN_DOCUMENT_ID -> ROOT
                    Root.COLUMN_TITLE -> "测试漫画"
                    Root.COLUMN_FLAGS -> Root.FLAG_LOCAL_ONLY
                    Root.COLUMN_ICON -> android.R.drawable.ic_menu_gallery
                    Root.COLUMN_AVAILABLE_BYTES -> base.usableSpace
                    else -> null
                }
            )
        }
        return c
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val cols = projection ?: arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_FLAGS, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED
        )
        val c = MatrixCursor(cols)
        rowFor(c, fileOf(documentId))
        return c
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor {
        val cols = projection ?: arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_FLAGS, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED
        )
        val c = MatrixCursor(cols)
        val parent = fileOf(parentDocumentId)
        parent.listFiles()?.sortedBy { it.name }?.forEach { rowFor(c, it) }
        return c
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        val f = fileOf(documentId)
        if (f.isDirectory) throw FileNotFoundException(documentId)
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    companion object {
        private const val ROOT = "root"
    }
}
