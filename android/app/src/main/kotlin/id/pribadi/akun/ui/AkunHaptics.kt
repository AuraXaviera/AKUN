package id.pribadi.akun.ui

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import id.pribadi.akun.ui.components.AkunMotion

/**
 * Restrained system-respecting haptics (Apple HIG playing-haptics.md)
 * and reduced-motion-safe SpringAnimation (Hallmark Gates 10a, 12, 27).
 */
object AkunHaptics {
    fun selection(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    fun impact(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
    }

    fun confirm(view: View) {
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.VIRTUAL_KEY
        }
        view.performHapticFeedback(code)
    }

    fun reject(view: View) {
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.REJECT
        } else {
            HapticFeedbackConstants.LONG_PRESS
        }
        view.performHapticFeedback(code)
    }

    fun revealSheet(sheetView: View) {
        if (AkunMotion.isReducedMotion()) {
            sheetView.translationY = 0f
            sheetView.alpha = 1f
            return
        }
        sheetView.translationY = 180f
        sheetView.alpha = 0.85f
        sheetView.animate()
            .alpha(1f)
            .setDuration(140L)
            .setInterpolator(AkunMotion.EASE_OUT)
            .start()
        SpringAnimation(sheetView, DynamicAnimation.TRANSLATION_Y, 0f).apply {
            spring = SpringForce(0f).apply {
                stiffness = 460f
                dampingRatio = 0.90f
            }
            start()
        }
    }
}
