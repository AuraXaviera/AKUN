package id.pribadi.akun.ui.components

import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewGroup
import androidx.core.view.OneShotPreDrawListener
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import id.pribadi.akun.ui.AkunHaptics
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Vaul + Apple WWDC Fluid Interfaces modal bottom sheet controller.
 * Features MEDIUM/LARGE detents, 1:1 gesture tracking across grabber & header bar,
 * rubber-banded upward over-drag, momentum projection with velocity handoff,
 * synced scrim fade + background shell scaling, and full mid-flight interruptibility.
 */
class VaulSheetController(
    private val sheetOverlay: View,
    private val scrimView: View,
    private val sheetCard: View,
    private val dragHandleViews: List<View>,
    private val backgroundScaleTarget: View?,
    private val onDismissed: () -> Unit
) {

    enum class Detent { MEDIUM, LARGE }

    private val density = sheetCard.resources.displayMetrics.density
    private val baseTopMarginPx: Int =
        (sheetCard.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin ?: (12f * density).roundToInt()

    private var showing = false
    private var dismissing = false
    private var currentDetent = Detent.LARGE

    private var activeSpring: SpringAnimation? = null
    private var pendingPreDraw: OneShotPreDrawListener? = null

    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var downRawY = 0f
    private var startTranslationY = 0f
    private var velocityTracker: VelocityTracker? = null

    val isShowing: Boolean
        get() = showing

    init {
        scrimView.setOnClickListener {
            dismiss(animated = true)
        }
        val dragListener = createDragTouchListener()
        dragHandleViews.forEach { handle ->
            handle.setOnTouchListener(dragListener)
        }
    }

    fun show(detent: Detent = Detent.LARGE) {
        cancelAnimations()
        currentDetent = detent
        dismissing = false
        showing = true

        applyDetentBounds(detent)
        sheetOverlay.visibility = View.VISIBLE
        sheetCard.alpha = 1f
        sheetCard.translationY = 0f
        scrimView.alpha = 1f

        if (AkunMotion.isReducedMotion()) {
            resetBackgroundScale()
            return
        }

        if (sheetCard.isAttachedToWindow && sheetCard.height > 0) {
            val startY = sheetCard.height.toFloat()
            applySheetTranslation(startY)
            springTo(targetY = 0f, stiffness = 460f, dampingRatio = 0.90f, startVelocity = 0f)
        } else {
            // Keep resting position visible if a headless test skips pre-draw; on real Android
            // OneShotPreDrawListener executes before frame 0 and springs cleanly from offscreen.
            pendingPreDraw = OneShotPreDrawListener.add(sheetCard) {
                pendingPreDraw = null
                if (!showing || dismissing) return@add
                applyDetentBounds(currentDetent)
                val startY = sheetCard.height.takeIf { it > 0 }?.toFloat() ?: (480f * density)
                applySheetTranslation(startY)
                springTo(targetY = 0f, stiffness = 460f, dampingRatio = 0.90f, startVelocity = 0f)
            }
        }
    }

    fun dismiss(animated: Boolean = true) {
        if (!showing && sheetOverlay.visibility != View.VISIBLE) return
        cancelAnimations()
        if (!animated || AkunMotion.isReducedMotion() || !sheetCard.isAttachedToWindow || sheetCard.height <= 0) {
            finishDismiss()
            return
        }
        dismissing = true
        val targetY = sheetCard.height.toFloat()
        springTo(
            targetY = targetY,
            stiffness = 460f,
            dampingRatio = 1.0f,
            startVelocity = 0f,
            onEnd = { finishDismiss() }
        )
    }

    private fun applyDetentBounds(detent: Detent) {
        val lp = sheetCard.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val parentH = sheetOverlay.height.takeIf { it > 0 }
            ?: sheetOverlay.resources.displayMetrics.heightPixels
        if (parentH <= 0) return

        val desiredTopMargin = when (detent) {
            Detent.MEDIUM -> {
                val maxMediumHeight = max(
                    (parentH * 0.58f).roundToInt(),
                    sheetCard.paddingBottom + (260f * density).roundToInt()
                )
                (parentH - maxMediumHeight).coerceAtLeast(baseTopMarginPx)
            }
            Detent.LARGE -> {
                val maxLargeHeight = (parentH * 0.92f).roundToInt()
                (parentH - maxLargeHeight).coerceAtLeast(baseTopMarginPx)
            }
        }
        if (lp.topMargin != desiredTopMargin) {
            lp.topMargin = desiredTopMargin
            sheetCard.layoutParams = lp
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createDragTouchListener(): View.OnTouchListener {
        return View.OnTouchListener { _, event ->
            if (!showing) return@OnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    activePointerId = event.getPointerId(0)
                    downRawY = pointerRawY(event, 0)
                    cancelAnimations()
                    dismissing = false
                    startTranslationY = sheetCard.translationY
                    recycleVelocityTracker()
                    velocityTracker = VelocityTracker.obtain()
                    addScreenSpaceMovement(event)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val idx = event.findPointerIndex(activePointerId)
                    if (idx < 0) return@OnTouchListener true
                    addScreenSpaceMovement(event)
                    val sheetH = sheetCard.height.takeIf { it > 0 }?.toFloat() ?: (480f * density)
                    val rawTarget = startTranslationY + (pointerRawY(event, idx) - downRawY)
                    val visualY = if (rawTarget < 0f) {
                        AkunMotion.rubberband(rawTarget, sheetH, 0.55f)
                    } else {
                        rawTarget
                    }
                    applySheetTranslation(visualY)
                    true
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    val pointerIndex = event.actionIndex
                    val pointerId = event.getPointerId(pointerIndex)
                    if (pointerId == activePointerId) {
                        val newIndex = if (pointerIndex == 0) 1 else 0
                        if (newIndex < event.pointerCount) {
                            activePointerId = event.getPointerId(newIndex)
                            startTranslationY = sheetCard.translationY
                            downRawY = pointerRawY(event, newIndex)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> {
                    val idx = event.findPointerIndex(activePointerId)
                    addScreenSpaceMovement(event)
                    velocityTracker?.computeCurrentVelocity(1000)
                    val velocityY = if (idx >= 0) {
                        velocityTracker?.getYVelocity(activePointerId) ?: 0f
                    } else {
                        0f
                    }
                    recycleVelocityTracker()
                    activePointerId = MotionEvent.INVALID_POINTER_ID

                    val sheetH = sheetCard.height.takeIf { it > 0 }?.toFloat() ?: (480f * density)
                    val currentY = sheetCard.translationY
                    val projectedY = currentY + AkunMotion.project(velocityY, 0.998f)
                    val shouldDismiss = event.actionMasked == MotionEvent.ACTION_UP &&
                        (projectedY > sheetH * 0.36f || velocityY > 1200f)

                    if (shouldDismiss) {
                        if (AkunMotion.isReducedMotion()) {
                            finishDismiss()
                        } else {
                            dismissing = true
                            springTo(
                                targetY = sheetH,
                                stiffness = 460f,
                                dampingRatio = 1.0f,
                                startVelocity = velocityY.coerceAtLeast(0f),
                                onEnd = { finishDismiss() }
                            )
                        }
                    } else {
                        if (AkunMotion.isReducedMotion()) {
                            applySheetTranslation(0f)
                        } else {
                            AkunHaptics.impact(sheetCard)
                            springTo(
                                targetY = 0f,
                                stiffness = 500f,
                                dampingRatio = 0.86f,
                                startVelocity = velocityY
                            )
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun pointerRawY(event: MotionEvent, pointerIndex: Int): Float {
        val offsetY = event.rawY - event.y
        return event.getY(pointerIndex) + offsetY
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

    private fun springTo(
        targetY: Float,
        stiffness: Float,
        dampingRatio: Float,
        startVelocity: Float,
        onEnd: (() -> Unit)? = null
    ) {
        cancelAnimations()
        activeSpring = SpringAnimation(sheetCard, DynamicAnimation.TRANSLATION_Y, targetY).apply {
            spring = SpringForce(targetY).apply {
                this.stiffness = stiffness
                this.dampingRatio = dampingRatio
            }
            if (startVelocity != 0f) {
                setStartVelocity(startVelocity)
            }
            addUpdateListener { _, value, _ ->
                updateLinkedChrome(value)
            }
            if (onEnd != null) {
                addEndListener { _, canceled, _, _ ->
                    if (!canceled) {
                        onEnd()
                    }
                }
            }
            start()
        }
    }

    private fun applySheetTranslation(translationY: Float) {
        sheetCard.translationY = translationY
        updateLinkedChrome(translationY)
    }

    private fun updateLinkedChrome(translationY: Float) {
        val dismissDist = sheetCard.height.takeIf { it > 0 }?.toFloat() ?: (480f * density)
        val openProgress = (1f - (translationY / dismissDist).coerceIn(0f, 1f))
        scrimView.alpha = openProgress
        val target = backgroundScaleTarget ?: return
        if (AkunMotion.isReducedMotion()) {
            resetBackgroundScale()
            return
        }
        if (target.width > 0 && target.height > 0) {
            target.pivotX = target.width * 0.5f
            target.pivotY = target.height * 0.15f
        }
        val scale = 1f - 0.035f * openProgress
        target.scaleX = scale
        target.scaleY = scale
    }

    private fun resetBackgroundScale() {
        backgroundScaleTarget?.let {
            it.scaleX = 1f
            it.scaleY = 1f
        }
    }

    private fun finishDismiss() {
        cancelAnimations()
        recycleVelocityTracker()
        showing = false
        dismissing = false
        sheetCard.translationY = 0f
        sheetCard.alpha = 1f
        scrimView.alpha = 0f
        resetBackgroundScale()
        sheetOverlay.visibility = View.GONE
        onDismissed()
    }

    private fun cancelAnimations() {
        pendingPreDraw?.removeListener()
        pendingPreDraw = null
        activeSpring?.cancel()
        activeSpring = null
    }

    private fun recycleVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }
}
