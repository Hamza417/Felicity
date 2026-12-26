package app.simple.felicity.decorations.itemdecorations

import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.view.View
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import app.simple.felicity.decoration.R
import app.simple.felicity.decorations.overscroll.CustomVerticalRecyclerView
import app.simple.felicity.shared.constants.AppConstants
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
        val customRv = parent as? CustomVerticalRecyclerView ?: return
        
        val firstChild = parent.getChildAt(0) ?: return
        if (parent.getChildAdapterPosition(firstChild) != 0) return
        
        val gap = firstChild.translationY
        if (gap <= 0f) {
            customRv.isOverscrollingTop = false
        }
        
        if (gap > 0f && customRv.isOverscrollingTop) {
            searchIcon?.let { icon ->
                val threshold = AppConstants.MAX_OVERSCROLL_THRESHOLD_DP * parent.context.resources.displayMetrics.density
                // The gap (translationY) only reaches threshold / 2 when accumulatedPull reaches threshold
                // due to the overscroll dampening in CustomVerticalRecyclerView.
                val maxGap = threshold / 2f
                val alpha = (gap / maxGap * 255).toInt().coerceIn(0, 255)
                icon.alpha = alpha
                
                val iconSize = (24 * parent.context.resources.displayMetrics.density).toInt()
                val left = (parent.width - iconSize) / 2
                val top = (firstChild.top + (gap - iconSize) / 2).toInt()
                
                icon.setBounds(left, top, left + iconSize, top + iconSize)
                icon.draw(c)
            }
        }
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
                    if (spansUsed >= spanCount) return false  // a full row was completed before reaching position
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
        attachedRecyclerView?.removeItemDecoration(this)
        attachedRecyclerView = null
    }
}

