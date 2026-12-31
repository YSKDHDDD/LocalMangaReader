package com.local.mangareader

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

const val MODE_VERTICAL = 0
const val MODE_HORIZONTAL = 1

data class Book(
    val id: Long,
    val title: String,
    val treeUri: String,
    val docId: String,
    val mode: Int,
    val modeManual: Boolean,
    val pageCount: Int,
    val progressPage: Int,
    val progressOffset: Float,
    val lastReadAt: Long,
    val rtl: Boolean,
    val coverDoc: String?,
    val pinned: Boolean = false
)

data class Category(val id: Long, val name: String)

/** 一页的存储状态：hidden=true 表示用户已把它从本书移除（文件本身不删，可恢复） */
data class PageEntry(val docId: String, val hidden: Boolean)

class Db(context: Context) : SQLiteOpenHelper(context, "library.db", null, 4) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE books(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                tree_uri TEXT NOT NULL,
                doc_id TEXT NOT NULL,
                mode INTEGER NOT NULL DEFAULT 1,
                mode_manual INTEGER NOT NULL DEFAULT 0,
                page_count INTEGER NOT NULL DEFAULT 0,
                progress_page INTEGER NOT NULL DEFAULT 0,
                progress_offset REAL NOT NULL DEFAULT 0,
                last_read_at INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL DEFAULT 0,
                rtl INTEGER NOT NULL DEFAULT 1,
                pinned INTEGER NOT NULL DEFAULT 0)"""
        )
        db.execSQL(
            "CREATE TABLE pages(book_id INTEGER NOT NULL, idx INTEGER NOT NULL, doc_id TEXT NOT NULL, " +
                "hidden INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(book_id, idx))"
        )
        db.execSQL("CREATE INDEX idx_books_tree ON books(tree_uri, doc_id)")
        createCategoryTables(db)
        createBookmarkTable(db)
    }

    private fun createBookmarkTable(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS bookmarks(id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "book_id INTEGER NOT NULL, page INTEGER NOT NULL, created_at INTEGER NOT NULL, UNIQUE(book_id, page))"
        )
    }

    private fun createCategoryTables(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS categories(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, position INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE TABLE IF NOT EXISTS book_categories(book_id INTEGER NOT NULL, category_id INTEGER NOT NULL, PRIMARY KEY(book_id, category_id))")
    }

    /** 升级只新增表/列，保留已有书库、进度和页面记录 */
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createCategoryTables(db)
        if (oldVersion < 3) {
            // 旧库的 pages 没有 hidden 列：补上后默认全部可见
            runCatching { db.execSQL("ALTER TABLE pages ADD COLUMN hidden INTEGER NOT NULL DEFAULT 0") }
        }
        if (oldVersion < 4) {
            // 旧库的 books 没有 pinned 列：补上后默认不置顶；书签表按需新建
            runCatching { db.execSQL("ALTER TABLE books ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0") }
            createBookmarkTable(db)
        }
    }

    private val cols =
        "id,title,tree_uri,doc_id,mode,mode_manual,page_count,progress_page,progress_offset,last_read_at,rtl," +
            "(SELECT doc_id FROM pages WHERE pages.book_id = books.id AND hidden=0 ORDER BY idx LIMIT 1),pinned"

    private fun read(c: Cursor) = Book(
        id = c.getLong(0),
        title = c.getString(1),
        treeUri = c.getString(2),
        docId = c.getString(3),
        mode = c.getInt(4),
        modeManual = c.getInt(5) == 1,
        pageCount = c.getInt(6),
        progressPage = c.getInt(7),
        progressOffset = c.getFloat(8),
        lastReadAt = c.getLong(9),
        rtl = c.getInt(10) == 1,
        coverDoc = if (c.isNull(11)) null else c.getString(11),
        pinned = c.getInt(12) == 1
    )

    fun listBooks(): List<Book> {
        val out = ArrayList<Book>()
        readableDatabase.rawQuery("SELECT $cols FROM books ORDER BY last_read_at DESC, id DESC", null).use { c ->
            while (c.moveToNext()) out.add(read(c))
        }
        return out
    }

    fun getBook(id: Long): Book? {
        readableDatabase.rawQuery("SELECT $cols FROM books WHERE id=?", arrayOf(id.toString())).use { c ->
            if (c.moveToFirst()) return read(c)
        }
        return null
    }

    fun findBook(treeUri: String, docId: String): Book? {
        readableDatabase.rawQuery("SELECT $cols FROM books WHERE tree_uri=? AND doc_id=?", arrayOf(treeUri, docId)).use { c ->
            if (c.moveToFirst()) return read(c)
        }
        return null
    }

    /** 存于应用私有目录的书（压缩包解压副本、相册图片副本）：doc_id 记录来源，tree_uri 以 local: 开头 */
    fun findLocalBook(docId: String): Book? {
        readableDatabase.rawQuery(
            "SELECT $cols FROM books WHERE doc_id=? AND tree_uri LIKE 'local:%' LIMIT 1",
            arrayOf(docId)
        ).use { c ->
            if (c.moveToFirst()) return read(c)
        }
        return null
    }

    fun booksDocIds(treeUri: String): Set<String> {
        val out = HashSet<String>()
        readableDatabase.rawQuery("SELECT doc_id FROM books WHERE tree_uri=?", arrayOf(treeUri)).use { c ->
            while (c.moveToNext()) out.add(c.getString(0))
        }
        return out
    }

    /** 本书全部页面（含已移除的），按原始顺序 */
    fun pageEntries(bookId: Long): List<PageEntry> {
        val out = ArrayList<PageEntry>()
        readableDatabase.rawQuery("SELECT doc_id, hidden FROM pages WHERE book_id=? ORDER BY idx", arrayOf(bookId.toString())).use { c ->
            while (c.moveToNext()) out.add(PageEntry(c.getString(0), c.getInt(1) == 1))
        }
        return out
    }

    /** 阅读时实际展示的页面（未移除的），索引即阅读页码顺序 */
    fun pagesOf(bookId: Long): List<String> = pageEntries(bookId).filter { !it.hidden }.map { it.docId }

    private fun insertPages(db: SQLiteDatabase, bookId: Long, pages: List<String>, hidden: Set<String> = emptySet()) {
        val st = db.compileStatement("INSERT INTO pages(book_id, idx, doc_id, hidden) VALUES(?,?,?,?)")
        pages.forEachIndexed { i, p ->
            st.clearBindings()
            st.bindLong(1, bookId)
            st.bindLong(2, i.toLong())
            st.bindString(3, p)
            st.bindLong(4, if (p in hidden) 1L else 0L)
            st.executeInsert()
        }
        st.close()
    }

    fun insertBook(treeUri: String, docId: String, title: String, mode: Int, pages: List<String>): Long {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val now = System.currentTimeMillis()
            val cv = ContentValues().apply {
                put("title", title)
                put("tree_uri", treeUri)
                put("doc_id", docId)
                put("mode", mode)
                put("mode_manual", 0)
                put("page_count", pages.size)
                put("progress_page", 0)
                put("progress_offset", 0f)
                put("last_read_at", now)
                put("created_at", now)
                put("rtl", 1)
            }
            val id = db.insertOrThrow("books", null, cv)
            insertPages(db, id, pages)
            db.setTransactionSuccessful()
            return id
        } finally {
            db.endTransaction()
        }
    }

    /** 重新扫描已导入的漫画：保留进度和已移除的页面，按用户在导入页的选择更新方向 */
    fun refreshBook(id: Long, title: String, mode: Int, pages: List<String>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val old = getBook(id) ?: return
            // 旧的移除记录按 doc_id 继承；至少要留一页可读
            val prevHidden = HashSet<String>()
            db.rawQuery("SELECT doc_id FROM pages WHERE book_id=? AND hidden=1", arrayOf(id.toString())).use { c ->
                while (c.moveToNext()) prevHidden.add(c.getString(0))
            }
            var keepHidden = pages.filter { it in prevHidden }.toSet()
            if (keepHidden.size >= pages.size) keepHidden = emptySet()
            val visible = pages.size - keepHidden.size
            val cv = ContentValues().apply {
                put("title", title)
                put("mode", mode)
                put("page_count", visible)
                put("progress_page", old.progressPage.coerceIn(0, (visible - 1).coerceAtLeast(0)))
            }
            db.update("books", cv, "id=?", arrayOf(id.toString()))
            db.delete("pages", "book_id=?", arrayOf(id.toString()))
            insertPages(db, id, pages, keepHidden)
            // 页数变少时，超出现有页数范围的书签一并清掉
            db.delete("bookmarks", "book_id=? AND page>=?", arrayOf(id.toString(), visible.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * 从本书移除（hidden=true）或恢复（hidden=false）指定页面。
     * 只改数据库标记，不动原始文件夹/压缩包或私有目录里的图片文件，之后可以恢复。
     * 至少保留一页可读：会把所有页面都移除的请求直接忽略。
     */
    fun setPagesHidden(bookId: Long, docIds: Collection<String>, hidden: Boolean) {
        if (docIds.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val st = db.compileStatement("UPDATE pages SET hidden=? WHERE book_id=? AND doc_id=?")
            for (d in docIds) {
                st.clearBindings()
                st.bindLong(1, if (hidden) 1L else 0L)
                st.bindLong(2, bookId)
                st.bindString(3, d)
                st.executeUpdateDelete()
            }
            st.close()
            if (hidden) {
                val remain = db.rawQuery(
                    "SELECT COUNT(*) FROM pages WHERE book_id=? AND hidden=0",
                    arrayOf(bookId.toString())
                ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
                if (remain == 0) return
            }
            db.execSQL(
                "UPDATE books SET page_count=(SELECT COUNT(*) FROM pages WHERE book_id=? AND hidden=0), " +
                    "progress_page=MIN(progress_page, MAX((SELECT COUNT(*) FROM pages WHERE book_id=? AND hidden=0) - 1, 0)) " +
                    "WHERE id=?",
                arrayOf<Any>(bookId, bookId, bookId)
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun setMode(id: Long, mode: Int) {
        writableDatabase.execSQL("UPDATE books SET mode=?, mode_manual=1 WHERE id=?", arrayOf<Any>(mode, id))
    }

    fun setRtl(id: Long, rtl: Boolean) {
        writableDatabase.execSQL("UPDATE books SET rtl=? WHERE id=?", arrayOf<Any>(if (rtl) 1 else 0, id))
    }

    fun setPinned(id: Long, pinned: Boolean) {
        writableDatabase.execSQL("UPDATE books SET pinned=? WHERE id=?", arrayOf<Any>(if (pinned) 1 else 0, id))
    }

    // ---------- 书签 ----------

    /** 本书所有已标记的页码（从 0 开始），按页码升序 */
    fun bookmarks(bookId: Long): List<Int> {
        val out = ArrayList<Int>()
        readableDatabase.rawQuery(
            "SELECT page FROM bookmarks WHERE book_id=? ORDER BY page",
            arrayOf(bookId.toString())
        ).use { c ->
            while (c.moveToNext()) out.add(c.getInt(0))
        }
        return out
    }

    /** 切换书签：已存在则删除，不存在则添加；返回操作后该页是否带书签 */
    fun toggleBookmark(bookId: Long, page: Int): Boolean {
        val db = writableDatabase
        val exists = db.rawQuery(
            "SELECT 1 FROM bookmarks WHERE book_id=? AND page=? LIMIT 1",
            arrayOf(bookId.toString(), page.toString())
        ).use { c -> c.moveToFirst() }
        if (exists) {
            db.delete("bookmarks", "book_id=? AND page=?", arrayOf(bookId.toString(), page.toString()))
            return false
        }
        db.execSQL(
            "INSERT OR IGNORE INTO bookmarks(book_id, page, created_at) VALUES(?,?,?)",
            arrayOf<Any>(bookId, page, System.currentTimeMillis())
        )
        return true
    }

    fun removeBookmark(bookId: Long, page: Int) {
        writableDatabase.delete("bookmarks", "book_id=? AND page=?", arrayOf(bookId.toString(), page.toString()))
    }

    /** 全部书的书签（book_id → 页码列表，升序），用于「最近」页的书签汇总 */
    fun allBookmarks(): Map<Long, List<Int>> {
        val out = HashMap<Long, ArrayList<Int>>()
        readableDatabase.rawQuery("SELECT book_id, page FROM bookmarks ORDER BY book_id, page", null).use { c ->
            while (c.moveToNext()) out.getOrPut(c.getLong(0)) { ArrayList() }.add(c.getInt(1))
        }
        return out
    }

    /** 用给定页码集合整体替换一本书的书签（备份导入用） */
    fun setBookmarks(bookId: Long, pages: Collection<Int>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("bookmarks", "book_id=?", arrayOf(bookId.toString()))
            for (p in pages.distinct()) {
                db.execSQL(
                    "INSERT OR IGNORE INTO bookmarks(book_id, page, created_at) VALUES(?,?,?)",
                    arrayOf<Any>(bookId, p, System.currentTimeMillis())
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** 备份导入：恢复一本书的进度、方向、置顶与翻页方向（不动页面列表） */
    fun restoreProgress(
        bookId: Long,
        mode: Int,
        modeManual: Boolean,
        progressPage: Int,
        progressOffset: Float,
        lastReadAt: Long,
        rtl: Boolean,
        pinned: Boolean
    ) {
        writableDatabase.execSQL(
            "UPDATE books SET mode=?, mode_manual=?, progress_page=?, progress_offset=?, last_read_at=?, rtl=?, pinned=? WHERE id=?",
            arrayOf<Any>(
                mode, if (modeManual) 1 else 0, progressPage, progressOffset, lastReadAt,
                if (rtl) 1 else 0, if (pinned) 1 else 0, bookId
            )
        )
    }

    /**
     * 撤销「移出书库」：按原来的记录把一本书连同页面、分类、书签一起写回数据库。
     * 原 id 仍空闲时沿用原 id，否则由数据库分配新 id；返回写入后的 id。
     */
    fun restoreBook(book: Book, pages: List<PageEntry>, cats: Set<Long>, marks: List<Int>): Long {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val taken = db.rawQuery("SELECT 1 FROM books WHERE id=?", arrayOf(book.id.toString())).use { it.moveToFirst() }
            val cv = ContentValues().apply {
                if (!taken) put("id", book.id)
                put("title", book.title)
                put("tree_uri", book.treeUri)
                put("doc_id", book.docId)
                put("mode", book.mode)
                put("mode_manual", if (book.modeManual) 1 else 0)
                put("page_count", book.pageCount)
                put("progress_page", book.progressPage)
                put("progress_offset", book.progressOffset)
                put("last_read_at", book.lastReadAt)
                put("created_at", System.currentTimeMillis())
                put("rtl", if (book.rtl) 1 else 0)
                put("pinned", if (book.pinned) 1 else 0)
            }
            val id = db.insertOrThrow("books", null, cv)
            insertPages(db, id, pages.map { it.docId }, pages.filter { it.hidden }.map { it.docId }.toSet())
            for (c in cats) {
                db.execSQL("INSERT OR IGNORE INTO book_categories(book_id, category_id) VALUES(?,?)", arrayOf<Any>(id, c))
            }
            for (p in marks) {
                db.execSQL(
                    "INSERT OR IGNORE INTO bookmarks(book_id, page, created_at) VALUES(?,?,?)",
                    arrayOf<Any>(id, p, System.currentTimeMillis())
                )
            }
            db.setTransactionSuccessful()
            return id
        } finally {
            db.endTransaction()
        }
    }

    fun updateProgress(id: Long, page: Int, offset: Float) {
        val cv = ContentValues().apply {
            put("progress_page", page)
            put("progress_offset", offset)
            put("last_read_at", System.currentTimeMillis())
        }
        writableDatabase.update("books", cv, "id=?", arrayOf(id.toString()))
    }

    fun removeBook(id: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("book_categories", "book_id=?", arrayOf(id.toString()))
            db.delete("bookmarks", "book_id=?", arrayOf(id.toString()))
            db.delete("pages", "book_id=?", arrayOf(id.toString()))
            db.delete("books", "id=?", arrayOf(id.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // ---------- 分类 ----------

    fun listCategories(): List<Category> {
        val out = ArrayList<Category>()
        readableDatabase.rawQuery("SELECT id, name FROM categories ORDER BY position, id", null).use { c ->
            while (c.moveToNext()) out.add(Category(c.getLong(0), c.getString(1)))
        }
        return out
    }

    /** 新建分类；已有同名（忽略首尾空格）则直接返回原来的分类 id */
    fun addCategory(rawName: String): Long {
        val name = rawName.trim()
        val db = writableDatabase
        val exist = db.rawQuery("SELECT id FROM categories WHERE name=? LIMIT 1", arrayOf(name)).use { c ->
            if (c.moveToFirst()) c.getLong(0) else null
        }
        if (exist != null) return exist
        val pos = db.rawQuery("SELECT COALESCE(MAX(position), 0) + 1 FROM categories", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 1
        }
        val cv = ContentValues().apply {
            put("name", name)
            put("position", pos)
        }
        return db.insertOrThrow("categories", null, cv)
    }

    fun renameCategory(id: Long, rawName: String) {
        val name = rawName.trim()
        val cv = ContentValues().apply { put("name", name) }
        writableDatabase.update("categories", cv, "id=?", arrayOf(id.toString()))
    }

    fun deleteCategory(id: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("book_categories", "category_id=?", arrayOf(id.toString()))
            db.delete("categories", "id=?", arrayOf(id.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** 每本书所属的分类 id 集合（没有分类的书不会出现在结果里） */
    fun bookCategoryMap(): Map<Long, Set<Long>> {
        val tmp = HashMap<Long, HashSet<Long>>()
        readableDatabase.rawQuery("SELECT book_id, category_id FROM book_categories", null).use { c ->
            while (c.moveToNext()) {
                val b = c.getLong(0)
                tmp.getOrPut(b) { HashSet() }.add(c.getLong(1))
            }
        }
        return tmp
    }

    fun setBookCategories(bookId: Long, categoryIds: Set<Long>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("book_categories", "book_id=?", arrayOf(bookId.toString()))
            for (cid in categoryIds) {
                db.execSQL(
                    "INSERT OR IGNORE INTO book_categories(book_id, category_id) VALUES(?,?)",
                    arrayOf<Any>(bookId, cid)
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}
