package com.local.mangareader

import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {

    /** 数据库里的全部藏书；books 是当前分类筛选并排序后的展示列表 */
    private val allBooks = ArrayList<Book>()
    private val books = ArrayList<Book>()
    private var categories: List<Category> = emptyList()
    private var bookCats: Map<Long, Set<Long>> = emptyMap()
    private var filter: Long = FILTER_ALL
    private lateinit var adapter: BookAdapter
    private lateinit var list: RecyclerView
    private lateinit var emptyView: View
    private lateinit var bottomBar: View
    private lateinit var subtitle: TextView
    private lateinit var sortBtn: TextView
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

    /**
     * 从系统相册/照片选择器多选图片：Android 13+ 用系统照片选择器，旧系统自动回退到系统文件选择器。
     * 两种方式都不需要申请存储权限，只能读到用户亲手选中的图片。
     */
    private val pickImages = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
        if (!uris.isNullOrEmpty()) promptGalleryTitle(uris)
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
            setPadding(dp(20), dp(12), dp(8), dp(6))
        }
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(tv("本地漫画", 24f, C.text, true))
        subtitle = tv("仅本机 · 无网络 · 无分享", 12f, C.dim).apply {
            setPadding(0, dp(6), 0, 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titles.addView(subtitle)
        top.addView(titles, lp(0, WC, 1f))
        sortBtn = tv("名称排序", 13f, C.accent, true).apply {
            setPadding(dp(10), dp(12), dp(10), dp(12))
            rippleBackground()
            setOnClickListener { toggleSort() }
        }
        top.addView(sortBtn)
        val settings = tv("设置", 14f, C.dim).apply {
            setPadding(dp(12), dp(12), dp(16), dp(12))
            rippleBackground()
            setOnClickListener { showSettings() }
        }
        top.addView(settings)
        col.addView(top, lp(MP, WC))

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

        adapter = BookAdapter()
        list = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            this.adapter = this@MainActivity.adapter
            clipToPadding = false
            setPadding(0, dp(4), 0, dp(12))
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        content.addView(list, FrameLayout.LayoutParams(MP, MP))

        emptyView = buildEmpty()
        content.addView(emptyView, FrameLayout.LayoutParams(MP, MP))
        emptyView.visibility = View.GONE

        filterEmpty = tv("", 14f, C.dim).apply {
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.4f)
            visibility = View.GONE
        }
        content.addView(filterEmpty, FrameLayout.LayoutParams(MP, MP))

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(16), dp(6), dp(16), dp(14))
            val folderBtn = tv("导入文件夹", 14f, C.text, true).apply {
                gravity = Gravity.CENTER
                background = roundBg(C.surfaceHi, 14, C.line, 1)
                setOnClickListener { pickFolder.launch(null) }
            }
            addView(folderBtn, lp(0, dp(52), 1f))
            val zipBtn = tv("导入压缩包", 14f, C.onAccent, true).apply {
                gravity = Gravity.CENTER
                background = roundBg(C.accent, 14)
                setOnClickListener { pickZips.launch(arrayOf("*/*")) }
            }
            addView(zipBtn, lp(0, dp(52), 1f).apply { marginStart = dp(8) })
            val imgBtn = tv("导入图片", 14f, C.text, true).apply {
                gravity = Gravity.CENTER
                background = roundBg(C.surfaceHi, 14, C.line, 1)
                setOnClickListener { pickGalleryImages() }
            }
            addView(imgBtn, lp(0, dp(52), 1f).apply { marginStart = dp(8) })
        }
        bottomBar = bar
        col.addView(bar, lp(MP, WC))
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
            setPadding(dp(36), 0, dp(36), dp(48))
        }
        box.addView(tv("还没有漫画", 22f, C.text, true).apply { gravity = Gravity.CENTER })
        box.addView(
            tv("选择一个放着漫画图片的文件夹，选择 zip / cbz 压缩包，或从相册选择若干张图片。压缩包和相册图片会复制到应用私有目录，不会出现在相册里；所有内容都不会上传或外传。", 14f, C.dim).apply {
                gravity = Gravity.CENTER
                setLineSpacing(0f, 1.35f)
                setPadding(0, dp(12), 0, 0)
            }
        )
        val btns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val folderBtn = tv("选择文件夹", 15f, C.text, true).apply {
            gravity = Gravity.CENTER
            background = roundBg(C.surfaceHi, 14, C.line, 1)
            setPadding(dp(20), 0, dp(20), 0)
            setOnClickListener { pickFolder.launch(null) }
        }
        btns.addView(folderBtn, lp(WC, dp(52)))
        val zipBtn = tv("选择压缩包", 15f, C.onAccent, true).apply {
            gravity = Gravity.CENTER
            background = roundBg(C.accent, 14)
            setPadding(dp(20), 0, dp(20), 0)
            setOnClickListener { pickZips.launch(arrayOf("*/*")) }
        }
        btns.addView(zipBtn, lp(WC, dp(52)).apply { marginStart = dp(10) })
        box.addView(btns, lp(WC, WC).apply { topMargin = dp(28) })
        val galleryBtn = tv("从相册选择图片", 15f, C.text, true).apply {
            gravity = Gravity.CENTER
            background = roundBg(C.surfaceHi, 14, C.line, 1)
            setOnClickListener { pickGalleryImages() }
        }
        box.addView(galleryBtn, lp(MP, dp(52)).apply { topMargin = dp(10) })
        return box
    }

    private fun pickGalleryImages() {
        try {
            pickImages.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        } catch (e: Exception) {
            Toast.makeText(this, "当前系统没有可用的图片选择器", Toast.LENGTH_SHORT).show()
        }
    }

    /** 选完相册图片后先让用户起个名字（默认带日期时间），再进入导入页确认方向 */
    private fun promptGalleryTitle(uris: List<Uri>) {
        val def = "相册图片 " + SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date())
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(14), dp(22), dp(2))
        }
        val ed = EditText(this).apply {
            setText(def)
            setSelection(def.length)
            setTextColor(C.text)
            textSize = 15f
            maxLines = 1
            inputType = InputType.TYPE_CLASS_TEXT
            background = roundBg(C.surfaceHi, 10, C.line, 1)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        box.addView(ed, lp(MP, WC))
        box.addView(
            tv("已选 ${uris.size} 张 · 按选择顺序排列，导入时复制到应用私有目录，不改动相册原图", 12f, C.dim).apply {
                setLineSpacing(0f, 1.3f)
                setPadding(dp(2), dp(10), dp(2), 0)
            },
            lp(MP, WC)
        )
        val d = AlertDialog.Builder(this, R.style.AppDialog)
            .setTitle("给这本漫画起个名字")
            .setView(box)
            .setNegativeButton("取消", null)
            .setPositiveButton("下一步", null)
            .create()
        d.show()
        d.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(C.accent)
        d.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(C.dim)
        d.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            val name = ed.text.toString().trim().ifEmpty { def }
            d.dismiss()
            startActivity(
                Intent(this, ImportActivity::class.java)
                    .putStringArrayListExtra("gallery_uris", ArrayList(uris.map { it.toString() }))
                    .putExtra("gallery_title", name)
            )
        }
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

    /** 依据当前分类筛选与排序方式重新计算展示列表，并刷新所有界面状态 */
    private fun applyViewState() {
        books.clear()
        for (b in allBooks) {
            val ids = bookCats[b.id]
            val ok = when (filter) {
                FILTER_ALL -> true
                FILTER_UNCATEGORIZED -> ids.isNullOrEmpty()
                else -> ids != null && ids.contains(filter)
            }
            if (ok) books.add(b)
        }
        if (app.sortByName) {
            books.sortWith { a, b -> compareTitles(a.title, b.title) }
        }
        adapter.notifyDataSetChanged()
        rebuildChips()

        val none = allBooks.isEmpty()
        emptyView.visibility = if (none) View.VISIBLE else View.GONE
        bottomBar.visibility = if (none) View.GONE else View.VISIBLE
        chipScroll.visibility = if (none) View.GONE else View.VISIBLE
        list.visibility = if (none || books.isEmpty()) View.GONE else View.VISIBLE
        filterEmpty.visibility = if (!none && books.isEmpty()) View.VISIBLE else View.GONE
        if (!none && books.isEmpty()) {
            filterEmpty.text = "这个分类里还没有漫画\n长按书库里的漫画 → 设置分类"
        }
        subtitle.text = if (none) "仅本机 · 无网络 · 无分享" else "共 ${allBooks.size} 册 · 仅本机 · 无网络 · 无分享"
        sortBtn.text = if (app.sortByName) "名称排序" else "最近阅读"
        sortBtn.setTextColor(if (app.sortByName) C.accent else C.dim)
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
                background = if (selected) roundBg(C.accent, 15) else roundBg(C.surfaceHi, 15, C.line, 1)
                setOnClickListener { onClick() }
            }
            chipBox.addView(t, lp(WC, WC).apply { marginEnd = dp(8) })
        }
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

    // ---------- 分类管理 ----------

    private fun showBookMenu(bb: Book) {
        val d = AlertDialog.Builder(this, R.style.AppDialog)
            .setTitle(bb.title)
            .setItems(arrayOf("设置分类", "移出书库")) { _, which ->
                if (which == 0) showAssignDialog(bb) else confirmRemoveBook(bb)
            }
            .create()
        d.show()
    }

    private fun confirmRemoveBook(bb: Book) {
        val local = Pages.isLocal(bb.treeUri)
        val gallery = bb.docId.startsWith(GalleryBooks.DOC_PREFIX)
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
            setPadding(dp(22), dp(14), dp(22), dp(2))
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
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(18), dp(22), dp(4))
        }
        box.addView(tv("分类管理", 18f, C.text, true))
        box.addView(
            tv("分类只用来整理书库，不会移动或删除任何文件。长按书库里的漫画可设置分类。", 12f, C.dim).apply {
                setLineSpacing(0f, 1.3f)
                setPadding(0, dp(6), 0, dp(10))
            }
        )
        if (categories.isEmpty()) {
            box.addView(tv("还没有分类，在下面输入名称创建第一个。", 13f, C.dim).apply { setPadding(0, dp(2), 0, dp(8)) })
        } else {
            val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            for (c in categories) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(2), 0, dp(2))
                }
                row.addView(tv(c.name, 15f, C.text, true), lp(0, WC, 1f))
                row.addView(tv("重命名", 13f, C.accent, true).apply {
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    rippleBackground()
                    setOnClickListener { promptRenameCategory(c) }
                })
                row.addView(tv("删除", 13f, 0xFFE57373.toInt(), true).apply {
                    setPadding(dp(12), dp(10), dp(4), dp(10))
                    rippleBackground()
                    setOnClickListener { confirmDeleteCategory(c) }
                })
                listBox.addView(row, lp(MP, WC))
            }
            val sv = ScrollView(this).apply { addView(listBox) }
            box.addView(sv, lp(MP, if (categories.size > 5) dp(240) else WC))
        }

        val addRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        val ed = EditText(this).apply {
            hint = "新分类名称"
            setHintTextColor(C.dim)
            setTextColor(C.text)
            textSize = 15f
            maxLines = 1
            inputType = InputType.TYPE_CLASS_TEXT
            background = roundBg(C.surfaceHi, 10, C.line, 1)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        addRow.addView(ed, lp(0, WC, 1f))
        addRow.addView(tv("添加", 14f, C.onAccent, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(12), dp(18), dp(12))
            background = roundBg(C.accent, 10)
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
        }, lp(WC, WC).apply { marginStart = dp(8) })
        box.addView(addRow, lp(MP, WC))
        box.addView(tv("完成", 14f, C.accent, true).apply {
            setPadding(dp(16), dp(14), dp(4), dp(10))
            setOnClickListener { catDialog?.dismiss() }
        }, lp(WC, WC).apply { gravity = Gravity.END })

        catDialog = AlertDialog.Builder(this, R.style.AppDialog).setView(box).create()
        catDialog?.show()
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
            setPadding(dp(22), dp(14), dp(22), dp(2))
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
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(22), dp(24), dp(6))
        }
        box.addView(tv("设置", 18f, C.text, true))
        val cb = CheckBox(this).apply {
            text = "隐私模式"
            textSize = 15f
            setTextColor(C.text)
            buttonTintList = ColorStateList.valueOf(C.accent)
            isChecked = app.privacyMode
            setPadding(0, dp(8), 0, 0)
            setOnCheckedChangeListener { _, v ->
                app.privacyMode = v
                applyPrivacy()
            }
        }
        box.addView(cb)
        box.addView(
            tv("禁止截屏和录屏；在最近任务里，这个 App 的预览会显示为空白。", 12f, C.dim).apply {
                setLineSpacing(0f, 1.3f)
                setPadding(dp(4), 0, 0, dp(4))
            }
        )
        var dialog: AlertDialog? = null
        val done = tv("完成", 14f, C.accent, true).apply {
            setPadding(dp(16), dp(14), dp(4), dp(10))
            setOnClickListener { dialog?.dismiss() }
        }
        box.addView(done, lp(WC, WC).apply { gravity = Gravity.END })
        dialog = AlertDialog.Builder(this, R.style.AppDialog).setView(box).create()
        dialog.show()
    }

    private inner class BookAdapter : RecyclerView.Adapter<BookAdapter.VH>() {

        inner class VH(
            val row: LinearLayout,
            val cover: ImageView,
            val title: TextView,
            val meta: TextView,
            val bar: ProgressBar,
            val chip: TextView
        ) : RecyclerView.ViewHolder(row)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val c = parent.context
            val row = LinearLayout(c).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(c.dp(10), c.dp(10), c.dp(10), c.dp(10))
                background = c.roundBg(C.surface, 16)
                layoutParams = RecyclerView.LayoutParams(MP, WC).apply {
                    setMargins(c.dp(16), c.dp(5), c.dp(16), c.dp(5))
                }
            }
            val cover = ImageView(c).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = c.roundBg(C.surfaceHi, 8)
                clipToOutline = true
            }
            row.addView(cover, LinearLayout.LayoutParams(c.dp(60), c.dp(84)))
            val mid = LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(c.dp(14), 0, c.dp(8), 0)
            }
            row.addView(mid, LinearLayout.LayoutParams(0, WC, 1f))
            val title = c.tv("", 16f, C.text, true).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setLineSpacing(0f, 1.15f)
            }
            mid.addView(title, LinearLayout.LayoutParams(MP, WC))
            val meta = c.tv("", 12f, C.dim).apply {
                setPadding(0, c.dp(6), 0, 0)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            mid.addView(meta, LinearLayout.LayoutParams(MP, WC))
            val bar = ProgressBar(c, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                progressTintList = ColorStateList.valueOf(C.accent)
                progressBackgroundTintList = ColorStateList.valueOf(C.line)
                minimumHeight = c.dp(3)
                isIndeterminate = false
            }
            mid.addView(bar, LinearLayout.LayoutParams(MP, c.dp(3)).apply { topMargin = c.dp(11) })
            val chip = c.tv("", 13f, C.text, true).apply {
                gravity = Gravity.CENTER
                background = c.roundBg(C.surfaceHi, 10, C.line, 1)
            }
            row.addView(chip, LinearLayout.LayoutParams(c.dp(62), c.dp(40)))
            return VH(row, cover, title, meta, bar, chip)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val b = books[position]
            holder.title.text = b.title
            val frac = if (b.pageCount > 0) {
                (b.progressPage + if (b.mode == MODE_VERTICAL) b.progressOffset else 0f) / b.pageCount
            } else 0f
            val perMille = (frac * 1000).toInt().coerceIn(0, 1000)
            holder.bar.progress = perMille
            val baseMeta = if (b.progressPage > 0) "已读 ${perMille / 10}% · 共 ${b.pageCount} 页" else "共 ${b.pageCount} 页 · 未开始"
            val catNames = bookCats[b.id]?.let { ids ->
                categories.filter { ids.contains(it.id) }.joinToString(" / ") { it.name }
            } ?: ""
            holder.meta.text = if (catNames.isEmpty()) baseMeta else "$baseMeta · $catNames"
            holder.chip.text = if (b.mode == MODE_VERTICAL) "纵向" else "横向"

            val coverDoc = b.coverDoc
            if (coverDoc != null) {
                val uri = Pages.uri(b.treeUri, coverDoc)
                if (holder.cover.tag != uri) Covers.load(holder.row.context, holder.cover, uri, 200)
            }

            holder.row.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                startActivity(Intent(this@MainActivity, ReaderActivity::class.java).putExtra("book", books[pos].id))
            }
            holder.row.setOnLongClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnLongClickListener true
                showBookMenu(books[pos])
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
}
