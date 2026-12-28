package com.local.mangareader

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.FrameLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.min

/**
 * 单页放大查看视图：双指缩放（最大 5 倍）、单指拖动、双击在 2.5 倍与默认之间切换、捏合缩到最小返回。
 * 图片按可视区域 + 少量留白做 BitmapRegionDecoder 区域解码（超长条漫也不会整张解码进内存），
 * 缩放/拖动后停一下会重新解码出清晰瓦片。所有尺寸按整屏像素计算（阅读器为沉浸全屏）。
 */
class ZoomView(context: Context) : View(context) {

    /** 用户捏合缩到足够小或被要求关闭时回调 */
    var onDismiss: (() -> Unit)? = null

    private val vw = resources.displayMetrics.widthPixels.toFloat()
    private val vh = resources.displayMetrics.heightPixels.toFloat()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var uri: Uri? = null
    private var srcW = 0
    private var srcH = 0
    private var ready = false

    /** 当前视图像素 / 源图像素 */
    private var scale = 1f
    /** 默认适配时的缩放（横向整页：整页放入屏幕；超长条漫：按屏宽） */
    private var initScale = 1f
    /** 最小缩放（比默认还小一点，再小就退出） */
    private var minScale = 1f
    private var maxScale = 1f
    private var tx = 0f
    private var ty = 0f

    private var tile: Bitmap? = null
    private var tileRect: Rect? = null
    private var tileSample = 1
    private var tileCapped = false
    private var decoding = false
    private var pendingDecode = false
    private var ensureJob: Job? = null
    private var openJob: Job? = null
    private var anim: ValueAnimator? = null

    /** 区域解码不可用时的整张兜底位图（只保留最新一张）与它的实际/目标采样率 */
    private var fullBmp: Bitmap? = null
    private var fullSample = 0
    private var fullTried = 0
    private var failed = false
    private var openAt = 0L

    private val lock = Any()
    private var decoder: BitmapRegionDecoder? = null
    private var pfd: ParcelFileDescriptor? = null
    private var decoderDead = false

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private var lastX = 0f
    private var lastY = 0f
    private var dragging = false

