package com.local.mangareader

import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil

class MainActivity : ComponentActivity() {

    /** 数据库里的全部藏书；books 是当前分类筛选并排序后的展示列表 */
    private val allBooks = ArrayList<Book>()
    private val books = ArrayList<Book>()
    private var categories: List<Category> = emptyList()
    private var bookCats: Map<Long, Set<Long>> = emptyMap()
    private var filter: Long = FILTER_ALL
    /** 阅读状态筛选：全部 / 未读 / 在读 / 已读完 */
    private var statusFilter: Int = STATUS_ALL
    /** 搜索框里的原始文字；按空格分词后要求每个关键词命中书名或拼音首字母 */
    private var query: String = ""
    /** 书名 → 拼音首字母串，避免每次输入都重新换算 */
    private val pinyinCache = HashMap<String, String>()
    private lateinit var listAdapter: BookAdapter
    private lateinit var gridAdapter: GridAdapter
    private lateinit var list: RecyclerView
    private lateinit var continueWrap: View
    private lateinit var continueBox: LinearLayout
    private lateinit var emptyView: View
    private lateinit var bottomBar: View
    private lateinit var subtitle: TextView
    private lateinit var sortBtn: TextView
    private lateinit var viewBtn: TextView
    private lateinit var searchWrap: View
    private lateinit var searchInput: EditText
    private lateinit var searchClear: ImageView
    private lateinit var chipScroll: HorizontalScrollView
    private lateinit var chipBox: LinearLayout
    private lateinit var filterEmpty: TextView
    private var catDialog: AlertDialog? = null

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {
            }
            startActivity(Intent(this, ImportActivity::class.java).putExtra("tree", uri.toString()))
        }
    }

    private val pickZips = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (!uris.isNullOrEmpty()) {
            for (u in uris) {
                try {
                    contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Exception) {
                }
            }
            startActivity(
                Intent(this, ImportActivity::class.java)
                    .putStringArrayListExtra("uris", ArrayList(uris.map { it.toString() }))
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val root = FrameLayout(this).apply { setBackgroundColor(C.bg) }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(0, bars.top, 0, bars.bottom)
            insets
        }

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(col, FrameLayout.LayoutParams(MP, MP))

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(14), dp(16), dp(2))
        }
        top.addView(AppLogoView(this), lp(dp(34), dp(34)).apply { marginEnd = dp(10) })
        top.addView(tv("本地漫画", 22f, C.text, true), lp(0, WC, 1f))
        sortBtn = tv("名称排序", 12.5f, C.accent, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(11), dp(8), dp(11), dp(8))
            background = rippleRoundBg(C.surface, 14, C.line, 1)
            setOnClickListener { toggleSort() }
        }
        top.addView(sortBtn, lp(WC, WC).apply { marginStart = dp(8) })
        viewBtn = tv("封面", 12.5f, C.text, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(11), dp(8), dp(11), dp(8))
            background = rippleRoundBg(C.surface, 14, C.line, 1)
            setOnClickListener { toggleViewMode() }
        }
        top.addView(viewBtn, lp(WC, WC).apply { marginStart = dp(8) })
        val settings = tv("设置", 12.5f, C.text, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(11), dp(8), dp(11), dp(8))
            background = rippleRoundBg(C.surface, 14, C.line, 1)
            setOnClickListener { showSettings() }
        }
        top.addView(settings, lp(WC, WC).apply { marginStart = dp(8) })
        col.addView(top, lp(MP, WC))

        subtitle = tv("仅本机 · 无网络 · 无分享", 12f, C.dim).apply {
            setPadding(dp(64), dp(0), dp(16), dp(6))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        col.addView(subtitle, lp(MP, WC))

        // 搜索栏：圆角搜索框，输入即按书名筛选（空格分词，需全部命中）
        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(2), dp(16), dp(8))
        }
        val searchPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundBg(C.surface, 18, C.line, 1)
            setPadding(dp(12), 0, dp(4), 0)
        }
        searchPill.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_search)
            imageTintList = ColorStateList.valueOf(C.dim)
        }, lp(dp(17), dp(17)))
        searchInput = EditText(this).apply {
            hint = "搜索书名或拼音首字母（如 afd）"
            setHintTextColor(C.dim)
            setTextColor(C.text)
            textSize = 14.5f
            isSingleLine = true
            background = null
            includeFontPadding = false
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setPadding(dp(8), 0, dp(8), 0)
            doAfterTextChanged { s ->
                val q = s?.toString().orEmpty()
                if (query != q) {
                    query = q
                    if (::searchClear.isInitialized) {
                        searchClear.visibility = if (q.isEmpty()) View.GONE else View.VISIBLE
                    }
                    applyViewState()
                }
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                    hideKeyboard()
                    true
                } else {
                    false
                }
            }
        }
        searchPill.addView(searchInput, lp(0, dp(42), 1f))
        searchClear = ImageView(this).apply {
            setImageResource(R.drawable.ic_close)
            imageTintList = ColorStateList.valueOf(C.dim)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            rippleBackground()
            visibility = View.GONE
            setOnClickListener {
                if (searchInput.text.isNotEmpty()) searchInput.setText("") else hideKeyboard()
            }
        }
        searchPill.addView(searchClear, lp(dp(34), dp(34)))
        searchRow.addView(searchPill, lp(MP, WC))
        searchWrap = searchRow
        col.addView(searchRow, lp(MP, WC))

        // 分类筛选条：全部 / 未分类 / 各分类 / ＋ 分类
        chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            visibility = View.GONE
        }
        chipBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(16), dp(2), dp(16), dp(8))
        }
        chipScroll.addView(chipBox, FrameLayout.LayoutParams(WC, WC))
        col.addView(chipScroll, lp(MP, WC))

        val content = FrameLayout(this)
        col.addView(content, lp(MP, 0, 1f))

        val contentCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(contentCol, FrameLayout.LayoutParams(MP, MP))

        // 继续阅读条：最近读过的几本横排展示，一点回到上次位置
        val contCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        contCol.addView(
            tv("继续阅读", 12f, C.dim, true).apply { setPadding(dp(20), dp(4), dp(16), dp(6)) }
        )
        val contScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
        }
        continueBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(16), 0, dp(16), dp(10))
        }
        contScroll.addView(continueBox, FrameLayout.LayoutParams(WC, WC))
        contCol.addView(contScroll, lp(MP, WC))
        continueWrap = contCol
        contentCol.addView(contCol, lp(MP, WC))

        listAdapter = BookAdapter()
        gridAdapter = GridAdapter()
        list = RecyclerView(this).apply {
            clipToPadding = false
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        contentCol.addView(list, lp(MP, 0, 1f))

        emptyView = buildEmpty()
        content.addView(emptyView, FrameLayout.LayoutParams(MP, MP))
        emptyView.visibility = View.GONE

        filterEmpty = tv("", 14f, C.dim).apply {
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.4f)
            visibility = View.GONE
        }
        content.addView(filterEmpty, FrameLayout.LayoutParams(MP, MP))

        // 底部导入栏：悬浮圆角托盘，中间为主操作
        val dockWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(2), dp(12), dp(10))
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundBg(C.surface, 22, C.line, 1)
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        fun dockBtn(text: String, primary: Boolean, onClick: () -> Unit): TextView =
            tv(text, 13.5f, if (primary) C.onAccent else C.text, true).apply {
                gravity = Gravity.CENTER
                background = if (primary) rippleRoundBg(C.accent, 16, null, 1, 0x33000000)
                else rippleRoundBg(0x00000000, 16, null, 1, 0x26FFFFFF)
                setOnClickListener { onClick() }
            }
        bar.addView(dockBtn("导入文件夹", false) { pickFolder.launch(null) }, lp(0, dp(46), 1f))
        bar.addView(dockBtn("导入压缩包", true) { pickZips.launch(arrayOf("*/*")) }, lp(0, dp(46), 1f).apply { marginStart = dp(6) })
        dockWrap.addView(bar, lp(MP, WC))
        bottomBar = dockWrap
        col.addView(dockWrap, lp(MP, WC))

        applyLayoutMode()
    }

    /** 按偏好设置书库为封面宫格或列表，并同步切换按钮文案 */
    private fun applyLayoutMode() {
        val grid = app.libraryGrid
        if (grid) {
            list.layoutManager = GridLayoutManager(this, 2)
            list.adapter = gridAdapter
            list.setPadding(dp(12), dp(2), dp(12), dp(16))
        } else {
            list.layoutManager = LinearLayoutManager(this)
            list.adapter = listAdapter
            list.setPadding(0, dp(2), 0, dp(12))
        }
        if (::viewBtn.isInitialized) viewBtn.text = if (grid) "封面" else "列表"
    }

    /** 封面宫格 / 列表 切换，尽量停在原来看到的位置 */
    private fun toggleViewMode() {
        val first = (list.layoutManager as? LinearLayoutManager)?.findFirstVisibleItemPosition() ?: 0
        app.libraryGrid = !app.libraryGrid
        applyLayoutMode()
        if (books.isNotEmpty()) {
            list.scrollToPosition(first.coerceIn(0, books.size - 1))
        }
    }

    private fun openReader(bb: Book) {
        startActivity(Intent(this@MainActivity, ReaderActivity::class.java).putExtra("book", bb.id))
    }

    override fun onResume() {
        super.onResume()
        applyPrivacy()
        loadBooks()
    }

    private fun applyPrivacy() {
        if (app.privacyMode) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    private fun buildEmpty(): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), 0, dp(28), dp(42))
        }
        box.addView(AppLogoView(this), lp(dp(76), dp(76)))
        box.addView(
            tv("还没有漫画", 21f, C.text, true).apply {
                gravity = Gravity.CENTER
            },
            lp(WC, WC).apply { topMargin = dp(18) }
        )
        box.addView(
            tv("把漫画文件夹或压缩包加进来。\n压缩包只复制到应用私有目录，\n不会出现在相册里；全部内容都不上传、不外传。", 13f, C.dim).apply {
                gravity = Gravity.CENTER
                setLineSpacing(0f, 1.45f)
                setPadding(0, dp(10), 0, 0)
            }
        )
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun emptyBtn(text: String, primary: Boolean, onClick: () -> Unit): TextView = tv(text, 15f, if (primary) C.onAccent else C.text, true).apply {
            gravity = Gravity.CENTER
            background = if (primary) rippleRoundBg(C.accent, 15, null, 1, 0x33000000)
            else rippleRoundBg(C.surfaceHi, 15, C.line, 1)
            setOnClickListener { onClick() }
        }
        col.addView(emptyBtn("选择文件夹", false) { pickFolder.launch(null) }, lp(MP, dp(50)))
        col.addView(emptyBtn("选择压缩包", true) { pickZips.launch(arrayOf("*/*")) }, lp(MP, dp(50)).apply { topMargin = dp(10) })
        box.addView(col, lp(MP, WC).apply { topMargin = dp(26) })
        return box
    }

    /** 收起搜索键盘并把焦点从搜索框移开 */
    private fun hideKeyboard() {
        val imm = getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(searchInput.windowToken, 0)
        searchInput.clearFocus()
    }

    private fun loadBooks() {
        lifecycleScope.launch { reload() }
    }

    /** 从数据库重新读取书库、分类与归类关系，再刷新界面 */
    private suspend fun reload() {
        val data = withContext(Dispatchers.IO) {
            Triple(app.db.listBooks(), app.db.listCategories(), app.db.bookCategoryMap())
        }
        allBooks.clear()
        allBooks.addAll(data.first)
        categories = data.second
        bookCats = data.third
        if (filter == FILTER_UNCATEGORIZED && categories.isEmpty()) filter = FILTER_ALL
        if (filter >= 0 && categories.none { it.id == filter }) filter = FILTER_ALL
        applyViewState()
    }

    private fun toggleSort() {
        app.sortByName = !app.sortByName
        applyViewState()
        Toast.makeText(
            this,
            if (app.sortByName) "已按漫画名称排序" else "已按最近阅读排序",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun setFilter(f: Long) {
        if (filter == f) return
        filter = f
        applyViewState()
    }

    /** 依据分类筛选、阅读状态、搜索关键词（空格分词，书名或拼音首字母需命中全部关键词）与排序方式重新计算展示列表 */
    private fun applyViewState() {
        val q = query.trim()
        val tokens = if (q.isEmpty()) emptyList() else q.split(WHITESPACE)
        books.clear()
        for (b in allBooks) {
            val ids = bookCats[b.id]
            val inCategory = when (filter) {
                FILTER_ALL -> true
                FILTER_UNCATEGORIZED -> ids.isNullOrEmpty()
                else -> ids != null && ids.contains(filter)
            }
            if (!inCategory) continue
            if (statusFilter != STATUS_ALL && statusOf(b) != statusFilter) continue
            if (tokens.isNotEmpty()) {
                var py: String? = null
                val ok = tokens.all { tok ->
                    if (b.title.contains(tok, ignoreCase = true)) {
                        true
                    } else {
                        if (py == null) py = pinyinCache.getOrPut(b.title) { Pinyin.initials(b.title) }
                        py!!.contains(tok.lowercase())
                    }
                }
                if (!ok) continue
            }
            books.add(b)
        }
        // 置顶的书始终排在最前，组内再按当前排序方式
        if (app.sortByName) {
            books.sortWith { a, b ->
                if (a.pinned != b.pinned) (if (a.pinned) -1 else 1) else compareTitles(a.title, b.title)
            }
        } else {
            books.sortWith(compareByDescending { it.pinned })
        }
        listAdapter.notifyDataSetChanged()
        gridAdapter.notifyDataSetChanged()
        rebuildChips()

        val none = allBooks.isEmpty()
        emptyView.visibility = if (none) View.VISIBLE else View.GONE
        bottomBar.visibility = if (none) View.GONE else View.VISIBLE
        searchWrap.visibility = if (none) View.GONE else View.VISIBLE
        chipScroll.visibility = if (none) View.GONE else View.VISIBLE
        list.visibility = if (none || books.isEmpty()) View.GONE else View.VISIBLE
        val filteredOut = !none && books.isEmpty()
        filterEmpty.visibility = if (filteredOut) View.VISIBLE else View.GONE
        if (filteredOut) {
            filterEmpty.text = when {
                q.isNotEmpty() -> "没有找到「$q」\n换个关键词试试，或切换分类"
                statusFilter != STATUS_ALL -> "这个状态下还没有漫画\n再点一下选中的状态可以取消筛选"
                else -> "这个分类里还没有漫画\n长按书库里的漫画 → 设置分类"
            }
        }
        // 只在「全部」且没有搜索/状态筛选时显示继续阅读条，避免和筛选结果抢空间
        val showContinue = !none && books.isNotEmpty() && q.isEmpty() &&
            filter == FILTER_ALL && statusFilter == STATUS_ALL
        rebuildContinue(showContinue)
        subtitle.text = when {
            none -> "仅本机 · 无网络 · 无分享"
            books.size != allBooks.size -> "找到 ${books.size} 册 · 共 ${allBooks.size} 册"
            else -> "共 ${allBooks.size} 册 · 仅本机 · 无网络 · 无分享"
        }
        sortBtn.text = if (app.sortByName) "名称排序" else "最近阅读"
        sortBtn.setTextColor(if (app.sortByName) C.accent else C.dim)
    }

    /** 最近读过的 2~3 本：封面 + 书名 + 进度，点一下直接回到上次位置 */
    private fun rebuildContinue(show: Boolean) {
        continueBox.removeAllViews()
        if (!show) {
            continueWrap.visibility = View.GONE
            return
        }
        val recent = allBooks
            .filter { statusOf(it) != STATUS_UNREAD }
            .sortedByDescending { it.lastReadAt }
            .take(3)
        if (recent.isEmpty()) {
            continueWrap.visibility = View.GONE
            return
        }
        for (b in recent) continueBox.addView(continueItem(b))
        continueWrap.visibility = View.VISIBLE
    }

    private fun continueItem(b: Book): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(12), dp(8))
            background = rippleRoundBg(C.surface, 16, C.line, 1, 0x1AFFFFFF)
            layoutParams = LinearLayout.LayoutParams(dp(170), dp(74)).apply { marginEnd = dp(10) }
            setOnClickListener { openReader(b) }
        }
        val cover = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = roundBg(C.surfaceHi, 8, C.line, 1)
            clipToOutline = true
        }
        row.addView(cover, lp(dp(40), dp(56)))
        val coverDoc = b.coverDoc
        if (coverDoc != null) {
            val uri = Pages.uri(b.treeUri, coverDoc)
            if (cover.tag != uri) Covers.load(this, cover, uri, 140)
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, 0, 0)
        }
        texts.addView(tv(b.title, 12.5f, C.text, true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        texts.addView(tv(progressText(b), 11f, C.dim).apply {
            setPadding(0, dp(4), 0, 0)
            maxLines = 1
        })
        val bar = ThinProgressView(this)
        texts.addView(bar, lp(MP, dp(3)).apply { topMargin = dp(7) })
        bar.fraction = progressPerMille(b) / 1000f
        row.addView(texts, lp(0, WC, 1f))
        return row
    }

    private fun rebuildChips() {
        chipBox.removeAllViews()
        fun addChip(text: String, selected: Boolean, highlight: Boolean = false, onClick: () -> Unit) {
            val t = tv(
                text, 13f,
                if (selected) C.onAccent else if (highlight) C.accent else C.text,
                selected || highlight
            ).apply {
                gravity = Gravity.CENTER
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = if (selected) rippleRoundBg(C.accent, 15, null, 1, 0x33000000)
                else rippleRoundBg(C.surface, 15, C.line, 1)
                setOnClickListener { onClick() }
            }
            chipBox.addView(t, lp(WC, WC).apply { marginEnd = dp(8) })
        }
        // 阅读状态筛选（描边高亮，可再点一次取消），与分类筛选叠加生效
        fun addStatusChip(text: String, status: Int) {
            val n = allBooks.count { statusOf(it) == status }
            val sel = statusFilter == status
            val t = tv("$text $n", 13f, if (sel) C.accent else C.dim, sel).apply {
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = if (sel) rippleRoundBg(0x26F2B450, 15, C.accent, 1, 0x40F2B450)
                else rippleRoundBg(0x00000000, 15, C.line, 1)
                setOnClickListener {
                    statusFilter = if (statusFilter == status) STATUS_ALL else status
                    applyViewState()
                }
            }
            chipBox.addView(t, lp(WC, WC).apply { marginEnd = dp(6) })
        }
        addStatusChip("未读", STATUS_UNREAD)
        addStatusChip("在读", STATUS_READING)
        addStatusChip("已读完", STATUS_FINISHED)
        chipBox.addView(View(this).apply { setBackgroundColor(C.line) }, LinearLayout.LayoutParams(dp(1), dp(16)).apply {
            gravity = Gravity.CENTER_VERTICAL
            marginEnd = dp(8)
        })
        addChip("全部 ${allBooks.size}", filter == FILTER_ALL) { setFilter(FILTER_ALL) }
        if (categories.isNotEmpty()) {
            val un = allBooks.count { bookCats[it.id].isNullOrEmpty() }
            addChip("未分类 $un", filter == FILTER_UNCATEGORIZED) { setFilter(FILTER_UNCATEGORIZED) }
            for (c in categories) {
                val n = allBooks.count { bookCats[it.id]?.contains(c.id) == true }
                addChip("${c.name} $n", filter == c.id) { setFilter(c.id) }
            }
        }
        addChip("＋ 分类", false, highlight = true) { showCategoryManager() }
    }

    // ---------- 阅读状态与进度文案 ----------

    /** 阅读状态：未读 / 在读 / 已读完。横向翻到最后一页或纵向滚到最后一页底部即算读完 */
    private fun statusOf(b: Book): Int {
        if (b.pageCount <= 0) return STATUS_UNREAD
        return if (b.mode == MODE_VERTICAL) {
            when {
                b.progressPage <= 0 && b.progressOffset <= 0.01f -> STATUS_UNREAD
                b.progressPage >= b.pageCount - 1 && b.progressOffset >= 0.96f -> STATUS_FINISHED
                else -> STATUS_READING
            }
        } else {
            when {
                b.progressPage <= 0 -> STATUS_UNREAD
                b.progressPage >= b.pageCount - 1 -> STATUS_FINISHED
                else -> STATUS_READING
            }
        }
    }

    private fun remainingPages(b: Book): Int {
        val done = b.progressPage + if (b.mode == MODE_VERTICAL) b.progressOffset else 0f
        return ceil(b.pageCount - done).toInt().coerceAtLeast(1)
    }

    /** 宫格与继续阅读条上的简短进度文案 */
    private fun progressText(b: Book): String = when (statusOf(b)) {
        STATUS_UNREAD -> "${b.pageCount} 页"
        STATUS_FINISHED -> "已读完"
        else -> "还剩 ${remainingPages(b)} 页"
    }

    /** 列表里的相对阅读时间：「3 天前读过」等；未读过的书不显示 */
    private fun readAgo(ts: Long): String {
        if (ts <= 0) return ""
        val diff = System.currentTimeMillis() - ts
        val min = 60_000L
        val hour = 60 * min
        val day = 24 * hour
        return when {
            diff < min -> "刚刚读过"
            diff < hour -> "${diff / min} 分钟前读过"
            diff < day -> "${diff / hour} 小时前读过"
            diff < 2 * day -> "昨天读过"
            diff < 30 * day -> "${diff / day} 天前读过"
            else -> SimpleDateFormat("M 月 d 日", Locale.getDefault()).format(Date(ts)) + "读过"
        }
    }

    private fun setPinned(bb: Book, pinned: Boolean) {
        val nb = bb.copy(pinned = pinned)
        val ai = allBooks.indexOfFirst { it.id == bb.id }
        if (ai >= 0) allBooks[ai] = nb
        app.io.launch { app.db.setPinned(bb.id, pinned) }
        applyViewState()
        Toast.makeText(this, if (pinned) "已置顶，固定在书库最前面" else "已取消置顶", Toast.LENGTH_SHORT).show()
    }

    // ---------- 书籍操作面板（底部弹层） ----------

    private fun progressPerMille(b: Book): Int {
        if (statusOf(b) == STATUS_FINISHED) return 1000
        val frac = if (b.pageCount > 0) {
            (b.progressPage + if (b.mode == MODE_VERTICAL) b.progressOffset else 0f) / b.pageCount
        } else 0f
        return (frac * 1000).toInt().coerceIn(0, 1000)
    }

    private fun setBookMode(bb: Book, m: Int) {
        val nb = bb.copy(mode = m, modeManual = true)
        val ai = allBooks.indexOfFirst { it.id == bb.id }
        if (ai >= 0) allBooks[ai] = nb
        val bi = books.indexOfFirst { it.id == bb.id }
        if (bi >= 0) books[bi] = nb
        listAdapter.notifyDataSetChanged()
        gridAdapter.notifyDataSetChanged()
        app.io.launch { app.db.setMode(bb.id, m) }
    }

    /** 长按书籍：底部弹层里看封面、改阅读方向、设置分类或移出书库 */
    private fun showBookSheet(bb: Book) {
        val d = Dialog(this, R.style.AppBottomSheet)
        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(0xFF1B1E25.toInt())
                cornerRadii = floatArrayOf(dpF(24), dpF(24), dpF(24), dpF(24), 0f, 0f, 0f, 0f)
            }
            setPadding(dp(20), dp(10), dp(20), dp(8))
        }
        sheet.addView(View(this).apply { background = roundBg(0xFF3A3F4A.toInt(), 2) }, lp(dp(38), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        })

        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val coverBox = FrameLayout(this).apply { background = roundBg(C.surfaceHi, 10, C.line, 1) }
        val cover = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = roundBg(C.surfaceHi, 9)
            clipToOutline = true
        }
        coverBox.addView(cover, FrameLayout.LayoutParams(dp(44), dp(62), Gravity.CENTER))
        head.addView(coverBox, lp(dp(46), dp(64)))
        val headTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, 0, 0)
        }
        headTexts.addView(tv(bb.title, 16f, C.text, true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(0f, 1.15f)
        })
        val perMille = progressPerMille(bb)
        val headMeta = when (statusOf(bb)) {
            STATUS_UNREAD -> "共 ${bb.pageCount} 页 · 未开始"
            STATUS_FINISHED -> "共 ${bb.pageCount} 页 · 已读完"
            else -> "共 ${bb.pageCount} 页 · 已读 ${perMille / 10}%"
        }
        headTexts.addView(tv(headMeta, 12f, C.dim).apply { setPadding(0, dp(6), 0, 0) })
        head.addView(headTexts, lp(0, WC, 1f))
        sheet.addView(head, lp(MP, WC).apply { topMargin = dp(14) })

        // 阅读方向：直接在这里切换，不用先回列表
        sheet.addView(tv("阅读方向", 12f, C.dim).apply { setPadding(dp(2), 0, 0, 0) }, lp(WC, WC).apply { topMargin = dp(18) })
        val segBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundBg(C.surfaceHi, 12)
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        fun segBtn(text: String): TextView = tv(text, 13.5f, C.dim, true).apply { gravity = Gravity.CENTER }
        val segV = segBtn("↕ 纵向")
        val segH = segBtn("↔ 横向")
        segBox.addView(segV, lp(0, dp(40), 1f))
        segBox.addView(segH, lp(0, dp(40), 1f))
        fun paintSeg() {
            val cur = allBooks.firstOrNull { it.id == bb.id } ?: bb
            segV.background = if (cur.mode == MODE_VERTICAL) roundBg(C.accent, 9) else null
            segV.setTextColor(if (cur.mode == MODE_VERTICAL) C.onAccent else C.dim)
            segH.background = if (cur.mode == MODE_HORIZONTAL) roundBg(C.accent, 9) else null
            segH.setTextColor(if (cur.mode == MODE_HORIZONTAL) C.onAccent else C.dim)
        }
        fun pickMode(m: Int) {
            val cur = allBooks.firstOrNull { it.id == bb.id } ?: return
            if (cur.mode != m) setBookMode(cur, m)
            paintSeg()
        }
        segV.setOnClickListener { pickMode(MODE_VERTICAL) }
        segH.setOnClickListener { pickMode(MODE_HORIZONTAL) }
        paintSeg()
        sheet.addView(segBox, lp(MP, WC).apply { topMargin = dp(8) })

        sheet.addView(View(this).apply { setBackgroundColor(0xFF2A2E36.toInt()) }, lp(MP, dp(1)).apply {
            topMargin = dp(16)
            bottomMargin = dp(4)
        })
        fun actionRow(icon: Int, text: String, color: Int, onClick: () -> Unit): TextView = tv(text, 15f, color, true).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), 0, dp(6), 0)
            setCompoundDrawablesWithIntrinsicBounds(icon, 0, 0, 0)
            compoundDrawableTintList = ColorStateList.valueOf(color)
            compoundDrawablePadding = dp(10)
            background = rippleRoundBg(0x00000000, 12, null, 1, 0x1FFFFFFF)
            setOnClickListener { onClick() }
        }
        sheet.addView(actionRow(R.drawable.ic_copy, "复制书名", C.accent) {
            d.dismiss()
            copyTitle(bb.title)
        }, lp(MP, dp(50)))
        val curPin = allBooks.firstOrNull { it.id == bb.id } ?: bb
        sheet.addView(actionRow(R.drawable.ic_pin, if (curPin.pinned) "取消置顶" else "置顶", C.text) {
            d.dismiss()
            setPinned(curPin, !curPin.pinned)
        }, lp(MP, dp(50)))
        sheet.addView(actionRow(R.drawable.ic_label, "设置分类", C.text) {
            d.dismiss()
            showAssignDialog(bb)
        }, lp(MP, dp(50)))
        sheet.addView(actionRow(R.drawable.ic_delete, "移出书库", C.danger) {
            d.dismiss()
            confirmRemoveBook(bb)
        }, lp(MP, dp(50)))

        ViewCompat.setOnApplyWindowInsetsListener(sheet) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(dp(20), dp(10), dp(20), dp(8) + bars.bottom)
            insets
        }
        d.setContentView(sheet)
        d.show()
        d.window?.apply {
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
        }
        bb.coverDoc?.let { Covers.load(this, cover, Pages.uri(bb.treeUri, it), 200) }
    }

    /** 复制书名到剪贴板；Android 13 起系统自带复制提示，旧系统由应用 Toast 提示 */
    private fun copyTitle(title: String) {
        val cm = getSystemService(ClipboardManager::class.java) ?: return
        cm.setPrimaryClip(ClipData.newPlainText("书名", title))
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(this, "已复制书名：$title", Toast.LENGTH_SHORT).show()
        }
    }

    // ---------- 分类管理 ----------

    private fun confirmRemoveBook(bb: Book) {
        val local = Pages.isLocal(bb.treeUri)
        val gallery = bb.docId.startsWith(GALLERY_DOC_PREFIX)
        confirmDialog(
            this,
            "移除《${bb.title}》？",
            when {
                gallery -> "只是从书库中移出，并删除应用私有目录里复制的图片副本，不会删除相册里的原图。"
                local -> "只是从书库中移出，并删除应用私有目录里解压出的副本，不会删除原始压缩包。"
                else -> "只是从书库中移出，不会删除手机里的图片文件。"
            },
            "移除"
        ) {
            lifecycleScope.launch {
                withContext(Dispatchers.IO) {
                    if (local) runCatching { Pages.localDir(bb.treeUri).deleteRecursively() }
                    app.db.removeBook(bb.id)
                }
                reload()
            }
        }
    }

    /** 给一本书勾选分类；还没有任何分类时直接引导新建 */
    private fun showAssignDialog(book: Book) {
        val cats = categories
        if (cats.isEmpty()) {
            promptNewCategory { newId ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { app.db.setBookCategories(book.id, setOf(newId)) }
                    reload()
                    Toast.makeText(this@MainActivity, "已创建分类并加入", Toast.LENGTH_SHORT).show()
                }
            }
            return
        }
        val current = bookCats[book.id] ?: emptySet()
        val checked = BooleanArray(cats.size) { cats[it].id in current }
        val d = AlertDialog.Builder(this, R.style.AppDialog)
            .setTitle("《${book.title}》的分类")
            .setMultiChoiceItems(cats.map { it.name }.toTypedArray(), checked) { _, i, v -> checked[i] = v }
            .setNegativeButton("取消", null)
            .setNeutralButton("新建分类", null)
            .setPositiveButton("保存", null)
            .create()
        d.show()
        d.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(C.accent)
        d.getButton(AlertDialog.BUTTON_NEUTRAL)?.setTextColor(C.text)
        d.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(C.dim)
        d.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            val ids = cats.indices.filter { checked[it] }.map { cats[it].id }.toSet()
            d.dismiss()
            lifecycleScope.launch {
                withContext(Dispatchers.IO) { app.db.setBookCategories(book.id, ids) }
                reload()
                Toast.makeText(this@MainActivity, if (ids.isEmpty()) "已清空分类" else "已保存分类", Toast.LENGTH_SHORT).show()
            }
        }
        d.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
            d.dismiss()
            promptNewCategory { newId ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { app.db.setBookCategories(book.id, current + newId) }
                    reload()
                    showAssignDialog(book)
                }
            }
        }
    }

    private fun promptNewCategory(onCreated: (Long) -> Unit) {
        val ed = EditText(this).apply {
            hint = "分类名称，例如：在看、热血、已读完"
            setHintTextColor(C.dim)
            setTextColor(C.text)
            textSize = 15f
            maxLines = 1
            inputType = InputType.TYPE_CLASS_TEXT
            background = roundBg(C.surfaceHi, 10, C.line, 1)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(12), dp(24), dp(2))
        }
        box.addView(ed, lp(MP, WC))
        val d = AlertDialog.Builder(this, R.style.AppDialog)
            .setTitle("新建分类")
            .setView(box)
            .setNegativeButton("取消", null)
            .setPositiveButton("创建", null)
            .create()
        d.show()
        d.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(C.accent)
        d.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(C.dim)
        d.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            val name = ed.text.toString().trim()
            if (name.isEmpty()) {
                Toast.makeText(this, "分类名称不能为空", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            d.dismiss()
            lifecycleScope.launch {
                val id = withContext(Dispatchers.IO) { app.db.addCategory(name) }
                onCreated(id)
            }
        }
    }

    /** 分类管理：新建、重命名、删除 */
    private fun showCategoryManager() {
        catDialog?.dismiss()
        val box = dialogBox(this)
        box.addView(dialogTitle(this, "分类管理"))
        box.addView(
            tv("分类只用来整理书库，不会移动或删除任何文件。长按书库里的漫画可设置分类。", 12f, C.dim).apply {
                setLineSpacing(0f, 1.35f)
                setPadding(0, dp(6), 0, dp(12))
            }
        )
        if (categories.isEmpty()) {
            box.addView(
                tv("还没有分类，在下面输入名称创建第一个。", 13f, C.dim).apply {
                    setPadding(0, dp(2), 0, dp(10))
                }
            )
        } else {
            val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            for (c in categories) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(4), 0, dp(4))
                }
                row.addView(tv(c.name, 15f, C.text, true), lp(0, WC, 1f))
                row.addView(pillAction("重命名", C.accent) { promptRenameCategory(c) })
                row.addView(
                    pillAction("删除", C.danger) { confirmDeleteCategory(c) },
                    lp(WC, WC).apply { marginStart = dp(6) }
                )
                listBox.addView(row, lp(MP, WC))
            }
            val sv = ScrollView(this).apply { addView(listBox) }
            box.addView(sv, lp(MP, if (categories.size > 5) dp(210) else WC))
        }

        val addRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, 0)
        }
        val ed = EditText(this).apply {
            hint = "新分类名称"
            setHintTextColor(C.dim)
            setTextColor(C.text)
            textSize = 15f
            maxLines = 1
            inputType = InputType.TYPE_CLASS_TEXT
            background = roundBg(C.surfaceHi, 11, C.line, 1)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(0), dp(12), dp(0))
        }
        addRow.addView(ed, lp(0, dp(44), 1f))
        addRow.addView(tv("添加", 14f, C.onAccent, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(18), 0, dp(18), 0)
            background = rippleRoundBg(C.accent, 11, null, 1, 0x33000000)
            setOnClickListener {
                val name = ed.text.toString().trim()
                if (name.isEmpty()) {
                    Toast.makeText(this@MainActivity, "请输入分类名称", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                if (categories.any { it.name == name }) {
                    Toast.makeText(this@MainActivity, "已有同名分类", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { app.db.addCategory(name) }
                    reload()
                    showCategoryManager()
                }
            }
        }, lp(WC, dp(44)).apply { marginStart = dp(8) })
        box.addView(addRow, lp(MP, WC))

        val d = AlertDialog.Builder(this, R.style.AppDialog)
            .setView(box)
            .setPositiveButton("完成", null)
            .create()
        d.show()
        d.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(C.accent)
        catDialog = d
    }

    /** 弹窗里的小圆角文字按钮 */
    private fun pillAction(text: String, color: Int, onClick: () -> Unit): TextView =
        tv(text, 12.5f, color, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = rippleRoundBg(C.surfaceHi, 10, null, 1, 0x26FFFFFF)
            setOnClickListener { onClick() }
        }

    private fun promptRenameCategory(c: Category) {
        val ed = EditText(this).apply {
            setText(c.name)
            setSelection(c.name.length)
            setTextColor(C.text)
            textSize = 15f
            maxLines = 1
            inputType = InputType.TYPE_CLASS_TEXT
            background = roundBg(C.surfaceHi, 10, C.line, 1)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(12), dp(24), dp(2))
        }
        box.addView(ed, lp(MP, WC))
        val d = AlertDialog.Builder(this, R.style.AppDialog)
            .setTitle("重命名分类")
            .setView(box)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存", null)
            .create()
        d.show()
        d.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(C.accent)
        d.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(C.dim)
        d.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            val name = ed.text.toString().trim()
            if (name.isEmpty()) {
                Toast.makeText(this, "分类名称不能为空", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (name != c.name && categories.any { it.name == name }) {
                Toast.makeText(this, "已有同名分类", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            d.dismiss()
            lifecycleScope.launch {
                if (name != c.name) withContext(Dispatchers.IO) { app.db.renameCategory(c.id, name) }
                reload()
                showCategoryManager()
            }
        }
    }

    private fun confirmDeleteCategory(c: Category) {
        confirmDialog(
            this,
            "删除分类《${c.name}》？",
            "只删除这个分类，里面的漫画会回到「未分类」，漫画本身不受影响。",
            "删除"
        ) {
            lifecycleScope.launch {
                withContext(Dispatchers.IO) { app.db.deleteCategory(c.id) }
                reload()
                showCategoryManager()
            }
        }
    }

    private fun showSettings() {
        val box = dialogBox(this)
        box.addView(dialogTitle(this, "设置"))
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(16), 0, dp(8))
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(tv("隐私模式", 15f, C.text, true))
        texts.addView(
            tv("禁止截屏和录屏；在最近任务里，这个 App 的预览会显示为空白。", 12f, C.dim).apply {
                setLineSpacing(0f, 1.35f)
                setPadding(0, dp(6), dp(12), 0)
            }
        )
        row.addView(texts, lp(0, WC, 1f))
        val sw = PillSwitch(this).apply {
            setChecked(app.privacyMode, false)
            onCheckedChange = { v ->
                app.privacyMode = v
                applyPrivacy()
            }
        }
        row.addView(sw, lp(dp(48), dp(28)).apply { marginStart = dp(8) })
        box.addView(row, lp(MP, WC))

        // 存储占用：数据库、私有副本、封面缓存，附清理封面缓存
        box.addView(View(this).apply { setBackgroundColor(0xFF2A2E36.toInt()) }, lp(MP, dp(1)).apply {
            topMargin = dp(8)
            bottomMargin = dp(14)
        })
        box.addView(tv("存储占用", 15f, C.text, true))
        val storageText = tv("正在统计…", 13f, C.dim).apply {
            setLineSpacing(0f, 1.55f)
            setPadding(0, dp(8), 0, 0)
        }
        box.addView(storageText, lp(MP, WC))
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, dp(2))
        }
        actions.addView(pillAction("刷新统计", C.text) { refreshStorage(storageText) })
        actions.addView(
            pillAction("清理封面缓存", C.accent) {
                Covers.clear()
                refreshStorage(storageText)
                Toast.makeText(this@MainActivity, "已清理封面缓存，下次显示时重新加载", Toast.LENGTH_SHORT).show()
            },
            lp(WC, WC).apply { marginStart = dp(8) }
        )
        box.addView(actions, lp(MP, WC))

        val dialog = AlertDialog.Builder(this, R.style.AppDialog)
            .setView(box)
            .setPositiveButton("完成", null)
            .create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(C.accent)
        refreshStorage(storageText)
    }

    /** 统计书库数据库、私有副本目录与内存封面缓存，结果写到 storageText */
    private fun refreshStorage(storageText: TextView) {
        storageText.text = "正在统计…"
        lifecycleScope.launch {
            val (dbBytes, copyBytes, copyDirs) = withContext(Dispatchers.IO) {
                var db = 0L
                File(applicationInfo.dataDir, "databases").listFiles()?.forEach {
                    if (it.isFile && it.name.startsWith("library.db")) db += it.length()
                }
                var copies = 0L
                var dirs = 0
                File(filesDir, "books").listFiles()?.forEach { dir ->
                    if (dir.isDirectory) {
                        dirs++
                        dir.walk().forEach { f -> if (f.isFile) copies += f.length() }
                    }
                }
                Triple(db, copies, dirs)
            }
            val (n, mem) = Covers.stats()
            if (isDestroyed || storageText.windowToken == null) return@launch
            storageText.text = buildString {
                append("数据库：${formatBytes(dbBytes)}\n")
                append("私有副本（解压 / 导入副本）：${formatBytes(copyBytes)}")
                if (copyDirs > 0) append(" · $copyDirs 个目录")
                append("\n封面缓存（内存）：$n 张 · 约 ${formatBytes(mem)}")
            }
        }
    }

    private inner class BookAdapter : RecyclerView.Adapter<BookAdapter.VH>() {

        inner class VH(
            val row: LinearLayout,
            val cover: ImageView,
            val title: TextView,
            val meta: TextView,
            val bar: ThinProgressView,
            val chip: TextView
        ) : RecyclerView.ViewHolder(row)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val c = parent.context
            val row = LinearLayout(c).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(c.dp(14), c.dp(14), c.dp(14), c.dp(14))
                background = c.rippleRoundBg(C.surface, 20, null, 1, 0x1AFFFFFF)
                layoutParams = RecyclerView.LayoutParams(MP, WC).apply {
                    setMargins(c.dp(16), c.dp(6), c.dp(16), c.dp(6))
                }
            }
            val coverBox = FrameLayout(c).apply {
                background = c.roundBg(C.surfaceHi, 14, C.line, 1)
            }
            val cover = ImageView(c).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = c.roundBg(C.surfaceHi, 13)
                clipToOutline = true
            }
            coverBox.addView(cover, FrameLayout.LayoutParams(c.dp(84), c.dp(116), Gravity.CENTER))
            row.addView(coverBox, LinearLayout.LayoutParams(c.dp(86), c.dp(120)))
            val mid = LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(c.dp(16), 0, c.dp(10), 0)
            }
            row.addView(mid, LinearLayout.LayoutParams(0, WC, 1f))
            val title = c.tv("", 18f, C.text, true).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setLineSpacing(0f, 1.15f)
            }
            mid.addView(title, LinearLayout.LayoutParams(MP, WC))
            val meta = c.tv("", 13f, C.dim).apply {
                setPadding(0, c.dp(7), 0, 0)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setLineSpacing(0f, 1.2f)
            }
            mid.addView(meta, LinearLayout.LayoutParams(MP, WC))
            val bar = ThinProgressView(c)
            mid.addView(bar, LinearLayout.LayoutParams(MP, c.dp(5)).apply { topMargin = c.dp(12) })
            val chip = c.tv("", 14f, C.text, true).apply {
                gravity = Gravity.CENTER
                background = c.rippleRoundBg(C.surfaceHi, 14, C.line, 1)
            }
            row.addView(chip, LinearLayout.LayoutParams(c.dp(76), c.dp(46)))
            return VH(row, cover, title, meta, bar, chip)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val b = books[position]
            holder.title.text = b.title
            val perMille = progressPerMille(b)
            holder.bar.fraction = perMille / 1000f
            val st = statusOf(b)
            val baseMeta = when (st) {
                STATUS_UNREAD -> "共 ${b.pageCount} 页 · 未开始"
                STATUS_FINISHED -> "已读完 · 共 ${b.pageCount} 页"
                else -> "已读 ${perMille / 10}% · 还剩 ${remainingPages(b)} 页"
            }
            val catNames = bookCats[b.id]?.let { ids ->
                categories.filter { ids.contains(it.id) }.joinToString(" / ") { it.name }
            } ?: ""
            holder.meta.text = buildList {
                if (b.pinned) add("置顶")
                add(baseMeta)
                if (catNames.isNotEmpty()) add(catNames)
                if (st != STATUS_UNREAD) add(readAgo(b.lastReadAt))
            }.joinToString(" · ")
            holder.chip.text = if (b.mode == MODE_VERTICAL) "↕ 纵向" else "↔ 横向"

            val coverDoc = b.coverDoc
            if (coverDoc != null) {
                val uri = Pages.uri(b.treeUri, coverDoc)
                if (holder.cover.tag != uri) Covers.load(holder.row.context, holder.cover, uri, 280)
            } else {
                holder.cover.tag = null
                holder.cover.setImageDrawable(null)
            }

            holder.row.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                openReader(books[pos])
            }
            holder.row.setOnLongClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnLongClickListener true
                showBookSheet(books[pos])
                true
            }
            holder.chip.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                val bb = books[pos]
                val m = if (bb.mode == MODE_VERTICAL) MODE_HORIZONTAL else MODE_VERTICAL
                val nb = bb.copy(mode = m, modeManual = true)
                books[pos] = nb
                val ai = allBooks.indexOfFirst { it.id == bb.id }
                if (ai >= 0) allBooks[ai] = nb
                notifyItemChanged(pos)
                app.io.launch { app.db.setMode(bb.id, m) }
            }
        }

        override fun getItemCount(): Int = books.size
    }

    /** 封面宫格：2 列大封面卡片，标题压在封面底部的渐变上，下面是进度条与进度文字 */
    private inner class GridAdapter : RecyclerView.Adapter<GridAdapter.VH>() {

        inner class VH(
            val card: LinearLayout,
            val cover: ImageView,
            val title: TextView,
            val bar: ThinProgressView,
            val meta: TextView,
            val mode: TextView,
            val pin: TextView
        ) : RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val c = parent.context
            val card = LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(c.dp(7), c.dp(7), c.dp(7), c.dp(10))
                background = c.rippleRoundBg(C.surface, 18, null, 1, 0x1AFFFFFF)
                layoutParams = RecyclerView.LayoutParams(MP, WC).apply {
                    setMargins(c.dp(5), c.dp(4), c.dp(5), c.dp(4))
                }
            }
            val coverBox = RatioFrameLayout(c, null, 1.42f).apply {
                background = c.roundBg(C.surfaceHi, 13, C.line, 1)
                clipToOutline = true
            }
            val cover = ImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
            coverBox.addView(cover, FrameLayout.LayoutParams(MP, MP))
            val shade = View(c).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.BOTTOM_TOP,
                    intArrayOf(0xE60A0B0E.toInt(), 0x000A0B0E)
                )
            }
            coverBox.addView(shade, FrameLayout.LayoutParams(MP, c.dp(88)).apply { gravity = Gravity.BOTTOM })
            val title = c.tv("", 15f, 0xFFF5F6F8.toInt(), true).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setLineSpacing(0f, 1.15f)
                setPadding(c.dp(11), 0, c.dp(11), c.dp(10))
            }
            coverBox.addView(title, FrameLayout.LayoutParams(MP, WC).apply { gravity = Gravity.BOTTOM })
            val mode = c.tv("↕", 12f, 0xFFF5F6F8.toInt(), true).apply {
                gravity = Gravity.CENTER
                setPadding(c.dp(9), c.dp(5), c.dp(9), c.dp(5))
                background = c.rippleRoundBg(0x990A0B0E.toInt(), 11, null, 1, 0x40FFFFFF)
            }
            coverBox.addView(mode, FrameLayout.LayoutParams(WC, WC).apply {
                gravity = Gravity.TOP or Gravity.END
                topMargin = c.dp(9)
                marginEnd = c.dp(9)
            })
            val pin = c.tv("置顶", 10.5f, C.onAccent, true).apply {
                gravity = Gravity.CENTER
                setPadding(c.dp(8), c.dp(4), c.dp(8), c.dp(4))
                background = c.roundBg(C.accent, 9)
                visibility = View.GONE
            }
            coverBox.addView(pin, FrameLayout.LayoutParams(WC, WC).apply {
                gravity = Gravity.TOP or Gravity.START
                topMargin = c.dp(9)
                marginStart = c.dp(9)
            })
            card.addView(coverBox, LinearLayout.LayoutParams(MP, WC))

            val info = LinearLayout(c).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(c.dp(4), c.dp(9), c.dp(4), 0)
            }
            val bar = ThinProgressView(c)
            info.addView(bar, LinearLayout.LayoutParams(0, c.dp(4), 1f))
            val meta = c.tv("", 12.5f, C.dim).apply {
                setPadding(c.dp(8), 0, 0, 0)
                maxLines = 1
            }
            info.addView(meta, LinearLayout.LayoutParams(WC, WC))
            card.addView(info, LinearLayout.LayoutParams(MP, WC))
            return VH(card, cover, title, bar, meta, mode, pin)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val b = books[position]
            holder.title.text = b.title
            val perMille = progressPerMille(b)
            holder.bar.fraction = perMille / 1000f
            holder.meta.text = progressText(b)
            holder.pin.visibility = if (b.pinned) View.VISIBLE else View.GONE
            holder.mode.text = if (b.mode == MODE_VERTICAL) "↕" else "↔"

            val coverDoc = b.coverDoc
            if (coverDoc != null) {
                val uri = Pages.uri(b.treeUri, coverDoc)
                if (holder.cover.tag != uri) Covers.load(holder.cover.context, holder.cover, uri, 520, 4_000_000)
            } else {
                holder.cover.tag = null
                holder.cover.setImageDrawable(null)
            }

            holder.card.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                openReader(books[pos])
            }
            holder.card.setOnLongClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnLongClickListener true
                showBookSheet(books[pos])
                true
            }
            holder.mode.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                val bb = books[pos]
                setBookMode(bb, if (bb.mode == MODE_VERTICAL) MODE_HORIZONTAL else MODE_VERTICAL)
            }
        }

        override fun getItemCount(): Int = books.size
    }
}

/** 搜索关键词分隔：任意空白字符 */
private val WHITESPACE = Regex("\\s+")

/** 阅读状态筛选：全部 / 未读 / 在读 / 已读完 */
private const val STATUS_ALL = 0
private const val STATUS_UNREAD = 1
private const val STATUS_READING = 2
private const val STATUS_FINISHED = 3
