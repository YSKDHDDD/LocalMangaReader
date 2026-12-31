package com.local.mangareader

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout

/** 应用标记：琥珀色圆角方块 + 摊开的书页，用在书库标题旁和空状态 */
class AppLogoView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pagePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = C.onAccent }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = C.accent
        alpha = 235
        strokeCap = Paint.Cap.ROUND
    }
    private val rect = RectF()
    private val path = Path()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val s = minOf(w, h)
        val ox = (w - s) / 2f
        val oy = (h - s) / 2f
        rect.set(ox, oy, ox + s, oy + s)
        bgPaint.shader = LinearGradient(
            ox, oy, ox + s * 0.95f, oy + s,
            0xFFF8C162.toInt(), 0xFFDD9930.toInt(), Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rect, s * 0.28f, s * 0.28f, bgPaint)

        val cx = ox + s * 0.5f
        val gap = s * 0.021f
        val outerL = ox + s * 0.20f
        val outerR = ox + s * 0.80f
        val topIn = oy + s * 0.305f
        val topOut = oy + s * 0.345f
        val botIn = oy + s * 0.705f
        val botOut = oy + s * 0.665f

        // 左页
        path.reset()
        path.moveTo(cx - gap, topIn)
        path.quadTo(cx - s * 0.17f, topIn - s * 0.045f, outerL, topOut)
        path.lineTo(outerL, botOut)
        path.quadTo(cx - s * 0.17f, botIn - s * 0.045f, cx - gap, botIn)
        path.close()
        canvas.drawPath(path, pagePaint)
        // 右页（镜像）
        path.reset()
        path.moveTo(cx + gap, topIn)
        path.quadTo(cx + s * 0.17f, topIn - s * 0.045f, outerR, topOut)
        path.lineTo(outerR, botOut)
        path.quadTo(cx + s * 0.17f, botIn - s * 0.045f, cx + gap, botIn)
        path.close()
        canvas.drawPath(path, pagePaint)

        // 书页上的文字线
        linePaint.strokeWidth = s * 0.034f
        val lx0 = ox + s * 0.265f
        val lx1 = ox + s * 0.435f
        val ly1 = oy + s * 0.455f
        val ly2 = oy + s * 0.555f
        canvas.drawLine(lx0, ly1, lx1, ly1, linePaint)
        canvas.drawLine(lx0, ly2, lx1 - s * 0.035f, ly2, linePaint)
        val rx0 = ox + s * 0.565f
        val rx1 = ox + s * 0.735f
        canvas.drawLine(rx0, ly1, rx1, ly1, linePaint)
        canvas.drawLine(rx0 + s * 0.035f, ly2, rx1, ly2, linePaint)
    }
}

/** 细圆角进度条：轨道 + 填充，两端都是圆头，0 时不显示填充 */
class ThinProgressView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    var fraction: Float = 0f
        set(v) {
            val nv = v.coerceIn(0f, 1f)
            if (field != nv) {
                field = nv
                invalidate()
            }
        }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = C.line }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = C.accent }
    private val r = RectF()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val rad = h / 2f
        r.set(0f, 0f, w, h)
        canvas.drawRoundRect(r, rad, rad, trackPaint)
        if (fraction > 0f) {
            r.set(0f, 0f, maxOf(w * fraction, h), h)
            canvas.drawRoundRect(r, rad, rad, fillPaint)
        }
    }
}

/** 固定宽高比的容器：按已定宽度推算高度，用于宫格封面 */
class RatioFrameLayout @JvmOverloads constructor(
    ctx: Context,
    attrs: AttributeSet? = null,
    private val ratio: Float = 1.4f
) : FrameLayout(ctx, attrs) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val wMode = MeasureSpec.getMode(widthMeasureSpec)
        val wSize = MeasureSpec.getSize(widthMeasureSpec)
        if (wMode == MeasureSpec.EXACTLY && wSize > 0) {
            val h = (wSize * ratio).toInt()
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
        } else {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }
}

/** 自动换行的流式容器：一行放不下就换到下一行，用于搜索历史胶囊等小标签 */
class FlowLayout @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : ViewGroup(ctx, attrs) {
    private val hGap = ctx.dp(8)
    private val vGap = ctx.dp(8)

    private fun measureChild(c: View, avail: Int) {
        c.measure(
            MeasureSpec.makeMeasureSpec(avail, MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        )
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val avail = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        var x = 0
        var y = 0
        var rowH = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == View.GONE) continue
            measureChild(c, avail)
            val cw = c.measuredWidth
            val ch = c.measuredHeight
            if (x > 0 && x + cw > avail) {
                x = 0
                y += rowH + vGap
                rowH = 0
            }
            x += cw + hGap
            if (ch > rowH) rowH = ch
        }
        val h = y + rowH + paddingTop + paddingBottom
        setMeasuredDimension(
            resolveSize(avail + paddingLeft + paddingRight, widthMeasureSpec),
            resolveSize(h, heightMeasureSpec)
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val avail = (r - l - paddingLeft - paddingRight).coerceAtLeast(0)
        var x = paddingLeft
        var y = paddingTop
        var rowH = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == View.GONE) continue
            val cw = c.measuredWidth
            val ch = c.measuredHeight
            if (x > paddingLeft && x + cw > paddingLeft + avail) {
                x = paddingLeft
                y += rowH + vGap
                rowH = 0
            }
            c.layout(x, y, x + cw, y + ch)
            x += cw + hGap
            if (ch > rowH) rowH = ch
        }
    }
}

/** 胶囊开关：用于设置里的「隐私模式」，比系统 CheckBox 更统一 */
class PillSwitch @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    var onCheckedChange: ((Boolean) -> Unit)? = null

    private var checked = false
    private var anim = 0f
    private var animator: ValueAnimator? = null
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val eval = ArgbEvaluator()
    private val rect = RectF()

    init {
        isClickable = true
        isFocusable = true
        setOnClickListener { setChecked(!checked, true, true) }
    }

    fun isChecked(): Boolean = checked

    fun setChecked(v: Boolean, animate: Boolean = true, notify: Boolean = false) {
        if (checked == v) return
        checked = v
        animator?.cancel()
        if (animate) {
            animator = ValueAnimator.ofFloat(anim, if (v) 1f else 0f).apply {
                duration = 170
                addUpdateListener {
                    anim = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        } else {
            anim = if (v) 1f else 0f
            invalidate()
        }
        if (notify) onCheckedChange?.invoke(v)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(resolveSize(context.dp(48), widthMeasureSpec), resolveSize(context.dp(28), heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val rad = h / 2f
        rect.set(0f, 0f, w, h)
        trackPaint.color = eval.evaluate(anim, 0xFF2B2F37.toInt(), C.accent) as Int
        canvas.drawRoundRect(rect, rad, rad, trackPaint)
        val margin = context.dp(3).toFloat()
        val knobR = rad - margin
        val kx = margin + knobR + (w - 2f * (margin + knobR)) * anim
        knobPaint.color = eval.evaluate(anim, 0xFF9AA1AC.toInt(), C.onAccent) as Int
        canvas.drawCircle(kx, rad, knobR, knobPaint)
    }
}
