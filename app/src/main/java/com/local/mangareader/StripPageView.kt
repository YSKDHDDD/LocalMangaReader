package com.local.mangareader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * 纵向条漫的单页视图。
 * - 普通高度图片：整张按屏宽采样解码。
 * - 超长条图：用 BitmapRegionDecoder 按视口高度分块解码，只在内存里保留可视区域附近的若干块，避免 OOM。
 * - 兜底：整张解码失败时改分块；区域解码不可用（如渐进式 JPEG）或持续内存不足时，退化为整张低采样解码整页显示；
 *   仍失败则显示「图片无法显示 · 点按重试」，不会一直黑着。
 */
class StripPageView(context: Context) : View(context) {

    private var uri: Uri? = null
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile
    private var gen = 0

    private var boundsLoaded = false
    private var srcW = 0
    private var srcH = 0
    private var pageNo = 0
    private var loadStart = 0L
    private var error = false

    private var startedW = 0
    private var decodeStarted = false
    private var wholeMode = false
    private var whole: Bitmap? = null
    private var chunked = false
    private var sample = 1
    private var chunkH = 1
    private var chunkCount = 0
    private var pageH = 0

    /** 整张低采样兜底（区域解码不可用时使用） */
    private var fallbackMode = false
    private var fallbackStarted = false
    private var fallbackFull: Bitmap? = null

    private var decoder: BitmapRegionDecoder? = null
    private var pfd: ParcelFileDescriptor? = null
    private val lock = Any()
    private val chunks = HashMap<Int, Bitmap>()
    private val loading = HashSet<Int>()
    private val chunkFails = HashMap<Int, Int>()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

    init {
        setBackgroundColor(0xFF0E0F12.toInt())
    }

    fun bind(u: Uri, page: Int) {
        if (u == uri && page == pageNo) return
        pageNo = page
        if (u == uri) {
            // 同一张图只是页码变了（页面管理后重排）：更新提示文字即可
            invalidate()
            return
        }
        stopAll()
        uri = u
        requestLayout()
        start()
    }

