package com.local.mangareader

import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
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
import androidx.activity.OnBackPressedCallback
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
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
    /** 每本书的书签页码（book_id → 页码列表），「最近」页书签汇总用 */
    private var bookMarks: Map<Long, List<Int>> = emptyMap()
    private lateinit var listAdapter: BookAdapter
    private lateinit var gridAdapter: GridAdapter
    private lateinit var list: RecyclerView
    private lateinit var topBar: View
    private lateinit var continueWrap: View
    private lateinit var continueBox: LinearLayout
    private lateinit var seriesWrap: View
    private lateinit var seriesBox: LinearLayout
    private lateinit var emptyView: View
    private lateinit var btnSearch: ImageView
    private lateinit var btnSort: ImageView
    private lateinit var btnMulti: ImageView
    private lateinit var fab: ImageView
    private lateinit var searchWrap: View
    private lateinit var searchInput: EditText
    private lateinit var searchClear: ImageView
    private lateinit var historyBox: LinearLayout
    private lateinit var filterBox: LinearLayout
    private lateinit var statusRow: LinearLayout
    private lateinit var chipScroll: HorizontalScrollView
    private lateinit var chipBox: LinearLayout
    private lateinit var resultRow: View
    private lateinit var resultText: TextView
    private lateinit var filterEmpty: TextView
    private lateinit var shelfView: View
    private lateinit var recentView: View
    private lateinit var mineView: View
    private lateinit var recentBox: LinearLayout
    private lateinit var recentEmpty: TextView
    private lateinit var mineStorage: TextView
    private lateinit var privacySwitch: PillSwitch
    private lateinit var navIcons: List<ImageView>
    private lateinit var navLabels: List<TextView>
    private lateinit var selBar: View
    private lateinit var selTitle: TextView
    private var selAll: TextView? = null
    private lateinit var selActions: View
    private lateinit var undoBar: View
    private lateinit var undoText: TextView
    private lateinit var undoSub: TextView
    /** 批量选择模式（书架多选）；selected 为选中的书 id */
    private var selecting = false
    private val selected = LinkedHashSet<Long>()
    /** 刚移出的书（可撤销）：记录原记录与移入回收站的目录 */
    private var undoList: List<RemovedBook> = emptyList()
    private var undoJob: Job? = null
    /** 当前的系列分组（只在书架「全部」且没有搜索/状态筛选时非空） */
    private var seriesShown: List<Series> = emptyList()
    private var pendingExport: String? = null
    /** 当前分区：书架 / 最近 / 我的 */
    private var tab: Int = TAB_SHELF
    private var catDialog: AlertDialog? = null

    /** 移出书库时保存的一份快照，点「撤销」时用它恢复数据库记录与私有副本目录 */
    private class RemovedBook(
        val book: Book,
        val pages: List<PageEntry>,
        val cats: Set<Long>,
        val marks: List<Int>,
        val dir: File?,
        val trash: File?
    )

    /** 系列分组：标题前缀相同、以编号分册的漫画 */
    private class Series(val key: String, val name: String, val books: List<Book>)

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

    /** 备份导出：系统文件选择器里选择保存位置，把已生成的 JSON 文本写入 */
    private val pickExport = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val text = pendingExport
        pendingExport = null
        if (uri == null || text == null) return@registerForActivityResult
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) } != null
                }.getOrDefault(false)
            }
            Toast.makeText(
                this@MainActivity,
                if (ok) "已导出阅读记录（只含文字，不含图片）" else "导出失败，请换个位置再试",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    /** 备份导入：选择之前导出的 JSON 文件，恢复进度、分类、书签、置顶与偏好设置 */
    private val pickImport = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importData(uri)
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

        val mainCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(mainCol, FrameLayout.LayoutParams(MP, MP))
        val host = FrameLayout(this)
        mainCol.addView(host, lp(MP, 0, 1f))

        // ---------- 书架 ----------
        val shelf = FrameLayout(this)
        shelfView = shelf
        host.addView(shelf, FrameLayout.LayoutParams(MP, MP))
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        shelf.addView(col, FrameLayout.LayoutParams(MP, MP))

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(12), dp(14), dp(4))
        }
        top.addView(AppLogoView(this), lp(dp(30), dp(30)).apply { marginEnd = dp(10) })
        top.addView(tv("书架", 22f, C.text, true), lp(0, WC, 1f))
        fun topIcon(icon: Int, desc: String, onClick: () -> Unit): ImageView = ImageView(this).apply {
            setImageResource(icon)
            imageTintList = ColorStateList.valueOf(C.text)
            setPadding(dp(9), dp(9), dp(9), dp(9))
            background = rippleRoundBg(C.surface, 18, C.line, 1)
            contentDescription = desc
            clipToOutline = true
            setOnClickListener { onClick() }
        }
        topBar = top
        btnMulti = topIcon(R.drawable.ic_checklist, "批量选择") { enterSelection() }
        top.addView(btnMulti, lp(dp(36), dp(36)).apply { marginStart = dp(8) })
        btnSearch = topIcon(R.drawable.ic_search, "搜索") { setSearchOpen(searchWrap.visibility != View.VISIBLE) }
        top.addView(btnSearch, lp(dp(36), dp(36)).apply { marginStart = dp(8) })
        btnSort = topIcon(R.drawable.ic_sort, "排序与显示") { showSortViewSheet() }
        top.addView(btnSort, lp(dp(36), dp(36)).apply { marginStart = dp(8) })
        col.addView(top, lp(MP, WC))

        // 搜索栏：默认收起，点顶部搜索图标展开；输入即按书名或拼音首字母筛选（空格分词，需全部命中）
        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(2), dp(16), dp(8))
            visibility = View.GONE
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
                    rebuildHistory()
                    applyViewState()
                }
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                    addSearchHistory(searchInput.text.toString())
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
        // 最近搜索：搜索框展开且未输入时显示在输入框下方
        historyBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        searchRow.addView(historyBox, lp(MP, WC))
        searchWrap = searchRow
        col.addView(searchRow, lp(MP, WC))

        // 筛选区：上行是阅读状态标签页（全部 / 未读 / 在读 / 已读完），下行是分类标签条 + 固定的「＋」新建分类
        filterBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(0), dp(12), dp(0))
        }
        filterBox.addView(statusRow, lp(MP, WC))
        val catRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(6))
        }
        chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
        }
        chipBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), 0, dp(6), 0)
        }
        chipScroll.addView(chipBox, FrameLayout.LayoutParams(WC, WC))
        catRow.addView(chipScroll, lp(0, WC, 1f))
        val addCat = ImageView(this).apply {
            setImageResource(R.drawable.ic_add)
            imageTintList = ColorStateList.valueOf(C.accent)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = rippleRoundBg(C.surface, 15, C.line, 1)
            contentDescription = "新建分类"
            setOnClickListener { showCategoryManager() }
        }
        catRow.addView(addCat, lp(dp(32), dp(30)).apply { marginStart = dp(2); marginEnd = dp(14) })
        filterBox.addView(catRow, lp(MP, WC))
        col.addView(filterBox, lp(MP, WC))

        // 有筛选或搜索时才出现的结果行：找到 N 册 · 条件… + 一键清除
        val resRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(2), dp(12), dp(6))
            visibility = View.GONE
        }
        resultText = tv("", 12f, C.dim).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        resRow.addView(resultText, lp(0, WC, 1f))
        resRow.addView(tv("清除筛选", 12f, C.accent, true).apply {
            setPadding(dp(12), dp(6), dp(6), dp(6))
            rippleBackground()
            setOnClickListener { clearFilters() }
        })
        resultRow = resRow
        col.addView(resRow, lp(MP, WC))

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

        // 系列卡：标题前缀相同、按编号分册的漫画合并成一张宽卡，点「展开」选择分册
        seriesBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        seriesWrap = seriesBox
        contentCol.addView(seriesBox, lp(MP, WC))

        listAdapter = BookAdapter()
        gridAdapter = GridAdapter()
        list = RecyclerView(this).apply {
            clipToPadding = false
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        // 滑动时暂停封面解码，停下后按后进先出优先解当前可见的封面（D3）
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                Covers.setPaused(newState != RecyclerView.SCROLL_STATE_IDLE)
            }
        })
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

        // 悬浮导入按钮：点开底部弹层选择文件夹或压缩包
        fab = ImageView(this).apply {
            setImageResource(R.drawable.ic_add)
            imageTintList = ColorStateList.valueOf(C.onAccent)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = rippleRoundBg(C.accent, 27, null, 1, 0x33000000)
            elevation = dpF(4)
            contentDescription = "导入漫画"
            clipToOutline = true
            setOnClickListener { showImportSheet() }
        }
        shelf.addView(fab, FrameLayout.LayoutParams(dp(54), dp(54), Gravity.BOTTOM or Gravity.END).apply {
            setMargins(0, 0, dp(16), dp(16))
        })

        // 批量选择模式：顶栏换成「已选 N 册 + 取消」，底部浮出「置顶 / 设置分类 / 移出」操作栏
        val sbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(C.bg)
            setPadding(dp(20), dp(8), dp(14), dp(8))
            visibility = View.GONE
        }
        selTitle = tv("已选 0 册", 17f, C.text, true)
        sbar.addView(selTitle, lp(0, WC, 1f))
        selAll = tv("全选", 13f, C.text, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = rippleRoundBg(C.surfaceHi, 14, C.line, 1)
            setOnClickListener { toggleSelectAll() }
        }
        sbar.addView(selAll, lp(WC, WC).apply { marginEnd = dp(8) })
        sbar.addView(tv("取消", 13f, C.text, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = rippleRoundBg(C.surface, 14, C.line, 1)
            setOnClickListener { exitSelection() }
        })
        selBar = sbar
        shelf.addView(sbar, FrameLayout.LayoutParams(MP, WC, Gravity.TOP))

        val sact = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundBg(C.surface, 20, C.line, 1)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            elevation = dpF(4)
            visibility = View.GONE
        }
        fun selBtn(text: String, color: Int, onClick: () -> Unit): TextView = tv(text, 13.5f, color, true).apply {
            gravity = Gravity.CENTER
            background = rippleRoundBg(C.surfaceHi, 14, null, 1, 0x1FFFFFFF)
            setOnClickListener { onClick() }
        }
        sact.addView(selBtn("置顶", C.text) { pinSelected() }, lp(0, dp(44), 1f))
        sact.addView(selBtn("设置分类", C.text) { assignSelected() }, lp(0, dp(44), 1f).apply { marginStart = dp(6) })
        sact.addView(selBtn("移出", C.danger) { removeSelected() }, lp(0, dp(44), 1f).apply { marginStart = dp(6) })
        selActions = sact
        shelf.addView(sact, FrameLayout.LayoutParams(MP, WC, Gravity.BOTTOM).apply {
            setMargins(dp(12), 0, dp(12), dp(10))
        })

        // 移出后的撤销提示条（书架底部，几秒后自动收起）
        val ubar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundBg(0xFF1F232B.toInt(), 18, C.accent, 1)
            setPadding(dp(14), dp(10), dp(10), dp(10))
            elevation = dpF(6)
            visibility = View.GONE
        }
        val utexts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        undoText = tv("", 13.5f, C.text, true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        undoSub = tv("", 11.5f, C.dim).apply { setPadding(0, dp(4), 0, 0) }
        utexts.addView(undoText, lp(MP, WC))
        utexts.addView(undoSub, lp(MP, WC))
        ubar.addView(utexts, lp(0, WC, 1f).apply { marginEnd = dp(8) })
        ubar.addView(tv("撤销", 13.5f, C.onAccent, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(9), dp(16), dp(9))
            background = rippleRoundBg(C.accent, 14, null, 1, 0x33000000)
            setOnClickListener { undoRemove() }
        })
        undoBar = ubar
        shelf.addView(ubar, FrameLayout.LayoutParams(MP, WC, Gravity.BOTTOM).apply {
            setMargins(dp(12), 0, dp(12), dp(10))
        })

        // ---------- 最近 ----------
        val recent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        recentView = recent
        host.addView(recent, FrameLayout.LayoutParams(MP, MP))
        recent.addView(tv("最近", 22f, C.text, true).apply { setPadding(dp(20), dp(16), dp(20), dp(2)) }, lp(MP, WC))
        recent.addView(
            tv("读过的漫画按最近阅读时间排列", 12f, C.dim).apply { setPadding(dp(20), dp(0), dp(20), dp(10)) },
            lp(MP, WC)
        )
        val recentFrame = FrameLayout(this)
        recent.addView(recentFrame, lp(MP, 0, 1f))
        recentBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(2), 0, dp(16))
        }
        val recentScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            addView(recentBox, ViewGroup.LayoutParams(MP, WC))
        }
        recentFrame.addView(recentScroll, FrameLayout.LayoutParams(MP, MP))
        recentEmpty = tv("还没有阅读记录\n在书架打开一本漫画，这里会按时间列出最近读过的", 13.5f, C.dim).apply {
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.45f)
            visibility = View.GONE
        }
        recentFrame.addView(recentEmpty, FrameLayout.LayoutParams(MP, MP))

        // ---------- 我的 ----------
        val mine = ScrollView(this).apply {
            visibility = View.GONE
            isVerticalScrollBarEnabled = false
        }
        mineView = mine
        host.addView(mine, FrameLayout.LayoutParams(MP, MP))
        val mineCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(24))
        }
        mine.addView(mineCol, ViewGroup.LayoutParams(MP, WC))
        mineCol.addView(tv("我的", 22f, C.text, true).apply { setPadding(dp(20), dp(16), dp(20), dp(2)) }, lp(MP, WC))
        mineCol.addView(
            tv("隐私、存储与备份", 12f, C.dim).apply { setPadding(dp(20), dp(0), dp(20), dp(10)) },
            lp(MP, WC)
        )
        fun card(): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg(C.surface, 18, C.line, 1)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        fun addCard(v: View) {
            mineCol.addView(v, lp(MP, WC).apply { setMargins(dp(16), dp(5), dp(16), dp(5)) })
        }
        val privacyCard = card()
        val prow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val ptexts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        ptexts.addView(tv("隐私模式", 15f, C.text, true))
        ptexts.addView(
            tv("禁止截屏和录屏；在最近任务里，这个 App 的预览会显示为空白。", 12f, C.dim).apply {
                setLineSpacing(0f, 1.35f)
                setPadding(0, dp(6), dp(12), 0)
            }
        )
        prow.addView(ptexts, lp(0, WC, 1f))
        privacySwitch = PillSwitch(this).apply {
            setChecked(app.privacyMode, false)
            onCheckedChange = { v ->
                app.privacyMode = v
                applyPrivacy()
            }
        }
        prow.addView(privacySwitch, lp(dp(48), dp(28)).apply { marginStart = dp(8) })
        privacyCard.addView(prow, lp(MP, WC))
        addCard(privacyCard)

        val storageCard = card()
        storageCard.addView(tv("存储占用", 15f, C.text, true))
        mineStorage = tv("正在统计…", 13f, C.dim).apply {
            setLineSpacing(0f, 1.55f)
            setPadding(0, dp(8), 0, 0)
        }
        storageCard.addView(mineStorage, lp(MP, WC))
        val sa = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        sa.addView(pillAction("刷新统计", C.text) { refreshStorage(mineStorage) })
        sa.addView(
            pillAction("清理封面缓存", C.accent) {
                Covers.clear()
                refreshStorage(mineStorage)
                Toast.makeText(this@MainActivity, "已清理封面缓存，下次显示时重新加载", Toast.LENGTH_SHORT).show()
            },
            lp(WC, WC).apply { marginStart = dp(8) }
        )
        storageCard.addView(sa, lp(MP, WC))
        addCard(storageCard)

        val toolsCard = card()
        toolsCard.setPadding(dp(8), dp(4), dp(8), dp(4))
        fun toolRow(icon: Int, text: String, onClick: () -> Unit): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(14), dp(8), dp(14))
            background = rippleRoundBg(0x00000000, 12, null, 1, 0x1FFFFFFF)
            setOnClickListener { onClick() }
            addView(ImageView(context).apply {
                setImageResource(icon)
                imageTintList = ColorStateList.valueOf(C.accent)
            }, lp(dp(22), dp(22)))
            addView(tv(text, 15f, C.text, true).apply { setPadding(dp(12), 0, 0, 0) }, lp(0, WC, 1f))
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_chevron_right)
                imageTintList = ColorStateList.valueOf(C.dim)
            }, lp(dp(20), dp(20)))
        }
        toolsCard.addView(toolRow(R.drawable.ic_label, "分类管理") { showCategoryManager() }, lp(MP, WC))
        toolsCard.addView(
            View(this).apply { setBackgroundColor(C.line) },
            lp(MP, dp(1)).apply { setMargins(dp(10), 0, dp(10), 0) }
        )
        toolsCard.addView(toolRow(R.drawable.ic_folder, "导入漫画") { showImportSheet() }, lp(MP, WC))
        toolsCard.addView(
            View(this).apply { setBackgroundColor(C.line) },
            lp(MP, dp(1)).apply { setMargins(dp(10), 0, dp(10), 0) }
        )
        toolsCard.addView(toolRow(R.drawable.ic_migrate, "备份与迁移（仅文字）") { showMigrateSheet() }, lp(MP, WC))
        addCard(toolsCard)

        val aboutCard = card()
        aboutCard.addView(tv("关于", 15f, C.text, true))
        val ver = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull().orEmpty()
        aboutCard.addView(tv("本地漫画 v$ver", 13f, C.dim).apply { setPadding(0, dp(8), 0, 0) })
        aboutCard.addView(
            tv("仅本机 · 无网络 · 无分享。漫画、进度和封面都只保存在这台设备上。", 12f, C.dim).apply {
                setLineSpacing(0f, 1.4f)
                setPadding(0, dp(4), 0, 0)
            }
        )
        // 版本更新说明（内置随 APK 打包，不联网）
        val noteRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, 0)
            background = rippleRoundBg(0x00000000, 10, null, 1, 0x1FFFFFFF)
            setOnClickListener { showUpdateNotes(ver) }
        }
        noteRow.addView(tv("查看更新说明", 13f, C.accent, true), lp(0, WC, 1f))
        noteRow.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_chevron_right)
            imageTintList = ColorStateList.valueOf(C.accent)
        }, lp(dp(18), dp(18)))
        aboutCard.addView(noteRow, lp(MP, WC))
        addCard(aboutCard)

        // ---------- 底部导航 ----------
        mainCol.addView(View(this).apply { setBackgroundColor(C.line) }, lp(MP, dp(1)))
        val navBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(C.bg)
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        mainCol.addView(navBar, lp(MP, dp(56)))
        val nIcons = ArrayList<ImageView>()
        val nLabels = ArrayList<TextView>()
        fun navItem(index: Int, icon: Int, label: String) {
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = rippleRoundBg(0x00000000, 14, null, 1, 0x1AFFFFFF)
                setOnClickListener { switchTab(index) }
            }
            val iv = ImageView(this).apply {
                setImageResource(icon)
                imageTintList = ColorStateList.valueOf(C.dim)
            }
            item.addView(iv, lp(dp(23), dp(23)))
            val lt = tv(label, 11f, C.dim, true)
            item.addView(lt, lp(WC, WC).apply { topMargin = dp(3) })
            navBar.addView(item, lp(0, dp(48), 1f))
            nIcons.add(iv)
            nLabels.add(lt)
        }
        navItem(TAB_SHELF, R.drawable.ic_shelf, "书架")
        navItem(TAB_RECENT, R.drawable.ic_clock, "最近")
        navItem(TAB_MINE, R.drawable.ic_person, "我的")
        navIcons = nIcons
        navLabels = nLabels

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    selecting -> exitSelection()
                    tab == TAB_SHELF && searchWrap.visibility == View.VISIBLE -> setSearchOpen(false)
                    tab != TAB_SHELF -> switchTab(TAB_SHELF)
                    else -> finish()
                }
            }
        })

        applyLayoutMode()
        paintNav()
        // 启动时清理回收站里超过 7 天的移出副本
        app.io.launch {
            runCatching {
                val cutoff = System.currentTimeMillis() - 7L * 24 * 3600 * 1000
                File(filesDir, "trash").listFiles()?.forEach { f ->
                    if (f.lastModified() < cutoff) f.deleteRecursively()
                }
            }
        }
    }

    /** 按偏好设置书库为封面宫格或列表 */
    private fun applyLayoutMode() {
        val grid = app.libraryGrid
        if (grid) {
            list.layoutManager = GridLayoutManager(this, 2)
            list.adapter = gridAdapter
            list.setPadding(dp(12), dp(2), dp(12), dp(84))
        } else {
            list.layoutManager = LinearLayoutManager(this)
            list.adapter = listAdapter
            list.setPadding(0, dp(2), 0, dp(78))
        }
    }

    // ---------- 分区切换（书架 / 最近 / 我的） ----------

    private fun switchTab(t: Int) {
        if (tab == t) return
        if (selecting) exitSelection()
        hideKeyboard()
        tab = t
        shelfView.visibility = if (t == TAB_SHELF) View.VISIBLE else View.GONE
        recentView.visibility = if (t == TAB_RECENT) View.VISIBLE else View.GONE
        mineView.visibility = if (t == TAB_MINE) View.VISIBLE else View.GONE
        paintNav()
        if (t == TAB_RECENT) rebuildRecent()
        if (t == TAB_MINE) refreshStorage(mineStorage)
    }

    private fun paintNav() {
        if (!::navIcons.isInitialized) return
        for (i in navIcons.indices) {
            val on = i == tab
            val color = if (on) C.accent else C.dim
            navIcons[i].imageTintList = ColorStateList.valueOf(color)
            navLabels[i].setTextColor(color)
        }
    }

    // ---------- 搜索展开与清除筛选 ----------

    private fun setSearchOpen(open: Boolean) {
        if (open) {
            searchWrap.visibility = View.VISIBLE
            searchInput.requestFocus()
            rebuildHistory()
            searchInput.post {
                getSystemService(InputMethodManager::class.java)?.showSoftInput(searchInput, InputMethodManager.SHOW_IMPLICIT)
            }
        } else {
            hideKeyboard()
            if (searchWrap.visibility == View.VISIBLE) searchWrap.visibility = View.GONE
            if (searchInput.text.isNotEmpty()) searchInput.setText("") else if (query.isNotEmpty()) {
                query = ""
                applyViewState()
            }
            rebuildHistory()
        }
    }

    private fun clearFilters() {
        statusFilter = STATUS_ALL
        filter = FILTER_ALL
        if (searchInput.text.isNotEmpty()) searchInput.setText("") else {
            query = ""
            applyViewState()
        }
    }

    private fun openReader(bb: Book, page: Int = -1) {
        val i = Intent(this@MainActivity, ReaderActivity::class.java).putExtra("book", bb.id)
        if (page >= 0) i.putExtra("page", page)
        startActivity(i)
        // 从搜索结果打开的书，把关键词记入最近搜索
        if (query.trim().isNotEmpty()) addSearchHistory(query)
    }

    override fun onResume() {
        super.onResume()
        applyPrivacy()
        loadBooks()
    }

    override fun onPause() {
        super.onPause()
        // 离开书库时恢复封面解码，避免停在「滑动暂停」状态
        Covers.setPaused(false)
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

    /** 从数据库重新读取书库、分类、归类关系与书签，再刷新界面 */
    private suspend fun reload() {
        val data = withContext(Dispatchers.IO) {
            Triple(app.db.listBooks(), app.db.listCategories(), app.db.bookCategoryMap())
        }
        val bm = withContext(Dispatchers.IO) { app.db.allBookmarks() }
        allBooks.clear()
        allBooks.addAll(data.first)
        categories = data.second
        bookCats = data.third
        bookMarks = bm
        if (filter == FILTER_UNCATEGORIZED && categories.isEmpty()) filter = FILTER_ALL
        if (filter >= 0 && categories.none { it.id == filter }) filter = FILTER_ALL
        applyViewState()
        if (tab == TAB_RECENT) rebuildRecent()
    }

    private fun setFilter(f: Long) {
        if (filter == f) return
        filter = f
        applyViewState()
    }

    /** 搜索关键词分词：空查询返回空列表 */
    private fun viewTokens(): List<String> {
        val q = query.trim()
        return if (q.isEmpty()) emptyList() else q.split(WHITESPACE)
    }

    /** 书名或拼音首字母是否命中全部关键词 */
    private fun matchesTokens(b: Book, tokens: List<String>): Boolean {
        if (tokens.isEmpty()) return true
        var py: String? = null
        return tokens.all { tok ->
            if (b.title.contains(tok, ignoreCase = true)) {
                true
            } else {
                if (py == null) py = pinyinCache.getOrPut(b.title) { Pinyin.initials(b.title) }
                py!!.contains(tok.lowercase())
            }
        }
    }

    /** 一本书是否属于指定分类筛选（FILTER_ALL / FILTER_UNCATEGORIZED / 分类 id） */
    private fun inCategory(b: Book, f: Long): Boolean {
        val ids = bookCats[b.id]
        return when (f) {
            FILTER_ALL -> true
            FILTER_UNCATEGORIZED -> ids.isNullOrEmpty()
            else -> ids != null && ids.contains(f)
        }
    }

    /** 一本书是否满足当前分类筛选、阅读状态筛选与搜索关键词（不管排序） */
    private fun matchesView(b: Book, tokens: List<String> = viewTokens()): Boolean =
        inCategory(b, filter) &&
            (statusFilter == STATUS_ALL || statusOf(b) == statusFilter) &&
            matchesTokens(b, tokens)

    /**
     * 联动计数（状态标签页用）：在当前分类 + 搜索词范围内，各阅读状态的册数。
     * STATUS_ALL 为当前范围总数，其余按状态统计，保证数字等于点下去看到的册数。
     */
    private fun countByStatus(status: Int): Int {
        val tokens = viewTokens()
        return allBooks.count { b ->
            inCategory(b, filter) && matchesTokens(b, tokens) &&
                (status == STATUS_ALL || statusOf(b) == status)
        }
    }

    /** 联动计数（分类标签用）：在当前阅读状态 + 搜索词范围内，指定分类的册数 */
    private fun countByCategory(f: Long): Int {
        val tokens = viewTokens()
        return allBooks.count { b ->
            inCategory(b, f) && matchesTokens(b, tokens) &&
                (statusFilter == STATUS_ALL || statusOf(b) == statusFilter)
        }
    }

    /** 是否显示顶部「继续阅读」条：只在全部、无搜索且无状态筛选时 */
    private fun shouldShowContinue(): Boolean =
        books.isNotEmpty() && query.trim().isEmpty() && filter == FILTER_ALL && statusFilter == STATUS_ALL

    /** 更新筛选结果行：只有搜索或筛选生效时才出现，写明条件与结果数，并带「清除筛选」 */
    private fun updateSubtitle() {
        val none = allBooks.isEmpty()
        val q = query.trim()
        val active = !none && (q.isNotEmpty() || filter != FILTER_ALL || statusFilter != STATUS_ALL)
        resultRow.visibility = if (active) View.VISIBLE else View.GONE
        if (!active) return
        val parts = ArrayList<String>()
        when (statusFilter) {
            STATUS_UNREAD -> parts.add("未读")
            STATUS_READING -> parts.add("在读")
            STATUS_FINISHED -> parts.add("已读完")
        }
        when (filter) {
            FILTER_ALL -> {}
            FILTER_UNCATEGORIZED -> parts.add("未分类")
            else -> categories.firstOrNull { it.id == filter }?.let { parts.add(it.name) }
        }
        if (q.isNotEmpty()) parts.add("搜索「$q」")
        resultText.text = "找到 ${books.size} 册" + if (parts.isEmpty()) "" else " · " + parts.joinToString(" · ")
    }

    /** 依据分类筛选、阅读状态、搜索关键词（空格分词，书名或拼音首字母需命中全部关键词）与排序方式重新计算展示列表 */
    private fun applyViewState() {
        val q = query.trim()
        val tokens = viewTokens()
        books.clear()
        for (b in allBooks) {
            if (matchesView(b, tokens)) books.add(b)
        }
        // 置顶的书始终排在最前，组内再按当前排序方式
        if (app.sortByName) {
            books.sortWith { a, b ->
                if (a.pinned != b.pinned) (if (a.pinned) -1 else 1) else compareTitles(a.title, b.title)
            }
        } else {
            books.sortWith(compareByDescending { it.pinned })
        }
        // 系列归组只在书架「全部」、没有搜索/状态筛选，也不在多选模式时生效
        val eligible = q.isEmpty() && filter == FILTER_ALL && statusFilter == STATUS_ALL && !selecting
        val series = if (eligible) buildSeries(books) else emptyList()
        if (series.isNotEmpty()) {
            val memberIds = HashSet<Long>()
            for (s in series) for (b in s.books) memberIds.add(b.id)
            books.removeAll { it.id in memberIds }
        }
        seriesShown = series
        rebuildSeries(series)
        listAdapter.notifyDataSetChanged()
        gridAdapter.notifyDataSetChanged()
        rebuildChips()

        val none = allBooks.isEmpty()
        emptyView.visibility = if (none) View.VISIBLE else View.GONE
        if (none) searchWrap.visibility = View.GONE
        btnSearch.visibility = if (none) View.GONE else View.VISIBLE
        btnSort.visibility = if (none) View.GONE else View.VISIBLE
        btnMulti.visibility = if (none) View.GONE else View.VISIBLE
        filterBox.visibility = if (none) View.GONE else View.VISIBLE
        list.visibility = if (none || books.isEmpty()) View.GONE else View.VISIBLE
        val filteredOut = !none && books.isEmpty() && seriesShown.isEmpty()
        filterEmpty.visibility = if (filteredOut) View.VISIBLE else View.GONE
        if (filteredOut) {
            filterEmpty.text = when {
                q.isNotEmpty() -> "没有找到「$q」\n换个关键词试试，或切换分类"
                statusFilter != STATUS_ALL -> "这个状态下还没有漫画\n换个状态标签或分类试试"
                else -> "这个分类里还没有漫画\n长按书库里的漫画 → 设置分类"
            }
        }
        // 只在「全部」且没有搜索/状态筛选时显示继续阅读条，避免和筛选结果抢空间
        rebuildContinue(!none && !selecting && shouldShowContinue())
        updateSubtitle()
        updateFab()
        applySelectionChrome()
    }

    /** 正在读的最近 3 本（未读完、已开读）：封面 + 书名 + 进度，点一下直接回到上次位置；读完的书不再占这里 */
    private fun rebuildContinue(show: Boolean) {
        continueBox.removeAllViews()
        if (!show) {
            continueWrap.visibility = View.GONE
            return
        }
        val recent = allBooks
            .filter { statusOf(it) == STATUS_READING }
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

    /** 悬浮「＋」的显示状态：空书库、多选模式或撤销提示条显示时先收起，避免遮挡 */
    private fun updateFab() {
        if (!::fab.isInitialized) return
        val none = allBooks.isEmpty()
        val undoShowing = ::undoBar.isInitialized && undoBar.visibility == View.VISIBLE
        fab.visibility = if (none || selecting || undoShowing) View.GONE else View.VISIBLE
    }

    // ---------- 搜索历史与命中高亮 ----------

    private fun addSearchHistory(raw: String) {
        val q = raw.trim()
        if (q.isEmpty()) return
        app.searchHistory = listOf(q) + app.searchHistory.filter { !it.equals(q, ignoreCase = true) }
        rebuildHistory()
    }

    /** 重建搜索框下方的最近搜索：只在搜索展开、关键词为空且有历史时显示 */
    private fun rebuildHistory() {
        if (!::historyBox.isInitialized) return
        historyBox.removeAllViews()
        val hist = app.searchHistory
        val show = searchWrap.visibility == View.VISIBLE && query.isEmpty() && hist.isNotEmpty()
        historyBox.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) return
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(5))
        }
        head.addView(tv("最近搜索", 12f, C.dim, true), lp(0, WC, 1f))
        head.addView(tv("清空", 12f, C.accent, true).apply {
            setPadding(dp(12), dp(6), dp(2), dp(6))
            rippleBackground()
            setOnClickListener {
                app.searchHistory = emptyList()
                rebuildHistory()
            }
        })
        historyBox.addView(head, lp(MP, WC))
        // 关键词做成胶囊标签，一行放不下自动换行，比一长列更省空间
        val flow = FlowLayout(this)
        for (k in hist) {
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rippleRoundBg(C.surface, 18, C.line, 1, 0x1FFFFFFF)
                setPadding(dp(13), 0, dp(2), 0)
                setOnClickListener {
                    searchInput.setText(k)
                    searchInput.setSelection(k.length)
                }
            }
            chip.addView(tv(k, 13f, C.text).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = dp(150)
            }, lp(WC, WC))
            chip.addView(ImageView(this).apply {
                setImageResource(R.drawable.ic_close)
                imageTintList = ColorStateList.valueOf(C.dim)
                setPadding(dp(7), dp(7), dp(7), dp(7))
                background = rippleRoundBg(0x00000000, 15, null, 1, 0x1FFFFFFF)
                contentDescription = "删除这条搜索记录"
                setOnClickListener {
                    app.searchHistory = app.searchHistory.filter { it != k }
                    rebuildHistory()
                }
            }, lp(dp(30), dp(36)))
            flow.addView(chip, ViewGroup.LayoutParams(WC, dp(36)))
        }
        historyBox.addView(flow, lp(MP, WC).apply { bottomMargin = dp(2) })
    }

    /** 书名里命中的关键词用琥珀色加粗高亮 */
    private fun highlightTitle(title: String, tokens: List<String>): CharSequence {
        if (tokens.isEmpty()) return title
        val low = title.lowercase()
        val marks = BooleanArray(title.length)
        var any = false
        for (t in tokens) {
            if (t.isEmpty()) continue
            val tl = t.lowercase()
            var idx = low.indexOf(tl)
            while (idx >= 0) {
                for (i in idx until (idx + tl.length).coerceAtMost(marks.size)) marks[i] = true
                any = true
                idx = low.indexOf(tl, idx + tl.length.coerceAtLeast(1))
            }
        }
        if (!any) return title
        val sb = SpannableStringBuilder(title)
        var i = 0
        while (i < title.length) {
            if (marks[i]) {
                var j = i
                while (j < title.length && marks[j]) j++
                sb.setSpan(ForegroundColorSpan(C.accent), i, j, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(StyleSpan(Typeface.BOLD), i, j, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                i = j
            } else {
                i++
            }
        }
        return sb
    }

    /** 关键词是否靠拼音首字母命中（标题里没有直接出现这些词） */
    private fun pinyinHit(b: Book, tokens: List<String>): Boolean {
        if (tokens.isEmpty()) return false
        if (tokens.any { b.title.contains(it, ignoreCase = true) }) return false
        return matchesTokens(b, tokens)
    }

    // ---------- 系列自动归组 ----------

    /** 从标题里拆出系列前缀：「海贼王 第3卷」→「海贼王」；「第2话」这种没有前缀的按单位归组，返回「第话」 */
    private fun seriesKeyOf(title: String): String? {
        val m = SERIES_RE.matchEntire(title.trim()) ?: return null
        val raw = m.groupValues[1].trim().trimEnd(' ', '_', '-', '·', '—', '第').trim()
        if (raw.isNotEmpty()) return raw
        // 只有「第 N 话/卷/册…」没有前缀：按单位归组（「第2话」「第10话」→ 同一系列）
        val unit = m.groupValues[3]
        return if (unit.isNotEmpty()) "第$unit" else null
    }

    /** 系列显示名：普通前缀直接用前缀；「第话」这种无前缀组显示为「第 N 话」 */
    private fun seriesNameOf(key: String): String =
        if (key.length == 2 && key[0] == '第' && SERIES_UNITS.indexOf(key[1]) >= 0) "第 N ${key[1]}" else key

    /** 从当前展示列表里找出同名系列（同一前缀至少 2 册），成员按编号自然排序 */
    private fun buildSeries(list: List<Book>): List<Series> {
        val groups = LinkedHashMap<String, ArrayList<Book>>()
        for (b in list) {
            val key = seriesKeyOf(b.title) ?: continue
            groups.getOrPut(key) { ArrayList() }.add(b)
        }
        val out = ArrayList<Series>()
        for ((key, members) in groups) {
            if (members.size < 2) continue
            members.sortWith { a, b -> compareTitles(a.title, b.title) }
            out.add(Series(key, seriesNameOf(key), members))
        }
        out.sortWith { a, b -> compareTitles(a.name, b.name) }
        return out
    }

    private fun rebuildSeries(series: List<Series>) {
        if (!::seriesBox.isInitialized) return
        seriesBox.removeAllViews()
        if (series.isEmpty()) {
            seriesBox.visibility = View.GONE
            return
        }
        seriesBox.visibility = View.VISIBLE
        for (s in series) {
            seriesBox.addView(seriesCard(s), lp(MP, WC).apply { setMargins(dp(16), dp(4), dp(16), dp(4)) })
        }
    }

    private fun seriesCard(s: Series): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(12), dp(14), dp(12))
            background = rippleRoundBg(C.surface, 18, C.line, 1, 0x1AFFFFFF)
            setOnClickListener { showSeriesSheet(s) }
        }
        // 左侧：最多三本封面错位叠放
        val stack = FrameLayout(this)
        for ((i, b) in s.books.take(3).withIndex()) {
            val iv = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = roundBg(C.surfaceHi, 7, C.line, 1)
                clipToOutline = true
                elevation = dpF(i)
            }
            stack.addView(iv, FrameLayout.LayoutParams(dp(38), dp(54)).apply {
                leftMargin = dp(13) * i
                topMargin = dp(3) * i
            })
            b.coverDoc?.let { Covers.load(this, iv, Pages.uri(b.treeUri, it), 130) }
        }
        card.addView(stack, lp(dp(66), dp(60)))
        val mid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
        }
        mid.addView(tv(s.name, 16f, C.text, true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        val read = s.books.count { statusOf(it) != STATUS_UNREAD }
        var sum = 0
        for (b in s.books) sum += progressPerMille(b)
        val avg = if (s.books.isEmpty()) 0 else sum / s.books.size
        mid.addView(tv("共 ${s.books.size} 册 · 已读 $read 册", 12.5f, C.dim).apply { setPadding(0, dp(5), 0, 0) })
        val bar = ThinProgressView(this)
        mid.addView(bar, lp(MP, dp(4)).apply { topMargin = dp(9) })
        bar.fraction = avg / 1000f
        card.addView(mid, lp(0, WC, 1f))
        card.addView(tv("展开 ›", 12.5f, C.accent, true))
        return card
    }

    /** 展开系列：底部弹层列出全部分册，点一册直接打开阅读 */
    private fun showSeriesSheet(s: Series) {
        showSheet("系列 · ${s.name}") { sheet, d ->
            sheet.addView(
                tv("共 ${s.books.size} 册，按编号排列", 12f, C.dim).apply { setPadding(dp(2), 0, 0, dp(8)) },
                lp(MP, WC)
            )
            for (b in s.books) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(6), dp(8), dp(6), dp(8))
                    background = rippleRoundBg(0x00000000, 14, null, 1, 0x1FFFFFFF)
                    setOnClickListener {
                        d.dismiss()
                        openReader(b)
                    }
                }
                val cover = ImageView(this).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = roundBg(C.surfaceHi, 8, C.line, 1)
                    clipToOutline = true
                }
                row.addView(cover, lp(dp(38), dp(52)))
                b.coverDoc?.let { Covers.load(this, cover, Pages.uri(b.treeUri, it), 130) }
                val texts = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), 0, dp(8), 0)
                }
                texts.addView(tv(b.title, 14.5f, C.text, true).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                texts.addView(tv(progressText(b), 12f, C.dim).apply { setPadding(0, dp(4), 0, 0) })
                row.addView(texts, lp(0, WC, 1f))
                row.addView(ImageView(this).apply {
                    setImageResource(R.drawable.ic_chevron_right)
                    imageTintList = ColorStateList.valueOf(C.dim)
                }, lp(dp(18), dp(18)))
                sheet.addView(row, lp(MP, WC))
            }
        }
    }

    // ---------- 批量选择 ----------

    private fun selectedBooks(): List<Book> = allBooks.filter { it.id in selected }

    private fun enterSelection() {
        if (allBooks.isEmpty()) return
        selecting = true
        selected.clear()
        if (searchWrap.visibility == View.VISIBLE) setSearchOpen(false)
        hideUndo()
        applyViewState()
        Toast.makeText(this, "点击漫画勾选，可批量置顶、设置分类或移出", Toast.LENGTH_SHORT).show()
    }

    private fun exitSelection() {
        if (!selecting) return
        selecting = false
        selected.clear()
        applyViewState()
    }

    private fun toggleSelect(b: Book) {
        if (!selected.add(b.id)) selected.remove(b.id)
        updateSelectionUi()
    }

    /** 全选当前列表里的漫画；已经全选时再点一次取消全选 */
    private fun toggleSelectAll() {
        val allIn = books.isNotEmpty() && books.all { it.id in selected }
        if (allIn) selected.clear() else for (b in books) selected.add(b.id)
        updateSelectionUi()
    }

    private fun updateSelectionUi() {
        selTitle.text = "已选 ${selected.size} 册"
        val allIn = books.isNotEmpty() && books.all { it.id in selected }
        selAll?.text = if (allIn) "取消全选" else "全选"
        list.adapter?.notifyDataSetChanged()
    }

    /** 多选模式下的界面：顶栏换成选择栏，隐藏搜索/筛选/继续阅读/系列/悬浮按钮，底部出现操作栏 */
    private fun applySelectionChrome() {
        if (!::selBar.isInitialized) return
        selTitle.text = "已选 ${selected.size} 册"
        val allIn = books.isNotEmpty() && books.all { it.id in selected }
        selAll?.text = if (allIn) "取消全选" else "全选"
        selBar.visibility = if (selecting) View.VISIBLE else View.GONE
        selActions.visibility = if (selecting && books.isNotEmpty()) View.VISIBLE else View.GONE
        if (selecting) {
            topBar.visibility = View.GONE
            searchWrap.visibility = View.GONE
            filterBox.visibility = View.GONE
            resultRow.visibility = View.GONE
            continueWrap.visibility = View.GONE
            seriesWrap.visibility = View.GONE
            emptyView.visibility = View.GONE
            filterEmpty.visibility = View.GONE
        } else {
            topBar.visibility = View.VISIBLE
        }
    }

    private fun pinSelected() {
        if (selected.isEmpty()) {
            Toast.makeText(this, "先选择要置顶的漫画", Toast.LENGTH_SHORT).show()
            return
        }
        val ids = selected.toList()
        for (i in allBooks.indices) {
            if (allBooks[i].id in selected) allBooks[i] = allBooks[i].copy(pinned = true)
        }
        app.io.launch { for (id in ids) app.db.setPinned(id, true) }
        selecting = false
        selected.clear()
        applyViewState()
        Toast.makeText(this, "已置顶 ${ids.size} 册，固定在书库最前面", Toast.LENGTH_SHORT).show()
    }

    private fun assignSelected() {
        if (selected.isEmpty()) {
            Toast.makeText(this, "先选择要设置分类的漫画", Toast.LENGTH_SHORT).show()
            return
        }
        val targets = selectedBooks().map { it.id }
        val cats = categories
        if (cats.isEmpty()) {
            promptNewCategory { newId ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        for (id in targets) app.db.setBookCategories(id, setOf(newId))
                    }
                    selecting = false
                    selected.clear()
                    reload()
                    Toast.makeText(this@MainActivity, "已创建分类并加入 ${targets.size} 册", Toast.LENGTH_SHORT).show()
                }
            }
            return
        }
        // 初始勾选：所有选中书共有的分类；保存时用勾选结果覆盖这几册原来的分类
        val checked = BooleanArray(cats.size) { i -> targets.all { id -> bookCats[id]?.contains(cats[i].id) == true } }
        val d = AlertDialog.Builder(this, R.style.AppDialog)
            .setTitle("设置分类（${targets.size} 册）")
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
                withContext(Dispatchers.IO) {
                    for (id in targets) app.db.setBookCategories(id, ids)
                }
                selecting = false
                selected.clear()
                reload()
                Toast.makeText(
                    this@MainActivity,
                    if (ids.isEmpty()) "已清空 ${targets.size} 册的分类" else "已更新 ${targets.size} 册的分类",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        d.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
            d.dismiss()
            val base = cats.indices.filter { checked[it] }.map { cats[it].id }.toSet()
            promptNewCategory { newId ->
                lifecycleScope.launch {
                    val all = base + newId
                    withContext(Dispatchers.IO) {
                        for (id in targets) app.db.setBookCategories(id, all)
                    }
                    selecting = false
                    selected.clear()
                    reload()
                    Toast.makeText(this@MainActivity, "已新建分类并更新 ${targets.size} 册", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun removeSelected() {
        if (selected.isEmpty()) {
            Toast.makeText(this, "先选择要移出的漫画", Toast.LENGTH_SHORT).show()
            return
        }
        val targets = selectedBooks()
        confirmDialog(
            this,
            "移除选中的 ${targets.size} 册？",
            "只是从书库中移出；应用私有目录里的副本会先移入回收站（7 天后自动清理），可在底部提示条撤销，不会删除手机里的图片文件。",
            "移除"
        ) {
            selecting = false
            selected.clear()
            removeBooks(targets)
        }
    }

    // ---------- 移出与撤销（L3） ----------

    /** 移出一册或多册：私有目录副本先移入 files/trash，数据库记录移走后保留快照供撤销 */
    private fun removeBooks(targets: List<Book>) {
        if (targets.isEmpty()) return
        val catsSnapshot = targets.associate { it.id to (bookCats[it.id] ?: emptySet()) }
        lifecycleScope.launch {
            val removed = withContext(Dispatchers.IO) {
                val trashRoot = File(filesDir, "trash")
                trashRoot.mkdirs()
                val out = ArrayList<RemovedBook>()
                for (bb in targets) {
                    val pages = app.db.pageEntries(bb.id)
                    val marks = app.db.bookmarks(bb.id)
                    val cats = catsSnapshot[bb.id] ?: emptySet()
                    var dir: File? = null
                    var trash: File? = null
                    if (Pages.isLocal(bb.treeUri)) {
                        val d = runCatching { Pages.localDir(bb.treeUri) }.getOrNull()
                        if (d != null && d.exists()) {
                            val t = File(trashRoot, "${System.currentTimeMillis()}_${d.name}")
                            if (d.renameTo(t)) {
                                dir = d
                                trash = t
                            }
                        }
                    }
                    app.db.removeBook(bb.id)
                    out.add(RemovedBook(bb, pages, cats, marks, dir, trash))
                }
                out
            }
            if (isDestroyed) return@launch
            undoList = removed
            reload()
            showUndo(removed)
        }
    }

    private fun showUndo(items: List<RemovedBook>) {
        if (items.isEmpty()) return
        undoJob?.cancel()
        undoText.text = if (items.size == 1) "已移出《${items[0].book.title}》" else "已移出 ${items.size} 册"
        undoSub.text = if (items.any { it.trash != null }) "副本已移入回收站，7 天后自动清理" else "不会删除手机里的图片文件"
        undoBar.animate().cancel()
        undoBar.alpha = 0f
        undoBar.visibility = View.VISIBLE
        undoBar.animate().alpha(1f).setDuration(150).start()
        updateFab()
        undoJob = lifecycleScope.launch {
            delay(9000)
            hideUndo()
        }
    }

    private fun hideUndo() {
        undoJob?.cancel()
        undoJob = null
        if (!::undoBar.isInitialized || undoBar.visibility != View.VISIBLE) return
        undoBar.animate().cancel()
        undoBar.animate().alpha(0f).setDuration(150).withEndAction {
            undoBar.visibility = View.GONE
            undoList = emptyList()
            updateFab()
        }.start()
    }

    private fun undoRemove() {
        val items = undoList
        if (items.isEmpty()) return
        // 先清空并收起提示条，避免恢复过程中重复点击导致重复写回
        undoList = emptyList()
        undoJob?.cancel()
        undoJob = null
        undoBar.animate().cancel()
        undoBar.visibility = View.GONE
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                for (it in items) {
                    val dir = it.dir
                    val trash = it.trash
                    if (dir != null && trash != null && !dir.exists() && trash.exists()) {
                        dir.parentFile?.mkdirs()
                        if (!trash.renameTo(dir)) {
                            runCatching {
                                trash.copyRecursively(dir, overwrite = true)
                                trash.deleteRecursively()
                            }
                        }
                    }
                    app.db.restoreBook(it.book, it.pages, it.cats, it.marks)
                }
            }
            undoList = emptyList()
            undoBar.animate().cancel()
            undoBar.visibility = View.GONE
            reload()
            Toast.makeText(
                this@MainActivity,
                if (items.size == 1) "已恢复《${items[0].book.title}》" else "已恢复 ${items.size} 册",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    // ---------- 备份与迁移（M2） ----------

    private fun showMigrateSheet() {
        showSheet("备份与迁移") { sheet, d ->
            sheet.addView(
                tv(
                    "把阅读进度、分类、书签、置顶与偏好设置导出为一个 JSON 文本文件；只包含文字记录，不包含任何漫画图片。换机或重装后，在新设备的书库导入同样的漫画，再从这里导入备份，就能恢复进度与书签。",
                    12.5f, C.dim
                ).apply { setLineSpacing(0f, 1.45f) },
                lp(MP, WC)
            )
            val btns = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(16), 0, dp(2))
            }
            btns.addView(tv("导出为 JSON 文件", 14f, C.onAccent, true).apply {
                gravity = Gravity.CENTER
                background = rippleRoundBg(C.accent, 14, null, 1, 0x33000000)
                setOnClickListener {
                    d.dismiss()
                    exportData()
                }
            }, lp(0, dp(46), 1f))
            btns.addView(tv("从文件导入", 14f, C.text, true).apply {
                gravity = Gravity.CENTER
                background = rippleRoundBg(C.surfaceHi, 14, C.line, 1, 0x1FFFFFFF)
                setOnClickListener {
                    d.dismiss()
                    pickImport.launch(arrayOf("*/*"))
                }
            }, lp(0, dp(46), 1f).apply { marginStart = dp(8) })
            sheet.addView(btns, lp(MP, WC))
            sheet.addView(
                tv("备份文件只保存在你选择的位置，不会上传到任何服务器。", 11.5f, C.dim).apply {
                    setPadding(dp(2), dp(10), 0, 0)
                },
                lp(MP, WC)
            )
        }
    }

    private fun exportData() {
        lifecycleScope.launch {
            val json = withContext(Dispatchers.IO) { runCatching { buildBackupJson() }.getOrNull() }
            if (json == null) {
                Toast.makeText(this@MainActivity, "生成备份失败", Toast.LENGTH_SHORT).show()
                return@launch
            }
            pendingExport = json
            val name = "本地漫画-备份-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) + ".json"
            runCatching { pickExport.launch(name) }.onFailure {
                pendingExport = null
                Toast.makeText(this@MainActivity, "无法打开文件选择器", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** 生成备份 JSON：只含文字记录（书库信息、进度、分类、书签、置顶与偏好设置），不含任何图片 */
    private fun buildBackupJson(): String {
        val all = app.db.listBooks()
        val cats = app.db.listCategories()
        val catMap = app.db.bookCategoryMap()
        val marks = app.db.allBookmarks()
        val root = JSONObject()
        root.put("app", "本地漫画")
        root.put("schema", BACKUP_SCHEMA)
        root.put("exportedAt", System.currentTimeMillis())
        root.put("version", runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull().orEmpty())
        root.put("preferences", JSONObject().apply {
            put("privacyMode", app.privacyMode)
            put("sortByName", app.sortByName)
            put("libraryGrid", app.libraryGrid)
            put("readerBrightness", app.readerBrightness)
            put("readerBg", app.readerBg)
            put("readerLock", app.readerLock)
            put("readerPageFade", app.readerPageFade)
            put("tapZones", app.tapZones)
            put("volumePaging", app.volumePaging)
            put("autoScrollSpeed", app.autoScrollSpeed)
            put("autoPageSec", app.autoPageSec)
            put("searchHistory", JSONArray(app.searchHistory))
        })
        root.put("categories", JSONArray().apply {
            for (c in cats) {
                put(JSONObject().apply {
                    put("id", c.id)
                    put("name", c.name)
                })
            }
        })
        root.put("books", JSONArray().apply {
            for (b in all) {
                put(JSONObject().apply {
                    put("title", b.title)
                    put("treeUri", b.treeUri)
                    put("docId", b.docId)
                    put("mode", b.mode)
                    put("modeManual", b.modeManual)
                    put("pageCount", b.pageCount)
                    put("progressPage", b.progressPage)
                    put("progressOffset", b.progressOffset.toDouble())
                    put("lastReadAt", b.lastReadAt)
                    put("rtl", b.rtl)
                    put("pinned", b.pinned)
                    put("categories", JSONArray().apply {
                        for (cid in catMap[b.id].orEmpty()) {
                            cats.firstOrNull { it.id == cid }?.let { put(it.name) }
                        }
                    })
                    put("bookmarks", JSONArray(marks[b.id].orEmpty()))
                })
            }
        })
        return root.toString(2)
    }

    private fun importData(uri: Uri) {
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val text = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                        ?: return@runCatching null
                    val root = JSONObject(text)
                    if (root.optString("app") != "本地漫画" || root.optInt("schema", 0) != BACKUP_SCHEMA) {
                        return@runCatching null
                    }
                    applyBackup(root)
                }.getOrNull()
            }
            if (res == null) {
                Toast.makeText(this@MainActivity, "无法读取这个备份文件（格式不对或已损坏）", Toast.LENGTH_SHORT).show()
                return@launch
            }
            // 备份里的偏好设置已写入，同步界面
            applyPrivacy()
            privacySwitch.setChecked(app.privacyMode, false)
            applyLayoutMode()
            statusFilter = STATUS_ALL
            filter = FILTER_ALL
            if (searchInput.text.isNotEmpty()) searchInput.setText("") else {
                query = ""
                applyViewState()
            }
            reload()
            refreshStorage(mineStorage)
            val (restored, skipped, taken) = res
            Toast.makeText(
                this@MainActivity,
                "已恢复 $restored 册的进度、分类与书签（书签 $taken 个）" +
                    if (skipped > 0) "；书库里没有的 $skipped 册已跳过" else "",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    /**
     * 应用备份（在 IO 线程执行）：偏好设置直接覆盖；分类按名称匹配或新建；
     * 书按 (treeUri, docId) 或书名匹配，恢复进度、方向、锁屏方向、置顶、分类与书签；匹配不到的书跳过。
     */
    private fun applyBackup(root: JSONObject): Triple<Int, Int, Int> {
        val prefs = root.optJSONObject("preferences")
        if (prefs != null) {
            if (prefs.has("privacyMode")) app.privacyMode = prefs.optBoolean("privacyMode", app.privacyMode)
            if (prefs.has("sortByName")) app.sortByName = prefs.optBoolean("sortByName", app.sortByName)
            if (prefs.has("libraryGrid")) app.libraryGrid = prefs.optBoolean("libraryGrid", app.libraryGrid)
            if (prefs.has("readerBrightness")) app.readerBrightness = prefs.optInt("readerBrightness", app.readerBrightness)
            if (prefs.has("readerBg")) app.readerBg = prefs.optInt("readerBg", app.readerBg)
            if (prefs.has("readerLock")) app.readerLock = prefs.optInt("readerLock", app.readerLock)
            if (prefs.has("readerPageFade")) app.readerPageFade = prefs.optBoolean("readerPageFade", app.readerPageFade)
            if (prefs.has("tapZones")) app.tapZones = prefs.optBoolean("tapZones", app.tapZones)
            if (prefs.has("volumePaging")) app.volumePaging = prefs.optBoolean("volumePaging", app.volumePaging)
            if (prefs.has("autoScrollSpeed")) app.autoScrollSpeed = prefs.optInt("autoScrollSpeed", app.autoScrollSpeed)
            if (prefs.has("autoPageSec")) app.autoPageSec = prefs.optInt("autoPageSec", app.autoPageSec)
            val sh = prefs.optJSONArray("searchHistory")
            if (sh != null) {
                val list = ArrayList<String>()
                for (i in 0 until sh.length()) {
                    val s = sh.optString(i, "").trim()
                    if (s.isNotEmpty()) list.add(s)
                }
                app.searchHistory = list
            }
        }
        // 分类按名称匹配，书库里没有的自动新建
        val catIdByName = HashMap<String, Long>()
        for (c in app.db.listCategories()) catIdByName[c.name] = c.id
        val rawCats = root.optJSONArray("categories")
        if (rawCats != null) {
            for (i in 0 until rawCats.length()) {
                val o = rawCats.optJSONObject(i) ?: continue
                val name = o.optString("name", "").trim()
                if (name.isNotEmpty() && !catIdByName.containsKey(name)) catIdByName[name] = app.db.addCategory(name)
            }
        }
        val books = app.db.listBooks()
        val arr = root.optJSONArray("books") ?: return Triple(0, 0, 0)
        var restored = 0
        var skipped = 0
        var markCount = 0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val title = o.optString("title", "")
            val treeUri = o.optString("treeUri", "")
            val docId = o.optString("docId", "")
            val b = books.firstOrNull { it.treeUri == treeUri && it.docId == docId }
                ?: books.firstOrNull { it.title == title }
            if (b == null) {
                skipped++
                continue
            }
            val page = o.optInt("progressPage", 0).coerceIn(0, (b.pageCount - 1).coerceAtLeast(0))
            val mode = if (o.optInt("mode", b.mode) == MODE_VERTICAL) MODE_VERTICAL else MODE_HORIZONTAL
            val offset = if (mode == MODE_VERTICAL) o.optDouble("progressOffset", 0.0).toFloat().coerceIn(0f, 1f) else 0f
            app.db.restoreProgress(
                b.id, mode, o.optBoolean("modeManual", b.modeManual), page, offset,
                o.optLong("lastReadAt", b.lastReadAt), o.optBoolean("rtl", b.rtl), o.optBoolean("pinned", b.pinned)
            )
            val names = o.optJSONArray("categories")
            val ids = HashSet<Long>()
            if (names != null) {
                for (j in 0 until names.length()) {
                    catIdByName[names.optString(j, "").trim()]?.let { ids.add(it) }
                }
            }
            app.db.setBookCategories(b.id, ids)
            val bm = o.optJSONArray("bookmarks")
            val pages = ArrayList<Int>()
            if (bm != null) {
                for (j in 0 until bm.length()) {
                    val p = bm.optInt(j, -1)
                    if (p in 0 until b.pageCount) pages.add(p)
                }
            }
            app.db.setBookmarks(b.id, pages)
            markCount += pages.size
            restored++
        }
        return Triple(restored, skipped, markCount)
    }

    // ---------- 关于：内置更新说明（M3） ----------

    private fun showUpdateNotes(ver: String) {
        val box = dialogBox(this)
        box.addView(dialogTitle(this, "本地漫画 v$ver 更新说明"))
        box.addView(tv("本次更新", 12.5f, C.accent, true).apply { setPadding(0, dp(12), 0, dp(2)) })
        for ((i, line) in Changelog.current.withIndex()) {
            box.addView(tv("${i + 1}. $line", 13.5f, C.text).apply {
                setLineSpacing(0f, 1.42f)
                setPadding(0, dp(8), 0, 0)
            })
        }
        box.addView(View(this), lp(MP, dp(8)))
        val sv = ScrollView(this).apply { addView(box) }
        val d = AlertDialog.Builder(this, R.style.AppDialog)
            .setView(sv)
            .setPositiveButton("关闭", null)
            .create()
        d.show()
        d.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(C.accent)
    }

    private fun rebuildChips() {
        statusRow.removeAllViews()
        chipBox.removeAllViews()

        // 关联合计的状态标签页：4 个等宽标签，选中为琥珀文字 + 底部短下划线；计数限定在当前分类与搜索词范围内
        val tabs = arrayOf(
            Triple(STATUS_ALL, "全部", countByStatus(STATUS_ALL)),
            Triple(STATUS_UNREAD, "未读", countByStatus(STATUS_UNREAD)),
            Triple(STATUS_READING, "在读", countByStatus(STATUS_READING)),
            Triple(STATUS_FINISHED, "已读完", countByStatus(STATUS_FINISHED))
        )
        for ((st, name, n) in tabs) {
            val sel = statusFilter == st
            val tab = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(0, dp(5), 0, 0)
                background = rippleRoundBg(0x00000000, 10, null, 1, 0x1FFFFFFF)
                setOnClickListener {
                    if (statusFilter != st) {
                        statusFilter = st
                        applyViewState()
                    }
                }
            }
            tab.addView(tv("$name $n", 12.5f, if (sel) C.accent else C.dim, sel))
            tab.addView(
                View(this).apply { background = roundBg(if (sel) C.accent else 0x00000000, 1.5f) },
                lp(dp(18), dp(3)).apply { topMargin = dp(5) }
            )
            statusRow.addView(tab, lp(0, WC, 1f))
        }

        // 分类胶囊：计数限定在当前阅读状态与搜索词范围内；选中为实心琥珀
        fun addChip(text: String, selected: Boolean, onClick: () -> Unit) {
            val t = tv(text, 12.5f, if (selected) C.onAccent else C.text, selected).apply {
                gravity = Gravity.CENTER
                maxLines = 1
                setPadding(dp(12), 0, dp(12), 0)
                background = if (selected) rippleRoundBg(C.accent, 15, null, 1, 0x33000000)
                else rippleRoundBg(C.surface, 15, C.line, 1)
                setOnClickListener { onClick() }
            }
            chipBox.addView(t, lp(WC, dp(30)).apply { marginEnd = dp(6) })
        }
        addChip("全部分类 ${countByCategory(FILTER_ALL)}", filter == FILTER_ALL) { setFilter(FILTER_ALL) }
        if (categories.isNotEmpty()) {
            addChip("未分类 ${countByCategory(FILTER_UNCATEGORIZED)}", filter == FILTER_UNCATEGORIZED) {
                setFilter(FILTER_UNCATEGORIZED)
            }
            for (c in categories) {
                // 过长的分类名截断，避免把计数挤出胶囊
                val name = if (c.name.length > 9) c.name.take(9) + "…" else c.name
                addChip("$name ${countByCategory(c.id)}", filter == c.id) { setFilter(c.id) }
            }
        }
    }

    // ---------- 阅读状态与进度文案 ----------

    /** 阅读状态：未读 / 在读 / 已读完。横向翻到最后一页或纵向滚到最后一页（滚到底）即算读完 */
    private fun statusOf(b: Book): Int {
        if (b.pageCount <= 0) return STATUS_UNREAD
        return if (b.mode == MODE_VERTICAL) {
            when {
                b.progressPage <= 0 && b.progressOffset <= 0.01f -> STATUS_UNREAD
                // 纵向：滚到最后一页即算读完（滚动到底时阅读器会把进度记为最后一页、offset=1；
                // 不再要求 offset 接近 1，避免末尾页较短或很长时永远判不出读完）
                b.progressPage >= b.pageCount - 1 -> STATUS_FINISHED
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
        STATUS_UNREAD -> "共 ${b.pageCount} 页"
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

    /**
     * 切换单册阅读方向：只改内存里的这一本并刷新对应一行（D6），不再整表重绑。
     * 方向会影响阅读状态推导与阅读进度，所以同步刷新筛选标签计数与继续阅读条；
     * 若在「未读 / 在读 / 已读完」筛选下切换后不再属于当前筛选，则退回整体重算。
     */
    private fun setBookMode(bb: Book, m: Int) {
        val ai = allBooks.indexOfFirst { it.id == bb.id }
        val nb = bb.copy(mode = m, modeManual = true)
        if (ai >= 0) allBooks[ai] = nb
        app.io.launch { app.db.setMode(bb.id, m) }
        val bi = books.indexOfFirst { it.id == bb.id }
        if (bi < 0) {
            rebuildChips()
            rebuildContinue(shouldShowContinue())
            return
        }
        if (!matchesView(nb)) {
            applyViewState()
            return
        }
        books[bi] = nb
        list.adapter?.notifyItemChanged(bi)
        rebuildChips()
        rebuildContinue(shouldShowContinue())
    }

    /**
     * 一本书的分类归属变化后（D6）：更新内存映射与分类标签，只刷新对应的那一行。
     * 若它不再属于当前分类筛选则只移除这一行（列表变空时再走整体重算）；有新分类时一并更新 categories。
     */
    private fun applyBookCategories(bookId: Long, ids: Set<Long>, cats: List<Category> = categories) {
        categories = cats
        bookCats = if (ids.isEmpty()) bookCats - bookId else bookCats + (bookId to ids)
        val nb = allBooks.firstOrNull { it.id == bookId }
        if (nb == null) {
            loadBooks()
            return
        }
        rebuildChips()
        val pos = books.indexOfFirst { it.id == bookId }
        if (matchesView(nb)) {
            if (pos >= 0) {
                books[pos] = nb
                list.adapter?.notifyItemChanged(pos)
            } else {
                applyViewState()
            }
        } else if (pos >= 0) {
            books.removeAt(pos)
            list.adapter?.notifyItemRemoved(pos)
            if (books.isEmpty()) applyViewState() else updateSubtitle()
        }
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
                gallery -> "只是从书库中移出；应用私有目录里复制的图片副本会先移入回收站（7 天后自动清理），可在底部提示条撤销，不会删除相册里的原图。"
                local -> "只是从书库中移出；应用私有目录里解压出的副本会先移入回收站（7 天后自动清理），可在底部提示条撤销，不会删除原始压缩包。"
                else -> "只是从书库中移出，不会删除手机里的图片文件。"
            },
            "移除"
        ) {
            removeBooks(listOf(bb))
        }
    }

    /** 给一本书勾选分类；还没有任何分类时直接引导新建 */
    private fun showAssignDialog(book: Book) {
        val cats = categories
        if (cats.isEmpty()) {
            promptNewCategory { newId ->
                lifecycleScope.launch {
                    val newIds = setOf(newId)
                    val fresh = withContext(Dispatchers.IO) {
                        app.db.setBookCategories(book.id, newIds)
                        app.db.listCategories()
                    }
                    applyBookCategories(book.id, newIds, fresh)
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
                applyBookCategories(book.id, ids)
                Toast.makeText(this@MainActivity, if (ids.isEmpty()) "已清空分类" else "已保存分类", Toast.LENGTH_SHORT).show()
            }
        }
        d.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
            d.dismiss()
            promptNewCategory { newId ->
                lifecycleScope.launch {
                    val newIds = current + newId
                    val fresh = withContext(Dispatchers.IO) {
                        app.db.setBookCategories(book.id, newIds)
                        app.db.listCategories()
                    }
                    applyBookCategories(book.id, newIds, fresh)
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

    // ---------- 最近：阅读历史 ----------

    /** 重建「最近」分区：按最近阅读时间倒序列出读过的书，下面汇总全部书签（点一下直达该页） */
    private fun rebuildRecent() {
        recentBox.removeAllViews()
        val read = allBooks.filter { it.lastReadAt > 0 }.sortedByDescending { it.lastReadAt }
        if (read.isEmpty()) {
            recentEmpty.text = "还没有阅读记录\n在书架打开一本漫画，这里会按时间列出最近读过的"
            recentEmpty.visibility = View.VISIBLE
            return
        }
        recentEmpty.visibility = View.GONE
        for (b in read) {
            recentBox.addView(recentRow(b), lp(MP, WC).apply { setMargins(dp(16), dp(4), dp(16), dp(4)) })
        }
        // 书签汇总：按书列出全部书签页，点一下直接跳到那一页
        val marks = ArrayList<Pair<Book, Int>>()
        for (b in read) {
            for (p in bookMarks[b.id].orEmpty()) {
                if (p in 0 until b.pageCount) marks.add(b to p)
            }
        }
        if (marks.isEmpty()) return
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, 0, 0)
        }
        head.addView(tv("书签", 12.5f, C.accent, true))
        head.addView(tv(" · ${marks.size} 个", 12.5f, C.dim).apply { setPadding(dp(2), 0, 0, 0) }, lp(0, WC, 1f))
        head.addView(tv("点一下直达该页", 11.5f, C.dim))
        recentBox.addView(head, lp(MP, WC).apply { setMargins(dp(20), dp(16), dp(20), dp(4)) })
        for ((b, p) in marks) {
            recentBox.addView(recentMarkRow(b, p), lp(MP, WC).apply { setMargins(dp(16), dp(4), dp(16), dp(4)) })
        }
    }

    /** 「最近」页里的一条书签：小封面 + 书名 + 第 N 页 + 箭头，点击打开阅读器并跳到该页 */
    private fun recentMarkRow(b: Book, page: Int): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rippleRoundBg(C.surface, 18, C.line, 1, 0x1AFFFFFF)
            setOnClickListener { openReader(b, page) }
        }
        val cover = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = roundBg(C.surfaceHi, 8, C.line, 1)
            clipToOutline = true
        }
        row.addView(cover, lp(dp(40), dp(54)))
        b.coverDoc?.let { Covers.load(this, cover, Pages.uri(b.treeUri, it), 130) }
        val mid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
        }
        mid.addView(tv(b.title, 14.5f, C.text, true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        mid.addView(tv("第 ${page + 1} 页 · 共 ${b.pageCount} 页", 12f, C.accent, true).apply {
            setPadding(0, dp(5), 0, 0)
        })
        row.addView(mid, lp(0, WC, 1f))
        row.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_chevron_right)
            imageTintList = ColorStateList.valueOf(C.dim)
        }, lp(dp(18), dp(18)))
        return row
    }

    private fun recentRow(b: Book): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = rippleRoundBg(C.surface, 18, C.line, 1, 0x1AFFFFFF)
            setOnClickListener { openReader(b) }
        }
        val coverBox = FrameLayout(this).apply { background = roundBg(C.surfaceHi, 12, C.line, 1) }
        val cover = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = roundBg(C.surfaceHi, 11)
            clipToOutline = true
        }
        coverBox.addView(cover, FrameLayout.LayoutParams(dp(54), dp(74), Gravity.CENTER))
        row.addView(coverBox, lp(dp(56), dp(80)))
        val mid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, 0, 0)
        }
        mid.addView(tv(b.title, 15.5f, C.text, true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(0f, 1.15f)
        })
        val st = statusOf(b)
        val meta = when (st) {
            STATUS_UNREAD -> ""
            STATUS_FINISHED -> "已读完 · 共 ${b.pageCount} 页"
            else -> "已读 ${progressPerMille(b) / 10}% · 还剩 ${remainingPages(b)} 页"
        }
        mid.addView(tv(listOf(meta, readAgo(b.lastReadAt)).filter { it.isNotEmpty() }.joinToString(" · "), 12.5f, C.dim).apply {
            setPadding(0, dp(6), 0, 0)
        })
        val bar = ThinProgressView(this)
        mid.addView(bar, lp(MP, dp(4)).apply { topMargin = dp(9) })
        bar.fraction = progressPerMille(b) / 1000f
        row.addView(mid, lp(0, WC, 1f))
        b.coverDoc?.let { Covers.load(this, cover, Pages.uri(b.treeUri, it), 200) }
        return row
    }

    // ---------- 底部弹层：导入 / 排序与显示 ----------

    /** 通用底部弹层：深色圆角底板 + 拖拽条 + 标题，内容由 build 追加 */
    private fun showSheet(title: String, build: (LinearLayout, Dialog) -> Unit) {
        val d = Dialog(this, R.style.AppBottomSheet)
        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(0xFF1B1E25.toInt())
                cornerRadii = floatArrayOf(dpF(24), dpF(24), dpF(24), dpF(24), 0f, 0f, 0f, 0f)
            }
            setPadding(dp(20), dp(10), dp(20), dp(22))
        }
        sheet.addView(View(this).apply { background = roundBg(0xFF3A3F4A.toInt(), 2) }, lp(dp(38), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        })
        sheet.addView(tv(title, 16f, C.text, true).apply { setPadding(dp(2), dp(14), 0, dp(6)) }, lp(MP, WC))
        build(sheet, d)
        ViewCompat.setOnApplyWindowInsetsListener(sheet) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(dp(20), dp(10), dp(20), dp(22) + bars.bottom)
            insets
        }
        d.setContentView(sheet)
        d.show()
        d.window?.apply {
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
        }
    }

    /** 导入入口：替代原先常驻底部的两颗大按钮，只在点「＋」时出现 */
    private fun showImportSheet() {
        showSheet("导入漫画") { sheet, d ->
            fun row(icon: Int, title: String, sub: String, primary: Boolean, onClick: () -> Unit): LinearLayout =
                LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(6), dp(12), dp(6), dp(12))
                    background = rippleRoundBg(if (primary) 0x1AF2B450 else 0x00000000, 14, null, 1, 0x1FFFFFFF)
                    setOnClickListener { onClick() }
                    addView(ImageView(context).apply {
                        setImageResource(icon)
                        imageTintList = ColorStateList.valueOf(if (primary) C.accent else C.text)
                    }, lp(dp(24), dp(24)))
                    val texts = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
                    texts.addView(tv(title, 15f, C.text, true))
                    texts.addView(tv(sub, 12f, C.dim).apply { setPadding(0, dp(4), 0, 0) })
                    addView(texts, lp(0, WC, 1f).apply { marginStart = dp(12) })
                }
            sheet.addView(row(R.drawable.ic_folder, "导入文件夹", "选择一个装有漫画图片的文件夹", false) {
                d.dismiss()
                pickFolder.launch(null)
            }, lp(MP, WC))
            sheet.addView(row(R.drawable.ic_archive, "导入压缩包", "支持 zip / cbz，解压副本只保存在应用私有目录", true) {
                d.dismiss()
                pickZips.launch(arrayOf("*/*"))
            }, lp(MP, WC).apply { topMargin = dp(4) })
            sheet.addView(
                tv("所有内容只保存在本机，不会上传或外传。", 12f, C.dim).apply { setPadding(dp(6), dp(10), 0, 0) },
                lp(MP, WC)
            )
        }
    }

    /** 排序方式与显示方式：顶部一颗图标按钮收拢原来的「名称排序 / 封面」两颗胶囊 */
    private fun showSortViewSheet() {
        showSheet("排序与显示") { sheet, _ ->
            fun section(label: String) {
                sheet.addView(tv(label, 12.5f, C.dim, true).apply { setPadding(dp(2), dp(12), 0, dp(8)) }, lp(MP, WC))
            }
            fun seg(names: Array<String>, current: Int, onPick: (Int) -> Unit): LinearLayout {
                val box = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    background = roundBg(C.surfaceHi, 12)
                    setPadding(dp(3), dp(3), dp(3), dp(3))
                }
                var cur = current
                val btns = names.map { name ->
                    tv(name, 13.5f, C.dim, true).apply {
                        gravity = Gravity.CENTER
                        setPadding(0, dp(11), 0, dp(11))
                    }
                }
                fun paint() {
                    btns.forEachIndexed { i, b ->
                        b.background = if (i == cur) roundBg(C.accent, 9) else null
                        b.setTextColor(if (i == cur) C.onAccent else C.dim)
                    }
                }
                btns.forEachIndexed { i, b ->
                    b.setOnClickListener {
                        if (i != cur) {
                            cur = i
                            paint()
                            onPick(i)
                        }
                    }
                    box.addView(b, lp(0, WC, 1f))
                }
                paint()
                return box
            }
            section("排序方式")
            sheet.addView(seg(arrayOf("名称排序", "最近阅读"), if (app.sortByName) 0 else 1) { i ->
                app.sortByName = i == 0
                applyViewState()
            }, lp(MP, WC))
            section("显示方式")
            sheet.addView(seg(arrayOf("封面宫格", "大列表"), if (app.libraryGrid) 0 else 1) { i ->
                val first = (list.layoutManager as? LinearLayoutManager)?.findFirstVisibleItemPosition() ?: 0
                app.libraryGrid = i == 0
                applyLayoutMode()
                if (books.isNotEmpty()) list.scrollToPosition(first.coerceIn(0, books.size - 1))
            }, lp(MP, WC))
        }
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
            val tags: TextView,
            val bar: ThinProgressView,
            val chip: TextView
        ) : RecyclerView.ViewHolder(row)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val c = parent.context
            val row = LinearLayout(c).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(c.dp(14), c.dp(14), c.dp(14), c.dp(14))
                background = c.rippleRoundBg(C.surface, 20, C.line, 1, 0x1AFFFFFF)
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
            val meta = c.tv("", 12.5f, C.dim).apply {
                setPadding(0, c.dp(7), 0, 0)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            mid.addView(meta, LinearLayout.LayoutParams(MP, WC))
            // 第二行放标签信息（置顶 / 分类 / 拼音命中 / 读过多久），没有内容时整行隐藏
            val tags = c.tv("", 12f, C.dim).apply {
                setPadding(0, c.dp(5), 0, 0)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            mid.addView(tags, LinearLayout.LayoutParams(MP, WC))
            val bar = ThinProgressView(c)
            mid.addView(bar, LinearLayout.LayoutParams(MP, c.dp(5)).apply { topMargin = c.dp(11) })
            val chip = c.tv("", 14f, C.text, true).apply {
                gravity = Gravity.CENTER
                background = c.rippleRoundBg(C.surfaceHi, 14, C.line, 1)
            }
            row.addView(chip, LinearLayout.LayoutParams(c.dp(76), c.dp(46)))
            return VH(row, cover, title, meta, tags, bar, chip)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val b = books[position]
            val tokens = viewTokens()
            holder.title.text = highlightTitle(b.title, tokens)
            val perMille = progressPerMille(b)
            holder.bar.fraction = perMille / 1000f
            val st = statusOf(b)
            holder.meta.text = when (st) {
                STATUS_UNREAD -> "共 ${b.pageCount} 页 · 未开始"
                STATUS_FINISHED -> "已读完 · 共 ${b.pageCount} 页"
                else -> "已读 ${perMille / 10}% · 还剩 ${remainingPages(b)} 页"
            }
            val catNames = bookCats[b.id]?.let { ids ->
                categories.filter { ids.contains(it.id) }.joinToString(" / ") { it.name }
            } ?: ""
            val tags = buildList {
                if (b.pinned) add("置顶")
                if (catNames.isNotEmpty()) add(catNames)
                if (pinyinHit(b, tokens)) add("拼音首字母命中")
                if (st != STATUS_UNREAD) add(readAgo(b.lastReadAt))
            }
            holder.tags.text = tags.joinToString(" · ")
            holder.tags.visibility = if (tags.isEmpty()) View.GONE else View.VISIBLE
            val c = holder.row.context
            val isSel = selecting && b.id in selected
            if (selecting) {
                // 多选模式：右侧方向按钮换成勾选标记，行背景高亮
                holder.chip.text = if (isSel) "✓" else ""
                holder.chip.setTextColor(C.onAccent)
                holder.chip.background = if (isSel) c.roundBg(C.accent, 14)
                else c.rippleRoundBg(C.surfaceHi, 14, C.line, 1)
                holder.row.background = if (isSel) c.rippleRoundBg(0x1FF2B450, 20, C.accent, 2, 0x1FFFFFFF)
                else c.rippleRoundBg(C.surface, 20, C.line, 1, 0x1AFFFFFF)
            } else {
                holder.chip.text = if (b.mode == MODE_VERTICAL) "↕ 纵向" else "↔ 横向"
                holder.chip.setTextColor(C.text)
                holder.chip.background = c.rippleRoundBg(C.surfaceHi, 14, C.line, 1)
                holder.row.background = c.rippleRoundBg(C.surface, 20, C.line, 1, 0x1AFFFFFF)
            }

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
                val bb = books[pos]
                if (selecting) toggleSelect(bb) else openReader(bb)
            }
            holder.row.setOnLongClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnLongClickListener true
                val bb = books[pos]
                if (selecting) toggleSelect(bb) else showBookSheet(bb)
                true
            }
            holder.chip.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                val bb = books[pos]
                if (selecting) toggleSelect(bb)
                else setBookMode(bb, if (bb.mode == MODE_VERTICAL) MODE_HORIZONTAL else MODE_VERTICAL)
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
            val pin: TextView,
            val check: TextView
        ) : RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val c = parent.context
            val card = LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(c.dp(7), c.dp(7), c.dp(7), c.dp(10))
                background = c.rippleRoundBg(C.surface, 18, C.line, 1, 0x1AFFFFFF)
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
            // 多选模式的勾选标记：盖在右上角方向角标的位置（两种模式只会显示一个）
            val check = c.tv("✓", 13f, C.onAccent, true).apply {
                gravity = Gravity.CENTER
                background = c.roundBg(C.accent, 12)
                visibility = View.GONE
            }
            coverBox.addView(check, FrameLayout.LayoutParams(c.dp(24), c.dp(24)).apply {
                gravity = Gravity.TOP or Gravity.END
                topMargin = c.dp(9)
                marginEnd = c.dp(9)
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
            return VH(card, cover, title, bar, meta, mode, pin, check)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val b = books[position]
            val tokens = viewTokens()
            holder.title.text = highlightTitle(b.title, tokens)
            val perMille = progressPerMille(b)
            holder.bar.fraction = perMille / 1000f
            holder.meta.text = if (pinyinHit(b, tokens)) "拼音命中" else progressText(b)
            holder.pin.visibility = if (b.pinned) View.VISIBLE else View.GONE
            val c = holder.card.context
            val isSel = selecting && b.id in selected
            if (selecting) {
                holder.mode.visibility = View.GONE
                holder.check.visibility = View.VISIBLE
                holder.check.background = if (isSel) c.roundBg(C.accent, 12)
                else c.roundBg(0x990A0B0E.toInt(), 12, 0xCCFFFFFF.toInt(), 1)
                holder.check.setTextColor(if (isSel) C.onAccent else 0x00000000)
                holder.card.background = if (isSel) c.rippleRoundBg(0x1FF2B450, 18, C.accent, 2, 0x1FFFFFFF)
                else c.rippleRoundBg(C.surface, 18, C.line, 1, 0x1AFFFFFF)
            } else {
                holder.mode.visibility = View.VISIBLE
                holder.check.visibility = View.GONE
                holder.mode.text = if (b.mode == MODE_VERTICAL) "↕" else "↔"
                holder.card.background = c.rippleRoundBg(C.surface, 18, C.line, 1, 0x1AFFFFFF)
            }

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
                val bb = books[pos]
                if (selecting) toggleSelect(bb) else openReader(bb)
            }
            holder.card.setOnLongClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnLongClickListener true
                val bb = books[pos]
                if (selecting) toggleSelect(bb) else showBookSheet(bb)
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

/** 底部分区：书架 / 最近 / 我的 */
private const val TAB_SHELF = 0
private const val TAB_RECENT = 1
private const val TAB_MINE = 2

/** 系列归组：标题 = 前缀 + 可选「第」+ 编号 + 可选量词（话/卷/册/集…） */
private val SERIES_RE = Regex("""^(.+?)[\s_\-·—]*第?\s*(\d+)\s*([话話卷册冊集部期回章])?$""")
private const val SERIES_UNITS = "话話卷册冊集部期回章"

/** 备份 JSON 的格式版本：导入时要求一致，避免读到别的文件 */
private const val BACKUP_SCHEMA = 1
