package app.simple.felicity.decorations.itemdecorations

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.View
import androidx.core.content.ContextCompat
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import app.simple.felicity.decoration.R
import app.simple.felicity.decorations.overscroll.CustomVerticalRecyclerView
import app.simple.felicity.preferences.AccessibilityPreferences
import app.simple.felicity.theme.managers.ThemeManager

/**
 * Adds blank space at the top of the first list item equal to the height of a floating header
 * (e.g. [app.simple.felicity.decorations.views.AppHeader]).
 *
 * This is the cleanest way to push list content below an overlaid header without touching
 * [RecyclerView.setPadding], which causes unwanted scroll side effects during item drags.
 *
 * Call [updateHeaderHeight] whenever the header height changes.
 */
class HeaderSpacingItemDecoration(headerHeight: Int = 0) : RecyclerView.ItemDecoration() {

    var headerHeight: Int = headerHeight
        set(value) {
            if (field != value) {
                field = value
                // Trigger a re-layout so the new offset is picked up immediately
                attachedRecyclerView?.invalidateItemDecorations()
            }
        }

    private var attachedRecyclerView: RecyclerView? = null
    private var searchIcon: Drawable? = null
    private var circlePaint: Paint? = null
    private val arcRect = RectF()

    private var wasOverscrollingTop = false
    private var isDismissing = false
    private var lastActiveProgress = 0f
    private var lastActiveGap = 0f
    private var dismissStartProgress = 0f
    private var dismissStartGap = 0f
    private var dismissProgress = 0f

    private var isCircleFull = false
    private var iconScale = 1f
    private val iconScaleHolder = FloatValueHolder(1f)
    private val iconBounceSpring = SpringAnimation(iconScaleHolder).apply {
        minimumVisibleChange = DynamicAnimation.MIN_VISIBLE_CHANGE_SCALE
        spring = SpringForce(1f).apply {
            stiffness = 500f
            dampingRatio = 0.35f
        }
        addUpdateListener { _, value, _ ->
            iconScale = value
            attachedRecyclerView?.invalidate()
        }
    }

    override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
        attachedRecyclerView = parent

        if (searchIcon == null) {
            searchIcon = ContextCompat.getDrawable(parent.context, R.drawable.ic_search)?.mutate()?.apply {
                setTint(ThemeManager.accent.secondaryAccentColor)
            }
        }

        val position = parent.getChildAdapterPosition(view)
        // NO_POSITION (-1) is returned for items being dragged or not yet laid out — skip them
        if (position == RecyclerView.NO_POSITION) {
            outRect.top = 0
            return
        }

