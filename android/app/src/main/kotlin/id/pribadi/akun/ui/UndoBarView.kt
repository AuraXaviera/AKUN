package id.pribadi.akun.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.OneShotPreDrawListener
import id.pribadi.akun.R
import id.pribadi.akun.ui.components.AkunMotion
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Custom Sonner-style floating Undo HUD (zero Material Snackbar, zero Toast).
 * Slides in from the bottom edge, supports swipe-down-to-dismiss with velocity check,
 * pauses auto-dismiss when TalkBack is active, and exposes Undo + Close controls.
 */
class UndoBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    private val msgText: TextView
    private val btnUndo: Button
    private val btnClose: ImageButton
    private val handler = Handler(Looper.getMainLooper())
    private var dismissRunnable: Runnable? = null
    private var pendingPreDraw: OneShotPreDrawListener? = null

    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var downRawY = 0f
    private var downRawX = 0f
    private var isDraggingDown = false
    private var velocityTracker: VelocityTracker? = null

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = ContextCompat.getDrawable(context, R.drawable.bg_undo_hud)
        minimumHeight = (52f * density).roundToInt()

        val padStart = resources.getDimensionPixelSize(R.dimen.space_md)
        val padV = (4f * density).roundToInt()
        val padEnd = (4f * density).roundToInt()
        setPaddingRelative(padStart, padV, padEnd, padV)
        AkunMotion.applyLightCardElevation(this, 4f)

        val undoInk = ContextCompat.getColor(context, R.color.akun_undo_ink)
        val undoActionColor = ContextCompat.getColor(context, R.color.akun_undo_action)
        val mediumTypeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        val minTouch = resources.getDimensionPixelSize(R.dimen.touch_target_min)

        msgText = TextView(context).apply {
            setTextColor(undoInk)
            typeface = mediumTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = resources.getDimensionPixelSize(R.dimen.space_xs)
            }
        }

        btnUndo = Button(context, null, 0, R.style.Akun_Button_TextAction).apply {
            text = context.getString(R.string.action_undo)
            setTextColor(undoActionColor)
            typeface = mediumTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isAllCaps = false
            minWidth = (56f * density).roundToInt()
            minimumWidth = (56f * density).roundToInt()
            minHeight = minTouch
            minimumHeight = minTouch
            stateListAnimator = null
            elevation = 0f
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, minTouch)
        }
        AkunMotion.attachPressScale(btnUndo, 0.96f)

        btnClose = ImageButton(context).apply {
            setImageResource(R.drawable.ic_close)
            imageTintList = ColorStateList.valueOf(undoInk)
            background = ContextCompat.getDrawable(context, R.drawable.bg_text_action)
            scaleType = ImageView.ScaleType.CENTER
            contentDescription = context.getString(R.string.action_close)
            layoutParams = LayoutParams(minTouch, minTouch)
        }
        AkunMotion.attachPressScale(btnClose, 0.94f)

        addView(msgText)
        addView(btnUndo)
        addView(btnClose)
    }

    fun show(message: String, onUndo: () -> Unit) {
        cancelTimer()
        cancelEnterPreDraw()
        animate().cancel()

        msgText.text = message
        btnUndo.setOnClickListener {
            AkunHaptics.impact(it)
            hide()
            onUndo()
        }
        btnClose.setOnClickListener {
            AkunHaptics.selection(it)
            hide()
        }

        visibility = VISIBLE
        translationY = 0f
        alpha = 1f

        if (AkunMotion.isReducedMotion()) {
            if (isAttachedToWindow && isLaidOut) {
                alpha = 0f
                animate()
                    .alpha(1f)
                    .setDuration(150L)
                    .setInterpolator(AkunMotion.EASE_OUT)
                    .start()
            }
        } else if (isAttachedToWindow && height > 0) {
            runSlideIn(height.toFloat())
        } else {
            pendingPreDraw = OneShotPreDrawListener.add(this) {
                pendingPreDraw = null
                if (visibility != VISIBLE) return@add
                val h = height.takeIf { it > 0 }?.toFloat() ?: (56f * density)
                runSlideIn(h)
            }
        }

        val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        val talkBackOn = am?.isTouchExplorationEnabled == true
        if (!talkBackOn) {
            val r = Runnable { hide() }
            dismissRunnable = r
            handler.postDelayed(r, 8_000L)
        }
    }

    fun hide() {
        cancelTimer()
        cancelEnterPreDraw()
        animate().cancel()
        if (visibility != VISIBLE) return

        if (!isAttachedToWindow || height <= 0) {
            finishHide()
            return
        }

        if (AkunMotion.isReducedMotion()) {
            animate()
                .alpha(0f)
                .setDuration(150L)
                .setInterpolator(AkunMotion.EASE_OUT)
                .withEndAction { finishHide() }
                .start()
        } else {
            val exitY = height.toFloat() + 24f * density
            animate()
                .translationY(exitY)
                .alpha(0f)
                .setDuration(200L)
                .setInterpolator(AkunMotion.EASE_OUT)
                .withEndAction { finishHide() }
                .start()
        }
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (visibility != VISIBLE) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointerId = ev.getPointerId(0)
                downRawX = ev.rawX
                downRawY = ev.rawY
                isDraggingDown = false
                recycleVelocityTracker()
                velocityTracker = VelocityTracker.obtain()
                addScreenSpaceMovement(ev)
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                val idx = ev.findPointerIndex(activePointerId)
                if (idx < 0) return false
                addScreenSpaceMovement(ev)
                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY
                if (abs(dy) > touchSlop && abs(dy) > abs(dx)) {
                    isDraggingDown = true
                    animate().cancel()
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
            }
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> {
                isDraggingDown = false
                activePointerId = MotionEvent.INVALID_POINTER_ID
                recycleVelocityTracker()
            }
        }
        return super.onInterceptTouchEvent(ev)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (visibility != VISIBLE) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointerId = event.getPointerId(0)
                downRawX = event.rawX
                downRawY = event.rawY
                isDraggingDown = false
                recycleVelocityTracker()
                velocityTracker = VelocityTracker.obtain()
                addScreenSpaceMovement(event)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val idx = event.findPointerIndex(activePointerId)
                if (idx < 0) return true
                addScreenSpaceMovement(event)
                val dy = event.rawY - downRawY
                if (!isDraggingDown && abs(dy) > touchSlop) {
                    isDraggingDown = true
                    animate().cancel()
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                if (isDraggingDown) {
                    if (dy < 0f) {
                        translationY = AkunMotion.rubberband(dy, 48f * density, 0.35f)
                        alpha = 1f
                    } else {
                        translationY = dy
                        alpha = (1f - dy / (96f * density)).coerceIn(0.25f, 1f)
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> {
                val idx = event.findPointerIndex(activePointerId)
                addScreenSpaceMovement(event)
                velocityTracker?.computeCurrentVelocity(1000)
                val velocityY = if (idx >= 0) velocityTracker?.getYVelocity(activePointerId) ?: 0f else 0f
                recycleVelocityTracker()
                parent?.requestDisallowInterceptTouchEvent(false)

                val dismissThresholdPx = 36f * density
                val velocityThresholdPxPerSec = 350f * density
                if (event.actionMasked == MotionEvent.ACTION_UP &&
                    (translationY > dismissThresholdPx || velocityY > velocityThresholdPxPerSec)
                ) {
                    hide()
                } else {
                    animate()
                        .translationY(0f)
                        .alpha(1f)
                        .setDuration(180L)
                        .setInterpolator(AkunMotion.EASE_OUT)
                        .start()
                }
                isDraggingDown = false
                activePointerId = MotionEvent.INVALID_POINTER_ID
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        cancelTimer()
        cancelEnterPreDraw()
        animate().cancel()
        recycleVelocityTracker()
    }

    private fun runSlideIn(measuredHeightPx: Float) {
        translationY = measuredHeightPx + 24f * density
        alpha = 0f
        animate()
            .translationY(0f)
            .alpha(1f)
            .setDuration(280L)
            .setInterpolator(AkunMotion.EASE_OUT)
            .start()
    }

    private fun finishHide() {
        visibility = GONE
        translationY = 0f
        alpha = 1f
    }

    private fun addScreenSpaceMovement(event: MotionEvent) {
        val vt = velocityTracker ?: return
        val copy = MotionEvent.obtain(event)
        try {
            copy.offsetLocation(event.rawX - event.x, event.rawY - event.y)
            vt.addMovement(copy)
        } finally {
            copy.recycle()
        }
    }

    private fun cancelEnterPreDraw() {
        pendingPreDraw?.removeListener()
        pendingPreDraw = null
    }

    private fun cancelTimer() {
        dismissRunnable?.let { handler.removeCallbacks(it) }
        dismissRunnable = null
    }

    private fun recycleVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }
}
