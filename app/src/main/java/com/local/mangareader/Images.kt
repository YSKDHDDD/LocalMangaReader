package com.local.mangareader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import java.lang.ref.WeakReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** 只读图片尺寸，不解码像素 */
fun readBounds(ctx: Context, uri: Uri): IntArray? {
    return try {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
        if (o.outWidth > 0 && o.outHeight > 0) intArrayOf(o.outWidth, o.outHeight) else null
    } catch (e: Throwable) {
        null
    }
}

/** 读尺寸失败时重试几次（外部存储偶发的读取失败）；需要在线程外调用 */
fun readBoundsRetry(ctx: Context, uri: Uri, tries: Int = 3): IntArray? {
    repeat(tries) { i ->
        readBounds(ctx, uri)?.let { return it }
        if (i < tries - 1) runCatching { Thread.sleep(60) }
    }
    return null
}

/** 采样解码结果：位图 + 实际使用的采样率（位图尺寸约为源尺寸 / sample） */
class SampledBitmap(val bmp: Bitmap, val sample: Int)

/**
 * 按采样率整张解码。
 * 注意：内存不足时 BitmapFactory 很常见的行为是直接返回 null 而不是抛 OutOfMemoryError，
 * 所以返回 null 也要加大采样率再试；仍不行时改用更省内存的 RGB_565，尽量避免页面变成一片黑。
 */
fun decodeSampled(ctx: Context, uri: Uri, sample: Int, allow565: Boolean = true): SampledBitmap? {
    var s = sample.coerceAtLeast(1)
    var config = Bitmap.Config.ARGB_8888
    var nullRetries = 0
    var oomRetries = 0
    while (true) {
        try {
            val o = BitmapFactory.Options().apply {
                inSampleSize = s
                inPreferredConfig = config
            }
            val bmp = ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
            if (bmp != null && bmp.width > 0 && bmp.height > 0) return SampledBitmap(bmp, s)
            if (bmp != null) runCatching { bmp.recycle() }
            // 返回 null：可能是内存不足或图片本身有问题。再放大采样试一次，仍不行就放弃
            nullRetries++
            if (nullRetries > 2 || s > 64) return null
            s *= 2
        } catch (e: OutOfMemoryError) {
            oomRetries++
            if (oomRetries > 5 || s > 128) return null
            if (allow565 && config == Bitmap.Config.ARGB_8888) {
                config = Bitmap.Config.RGB_565
            } else {
                config = Bitmap.Config.ARGB_8888
                s *= 2
            }
        } catch (e: Throwable) {
            return null
        }
    }
}

/** 整张解码并保证不超过内存上限：从 minSample 起步，按 maxBytes 继续降采样 */
fun decodeWholeCapped(ctx: Context, uri: Uri, sw: Int, sh: Int, minSample: Int, maxBytes: Long): SampledBitmap? {
    if (sw <= 0 || sh <= 0) return null
    var s = minSample.coerceAtLeast(1)
    while (s < 64) {
        val w = (sw + s - 1) / s
        val h = (sh + s - 1) / s
        if (w.toLong() * h * 4L <= maxBytes) break
        s *= 2
    }
    return decodeSampled(ctx, uri, s)
}

/**
 * 按目标宽度和内存上限做 2 的幂次采样解码。
 * 长条漫画不会走这里（由 StripPageView 分区解码），这里用于单页与封面。
 */
fun decodeScaled(ctx: Context, uri: Uri, reqW: Int, maxBytes: Int): Bitmap? {
    val b = readBounds(ctx, uri) ?: return null
    val sw = b[0]
    val sh = b[1]
    var sample = 1
    val target = reqW.coerceAtLeast(64)
    while (sw / (sample * 2) >= target) sample *= 2
    while (sample < 128) {
        val w = (sw + sample - 1) / sample
        val h = (sh + sample - 1) / sample
        if (w.toLong() * h * 4L <= maxBytes) break
        sample *= 2
    }
    return decodeSampled(ctx, uri, sample)?.bmp
}

/**
 * 页面管理缩略图：普通页整张缩放；超长条页只截取靠上方的一段（与缩略框同比例）再采样，
 * 否则整条缩进小框后会又细又糊，认不出是哪一页。
 */
fun decodeThumb(ctx: Context, uri: Uri, reqW: Int, reqH: Int, maxBytes: Int): Bitmap? {
    val b = readBounds(ctx, uri) ?: return null
    val w = b[0]
    val h = b[1]
    if (w <= 0 || h <= 0) return null
    val aspect = h.toFloat() / w
    val boxAspect = reqH.toFloat() / reqW.coerceAtLeast(1)
    if (aspect <= boxAspect * 1.6f) return decodeScaled(ctx, uri, reqW, maxBytes)
    val regionH = (w * boxAspect).toInt().coerceIn(1, h)
    val top = ((h - regionH) * 0.12f).toInt().coerceIn(0, h - regionH)
    return try {
        val pfd = ctx.contentResolver.openFileDescriptor(uri, "r") ?: return decodeScaled(ctx, uri, reqW, maxBytes)
        pfd.use { p ->
            val dec = BitmapRegionDecoder.newInstance(p.fileDescriptor, false)
            try {
                var sample = 1
                while (w / (sample * 2) >= reqW) sample *= 2
                while (sample < 64 && (w / sample).toLong() * (regionH / sample) * 4L > maxBytes) sample *= 2
                val o = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                dec.decodeRegion(Rect(0, top, w, top + regionH), o)
            } finally {
                runCatching { dec.recycle() }
            }
        }
    } catch (e: OutOfMemoryError) {
        null
    } catch (e: Throwable) {
        decodeScaled(ctx, uri, reqW, maxBytes)
    }
}

