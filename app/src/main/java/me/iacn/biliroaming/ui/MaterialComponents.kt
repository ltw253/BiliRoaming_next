package me.iacn.biliroaming.ui

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * Material 3 基础组件与排版辅助（无 AppCompat / Material 库，framework 自绘）。
 */
internal object M3 {

    // ------------------------------------------------------------ type scale

    const val DISPLAY_SMALL = 36f
    const val HEADLINE_LARGE = 32f
    const val HEADLINE_MEDIUM = 28f
    const val HEADLINE_SMALL = 24f
    const val TITLE_LARGE = 22f
    const val TITLE_MEDIUM = 16f
    const val TITLE_SMALL = 14f
    const val BODY_LARGE = 16f
    const val BODY_MEDIUM = 14f
    const val BODY_SMALL = 12f
    const val LABEL_LARGE = 14f
    const val LABEL_MEDIUM = 12f
    const val LABEL_SMALL = 11f

    fun typeface(weight: Int): Typeface = when (weight) {
        500 -> Typeface.create("sans-serif-medium", Typeface.NORMAL)
        700 -> Typeface.create("sans-serif", Typeface.BOLD)
        else -> Typeface.create("sans-serif", Typeface.NORMAL)
    }

    fun style(
        view: TextView,
        sizeSp: Float,
        weight: Int = 400,
        letterSpacing: Float = 0f,
        color: Int = 0,
    ) {
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        view.typeface = typeface(weight)
        view.letterSpacing = letterSpacing
        if (color != 0) view.setTextColor(color)
    }

    // ------------------------------------------------------------ animation

    fun emphasizedDecelerate(): PathInterpolator = PathInterpolator(0.05f, 0.7f, 0.1f, 1f)
    fun standard(): PathInterpolator = PathInterpolator(0.2f, 0f, 0f, 1f)

    fun playEntrance(view: View) {
        view.alpha = 0f
        view.scaleX = 0.94f
        view.scaleY = 0.94f
        view.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(260L)
            .setInterpolator(emphasizedDecelerate())
            .start()
    }

    // ------------------------------------------------------------ drawable

    fun ripple(context: Context, color: Int, radiusPx: Float = 0f): RippleDrawable {
        val content = if (radiusPx > 0f) {
            GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = radiusPx
            }
        } else null
        val mask = if (radiusPx > 0f) {
            GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = radiusPx
            }
        } else null
        return RippleDrawable(ColorStateList.valueOf(color), content, mask)
    }
}

/**
 * Material 3 Switch。
 *
 * 选中：浅色 track + 深色 thumb（带浅色 ✓）
 * 未选中：描边 track + 灰色 thumb（带深色 ✕）
 */
internal class M3Switch(context: Context) : View(context) {

    var trackOnColor: Int = 0xFFD0BCFF.toInt()
    var thumbOnColor: Int = 0xFF381E72.toInt()
    var iconOnColor: Int = 0xFFD0BCFF.toInt()
    var trackOffColor: Int = 0x00000000
    var trackOutlineColor: Int = 0xFF79747E.toInt()
    var thumbOffColor: Int = 0xFF8E8E93.toInt()
    var iconOffColor: Int = 0xFF2B2930.toInt()

    var onCheckedChange: ((Boolean) -> Unit)? = null
    private var checkedState = false
    private var fraction = 0f
    private var animator: ValueAnimator? = null
    private var pressedLayer = false

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val trackRect = RectF()
    private val iconPath = Path()

    var isChecked: Boolean
        get() = checkedState
        set(value) = setChecked(value, animate = false)