    fun unbind() {
        stopAll()
        uri = null
        pageNo = 0
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (uri != null) start()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        stopAll()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!error) return super.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP) restart()
        return true
    }

    private fun restart() {
        if (uri == null) return
        stopAll()
        requestLayout()
        start()
    }

    private fun stopAll() {
        stopDecode()
        boundsLoaded = false
        srcW = 0
        srcH = 0
        error = false
        invalidate()
    }

    private fun stopDecode() {
        scope.cancel()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        startedW = 0
        decodeStarted = false
        wholeMode = false
        whole?.let { runCatching { it.recycle() } }
        whole = null
        chunked = false
        chunkCount = 0
        pageH = 0
        fallbackMode = false
        fallbackStarted = false
        fallbackFull?.let { runCatching { it.recycle() } }
        fallbackFull = null
        error = false
        chunks.values.forEach { runCatching { it.recycle() } }
        chunks.clear()
        loading.clear()
        chunkFails.clear()
        synchronized(lock) {
            gen++
            decoder?.let { runCatching { it.recycle() } }
            decoder = null
            runCatching { pfd?.close() }
            pfd = null
        }
    }

    private fun start() {
        val u = uri ?: return
        if (boundsLoaded) {
            if (!error) maybeStartDecode()
            return
        }
        error = false
        loadStart = SystemClock.uptimeMillis()
        val myGen = gen
        scope.launch {
            val b = withContext(Dispatchers.IO) { readBoundsRetry(context, u) }
            if (gen != myGen || uri != u) return@launch
            boundsLoaded = true
            if (b != null) {
                srcW = b[0]
                srcH = b[1]
                requestLayout()
                maybeStartDecode()
            } else {
                error = true
            }
            invalidate()
        }
        postDelayed({ if (gen == myGen && !boundsLoaded && !error) invalidate() }, 300)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = if (boundsLoaded && srcW > 0 && srcH > 0) {
            max(1, (w.toLong() * srcH / srcW).toInt())
        } else {
            max(1, (w * 1.4f).toInt())
        }
        setMeasuredDimension(w, h)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw) maybeStartDecode()
        invalidate()
    }

    private fun maybeStartDecode() {
        val u = uri ?: return
        if (!boundsLoaded || srcW <= 0 || srcH <= 0 || error) return
        val w = width
        if (w <= 0) return
        if (decodeStarted && startedW == w) return
        stopDecode()
        startedW = w
        decodeStarted = true
        val myGen = gen
        pageH = max(1, (w.toLong() * srcH / srcW).toInt())
        var s = 1
        while (srcW / (s * 2) >= w) s *= 2
        val dw = (srcW + s - 1) / s
        val dh = (srcH + s - 1) / s
        loadStart = SystemClock.uptimeMillis()
        if (dw.toLong() * dh * 4L <= WHOLE_MAX_BYTES) {
            wholeMode = true
            invalidate()
            loadWhole(u, s, myGen)
        } else {
            startChunked(u, s, myGen)
        }
        postDelayed({ if (gen == myGen && !error && !hasContent()) invalidate() }, 300)
    }

    private fun hasContent(): Boolean =
        whole != null || fallbackFull != null || chunks.isNotEmpty()

    /** 整张解码（普通页）：失败时改走分块解码，避免整页黑着 */
    private fun loadWhole(u: Uri, s: Int, myGen: Int) {
        scope.launch {
            var produced: Bitmap? = null
            try {
                withContext(Dispatchers.IO) { produced = decodeSampled(context, u, s)?.bmp }
                val b = produced
                produced = null
                if (myGen != gen || uri != u || !decodeStarted || !wholeMode) {
                    b?.let { runCatching { it.recycle() } }
                    return@launch
                }
                if (b != null) {
                    whole = b
                    invalidate()
                } else {
                    wholeMode = false
                    startChunked(u, s, myGen)
                }
            } finally {
                produced?.let { runCatching { it.recycle() } }
            }
        }
    }

    private fun startChunked(u: Uri, s: Int, myGen: Int) {
        if (myGen != gen || !decodeStarted) return
        wholeMode = false
        fallbackMode = false
        chunked = true
        sample = s
        val w = startedW
        val dw = max(1, srcW / s)
        // 让每个分块解码出来的像素量约等于 1.05× 屏宽 × 屏宽，控制单块内存
        chunkH = max(1, (w * 1.05f * w / dw).toInt())
        chunkCount = max(1, ceil(pageH.toFloat() / chunkH).toInt())
        chunks.values.forEach { runCatching { it.recycle() } }
        chunks.clear()
        loading.clear()
        chunkFails.clear()
        loadStart = SystemClock.uptimeMillis()
        invalidate()
        postDelayed({ if (gen == myGen && !error && chunks.isEmpty() && !fallbackMode) invalidate() }, 300)
    }

    /** 区域解码不可用或持续失败时的兜底：整张按较低采样解码，整页缩放绘制 */
    private fun startFallback(u: Uri, myGen: Int) {
        if (myGen != gen || !decodeStarted || fallbackStarted) return
        fallbackStarted = true
        chunked = false
        chunks.values.forEach { runCatching { it.recycle() } }
        chunks.clear()
        loading.clear()
        chunkFails.clear()
        fallbackMode = true
        loadStart = SystemClock.uptimeMillis()
        invalidate()
        val sw = srcW
        val sh = srcH
        val base = sample.coerceAtLeast(1)
        scope.launch {
            var produced: Bitmap? = null
            try {
                withContext(Dispatchers.IO) {
                    produced = decodeWholeCapped(context, u, sw, sh, base, FALLBACK_MAX_BYTES)?.bmp
                }
                val b = produced
                produced = null
                if (myGen != gen || uri != u || !decodeStarted || !fallbackMode) {
                    b?.let { runCatching { it.recycle() } }
                    return@launch
                }
                if (b != null) {
                    fallbackFull = b
                    error = false
                } else {
                    error = true
                }
                invalidate()
            } finally {
                produced?.let { runCatching { it.recycle() } }
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        val d = resources.displayMetrics.density
        if (error) {
            drawPageHint(canvas, w, h, "第 ${pageNo.coerceAtLeast(1)} 页图片无法显示", "文件可能损坏或格式不支持 · 点按重试", d)
            return
        }
        if (!boundsLoaded) {
            showLoading(canvas, w, h, d)
            return
        }
        if (wholeMode) {
            val b = whole
            if (b != null && !b.isRecycled) {
                canvas.drawBitmap(b, null, Rect(0, 0, w, h), paint)
            } else {
                showLoading(canvas, w, h, d)
            }
            return
        }
        if (fallbackMode) {
            val b = fallbackFull
            if (b != null && !b.isRecycled) {
                canvas.drawBitmap(b, null, Rect(0, 0, w, h), paint)
            } else {
                showLoading(canvas, w, h, d)
            }
            return
        }
        if (!chunked || chunkCount <= 0) {
            showLoading(canvas, w, h, d)
            return
        }
        val clip = canvas.clipBounds
        if (clip.top >= h || clip.bottom <= 0) return
        val visTop = clip.top.coerceAtLeast(0)
        val visBottom = clip.bottom.coerceAtMost(h)
        val first = visTop / chunkH
        val last = (visBottom - 1).coerceAtLeast(visTop) / chunkH
        val a = max(0, first - 1)
        val b = min(chunkCount - 1, last + 1)
        for (i in a..b) ensureChunk(i)
        var drawn = 0
        for (i in a..b) {
            val bmp = chunks[i] ?: continue
            if (bmp.isRecycled) continue
            drawn++
            val y0 = i * chunkH
            val y1 = min(h, y0 + chunkH)
            canvas.drawBitmap(bmp, null, Rect(0, y0, w, y1), paint)
        }
        if (drawn == 0) showLoading(canvas, w, h, d)
        // 回收远离视口的分块
        if (chunks.isNotEmpty()) {
            val it = chunks.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (e.key < first - 2 || e.key > last + 2) {
                    it.remove()
                    runCatching { e.value.recycle() }
                }
            }
        }
    }

    private fun showLoading(canvas: Canvas, w: Int, h: Int, d: Float) {
        if (SystemClock.uptimeMillis() - loadStart >= 250) {
            drawPageHint(canvas, w, h, "加载中…", null, d)
        }
    }

    private fun ensureChunk(i: Int) {
        if (i < 0 || i >= chunkCount) return
        if (chunks.containsKey(i) || i in loading) return
        // 同一块失败过一次后允许再试一次，两次都失败就转入整张兜底
        if ((chunkFails[i] ?: 0) >= 2) return
        val u = uri ?: return
        loading.add(i)
        val myGen = gen
        val s = sample
        val ph = pageH
        val w = startedW
        val y0 = i * chunkH
        val y1 = min(ph, y0 + chunkH)
        val sw = srcW
        val sy0 = (y0.toLong() * sw / w).toInt().coerceIn(0, max(0, srcH - 1))
        val sy1 = (y1.toLong() * sw / w).toInt().coerceIn(sy0 + 1, srcH)
        scope.launch {
            var produced: Bitmap? = null
            var regionBad = false
            try {
                withContext(Dispatchers.IO) {
                    if (gen != myGen || uri != u) return@withContext
                    val d = ensureDecoder(u, myGen)
                    if (d == null) {
                        regionBad = true
                        return@withContext
                    }
                    try {
                        val o = BitmapFactory.Options().apply {
                            inSampleSize = s
                            inPreferredConfig = Bitmap.Config.ARGB_8888
                        }
                        produced = synchronized(lock) {
                            if (gen == myGen) d.decodeRegion(Rect(0, sy0, sw, sy1), o) else null
                        }
                    } catch (e: Throwable) {
                        regionBad = true
                    }
                }
                loading.remove(i)
                val bmp = produced
                produced = null
                if (myGen != gen || uri != u || !decodeStarted || !chunked) {
                    bmp?.let { runCatching { it.recycle() } }
                    return@launch
                }
                if (bmp != null && bmp.width > 0 && bmp.height > 0) {
                    chunkFails.remove(i)
                    chunks.put(i, bmp)?.let { runCatching { it.recycle() } }
                    invalidate()
                } else {
                    bmp?.let { runCatching { it.recycle() } }
                    val n = (chunkFails[i] ?: 0) + 1
                    chunkFails[i] = n
                    if (regionBad || n >= 2 || chunkFails.size >= 2) {
                        startFallback(u, myGen)
                    } else {
                        // 重画一次，下一次 onDraw 会再尝试这一块
                        invalidate()
                    }
                }
            } finally {
                produced?.let { runCatching { it.recycle() } }
            }
        }
    }

    private fun ensureDecoder(u: Uri, myGen: Int): BitmapRegionDecoder? {
        synchronized(lock) {
            if (gen != myGen || uri != u) return null
            decoder?.let { return it }
            val p = context.contentResolver.openFileDescriptor(u, "r") ?: return null
            return try {
                val d = BitmapRegionDecoder.newInstance(p.fileDescriptor, false)
                pfd = p
                decoder = d
                d
            } catch (e: Throwable) {
                runCatching { p.close() }
                null
            }
        }
    }

    companion object {
        private const val WHOLE_MAX_BYTES = 12L * 1024 * 1024
        private const val FALLBACK_MAX_BYTES = 24L * 1024 * 1024
    }
}

class StripAdapter(
    private val treeUri: String,
    private val pages: List<String>,
    private val bg: () -> Int
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    class PageVH(val v: StripPageView) : RecyclerView.ViewHolder(v)
    class FootVH(v: View) : RecyclerView.ViewHolder(v)

    override fun getItemCount(): Int = pages.size + 1

    override fun getItemViewType(position: Int): Int = if (position < pages.size) 0 else 1

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val c = parent.context
        return if (viewType == 0) {
            val v = StripPageView(c)
            v.layoutParams = RecyclerView.LayoutParams(MP, WC)
            v.setBackgroundColor(bg())
            PageVH(v)
        } else {
            val t: TextView = c.tv("已读完 · 双击屏幕呼出菜单", 13f, C.dim).apply {
                gravity = Gravity.CENTER
                setPadding(0, c.dp(36), 0, c.dp(56))
            }
            t.layoutParams = RecyclerView.LayoutParams(MP, WC)
            FootVH(t)
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        if (holder is PageVH) {
            holder.v.setBackgroundColor(bg())
            holder.v.bind(Pages.uri(treeUri, pages[position]), position + 1)
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        if (holder is PageVH) holder.v.unbind()
    }
}