/** 书库封面：内存缓存 + 小尺寸采样解码 + 解码调度（后进先出、滑动时暂停） */
object Covers {
    private val cache = object : LruCache<String, Bitmap>(20 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val main = Handler(Looper.getMainLooper())

    /** 一次封面解码请求：只弱引用 ImageView，视图被回收/复用时不阻止 GC，也不浪费解码 */
    private class Request(
        val key: String,
        val view: WeakReference<ImageView>,
        val ctx: Context,
        val uri: Uri,
        val reqW: Int,
        val maxBytes: Int,
        val gen: Int
    )

    private val lock = ReentrantLock()
    private val cond = lock.newCondition()
    /** 待解码队列：新请求从尾部入队，工作线程也从尾部取，实现后进先出（最近需要显示的封面先解） */
    private val pending = ArrayDeque<Request>()
    private var paused = false
    private var workerStarted = false
    /** 每次清理缓存自增，丢弃清理前排队/进行中的旧请求 */
    private var generation = 0

    private const val MAX_PENDING = 80

    /** 当前缓存的封面张数与占用内存（字节） */
    fun stats(): Pair<Int, Long> {
        val snap = cache.snapshot()
        var bytes = 0L
        for (b in snap.values) bytes += b.byteCount
        return Pair(snap.size, bytes)
    }

    /** 清空内存封面缓存与待解码队列；下次显示时按需重新解码 */
    fun clear() {
        cache.evictAll()
        lock.withLock {
            generation++
            pending.clear()
        }
    }

    /**
     * 列表滑动中暂停解码新封面，停下后继续；正在解的一张会自然完成。
     * 配合后进先出队列：快速滑动时不抢 CPU/内存，停下来的位置优先解码。
     */
    fun setPaused(value: Boolean) {
        lock.withLock {
            if (paused == value) return
            paused = value
            if (!value) cond.signalAll()
        }
    }

    /** maxBytes 是解码后的位图内存上限：宫格封面显示更大，可传更大的上限换取清晰度 */
    fun load(ctx: Context, iv: ImageView, uri: Uri, reqW: Int, maxBytes: Int = 1_500_000) {
        iv.tag = uri
        // 列表与宫格需要的尺寸不同，缓存键带上目标宽度，避免把列表的小图拿去铺宫格
        val key = "$reqW|$uri"
        val hit = cache.get(key)
        if (hit != null) {
            iv.animate().cancel()
            iv.alpha = 1f
            iv.setImageBitmap(hit)
            return
        }
        iv.animate().cancel()
        iv.alpha = 1f
        iv.setImageDrawable(null)
        val appCtx = ctx.applicationContext
        lock.withLock {
            ensureWorkerLocked()
            pending.addLast(Request(key, WeakReference(iv), appCtx, uri, reqW, maxBytes, generation))
            while (pending.size > MAX_PENDING) pending.removeFirst()
            cond.signalAll()
        }
    }

    /** 调用方需持有 lock；封面解码线程只用一个，避免快速滑动时同时解很多张大图 */
    private fun ensureWorkerLocked() {
        if (workerStarted) return
        workerStarted = true
        Thread({ workerLoop() }, "cover-decoder").apply {
            isDaemon = true
            start()
        }
    }

    private fun workerLoop() {
        while (true) {
            val req = try {
                lock.withLock {
                    while (paused || pending.isEmpty()) cond.await()
                    pending.removeLast()
                }
            } catch (e: InterruptedException) {
                return
            }
            try {
                run(req)
            } catch (_: Throwable) {
                // 单张封面的异常不能让解码线程退出
            }
        }
    }

    private fun run(req: Request) {
        if (req.gen != lock.withLock { generation }) return
        val iv = req.view.get() ?: return
        // 视图已经复用/换成别的书时不浪费解码；主线程设图前还会再确认一次
        if (iv.tag != req.uri) return
        val hit = cache.get(req.key)
        if (hit != null) {
            main.post {
                if (iv.tag == req.uri) {
                    iv.animate().cancel()
                    iv.alpha = 1f
                    iv.setImageBitmap(hit)
                }
            }
            return
        }
        val bmp = decodeScaled(req.ctx, req.uri, req.reqW, req.maxBytes) ?: return
        main.post {
            if (req.gen == lock.withLock { generation } && iv.tag == req.uri) {
                cache.put(req.key, bmp)
                // 解码完成后淡入，避免封面突然跳出来
                iv.animate().cancel()
                iv.alpha = 0f
                iv.setImageBitmap(bmp)
                iv.animate().alpha(1f).setDuration(180).start()
            }
        }
    }
}