    fun setChecked(value: Boolean, animate: Boolean = true) {
        if (checkedState == value && animate) return
        checkedState = value
        val target = if (value) 1f else 0f
        animator?.cancel()
        if (!animate) {
            fraction = target
            invalidate()
            return
        }
        animator = ValueAnimator.ofFloat(fraction, target).apply {
            duration = 220L
            interpolator = M3.standard()
            addUpdateListener {
                fraction = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            resolveSize(dp(52f).roundToInt(), widthMeasureSpec),
            resolveSize(dp(32f).roundToInt(), heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val trackW = dp(52f)
        val trackH = dp(32f)
        val left = (w - trackW) / 2f
        val top = (h - trackH) / 2f
        trackRect.set(left, top, left + trackW, top + trackH)
        val radius = trackH / 2f

        // track 底色：未选中为透明（只画描边），选中为主色
        trackPaint.style = Paint.Style.FILL
        trackPaint.color = if (fraction <= 0.001f) {
            trackOffColor
        } else {
            blend(trackOffColor, trackOnColor, fraction)
        }
        canvas.drawRoundRect(trackRect, radius, radius, trackPaint)

        // 未选中描边
        val outlineAlpha = (1f - fraction).coerceIn(0f, 1f)
        if (outlineAlpha > 0.02f) {
            trackPaint.style = Paint.Style.STROKE
            trackPaint.strokeWidth = dp(2f)
            trackPaint.color = withAlpha(trackOutlineColor, outlineAlpha)
            val r = RectF(trackRect)
            r.inset(dp(1f), dp(1f))
            canvas.drawRoundRect(r, r.height() / 2f, r.height() / 2f, trackPaint)
        }

        if (pressedLayer) {
            trackPaint.style = Paint.Style.FILL
            trackPaint.color = withAlpha(trackOnColor, 0.12f)
            canvas.drawRoundRect(trackRect, radius, radius, trackPaint)
        }

        // thumb 24dp
        val thumbRadius = dp(12f)
        val thumbCx = left + trackH / 2f + (trackW - trackH) * fraction
        val thumbCy = h / 2f
        thumbPaint.color = blend(thumbOffColor, thumbOnColor, fraction)
        canvas.drawCircle(thumbCx, thumbCy, thumbRadius, thumbPaint)

        // 图标：✕ / ✓
        iconPaint.color = blend(iconOffColor, iconOnColor, fraction)
        iconPath.reset()
        val r = thumbRadius * 0.42f
        if (fraction < 0.5f) {
            // ✕
            val a = 1f - fraction * 2f
            iconPaint.alpha = (a * 255).toInt().coerceIn(0, 255)
            iconPath.moveTo(thumbCx - r, thumbCy - r)
            iconPath.lineTo(thumbCx + r, thumbCy + r)
            iconPath.moveTo(thumbCx + r, thumbCy - r)
            iconPath.lineTo(thumbCx - r, thumbCy + r)
        } else {
            val a = (fraction - 0.5f) * 2f
            iconPaint.alpha = (a * 255).toInt().coerceIn(0, 255)
            iconPath.moveTo(thumbCx - r, thumbCy + r * 0.1f)
            iconPath.lineTo(thumbCx - r * 0.2f, thumbCy + r)
            iconPath.lineTo(thumbCx + r, thumbCy - r * 0.8f)
        }
        canvas.drawPath(iconPath, iconPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressedLayer = true
                invalidate()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                pressedLayer = false
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP -> {
                pressedLayer = false
                setChecked(!checkedState)
                onCheckedChange?.invoke(checkedState)
                performClick()
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun blend(a: Int, b: Int, t: Float): Int {
        val tt = t.coerceIn(0f, 1f)
        return Color.rgb(
            (Color.red(a) + (Color.red(b) - Color.red(a)) * tt).toInt(),
            (Color.green(a) + (Color.green(b) - Color.green(a)) * tt).toInt(),
            (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * tt).toInt()
        )
    }

    private fun withAlpha(color: Int, alpha: Float): Int = Color.argb(
        (alpha * 255).toInt(), Color.red(color), Color.green(color), Color.blue(color)
    )
}

/**
 * Material 3 / Gboard 风格 Slider：
 * - 8dp 圆角 track：激活段为主色，未激活段为 surfaceContainerHighest；
 * - 未激活段带圆点刻度；
 * - thumb 为 6x30dp 竖向胶囊（主色）。
 */
internal class M3Slider(context: Context) : View(context) {

    var max: Int = 100
        set(value) {
            field = value.coerceAtLeast(1)
            updateTicks()
            invalidate()
        }

    /** 最小步长（1 表示整数步）。 */
    var step: Int = 1
        set(value) {
            field = value.coerceAtLeast(1)
            updateTicks()
            invalidate()
        }

    /** 离散刻度数：0 表示连续滑条（不画点），>0 表示只能落在刻度上。 */
    private var tickCount = 0

    private fun updateTicks() {
        val count = max / step
        tickCount = if (step > 1 || count <= 8) count else 0
    }
    var value: Int = 0
        set(value) {
            field = value.coerceIn(0, max)
            invalidate()
        }

    var activeColor: Int = 0xFFD0BCFF.toInt()
    var inactiveColor: Int = 0xFF36343B.toInt()
    var thumbColor: Int = 0xFFD0BCFF.toInt()
    var tickColor: Int = 0xFF938F99.toInt()

    var onProgressChanged: ((Int, Boolean) -> Unit)? = null
    var onStartTracking: (() -> Unit)? = null
    var onStopTracking: (() -> Unit)? = null

    private var pressed = false
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            resolveSize(dp(200f).roundToInt(), widthMeasureSpec),
            resolveSize(dp(40f).roundToInt(), heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        val h = height.toFloat()
        val padding = dp(14f)
        val left = padding
        val right = width - padding
        val cy = h / 2f
        val trackH = dp(8f)
        val fraction = if (max == 0) 0f else value.toFloat() / max
        val thumbX = left + (right - left) * fraction

        paint.style = Paint.Style.FILL

        // 未激活 track
        paint.color = inactiveColor
        canvas.drawRoundRect(left, cy - trackH / 2f, right, cy + trackH / 2f,
            trackH / 2f, trackH / 2f, paint)

        // 离散刻度：只有步长较大（可选值少）时才画点，并限制只能落在刻度上
        if (tickCount > 1) {
            paint.color = tickColor
            val tickRadius = dp(2f)
            for (i in 1 until tickCount) {
                val tx = left + (right - left) * (i.toFloat() / tickCount)
                if (tx > thumbX + dp(10f)) {
                    canvas.drawCircle(tx, cy, tickRadius, paint)
                }
            }
        }

        // 激活 track
        paint.color = activeColor
        canvas.drawRoundRect(left, cy - trackH / 2f, thumbX, cy + trackH / 2f,
            trackH / 2f, trackH / 2f, paint)

        // pressed state layer
        if (pressed) {
            paint.color = withAlpha(activeColor, 0.12f)
            canvas.drawCircle(thumbX, cy, dp(22f), paint)
        }

        // thumb：竖向胶囊 6x30
        paint.color = activeColor
        val thumbW = dp(6f)
        val thumbH = dp(30f)
        canvas.drawRoundRect(
            thumbX - thumbW / 2f, cy - thumbH / 2f,
            thumbX + thumbW / 2f, cy + thumbH / 2f,
            thumbW / 2f, thumbW / 2f, paint
        )
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressed = true
                onStartTracking?.invoke()
                updateValue(event.x, true)
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                updateValue(event.x, true)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                pressed = false
                onStopTracking?.invoke()
                invalidate()
                performClick()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun updateValue(x: Float, fromUser: Boolean) {
        val padding = dp(14f)
        val left = padding
        val right = width - padding
        if (right <= left) return
        var fraction = ((x - left) / (right - left)).coerceIn(0f, 1f)
        if (tickCount > 1) {
            fraction = (fraction * tickCount).roundToInt().toFloat() / tickCount
        }
        val newValue = (fraction * max).roundToInt().coerceIn(0, max)
        if (newValue != value) {
            value = newValue
            onProgressChanged?.invoke(newValue, fromUser)
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun withAlpha(color: Int, alpha: Float): Int = Color.argb(
        (alpha * 255).toInt(), Color.red(color), Color.green(color), Color.blue(color)
    )
}
