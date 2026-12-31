package com.local.mangareader

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.text.TextUtils
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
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
import kotlin.math.abs

class ReaderActivity : ComponentActivity() {

    private var bookId = 0L
    private var book: Book? = null
    private var pages: List<String> = emptyList()
    private var treeUri: String? = null
    private var mode = MODE_HORIZONTAL
    private var rtl = true
    private var currentPage = 0
    private var currentOffset = 0f
    /** 本次打开是否已经提示过「已读完」，避免重复弹出 */
    private var finishedNotified = false
    private var prepared = false
    /** 当前阅读背景色（由阅读设置里的「背景色」决定） */
    private var backdrop = Color.BLACK
    /** 本书已加书签的页码（从 0 开始） */
    private var bookmarks: List<Int> = emptyList()

    private lateinit var root: FrameLayout
    private var reader: View? = null
    private var indicator: View? = null
    private var toolbar: View? = null
    private var tbTitle: TextView? = null
    private var tbPage: TextView? = null
    private var tbAuto: TextView? = null
    private var tbAutoIcon: ImageView? = null
    private var btnAuto: LinearLayout? = null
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

            /** 可选的分区点击：左 1/3 上一页、右 1/3 下一页、中间显隐菜单；默认关闭，避免误触 */
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (!prepared || zoomLayer != null || !app.tapZones) return false
                // 工具条可见时交给它自己的遮罩处理（点空白处收起），不翻页
                if (toolbar?.visibility == View.VISIBLE) return false
                val w = root.width
                if (w <= 0) return false
                when {
                    e.x < w / 3f -> stepPage(-1)
                    e.x > w * 2f / 3f -> stepPage(1)
                    else -> showToolbar()
                }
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

    /** 音量键翻页（可选，默认关闭）：音量上键上一页、下键下一页；纵向时滚动一屏。工具条/放大层打开时不响应 */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (app.volumePaging && prepared && zoomLayer == null && toolbar?.visibility != View.VISIBLE &&
            (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN)
        ) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                stepPage(if (code == KeyEvent.KEYCODE_VOLUME_DOWN) 1 else -1)
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        bookId = intent.getLongExtra("book", 0L)
        backdrop = ReaderBackdrop.colorOf(app.readerBg)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (app.privacyMode) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        applyReaderBrightness()
        applyReaderOrientation()
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        hideSystemBars()

        val pr = PinchRoot(this)
        pr.setBackgroundColor(backdrop)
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
        hint = tv(hintText(), 13f, C.text).apply {
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(9), dp(16), dp(9))
            background = roundBg(0xE61B1E25.toInt(), 18, C.line, 1)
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
                    // 用片内提示代替系统 Toast，不会压住底部按钮
                    showHint("再按一次返回书库", aboveBar = true)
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
            bookmarks = withContext(Dispatchers.IO) { app.db.bookmarks(bookId) }.filter { it in p.indices }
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
            // 从「最近」页的书签汇总点进来：直接打开到指定页
            val jumpPage = intent.getIntExtra("page", -1)
            if (jumpPage in p.indices) {
                currentPage = jumpPage
                currentOffset = 0f
            }
            // 打开时已经在最后一页（已读完的书）：不弹「已读完」提示，只有本次翻到结尾才提示
            finishedNotified = mode == MODE_HORIZONTAL && currentPage >= p.lastIndex
            prepared = true
            buildToolbar()
            updateToolbar()
            openMode(mode, currentPage, currentOffset)
            updatePageLabel()
            updateIndicator()
            showHint(hintText())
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

    private fun hintText(): String =
        if (app.tapZones) "点击两侧翻页，中间呼出菜单 · 双指放大 · 返回两次退出阅读"
        else "双击屏幕呼出菜单 · 双指张开可放大 · 返回两次退出阅读"

    // ---------- 阅读设置：亮度 / 方向 / 背景色 / 翻页效果 ----------

    /** 只调整阅读器窗口的亮度（不影响系统亮度，退出即恢复） */
    private fun applyReaderBrightness() {
        val v = app.readerBrightness
        window.attributes = window.attributes.apply {
            screenBrightness = if (v <= 0) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            else (v / 100f).coerceIn(0.01f, 1f)
        }
    }