    init {
        setBackgroundColor(Color.BLACK)
    }

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean = ready

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            if (!ready) return false
            val raw = scale * detector.scaleFactor
            // 捏合到比默认小很多：退出放大
            if (raw < initScale * 0.62f) {
                onDismiss?.invoke()
                return true
            }
            applyScale(raw / scale, detector.focusX, detector.focusY)
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            scheduleDecode()
        }
    })

    private val tapDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (!ready) return false
            val target = if (scale < initScale * 1.45f) initScale * 2.5f else initScale
            zoomAnimated(target.coerceIn(minScale, maxScale), e.x, e.y)
            return true
        }
    })

    /**
     * 打开图片。
     * @param fx, fy 屏幕焦点（捏合中心 / 点击位置）：定位后该点下方的图片内容保持不动
     * @param zoom 初始放大倍数（相对默认适配，1 = 默认；捏合打开时带入捏合比例）
     * @param anchorFracX 焦点对应的图片内容比例；小于 0 表示按「整页居中放入屏幕」的版式推算（横向整页）
     * @param anchorFracY 同上
     */
    fun open(u: Uri, fx: Float, fy: Float, zoom: Float, anchorFracX: Float, anchorFracY: Float) {
        resetState()
        uri = u
        val fxIn = fx.coerceIn(0f, vw)
        val fyIn = fy.coerceIn(0f, vh)
        openJob = scope.launch {
            val b = withContext(Dispatchers.IO) { readBounds(context, u) }
            if (b == null || b[0] <= 0 || b[1] <= 0) {
                onDismiss?.invoke()
                return@launch
            }
            srcW = b[0]
            srcH = b[1]
            val fitW = vw / srcW
            val fitH = vh / srcH
            // 宽高比接近或比屏幕更矮：整页完整显示；超长条漫：按屏宽显示，再由调用方给出阅读位置
            initScale = if (srcH * fitW <= vh * 1.02f) min(fitW, fitH) else fitW
            minScale = initScale * 0.62f
            maxScale = initScale * 5f
            scale = (initScale * zoom).coerceIn(initScale, maxScale)
            val ax: Float
            val ay: Float
            if (anchorFracX < 0f) {
                val dw = srcW * initScale
                val dh = srcH * initScale
                val left = (vw - dw) / 2f
                val top = (vh - dh) / 2f
                ax = ((fxIn - left) / dw).coerceIn(0f, 1f)
                ay = ((fyIn - top) / dh).coerceIn(0f, 1f)
            } else {
                ax = anchorFracX.coerceIn(0f, 1f)
                ay = anchorFracY.coerceIn(0f, 1f)
            }
            tx = fxIn - ax * srcW * scale
            ty = fyIn - ay * srcH * scale
            clampT()
            ready = true
            openAt = SystemClock.uptimeMillis()
            invalidate()
            scheduleDecode(immediate = true)
            postDelayed({ if (ready && tile == null && !failed) invalidate() }, 300)
        }
    }

    /** 关闭并释放所有资源 */
    fun release() {
        resetState()
        scope.cancel()
    }

    private fun resetState() {
        openJob?.cancel()
        openJob = null
        ensureJob?.cancel()
        ensureJob = null
        anim?.cancel()
        anim = null
        ready = false
        decoding = false
        pendingDecode = false
        failed = false
        openAt = 0L
        uri = null
        tile?.let { runCatching { it.recycle() } }
        tile = null
        tileRect = null
        tileCapped = false
        fullBmp?.let { runCatching { it.recycle() } }
        fullBmp = null
        fullSample = 0
        fullTried = 0
        synchronized(lock) {
            decoder?.let { runCatching { it.recycle() } }
            decoder = null
            runCatching { pfd?.close() }
            pfd = null
            decoderDead = false
        }
    }

    // ---------- 变换 ----------

    private fun clampT() {
        val dw = srcW * scale
        val dh = srcH * scale
        tx = if (dw <= vw) (vw - dw) / 2f else tx.coerceIn(vw - dw, 0f)
        ty = if (dh <= vh) (vh - dh) / 2f else ty.coerceIn(vh - dh, 0f)
    }

    private fun applyScale(k: Float, fx: Float, fy: Float) {
        if (!ready || k <= 0f || k == 1f) return
        val ns = (scale * k).coerceIn(minScale, maxScale)
        val k2 = ns / scale
        if (k2 == 1f) return
        tx = fx - (fx - tx) * k2
        ty = fy - (fy - ty) * k2
        scale = ns
        clampT()
        invalidate()
        scheduleDecode()
    }

    private fun zoomAnimated(target: Float, fx: Float, fy: Float) {
        anim?.cancel()
        val from = scale
        if (abs(target - from) < 1e-4f) return
        anim = ValueAnimator.ofFloat(from, target).apply {
            duration = 180
            addUpdateListener { va ->
                val v = va.animatedValue as Float
                applyScale(v / scale, fx, fy)
            }
            start()
        }
    }

    // ---------- 触摸 ----------

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!ready) return true
        tapDetector.onTouchEvent(ev)
        scaleDetector.onTouchEvent(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                anim?.cancel()
                anim = null
                lastX = ev.x
                lastY = ev.y
                dragging = true
            }
            MotionEvent.ACTION_POINTER_DOWN -> dragging = false
            MotionEvent.ACTION_MOVE -> {
                if (dragging && !scaleDetector.isInProgress && ev.pointerCount == 1) {
                    val dx = ev.x - lastX
                    val dy = ev.y - lastY
                    lastX = ev.x
                    lastY = ev.y
                    if (dx != 0f || dy != 0f) {
                        tx += dx
                        ty += dy
                        clampT()
                        invalidate()
                        scheduleDecode()
                    }
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {}
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                scheduleDecode()
            }
        }
        return true
    }

    // ---------- 区域解码 ----------

    private fun visibleRect(out: RectF) {
        out.set(
            ((-tx) / scale).coerceIn(0f, srcW.toFloat()),
            ((-ty) / scale).coerceIn(0f, srcH.toFloat()),
            ((vw - tx) / scale).coerceIn(0f, srcW.toFloat()),
            ((vh - ty) / scale).coerceIn(0f, srcH.toFloat())
        )
    }

    private fun scheduleDecode(immediate: Boolean = false) {
        if (!ready) return
        if (decoding) {
            pendingDecode = true
            return
        }
        ensureJob?.cancel()
        ensureJob = scope.launch {
            if (!immediate) delay(24)
            ensureTile()
        }
    }

    /** 当前瓦片是否已覆盖可视区域且分辨率合适（不需要重新解码） */
    private fun covers(vis: RectF): Boolean {
        val r = tileRect ?: return false
        val b = tile ?: return false
        if (b.isRecycled || b.width <= 0 || b.height <= 0) return false
        val eps = 1.5f / scale
        if (r.left > vis.left + eps || r.top > vis.top + eps ||
            r.right < vis.right - eps || r.bottom < vis.bottom - eps
        ) return false
        // 每个位图像素被放大到的屏幕像素数：> 1.6 且还能用更高分辨率（sample > 1）时要重解
        val ratio = scale * tileSample
        if (tileSample > 1 && ratio > 1.6f && !tileCapped) return false
        return true
    }

    private class TileResult(
        val bmp: Bitmap,
        val rect: Rect,
        val sampleUsed: Int,
        val fromFallback: Boolean = false,
        val newFull: Bitmap? = null,
        val newFullSample: Int = 0,
        val newFullTried: Int = 0
    )

    private suspend fun ensureTile() {
        if (!ready) return
        val vis = RectF()
        visibleRect(vis)
        if (vis.width() <= 0f || vis.height() <= 0f) return
        if (covers(vis)) return

        // 可视区域外扩 16% 作为留白，拖动时先看到已有内容，再解码新区域
        val mx = vis.width() * 0.16f
        val my = vis.height() * 0.16f
        val region = Rect(
            floor(vis.left - mx).toInt().coerceIn(0, srcW - 1),
            floor(vis.top - my).toInt().coerceIn(0, srcH - 1),
            ceil(vis.right + mx).toInt().coerceIn(1, srcW),
            ceil(vis.bottom + my).toInt().coerceIn(1, srcH)
        )
        if (region.width() <= 0 || region.height() <= 0) return

        // 采样：先让解码分辨率接近显示所需，再按单块内存上限继续降采样
        var smp = 1
        while (scale * smp < 0.45f) smp *= 2
        var capped = false
        while (smp < 64 && (region.width() / smp).toLong() * (region.height() / smp) * 4L > MAX_TILE_BYTES) {
            smp *= 2
            capped = true
        }
        // 区域解码不可用而走整张兜底时，整张位图不超过内存上限
        var fs = smp
        while (fs < 64 && ((srcW + fs - 1) / fs).toLong() * ((srcH + fs - 1) / fs) * 4L > MAX_FULL_BYTES) fs *= 2

        decoding = true
        pendingDecode = false
        val cachedFull = fullBmp?.takeIf { !it.isRecycled }
        val cachedSample = fullSample
        val cachedTried = fullTried
        var decoded: TileResult? = null
        try {
            withContext(Dispatchers.IO) {
                decoded = decode(region, smp, fs, cachedFull, cachedSample, cachedTried)
            }
            val res = decoded
            decoded = null
            decoding = false
            if (!ready || res == null) {
                if (res != null) {
                    runCatching { res.bmp.recycle() }
                    res.newFull?.let { runCatching { it.recycle() } }
                }
                if (!ready) return
                failed = true
                invalidate()
                if (pendingDecode) {
                    pendingDecode = false
                    scheduleDecode(immediate = true)
                }
                return
            }
            if (res.newFull != null) {
                val old = fullBmp
                fullBmp = res.newFull
                fullSample = res.newFullSample
                fullTried = res.newFullTried
                if (old != null && old !== res.newFull) runCatching { old.recycle() }
            }
            val old = tile
            tile = res.bmp
            tileRect = res.rect
            tileSample = res.sampleUsed
            tileCapped = capped || res.fromFallback
            failed = false
            invalidate()
            old?.let { runCatching { it.recycle() } }

            if (pendingDecode) {
                pendingDecode = false
                scheduleDecode()
            } else {
                // 手指还在移动/缩放：位置可能已经变了，再检查一次
                val cur = RectF()
                visibleRect(cur)
                if (!covers(cur)) scheduleDecode()
            }
        } finally {
            // 协程被取消（关闭放大层）时，收回已经解码出来但还没交给视图的位图
            decoded?.let {
                runCatching { it.bmp.recycle() }
                it.newFull?.let { f -> runCatching { f.recycle() } }
            }
            decoding = false
        }
    }

    /** 优先区域解码；解码器不可用（如渐进式 JPEG）或区域解码失败时，整张解码后裁剪该区域 */
    private fun decode(region: Rect, smp: Int, fs: Int, cachedFull: Bitmap?, cachedSample: Int, cachedTried: Int): TileResult? {
        val dec = ensureDecoder()
        if (dec != null) {
            regionDecode(dec, region, smp)?.let { (b, used) ->
                return TileResult(b, Rect(region), used)
            }
        }
        return decodeFromFull(region, fs, cachedFull, cachedSample, cachedTried)
    }

    private fun regionDecode(dec: BitmapRegionDecoder, region: Rect, smp0: Int): Pair<Bitmap, Int>? {
        var s = smp0.coerceAtLeast(1)
        var tries = 0
        while (tries < 3) {
            tries++
            try {
                val o = BitmapFactory.Options().apply {
                    inSampleSize = s
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                val b = synchronized(lock) { dec.decodeRegion(region, o) }
                if (b != null && b.width > 0 && b.height > 0) return Pair(b, s)
                b?.let { runCatching { it.recycle() } }
            } catch (e: OutOfMemoryError) {
                // 内存不足：降分辨率再试
            } catch (e: Throwable) {
                // 这种编码不支持区域解码：标记解码器不可用，转整张兜底
                synchronized(lock) { decoderDead = true }
                return null
            }
            if (s >= 16) return null
            s *= 2
        }
        return null
    }

    private fun decodeFromFull(region: Rect, fs: Int, cachedFull: Bitmap?, cachedSample: Int, cachedTried: Int): TileResult? {
        var full = cachedFull
        var fullS = cachedSample
        var newFull: Bitmap? = null
        var newSample = 0
        var newTried = 0
        // 缓存的整张位图如果是在更低清晰度（更大的采样）下解的，放大后重新解一次更清楚的
        if (full == null || full.isRecycled || cachedTried > fs) {
            val u = uri ?: return null
            val r = decodeWholeCapped(context, u, srcW, srcH, fs, MAX_FULL_BYTES) ?: return null
            newFull = r.bmp
            newSample = r.sample
            newTried = fs
            full = r.bmp
            fullS = r.sample
        }
        val g = fullS.coerceAtLeast(1)
        val l = (region.left / g) * g
        val t = (region.top / g) * g
        val rr = min(srcW, ((region.right + g - 1) / g) * g)
        val bb = min(srcH, ((region.bottom + g - 1) / g) * g)
        val fw = full.width.coerceAtLeast(1)
        val fh = full.height.coerceAtLeast(1)
        val x0 = (l / g).coerceIn(0, fw - 1)
        val y0 = (t / g).coerceIn(0, fh - 1)
        val x1 = ((rr + g - 1) / g).coerceIn(x0 + 1, fw)
        val y1 = ((bb + g - 1) / g).coerceIn(y0 + 1, fh)
        val out = try {
            val crop = Bitmap.createBitmap(full, x0, y0, x1 - x0, y1 - y0)
            // createBitmap 可能直接返回原图，这种情况复制一份，避免所有权混淆
            if (crop === full) full.copy(Bitmap.Config.ARGB_8888, false) else crop
        } catch (e: OutOfMemoryError) {
            null
        } catch (e: Throwable) {
            null
        }
        if (out == null) {
            newFull?.let { runCatching { it.recycle() } }
            return null
        }
        return TileResult(
            out,
            Rect(x0 * g, y0 * g, x1 * g, y1 * g),
            fullS,
            fromFallback = true,
            newFull = newFull,
            newFullSample = newSample,
            newFullTried = newTried
        )
    }

    private fun ensureDecoder(): BitmapRegionDecoder? {
        synchronized(lock) {
            if (decoderDead) return null
            decoder?.let { return it }
            val u = uri ?: return null
            return try {
                val p = context.contentResolver.openFileDescriptor(u, "r") ?: return null
                try {
                    val d = BitmapRegionDecoder.newInstance(p.fileDescriptor, false)
                    pfd = p
                    decoder = d
                    d
                } catch (e: Throwable) {
                    decoderDead = true
                    runCatching { p.close() }
                    null
                }
            } catch (e: Throwable) {
                decoderDead = true
                null
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (!ready) return
        val b = tile
        val r = tileRect
        if (b == null || r == null || b.isRecycled) {
            val d = resources.displayMetrics.density
            if (failed) {
                drawPageHint(canvas, width, height, "图片无法显示", "解码失败 · 返回后重试", d)
            } else if (SystemClock.uptimeMillis() - openAt >= 300) {
                drawPageHint(canvas, width, height, "加载中…", null, d)
            }
            return
        }
        canvas.drawBitmap(
            b, null,
            RectF(
                r.left * scale + tx,
                r.top * scale + ty,
                r.right * scale + tx,
                r.bottom * scale + ty
            ),
            paint
        )
    }

    companion object {
        private const val MAX_TILE_BYTES = 16L * 1024 * 1024
        private const val MAX_FULL_BYTES = 24L * 1024 * 1024
    }
}

/**
 * 阅读器根布局：监测到双指手势并向外张开（放大）时拦截给阅读器处理，
 * 避免底下的翻页/滚动视图跟着移动；不触发时不影响单击、双击、单指拖动。
 */
class PinchRoot(context: Context) : FrameLayout(context) {

    /** (张开比例, 焦点 x, 焦点 y) */
    var onPinch: ((Float, Float, Float) -> Unit)? = null
    /** 是否允许触发（例如放大层已打开时不再触发） */
    var pinchEnabled: () -> Boolean = { true }

    private var pinching = false
    private var fired = false
    private var startDist = 1f

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_POINTER_DOWN && ev.pointerCount >= 2 && pinchEnabled()) {
            pinching = true
            fired = false
            startDist = hypot(ev.getX(0) - ev.getX(1), ev.getY(0) - ev.getY(1)).coerceAtLeast(1f)
            return true
        }
        return pinching
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (pinching && !fired && ev.pointerCount >= 2) {
                    val d = hypot(ev.getX(0) - ev.getX(1), ev.getY(0) - ev.getY(1))
                    if (d > startDist * 1.2f) {
                        fired = true
                        pinching = false
                        onPinch?.invoke(
                            d / startDist,
                            (ev.getX(0) + ev.getX(1)) / 2f,
                            (ev.getY(0) + ev.getY(1)) / 2f
                        )
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                pinching = false
                fired = false
            }
        }
        return true
    }
}