        if (isInFirstRow(view, parent, position)) {
            outRect.top = headerHeight
        } else {
            outRect.top = 0
        }
    }

    override fun onDrawOver(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
        super.onDrawOver(c, parent, state)
        attachedRecyclerView = parent
        val customRv = parent as? CustomVerticalRecyclerView ?: return

        val firstChild = parent.getChildAt(0)
        if (firstChild == null || parent.getChildAdapterPosition(firstChild) != 0) {
            finishDismiss()
            return
        }

        val gap = firstChild.translationY
        val displayProgress: Float

        if (customRv.isOverscrollingTop) {
            isDismissing = false
            val progress = customRv.topOverscrollProgress
            if (progress <= 0f || gap <= 0f) {
                wasOverscrollingTop = false
                lastActiveProgress = 0f
                lastActiveGap = 0f
                resetBounce()
                return
            }

            wasOverscrollingTop = true
            lastActiveProgress = progress
            lastActiveGap = gap
            displayProgress = progress
            updateBounceState(progress >= 1f)
        } else {
            if (wasOverscrollingTop) {
                wasOverscrollingTop = false
                if (lastActiveProgress > 0f && gap > 0f) {
                    isDismissing = true
                    dismissStartProgress = lastActiveProgress
                    dismissStartGap = maxOf(lastActiveGap, gap)
                    dismissProgress = lastActiveProgress
                    updateBounceState(false)
                } else {
                    finishDismiss()
                    return
                }
            }

            if (!isDismissing || gap <= 0.5f || dismissStartGap <= 0f) {
                finishDismiss()
                return
            }

            val ratio = (gap / dismissStartGap).coerceIn(0f, 1f)
            dismissProgress = minOf(dismissProgress, dismissStartProgress * ratio)
            if (dismissProgress <= 0.005f) {
                finishDismiss()
                return
            }

            displayProgress = dismissProgress
        }

        drawSearchIndicator(c, parent, firstChild, gap, displayProgress)
    }

    private fun drawSearchIndicator(
            c: Canvas,
            parent: RecyclerView,
            firstChild: View,
            gap: Float,
            progress: Float
    ) {
        searchIcon?.let { icon ->
            val density = parent.context.resources.displayMetrics.density
            val alpha = (progress * 255).toInt().coerceIn(0, 255)
            icon.alpha = alpha

            val iconSize = (24 * density).toInt()
            val left = (parent.width - iconSize) / 2
            val top = (firstChild.top + (gap - iconSize) / 2).toInt()
            val cx = left + iconSize / 2f
            val cy = top + iconSize / 2f

            c.save()
            c.scale(iconScale, iconScale, cx, cy)
            icon.setBounds(left, top, left + iconSize, top + iconSize)
            icon.draw(c)
            c.restore()

            if (circlePaint == null) {
                circlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = 2f * density
                    color = ThemeManager.accent.secondaryAccentColor
                    strokeCap = Paint.Cap.ROUND
                }
            }

            circlePaint?.let { paint ->
                val radius = iconSize / 2f + 8f * density

                paint.alpha = alpha
                arcRect.set(cx - radius, cy - radius, cx + radius, cy + radius)
                c.drawArc(arcRect, -90f, progress * 360f, false, paint)
            }
        }
    }

    private fun updateBounceState(isFull: Boolean) {
        if (isFull == isCircleFull) return
        isCircleFull = isFull

        if (AccessibilityPreferences.isAnimationReduced()) {
            iconBounceSpring.cancel()
            iconScale = if (isFull) ARMED_SCALE else 1f
            iconScaleHolder.value = iconScale
            return
        }

        if (isFull) {
            iconBounceSpring.cancel()
            iconScaleHolder.value = iconScale
            iconBounceSpring.setStartVelocity(4f)
            iconBounceSpring.animateToFinalPosition(ARMED_SCALE)
        } else {
            iconBounceSpring.animateToFinalPosition(1f)
        }
    }

    private fun finishDismiss() {
        wasOverscrollingTop = false
        isDismissing = false
        lastActiveProgress = 0f
        lastActiveGap = 0f
        dismissStartProgress = 0f
        dismissStartGap = 0f
        dismissProgress = 0f
        resetBounce()
    }

    private fun resetBounce() {
        if (!isCircleFull && iconScale == 1f && !iconBounceSpring.isRunning) return
        isCircleFull = false
        iconBounceSpring.cancel()
        iconScale = 1f
        iconScaleHolder.value = 1f
    }

    /**
     * Returns true if the item at [position] is in the very first row, taking the layout
     * manager's span count into account.
     *
     * - [GridLayoutManager]: asks the SpanSizeLookup so items with span > 1 are handled correctly.
     * - [StaggeredGridLayoutManager]: every item whose column index < spanCount is in "row 0",
     *   i.e. the first [spanCount] items that haven't been pushed down by a full-span item.
     * - Everything else (linear): only position 0 is the "first row".
     */
    private fun isInFirstRow(view: View, parent: RecyclerView, position: Int): Boolean {
        if (position < 0) return false
        return when (val lm = parent.layoutManager) {
            is GridLayoutManager -> {
                val spanCount = lm.spanCount
                val lookup = lm.spanSizeLookup
                // Accumulate span widths from 0 up to (but not including) this position.
                // If they haven't yet filled a complete row, this item is still in row 0.
                var spansUsed = 0
                for (i in 0 until position) {
                    spansUsed += lookup.getSpanSize(i)
                    if (spansUsed >= spanCount) return false // a full row was completed before reaching position
                }
                true
            }
            is StaggeredGridLayoutManager -> {
                // In a staggered grid each column holds its own independent stream of items.
                // The first item in each column is effectively "row 0".
                // We approximate this by checking if the item's span index < spanCount and
                // there is no full-span item above it at position 0.
                val lp = view.layoutParams as? StaggeredGridLayoutManager.LayoutParams
                // Full-span item at position 0 occupies the whole first row.
                if (lp?.isFullSpan == true) return position == 0
                // Otherwise the first spanCount non-full-span items are in row 0.
                position < lm.spanCount
            }
            else -> position == 0
        }
    }

    fun updateHeaderHeight(height: Int) {
        headerHeight = height
    }

    fun detach() {
        finishDismiss()
        attachedRecyclerView?.removeItemDecoration(this)
        attachedRecyclerView = null
    }

    companion object {
        private const val ARMED_SCALE = 1.12f
    }
}