    private fun applyReaderOrientation() {
        requestedOrientation = when (app.readerLock) {
            1 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            2 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    /** 立即把当前背景色应用到根容器、当前阅读视图与已绑定的页面 */
    private fun applyReaderBackdrop() {
        backdrop = ReaderBackdrop.colorOf(app.readerBg)
        root.setBackgroundColor(backdrop)
        when (val r = reader) {
            is ViewPager2 -> {
                r.setBackgroundColor(backdrop)
                (r.getChildAt(0) as? View)?.setBackgroundColor(backdrop)
                r.adapter?.notifyDataSetChanged()
            }
            is RecyclerView -> {
                r.setBackgroundColor(backdrop)
                r.adapter?.notifyDataSetChanged()
            }
        }
        zoomLayer?.setBackgroundColor(backdrop)
        zoomView?.setBackgroundColor(backdrop)
    }

    /** 横向整页翻页效果：滑动（默认）或滑动叠加淡入淡出 */
    private fun applyPageTransformer(vp: ViewPager2) {
        if (!app.readerPageFade) {
            vp.setPageTransformer(null)
            return
        }
        vp.setPageTransformer { page, position ->
            val p = abs(position).coerceIn(0f, 1f)
            page.alpha = 1f - p * 0.85f
        }
    }

    /** 分区点击翻页：横向翻一页（带动画），纵向滚动一屏 */
    private fun stepPage(delta: Int) {
        if (!prepared || pages.isEmpty()) return
        when (val r = reader) {
            is ViewPager2 -> {
                val target = (currentPage + delta).coerceIn(0, pages.lastIndex)
                if (target != currentPage) r.setCurrentItem(target, true)
            }
            is RecyclerView -> r.smoothScrollBy(0, delta * r.height)
        }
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
        vp.setBackgroundColor(backdrop)
        vp.adapter = PagerAdapter(u, pages) { backdrop }
        vp.offscreenPageLimit = 1
        vp.overScrollMode = View.OVER_SCROLL_NEVER
        vp.layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        applyPageTransformer(vp)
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
        rv.adapter = StripAdapter(u, pages) { backdrop }
        rv.itemAnimator = null
        rv.setHasFixedSize(false)
        rv.overScrollMode = View.OVER_SCROLL_NEVER
        rv.setItemViewCacheSize(3)
        rv.setBackgroundColor(backdrop)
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
        // 已经滚到不能再往下滚：末尾页可能比屏幕矮，或最后一页很长只露出上半截，
        // 单看「首个可见页 + 页内比例」判断不出读完，这里直接记为最后一页、读完
        if (!rv.canScrollVertically(1)) {
            val top = lm.findViewByPosition(first)?.top ?: 0
            if (first > 0 || top < -1) {
                onProgress(pages.lastIndex, 1f)
                return
            }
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
        // 横向翻到最后一页：轻提示一次「已读完」（纵向滚到底时页面末尾本身已有「已读完」尾注）
        val atEnd = mode == MODE_HORIZONTAL && currentPage == pages.lastIndex
        if (atEnd && !finishedNotified) {
            finishedNotified = true
            showHint("已读完 · 共 ${pages.size} 页")
        }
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
        showHint(if (mode == MODE_VERTICAL) "已切换为纵向 · 连续滚动" else "已切换为横向 · 整页滑动")
    }

    // ---------- 快速跳页 / 书签 ----------

    /** 重新读取本书书签（页面管理后页码可能变化，越界的丢掉） */
    private fun refreshBookmarks(then: (() -> Unit)? = null) {
        if (pages.isEmpty()) return
        lifecycleScope.launch {
            val bm = withContext(Dispatchers.IO) { app.db.bookmarks(bookId) }
            bookmarks = bm.filter { it in pages.indices }
            updatePageLabel()
            then?.invoke()
        }
    }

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

        // 书签区：当前页加/移除书签，下面是已标书签的页码列表（点行跳转，点「移除」删除）
        val markHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(16), 0, 0)
        }
        val markTitle = tv("", 14.5f, C.text, true)
        markHead.addView(markTitle, lp(0, WC, 1f))
        val markBtn = tv("", 13f, C.accent, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = rippleRoundBg(0x26F2B450, 13, C.accent, 1, 0x40F2B450)
        }
        markHead.addView(markBtn, lp(WC, WC))
        box.addView(markHead, lp(MP, WC))
        val marks = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val marksScroll = ScrollView(this).apply {
            addView(marks)
            visibility = View.GONE
        }
        box.addView(marksScroll, lp(MP, WC).apply { topMargin = dp(8) })
        val emptyMark = tv("还没有书签。翻到想记住的页，点右上角「本页加书签」，之后从这里可以直接跳回。", 12.5f, C.dim).apply {
            setLineSpacing(0f, 1.35f)
            setPadding(0, dp(8), 0, 0)
        }
        box.addView(emptyMark, lp(MP, WC))

        var dialog: AlertDialog? = null
        fun jumpToPage(page: Int) {
            dialog?.dismiss()
            hideToolbar()
            jumpTo(page)
            showHint("已跳到第 ${page + 1} 页")
            scheduleHide()
        }
        fun rebuildMarks() {
            val here = currentPage in bookmarks
            markTitle.text = "书签 ${bookmarks.size} 个"
            markBtn.text = if (here) "移除第 ${currentPage + 1} 页书签" else "本页加书签"
            markBtn.setOnClickListener {
                val page = currentPage
                val was = page in bookmarks
                // 先更新界面再落库，点击立刻有反馈
                bookmarks = if (was) bookmarks - page else (bookmarks + page).sorted()
                rebuildMarks()
                updatePageLabel()
                lifecycleScope.launch {
                    val added = withContext(Dispatchers.IO) { app.db.toggleBookmark(bookId, page) }
                    val fresh = withContext(Dispatchers.IO) { app.db.bookmarks(bookId) }
                    bookmarks = fresh.filter { it in pages.indices }
                    updatePageLabel()
                    if (dialog?.isShowing == true) rebuildMarks()
                    Toast.makeText(
                        this@ReaderActivity,
                        if (added) "已为第 ${page + 1} 页加书签" else "已移除第 ${page + 1} 页书签",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            marks.removeAllViews()
            marksScroll.visibility = if (bookmarks.isEmpty()) View.GONE else View.VISIBLE
            emptyMark.visibility = if (bookmarks.isEmpty()) View.VISIBLE else View.GONE
            marksScroll.layoutParams = lp(MP, (dp(46) * bookmarks.size).coerceAtMost(dp(170))).apply { topMargin = dp(8) }
            for (p in bookmarks) {
                val row = LinearLayout(this@ReaderActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10), 0, dp(6), 0)
                    background = rippleRoundBg(C.surfaceHi, 11, null, 1, 0x1FFFFFFF)
                    setOnClickListener { jumpToPage(p) }
                }
                row.addView(tv("第 ${p + 1} 页", 14.5f, C.text, true), lp(0, WC, 1f))
                row.addView(tv("移除", 12.5f, C.danger, true).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(12), dp(6), dp(12), dp(6))
                    background = rippleRoundBg(0x00000000, 9, C.accent, 1, 0x26FFFFFF)
                    setOnClickListener {
                        bookmarks = bookmarks - p
                        rebuildMarks()
                        updatePageLabel()
                        lifecycleScope.launch {
                            withContext(Dispatchers.IO) { app.db.removeBookmark(bookId, p) }
                            refreshBookmarks { if (dialog?.isShowing == true) rebuildMarks() }
                            Toast.makeText(this@ReaderActivity, "已移除第 ${p + 1} 页书签", Toast.LENGTH_SHORT).show()
                        }
                    }
                }, lp(WC, dp(34)))
                marks.addView(row, lp(MP, dp(42)).apply { bottomMargin = dp(4) })
            }
        }

