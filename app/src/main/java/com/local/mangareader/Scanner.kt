package com.local.mangareader

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.util.Locale

data class ScannedBook(
    val docId: String,
    val title: String,
    val pages: List<String>,
    val autoMode: Int,
    val existing: Boolean,
    /** 非空表示这是压缩包：值为压缩包条目的字符集（UTF-8 / GB18030） */
    val charset: String? = null,
    /** 非空表示从相册选图导入：值为所选图片的 content:// uri 列表，按选择顺序 */
    val gallery: List<String> = emptyList()
)

object Docs {
    fun pageUri(treeUri: Uri, docId: String): Uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
}

fun naturalCompare(a: String, b: String): Int {
    val la = a.length
    val lb = b.length
    val ca = a.lowercase(Locale.ROOT)
    val cb = b.lowercase(Locale.ROOT)
    var i = 0
    var j = 0
    while (i < la && j < lb) {
        val x = ca[i]
        val y = cb[j]
        if (x.isDigit() && y.isDigit()) {
            var i2 = i
            while (i2 < la && ca[i2].isDigit()) i2++
            var j2 = j
            while (j2 < lb && cb[j2].isDigit()) j2++
            val na = ca.substring(i, i2).trimStart('0')
            val nb = cb.substring(j, j2).trimStart('0')
            if (na.length != nb.length) return na.length - nb.length
            val c = na.compareTo(nb)
            if (c != 0) return c
            i = i2
            j = j2
        } else {
            if (x != y) return x.compareTo(y)
            i++
            j++
        }
    }
    return (la - i) - (lb - j)
}

object Scanner {
    private val IMAGE_EXT = setOf("jpg", "jpeg", "jfif", "png", "webp", "bmp")
    private val SKIP_DIRS = setOf("android", "lost.dir", "__macosx", ".thumbnails", "system volume information", "\$recycle.bin")
    private val V_KEYS = listOf("纵版", "纵向", "纵", "条漫", "长条", "长图", "webtoon", "vertical")
    private val H_KEYS = listOf("横版", "横向", "横", "页漫", "单行", "双页", "跨页", "manga", "horizontal")
    private val CHAPTER_RE = Regex(
        "^(第\\s*[0-9一二三四五六七八九十百千零〇]+\\s*[话話卷集章回部篇册冊]|ch(apter)?\\s*\\d+|ep\\.?\\s*\\d+|vol\\.?\\s*\\d+|\\d{1,4})\$",
        RegexOption.IGNORE_CASE
    )
    private const val MAX_BOOKS = 400
    private const val MAX_DEPTH = 8

    private class Entry(val docId: String, val name: String, val isDir: Boolean)

    fun isImage(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext in IMAGE_EXT
    }

    fun scan(ctx: Context, treeUri: Uri, existingDocIds: Set<String>, onFound: (Int) -> Unit): List<ScannedBook> {
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        val rootName = displayName(ctx, treeUri, rootId) ?: ""
        val out = ArrayList<ScannedBook>()

        fun walk(docId: String, dirName: String, parentTitle: String?, inheritedMode: Int?, depth: Int) {
            if (out.size >= MAX_BOOKS) return
            val children = listChildren(ctx, treeUri, docId) ?: return
            val images = children.filter { !it.isDir && isImage(it.name) }
            val subdirs = children.filter {
                it.isDir && !it.name.startsWith(".") && it.name.lowercase(Locale.ROOT) !in SKIP_DIRS
            }
            val hint = keywordOf(dirName) ?: inheritedMode
            if (images.isNotEmpty()) {
                val sorted = images.sortedWith { a, b -> naturalCompare(a.name, b.name) }
                val docIds = sorted.map { it.docId }
                val title = makeTitle(dirName, parentTitle)
                val mode = hint ?: detectMode(ctx, treeUri, docIds)
                out.add(ScannedBook(docId, title, docIds, mode, docId in existingDocIds))
                onFound(out.size)
            } else if (depth < MAX_DEPTH) {
                val parent = dirName.ifBlank { parentTitle }
                for (d in subdirs.sortedWith { a, b -> naturalCompare(a.name, b.name) }) {
                    walk(d.docId, d.name, parent ?: rootName.ifBlank { null }, hint, depth + 1)
                }
            }
        }

        walk(rootId, rootName, null, keywordOf(rootName), 0)
        return out
    }

    private fun makeTitle(dirName: String, parent: String?): String {
        val n = dirName.trim().ifEmpty { "未命名" }
        if (parent != null && CHAPTER_RE.matches(n) && parent.isNotBlank() && parent != n) return "$parent · $n"
        return n
    }

    private fun keywordOf(name: String): Int? {
        if (name.isBlank()) return null
        val s = name.lowercase(Locale.ROOT)
        if (V_KEYS.any { s.contains(it) }) return MODE_VERTICAL
        if (H_KEYS.any { s.contains(it) }) return MODE_HORIZONTAL
        return null
    }

    /** 根据前几张图的宽高比判断纵向（条漫）还是横向（页漫） */
    fun decideMode(dims: List<IntArray>): Int {
        var sum = 0f
        var n = 0
        var longStrip = false
        for (d in dims) {
            val w = d[0]
            val h = d[1]
            if (w <= 0 || h <= 0) continue
            val r = h.toFloat() / w
            if (r >= 1.9f) longStrip = true
            if (w <= h) {
                sum += r
                n++
            }
        }
        if (longStrip) return MODE_VERTICAL
        if (n == 0) return MODE_HORIZONTAL
        return if (sum / n >= 1.65f) MODE_VERTICAL else MODE_HORIZONTAL
    }

    private fun detectMode(ctx: Context, treeUri: Uri, docIds: List<String>): Int {
        val dims = ArrayList<IntArray>()
        for (id in docIds.take(3)) {
            val b = readBounds(ctx, Docs.pageUri(treeUri, id)) ?: continue
            if (b[0] > 0 && b[1] > 0) dims.add(b)
        }
        return decideMode(dims)
    }

    private fun displayName(ctx: Context, treeUri: Uri, docId: String): String? {
        val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        return try {
            ctx.contentResolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun listChildren(ctx: Context, treeUri: Uri, parentId: String): List<Entry>? {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        return try {
            val res = ArrayList<Entry>()
            ctx.contentResolver.query(
                uri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE
                ),
                null, null, null
            )?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    res.add(Entry(id, name, c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR))
                }
            }
            res
        } catch (e: Exception) {
            null
        }
    }
}
