package id.pribadi.akun.ui.components

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.View
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import id.pribadi.akun.R
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Apple HIG squircle icon badge with semantic tonal backgrounds and
 * automatically tinted centered vector glyphs.
 */
class SquircleIconBadgeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    enum class Tone { ACCENT, OK, WARN, URGENT, NEUTRAL, SOLID_ACCENT }

    private var tone: Tone = Tone.ACCENT
    @DrawableRes
    private var iconRes: Int = 0
    private var iconDrawable: Drawable? = null
    private var explicitCornerRadiusPx: Float = -1f

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.75f * resources.displayMetrics.density
    }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val boundsRect = RectF()
    private val strokeRect = RectF()
    private val shadowRect = RectF()

    init {
        if (importantForAccessibility == IMPORTANT_FOR_ACCESSIBILITY_AUTO) {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        if (attrs != null) {
            val ta = context.obtainStyledAttributes(attrs, R.styleable.SquircleIconBadgeView, defStyleAttr, 0)
            try {
                val toneIdx = ta.getInt(R.styleable.SquircleIconBadgeView_badgeTone, 0)
                tone = Tone.entries.getOrElse(toneIdx) { Tone.ACCENT }
                iconRes = ta.getResourceId(R.styleable.SquircleIconBadgeView_badgeIcon, 0)
                explicitCornerRadiusPx = ta.getDimension(R.styleable.SquircleIconBadgeView_badgeCornerRadius, -1f)
            } finally {
                ta.recycle()
            }
        }
        loadIconDrawable()
    }

    fun configure(tone: Tone, @DrawableRes iconRes: Int) {
        this.tone = tone
        if (this.iconRes != iconRes || iconDrawable == null) {
            this.iconRes = iconRes
            loadIconDrawable()
        }
        invalidate()
    }

    fun configureForRecordType(recordType: String) {
        when (recordType) {
            "credential" -> configure(Tone.ACCENT, R.drawable.ic_cat_credential)
            "esim" -> configure(Tone.OK, R.drawable.ic_cat_esim)
            "vpn_proxy" -> configure(Tone.ACCENT, R.drawable.ic_cat_vpn)
            "subscription" -> configure(Tone.WARN, R.drawable.ic_cat_subscription)
            else -> configure(Tone.NEUTRAL, R.drawable.ic_cat_note)
        }
    }

    private fun loadIconDrawable() {
        iconDrawable = if (iconRes != 0) {
            ContextCompat.getDrawable(context, iconRes)?.mutate()
        } else {
            null
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val defaultSize = resources.getDimensionPixelSize(R.dimen.badge_size_md)
        val w = resolveSize(defaultSize, widthMeasureSpec)
        val h = resolveSize(defaultSize, heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val contentW = (width - paddingLeft - paddingRight).toFloat()
        val contentH = (height - paddingTop - paddingBottom).toFloat()
        if (contentW <= 0f || contentH <= 0f) return

        val side = min(contentW, contentH)
        val left = paddingLeft + (contentW - side) * 0.5f
        val top = paddingTop + (contentH - side) * 0.5f
        val radius = if (explicitCornerRadiusPx >= 0f) explicitCornerRadiusPx else side * 0.28f
        val density = resources.displayMetrics.density

        val bgColorRes: Int
        val iconColorRes: Int
        when (tone) {
            Tone.ACCENT -> {
                bgColorRes = R.color.akun_tint_accent
                iconColorRes = R.color.akun_accent
            }
            Tone.OK -> {
                bgColorRes = R.color.akun_tint_ok
                iconColorRes = R.color.akun_status_ok
            }
            Tone.WARN -> {
                bgColorRes = R.color.akun_tint_warn
                iconColorRes = R.color.akun_status_warn
            }
            Tone.URGENT -> {
                bgColorRes = R.color.akun_tint_urgent
                iconColorRes = R.color.akun_status_urgent
            }
            Tone.NEUTRAL -> {
                bgColorRes = R.color.akun_tint_neutral
                iconColorRes = R.color.akun_ink_2
            }
            Tone.SOLID_ACCENT -> {
                bgColorRes = R.color.akun_accent_fill
                iconColorRes = R.color.akun_accent_fill_ink
            }
        }

        val insetForShadow = if (tone == Tone.SOLID_ACCENT && !AkunMotion.isNightMode(context)) {
            val dy = 1.5f * density
            shadowPaint.color = ContextCompat.getColor(context, R.color.akun_shadow_soft)
            shadowRect.set(left + 0.5f * density, top + dy, left + side - 0.5f * density, top + side)
            canvas.drawRoundRect(shadowRect, radius, radius, shadowPaint)
            0.5f * density
        } else {
            0f
        }

        boundsRect.set(
            left,
            top,
            left + side,
            top + side - insetForShadow
        )
        fillPaint.color = ContextCompat.getColor(context, bgColorRes)
        canvas.drawRoundRect(boundsRect, radius, radius, fillPaint)

        if (tone != Tone.SOLID_ACCENT) {
            val halfStroke = strokePaint.strokeWidth * 0.5f
            strokeRect.set(
                boundsRect.left + halfStroke,
                boundsRect.top + halfStroke,
                boundsRect.right - halfStroke,
                boundsRect.bottom - halfStroke
            )
            strokePaint.color = ContextCompat.getColor(context, R.color.akun_rule_subtle)
            canvas.drawRoundRect(strokeRect, (radius - halfStroke).coerceAtLeast(0f), (radius - halfStroke).coerceAtLeast(0f), strokePaint)
        }

        val drawable = iconDrawable ?: return
        val iconColor = ContextCompat.getColor(context, iconColorRes)
        val wrapped = DrawableCompat.wrap(drawable)
        DrawableCompat.setTint(wrapped, iconColor)

        val iconSize = (side * 0.54f).roundToInt().coerceAtLeast(1)
        val cx = boundsRect.centerX()
        val cy = boundsRect.centerY()
        val il = (cx - iconSize * 0.5f).roundToInt()
        val it = (cy - iconSize * 0.5f).roundToInt()
        wrapped.setBounds(il, it, il + iconSize, it + iconSize)
        wrapped.draw(canvas)
    }
}
