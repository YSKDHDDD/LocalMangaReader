package com.local.mangareader

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipInputStream

/**
 * 页面地址解析：
 * - 文件夹导入的书：treeUri 是 SAF tree，页面用 DocumentsContract 拼出 content://
 * - 压缩包导入的书：treeUri 形如 "local:<私有解压目录>"，页面是应用私有目录里的普通文件
 * 私有目录不在相册/文件管理器可见范围内，也不会被媒体库扫描。
 */
object Pages {
    private const val PREFIX = "local:"

    fun isLocal(treeUri: String): Boolean = treeUri.startsWith(PREFIX)

    fun localTree(dir: File): String = PREFIX + dir.absolutePath

    fun localDir(treeUri: String): File = File(treeUri.substring(PREFIX.length))

    fun uri(treeUri: String, page: String): Uri =
        if (isLocal(treeUri)) Uri.fromFile(File(localDir(treeUri), page))
        else Docs.pageUri(Uri.parse(treeUri), page)

    /** 每个压缩包在私有目录里解压到固定目录，用原始 document uri 的摘要做目录名 */
    fun zipDir(ctx: Context, zipUri: String): File {
        val h = MessageDigest.getInstance("SHA-1").digest(zipUri.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(File(ctx.filesDir, "books"), "z_" + h.take(16))
    }

    /** 相册图片副本目录：按相册书的 docId 摘要分目录，和压缩包副本一样只存在应用私有目录 */
    fun galleryDir(ctx: Context, docId: String): File {
        val h = MessageDigest.getInstance("SHA-1").digest(docId.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(File(ctx.filesDir, "books"), "g_" + h.take(16))
    }
}

/** 压缩包导入：流式读取，不在相册/公共目录留下任何图片 */
object ZipBooks {

    private val CHARSETS = listOf("UTF-8", "GB18030")
    private val EXT_OK = setOf("jpg", "jpeg", "jfif", "png", "webp", "bmp")

    data class Scan(
        val entries: List<String>,
        val mode: Int,
        val charset: String
    )

    fun isZipName(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext == "zip" || ext == "cbz"
    }

    private fun isImageEntry(rawName: String): Boolean {
        val n = rawName.replace('\\', '/')
        if (n.startsWith("__MACOSX/") || n.contains("/__MACOSX/")) return false
        val base = n.substringAfterLast('/')
        if (base.startsWith(".")) return false
        return base.substringAfterLast('.', "").lowercase(Locale.ROOT) in EXT_OK
    }

    fun titleOf(ctx: Context, uri: Uri): String {
        val raw = try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Throwable) {
            null
        } ?: uri.lastPathSegment ?: "压缩包"
        val base = raw.substringAfterLast('/')
        val t = if (base.contains('.')) base.substringBeforeLast('.') else base
        return t.trim().ifEmpty { "压缩包" }
    }

    /**
     * 列出压缩包里的图片（自然顺序）并读取前 3 张的尺寸用于判断纵向/横向。
     * 只流式读一遍，不落盘；识别不了返回 null。
     */
    fun scan(ctx: Context, uri: Uri): Scan? {
        for (cs in CHARSETS) {
            val r = try {
                scanOnce(ctx, uri, cs)
            } catch (t: Throwable) {
                android.util.Log.w("ZipBooks", "scan($cs) failed for $uri", t)
                null
            }
            if (r == null) continue
            val names = r.first
            if (names.isEmpty()) continue
            // UTF-8 解出来带替换符说明原文件名其实是 GBK
            if (names.any { it.indexOf('\uFFFD') >= 0 }) continue
            return Scan(names, Scanner.decideMode(r.second), cs)
        }
        return null
    }

    private fun scanOnce(ctx: Context, uri: Uri, charsetName: String): Pair<List<String>, List<IntArray>>? {
        val names = ArrayList<String>()
        val dims = ArrayList<IntArray>()
        val input = ctx.contentResolver.openInputStream(uri) ?: return null
        BufferedInputStream(input, 64 * 1024).use { raw ->
            ZipInputStream(raw, charset(charsetName)).use { zis ->
                while (true) {
                    val e = zis.nextEntry ?: break
                    val n = e.name.replace('\\', '/')
                    if (e.isDirectory) continue
                    if (!isImageEntry(n)) continue
                    names.add(n)
                    if (dims.size < 3) {
                        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        runCatching { BitmapFactory.decodeStream(zis, null, o) }
                        if (o.outWidth > 0 && o.outHeight > 0) dims.add(intArrayOf(o.outWidth, o.outHeight))
                    }
                }
            }
        }
        if (names.isEmpty()) return null
        names.sortWith { a, b -> naturalCompare(a, b) }
        return Pair(names, dims)
    }

    /**
     * 把已排好序的图片按顺序解压到私有目录，文件名用序号保证顺序（00000.jpg、00001.png…）。
     * 成功返回按顺序排列的文件名列表；失败返回 null（调用方负责删除半成品目录）。
     */
    fun extract(
        ctx: Context,
        uri: Uri,
        sorted: List<String>,
        charsetName: String,
        dir: File,
        onProgress: (Int, Int) -> Unit
    ): List<String>? {
        val queue = HashMap<String, ArrayDeque<Int>>()
        sorted.forEachIndexed { i, n -> queue.getOrPut(n) { ArrayDeque() }.addLast(i) }
        val out = arrayOfNulls<String>(sorted.size)
        var done = 0
        try {
            val input = ctx.contentResolver.openInputStream(uri) ?: return null
            BufferedInputStream(input, 64 * 1024).use { raw ->
                ZipInputStream(raw, charset(charsetName)).use { zis ->
                    while (true) {
                        val e = zis.nextEntry ?: break
                        val n = e.name.replace('\\', '/')
                        val q = queue[n]
                        if (!e.isDirectory && q != null && q.isNotEmpty()) {
                            val idx = q.removeFirst()
                            val ext = n.substringAfterLast('.', "jpg").lowercase(Locale.ROOT).let { if (it in EXT_OK) it else "jpg" }
                            val fn = String.format(Locale.US, "%05d.%s", idx, ext)
                            val f = File(dir, fn)
                            FileOutputStream(f).use { fos ->
                                val buf = ByteArray(64 * 1024)
                                while (true) {
                                    val r = zis.read(buf)
                                    if (r < 0) break
                                    fos.write(buf, 0, r)
                                }
                            }
                            out[idx] = fn
                            done++
                            onProgress(done, sorted.size)
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            android.util.Log.w("ZipBooks", "extract failed for $uri", t)
            return null
        }
        if (out.any { it == null }) return null
        return out.filterNotNull()
    }

    private fun charset(name: String) = java.nio.charset.Charset.forName(name)
}
