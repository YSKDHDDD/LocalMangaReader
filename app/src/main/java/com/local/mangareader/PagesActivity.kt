package com.local.mangareader

import android.app.Activity
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 页面管理：网格预览本书所有页，可多选移除不是漫画内容的图片（脚本带出的广告页、封面、重复页等），
 * 也可在「已移除」里恢复。只改数据库标记，不删除原始压缩包/文件夹或私有目录里的图片文件。
 * 返回 RESULT_OK 表示页面有变化，阅读器据此重载并停在原来那一页。
 */
class PagesActivity : ComponentActivity() {

    private var bookId = 0L
    private var startPage = 0
    private var bookTitle = ""
    private var treeUri: String? = null
    private var entries: List<PageEntry> = emptyList()
    private val rawIndex = HashMap<String, Int>()
    private var showRemoved = false
    private val selected = LinkedHashSet<String>()
    private var busy = false
    private var changed = false
    private var cellW = 0
    private var cellH = 0

    private lateinit var subView: TextView
    private lateinit var tabRow: LinearLayout
    private lateinit var tabNormal: TextView
    private lateinit var tabRemoved: TextView
    private lateinit var infoView: TextView
    private lateinit var grid: RecyclerView
    private lateinit var countView: TextView
    private lateinit var actionBtn: TextView
    private lateinit var adapter: PageAdapter

