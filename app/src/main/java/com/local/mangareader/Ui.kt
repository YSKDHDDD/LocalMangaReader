package com.local.mangareader

import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.icu.text.Collator
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale

/** 调色板：深色底、单一琥珀色强调，保证阅读时只看到画面 */
object C {
    val bg = 0xFF0E0F12.toInt()
    val surface = 0xFF1A1C21.toInt()
    val surfaceHi = 0xFF24272E.toInt()
    val text = 0xFFF2F3F5.toInt()
    val dim = 0xFF8B9099.toInt()
    val accent = 0xFFF0B24A.toInt()
    val onAccent = 0xFF15161A.toInt()
    val line = 0xFF2A2D34.toInt()
}

const val MP = ViewGroup.LayoutParams.MATCH_PARENT
const val WC = ViewGroup.LayoutParams.WRAP_CONTENT

/** 页面占位提示（加载中 / 图片无法显示）的居中文字绘制，只在主线程绘制时使用 */
private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }

fun drawPageHint(canvas: Canvas, w: Int, h: Int, title: String, sub: String?, density: Float) {
    val p = hintPaint
    p.typeface = Typeface.DEFAULT
    p.color = 0xFFC9CDD4.toInt()
    p.textSize = 15f * density
    val cx = w / 2f
    val cy = h / 2f
    if (sub.isNullOrEmpty()) {
        canvas.drawText(title, cx, cy - (p.ascent() + p.descent()) / 2f, p)
    } else {
        val dy = 13f * density
        canvas.drawText(title, cx, cy - dy - (p.ascent() + p.descent()) / 2f, p)
        p.color = 0xFF8B9099.toInt()
        p.textSize = 12.5f * density
        canvas.drawText(sub, cx, cy + dy - (p.ascent() + p.descent()) / 2f, p)
    }
}

fun Context.dp(v: Number): Int = (v.toFloat() * resources.displayMetrics.density + 0.5f).toInt()
fun Context.dpF(v: Number): Float = v.toFloat() * resources.displayMetrics.density

fun Context.roundBg(color: Int, radiusDp: Number, strokeColor: Int? = null, strokeDp: Number = 1): GradientDrawable {
    val g = GradientDrawable()
    g.shape = GradientDrawable.RECTANGLE
    g.cornerRadius = dpF(radiusDp)
    g.setColor(color)
    if (strokeColor != null) g.setStroke(dp(strokeDp), strokeColor)
    return g
}

fun Context.mediumTypeface(): Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

fun Context.tv(text: String, sizeSp: Float, color: Int, medium: Boolean = false): TextView {
    val t = TextView(this)
    t.text = text
    t.textSize = sizeSp
    t.setTextColor(color)
    t.includeFontPadding = false
    if (medium) t.typeface = mediumTypeface()
    return t
}

fun lp(w: Int, h: Int, weight: Float = 0f): LinearLayout.LayoutParams = LinearLayout.LayoutParams(w, h, weight)

fun View.rippleBackground() {
    val tv = TypedValue()
    if (context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)) {
        setBackgroundResource(tv.resourceId)
    }
}

/** 书库分类筛选的两个特殊值：全部、未分类；普通分类用数据库里的 id（>=1） */
const val FILTER_ALL = -1L
const val FILTER_UNCATEGORIZED = -2L

private val titleCollator: Collator = Collator.getInstance(Locale.CHINA)

/**
 * 漫画名称排序：中文按拼音顺序（Collator），数字按数值比较（「第2册」排在「第10册」前）。
 * 只用于书库列表排序（主线程）。
 */
fun compareTitles(a: String, b: String): Int {
    val ca = a.trim()
    val cb = b.trim()
    var i = 0
    var j = 0
    while (i < ca.length && j < cb.length) {
        val da = ca[i].isDigit()
        val db = cb[j].isDigit()
        if (da && db) {
            var i2 = i
            while (i2 < ca.length && ca[i2].isDigit()) i2++
            var j2 = j
            while (j2 < cb.length && cb[j2].isDigit()) j2++
            val na = ca.substring(i, i2).trimStart('0').ifEmpty { "0" }
            val nb = cb.substring(j, j2).trimStart('0').ifEmpty { "0" }
            val c = if (na.length != nb.length) na.length.compareTo(nb.length) else na.compareTo(nb)
            if (c != 0) return c
            i = i2
            j = j2
        } else {
            var i2 = i
            while (i2 < ca.length && !ca[i2].isDigit()) i2++
            var j2 = j
            while (j2 < cb.length && !cb[j2].isDigit()) j2++
            val c = titleCollator.compare(ca.substring(i, i2), cb.substring(j, j2))
            if (c != 0) return c
            i = i2
            j = j2
        }
    }
    return (ca.length - i).compareTo(cb.length - j)
}

fun confirmDialog(ctx: Context, title: String, message: String, positive: String, onPositive: () -> Unit) {
    val d = AlertDialog.Builder(ctx, R.style.AppDialog)
        .setTitle(title)
        .setMessage(message)
        .setNegativeButton("取消", null)
        .setPositiveButton(positive) { _, _ -> onPositive() }
        .create()
    d.show()
    d.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(C.accent)
    d.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(C.dim)
}
