package id.pribadi.akun.ui.components

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import id.pribadi.akun.R
import id.pribadi.akun.ui.AkunHaptics
import kotlin.math.abs
import kotlin.math.max

/**
 * Custom iOS-grade tactile switch with SpringAnimation thumb glide,
 * press-down thumb stretch, 1:1 horizontal drag tracking, and 48dp touch hit target.
 */
class IosSwitchView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    private val trackWidthPx = resources.getDimension(R.dimen.switch_width)
    private val trackHeightPx = resources.getDimension(R.dimen.switch_height)
    private val thumbInsetPx = 2f * density
    private val thumbRestingDiameterPx = trackHeightPx - 2f * thumbInsetPx
    private val thumbStretchedWidthPx = thumbRestingDiameterPx + 4f * density
    private val focusStrokePx = resources.getDimension(R.dimen.focus_stroke)

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val trackBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.75f * density
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val thumbRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.5f * density
    }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val focusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = focusStrokePx
    }

    private val trackRect = RectF()
    private val thumbRect = RectF()
    private val shadowRect = RectF()
    private val focusRect = RectF()

    private var checkedState = false
    private var thumbProgress = 0f
    private var pressStretch = 0f
    private var onCheckedChangeListener: ((IosSwitchView, Boolean) -> Unit)? = null

    private val progressHolder = FloatValueHolder(0f)
    private var thumbSpring: SpringAnimation? = null
    private var stretchAnimator: ValueAnimator? = null

    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var downX = 0f
    private var downY = 0f
    private var dragStartProgress = 0f
    private var isDragging = false
    private var velocityTracker: VelocityTracker? = null

    var isChecked: Boolean
        get() = checkedState
        set(value) {
            setChecked(value, animate = isAttachedToWindow && isLaidOut)
        }

    init {
        isClickable = true
        isFocusable = true
    }

    fun setChecked(checked: Boolean, animate: Boolean = true) {
        val changed = checkedState != checked
        checkedState = checked
        val target = if (checked) 1f else 0f
        if (animate && isAttachedToWindow && isLaidOut && !AkunMotion.isReducedMotion()) {
            animateThumbTo(target)
        } else {
            cancelThumbSpring()
            thumbProgress = target
            progressHolder.value = target * SPRING_SCALE
            invalidate()
        }
        if (changed) {
            onCheckedChangeListener?.invoke(this, checkedState)
            sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_CLICKED)
        }
    }

    fun setOnCheckedChangeListener(listener: ((IosSwitchView, Boolean) -> Unit)?) {
        onCheckedChangeListener = listener
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        alpha = if (enabled) 1f else 0.55f
        invalidate()
    }

    override fun performClick(): Boolean {
        if (!isEnabled) return false
        val next = !checkedState
        AkunHaptics.selection(this)
        setChecked(next, animate = true)
        return super.performClick()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val minW = max((56f * density).toInt(), (trackWidthPx + 6f * density).toInt())
        val minH = resources.getDimensionPixelSize(R.dimen.touch_target_min)
        val w = resolveSize(minW + paddingLeft + paddingRight, widthMeasureSpec)
        val h = resolveSize(minH + paddingTop + paddingBottom, heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        invalidate()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointerId = event.getPointerId(0)
                downX = event.x
                downY = event.y
                dragStartProgress = thumbProgress
                isDragging = false
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain()?.apply { addMovement(event) }
                animateStretchTo(1f)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val idx = event.findPointerIndex(activePointerId)
                if (idx < 0) return true
                velocityTracker?.addMovement(event)
                val dx = event.getX(idx) - downX
                val dy = event.getY(idx) - downY
                if (!isDragging && abs(dx) > touchSlop && abs(dx) > abs(dy)) {
                    isDragging = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    cancelThumbSpring()
                }
                if (isDragging) {
                    val travel = (trackWidthPx - 2f * thumbInsetPx - thumbStretchedWidthPx).coerceAtLeast(1f)
                    thumbProgress = (dragStartProgress + dx / travel).coerceIn(0f, 1f)
                    progressHolder.value = thumbProgress * SPRING_SCALE
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                val idx = event.findPointerIndex(activePointerId)
                velocityTracker?.addMovement(event)
                velocityTracker?.computeCurrentVelocity(1000)
                val vx = if (idx >= 0) velocityTracker?.getXVelocity(activePointerId) ?: 0f else 0f
                recycleVelocityTracker()
                animateStretchTo(0f)
                parent?.requestDisallowInterceptTouchEvent(false)

                if (isDragging) {
                    val commitChecked = when {
                        vx > 250f * density -> true
                        vx < -250f * density -> false
                        else -> thumbProgress >= 0.5f
                    }
                    if (commitChecked != checkedState) {
                        AkunHaptics.selection(this)
                        setChecked(commitChecked, animate = true)
                    } else {
                        animateThumbTo(if (checkedState) 1f else 0f)
                    }
                } else {
                    performClick()
                }
                isDragging = false
                activePointerId = MotionEvent.INVALID_POINTER_ID
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                recycleVelocityTracker()
                animateStretchTo(0f)
                parent?.requestDisallowInterceptTouchEvent(false)
                isDragging = false
                activePointerId = MotionEvent.INVALID_POINTER_ID
                animateThumbTo(if (checkedState) 1f else 0f)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = paddingLeft + (width - paddingLeft - paddingRight) * 0.5f
        val cy = paddingTop + (height - paddingTop - paddingBottom) * 0.5f

        val tLeft = cx - trackWidthPx * 0.5f
        val tTop = cy - trackHeightPx * 0.5f
        val tRight = tLeft + trackWidthPx
        val tBottom = tTop + trackHeightPx
        val trackRadius = trackHeightPx * 0.5f
        trackRect.set(tLeft, tTop, tRight, tBottom)

        val progress = thumbProgress.coerceIn(0f, 1f)
        val offColor = ContextCompat.getColor(context, R.color.akun_switch_track_off)
        val onColor = ContextCompat.getColor(context, R.color.akun_switch_track_on)
        trackPaint.color = ColorUtils.blendARGB(offColor, onColor, progress)
        canvas.drawRoundRect(trackRect, trackRadius, trackRadius, trackPaint)

        // Subtle off-state inner perimeter definition
        if (progress < 0.99f) {
            val ruleColor = ContextCompat.getColor(context, R.color.akun_rule_subtle)
            val borderAlpha = ((1f - progress) * 180f).toInt().coerceIn(0, 255)
            trackBorderPaint.color = ColorUtils.setAlphaComponent(ruleColor, borderAlpha)
            val halfBorder = trackBorderPaint.strokeWidth * 0.5f
            canvas.drawRoundRect(
                tLeft + halfBorder,
                tTop + halfBorder,
                tRight - halfBorder,
                tBottom - halfBorder,
                trackRadius - halfBorder,
                trackRadius - halfBorder,
                trackBorderPaint
            )
        }

        // Keyboard focus ring (instant 2dp high-contrast indicator)
        if (isFocused) {
            focusPaint.color = ContextCompat.getColor(context, R.color.akun_focus_ring)
            val pad = 2f * density
            focusRect.set(tLeft - pad, tTop - pad, tRight + pad, tBottom + pad)
            canvas.drawRoundRect(focusRect, trackRadius + pad, trackRadius + pad, focusPaint)
        }

        // Tactile thumb capsule with anchored stretch
        val stretch = pressStretch.coerceIn(0f, 1f)
        val thumbW = thumbRestingDiameterPx + (thumbStretchedWidthPx - thumbRestingDiameterPx) * stretch
        val thumbH = thumbRestingDiameterPx
        val minLeft = tLeft + thumbInsetPx
        val maxLeft = tRight - thumbInsetPx - thumbW
        val thumbLeft = minLeft + (maxLeft - minLeft) * progress
        val thumbTop = tTop + thumbInsetPx
        val thumbRadius = thumbH * 0.5f
        thumbRect.set(thumbLeft, thumbTop, thumbLeft + thumbW, thumbTop + thumbH)

        // Soft ambient drop shadow in Light mode only (zero shadow in Dark mode)
        if (!AkunMotion.isNightMode(context)) {
            val baseShadow = ContextCompat.getColor(context, R.color.akun_shadow_soft)
            val baseAlpha = android.graphics.Color.alpha(baseShadow)
            if (baseAlpha > 0) {
                shadowPaint.color = ColorUtils.setAlphaComponent(baseShadow, (baseAlpha * 0.55f).toInt())
                shadowRect.set(
                    thumbRect.left - 0.5f * density,
                    thumbRect.top + 1.5f * density,
                    thumbRect.right + 0.5f * density,
                    thumbRect.bottom + 2.0f * density
                )
                canvas.drawRoundRect(shadowRect, thumbRadius + 0.5f * density, thumbRadius + 0.5f * density, shadowPaint)

                shadowPaint.color = ColorUtils.setAlphaComponent(baseShadow, (baseAlpha * 0.85f).toInt())
                shadowRect.set(
                    thumbRect.left,
                    thumbRect.top + 0.8f * density,
                    thumbRect.right,
                    thumbRect.bottom + 1.0f * density
                )
                canvas.drawRoundRect(shadowRect, thumbRadius, thumbRadius, shadowPaint)
            }
        }

        thumbPaint.color = ContextCompat.getColor(context, R.color.akun_switch_thumb)
        canvas.drawRoundRect(thumbRect, thumbRadius, thumbRadius, thumbPaint)

        if (!AkunMotion.isNightMode(context)) {
            val rimColor = ContextCompat.getColor(context, R.color.akun_rule_subtle)
            thumbRimPaint.color = ColorUtils.setAlphaComponent(rimColor, 140)
            canvas.drawRoundRect(thumbRect, thumbRadius, thumbRadius, thumbRimPaint)
        }
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.Switch"
        info.isCheckable = true
        info.isChecked = checkedState
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        cancelThumbSpring()
        stretchAnimator?.cancel()
        stretchAnimator = null
        recycleVelocityTracker()
    }

    private fun animateThumbTo(target: Float) {
        if (AkunMotion.isReducedMotion() || !isAttachedToWindow) {
            cancelThumbSpring()
            thumbProgress = target
            progressHolder.value = target * SPRING_SCALE
            invalidate()
            return
        }
        val targetScaled = target * SPRING_SCALE
        val existing = thumbSpring
        if (existing != null && existing.isRunning) {
            existing.animateToFinalPosition(targetScaled)
            return
        }
        progressHolder.value = thumbProgress * SPRING_SCALE
        thumbSpring = SpringAnimation(progressHolder).apply {
            spring = SpringForce(targetScaled).apply {
                stiffness = 600f
                dampingRatio = 0.86f
            }
            minimumVisibleChange = 1f
            addUpdateListener { _, value, _ ->
                thumbProgress = (value / SPRING_SCALE).coerceIn(0f, 1f)
                invalidate()
            }
            start()
        }
    }

    private fun animateStretchTo(target: Float) {
        stretchAnimator?.cancel()
        if (AkunMotion.isReducedMotion() || !isAttachedToWindow) {
            pressStretch = 0f
            invalidate()
            return
        }
        stretchAnimator = ValueAnimator.ofFloat(pressStretch, target).apply {
            duration = 110L
            interpolator = AkunMotion.EASE_OUT
            addUpdateListener {
                pressStretch = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun cancelThumbSpring() {
        thumbSpring?.cancel()
        thumbSpring = null
    }

    private fun recycleVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    companion object {
        private const val SPRING_SCALE = 1000f
    }
}
