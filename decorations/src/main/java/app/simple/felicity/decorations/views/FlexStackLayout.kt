package app.simple.felicity.decorations.views

import android.content.Context
import android.util.AttributeSet
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import androidx.transition.ChangeBounds
import androidx.transition.TransitionManager
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds

/**
 * A custom [ViewGroup] with FrameLayout measurement semantics that toggles between two layout modes:
 * 1. Overlapping (`isOverlapping = true`): All children overlap and center vertically within the available height.
 * 2. Spread (`isOverlapping = false`): Children are justified vertically across the available height.
 *    Because every child is measured against the full container height (like a FrameLayout),
 *    tight heights cause mild overlapping between siblings rather than shrinking or crushing children.
 */
class FlexStackLayout @JvmOverloads constructor(
        context: Context,
        attrs: AttributeSet? = null,
        defStyleAttr: Int = 0
) : ViewGroup(context, attrs, defStyleAttr) {

    /**
     * Controls how leftover vertical space is distributed when [isOverlapping] is `false`
     * and the container has extra vertical space beyond the combined height of its children.
     */
    enum class JustifyMode {
        /** Pins first child to top, last to bottom, and distributes remaining space evenly between them. */
        SPACE_BETWEEN,

        /** Distributes remaining space equally above, between, and below all children. */
        SPACE_EVENLY,

        /** Gives each child equal vertical space around it (half-gap on edges, full gap between). */
        SPACE_AROUND,

        /** Packs children sequentially from the top without extra spacing. */
        START,

        /** Packs children together and centers the group vertically. */
        CENTER
    }

    init {
        clipChildren = false
        clipToPadding = false
        clipToOutline = false
    }

    /**
     * Distribution strategy for spread mode (`isOverlapping = false`) when extra vertical space exists.
     * When available height is smaller than the combined height of all children, the layout automatically
     * switches to edge-pinned mild overlapping regardless of this mode.
     */
    var justifyMode: JustifyMode = JustifyMode.SPACE_EVENLY
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
            }
        }

    /**
     * Toggles the layout configuration.
     * - `true`: Children overlap and center vertically in the available height.
     * - `false`: Children justify across the available height, mildly overlapping if height is tight.
     */
    var isOverlapping: Boolean = false
        set(value) {
            if (field != value) {
                if (isAttachedToWindow && isVisible) {
                    val changeBounds = ChangeBounds().apply {
                        duration = 500.milliseconds.inWholeMilliseconds
                        interpolator = FastOutSlowInInterpolator()
                    }

                    val transitionRoot = (parent as? ViewGroup) ?: this
                    TransitionManager.beginDelayedTransition(transitionRoot, changeBounds)
                }

                field = value
                requestLayout()
            }
        }

    /**
     * Uses FrameLayout measurement in both modes: every child gets the full available height
     * so fixed-height siblings (e.g. a waveform) never shrink or crush adjacent controls.
     */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        var maxWidth = 0
        var maxChildHeight = 0
        var totalChildrenHeight = 0
        var hasMatchParentHeightChild = false

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.isGone) continue

            val lp = child.layoutParams as FlexLayoutParams
            if (lp.height == LayoutParams.MATCH_PARENT) {
                hasMatchParentHeightChild = true
            }

            // Always pass 0 for heightUsed so children never shrink due to sibling heights
            measureChildWithMargins(child, widthMeasureSpec, 0, heightMeasureSpec, 0)

            val childTotalWidth = child.measuredWidth + lp.leftMargin + lp.rightMargin
            val childTotalHeight = child.measuredHeight + lp.topMargin + lp.bottomMargin

            maxWidth = maxOf(maxWidth, childTotalWidth)
            maxChildHeight = maxOf(maxChildHeight, childTotalHeight)
            totalChildrenHeight += childTotalHeight
        }

        val desiredHeight = (if (isOverlapping) maxChildHeight else totalChildrenHeight) +
                paddingTop + paddingBottom

        val finalWidth = resolveSize(maxWidth + paddingLeft + paddingRight, widthMeasureSpec)
        val finalHeight = resolveFinalHeight(desiredHeight, heightMeasureSpec)

        // If our final height wasn't EXACTLY known up front, give match_parent children the resolved height
        if (hasMatchParentHeightChild && MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.EXACTLY) {
            val innerHeight = maxOf(0, finalHeight - paddingTop - paddingBottom)
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.isGone) continue

                val lp = child.layoutParams as FlexLayoutParams
                if (lp.height == LayoutParams.MATCH_PARENT) {
                    val childWidthSpec = getChildMeasureSpec(
                            widthMeasureSpec,
                            paddingLeft + paddingRight + lp.leftMargin + lp.rightMargin,
                            lp.width
                    )
                    val childHeightSpec = MeasureSpec.makeMeasureSpec(
                            maxOf(0, innerHeight - lp.topMargin - lp.bottomMargin),
                            MeasureSpec.EXACTLY
                    )
                    child.measure(childWidthSpec, childHeightSpec)
                }
            }
        }

        setMeasuredDimension(finalWidth, finalHeight)
    }

    /**
     * Claims the full available `AT_MOST` height when sized via `match_parent`, `0dp`,
     * or a positive `layout_weight` inside a vertical [LinearLayout], while preserving
     * normal `wrap_content` behavior otherwise.
     */
    private fun resolveFinalHeight(desiredHeight: Int, heightMeasureSpec: Int): Int {
        val specMode = MeasureSpec.getMode(heightMeasureSpec)
        val specSize = MeasureSpec.getSize(heightMeasureSpec)
        return when (specMode) {
            MeasureSpec.EXACTLY -> specSize
            MeasureSpec.AT_MOST -> {
                if (shouldFillAvailableHeight()) specSize else minOf(desiredHeight, specSize)
            }
            else -> desiredHeight
        }
    }

    private fun shouldFillAvailableHeight(): Boolean {
        val lp = layoutParams ?: return false
        if (lp.height == LayoutParams.MATCH_PARENT || lp.height == 0) {
            return true
        }
        // Under AT_MOST, vertical LinearLayout temporarily rewrites a weighted 0dp child's
        // lp.height to WRAP_CONTENT during pass 1; check lp.weight so we still claim the space.
        val parentLinear = parent as? LinearLayout
        val linearLp = lp as? LinearLayout.LayoutParams
        return parentLinear != null &&
                parentLinear.orientation == LinearLayout.VERTICAL &&
                linearLp != null &&
                linearLp.weight > 0f
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val availableHeight = (bottom - top) - paddingTop - paddingBottom

        if (isOverlapping) {
            layoutCenteredOverlapping(availableHeight)
            return
        }

        var visibleCount = 0
        var totalChildrenHeight = 0
        var maxChildHeight = 0

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.isGone) continue

            val lp = child.layoutParams as FlexLayoutParams
            val childTotalHeight = child.measuredHeight + lp.topMargin + lp.bottomMargin
            totalChildrenHeight += childTotalHeight
            maxChildHeight = maxOf(maxChildHeight, childTotalHeight)
            visibleCount++
        }

        if (visibleCount == 0) return

        // If the container is shorter than its tallest single child, fall back to centered overlap
        // so children stay centered instead of overflowing asymmetrically out of one edge.
        if (availableHeight < maxChildHeight) {
            layoutCenteredOverlapping(availableHeight)
            return
        }

        val extraSpace = availableHeight - totalChildrenHeight
        val startOffset: Float
        val gap: Float

        if (extraSpace < 0) {
            // Mild overlap mode: pin first child to top and last child to bottom, distributing
            // a negative gap evenly between siblings without shrinking any child.
            startOffset = 0f
            gap = extraSpace.toFloat() / (visibleCount - 1)
        } else {
            when (justifyMode) {
                JustifyMode.SPACE_BETWEEN -> {
                    if (visibleCount == 1) {
                        startOffset = extraSpace / 2f
                        gap = 0f
                    } else {
                        startOffset = 0f
                        gap = extraSpace.toFloat() / (visibleCount - 1)
                    }
                }
                JustifyMode.SPACE_EVENLY -> {
                    gap = extraSpace.toFloat() / (visibleCount + 1)
                    startOffset = gap
                }
                JustifyMode.SPACE_AROUND -> {
                    gap = extraSpace.toFloat() / visibleCount
                    startOffset = gap / 2f
                }
                JustifyMode.CENTER -> {
                    startOffset = extraSpace / 2f
                    gap = 0f
                }
                JustifyMode.START -> {
                    startOffset = 0f
                    gap = 0f
                }
            }
        }

        var currentY = paddingTop + startOffset

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.isGone) continue

            val lp = child.layoutParams as FlexLayoutParams
            val childWidth = child.measuredWidth
            val childHeight = child.measuredHeight
            val childLeft = paddingLeft + lp.leftMargin
            val childTop = (currentY + lp.topMargin).roundToInt()

            child.layout(childLeft, childTop, childLeft + childWidth, childTop + childHeight)
            currentY += lp.topMargin + childHeight + lp.bottomMargin + gap
        }
    }

    private fun layoutCenteredOverlapping(availableHeight: Int) {
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.isGone) continue

            val lp = child.layoutParams as FlexLayoutParams
            val childWidth = child.measuredWidth
            val childHeight = child.measuredHeight
            val childLeft = paddingLeft + lp.leftMargin

            val spaceForChild = availableHeight - lp.topMargin - lp.bottomMargin
            val verticalOffset = (spaceForChild - childHeight) / 2
            val childTop = paddingTop + lp.topMargin + verticalOffset

            child.layout(childLeft, childTop, childLeft + childWidth, childTop + childHeight)
        }
    }

    override fun generateLayoutParams(attrs: AttributeSet?): LayoutParams {
        return FlexLayoutParams(context, attrs)
    }

    override fun generateDefaultLayoutParams(): LayoutParams {
        return FlexLayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
    }

    override fun generateLayoutParams(p: LayoutParams?): LayoutParams {
        return when (p) {
            is FlexLayoutParams -> FlexLayoutParams(p)
            is MarginLayoutParams -> FlexLayoutParams(p)
            null -> generateDefaultLayoutParams()
            else -> FlexLayoutParams(p)
        }
    }

    override fun checkLayoutParams(p: LayoutParams?): Boolean {
        return p is FlexLayoutParams
    }

    class FlexLayoutParams : MarginLayoutParams {
        constructor(c: Context, attrs: AttributeSet?) : super(c, attrs)
        constructor(width: Int, height: Int) : super(width, height)
        constructor(source: MarginLayoutParams) : super(source)
        constructor(source: LayoutParams) : super(source)
        constructor(source: FlexLayoutParams) : super(source)
    }
}