        val dlg = AlertDialog.Builder(this, R.style.AppDialog)
            .setTitle("跳页 / 书签")
            .setView(box)
            .setNegativeButton("取消", null)
            .setPositiveButton("跳转", null)
            .create()
        dialog = dlg
        rebuildMarks()
        dlg.show()
        dlg.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(C.accent)
        dlg.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(C.dim)
        dlg.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            val n = ed.text.toString().trim().toIntOrNull()
            if (n == null || n < 1 || n > total) {
                Toast.makeText(this, "请输入 1 到 $total 之间的页码", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            jumpToPage(n - 1)
        }
        // 不自动弹键盘：书签列表要能一眼看到；点输入框再输入页码
        dlg.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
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
            bookmarks = withContext(Dispatchers.IO) { app.db.bookmarks(bookId) }.filter { it in np.indices }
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
                    showHint("已滚动到结尾")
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
                    showHint("已翻到最后一页")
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
        val label = tbAuto ?: return
        val on = autoOn
        label.text = if (on) "暂停" else "自动"
        label.setTextColor(if (on) C.onAccent else C.text)
        tbAutoIcon?.setImageResource(if (on) R.drawable.ic_pause else R.drawable.ic_play)
        tbAutoIcon?.imageTintList = ColorStateList.valueOf(if (on) C.onAccent else C.text)
        btnAuto?.background = if (on) rippleRoundBg(C.accent, 14, null, 1, 0x33000000)
        else rippleRoundBg(C.surface, 14, C.line, 1, 0x1FFFFFFF)
        // 速度滑条只在开启自动阅读后出现，平时不占位，底栏按钮不会被顶上去
        speedRow?.visibility = if (on) View.VISIBLE else View.GONE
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
            setBackgroundColor(backdrop)
            isClickable = true
            // 拦截点击，避免穿透到下面的阅读器
            setOnClickListener { }
        }
        val zv = ZoomView(this).apply {
            layoutParams = FrameLayout.LayoutParams(MP, MP)
            setBackgroundColor(backdrop)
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
        showHint(if (rtl) "翻页方向：从右往左" else "翻页方向：从左往右", aboveBar = true)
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
        val star = if (currentPage in bookmarks) " ★" else ""
        tbPage?.text = "${currentPage + 1} / ${pages.size}$star"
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

    // ---------- 阅读设置面板 ----------

    private fun showReaderSettings() {
        hideBarJob?.cancel()
        val d = Dialog(this, R.style.AppBottomSheet)
        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(0xFF1B1E25.toInt())
                cornerRadii = floatArrayOf(dpF(24), dpF(24), dpF(24), dpF(24), 0f, 0f, 0f, 0f)
            }
            setPadding(dp(20), dp(10), dp(20), dp(16))
        }
        sheet.addView(View(this).apply { background = roundBg(0xFF3A3F4A.toInt(), 2) }, lp(dp(38), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        })
        sheet.addView(tv("阅读设置", 18f, C.text, true).apply { setPadding(0, dp(14), 0, 0) })

