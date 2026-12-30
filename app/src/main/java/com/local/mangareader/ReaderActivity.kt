package com.local.mangareader

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.text.TextUtils
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ReaderActivity : ComponentActivity() {

    private var bookId = 0L
    private var book: Book? = null
    private var pages: List<String> = emptyList()
    private var treeUri: String? = null
    private var mode = MODE_HORIZONTAL
    private var rtl = true
    private var currentPage = 0
    private var currentOffset = 0f
    private var prepared = false

    private lateinit var root: FrameLayout
    private var reader: View? = null
    private var indicator: View? = null
    private var toolbar: View? = null
    private var tbTitle: TextView? = null
    private var tbPage: TextView? = null
    private var tbMode: TextView? = null
    private var tbDir: TextView? = null
    private var tbAuto: TextView? = null
    private var seek: SeekBar? = null
    private var speedRow: LinearLayout? = null
    private var speedLbl: TextView? = null
    private var speedSeek: SeekBar? = null
    private var speedVal: TextView? = null
    private var toolTop: LinearLayout? = null
    private var toolBottom: LinearLayout? = null
    private var hideIndicatorJob: Job? = null
    private var persistJob: Job? = null
    private var hideBarJob: Job? = null
    private var hint: TextView? = null
    private var hintJob: Job? = null
    private var lastBack = 0L

    /** 自动阅读：纵向为自动滚动，横向为自动翻页 */
    private var autoOn = false
    private var autoJob: Job? = null
    private var touching = false
    /** 放大查看层：打开时盖住阅读器，暂停自动滚动/翻页 */
    private var zoomLayer: FrameLayout? = null
    private var zoomView: ZoomView? = null
    /** 纵向定位的重试序号：新的定位开始后，旧的补偿重试自动作废 */
    private var settleSeq = 0

    /** 页面管理返回：只有页面集合有变化时才返回 RESULT_OK，需要重载并保持原来那一页 */
    private val pageManager =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            if (res.resultCode == Activity.RESULT_OK) reloadPages()
        }

    private val gestures by lazy {
        GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                handleDoubleTap()
                return true
            }
        })
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        gestures.onTouchEvent(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> touching = true
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> touching = false
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        bookId = intent.getLongExtra("book", 0L)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (app.privacyMode) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        hideSystemBars()

        val pr = PinchRoot(this)
        pr.setBackgroundColor(Color.BLACK)
        pr.pinchEnabled = { prepared && zoomLayer == null }
        pr.onPinch = { ratio, fx, fy -> onPinchZoom(ratio, fx, fy) }
        root = pr
        setContentView(root)
        root.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l > 0 && b - t > 0 && (r - l != or - ol || b - t != ob - ot)) {
                updateIndicator()
            }
        }
        indicator = View(this).apply {
            background = ColorDrawable(C.accent)
            alpha = 0f
        }
        root.addView(indicator, FrameLayout.LayoutParams(0, dp(3), Gravity.BOTTOM))

        // 首次进入时短暂提示操作方式，几秒后自动消失，不拦截触摸
        hint = tv("双击屏幕呼出菜单 · 双指张开可放大 · 返回两次退出阅读", 13f, C.text).apply {
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(9), dp(16), dp(9))
            background = roundBg(0xCC000000.toInt(), 18)
            alpha = 0f
            visibility = View.GONE
        }
        root.addView(hint, FrameLayout.LayoutParams(WC, WC, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(48)
        })

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (zoomLayer != null) {
                    closeZoom()
                    return
                }
                val now = SystemClock.uptimeMillis()
                if (now - lastBack < 2000L) {
                    finish()
                } else {
                    lastBack = now
                    showToolbar()
                    Toast.makeText(this@ReaderActivity, "再按一次返回书库", Toast.LENGTH_SHORT).show()
                }
            }
        })

        lifecycleScope.launch {
            val b = withContext(Dispatchers.IO) { app.db.getBook(bookId) }
            val p = withContext(Dispatchers.IO) { app.db.pagesOf(bookId) }
            if (b == null || p.isEmpty()) {
                finish()
                return@launch
            }
            // 文件夹授权失效（或文件已被移动）时给出明确提示，避免只看到黑屏
            val readable = withContext(Dispatchers.IO) {
                p.take(3).any { readBounds(this@ReaderActivity, Pages.uri(b.treeUri, it)) != null }
            }
            if (!readable) {
                Toast.makeText(this@ReaderActivity, "无法读取这个文件夹里的图片，请回到书库移除后重新导入", Toast.LENGTH_LONG).show()
                finish()
                return@launch
            }
            book = b
            pages = p
            treeUri = b.treeUri
            mode = b.mode
            rtl = b.rtl
            currentPage = b.progressPage.coerceIn(0, p.lastIndex)
            currentOffset = if (mode == MODE_VERTICAL) b.progressOffset.coerceIn(0f, 1f) else 0f
            prepared = true
            buildToolbar()
            updateToolbar()
            openMode(mode, currentPage, currentOffset)
            updatePageLabel()
            updateIndicator()
            showHint()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onStop() {
        super.onStop()
        stopAuto()
        persistJob?.cancel()
        if (prepared) saveNow()
    }

    // ---------- 全屏与手势 ----------

    private fun hideSystemBars() {
        val c = WindowCompat.getInsetsController(window, window.decorView)
        c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        c.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun handleDoubleTap() {
        if (!prepared) return
        if (zoomLayer != null) return
        if (toolbar?.visibility == View.VISIBLE) hideToolbar() else showToolbar()
    }

    // ---------- 阅读器 ----------

    private fun openMode(m: Int, page: Int, offset: Float) {
        reader?.let { root.removeView(it) }
        reader = null
        if (treeUri == null) return
        if (m == MODE_VERTICAL) openVertical(page, offset) else openHorizontal(page)
    }

    private fun openHorizontal(start: Int) {
        val u = treeUri ?: return
        val vp = ViewPager2(this)
        vp.layoutParams = FrameLayout.LayoutParams(MP, MP)
        vp.adapter = PagerAdapter(u, pages)
        vp.offscreenPageLimit = 1
        vp.overScrollMode = View.OVER_SCROLL_NEVER
        vp.layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        vp.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                if (reader === vp && mode == MODE_HORIZONTAL) onProgress(position, 0f)
            }
        })
        reader = vp
        root.addView(vp, 0)
        (vp.getChildAt(0) as? View)?.overScrollMode = View.OVER_SCROLL_NEVER
        vp.setCurrentItem(start.coerceIn(0, pages.lastIndex), false)
    }

    private fun openVertical(start: Int, offset: Float) {
        val u = treeUri ?: return
        val rv = RecyclerView(this)
        rv.layoutParams = FrameLayout.LayoutParams(MP, MP)
        val lm = LinearLayoutManager(this)
        rv.layoutManager = lm
        rv.adapter = StripAdapter(u, pages)
        rv.itemAnimator = null
        rv.setHasFixedSize(false)
        rv.overScrollMode = View.OVER_SCROLL_NEVER
        rv.setItemViewCacheSize(3)
        rv.setBackgroundColor(Color.BLACK)
        rv.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(r: RecyclerView, dx: Int, dy: Int) {
                if (reader === rv) readVerticalProgress(rv)
            }

            override fun onScrollStateChanged(r: RecyclerView, newState: Int) {
                if (reader === rv && newState == RecyclerView.SCROLL_STATE_IDLE) readVerticalProgress(rv)
            }
        })
        reader = rv
        root.addView(rv, 0)
        val p = start.coerceIn(0, pages.lastIndex)
        lm.scrollToPositionWithOffset(p, 0)
        settleVertical(rv, p, offset)
    }

    /**
     * 纵向定位补偿：条漫每页高度要等图片尺寸读出来才知道，刚跳转时后面的页还是估算高度，
     * 高度变化会把目标页顶偏。这里每 60ms 检查一次，目标页没对齐就重新对齐，直到稳定。
     */
    private fun settleVertical(rv: RecyclerView, p: Int, offset: Float = 0f) {
        val seq = ++settleSeq
        var tries = 0
        fun step() {
            if (seq != settleSeq || reader !== rv || mode != MODE_VERTICAL) return
            tries++
            val lm = rv.layoutManager as? LinearLayoutManager ?: return
            val first = lm.findFirstVisibleItemPosition()
            val v = lm.findViewByPosition(p)
            if (v != null && first == p) {
                if (offset > 0.002f && v.height > 0) {
                    if (v.top == 0) {
                        rv.scrollBy(0, (offset * v.height).toInt())
                    } else if (tries < 25) {
                        lm.scrollToPositionWithOffset(p, 0)
                        rv.postDelayed({ step() }, 60)
                        return
                    }
                }
                readVerticalProgress(rv)
                return
            }
            lm.scrollToPositionWithOffset(p, 0)
            if (tries < 25) {
                rv.postDelayed({ step() }, 60)
            } else {
                readVerticalProgress(rv)
            }
        }
        rv.post { step() }
    }

    private fun readVerticalProgress(rv: RecyclerView) {
        if (mode != MODE_VERTICAL) return
        val lm = rv.layoutManager as? LinearLayoutManager ?: return
        val first = lm.findFirstVisibleItemPosition()
        if (first == RecyclerView.NO_POSITION) return
        if (first >= pages.size) {
            onProgress(pages.lastIndex, 1f)
            return
        }
        val v = lm.findViewByPosition(first)
        var frac = 0f
        if (v != null && v.height > 0) {
            frac = ((-v.top).toFloat() / v.height).coerceIn(0f, 1f)
        }
        onProgress(first, frac)
    }

    private fun onProgress(page: Int, offset: Float) {
        if (pages.isEmpty()) return
        currentPage = page.coerceIn(0, pages.lastIndex)
        currentOffset = offset
        updatePageLabel()
        updateIndicator()
        flashIndicator()
        seek?.progress = currentPage
        scheduleSave()
    }

    private fun jumpTo(page: Int) {
        if (pages.isEmpty()) return
        val p = page.coerceIn(0, pages.lastIndex)
        currentPage = p
        currentOffset = 0f
        when (val r = reader) {
            is RecyclerView -> {
                (r.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(p, 0)
                settleVertical(r, p)
            }
            is ViewPager2 -> r.setCurrentItem(p, false)
        }
        updatePageLabel()
        updateIndicator()
        flashIndicator()
        scheduleSave()
    }

    private fun toggleMode() {
        if (pages.isEmpty()) return
        val b = book ?: return
        val target = currentPage
        stopAuto()
        mode = if (mode == MODE_VERTICAL) MODE_HORIZONTAL else MODE_VERTICAL
        currentOffset = 0f
        book = b.copy(mode = mode, modeManual = true)
        app.io.launch { app.db.setMode(bookId, mode) }
        hideToolbar()
        updateToolbar()
        openMode(mode, target, 0f)
        updatePageLabel()
        updateIndicator()
        flashIndicator()
        scheduleSave()
        Toast.makeText(
            this,
            if (mode == MODE_VERTICAL) "已切换为纵向 · 连续滚动" else "已切换为横向 · 整页滑动",
            Toast.LENGTH_SHORT
        ).show()
    }

    // ---------- 快速跳页 ----------

    private fun showJumpDialog() {
        if (pages.isEmpty()) return
        hideBarJob?.cancel()
        val total = pages.size
        val ed = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText((currentPage + 1).toString())
            selectAll()
            textSize = 18f
            setTextColor(C.text)
            setHintTextColor(C.dim)
            maxLines = 1
            background = roundBg(C.surfaceHi, 10, C.line, 1)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(18), dp(24), dp(4))
        }
        box.addView(tv("输入页码（1 ~ $total），当前第 ${currentPage + 1} 页", 13f, C.dim))
        box.addView(ed, lp(MP, WC).apply { topMargin = dp(10) })
        val d = AlertDialog.Builder(this, R.style.AppDialog)
            .setTitle("快速跳页")
            .setView(box)
            .setNegativeButton("取消", null)
            .setPositiveButton("跳转", null)
            .create()
        d.show()
        d.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(C.accent)
        d.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(C.dim)
        d.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            val n = ed.text.toString().trim().toIntOrNull()
            if (n == null || n < 1 || n > total) {
                Toast.makeText(this, "请输入 1 到 $total 之间的页码", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            d.dismiss()
            hideToolbar()
            jumpTo(n - 1)
            Toast.makeText(this, "已跳到第 $n 页", Toast.LENGTH_SHORT).show()
            scheduleHide()
        }
        ed.requestFocus()
        d.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
    }

    // ---------- 页面管理 ----------

    private fun openPageManager() {
        if (pages.isEmpty()) return
        hideToolbar()
        pageManager.launch(
            Intent(this, PagesActivity::class.java)
                .putExtra("book", bookId)
                .putExtra("page", currentPage)
        )
    }

    /** 从页面管理返回后重载页面列表：以当前页的图片为锚点，找出它在新的页码顺序里的位置 */
    private fun reloadPages() {
        if (!prepared) return
        val oldPages = pages
        val oldIndex = currentPage
        val oldOffset = currentOffset
        val anchor = oldPages.getOrNull(oldIndex)
        lifecycleScope.launch {
            val np = withContext(Dispatchers.IO) { app.db.pagesOf(bookId) }
            if (np == oldPages) return@launch
            if (np.isEmpty()) {
                finish()
                return@launch
            }
            if (!prepared) return@launch
            stopAuto()
            pages = np
            val found = if (anchor != null) np.indexOf(anchor) else -1
            if (found >= 0) {
                currentPage = found
                // 当前页还在原位置时保留纵向滚动偏移，页号变了就从页首开始
                if (found != oldIndex) currentOffset = 0f else currentOffset = oldOffset
            } else {
                // 当前页被移除：旧位置现在正好是它的下一页；若已到末尾则停到最后一页
                currentPage = oldIndex.coerceIn(0, np.lastIndex)
                currentOffset = 0f
            }
            withContext(Dispatchers.IO) { app.db.getBook(bookId) }?.let { book = it }
            updateToolbar()
            openMode(mode, currentPage, currentOffset)
            updatePageLabel()
            updateIndicator()
            flashIndicator()
            scheduleSave()
        }
    }

    // ---------- 自动滚动 / 自动翻页 ----------

    /** 工具条/放大层/手指按住时自动阅读暂停（保持状态，恢复后继续） */
    private fun autoPaused(): Boolean =
        touching || toolbar?.visibility == View.VISIBLE || zoomLayer != null

    private fun toggleAuto() {
        if (autoOn) stopAuto() else startAuto()
    }

    private fun startAuto() {
        if (pages.isEmpty()) return
        when (mode) {
            MODE_VERTICAL -> startAutoScroll()
            MODE_HORIZONTAL -> startAutoPage()
        }
    }

    private fun startAutoScroll() {
        if (pages.isEmpty() || mode != MODE_VERTICAL) return
        autoOn = true
        autoJob?.cancel()
        updateAutoUi()
        autoJob = lifecycleScope.launch {
            var last = SystemClock.uptimeMillis()
            var acc = 0f
            while (autoOn) {
                delay(16)
                val now = SystemClock.uptimeMillis()
                val dt = (now - last).coerceIn(0L, 120L) / 1000f
                last = now
                if (mode != MODE_VERTICAL) {
                    autoOn = false
                    updateAutoUi()
                    break
                }
                if (autoPaused()) continue
                val rv = reader as? RecyclerView
                if (rv == null) {
                    autoOn = false
                    updateAutoUi()
                    break
                }
                acc += app.autoScrollSpeed * resources.displayMetrics.density * dt
                val dy = acc.toInt()
                if (dy <= 0) continue
                acc -= dy
                rv.scrollBy(0, dy)
                if (!rv.canScrollVertically(1)) {
                    autoOn = false
                    updateAutoUi()
                    Toast.makeText(this@ReaderActivity, "已滚动到结尾", Toast.LENGTH_SHORT).show()
                    break
                }
            }
        }
    }

    private fun startAutoPage() {
        if (pages.isEmpty() || mode != MODE_HORIZONTAL) return
        autoOn = true
        autoJob?.cancel()
        updateAutoUi()
        autoJob = lifecycleScope.launch {
            var last = SystemClock.uptimeMillis()
            var elapsed = 0L
            while (autoOn) {
                delay(50)
                val now = SystemClock.uptimeMillis()
                val dt = (now - last).coerceIn(0L, 250L)
                last = now
                val vp = reader as? ViewPager2
                if (mode != MODE_HORIZONTAL || vp == null) {
                    autoOn = false
                    updateAutoUi()
                    break
                }
                if (autoPaused()) continue
                elapsed += dt
                if (elapsed < app.autoPageSec * 1000L) continue
                elapsed = 0L
                val cur = vp.currentItem.coerceAtLeast(0)
                if (cur >= pages.lastIndex) {
                    autoOn = false
                    updateAutoUi()
                    Toast.makeText(this@ReaderActivity, "已翻到最后一页", Toast.LENGTH_SHORT).show()
                    break
                }
                // RTL 只影响视觉方向，适配器顺序不变，下一页始终是 current + 1
                vp.setCurrentItem(cur + 1, true)
            }
        }
    }

    private fun stopAuto() {
        autoOn = false
        autoJob?.cancel()
        autoJob = null
        updateAutoUi()
    }

    private fun updateAutoUi() {
        val b = tbAuto ?: return
        val vertical = mode == MODE_VERTICAL
        b.text = when {
            autoOn && vertical -> "暂停滚动"
            autoOn -> "暂停翻页"
            vertical -> "自动滚动"
            else -> "自动翻页"
        }
        b.background = if (autoOn) rippleRoundBg(C.accent, 12, null, 1, 0x33000000)
        else rippleRoundBg(C.surfaceHi, 12, C.line, 1)
        b.setTextColor(if (autoOn) C.onAccent else C.text)
    }

    /** 速度滑条随模式切换：纵向是滚动速度（10~210 dp/秒），横向是翻页间隔（1~30 秒） */
    private fun updateSpeedRow() {
        val s = speedSeek ?: return
        if (mode == MODE_VERTICAL) {
            speedLbl?.text = "滚动速度"
            s.max = 100
            s.progress = ((app.autoScrollSpeed - 10) / 2).coerceIn(0, 100)
            speedVal?.text = app.autoScrollSpeed.toString()
        } else {
            speedLbl?.text = "翻页间隔"
            s.max = 29
            s.progress = (app.autoPageSec - 1).coerceIn(0, 29)
            speedVal?.text = "${app.autoPageSec} 秒"
        }
    }

    // ---------- 放大查看 ----------

    /** 屏幕上的某一点对应哪一页、页内比例（只对纵向滚动有意义；横向返回当前页） */
    private fun pageAt(y: Float): Pair<Int, Float>? {
        if (pages.isEmpty()) return null
        val rv = reader as? RecyclerView
        if (rv == null) return Pair(currentPage, 0.5f)
        val child = rv.findChildViewUnder(rv.width / 2f, y) ?: return Pair(currentPage, 0.5f)
        val pos = rv.getChildAdapterPosition(child)
        if (pos == RecyclerView.NO_POSITION) return Pair(currentPage, 0.5f)
        if (pos >= pages.size) return Pair(pages.lastIndex, 1f)
        val frac = ((y - child.top) / child.height.coerceAtLeast(1)).coerceIn(0f, 1f)
        return Pair(pos, frac)
    }

    private fun onPinchZoom(ratio: Float, fx: Float, fy: Float) {
        if (!prepared || pages.isEmpty() || zoomLayer != null) return
        val info = pageAt(fy) ?: return
        openZoom(info.first, info.second, fx, fy, ratio.coerceIn(1.5f, 3.2f))
    }

    /** 顶栏「放大」：从当前阅读位置正中放大 */
    private fun openZoomAtCenter() {
        if (!prepared || pages.isEmpty() || zoomLayer != null) return
        val cx = root.width / 2f
        val cy = root.height / 2f
        val info = pageAt(cy) ?: return
        openZoom(info.first, info.second, cx, cy, 1f)
    }

    /**
     * 打开放大层。
     * @param page 目标页下标
     * @param fracY 目标定位到该页内容的垂直比例（0 页顶 ~ 1 页底）
     * @param zoom 初始放大倍数（相对默认适配）
     */
    private fun openZoom(page: Int, fracY: Float, fx: Float, fy: Float, zoom: Float) {
        if (zoomLayer != null || pages.isEmpty() || treeUri == null) return
        val idx = page.coerceIn(0, pages.lastIndex)
        val u = Pages.uri(treeUri ?: return, pages[idx])
        hideToolbar()
        hideHint()
        val layer = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(MP, MP)
            setBackgroundColor(Color.BLACK)
            isClickable = true
            // 拦截点击，避免穿透到下面的阅读器
            setOnClickListener { }
        }
        val zv = ZoomView(this).apply {
            layoutParams = FrameLayout.LayoutParams(MP, MP)
            onDismiss = { closeZoom() }
        }
        layer.addView(zv)

        val close = tv("关闭", 13.5f, C.text, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(9), dp(16), dp(9))
            background = rippleRoundBg(0x99000000.toInt(), 18, 0x33FFFFFF, 1, 0x33FFFFFF)
            setOnClickListener { closeZoom() }
        }
        val tip = tv("双指缩放 · 拖动查看 · 双击快速放大", 12f, C.text).apply {
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = roundBg(0x99000000.toInt(), 16)
        }
        layer.addView(close, FrameLayout.LayoutParams(WC, WC, Gravity.TOP or Gravity.END).apply {
            topMargin = dp(18)
            marginEnd = dp(14)
        })
        layer.addView(tip, FrameLayout.LayoutParams(WC, WC, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(40)
        })
        ViewCompat.setOnApplyWindowInsetsListener(layer) { _, insets ->
            val cut = insets.getInsets(WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.systemBars())
            (close.layoutParams as FrameLayout.LayoutParams).apply {
                topMargin = dp(18) + cut.top
                marginEnd = dp(14) + cut.right
            }
            (tip.layoutParams as FrameLayout.LayoutParams).apply {
                bottomMargin = dp(40) + cut.bottom
            }
            insets
        }
        root.addView(layer)
        zoomLayer = layer
        zoomView = zv
        // 横向整页：由 ZoomView 按「整页居中适配」的版式反推焦点下的内容；纵向条漫：已知页内比例
        if (mode == MODE_HORIZONTAL) {
            zv.open(u, fx, fy, zoom, -1f, -1f)
        } else {
            zv.open(u, fx, fy, zoom, fx / root.width.coerceAtLeast(1), fracY)
        }
        layer.postDelayed({
            if (zoomLayer === layer) tip.animate().alpha(0f).setDuration(300).start()
        }, 3200)
    }

    private fun closeZoom() {
        val zv = zoomView ?: return
        zoomLayer?.let { root.removeView(it) }
        zoomLayer = null
        zoomView = null
        zv.release()
    }

    private fun toggleDir() {
        val b = book ?: return
        stopAuto()
        rtl = !rtl
        book = b.copy(rtl = rtl)
        app.io.launch { app.db.setRtl(bookId, rtl) }
        updateToolbar()
        if (mode == MODE_HORIZONTAL) {
            openMode(MODE_HORIZONTAL, currentPage, 0f)
        }
        scheduleHide()
        Toast.makeText(this, if (rtl) "翻页方向：从右往左" else "翻页方向：从左往右", Toast.LENGTH_SHORT).show()
    }

    // ---------- 进度与持久化 ----------

    private fun scheduleSave() {
        // 滚动时这个方法每帧都会调用，正在等待保存就不再重复起协程（保存时会读最新进度）
        if (persistJob?.isActive == true) return
        persistJob = lifecycleScope.launch {
            delay(600)
            saveNow()
        }
    }

    private fun saveNow() {
        if (pages.isEmpty()) return
        val p = currentPage
        val o = if (mode == MODE_VERTICAL) currentOffset else 0f
        app.io.launch { app.db.updateProgress(bookId, p, o) }
    }

    private fun updatePageLabel() {
        tbPage?.text = "${currentPage + 1} / ${pages.size}"
    }

    private fun updateIndicator() {
        val ind = indicator ?: return
        val w = root.width
        if (w <= 0 || pages.isEmpty()) return
        val frac = if (mode == MODE_VERTICAL) (currentPage + currentOffset) / pages.size else (currentPage + 1f) / pages.size
        val width = (w * frac.coerceIn(0f, 1f)).toInt().coerceAtLeast(dp(8))
        val p = ind.layoutParams
        if (p.width != width) {
            p.width = width
            ind.layoutParams = p
        }
    }

    private fun flashIndicator() {
        val ind = indicator ?: return
        ind.animate().cancel()
        ind.alpha = 1f
        hideIndicatorJob?.cancel()
        hideIndicatorJob = lifecycleScope.launch {
            delay(900)
            ind.animate().alpha(0f).setDuration(240).start()
        }
    }

    // ---------- 工具条 ----------

    private fun buildToolbar() {
        if (toolbar != null) return
        val scrim = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(MP, MP)
            setBackgroundColor(0xD9000000.toInt())
            isClickable = true
            visibility = View.GONE
            setOnClickListener { hideToolbar() }
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scrim.addView(col, FrameLayout.LayoutParams(MP, MP))

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(22), dp(24), dp(22), 0)
        }
        toolTop = top
        tbTitle = tv("", 15f, C.text, true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        top.addView(tbTitle, lp(0, WC, 1f))
        tbPage = tv("", 13f, C.accent, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = rippleRoundBg(0x26F2B450, 14, null, 1, 0x40F2B450)
            setOnClickListener { showJumpDialog() }
        }
        top.addView(tbPage)
        top.addView(toolButton("放大") { openZoomAtCenter() }, lp(WC, dp(38)).apply { marginStart = dp(6) })
        top.addView(toolButton("管理") { openPageManager() }, lp(WC, dp(38)).apply { marginStart = dp(6) })
        top.addView(toolButton("退出", accent = true) { finish() }, lp(WC, dp(38)).apply { marginStart = dp(6) })
        col.addView(top, lp(MP, WC))
        col.addView(View(this), lp(MP, 0, 1f))

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, dp(14), dp(34))
        }
        toolBottom = bottom
        val sb = SeekBar(this).apply {
            max = (pages.size - 1).coerceAtLeast(0)
            splitTrack = false
            progressTintList = ColorStateList.valueOf(C.accent)
            thumbTintList = ColorStateList.valueOf(C.accent)
            progressBackgroundTintList = ColorStateList.valueOf(0x40FFFFFF)
        }
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, value: Int, fromUser: Boolean) {
                if (!fromUser) return
                tbPage?.text = "${value + 1} / ${pages.size}"
                currentPage = value.coerceIn(0, pages.lastIndex)
                updateIndicator()
            }

            override fun onStartTrackingTouch(s: SeekBar) {
                hideBarJob?.cancel()
            }

            override fun onStopTrackingTouch(s: SeekBar) {
                jumpTo(s.progress)
                scheduleHide()
            }
        })
        seek = sb
        bottom.addView(sb, lp(MP, WC))

        // 自动滚动速度 / 自动翻页间隔（文案与范围随模式切换）
        val srow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(4))
        }
        val lbl = tv("滚动速度", 12f, C.dim)
        speedLbl = lbl
        srow.addView(lbl)
        val ss = SeekBar(this).apply {
            splitTrack = false
            progressTintList = ColorStateList.valueOf(C.accent)
            thumbTintList = ColorStateList.valueOf(C.accent)
            progressBackgroundTintList = ColorStateList.valueOf(0x40FFFFFF)
        }
        val sv = tv("", 12f, C.text, true).apply {
            gravity = Gravity.END
            width = dp(44)
        }
        ss.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, value: Int, fromUser: Boolean) {
                if (!fromUser) return
                if (mode == MODE_VERTICAL) {
                    val speed = 10 + value * 2
                    app.autoScrollSpeed = speed
                    sv.text = speed.toString()
                } else {
                    val sec = value + 1
                    app.autoPageSec = sec
                    sv.text = "$sec 秒"
                }
            }

            override fun onStartTrackingTouch(s: SeekBar) {
                hideBarJob?.cancel()
            }

            override fun onStopTrackingTouch(s: SeekBar) {
                scheduleHide()
            }
        })
        srow.addView(ss, lp(0, WC, 1f))
        srow.addView(sv)
        speedRow = srow
        speedSeek = ss
        speedVal = sv
        bottom.addView(srow, lp(MP, WC))

        val btns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
        }
        val bBack = toolButton("返回书库", accent = true, padH = 4) { finish() }
        val bJump = toolButton("跳页", padH = 4) { showJumpDialog() }
        val bAuto = toolButton("自动滚动", padH = 4) { toggleAuto() }
        val bMode = toolButton("", padH = 4) { toggleMode() }
        val bDir = toolButton("", padH = 4) { toggleDir() }
        tbMode = bMode
        tbDir = bDir
        tbAuto = bAuto
        // 等宽排列，横向模式下 5 个按钮也不会挤到出屏或换行
        btns.addView(bBack, lp(0, dp(46), 1f))
        btns.addView(bJump, lp(0, dp(46), 1f).apply { marginStart = dp(6) })
        btns.addView(bAuto, lp(0, dp(46), 1f).apply { marginStart = dp(6) })
        btns.addView(bMode, lp(0, dp(46), 1f).apply { marginStart = dp(6) })
        btns.addView(bDir, lp(0, dp(46), 1f).apply { marginStart = dp(6) })
        bottom.addView(btns, lp(MP, WC))
        col.addView(bottom, lp(MP, WC))

        root.addView(scrim)
        toolbar = scrim
        ViewCompat.setOnApplyWindowInsetsListener(scrim) { _, insets ->
            val cut = insets.getInsets(WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.systemBars())
            top.setPadding(dp(22), dp(24) + cut.top, dp(22), 0)
            bottom.setPadding(dp(14), 0, dp(14), dp(34) + cut.bottom)
            insets
        }
    }

    private fun toolButton(text: String, accent: Boolean = false, padH: Int = 12, onClick: () -> Unit): TextView {
        return tv(text, 13f, if (accent) C.onAccent else C.text, true).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            setPadding(dp(padH), 0, dp(padH), 0)
            background = if (accent) rippleRoundBg(C.accent, 12, null, 1, 0x33000000)
            else rippleRoundBg(C.surfaceHi, 12, C.line, 1)
            setOnClickListener { onClick() }
        }
    }

    private fun updateToolbar() {
        tbTitle?.text = book?.title ?: ""
        updatePageLabel()
        val vertical = mode == MODE_VERTICAL
        tbMode?.text = if (vertical) "切为横向" else "切为纵向"
        tbDir?.text = if (rtl) "从右往左" else "从左往右"
        tbDir?.visibility = if (vertical) View.GONE else View.VISIBLE
        tbAuto?.visibility = View.VISIBLE
        speedRow?.visibility = View.VISIBLE
        updateAutoUi()
        updateSpeedRow()
        seek?.max = (pages.size - 1).coerceAtLeast(0)
        seek?.progress = currentPage
    }

    private fun showHint() {
        val h = hint ?: return
        hintJob?.cancel()
        h.animate().cancel()
        h.visibility = View.VISIBLE
        h.alpha = 0f
        h.animate().alpha(1f).setDuration(180).start()
        hintJob = lifecycleScope.launch {
            delay(3200)
            hideHint()
        }
    }

    private fun hideHint() {
        val h = hint ?: return
        if (h.visibility != View.VISIBLE) return
        h.animate().cancel()
        h.animate().alpha(0f).setDuration(300).withEndAction { h.visibility = View.GONE }.start()
    }

    private fun showToolbar() {
        val t = toolbar ?: return
        hideHint()
        updateToolbar()
        hideBarJob?.cancel()
        t.animate().cancel()
        t.alpha = 0f
        t.visibility = View.VISIBLE
        t.animate().alpha(1f).setDuration(120).start()
        scheduleHide()
    }

    private fun hideToolbar() {
        hideBarJob?.cancel()
        val t = toolbar ?: return
        if (t.visibility != View.VISIBLE) return
        t.animate().cancel()
        t.animate().alpha(0f).setDuration(110).withEndAction {
            t.visibility = View.GONE
        }.start()
    }

    private fun scheduleHide() {
        hideBarJob?.cancel()
        hideBarJob = lifecycleScope.launch {
            delay(5000)
            hideToolbar()
        }
    }
}
