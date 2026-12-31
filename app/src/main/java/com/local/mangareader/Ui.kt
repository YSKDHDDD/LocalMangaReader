package com.local.mangareader

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.icu.text.Collator
import android.text.TextUtils
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale

/** 调色板：深色底、单一琥珀色强调，保证阅读时只看到画面 */
object C {
    val bg = 0xFF0C0D10.toInt()
    val surface = 0xFF16181D.toInt()
    val surfaceHi = 0xFF22252C.toInt()
    val text = 0xFFF3F4F6.toInt()
    val dim = 0xFF8E949E.toInt()
    val accent = 0xFFF2B450.toInt()
    val onAccent = 0xFF141518.toInt()
    val line = 0xFF2B2F37.toInt()
    val danger = 0xFFEF7070.toInt()
}

/** 阅读器背景色：纯黑 / 深灰 / 护眼米色；页面留白、放大层、工具栏下方都跟着变 */
object ReaderBackdrop {
    private val colors = intArrayOf(0xFF000000.toInt(), 0xFF1C1F24.toInt(), 0xFFEFE6D2.toInt())
    val names = arrayOf("纯黑", "深灰", "护眼")

    fun colorOf(idx: Int): Int = colors[idx.coerceIn(0, colors.lastIndex)]
}

/** 把字节数格式化成合适的单位，用于设置里的存储占用 */
fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
    return String.format(Locale.US, "%.2f MB", kb / 1024.0)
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
        p.color = 0xFF8E949E.toInt()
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

/** 圆角背景 + 水波纹点击反馈；rippleColor 太亮时可传更淡的值 */
fun Context.rippleRoundBg(
    color: Int,
    radiusDp: Number,
    strokeColor: Int? = null,
    strokeDp: Number = 1,
    rippleColor: Int = 0x24FFFFFF
): RippleDrawable {
    return RippleDrawable(
        ColorStateList.valueOf(rippleColor),
        roundBg(color, radiusDp, strokeColor, strokeDp),
        null
    )
}

/** 弹窗标题统一字号与颜色 */
fun dialogTitle(ctx: Context, text: String): TextView = ctx.tv(text, 18f, C.text, true).apply {
    maxLines = 2
    ellipsize = TextUtils.TruncateAt.END
    setLineSpacing(0f, 1.15f)
}

/** 弹窗正文容器：四周留白一致 */
fun dialogBox(ctx: Context): LinearLayout = LinearLayout(ctx).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(ctx.dp(24), ctx.dp(22), ctx.dp(24), ctx.dp(6))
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
    val box = dialogBox(ctx)
    box.addView(dialogTitle(ctx, title))
    box.addView(
        ctx.tv(message, 14f, C.dim).apply {
            setLineSpacing(0f, 1.45f)
            setPadding(0, ctx.dp(10), 0, 0)
        }
    )
    val d = AlertDialog.Builder(ctx, R.style.AppDialog)
        .setView(box)
        .setNegativeButton("取消", null)
        .setPositiveButton(positive) { _, _ -> onPositive() }
        .create()
    d.show()
    d.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(C.accent)
    d.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(C.dim)
}
