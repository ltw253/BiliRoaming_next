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
 * Material 3 基础组件与排版辅助。
 *
 * 没有 AppCompat / Material 库可用，这里用 framework 自绘实现：
 * - M3 type scale（Roboto，display/headline/title/body/label）
 * - M3Switch（52x32 track + 28dp thumb + check 图标 + 动画）
 * - M3Slider（6dp track + 20dp thumb + state layer）
 * - M3 按钮 / 卡片 / Chip / Ripple / 动效曲线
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

    /** Roboto（Android 默认 sans-serif）；weight: 400 normal / 500 medium / 700 bold。 */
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

    /** M3 emphasized decelerate / standard easing。 */
    fun emphasizedDecelerate(): PathInterpolator = PathInterpolator(0.05f, 0.7f, 0.1f, 1f)
    fun standard(): PathInterpolator = PathInterpolator(0.2f, 0f, 0f, 1f)

    /** 给容器 View 播放“共享轴/容器变换”入场动效。 */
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
        } else {
            null
        }
        val mask = if (radiusPx > 0f) {
            GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = radiusPx
            }
        } else {
            null
        }
        return RippleDrawable(ColorStateList.valueOf(color), content, mask)
    }
}

/** Material 3 Switch：52x32dp track，28dp thumb，选中时 thumb 上显示对勾。 */
internal class M3Switch(context: Context) : View(context) {

    var onColor: Int = 0xFF6750A4.toInt()
    var offThumbColor: Int = 0xFFCAC4D0.toInt()
    var trackOffColor: Int = 0xFFE6E0E9.toInt()
    var trackOutlineColor: Int = 0xFF79747E.toInt()
    private var checkedState = false
    private var fraction = 0f

    /** 用户点击开关时回调（代码 setChecked 不触发）。 */
    var onCheckedChange: ((Boolean) -> Unit)? = null
    private var animator: ValueAnimator? = null
    private var pressedLayer = false

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val checkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val trackRect = RectF()
    private val checkPath = Path()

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
            duration = 200L
            interpolator = M3.standard()
            addUpdateListener {
                fraction = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun dp(value: Float): Float =
        value * resources.displayMetrics.density

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            resolveSize(dp(52f).roundToInt(), widthMeasureSpec),
            resolveSize(dp(32f).roundToInt(), heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        val h = height.toFloat()
        val w = width.toFloat()
        val trackH = dp(32f)
        val trackW = dp(52f)
        val left = (w - trackW) / 2f
        val top = (h - trackH) / 2f
        trackRect.set(left, top, left + trackW, top + trackH)

        // track 颜色在选中/未选中之间插值
        val trackColor = blend(trackOffColor, onColor, fraction)
        trackPaint.style = Paint.Style.FILL
        trackPaint.color = trackColor
        canvas.drawRoundRect(trackRect, trackH / 2f, trackH / 2f, trackPaint)
        if (fraction < 0.5f) {
            trackPaint.style = Paint.Style.STROKE
            trackPaint.strokeWidth = dp(2f)
            trackPaint.color = trackOutlineColor
            val inset = dp(1f)
            val r = RectF(trackRect)
            r.inset(inset, inset)
            canvas.drawRoundRect(r, r.height() / 2f, r.height() / 2f, trackPaint)
        }

        // state layer
        if (pressedLayer) {
            trackPaint.style = Paint.Style.FILL
            trackPaint.color = withAlpha(onColor, 0.12f)
            canvas.drawRoundRect(trackRect, trackH / 2f, trackH / 2f, trackPaint)
        }

        // thumb：未选中 16dp，选中 24dp
        val thumbRadius = dp(8f) + (dp(4f) * fraction)
        val thumbCx = left + trackH / 2f + (trackW - trackH) * fraction
        val thumbCy = h / 2f
        thumbPaint.color = blend(offThumbColor, onColor, fraction)
        canvas.drawCircle(thumbCx, thumbCy, thumbRadius, thumbPaint)

        // 选中时的对勾
        if (fraction > 0.6f) {
            checkPaint.alpha = ((fraction - 0.6f) / 0.4f * 255).toInt().coerceIn(0, 255)
            checkPaint.color = Color.WHITE
            val r = thumbRadius * 0.55f
            checkPath.reset()
            checkPath.moveTo(thumbCx - r * 0.9f, thumbCy)
            checkPath.lineTo(thumbCx - r * 0.15f, thumbCy + r * 0.7f)
            checkPath.lineTo(thumbCx + r, thumbCy - r * 0.75f)
            canvas.drawPath(checkPath, checkPaint)
        }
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

/** Material 3 Slider：6dp track，20dp thumb，支持拖动与 state layer。 */
internal class M3Slider(context: Context) : View(context) {

    var max: Int = 100
        set(value) {
            field = value.coerceAtLeast(1)
            invalidate()
        }
    var value: Int = 0
        set(value) {
            field = value.coerceIn(0, max)
            invalidate()
        }

    var activeColor: Int = 0xFF6750A4.toInt()
    var inactiveColor: Int = 0xFFE7E0EC.toInt()
    var thumbColor: Int = 0xFF6750A4.toInt()
    var onProgressChanged: ((Int, Boolean) -> Unit)? = null
    var onStartTracking: (() -> Unit)? = null
    var onStopTracking: (() -> Unit)? = null

    private var pressed = false
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var trackTop = 0f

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
        trackTop = cy - dp(3f)
        val fraction = if (max == 0) 0f else value.toFloat() / max
        val thumbX = left + (right - left) * fraction

        paint.style = Paint.Style.FILL
        paint.color = inactiveColor
        canvas.drawRoundRect(left, trackTop, right, trackTop + dp(6f), dp(3f), dp(3f), paint)
        paint.color = activeColor
        canvas.drawRoundRect(left, trackTop, thumbX, trackTop + dp(6f), dp(3f), dp(3f), paint)

        if (pressed) {
            paint.color = Color.argb(31, Color.red(activeColor), Color.green(activeColor), Color.blue(activeColor))
            canvas.drawCircle(thumbX, cy, dp(20f), paint)
        }
        paint.color = thumbColor
        canvas.drawCircle(thumbX, cy, dp(10f), paint)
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
        val fraction = ((x - left) / (right - left)).coerceIn(0f, 1f)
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
}
