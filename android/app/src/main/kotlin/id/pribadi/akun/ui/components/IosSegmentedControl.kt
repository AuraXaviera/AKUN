package id.pribadi.akun.ui.components

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import id.pribadi.akun.R
import id.pribadi.akun.ui.AkunHaptics
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Custom iOS-style segmented control with a Canvas-drawn SpringAnimation sliding thumb
 * (zero layout-bounds animation), 48dp touch height over a crisp 36dp visual track,
 * equal-width or edge-to-edge scrollable modes, and elevated-sheet surface awareness.
 */
class IosSegmentedControl @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    data class Segment(val key: String, val label: String)

    private val density = resources.displayMetrics.density
    private val minTouchHeightPx = resources.getDimensionPixelSize(R.dimen.touch_target_min)
    private val visualTrackHeightPx = resources.getDimension(R.dimen.control_visual_height)
    private val trackRadiusPx = resources.getDimension(R.dimen.radius_segment_track)
    private val thumbRadiusPx = resources.getDimension(R.dimen.radius_segment_thumb)
    private val thumbInsetPx = 2.5f * density
    private val focusStrokePx = resources.getDimension(R.dimen.focus_stroke)

    private val isScrollable: Boolean
    private val isElevatedSurface: Boolean

    private var scrollView: HorizontalScrollView? = null
    private val trackLayout: SegmentedTrackLayout

    private var segments: List<Segment> = emptyList()
    private val segmentViews = mutableListOf<TextView>()
    private var currentSelectedKey: String = ""
    private var segmentsEnabled = true

    var onSegmentSelected: ((String) -> Unit)? = null

    var selectedKey: String
        get() = currentSelectedKey
        set(value) {
            setSelectedKey(value, animate = isAttachedToWindow && isLaidOut)
        }

    init {
        var scrollableAttr = false
        var elevatedAttr = false
        if (attrs != null) {
            val ta = context.obtainStyledAttributes(attrs, R.styleable.IosSegmentedControl, defStyleAttr, 0)
            try {
                scrollableAttr = ta.getBoolean(R.styleable.IosSegmentedControl_scrollable, false)
                elevatedAttr = ta.getBoolean(R.styleable.IosSegmentedControl_elevatedSurface, false)
            } finally {
                ta.recycle()
            }
        }
        isScrollable = scrollableAttr
        isElevatedSurface = elevatedAttr

        minimumHeight = minTouchHeightPx
        trackLayout = SegmentedTrackLayout(context)

        if (isScrollable) {
            val pStart = paddingStart
            val pTop = paddingTop
            val pEnd = paddingEnd
            val pBottom = paddingBottom
            super.setPaddingRelative(0, 0, 0, 0)
            clipToPadding = false
            clipChildren = false

            val hsv = HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                overScrollMode = OVER_SCROLL_NEVER
                clipToPadding = false
                clipChildren = false
                isFillViewport = true
                setPaddingRelative(pStart, pTop, pEnd, pBottom)
            }
            hsv.addView(
                trackLayout,
                LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
            )
            addView(hsv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            scrollView = hsv
        } else {
            addView(trackLayout, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
    }

    fun setSegments(segments: List<Segment>, initialKey: String? = null) {
        this.segments = segments
        trackLayout.cancelSprings()
        trackLayout.thumbInitialized = false
        trackLayout.removeAllViews()
        segmentViews.clear()

        currentSelectedKey = initialKey?.takeIf { k -> segments.any { it.key == k } }
            ?: segments.firstOrNull()?.key.orEmpty()

        val padHScroll = (14f * density).roundToInt()
        val padHFixed = (8f * density).roundToInt()
        val mediumTypeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

        segments.forEachIndexed { index, segment ->
            val tv = createSegmentTextView(segment, index, mediumTypeface, padHScroll, padHFixed)
            segmentViews += tv
            val lp = if (isScrollable) {
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.MATCH_PARENT
                )
            } else {
                LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    1f
                )
            }
            trackLayout.addView(tv, lp)
        }

        applySelectionStyles()
        trackLayout.requestLayout()
        trackLayout.invalidate()
    }

    fun setSelectedKey(key: String, animate: Boolean = true) {
        val targetIndex = segments.indexOfFirst { it.key == key }
        if (targetIndex < 0) return
        currentSelectedKey = key
        applySelectionStyles()
        trackLayout.moveThumbToIndex(targetIndex, animate = animate && isAttachedToWindow && trackLayout.isLaidOut)
        scrollSegmentIntoView(targetIndex, animate = animate)
    }

    fun setSegmentsEnabled(enabled: Boolean) {
        segmentsEnabled = enabled
        alpha = if (enabled) 1f else 0.55f
        segmentViews.forEach {
            it.isEnabled = enabled
            it.isClickable = enabled
            it.isFocusable = enabled
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createSegmentTextView(
        segment: Segment,
        index: Int,
        mediumTypeface: Typeface,
        padHScroll: Int,
        padHFixed: Int
    ): TextView {
        return object : TextView(context) {
            override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(info)
                info.isSelected = (segment.key == currentSelectedKey)
            }
        }.apply {
            text = segment.label
            typeface = mediumTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            maxLines = 1
            isAllCaps = false
            setHorizontallyScrolling(false)
            ellipsize = if (isScrollable) null else TextUtils.TruncateAt.END
            minHeight = minTouchHeightPx
            if (isScrollable) {
                minWidth = minTouchHeightPx
                setPadding(padHScroll, 0, padHScroll, 0)
            } else {
                setPadding(padHFixed, 0, padHFixed, 0)
            }
            isClickable = segmentsEnabled
            isFocusable = segmentsEnabled
            isEnabled = segmentsEnabled
            background = null

            setOnFocusChangeListener { _, _ -> trackLayout.invalidate() }
            setOnTouchListener { v, event ->
                if (!segmentsEnabled) return@setOnTouchListener false
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        if (segment.key != currentSelectedKey && !AkunMotion.isReducedMotion()) {
                            v.alpha = 0.68f
                        }
                    }
                    MotionEvent.ACTION_UP,
                    MotionEvent.ACTION_CANCEL -> {
                        v.alpha = 1f
                    }
                }
                false
            }
            setOnClickListener {
                if (!segmentsEnabled) return@setOnClickListener
                if (currentSelectedKey != segment.key) {
                    AkunHaptics.selection(this@IosSegmentedControl)
                    currentSelectedKey = segment.key
                    applySelectionStyles()
                    trackLayout.moveThumbToIndex(index, animate = true)
                    scrollSegmentIntoView(index, animate = true)
                    onSegmentSelected?.invoke(segment.key)
                } else {
                    AkunHaptics.selection(this@IosSegmentedControl)
                }
            }
        }
    }

    private fun applySelectionStyles() {
        val selectedColor = ContextCompat.getColor(context, R.color.akun_ink)
        val unselectedColor = ContextCompat.getColor(context, R.color.akun_ink_2)
        segmentViews.forEachIndexed { idx, tv ->
            val seg = segments.getOrNull(idx)
            val selected = seg?.key == currentSelectedKey
            tv.isSelected = selected
            tv.setTextColor(if (selected) selectedColor else unselectedColor)
            tv.alpha = 1f
        }
    }

    private fun scrollSegmentIntoView(index: Int, animate: Boolean) {
        val hsv = scrollView ?: return
        val child = segmentViews.getOrNull(index) ?: return
        if (!hsv.isLaidOut || hsv.width <= 0) return
        val childCenter = child.left + child.width * 0.5f + hsv.paddingStart
        val targetScrollX = (childCenter - hsv.width * 0.5f).roundToInt().coerceAtLeast(0)
        if (animate && !AkunMotion.isReducedMotion()) {
            hsv.smoothScrollTo(targetScrollX, 0)
        } else {
            hsv.scrollTo(targetScrollX, 0)
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        trackLayout.cancelSprings()
    }

    private inner class SegmentedTrackLayout(context: Context) : LinearLayout(context) {

        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val thumbRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 0.5f * density
        }
        private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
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

        var thumbInitialized = false
        private var thumbLeftPx = 0f
        private var thumbWidthPx = 0f

        private val leftHolder = FloatValueHolder(0f)
        private val widthHolder = FloatValueHolder(0f)
        private var leftSpring: SpringAnimation? = null
        private var widthSpring: SpringAnimation? = null

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = minTouchHeightPx
            val hPad = thumbInsetPx.roundToInt()
            setPadding(hPad, 0, hPad, 0)
            setWillNotDraw(false)
            clipChildren = false
            clipToPadding = false
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            if (isScrollable &&
                MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.EXACTLY &&
                childCount > 0
            ) {
                val availableInnerW = measuredWidth - paddingLeft - paddingRight
                var totalChildW = 0
                for (i in 0 until childCount) {
                    totalChildW += getChildAt(i).measuredWidth
                }
                val extra = availableInnerW - totalChildW
                if (extra > 0) {
                    val perChild = extra / childCount
                    val remainder = extra % childCount
                    val childH = (measuredHeight - paddingTop - paddingBottom).coerceAtLeast(0)
                    val childHSpec = MeasureSpec.makeMeasureSpec(childH, MeasureSpec.EXACTLY)
                    for (i in 0 until childCount) {
                        val child = getChildAt(i)
                        val share = perChild + if (i < remainder) 1 else 0
                        val targetW = child.measuredWidth + share
                        child.measure(
                            MeasureSpec.makeMeasureSpec(targetW, MeasureSpec.EXACTLY),
                            childHSpec
                        )
                    }
                }
            }
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            super.onLayout(changed, l, t, r, b)
            val idx = segments.indexOfFirst { it.key == currentSelectedKey }
            if (idx >= 0) {
                if (!thumbInitialized || (leftSpring?.isRunning != true && widthSpring?.isRunning != true)) {
                    snapThumbToIndex(idx)
                }
            }
        }

        fun moveThumbToIndex(index: Int, animate: Boolean) {
            val child = segmentViews.getOrNull(index) ?: return
            if (!isLaidOut || child.width <= 0) {
                thumbInitialized = false
                invalidate()
                return
            }
            val targetLeft = child.left.toFloat()
            val targetWidth = child.width.toFloat()
            if (!animate || !thumbInitialized || AkunMotion.isReducedMotion()) {
                snapThumbToIndex(index)
                return
            }
            animateLeftTo(targetLeft)
            animateWidthTo(targetWidth)
        }

        private fun snapThumbToIndex(index: Int) {
            val child = segmentViews.getOrNull(index) ?: return
            cancelSprings()
            thumbLeftPx = child.left.toFloat()
            thumbWidthPx = child.width.toFloat()
            leftHolder.value = thumbLeftPx
            widthHolder.value = thumbWidthPx
            thumbInitialized = true
            invalidate()
        }

        private fun animateLeftTo(target: Float) {
            val running = leftSpring
            if (running != null && running.isRunning) {
                running.animateToFinalPosition(target)
                return
            }
            leftHolder.value = thumbLeftPx
            leftSpring = SpringAnimation(leftHolder).apply {
                spring = SpringForce(target).apply {
                    stiffness = 520f
                    dampingRatio = 0.94f
                }
                minimumVisibleChange = 0.5f
                addUpdateListener { _, value, _ ->
                    thumbLeftPx = value
                    invalidate()
                }
                start()
            }
        }

        private fun animateWidthTo(target: Float) {
            val running = widthSpring
            if (running != null && running.isRunning) {
                running.animateToFinalPosition(target)
                return
            }
            widthHolder.value = thumbWidthPx
            widthSpring = SpringAnimation(widthHolder).apply {
                spring = SpringForce(target).apply {
                    stiffness = 520f
                    dampingRatio = 0.94f
                }
                minimumVisibleChange = 0.5f
                addUpdateListener { _, value, _ ->
                    thumbWidthPx = value.coerceAtLeast(0f)
                    invalidate()
                }
                start()
            }
        }

        fun cancelSprings() {
            leftSpring?.cancel()
            leftSpring = null
            widthSpring?.cancel()
            widthSpring = null
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val maxTextH = segmentViews.maxOfOrNull { it.lineHeight.toFloat() } ?: 0f
            val visualH = max(visualTrackHeightPx, maxTextH + 10f * density).coerceAtMost(h)
            val vInset = ((h - visualH) * 0.5f).coerceAtLeast(0f)

            trackRect.set(0f, vInset, w, h - vInset)
            val trackColorRes = if (isElevatedSurface) R.color.akun_sheet_well else R.color.akun_segment_track
            trackPaint.color = ContextCompat.getColor(context, trackColorRes)
            canvas.drawRoundRect(trackRect, trackRadiusPx, trackRadiusPx, trackPaint)

            // Subtle vertical dividers between adjacent unselected segments
            val selectedIndex = segments.indexOfFirst { it.key == currentSelectedKey }
            val dividerW = 1f * density
            val dividerH = (visualH * 0.42f).coerceAtLeast(12f * density)
            val divTop = (h - dividerH) * 0.5f
            val ruleColor = ContextCompat.getColor(context, R.color.akun_rule)
            dividerPaint.color = ColorUtils.setAlphaComponent(ruleColor, 150)
            for (i in 0 until segmentViews.size - 1) {
                if (i == selectedIndex || i + 1 == selectedIndex) continue
                val child = segmentViews[i]
                val x = child.right.toFloat() - dividerW * 0.5f
                canvas.drawRoundRect(x, divTop, x + dividerW, divTop + dividerH, dividerW * 0.5f, dividerW * 0.5f, dividerPaint)
            }

            // Sliding active capsule thumb
            if (thumbInitialized && thumbWidthPx > 0f) {
                thumbRect.set(
                    thumbLeftPx,
                    vInset + thumbInsetPx,
                    thumbLeftPx + thumbWidthPx,
                    h - vInset - thumbInsetPx
                )

                if (!AkunMotion.isNightMode(context)) {
                    val baseShadow = ContextCompat.getColor(context, R.color.akun_shadow_soft)
                    val baseAlpha = android.graphics.Color.alpha(baseShadow)
                    if (baseAlpha > 0) {
                        shadowPaint.color = ColorUtils.setAlphaComponent(baseShadow, (baseAlpha * 0.7f).toInt())
                        shadowRect.set(
                            thumbRect.left,
                            thumbRect.top + 1.0f * density,
                            thumbRect.right,
                            thumbRect.bottom + 1.2f * density
                        )
                        canvas.drawRoundRect(shadowRect, thumbRadiusPx, thumbRadiusPx, shadowPaint)
                    }
                }

                val thumbColorRes = if (isElevatedSurface) {
                    R.color.akun_sheet_segment_thumb
                } else {
                    R.color.akun_segment_thumb
                }
                thumbPaint.color = ContextCompat.getColor(context, thumbColorRes)
                canvas.drawRoundRect(thumbRect, thumbRadiusPx, thumbRadiusPx, thumbPaint)

                if (!AkunMotion.isNightMode(context)) {
                    val rim = ContextCompat.getColor(context, R.color.akun_rule_subtle)
                    thumbRimPaint.color = ColorUtils.setAlphaComponent(rim, 160)
                    canvas.drawRoundRect(thumbRect, thumbRadiusPx, thumbRadiusPx, thumbRimPaint)
                }
            }

            // Keyboard focus ring on focused segment
            val focusedChild = segmentViews.firstOrNull { it.isFocused }
            if (focusedChild != null) {
                focusPaint.color = ContextCompat.getColor(context, R.color.akun_focus_ring)
                val halfStroke = focusStrokePx * 0.5f
                focusRect.set(
                    focusedChild.left.toFloat() + halfStroke,
                    vInset + thumbInsetPx + halfStroke,
                    focusedChild.right.toFloat() - halfStroke,
                    h - vInset - thumbInsetPx - halfStroke
                )
                canvas.drawRoundRect(focusRect, thumbRadiusPx, thumbRadiusPx, focusPaint)
            }
        }
    }
}
