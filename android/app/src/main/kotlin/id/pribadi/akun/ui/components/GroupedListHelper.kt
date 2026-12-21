package id.pribadi.akun.ui.components

import android.view.View
import id.pribadi.akun.R

/**
 * Applies inset grouped rounded-card row chrome to RecyclerView rows so lists
 * hug their actual item count without painting hollow full-height background boxes.
 */
object GroupedListHelper {

    enum class Position { SINGLE, TOP, MIDDLE, BOTTOM }

    fun positionOf(index: Int, count: Int): Position {
        if (count <= 1) return Position.SINGLE
        return when {
            index <= 0 -> Position.TOP
            index >= count - 1 -> Position.BOTTOM
            else -> Position.MIDDLE
        }
    }

    /**
     * Applies bg_grouped_row_{single,top,middle,bottom}, clipToOutline = true,
     * and hides divider on BOTTOM/SINGLE rows.
     */
    fun applyRowChrome(rowContainer: View, divider: View?, position: Position) {
        val bgRes = when (position) {
            Position.SINGLE -> R.drawable.bg_grouped_row_single
            Position.TOP -> R.drawable.bg_grouped_row_top
            Position.MIDDLE -> R.drawable.bg_grouped_row_middle
            Position.BOTTOM -> R.drawable.bg_grouped_row_bottom
        }
        rowContainer.setBackgroundResource(bgRes)
        rowContainer.clipToOutline = true
        divider?.visibility = when (position) {
            Position.SINGLE, Position.BOTTOM -> View.GONE
            Position.TOP, Position.MIDDLE -> View.VISIBLE
        }
    }
}
