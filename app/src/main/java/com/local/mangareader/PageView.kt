package com.local.mangareader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.min

/**
 * 横向整页阅读时的单页视图：整页等比居中显示。
 * - 解码失败先自动重试，仍失败就显示「点按重试」提示，而不是一直黑屏
 * - 视图离开窗口时释放位图省内存，重新附着时按保留的 uri 自动重新解码
 *   （RecyclerView 把滑走的页放进视图缓存后会再次附着而不重新 bind，之前这里会变成永久黑页）
 */
class PageView(context: Context) : View(context) {
    @Volatile
    private var uri: Uri? = null
    private var bmp: Bitmap? = null
    private var gen = 0
    private var loading = false
    private var failed = false
    private var pageNo = 0
    private var loadStart = 0L
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    init {
        setBackgroundColor(0xFF0E0F12.toInt())
    }

    fun load(u: Uri, page: Int) {
        pageNo = page
        if (u == uri && (bmp != null || loading || failed)) return
        startLoad(u)
    }

    private fun startLoad(u: Uri) {
        gen++
        recycleBitmap()
        uri = u
        failed = false
        loading = true
        loadStart = SystemClock.uptimeMillis()
        invalidate()
        val myGen = gen
        val reqW = resources.displayMetrics.widthPixels
        scope.launch {
            var produced: Bitmap? = null
            var retry: Bitmap? = null
            try {
                withContext(Dispatchers.IO) { produced = decodeScaled(context, u, reqW, 12 * 1024 * 1024) }
                var b = produced
                produced = null
                if (myGen != gen) {
                    b?.let { runCatching { it.recycle() } }
                    return@launch
                }
                if (b == null) {
                    // 首次失败先自动重试一次（可能是一瞬间的内存紧张），仍失败才显示错误提示
                    withContext(Dispatchers.IO) { retry = decodeScaled(context, u, reqW, 12 * 1024 * 1024) }
                    b = retry
                    retry = null
                    if (myGen != gen) {
                        b?.let { runCatching { it.recycle() } }
                        return@launch
                    }
                }
                loading = false
                if (b != null) {
                    bmp = b
                    failed = false
                } else {
                    failed = true
                }
                invalidate()
            } finally {
                produced?.let { runCatching { it.recycle() } }
                retry?.let { runCatching { it.recycle() } }
            }
        }
        // 解码超过 250ms 才显示「加载中」，避免正常情况闪一下文字
        postDelayed({ if (myGen == gen && loading && bmp == null) invalidate() }, 250)
    }

    private fun recycleBitmap() {
        bmp?.let { runCatching { it.recycle() } }
        bmp = null
    }

    fun clear() {
        gen++
        uri = null
        loading = false
        failed = false
        pageNo = 0
        recycleBitmap()
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        val u = uri ?: return
        // 离开窗口时只释放了位图，回到窗口且没有错误状态就自动重新加载
        if (bmp == null && !loading && !failed) startLoad(u)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        // 滑动时被暂时移出窗口：释放位图，但保留 uri 以便重新附着时恢复显示
        val hadBitmap = bmp != null
        gen++
        loading = false
        if (hadBitmap) {
            recycleBitmap()
            failed = false
        }
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!failed) return super.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP) {
            val u = uri
            if (u != null) startLoad(u) else failed = false
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val b = bmp
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f) return
        if (b != null && !b.isRecycled && b.width > 0 && b.height > 0) {
            val s = min(vw / b.width, vh / b.height)
            val dw = b.width * s
            val dh = b.height * s
            val left = (vw - dw) / 2f
            val top = (vh - dh) / 2f
            canvas.drawBitmap(b, null, RectF(left, top, left + dw, top + dh), paint)
            return
        }
        val d = resources.displayMetrics.density
        if (failed) {
            drawPageHint(canvas, width, height, "第 ${pageNo.coerceAtLeast(1)} 页图片无法显示", "文件可能损坏或格式不支持 · 点按重试", d)
        } else if (loading && SystemClock.uptimeMillis() - loadStart >= 250) {
            drawPageHint(canvas, width, height, "加载中…", null, d)
        }
    }
}

class PagerAdapter(
    private val treeUri: String,
    private val pages: List<String>,
    private val bg: () -> Int
) : RecyclerView.Adapter<PagerAdapter.VH>() {

    class VH(val view: PageView) : RecyclerView.ViewHolder(view)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = PageView(parent.context)
        v.layoutParams = RecyclerView.LayoutParams(MP, MP)
        v.setBackgroundColor(bg())
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.view.setBackgroundColor(bg())
        holder.view.load(Pages.uri(treeUri, pages[position]), position + 1)
    }

    override fun onViewRecycled(holder: VH) {
        holder.view.clear()
    }

    override fun getItemCount(): Int = pages.size
}
