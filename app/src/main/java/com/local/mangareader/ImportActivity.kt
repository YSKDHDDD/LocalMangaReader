package com.local.mangareader

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class ImportActivity : ComponentActivity() {

    class Row(val book: ScannedBook, var checked: Boolean, var mode: Int)

    private val rows = ArrayList<Row>()
    private lateinit var rowAdapter: RowAdapter
    private var treeUri: Uri? = null
    private var zipUris: List<String> = emptyList()
    private var galleryUris: List<String> = emptyList()
    private var galleryTitle: String = ""
    private lateinit var info: TextView
    private lateinit var countText: TextView
    private lateinit var importBtn: TextView
    private lateinit var footer: LinearLayout
    private lateinit var scanning: View
    private lateinit var scanText: TextView
    private lateinit var recycler: RecyclerView
    private lateinit var empty: View

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val s = intent.getStringExtra("tree")
        val zs = intent.getStringArrayListExtra("uris")
        val gs = intent.getStringArrayListExtra("gallery_uris")
        if (s == null && zs.isNullOrEmpty() && gs.isNullOrEmpty()) {
            finish()
            return
        }
        treeUri = s?.let { Uri.parse(it) }
        zipUris = zs ?: emptyList()
        galleryUris = gs ?: emptyList()
        galleryTitle = intent.getStringExtra("gallery_title")?.trim().orEmpty()
        if (app.privacyMode) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        WindowCompat.setDecorFitsSystemWindows(window, false)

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
        top.addView(tv("选择要导入的漫画", 18f, C.text, true).apply { setPadding(dp(4), 0, 0, 0) }, lp(0, WC, 1f))
        root.addView(top, lp(MP, WC))

        info = tv("", 12f, C.dim).apply {
            setPadding(dp(24), dp(2), dp(24), dp(8))
            setLineSpacing(0f, 1.3f)
        }
        root.addView(info, lp(MP, WC))

        val content = FrameLayout(this)
        root.addView(content, lp(MP, 0, 1f))

        recycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@ImportActivity)
            clipToPadding = false
            setPadding(0, dp(4), 0, dp(12))
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_NEVER
            visibility = View.GONE
        }
        rowAdapter = RowAdapter()
        recycler.adapter = rowAdapter
        content.addView(recycler, FrameLayout.LayoutParams(MP, MP))

        // 扫描中
        val scanBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            val pb = ProgressBar(this@ImportActivity).apply {
                isIndeterminate = true
                indeterminateTintList = ColorStateList.valueOf(C.accent)
            }
            addView(pb, LinearLayout.LayoutParams(dp(36), dp(36)))
            scanText = tv("正在扫描文件夹…", 14f, C.dim).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(16), 0, 0)
            }
            addView(scanText)
        }
        scanning = scanBox
        content.addView(scanning, FrameLayout.LayoutParams(MP, MP))

        // 没找到图片
        empty = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(36), 0, dp(36), dp(48))
            addView(tv("没有找到可导入的漫画", 20f, C.text, true).apply { gravity = Gravity.CENTER })
            addView(tv("文件夹里没有 jpg / png / webp 图片；压缩包里没有图片，或文件已损坏、带密码。请返回重新选择。", 14f, C.dim).apply {
                gravity = Gravity.CENTER
                setLineSpacing(0f, 1.35f)
                setPadding(0, dp(12), 0, 0)
            })
            visibility = View.GONE
        }
        content.addView(empty, FrameLayout.LayoutParams(MP, MP))

        // 底栏
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(22), dp(8), dp(16), dp(12))
            visibility = View.GONE
        }
        countText = tv("已选 0 册", 13f, C.dim)
        bar.addView(countText, lp(0, WC, 1f))
        importBtn = tv("导入", 15f, C.onAccent, true).apply {
            gravity = Gravity.CENTER
            background = rippleRoundBg(C.accent, 14, null, 1, 0x33000000)
            setPadding(dp(24), 0, dp(24), 0)
            setOnClickListener { doImport() }
        }
        bar.addView(importBtn, lp(WC, dp(46)))
        footer = bar
        root.addView(bar, lp(MP, WC))

        startScan()
    }

    private fun startScan() {
        val isGallery = galleryUris.isNotEmpty()
        val isZip = zipUris.isNotEmpty()
        scanText.text = when {
            isGallery -> "正在读取所选图片…"
            isZip -> "正在读取压缩包…"
            else -> "正在扫描文件夹…"
        }
        lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) {
                val out = ArrayList<ScannedBook>()
                if (isGallery) {
                    val id = GalleryBooks.docId(galleryUris)
                    out.add(
                        ScannedBook(
                            docId = id,
                            title = galleryTitle.ifEmpty { "相册图片" },
                            pages = emptyList(),
                            autoMode = GalleryBooks.detectMode(this@ImportActivity, galleryUris),
                            existing = app.db.findLocalBook(id) != null,
                            gallery = galleryUris
                        )
                    )
                } else if (isZip) {
                    zipUris.forEachIndexed { i, u ->
                        runOnUiThread { scanText.text = "正在读取压缩包 ${i + 1} / ${zipUris.size}…" }
                        val uri = Uri.parse(u)
                        val z = ZipBooks.scan(this@ImportActivity, uri) ?: return@forEachIndexed
                        val existing = app.db.findLocalBook(u) != null
                        out.add(
                            ScannedBook(
                                docId = u,
                                title = ZipBooks.titleOf(this@ImportActivity, uri),
                                pages = z.entries,
                                autoMode = z.mode,
                                existing = existing,
                                charset = z.charset
                            )
                        )
                    }
                } else {
                    val tu = treeUri
                    if (tu != null) {
                        val existing = app.db.booksDocIds(tu.toString())
                        out.addAll(Scanner.scan(this@ImportActivity, tu, existing) { n ->
                            runOnUiThread { scanText.text = "正在扫描文件夹… 已发现 $n 册" }
                        })
                    }
                }
                out
            }
            rows.clear()
            for (b in found) rows.add(Row(b, !b.existing, b.autoMode))
            rowAdapter.notifyDataSetChanged()
            scanning.visibility = View.GONE
            if (rows.isEmpty()) {
                empty.visibility = View.VISIBLE
                footer.visibility = View.GONE
                info.text = ""
            } else {
                recycler.visibility = View.VISIBLE
                footer.visibility = View.VISIBLE
                info.text = when {
                    isGallery -> "已选 ${galleryUris.size} 张 · 右侧可切换「纵向 / 横向」；确认后复制到应用私有目录，不改动相册原图"
                    isZip -> "找到 ${rows.size} 册 · 右侧可切换「纵向 / 横向」；确认后解压到应用私有目录，相册里看不到"
                    else -> "找到 ${rows.size} 册 · 右侧可切换「纵向 / 横向」，导入后在书库里也能改"
                }
                updateFooter()
            }
        }
    }

    private fun updateFooter() {
        val n = rows.count { it.checked }
        countText.text = "已选 $n / ${rows.size}"
        importBtn.isEnabled = n > 0
        importBtn.alpha = if (n > 0) 1f else 0.4f
        importBtn.text = if (n > 0) "导入 $n 册" else "导入"
    }

    private fun doImport() {
        val chosen = rows.filter { it.checked }
        if (chosen.isEmpty()) return
        importBtn.isEnabled = false
        recycler.visibility = View.GONE
        footer.visibility = View.GONE
        scanning.visibility = View.VISIBLE
        scanText.text = "正在导入…"
        lifecycleScope.launch {
            var ok = 0
            var fail = 0
            withContext(Dispatchers.IO) {
                for (r in chosen) {
                    if (importOne(r)) ok++ else fail++
                }
            }
            val msg = if (fail == 0) "已导入 $ok 册" else "已导入 $ok 册，$fail 册失败"
            Toast.makeText(this@ImportActivity, msg, Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    /** 导入一册：文件夹的书直接写数据库；压缩包解压、相册图片复制到应用私有目录再入库。需在 IO 线程调用 */
    private fun importOne(r: Row): Boolean {
        val b = r.book
        var madeDir: File? = null
        return try {
            val cs = b.charset
            if (b.gallery.isNotEmpty()) {
                // 相册图片：按选择顺序复制到私有目录，页面是私有目录里的普通文件
                val dir = Pages.galleryDir(this, b.docId)
                val exist = app.db.findLocalBook(b.docId)
                val oldDocs = if (exist != null) app.db.pageEntries(exist.id).map { it.docId } else emptyList()
                if (exist != null && oldDocs.size == b.gallery.size && dir.isDirectory &&
                    oldDocs.isNotEmpty() && oldDocs.all { File(dir, it).isFile }
                ) {
                    app.db.refreshBook(exist.id, b.title, r.mode, oldDocs)
                    return true
                }
                runOnUiThread { scanText.text = "正在复制《${b.title}》…" }
                if (dir.exists()) dir.deleteRecursively()
                if (!dir.mkdirs()) return false
                madeDir = dir
                val total = b.gallery.size
                val files = GalleryBooks.copy(this, b.gallery, dir) { done, tot ->
                    if (done == 1 || done == tot || done % 5 == 0) {
                        runOnUiThread { scanText.text = "正在复制《${b.title}》 $done / $tot" }
                    }
                }
                if (files == null || files.isEmpty()) {
                    runCatching { dir.deleteRecursively() }
                    madeDir = null
                    return false
                }
                val tree = Pages.localTree(dir)
                if (exist != null) {
                    app.db.refreshBook(exist.id, b.title, r.mode, files)
                } else {
                    app.db.insertBook(tree, b.docId, b.title, r.mode, files)
                }
                madeDir = null
                true
            } else if (cs != null) {
                // 压缩包：解压到私有目录，页面是私有目录里的普通文件
                val uriStr = b.docId
                val uri = Uri.parse(uriStr)
                val dir = Pages.zipDir(this, uriStr)
                val exist = app.db.findLocalBook(uriStr)
                val oldDocs = if (exist != null) app.db.pageEntries(exist.id).map { it.docId } else emptyList()
                if (exist != null && oldDocs.size == b.pages.size &&
                    dir.isDirectory && oldDocs.isNotEmpty() && oldDocs.all { File(dir, it).isFile }
                ) {
                    // 已解压过：只刷新目录信息，已移除的页面标记由 refreshBook 保留
                    app.db.refreshBook(exist.id, b.title, r.mode, oldDocs)
                    return true
                }
                runOnUiThread { scanText.text = "正在解压《${b.title}》…" }
                if (dir.exists()) dir.deleteRecursively()
                if (!dir.mkdirs()) return false
                madeDir = dir
                val total = b.pages.size
                val files = ZipBooks.extract(this, uri, b.pages, cs, dir) { done, tot ->
                    if (done == 1 || done == tot || done % 5 == 0) {
                        runOnUiThread { scanText.text = "正在解压《${b.title}》 $done / $tot" }
                    }
                }
                if (files == null || files.isEmpty()) {
                    runCatching { dir.deleteRecursively() }
                    madeDir = null
                    return false
                }
                val tree = Pages.localTree(dir)
                if (exist != null) {
                    app.db.refreshBook(exist.id, b.title, r.mode, files)
                } else {
                    app.db.insertBook(tree, uriStr, b.title, r.mode, files)
                }
                madeDir = null
                true
            } else {
                val tu = treeUri?.toString() ?: return false
                val ex = app.db.findBook(tu, b.docId)
                if (ex != null) app.db.refreshBook(ex.id, b.title, r.mode, b.pages)
                else app.db.insertBook(tu, b.docId, b.title, r.mode, b.pages)
                true
            }
        } catch (_: Throwable) {
            madeDir?.let { d -> runCatching { d.deleteRecursively() } }
            false
        }
    }

    private inner class RowAdapter : RecyclerView.Adapter<RowAdapter.VH>() {

        inner class VH(
            val row: LinearLayout,
            val cb: CheckBox,
            val title: TextView,
            val sub: TextView,
            val segV: TextView,
            val segH: TextView
        ) : RecyclerView.ViewHolder(row)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val c = parent.context
            val row = LinearLayout(c).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(c.dp(6), c.dp(10), c.dp(10), c.dp(10))
                background = c.rippleRoundBg(C.surface, 18, null, 1, 0x1AFFFFFF)
                layoutParams = RecyclerView.LayoutParams(MP, WC).apply {
                    setMargins(c.dp(16), c.dp(5), c.dp(16), c.dp(5))
                }
            }
            val cbTint = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(C.accent, 0xFF6C7380.toInt())
            )
            val cb = CheckBox(c).apply {
                buttonTintList = cbTint
                scaleX = 1.05f
                scaleY = 1.05f
            }
            row.addView(cb, LinearLayout.LayoutParams(c.dp(42), c.dp(42)))
            val mid = LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(c.dp(2), 0, c.dp(8), 0)
            }
            row.addView(mid, LinearLayout.LayoutParams(0, WC, 1f))
            val title = c.tv("", 15f, C.text, true).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setLineSpacing(0f, 1.15f)
            }
            mid.addView(title, LinearLayout.LayoutParams(MP, WC))
            val sub = c.tv("", 12f, C.dim).apply { setPadding(0, c.dp(5), 0, 0) }
            mid.addView(sub, LinearLayout.LayoutParams(MP, WC))

            val seg = LinearLayout(c).apply {
                orientation = LinearLayout.HORIZONTAL
                background = c.roundBg(C.surfaceHi, 11)
                setPadding(c.dp(3), c.dp(3), c.dp(3), c.dp(3))
            }
            val segV = c.tv("纵向", 13f, C.dim).apply {
                gravity = Gravity.CENTER
                setPadding(c.dp(10), 0, c.dp(10), 0)
            }
            val segH = c.tv("横向", 13f, C.dim).apply {
                gravity = Gravity.CENTER
                setPadding(c.dp(10), 0, c.dp(10), 0)
            }
            seg.addView(segV, LinearLayout.LayoutParams(WC, c.dp(34)))
            seg.addView(segH, LinearLayout.LayoutParams(WC, c.dp(34)))
            row.addView(seg, LinearLayout.LayoutParams(WC, WC))
            return VH(row, cb, title, sub, segV, segH)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val r = rows[position]
            val c = holder.row.context
            holder.title.text = r.book.title
            val pageCount = if (r.book.gallery.isNotEmpty()) r.book.gallery.size else r.book.pages.size
            holder.sub.text = "$pageCount 页" + if (r.book.existing) " · 已导入，再次导入会刷新目录" else ""
            holder.cb.setOnCheckedChangeListener(null)
            holder.cb.isChecked = r.checked
            holder.cb.setOnCheckedChangeListener { _, v ->
                r.checked = v
                updateFooter()
            }
            // 点整张卡片也能勾选 / 取消，不必瞄准小方框
            holder.row.setOnClickListener { holder.cb.toggle() }
            paintSeg(c, holder.segV, r.mode == MODE_VERTICAL)
            paintSeg(c, holder.segH, r.mode == MODE_HORIZONTAL)
            holder.segV.setOnClickListener { pick(holder, r, MODE_VERTICAL) }
            holder.segH.setOnClickListener { pick(holder, r, MODE_HORIZONTAL) }
        }

        private fun pick(holder: VH, r: Row, m: Int) {
            val pos = holder.bindingAdapterPosition
            if (pos == RecyclerView.NO_POSITION) return
            if (r.mode == m && r.checked) return
            r.mode = m
            r.checked = true
            notifyItemChanged(pos)
            updateFooter()
        }

        private fun paintSeg(c: Context, v: TextView, on: Boolean) {
            v.background = if (on) c.roundBg(C.accent, 8) else null
            v.setTextColor(if (on) C.onAccent else C.dim)
            v.typeface = if (on) c.mediumTypeface() else Typeface.DEFAULT
        }

        override fun getItemCount(): Int = rows.size
    }
}