    private val thumbCache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        bookId = intent.getLongExtra("book", 0L)
        startPage = intent.getIntExtra("page", 0)
        if (bookId == 0L) {
            finish()
            return
        }
        if (app.privacyMode) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        cellW = ((resources.displayMetrics.widthPixels - dp(32) - dp(12)) / 3).coerceAtLeast(dp(48))
        cellH = cellW * 4 / 3

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(C.bg)
        }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(0, bars.top, 0, bars.bottom)
            insets
        }

        // 顶栏
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(16), dp(4))
        }
        top.addView(tv("返回", 15f, C.dim).apply {
            setPadding(dp(14), dp(12), dp(14), dp(12))
            rippleBackground()
            setOnClickListener { finish() }
        })
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(4), 0, dp(4))
        }
        titles.addView(tv("页面管理", 18f, C.text, true))
        subView = tv("", 12f, C.dim).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(4), 0, 0)
        }
        titles.addView(subView)
        top.addView(titles, lp(0, WC, 1f))
        root.addView(top, lp(MP, WC))

        // 正常 / 已移除 切换（有已移除页面时才出现）
        tabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundBg(C.surface, 14, C.line, 1)
            setPadding(dp(3), dp(3), dp(3), dp(3))
            visibility = View.GONE
        }
        tabNormal = segTab()
        tabRemoved = segTab()
        tabRow.addView(tabNormal, lp(0, dp(38), 1f))
        tabRow.addView(tabRemoved, lp(0, dp(38), 1f))
        tabNormal.setOnClickListener { switchTab(false) }
        tabRemoved.setOnClickListener { switchTab(true) }
        root.addView(tabRow, lp(MP, WC).apply { setMargins(dp(16), dp(4), dp(16), 0) })

        infoView = tv("", 12f, C.dim).apply {
            setLineSpacing(0f, 1.3f)
            setPadding(dp(20), dp(10), dp(20), dp(8))
        }
        root.addView(infoView, lp(MP, WC))

        val pa = PageAdapter()
        grid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@PagesActivity, 3)
            adapter = pa
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_NEVER
            setPadding(dp(13), 0, dp(13), dp(6))
            clipToPadding = false
        }
        adapter = pa
        root.addView(grid, lp(MP, 0, 1f))

        // 底栏
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(22), dp(8), dp(16), dp(14))
        }
        countView = tv("已选 0 张", 13f, C.dim)
        bottom.addView(countView, lp(0, WC, 1f))
        actionBtn = tv("删除所选", 15f, C.onAccent, true).apply {
            gravity = Gravity.CENTER
            background = rippleRoundBg(C.accent, 14, null, 1, 0x33000000)
            setPadding(dp(24), 0, dp(24), 0)
            setOnClickListener { onAction() }
        }
        bottom.addView(actionBtn, lp(WC, dp(46)))
        root.addView(bottom, lp(MP, WC))

        updateUi()
        load()
    }

    override fun onDestroy() {
        super.onDestroy()
        thumbCache.evictAll()
    }

    private fun segTab(): TextView = tv("", 13.5f, C.dim, true).apply {
        gravity = Gravity.CENTER
    }

    private fun load() {
        lifecycleScope.launch {
            val data = withContext(Dispatchers.IO) {
                val b = app.db.getBook(bookId)
                b to (if (b != null) app.db.pageEntries(bookId) else emptyList())
            }
            val b = data.first
            val all = data.second
            if (b == null || all.none { !it.hidden }) {
                finish()
                return@launch
            }
            bookTitle = b.title
            treeUri = b.treeUri
            applyEntries(all)
            grid.scrollToPosition(startPage.coerceIn(0, (all.count { !it.hidden } - 1).coerceAtLeast(0)))
        }
    }

    private fun currentList(): List<PageEntry> =
        if (showRemoved) entries.filter { it.hidden } else entries.filter { !it.hidden }

    /** 用最新数据替换整个列表（删除/恢复之后），清空已选并刷新界面 */
    private fun applyEntries(new: List<PageEntry>) {
        entries = new
        rawIndex.clear()
        new.forEachIndexed { i, e -> rawIndex[e.docId] = i }
        if (showRemoved && new.none { it.hidden }) showRemoved = false
        selected.clear()
        adapter.notifyDataSetChanged()
        updateUi()
    }

    private fun switchTab(removed: Boolean) {
        if (busy || showRemoved == removed) return
        showRemoved = removed
        selected.clear()
        adapter.notifyDataSetChanged()
        grid.scrollToPosition(0)
        updateUi()
    }

    private fun paintTab(v: TextView, on: Boolean) {
        v.background = if (on) roundBg(C.accent, 10) else null
        v.setTextColor(if (on) C.onAccent else C.dim)
    }

    private fun updateUi() {
        val vis = entries.count { !it.hidden }
        val rem = entries.size - vis
        subView.text = "《$bookTitle》 · 共 $vis 页"
        tabRow.visibility = if (rem > 0) View.VISIBLE else View.GONE
        tabNormal.text = "正常 $vis"
        tabRemoved.text = "已移除 $rem"
        paintTab(tabNormal, !showRemoved)
        paintTab(tabRemoved, showRemoved)
        infoView.text = if (showRemoved) {
            "这些页面已从本书移除，阅读时会跳过。点选后可恢复到本书。"
        } else {
            "点选图片后移除：只从本书去掉，阅读时跳过，不会改动原压缩包或文件夹里的文件，之后可在「已移除」恢复。"
        }
        countView.text = "已选 ${selected.size} 张"
        actionBtn.text = if (showRemoved) "恢复所选" else "移除所选"
        val on = selected.isNotEmpty() && !busy
        actionBtn.isEnabled = on
        actionBtn.alpha = if (on) 1f else 0.4f
    }

    private fun toggle(docId: String) {
        if (busy) return
        if (!selected.remove(docId)) selected.add(docId)
        adapter.notifyDataSetChanged()
        updateUi()
    }

    private fun onAction() {
        if (busy || selected.isEmpty()) return
        val docs = selected.toList()
        if (!showRemoved) {
            val active = entries.count { !it.hidden }
            if (docs.size >= active) {
                Toast.makeText(this, "至少保留 1 页，不能全部移除", Toast.LENGTH_SHORT).show()
                return
            }
            val n = docs.size
            confirmDialog(
                this,
                "移除所选页面？",
                "将从本书移除 $n 页，阅读时会跳过这些页。\n原压缩包 / 文件夹里的图片不会被删除，之后可以在「已移除」里恢复。",
                "移除"
            ) { commit(docs, true) }
        } else {
            commit(docs, false)
        }
    }

    private fun commit(docs: List<String>, hide: Boolean) {
        if (busy) return
        busy = true
        updateUi()
        lifecycleScope.launch {
            val before = entries.count { it.hidden }
            val fresh = withContext(Dispatchers.IO) {
                app.db.setPagesHidden(bookId, docs, hide)
                app.db.pageEntries(bookId)
            }
            busy = false
            val after = fresh.count { it.hidden }
            val delta = if (hide) after - before else before - after
            applyEntries(fresh)
            if (delta > 0) {
                changed = true
                setResult(Activity.RESULT_OK)
                Toast.makeText(
                    this@PagesActivity,
                    if (hide) "已移除 $delta 页" else "已恢复 $delta 页",
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                Toast.makeText(this@PagesActivity, "至少保留 1 页，没有改动", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun loadThumb(iv: ImageView, uri: Uri) {
        iv.tag = uri
        val key = uri.toString()
        val hit = thumbCache.get(key)
        if (hit != null && !hit.isRecycled) {
            iv.setImageBitmap(hit)
            return
        }
        iv.setImageDrawable(null)
        val appCtx = applicationContext as App
        val w = cellW
        val h = cellH
        appCtx.io.launch {
            val bmp = decodeThumb(appCtx, uri, w, h, 700_000)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (bmp != null) {
                    thumbCache.put(key, bmp)
                    if (iv.tag == uri) iv.setImageBitmap(bmp)
                }
            }
        }
    }

    private inner class PageAdapter : RecyclerView.Adapter<PageAdapter.VH>() {

        inner class VH(
            val cell: FrameLayout,
            val img: ImageView,
            val border: View,
            val label: TextView,
            val check: TextView
        ) : RecyclerView.ViewHolder(cell)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val c = parent.context
            val cell = FrameLayout(c).apply {
                layoutParams = RecyclerView.LayoutParams(cellW, cellH).apply {
                    setMargins(c.dp(3), c.dp(3), c.dp(3), c.dp(3))
                }
            }
            val img = ImageView(c).apply {
                layoutParams = FrameLayout.LayoutParams(MP, MP).apply {
                    setMargins(c.dp(1), c.dp(1), c.dp(1), c.dp(1))
                }
                scaleType = ImageView.ScaleType.FIT_CENTER
                background = c.roundBg(C.surface, 12)
                clipToOutline = true
            }
            cell.addView(img)
            val border = View(c).apply {
                layoutParams = FrameLayout.LayoutParams(MP, MP)
                background = c.roundBg(0x00000000, 12, C.accent, 2.5f)
                visibility = View.GONE
            }
            cell.addView(border)
            val label = c.tv("", 10.5f, C.text, true).apply {
                gravity = Gravity.CENTER
                setPadding(c.dp(6), c.dp(3), c.dp(6), c.dp(3))
                background = c.roundBg(0xCC000000.toInt(), 7)
            }
            cell.addView(label, FrameLayout.LayoutParams(WC, WC, Gravity.BOTTOM or Gravity.START).apply {
                marginStart = c.dp(6)
                bottomMargin = c.dp(6)
            })
            val size = c.dp(22)
            val check = c.tv("", 12f, C.onAccent, true).apply {
                gravity = Gravity.CENTER
            }
            cell.addView(check, FrameLayout.LayoutParams(size, size, Gravity.TOP or Gravity.END).apply {
                marginEnd = c.dp(6)
                topMargin = c.dp(6)
            })
            return VH(cell, img, border, label, check)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val list = currentList()
            if (position >= list.size) return
            val e = list[position]
            val c = holder.cell.context
            val tree = treeUri ?: return
            loadThumb(holder.img, Pages.uri(tree, e.docId))
            holder.label.text = if (showRemoved) {
                "原第 ${(rawIndex[e.docId] ?: 0) + 1} 页"
            } else {
                "第 ${position + 1} 页"
            }
            val sel = e.docId in selected
            holder.border.visibility = if (sel) View.VISIBLE else View.GONE
            holder.check.text = if (sel) "✓" else ""
            holder.check.background = if (sel) {
                c.roundBg(C.accent, 11)
            } else {
                c.roundBg(0x66000000, 11, 0x99FFFFFF.toInt(), 1)
            }
            holder.cell.setOnClickListener { toggle(e.docId) }
        }

        override fun getItemCount(): Int = currentList().size
    }
}
