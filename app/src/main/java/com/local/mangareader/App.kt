package com.local.mangareader

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class App : Application() {
    lateinit var db: Db
    private lateinit var sp: SharedPreferences
    val io: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        db = Db(this)
        sp = getSharedPreferences("settings", Context.MODE_PRIVATE)
    }

    var privacyMode: Boolean
        get() = sp.getBoolean("privacy", true)
        set(value) {
            sp.edit().putBoolean("privacy", value).apply()
        }

    /** 自动滚动速度，单位 dp/秒；范围 10~210 */
    var autoScrollSpeed: Int
        get() = sp.getInt("auto_scroll_speed", 60).coerceIn(10, 210)
        set(value) {
            sp.edit().putInt("auto_scroll_speed", value.coerceIn(10, 210)).apply()
        }

    /** 横向自动翻页的间隔，单位秒；范围 1~30 */
    var autoPageSec: Int
        get() = sp.getInt("auto_page_sec", 5).coerceIn(1, 30)
        set(value) {
            sp.edit().putInt("auto_page_sec", value.coerceIn(1, 30)).apply()
        }

    /** 书库是否按漫画名称排序；false 表示按最近阅读 */
    var sortByName: Boolean
        get() = sp.getBoolean("sort_by_name", true)
        set(value) {
            sp.edit().putBoolean("sort_by_name", value).apply()
        }

    /** 书库默认封面宫格；false 为列表 */
    var libraryGrid: Boolean
        get() = sp.getBoolean("library_grid", true)
        set(value) {
            sp.edit().putBoolean("library_grid", value).apply()
        }

    /** 阅读器亮度：0 = 跟随系统，1~100 = 屏幕亮度的百分比（只影响阅读器这一个窗口） */
    var readerBrightness: Int
        get() = sp.getInt("reader_brightness", 0).coerceIn(0, 100)
        set(value) {
            sp.edit().putInt("reader_brightness", value.coerceIn(0, 100)).apply()
        }

    /** 阅读器背景色：0 纯黑、1 深灰、2 护眼米色 */
    var readerBg: Int
        get() = sp.getInt("reader_bg", 0).coerceIn(0, 2)
        set(value) {
            sp.edit().putInt("reader_bg", value.coerceIn(0, 2)).apply()
        }

    /** 阅读时屏幕方向：0 自动、1 锁定竖屏、2 锁定横屏 */
    var readerLock: Int
        get() = sp.getInt("reader_lock", 0).coerceIn(0, 2)
        set(value) {
            sp.edit().putInt("reader_lock", value.coerceIn(0, 2)).apply()
        }

    /** 横向整页翻页效果：false 滑动、true 淡入淡出 */
    var readerPageFade: Boolean
        get() = sp.getBoolean("reader_page_fade", false)
        set(value) {
            sp.edit().putBoolean("reader_page_fade", value).apply()
        }

    /** 点击左右两侧分区翻页；默认关闭，保留双击呼出菜单的防误触方式 */
    var tapZones: Boolean
        get() = sp.getBoolean("tap_zones", false)
        set(value) {
            sp.edit().putBoolean("tap_zones", value).apply()
        }

    /** 音量键翻页：音量上键上一页、下键下一页（纵向时滚动一屏）；默认关闭 */
    var volumePaging: Boolean
        get() = sp.getBoolean("volume_paging", false)
        set(value) {
            sp.edit().putBoolean("volume_paging", value).apply()
        }

    /** 最近搜索关键词，最新的在前，最多 6 条（用换行分隔保存） */
    var searchHistory: List<String>
        get() = sp.getString("search_history", "").orEmpty().split('\n').filter { it.isNotBlank() }
        set(value) {
            val clean = value.map { it.replace('\n', ' ').replace('\r', ' ').trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .take(6)
            sp.edit().putString("search_history", clean.joinToString("\n")).apply()
        }
}

val Context.app: App
    get() = applicationContext as App