        // 亮度：只调整阅读器窗口，退出阅读自动恢复系统亮度
        val brightVal = tv("", 12.5f, C.accent, true)
        val brightHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(16), 0, 0)
        }
        brightHead.addView(tv("亮度", 14.5f, C.text, true), lp(0, WC, 1f))
        brightHead.addView(brightVal)
        sheet.addView(brightHead, lp(MP, WC))
        val bSeek = SeekBar(this).apply {
            max = 100
            progress = app.readerBrightness
            splitTrack = false
            progressTintList = ColorStateList.valueOf(C.accent)
            thumbTintList = ColorStateList.valueOf(C.accent)
            progressBackgroundTintList = ColorStateList.valueOf(0x40FFFFFF)
        }
        fun paintBright() {
            val v = app.readerBrightness
            brightVal.text = if (v <= 0) "跟随系统" else "$v%"
        }
        bSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, value: Int, fromUser: Boolean) {
                if (!fromUser) return
                app.readerBrightness = value
                paintBright()
                applyReaderBrightness()
            }

            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })
        paintBright()
        sheet.addView(bSeek, lp(MP, WC))

        fun sectionLabel(text: String): TextView = tv(text, 12.5f, C.dim, true).apply {
            setPadding(dp(2), dp(16), 0, dp(8))
        }

        // 分段选择条：统一外观，选中项用强调色填充
        fun segBox(names: Array<String>, current: Int, onPick: (Int) -> Unit): LinearLayout {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                background = roundBg(C.surfaceHi, 12)
                setPadding(dp(3), dp(3), dp(3), dp(3))
            }
            var cur = current
            val btns = ArrayList<TextView>()
            fun paint() {
                btns.forEachIndexed { i, t ->
                    t.background = if (i == cur) roundBg(C.accent, 9) else null
                    t.setTextColor(if (i == cur) C.onAccent else C.dim)
                }
            }
            names.forEachIndexed { i, name ->
                val b = tv(name, 13.5f, C.dim, true).apply {
                    gravity = Gravity.CENTER
                    setOnClickListener {
                        cur = i
                        paint()
                        onPick(i)
                    }
                }
                btns.add(b)
                box.addView(b, lp(0, dp(40), 1f))
            }
            paint()
            return box
        }

        // 背景色
        sheet.addView(sectionLabel("背景色"), lp(MP, WC))
        sheet.addView(segBox(ReaderBackdrop.names, app.readerBg) { i ->
            app.readerBg = i
            applyReaderBackdrop()
        }, lp(MP, WC))

        // 屏幕方向
        sheet.addView(sectionLabel("屏幕方向"), lp(MP, WC))
        sheet.addView(segBox(arrayOf("自动", "竖屏", "横屏"), app.readerLock) { i ->
            app.readerLock = i
            applyReaderOrientation()
        }, lp(MP, WC))

        // 翻页效果（横向整页）
        sheet.addView(sectionLabel("翻页效果（仅横向整页）"), lp(MP, WC))
        sheet.addView(segBox(arrayOf("滑动", "淡入"), if (app.readerPageFade) 1 else 0) { i ->
            app.readerPageFade = i == 1
            (reader as? ViewPager2)?.let { applyPageTransformer(it) }
        }, lp(MP, WC))

        // 点击分区翻页
        val tapRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(18), 0, dp(4))
        }
        val tapTexts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        tapTexts.addView(tv("点击分区翻页", 14.5f, C.text, true))
        tapTexts.addView(
            tv("左 1/3 上一页、右 1/3 下一页、中间呼出菜单。关闭时仍是双击呼出菜单。", 12f, C.dim).apply {
                setLineSpacing(0f, 1.35f)
                setPadding(0, dp(6), dp(12), 0)
            }
        )
        tapRow.addView(tapTexts, lp(0, WC, 1f))
        val tapSw = PillSwitch(this).apply {
            setChecked(app.tapZones, false)
            onCheckedChange = { v -> app.tapZones = v }
        }
        tapRow.addView(tapSw, lp(dp(48), dp(28)).apply { marginStart = dp(8) })
        sheet.addView(tapRow, lp(MP, WC))

        // 音量键翻页（默认关闭）
        val volRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(14), 0, dp(4))
        }
        val volTexts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        volTexts.addView(tv("音量键翻页", 14.5f, C.text, true))
        volTexts.addView(
            tv("音量上键上一页、下键下一页；纵向时滚动一屏。工具条或放大层打开时不响应。", 12f, C.dim).apply {
                setLineSpacing(0f, 1.35f)
                setPadding(0, dp(6), dp(12), 0)
            }
        )
        volRow.addView(volTexts, lp(0, WC, 1f))
        val volSw = PillSwitch(this).apply {
            setChecked(app.volumePaging, false)
            onCheckedChange = { v -> app.volumePaging = v }
        }
        volRow.addView(volSw, lp(dp(48), dp(28)).apply { marginStart = dp(8) })
        sheet.addView(volRow, lp(MP, WC))

        ViewCompat.setOnApplyWindowInsetsListener(sheet) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(dp(20), dp(10), dp(20), dp(16) + bars.bottom)
            insets
        }
        // 横屏或小屏时内容可能高于屏幕，放进滚动容器里保证最下面的开关也能滑到
        val scroll = ScrollView(this).apply { addView(sheet) }
        d.setContentView(scroll)
        d.setOnDismissListener { scheduleHide() }
        d.show()
        // 阅读器本身是全屏沉浸的，设置面板窗口也铺到屏幕底并隐藏系统栏，避免底部留出一条黑带
        d.window?.let { w ->
            WindowCompat.setDecorFitsSystemWindows(w, false)
            val ctrl = WindowCompat.getInsetsController(w, w.decorView)
            ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            ctrl.hide(WindowInsetsCompat.Type.systemBars())
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
            w.setGravity(Gravity.BOTTOM)
        }
    }

    // ---------- 更多操作（底部弹层） ----------

    /** 底栏「更多」：切换方向 / 翻页方向 / 放大查看 / 页面管理 / 退出阅读 */
    private fun showMoreSheet() {
        if (pages.isEmpty()) return
        hideBarJob?.cancel()
        val d = Dialog(this, R.style.AppBottomSheet)
        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(0xFF1B1E25.toInt())
                cornerRadii = floatArrayOf(dpF(24), dpF(24), dpF(24), dpF(24), 0f, 0f, 0f, 0f)
            }
            setPadding(dp(20), dp(10), dp(20), dp(10))
        }
        sheet.addView(View(this).apply { background = roundBg(0xFF3A3F4A.toInt(), 2) }, lp(dp(38), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        })
        sheet.addView(tv("更多", 18f, C.text, true).apply { setPadding(0, dp(14), 0, dp(6)) })

        fun row(icon: Int, title: String, sub: String, color: Int, onClick: () -> Unit): LinearLayout =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(12), dp(8), dp(12))
                background = rippleRoundBg(0x00000000, 14, null, 1, 0x1FFFFFFF)
                setOnClickListener { onClick() }
                addView(ImageView(context).apply {
                    setImageResource(icon)
                    imageTintList = ColorStateList.valueOf(if (color == C.danger) C.danger else C.accent)
                }, lp(dp(22), dp(22)))
                val texts = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
                texts.addView(tv(title, 15f, color, true))
                if (sub.isNotEmpty()) texts.addView(tv(sub, 12f, C.dim).apply { setPadding(0, dp(4), 0, 0) })
                addView(texts, lp(0, WC, 1f).apply { marginStart = dp(14) })
            }

        val vertical = mode == MODE_VERTICAL
        sheet.addView(row(
            R.drawable.ic_swap,
            if (vertical) "切为横向 · 整页滑动" else "切为纵向 · 连续滚动",
            if (vertical) "左右整页翻阅，适合单页漫画" else "上下连续滚动，适合条漫",
            C.text
        ) {
            d.dismiss()
            toggleMode()
        }, lp(MP, WC))
        if (!vertical) {
            sheet.addView(row(
                R.drawable.ic_swap,
                if (rtl) "翻页方向：从右往左" else "翻页方向：从左往右",
                "点一下切换横向翻页方向",
                C.text
            ) {
                d.dismiss()
                toggleDir()
            }, lp(MP, WC))
        }
        sheet.addView(row(R.drawable.ic_zoom_in, "放大查看", "从当前页正中打开，可双指缩放与拖动", C.text) {
            d.dismiss()
            openZoomAtCenter()
        }, lp(MP, WC))
        sheet.addView(row(R.drawable.ic_pages, "页面管理", "把不想看的页面从本书移除，随时可以恢复", C.text) {
            d.dismiss()
            openPageManager()
        }, lp(MP, WC))
        sheet.addView(row(R.drawable.ic_exit, "退出阅读", "", C.danger) {
            d.dismiss()
            finish()
        }, lp(MP, WC))

        ViewCompat.setOnApplyWindowInsetsListener(sheet) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(dp(20), dp(10), dp(20), dp(10) + bars.bottom)
            insets
        }
        d.setContentView(sheet)
        d.setOnDismissListener { scheduleHide() }
        d.show()
        d.window?.let { w ->
            WindowCompat.setDecorFitsSystemWindows(w, false)
            val ctrl = WindowCompat.getInsetsController(w, w.decorView)
            ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            ctrl.hide(WindowInsetsCompat.Type.systemBars())
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
            w.setGravity(Gravity.BOTTOM)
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

        // 顶栏：退出按钮 + 书名 + 页码胶囊（点页码打开跳页 / 书签）
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(20), dp(16), 0)
        }
        toolTop = top
        val closeBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_close)
            imageTintList = ColorStateList.valueOf(C.text)
            setPadding(dp(9), dp(9), dp(9), dp(9))
            background = rippleRoundBg(C.surfaceHi, 19, C.line, 1, 0x1FFFFFFF)
            contentDescription = "退出阅读"
            clipToOutline = true
            setOnClickListener { finish() }
        }
        top.addView(closeBtn, lp(dp(38), dp(38)))
        tbTitle = tv("", 15f, C.text, true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(12), 0, dp(8), 0)
        }
        top.addView(tbTitle, lp(0, WC, 1f))
        tbPage = tv("", 13f, C.accent, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = rippleRoundBg(0x26F2B450, 14, null, 1, 0x40F2B450)
            setOnClickListener { showJumpDialog() }
        }
        top.addView(tbPage)
        col.addView(top, lp(MP, WC))
        col.addView(View(this), lp(MP, 0, 1f))

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(12), dp(22))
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

        // 自动滚动速度 / 自动翻页间隔：做成底栏上方的小浮片，只有开启自动阅读后才显示，不显示时不占位
        val srow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundBg(C.surface, 18, C.line, 1)
            setPadding(dp(12), dp(2), dp(12), dp(2))
            visibility = View.GONE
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
        bottom.addView(srow, lp(MP, WC).apply { bottomMargin = dp(6) })

        // 底栏四个「图标 + 文字」主操作：跳页 / 显示 / 自动 / 更多
        val btns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
        }
        val bJump = toolIconButton(R.drawable.ic_list_menu, "跳页", "跳页与书签") { showJumpDialog() }
        val bDisplay = toolIconButton(R.drawable.ic_tune, "显示", "阅读设置") { showReaderSettings() }
        val bAuto = toolIconButton(R.drawable.ic_play, "自动", "自动滚动或自动翻页") { toggleAuto() }
        val bMore = toolIconButton(R.drawable.ic_more, "更多", "切换方向 / 放大 / 页面管理") { showMoreSheet() }
        btnAuto = bAuto.first
        tbAutoIcon = bAuto.second
        tbAuto = bAuto.third
        btns.addView(bJump.first, lp(0, dp(54), 1f))
        btns.addView(bDisplay.first, lp(0, dp(54), 1f).apply { marginStart = dp(8) })
        btns.addView(bAuto.first, lp(0, dp(54), 1f).apply { marginStart = dp(8) })
        btns.addView(bMore.first, lp(0, dp(54), 1f).apply { marginStart = dp(8) })
        bottom.addView(btns, lp(MP, WC))
        col.addView(bottom, lp(MP, WC))

        root.addView(scrim)
        toolbar = scrim
        ViewCompat.setOnApplyWindowInsetsListener(scrim) { _, insets ->
            val cut = insets.getInsets(WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.systemBars())
            top.setPadding(dp(16), dp(20) + cut.top, dp(16), 0)
            bottom.setPadding(dp(12), 0, dp(12), dp(22) + cut.bottom)
            insets
        }
    }

    /** 底栏图标按钮：返回（容器、图标、文字），容器背景用于切换「自动」的选中态 */
    private fun toolIconButton(
        icon: Int,
        label: String,
        desc: String,
        onClick: () -> Unit
    ): Triple<LinearLayout, ImageView, TextView> {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = rippleRoundBg(C.surface, 14, C.line, 1, 0x1FFFFFFF)
            contentDescription = desc
            setOnClickListener { onClick() }
        }
        val iv = ImageView(this).apply {
            setImageResource(icon)
            imageTintList = ColorStateList.valueOf(C.text)
        }
        box.addView(iv, lp(dp(21), dp(21)))
        val lt = tv(label, 10.5f, C.text, true)
        box.addView(lt, lp(WC, WC).apply { topMargin = dp(5) })
        return Triple(box, iv, lt)
    }

    private fun updateToolbar() {
        tbTitle?.text = book?.title ?: ""
        updatePageLabel()
        updateAutoUi()
        updateSpeedRow()
        seek?.max = (pages.size - 1).coerceAtLeast(0)
        seek?.progress = currentPage
    }

    private fun showHint(text: String, aboveBar: Boolean = false) {
        val h = hint ?: return
        h.text = text
        val lpp = h.layoutParams as? FrameLayout.LayoutParams
        if (lpp != null && !aboveBar && lpp.bottomMargin != dp(48)) {
            lpp.bottomMargin = dp(48)
            h.layoutParams = lpp
        }
        hintJob?.cancel()
        h.animate().cancel()
        h.visibility = View.VISIBLE
        h.alpha = 0f
        // 工具条的半透明遮罩是后加进容器的，会把提示一起压暗；把提示提到最上层保持清晰
        h.bringToFront()
        h.animate().alpha(1f).setDuration(180).start()
        if (aboveBar) {
            // 等工具条完成布局后再把提示移到它上方（自动阅读时底部还会多出速度滑条）
            h.post {
                if (h.visibility != View.VISIBLE || root.height <= 0) return@post
                val tb = toolBottom ?: return@post
                if (tb.height <= 0 || toolbar?.visibility != View.VISIBLE) return@post
                val p = h.layoutParams as? FrameLayout.LayoutParams ?: return@post
                val want = (root.height - tb.top) + dp(10)
                if (p.bottomMargin != want) {
                    p.bottomMargin = want
                    h.layoutParams = p
                }
            }
        }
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
