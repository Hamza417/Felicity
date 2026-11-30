package app.simple.felicity.decorations.fastscroll

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.children
import androidx.recyclerview.widget.RecyclerView
import app.simple.felicity.theme.interfaces.ThemeChangedListener
import app.simple.felicity.theme.managers.ThemeManager
import app.simple.felicity.theme.models.Accent
import app.simple.felicity.theme.models.Theme
import kotlin.math.min

/**
 * A slim, edge-hugging alphabet index bar (like the one in Contacts apps).
 *
 * It knows nothing about letters or sorting: [setCells] receives the labels already produced by
 * the platform collation, so Cyrillic, Persian or pinyin-backed Chinese need no special casing
 * here. Empty buckets ([Cell.position] < 0) are drawn dimmed and never react to touch.
 *
 * The bar adds itself next to the list inside the list's [ViewGroup] parent, mirroring
 * [SectionedFastScroller] and [SlideFastScroller]; it is not a RecyclerView item decorator and
 * does not intercept the list's scroll mechanism. Touching a cell ticks the haptic motor and
 * floats the touched label next to the bar.
 *
 * @author Hamza417
 */
class AlphabetIndexBar @JvmOverloads constructor(
        context: Context,
        attrs: AttributeSet? = null,
        defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), ThemeChangedListener {

    /** One bar cell; [position] < 0 means the bucket has no items, so the cell is greyed out. */
    data class Cell(val label: String, val position: Int)

    private val visualWidth = dp(28f)
    private val touchWidth = dp(40f)
    private val labelPadding = dp(4f)
    private val highlightPadding = dp(1f)
    private val minTextSize = sp(8f)
    private val maxTextSize = sp(10f)

    private var cells: List<Cell> = emptyList()
    private var lastTouchedCell = -1
    private var currentCell = -1
    private var onCellSelected: ((Cell) -> Unit)? = null
    private var topInset = dp(56f)
    private var bottomInset = dp(16f)
    private var cellHeight = 0f
    private var contentTop = 0f
    // Caps how far apart the labels drift when a list only fills a few buckets; the column
    // stays centred in the list instead of stretching to the full height.
    private val maxCellHeight = dp(32f)
    private val bubbleGap = dp(4f)
    private val bubbleSize = dp(80f)
    private val bubbleRise = dp(40f)
    private var bubbleView: TextView? = null

    // Refreshed by [loadColors] because the accent can follow the album art and therefore
    // changes while the bar is on screen.
    private var textColor = ThemeManager.theme.textViewTheme.primaryTextColor
    private var emptyTextColor = withAlpha(textColor, 0.25f)
    private var highlightColor = ThemeManager.accent.primaryAccentColor
    private var highlightTextColor = ThemeManager.theme.viewGroupTheme.backgroundColor

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        color = textColor
    }

    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = highlightColor
    }

    init {
        contentDescription = "Alphabet index"
        isClickable = true
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ThemeManager.addListener(this)
        loadColors()
    }

    override fun onDetachedFromWindow() {
        ThemeManager.removeListener(this)
        (bubbleView?.parent as? ViewGroup)?.removeView(bubbleView)
        bubbleView = null
        super.onDetachedFromWindow()
    }

    override fun onAccentChanged(accent: Accent) {
        loadColors()
    }

    override fun onThemeChanged(theme: Theme, animate: Boolean) {
        loadColors()
    }

    /**
     * Re-reads every color from the current theme. The accent follows the album art by default,
     * so this runs on each track change through [onAccentChanged].
     */
    private fun loadColors() {
        textColor = ThemeManager.theme.textViewTheme.primaryTextColor
        emptyTextColor = withAlpha(textColor, 0.25f)
        highlightColor = ThemeManager.accent.primaryAccentColor
        highlightTextColor = ThemeManager.theme.viewGroupTheme.backgroundColor
        textPaint.color = textColor
        highlightPaint.color = highlightColor
        bubbleView?.let { applyBubbleColors(it) }
        invalidate()
    }

    fun setCells(cells: List<Cell>) {
        hideBubble()
        currentCell = -1
        this.cells = cells
        lastTouchedCell = -1
        computeLayout()
        invalidate()
    }

    fun setOnCellSelectedListener(listener: (Cell) -> Unit) {
        onCellSelected = listener
    }

    /** Top/bottom insets keep the labels clear of the app header and the mini player. */
    fun setContentInsets(top: Int, bottom: Int) {
        topInset = top
        bottomInset = bottom
        lastTouchedCell = -1
        computeLayout()
        invalidate()
    }

    /** The strip's top inset, so callers can align the "current" row with the readable area. */
    val contentTopInset: Int get() = topInset

    /**
     * Splits the usable height between the cells, capped so a page that only has a handful of
     * buckets shows a compact strip instead of a few letters spread over the whole screen.
     */
    private fun computeLayout() {
        val available = (height - topInset - bottomInset).toFloat()
        if (cells.isEmpty() || available <= 0f) {
            cellHeight = 0f
            contentTop = topInset.toFloat()
            return
        }
        cellHeight = minOf(available / cells.size, maxCellHeight.toFloat())
        contentTop = topInset + ((available - cellHeight * cells.size) / 2f).coerceAtLeast(0f)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // The touch area is wider than the visible strip so the bar stays easy to hit.
        setMeasuredDimension(resolveSize(touchWidth, widthMeasureSpec), resolveSize(suggestedMinimumHeight, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (cells.isEmpty()) return

        val isRtl = layoutDirection == View.LAYOUT_DIRECTION_RTL
        // LTR: sit on the right edge; RTL: sit on the left edge. Only the visual part is inset.
        val contentLeft = if (isRtl) 0f else (width - visualWidth).toFloat()
        computeLayout()
        if (cellHeight <= 0f) return

        val centerX = contentLeft + visualWidth / 2f
        val maxLabelWidth = (visualWidth - labelPadding * 2).toFloat()

        for (i in cells.indices) {
            val cell = cells[i]
            val top = contentTop + i * cellHeight
            val centerY = top + cellHeight / 2f
            val isHighlighted = i == highlightedCell() && cell.position >= 0

            if (isHighlighted) {
                val radius = min(cellHeight, visualWidth.toFloat()) / 2f - highlightPadding
                canvas.drawCircle(centerX, centerY, radius, highlightPaint)
            }

            textPaint.color = when {
                isHighlighted -> highlightTextColor
                cell.position < 0 -> emptyTextColor
                else -> textColor
            }

            drawLabel(canvas, cell.label, centerX, centerY, maxLabelWidth)
        }
    }

    /** The finger wins while dragging; otherwise the bucket of the first visible row wins. */
    private fun highlightedCell(): Int = if (lastTouchedCell >= 0) lastTouchedCell else currentCell

    /**
     * Highlights the bucket that owns [adapterPosition], so the current section is marked while
     * the list scrolls and after a jump. Safe to call on every scroll event.
     */
    fun setCurrentPosition(adapterPosition: Int) {
        if (adapterPosition < 0) return

        // The cells follow the label order, not the adapter order, and a descending sort mirrors
        // them, so pick the closest section start instead of trusting their sequence.
        var match = -1
        var closest = -1
        for (i in cells.indices) {
            val start = cells[i].position
            if (start in 0..adapterPosition && start >= closest) {
                closest = start
                match = i
            }
        }

        // Above the first song (a page header is showing, for example) the first section is the
        // one being read, so keep it lit instead of clearing the marker.
        if (match < 0) {
            match = cells.indexOfFirst { it.position >= 0 }
        }

        if (match != currentCell) {
            currentCell = match
            invalidate()
        }
    }

    private fun drawLabel(canvas: Canvas, label: String, centerX: Float, centerY: Float, maxWidth: Float) {
        var text = label
        var size = maxTextSize
        textPaint.textSize = size

        while (size > minTextSize && textPaint.measureText(text) > maxWidth) {
            size -= sp(0.5f)
            textPaint.textSize = size
        }

        if (textPaint.measureText(text) > maxWidth) {
            // Labels can be long in some languages ("Sch", "Cs", "…"), so always keep it readable.
            text = if (label.length > 1) label.substring(0, 1) + "…" else label
        }

        val textHeight = textPaint.descent() - textPaint.ascent()
        canvas.drawText(text, centerX, centerY - textHeight / 2f - textPaint.ascent(), textPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (cells.isEmpty()) return super.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (indexOf(event.y) < 0) {
                    // Above the header or below the mini player: let those views take the touch.
                    return false
                }
                parent?.requestDisallowInterceptTouchEvent(true)
                select(indexOf(event.y))
            }

            MotionEvent.ACTION_MOVE -> {
                val index = indexOf(event.y)
                bubbleView?.let { positionBubble(it, event.y) }
                select(index)
            }

            MotionEvent.ACTION_UP -> {
                val index = indexOf(event.y)
                if (index != lastTouchedCell) {
                    val cell = cells.getOrNull(index)
                    if (cell != null && cell.position >= 0) onCellSelected?.invoke(cell)
                }
                lastTouchedCell = -1
                hideBubble()
                // The last MOVE can lag behind the finger; correct once more after the gesture ends.
                post { invalidate() }
                parent?.requestDisallowInterceptTouchEvent(false)
                performClick()
            }

            MotionEvent.ACTION_CANCEL -> {
                lastTouchedCell = -1
                hideBubble()
                invalidate()
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    /** Fires the listener only when the touched cell changes, which de-bounces drags for free. */
    private fun select(index: Int) {
        val cell = cells.getOrNull(index) ?: return
        if (cell.position < 0) return
        if (index == lastTouchedCell) return
        lastTouchedCell = index
        // A tick per bucket, so dragging through the bar feels like turning a dial.
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        showBubble(cell, cellCenterOf(index))
        invalidate()
        onCellSelected?.invoke(cell)
    }

    /** Vertical center of [index] in this view's coordinates. */
    private fun cellCenterOf(index: Int): Float {
        computeLayout()
        if (cellHeight <= 0f) return topInset.toFloat()
        return contentTop + (index + 0.5f) * cellHeight
    }

    /**
     * Floating label that shows the bucket under the finger, so the letter itself does not get
     * hidden by the finger. It lives next to the bar in the list's parent, like the bar does.
     */
    private fun showBubble(cell: Cell, y: Float) {
        val bubble = ensureBubble() ?: return
        if (bubble.text != cell.label) bubble.text = cell.label
        applyBubbleColors(bubble)
        bubble.visibility = View.VISIBLE
        positionBubble(bubble, y)
        // The first frame lands before the bubble has been laid out, so anchor it again once the
        // parent has placed it; [positionBubble] measures against that placement.
        bubble.post { if (bubble.visibility == View.VISIBLE) positionBubble(bubble, y) }
        bubble.animate().cancel()
        bubble.animate().alpha(1f).setDuration(90L).start()
    }

    private fun ensureBubble(): TextView? {
        val container = parent as? ViewGroup ?: return null
        val existing = bubbleView
        if (existing != null) {
            if (existing.parent === container) return existing
            (existing.parent as? ViewGroup)?.removeView(existing)
        }

        val isRtl = layoutDirection == View.LAYOUT_DIRECTION_RTL
        val bubble = TextView(context).apply {
            textSize = 40f
            gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            alpha = 0f
            visibility = View.GONE
        }
        applyBubbleColors(bubble)
        container.addView(bubble, bubbleLayoutParams(container, isRtl))
        bubbleView = bubble
        return bubble
    }

    /**
     * Panels live in a FrameLayout where gravity can place the bubble; detail pages live in the
     * activity's CoordinatorLayout, which ignores gravity, so there the edge comes from a margin.
     */
    private fun bubbleLayoutParams(container: ViewGroup, isRtl: Boolean): ViewGroup.LayoutParams {
        val edge = touchWidth + bubbleGap
        if (container is FrameLayout) {
            return FrameLayout.LayoutParams(bubbleSize, bubbleSize).apply {
                gravity = (if (isRtl) Gravity.START else Gravity.END) or Gravity.CENTER_VERTICAL
                if (isRtl) marginStart = edge else marginEnd = edge
            }
        }
        val width = container.width.takeIf { it > 0 } ?: 0
        return ViewGroup.MarginLayoutParams(bubbleSize, bubbleSize).apply {
            marginStart = if (isRtl) edge else (width - edge - bubbleSize).coerceAtLeast(0)
        }
    }

    private fun applyBubbleColors(bubble: TextView) {
        // The bubble is translucent, so it takes the normal text color instead of the inverted one
        // the solid highlight circle uses.
        bubble.setTextColor(textColor)
        val background = bubble.background as? GradientDrawable ?: GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            // A circle, like the one Poweramp floats while scrubbing its index bar.
            cornerRadius = bubbleSize / 2f
            bubble.background = this
        }
        background.setColor(withAlpha(highlightColor, 0.7f))
    }

    /**
     * Keeps the bubble above the finger, clear of the header and the mini player. The rise is what
     * makes the label readable while a finger covers the bar itself.
     */
    private fun positionBubble(bubble: View, localY: Float) {
        val parentView = parent as? View ?: return
        val parentHeight = parentView.height
        if (parentHeight <= 0) return
        val bubbleHeight = bubble.height.takeIf { it > 0 } ?: bubbleSize
        val half = bubbleHeight / 2f
        // Sit just above the finger, then keep the whole bubble inside the usable strip.
        val wantedCenter = top + localY - bubbleRise
        val minCenter = topInset + half
        val maxCenter = (parentHeight - bottomInset - half).coerceAtLeast(minCenter)
        val center = wantedCenter.coerceIn(minCenter, maxCenter)
        // translationY is relative to the layout placement, which differs between a FrameLayout
        // (gravity centres it) and a detail page's CoordinatorLayout (margins pin it to the top).
        bubble.translationY = (center - half) - bubble.top
    }

    private fun hideBubble() {
        val bubble = bubbleView ?: return
        if (bubble.visibility != View.VISIBLE) return
        bubble.animate().cancel()
        bubble.animate().alpha(0f).setDuration(120L).withEndAction {
            bubble.visibility = View.GONE
        }.start()
    }

    private fun indexOf(y: Float): Int {
        if (cells.isEmpty()) return -1
        computeLayout()
        if (cellHeight <= 0f) return -1
        val localY = y - contentTop
        if (localY < 0f || localY >= cellHeight * cells.size) return -1
        return (localY / cellHeight).toInt().coerceIn(0, cells.lastIndex)
    }

    /** Adds this bar to the list's parent layout; calling it twice never stacks two bars. */
    fun attachTo(recyclerView: RecyclerView) {
        val parent = recyclerView.parent as? ViewGroup ?: return
        if (parent.children.any { it is AlphabetIndexBar }) return
        val isRtl = resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
        if (parent is FrameLayout) {
            parent.addView(this, FrameLayout.LayoutParams(touchWidth, ViewGroup.LayoutParams.MATCH_PARENT).apply {
                gravity = (if (isRtl) Gravity.START else Gravity.END) or Gravity.CENTER_VERTICAL
            })
        } else {
            // Detail pages host their list inside the activity's CoordinatorLayout, which ignores
            // gravity: pin the bar to the reading-end edge with margins, the way the mini player
            // positions itself in the same container.
            parent.addView(this, ViewGroup.MarginLayoutParams(touchWidth, ViewGroup.LayoutParams.MATCH_PARENT))
            alignToReadingEndEdge(parent)
        }
    }

    /** Keeps the bar on the trailing edge for parents that lay children out without gravity. */
    private fun alignToReadingEndEdge(parent: ViewGroup) {
        val apply = {
            val params = layoutParams as? ViewGroup.MarginLayoutParams
            val width = parent.width
            if (params != null && width > 0) {
                val edge = (width - touchWidth).coerceAtLeast(0)
                val rtl = resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
                params.marginStart = if (rtl) 0 else edge
                params.marginEnd = if (rtl) edge else 0
                layoutParams = params
            }
        }

        if (parent.width > 0) apply() else parent.post { apply() }
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        computeLayout()
        val parent = parent as? ViewGroup ?: return
        if (parent !is FrameLayout) {
            alignToReadingEndEdge(parent)
        }
    }

    private fun dp(value: Float): Int {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics).toInt()
    }

    private fun sp(value: Float): Float {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)
    }

    private fun withAlpha(color: Int, alpha: Float): Int {
        return (color and 0x00FFFFFF) or ((alpha.coerceIn(0f, 1f) * 255).toInt() shl 24)
    }

    companion object {
        /** Returns the bar already attached to the list, or attaches a new one. */
        fun attach(recyclerView: RecyclerView): AlphabetIndexBar {
            val existing = (recyclerView.parent as? ViewGroup)
                    ?.children
                    ?.filterIsInstance<AlphabetIndexBar>()
                    ?.firstOrNull()
            if (existing != null) return existing

            val bar = AlphabetIndexBar(recyclerView.context)
            bar.attachTo(recyclerView)
            return bar
        }
    }
}
