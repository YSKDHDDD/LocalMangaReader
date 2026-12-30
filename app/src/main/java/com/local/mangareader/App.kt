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
}

val Context.app: App
    get() = applicationContext as App
