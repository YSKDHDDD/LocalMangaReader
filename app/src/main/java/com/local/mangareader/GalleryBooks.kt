package com.local.mangareader

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale

/**
 * 相册图片导入：
 * - 用户在系统相册/照片选择器里逐张挑选图片，应用不申请任何存储权限，只能读到选中的图片
 * - 选中的图片按选择顺序复制到应用私有目录（00000.jpg、00001.png…）
 * - 不改动相册原图，也不往相册或公共目录写任何东西
 */
object GalleryBooks {
    const val DOC_PREFIX = "gallery:"
    private val EXT_OK = setOf("jpg", "jpeg", "jfif", "png", "webp", "bmp", "gif", "heic", "heif")

    /** 把所选图片的 uri 列表摘要成稳定的 docId，相同选择再次导入时可识别为同一本 */
    fun docId(uris: List<String>): String {
        val h = MessageDigest.getInstance("SHA-1").digest(uris.joinToString("\n").toByteArray())
        return DOC_PREFIX + h.joinToString("") { "%02x".format(it) }.take(16)
    }

    /** 读取前 3 张的宽高比，判断纵向条漫还是横向页漫 */
    fun detectMode(ctx: Context, uris: List<String>): Int {
        val dims = ArrayList<IntArray>()
        for (u in uris.take(3)) {
            val b = readBounds(ctx, Uri.parse(u)) ?: continue
            if (b[0] > 0 && b[1] > 0) dims.add(b)
        }
        return Scanner.decideMode(dims)
    }

    private fun displayName(ctx: Context, uri: Uri): String? = try {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (_: Throwable) {
        null
    }

    private fun extOf(ctx: Context, uri: Uri, name: String?): String {
        val byName = name?.substringAfterLast('.', "")?.lowercase(Locale.ROOT) ?: ""
        if (byName in EXT_OK) return byName
        val mime = try {
            ctx.contentResolver.getType(uri)
        } catch (_: Throwable) {
            null
        }?.lowercase(Locale.ROOT) ?: ""
        return when (mime) {
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            "image/bmp", "image/x-ms-bmp" -> "bmp"
            "image/heic" -> "heic"
            "image/heif" -> "heif"
            else -> "jpg"
        }
    }

    /**
     * 把所选图片按顺序复制到 dir（00000.jpg、00001.png…），按字节原样复制、不重新压缩。
     * 成功返回按顺序排列的文件名列表；失败返回 null（调用方负责清理半成品目录）。
     */
    fun copy(ctx: Context, uris: List<String>, dir: File, onProgress: (Int, Int) -> Unit): List<String>? {
        val out = ArrayList<String>(uris.size)
        for ((i, u) in uris.withIndex()) {
            val uri = Uri.parse(u)
            val ext = extOf(ctx, uri, displayName(ctx, uri))
            val fn = String.format(Locale.US, "%05d.%s", i, ext)
            val f = File(dir, fn)
            try {
                val input = ctx.contentResolver.openInputStream(uri) ?: return null
                input.use { ins ->
                    FileOutputStream(f).use { fos -> ins.copyTo(fos, 64 * 1024) }
                }
                if (f.length() <= 0L) return null
            } catch (t: Throwable) {
                android.util.Log.w("GalleryBooks", "copy failed at index $i", t)
                return null
            }
            out.add(fn)
            onProgress(i + 1, uris.size)
        }
        return out
    }
}
