package id.pribadi.akun.ui.components

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.view.animation.PathInterpolator
import androidx.core.content.ContextCompat
import id.pribadi.akun.R
import java.util.WeakHashMap
import kotlin.math.abs

/**
 * Shared physics primitives, easing curves, and tactile micro-interactions
 * modeled after Apple WWDC Fluid Interfaces and Emil Kowalski motion craft.
 */
object AkunMotion {

    private val activeShakeAnims = WeakHashMap<View, ObjectAnimator>()

    val EASE_OUT: PathInterpolator = PathInterpolator(0.23f, 1.0f, 0.32f, 1.0f)
    val EASE_IN_OUT: PathInterpolator = PathInterpolator(0.77f, 0.0f, 0.175f, 1.0f)
    val EASE_DRAWER: PathInterpolator = PathInterpolator(0.32f, 0.72f, 0.0f, 1.0f)

    fun isReducedMotion(): Boolean = !ValueAnimator.areAnimatorsEnabled()

    internal fun isNightMode(context: Context): Boolean {
        val nightMask = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return nightMask == Configuration.UI_MODE_NIGHT_YES
    }

    /**
     * Apple WWDC 2018 exponential-decay momentum projection (px).
     */
    fun project(velocityPxPerSec: Float, decelerationRate: Float = 0.998f): Float {
        if (decelerationRate <= 0f || decelerationRate >= 1f) return 0f
        return (velocityPxPerSec / 1000f) * decelerationRate / (1f - decelerationRate)
    }

    /**
     * Apple WWDC 2018 soft rubber-band resistance past a boundary (px).
     */
    fun rubberband(overshootPx: Float, dimensionPx: Float, constant: Float = 0.55f): Float {
        if (dimensionPx <= 0f || overshootPx == 0f) return 0f
        val absOvershoot = abs(overshootPx)
        val damped = (1f - (1f / ((absOvershoot * constant / dimensionPx) + 1f))) * dimensionPx
        return if (overshootPx < 0f) -damped else damped
    }

    /**
     * Emil Kowalski press-scale feedback (0.97 on ACTION_DOWN in 110ms EASE_OUT;
     * 1.0 on ACTION_UP/CANCEL in 150ms EASE_OUT). Never consumes click events.
     */
    @SuppressLint("ClickableViewAccessibility")
    fun attachPressScale(view: View, pressedScale: Float = 0.97f) {
        view.setOnTouchListener { v, event ->
            if (!v.isEnabled || isReducedMotion()) {
                if (v.scaleX != 1f || v.scaleY != 1f) {
                    v.scaleX = 1f
                    v.scaleY = 1f
                }
                return@setOnTouchListener false
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().cancel()
                    v.animate()
                        .scaleX(pressedScale)
                        .scaleY(pressedScale)
                        .setDuration(110L)
                        .setInterpolator(EASE_OUT)
                        .start()
                }
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> {
                    v.animate().cancel()
                    v.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(150L)
                        .setInterpolator(EASE_OUT)
                        .start()
                }
            }
            false
        }
    }

    /**
     * Subtle horizontal reject nudge on invalid passphrase (respects reduced motion).
     */
    fun shakeReject(view: View) {
        if (isReducedMotion()) {
            view.translationX = 0f
            return
        }
        val density = view.resources.displayMetrics.density
        val d1 = 8f * density
        val d2 = 5f * density
        val d3 = 4f * density
        activeShakeAnims.remove(view)?.cancel()
        view.translationX = 0f
        val anim = ObjectAnimator.ofFloat(
            view,
            View.TRANSLATION_X,
            0f, -d1, d1, -d2, d3, 0f
        ).apply {
            duration = 280L
            interpolator = EASE_OUT
        }
        activeShakeAnims[view] = anim
        anim.start()
    }

    /**
     * Applies soft Light-mode card lift (1.5dp) and guaranteed 0dp elevation in Dark mode.
     */
    fun applyLightCardElevation(view: View, elevationDp: Float = 1.5f) {
        if (isNightMode(view.context)) {
            view.elevation = 0f
            return
        }
        val density = view.resources.displayMetrics.density
        view.elevation = elevationDp * density
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val shadowColor = ContextCompat.getColor(view.context, R.color.akun_shadow_soft)
            view.outlineAmbientShadowColor = shadowColor
            view.outlineSpotShadowColor = shadowColor
        }
    }
}
