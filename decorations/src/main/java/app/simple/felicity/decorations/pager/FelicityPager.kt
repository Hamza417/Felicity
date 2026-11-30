package app.simple.felicity.decorations.pager

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.Choreographer
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.ImageView
import androidx.core.content.withStyledAttributes
import app.simple.felicity.decoration.R
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * A raw horizontal pager [ViewGroup] that is intentionally free of any image-loading
 * or Glide dependency. It is a pure scroll / layout / touch engine:
 *
 * - Pages are arbitrary [View]s produced and recycled entirely by [PageAdapter].
 * - Positions are driven by `translationX` on each child view.
 * - All drag, fling, snap, and auto-slide logic lives here.
 *
 * To display images, use an [ImagePageAdapter] (a ready-made subclass that accepts an
 * `ImageBitmapProvider` + `ImageBitmapCanceller` pair), or write your own [PageAdapter].
 *
 * **Modes:** Use [pagerMode] to switch between:
 *  - [PagerMode.NORMAL] — the original behavior; each page fills the full pager size.
 *  - [PagerMode.CAROUSEL] — a square card is centered in the view; neighboring pages peek
 *    in from both sides with a gap controlled by [carouselPageSpacingPx]. The natural
 *    `clipChildren` clipping creates the peek effect automatically.
 *
 * **Direction:** Use [slideDirection] to choose the scroll axis:
 *  - [SlideDirection.HORIZONTAL] — pages slide left/right (default).
 *  - [SlideDirection.VERTICAL] — pages slide up/down; great for portrait stacks or feed-style
 *    layouts. In vertical mode the [OnVerticalDragListener] is not used (the vertical axis is
 *    already owned by paging). Secondary horizontal swipes are simply passed to the parent.
 *
 * **Infinite loop:** Set [infiniteScrollEnabled] to `true` when "repeat all" is on. Pages then
 * loop seamlessly in both directions — `… 8 → 9 → 10 → 0 → 1 …` — while listeners still
 * receive real adapter positions in `0..count-1`. When `false` (the default) the pager is
 * bounded at both ends.
 *
 * **Scroll model (NORMAL):** Page N is centred when `scrollPx == N * width` (horizontal) or
 * `scrollPx == N * height` (vertical).
 * **Scroll model (CAROUSEL):** Page N is centred when `scrollPx == N * (cardSize + spacing)`.
 *
 * **Drag:** `ACTION_MOVE` shifts `scrollPx` continuously; bounds-clamped to
 * `[0, (count-1) * pageStep]`.
 *
 * **Fling:** velocity → pages-to-advance (`vPagesPerSec × windowSec`, capped at 3).
 *
 * **Slow release:** advance if `|drag| > advanceThreshold (0.25) × pageStep`, else snap back.
 *
 * **Settlement:** [Choreographer] + `easeOutCubic`; start-time latched on the first vsync
 * frame to avoid uptime/vsync clock-source jitter.
 *
 * **Custom carousel animations:** Assign a [CarouselPageTransformer] to [carouselPageTransformer]
 * to inject scale, alpha, rotation, or elevation effects per card every frame.
 *
 * **[OnPageChangeListener]:** `DRAGGING → SETTLING → IDLE`; [OnPageChangeListener.onPageScrolled]
 * fires every frame; [OnPageChangeListener.onPageSelected] fires only after a settle completes
 * (or immediately for instant jumps). The `fromUser` overload distinguishes user swipes from
 * programmatic [setCurrentItem].
 *
 * **Auto-slide:** [startAutoSlide] / [stopAutoSlide].
 *
 * @author Hamza417
 */
class FelicityPager @JvmOverloads constructor(
        context: Context,
        attrs: AttributeSet? = null
) : ViewGroup(context, attrs), GestureDetector.OnGestureListener {

    /**
     * Base adapter for [FelicityPager]. Implement this directly for fully custom pages,
     * or use `ImagePageAdapter` for the common image-display use-case.
     */
    interface PageAdapter {
        /** Returns the total number of pages. */
        fun getCount(): Int

        /**
         * Returns a stable, unique id for [position].
         * Used to avoid re-binding a view that already shows the right content.
         * Defaults to [position] as [Long].
         */
        fun getItemId(position: Int): Long = position.toLong()

        /**
         * Creates a brand-new page view for [position].
         * **Do not** add it to any parent — [FelicityPager] will do that.
         */
        fun onCreateView(position: Int, parent: ViewGroup): View

        /**
         * Binds data for [position] into [view].
         * Called both when a view is freshly created and when a recycled view is re-used.
         */
        fun onBindView(position: Int, view: View)

        /**
         * Called just before [view] is removed from the window.
         * Release any async resources (cancel image loads, clear bitmaps, etc.).
         * The view is then placed in the recycle pool and may be re-bound later via [onBindView].
         */
        fun onRecycleView(position: Int, view: View)
    }

    /**
     * Listener for pager scroll events, page-selection changes, and scroll-state transitions.
     *
     * All methods have default no-op implementations so callers only need to override what
     * they care about. The [onPageSelected] overload with `fromUser` lets callers distinguish
     * between user-initiated swipes and programmatic [setCurrentItem] calls.
     */
    interface OnPageChangeListener {
        /** Called every frame while the pager is scrolling. */
        fun onPageScrolled(position: Int, positionOffset: Float, positionOffsetPixels: Int) {}

        /** Called when a new page becomes the selected page. */
        fun onPageSelected(position: Int) {}

        /**
         * Called when a new page becomes selected, with a flag indicating whether the
         * change was triggered by the user (swipe/fling) or programmatically.
         * Backward-compatible — defaults to a no-op.
         */
        fun onPageSelected(position: Int, fromUser: Boolean) {}

        /** Called when the scroll state changes between [SCROLL_STATE_IDLE],
         *  [SCROLL_STATE_DRAGGING], and [SCROLL_STATE_SETTLING]. */
        fun onPageScrollStateChanged(state: Int) {}
    }

    /**
     * Listener for vertical drag gestures that originate on this [FelicityPager].
     *
     * When the user's dominant swipe direction is vertical (i.e., the Y displacement
     * exceeds the X displacement and crosses the touch-slop threshold) the pager
     * delegates the gesture to this listener instead of consuming it for horizontal
     * page-flipping. Typical use-case: swipe-down-to-close on a full-screen player.
     */
    interface OnVerticalDragListener {
        /**
         * Called once when the vertical drag gesture is first recognized.
         */
        fun onVerticalDragBegin() {}

        /**
         * Called continuously while the user is dragging vertically.
         *
         * @param totalDeltaY Total vertical displacement in pixels since [onVerticalDragBegin].
         *                    Positive values indicate a downward swipe.
         */
        fun onVerticalDrag(totalDeltaY: Float, event: MotionEvent) {}

        /**
         * Called when the drag gesture ends (finger lifted or gesture canceled).
         *
         * @param totalDeltaY Total vertical displacement in pixels since [onVerticalDragBegin].
         * @param velocityY   Vertical fling velocity in pixels per second at the moment of release.
         */
        fun onVerticalDragEnd(totalDeltaY: Float, velocityY: Float, event: MotionEvent) {}
    }

    companion object {
        /** The pager is not being scrolled and no animation is running. */
        const val SCROLL_STATE_IDLE = 0

        /** The pager is currently being dragged by the user. */
        const val SCROLL_STATE_DRAGGING = 1

        /** The pager is animating toward a resting page position. */
        const val SCROLL_STATE_SETTLING = 2

        private const val REMOVAL_ZOOM_OUT_MS = 280L
        private const val REMOVAL_SLIDE_IN_MS = 520L
        private const val MAX_FRAME_DELTA_MS = 33L
        private const val RECYCLE_AFTER_DETACH_MS = 150L
    }

    /**
     * The set of [OnPageChangeListener]s currently registered on this pager.
     * Uses [CopyOnWriteArrayList] so listeners can be added/removed safely from callbacks.
     */
    private val pageChangeListeners = CopyOnWriteArrayList<OnPageChangeListener>()

    /** Registers [l] to receive page-scroll, page-selection, and state-change events. */
    fun addOnPageChangeListener(l: OnPageChangeListener) {
        pageChangeListeners.add(l)
    }

    /** Unregisters [l] so it no longer receives events. */
    fun removeOnPageChangeListener(l: OnPageChangeListener) {
        pageChangeListeners.remove(l)
    }

    /** Removes all registered [OnPageChangeListener]s at once. */
    fun clearOnPageChangeListeners() {
        pageChangeListeners.clear()
    }

    // == Fade =========

    /**
     * Whether the directional edge-fade effect is active. Default: false.
     *
     * When `true`, a [LinearGradient] mask is applied during [dispatchDraw] that grades
     * the rendered content from full alpha down to 0 % in the direction set by [fadeDirection],
     * starting at the normalized position set by [fadeStartFraction].
     */
    var fadeEnabled: Boolean = false
        set(v) {
            field = v
            updateFadeShader()
            invalidate()
        }

    /**
     * Normalized position in [0..1] along the [fadeDirection] axis at which the fade begins.
     *
     * - `0.0` — the gradient covers the entire view from the opaque edge to the transparent edge.
     * - `0.5` — the first half of the view (from the opaque edge) is fully visible; the second
     *           half fades from full alpha to 0 % (default).
     * - `1.0` — no visible fade; the entire view remains fully opaque.
     *
     * Values outside [0..1] are coerced to the nearest boundary.
     */
    var fadeStartFraction: Float = 0.5f
        set(v) {
            field = v.coerceIn(0f, 1f)
            updateFadeShader()
            invalidate()
        }

    /**
     * The direction the edge-fade gradient travels. Default: [FadeDirection.TOP_TO_BOTTOM].
     *
     * The "transparent" end is always the edge named by the chosen [FadeDirection] value.
     */
    var fadeDirection: FadeDirection = FadeDirection.TOP_TO_BOTTOM
        set(v) {
            field = v
            updateFadeShader()
            invalidate()
        }

    /**
     * Paint used exclusively for the edge-fade DST_IN mask in [dispatchDraw].
     * Its [Paint.shader] is rebuilt whenever relevant properties or the view size change.
     */
    private val fadePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    }

    /**
     * Number of discrete color stops used to approximate the cubic Bézier alpha curve.
     * Higher values produce a smoother gradient at the cost of a slightly larger shader object.
     */
    private val GRADIENT_STEPS = 16

    /**
     * Switches between the standard [PagerMode.NORMAL] mode (every page fills the full width)
     * and [PagerMode.CAROUSEL] mode (a square card is centered with neighbors peeking in
     * from the sides). Changing this at runtime cancels any running animation and re-anchors
     * the scroll position to keep the current page visible.
     */
    var pagerMode: PagerMode = PagerMode.NORMAL
        set(v) {
            if (field == v) return
            val leavingCarousel = field == PagerMode.CAROUSEL
            field = v
            // When leaving carousel mode, clean up any scale/alpha/rotation that a
            // transformer may have applied so pages look normal again.
            if (leavingCarousel) resetAllCardTransforms()
            reAnchorScrollToCurrentPage()
        }

    /**
     * Fixed size in pixels of each carousel card (both width and height, so it is a square).
     * When set to 0 (the default) the pager auto-computes the card size as
     * `min(pagerWidth, pagerHeight)` to guarantee a perfect square that fits the view.
     */
    var carouselCardSizePx: Int = 0
        set(v) {
            field = v.coerceAtLeast(0)
            if (pagerMode == PagerMode.CAROUSEL) reAnchorScrollToCurrentPage()
        }

    /**
     * Pixel gap between adjacent cards in carousel mode.
     * A sensible default of 16 dp is applied automatically after construction if you
     * never set this explicitly. Set to 0 to have cards touch edge to edge.
     */
    var carouselPageSpacingPx: Float = 0f
        set(v) {
            field = v.coerceAtLeast(0f)
            if (pagerMode == PagerMode.CAROUSEL) reAnchorScrollToCurrentPage()
        }

    /**
     * How many pixels of the neighboring card are visible on each side of the pager in
     * carousel mode. This "peek" margin is subtracted from both sides of the pager width
     * when auto-sizing the square card, so you always see a sliver of the left and right
     * neighbors even before a swipe begins.
     *
     * A sensible default of 48 dp is applied automatically after construction. Set to 0
     * to have the card fill as much space as the pager height allows.
     *
     * This only has an effect when [carouselCardSizePx] is 0 (auto-size mode).
     */
    var carouselPeekPx: Float = 0f
        set(v) {
            field = v.coerceAtLeast(0f)
            if (pagerMode == PagerMode.CAROUSEL) reAnchorScrollToCurrentPage()
        }

    /**
     * How many dp to shrink side cards relative to the center card in carousel mode.
     * The center card always stays at full size (scale 1.0). As a card moves toward
     * position ±1 (one full step from center), its scale is gradually reduced so that
     * at exactly ±1 the card is `(cardSizePx − carouselSideScaleDp × density) / cardSizePx`
     * in both width and height.
     *
     * A value of 0 (the default) disables the built-in scaling entirely, so only a
     * [carouselPageTransformer] (if set) governs size changes.
     *
     * Good starting values are 24 dp (subtle) through 64 dp (prominent). The actual
     * pixel reduction is clamped so the side-card scale never drops below 10 %.
     */
    var carouselSideScaleDp: Float = 0f
        set(v) {
            field = v.coerceAtLeast(0f)
            if (pagerMode == PagerMode.CAROUSEL && width > 0) applyTranslations()
        }

    /**
     * Which axis the pager scrolls along. Switching this at runtime cancels any running
     * animation, clears the current scroll position, and forces a full re-layout so every
     * page lands on the correct axis right away.
     *
     * [SlideDirection.HORIZONTAL] is the default left-right swipe behavior.
     * [SlideDirection.VERTICAL] turns the pager into a top-to-bottom stack.
     */
    var slideDirection: SlideDirection = SlideDirection.HORIZONTAL
        set(v) {
            if (field == v) return
            field = v
            reAnchorScrollToCurrentPage()
        }

    /**
     * Whether the pager loops infinitely in both directions.
     *
     * When `true` (and the adapter has more than one page) the pages behave like a
     * circular tape: swiping past the last page continues to page 0 and swiping backward
     * from page 0 continues to the last page — `… 8 → 9 → 10 → 0 → 1 …`. Listeners still
     * receive real adapter positions in `0..count-1`.
     *
     * When `false` (the default) the pager is bounded at both ends, exactly as before.
     *
     * Toggling this at runtime cancels any running animation, recycles the active pages,
     * and re-anchors the scroll position to the currently selected page.
     *
     * Set this to `true` when "repeat all" mode is on, `false` otherwise.
     */
    var infiniteScrollEnabled: Boolean = false
        set(v) {
            if (field == v) return
            field = v
            cancelAnimation()
            cancelWrapAnimation()
            if (width > 0) {
                recycleAllPages()
                scrollPx = currentPage.coerceAtLeast(0) * pageStepPx()
                ensurePages()
                applyTranslations()
                dispatchScrolled()
            }
        }

    /**
     * Cancels any running animation and re-anchors [scrollPx] so the currently selected
     * page stays centred. Used by the geometry/mode setters. In infinite mode the active
     * pages are recycled first so their virtual keys are re-issued around the new anchor.
     */
    private fun reAnchorScrollToCurrentPage() {
        cancelAnimation()
        if (width <= 0) return
        if (canInfiniteScroll()) recycleAllPages()
        scrollPx = currentPage.coerceAtLeast(0) * pageStepPx()
        requestLayout()
    }

    /**
     * Whether the left and right neighbor cards are visible in carousel mode.
     * `true` by default — neighbor cards peek in from both sides. Set to `false`
     * to show only the center card (useful for a spotlight / focus style).
     *
     * You can also toggle this at any time via [setCarouselSidePagesVisible].
     */
    var carouselShowSidePages: Boolean = true
        set(v) {
            field = v
            // Guard: width is 0 during construction, which means activePages hasn't been
            // initialized yet. Skip the update here; applyTranslations handles it after layout.
            if (pagerMode == PagerMode.CAROUSEL && width > 0) updateSidePageVisibility()
        }

    /**
     * An optional callback that receives a normalized position value for each visible
     * card every frame while in carousel mode. Assign a [CarouselPageTransformer] here
     * to inject your own scale, alpha, elevation, or rotation animations.
     *
     * The transformer is called after [android.view.View.translationX] has already been
     * set, so you only need to modify additional properties — not the horizontal position.
     *
     * Set to `null` to remove any transformer and let cards render without extra effects.
     */
    var carouselPageTransformer: CarouselPageTransformer? = null
        set(v) {
            field = v
            if (pagerMode == PagerMode.CAROUSEL && width > 0) applyTranslations()
        }

    init {
        if (attrs != null) {
            context.withStyledAttributes(attrs, R.styleable.FelicityPager, 0, 0) {
                fadeEnabled = getBoolean(R.styleable.FelicityPager_fadeEnabled, false)
                fadeStartFraction = getFloat(R.styleable.FelicityPager_fadeStartFraction, 0.5f)
                fadeDirection = FadeDirection.fromInt(
                        getInt(R.styleable.FelicityPager_fadeDirection, 0)
                )
                pagerMode = PagerMode.fromInt(getInt(R.styleable.FelicityPager_pagerMode, 0))
                if (hasValue(R.styleable.FelicityPager_carouselPageSpacing)) {
                    carouselPageSpacingPx = getDimension(R.styleable.FelicityPager_carouselPageSpacing, 0f)
                }
                if (hasValue(R.styleable.FelicityPager_carouselPeekMargin)) {
                    carouselPeekPx = getDimension(R.styleable.FelicityPager_carouselPeekMargin, 0f)
                }
                carouselCardSizePx = getDimensionPixelSize(R.styleable.FelicityPager_carouselCardSize, 0)
                carouselShowSidePages = getBoolean(R.styleable.FelicityPager_carouselShowSidePages, true)
                if (hasValue(R.styleable.FelicityPager_carouselSideScaleDp)) {
                    // Convert the raw dimension back to dp so the math in applyCarouselTransform
                    // stays in density-independent units regardless of screen density.
                    val rawPx = getDimension(R.styleable.FelicityPager_carouselSideScaleDp, 0f)
                    carouselSideScaleDp = rawPx / resources.displayMetrics.density
                }
                slideDirection = SlideDirection.fromInt(
                        getInt(R.styleable.FelicityPager_slideDirection, 0)
                )
            }
        }
        // Fall back to 16 dp spacing if none was given via XML.
        if (carouselPageSpacingPx == 0f) {
            carouselPageSpacingPx = 16f * resources.displayMetrics.density
        }
        // Fall back to 48 dp peek margin if none was given via XML.
        if (carouselPeekPx == 0f) {
            carouselPeekPx = 48f * resources.displayMetrics.density
        }
    }

    /**
     * The currently attached [PageAdapter], or `null` if none has been set.
     * Changing this value resets scroll position, cancels any running animation,
     * and recycles all active page views.
     */
    private var adapter: PageAdapter? = null

    /**
     * Attaches [adapter] to this pager, resetting scroll state and reloading all pages.
     * If the view has not yet been laid out (width == 0), the initial page load is deferred
     * until the first layout pass completes.
     */
    fun setAdapter(adapter: PageAdapter?) {
        // Clear the recycle pool so stale views from a previous adapter are not reused.
        recyclePool.clear()
        this.adapter = adapter
        cancelAnimation()
        scrollPx = 0f
        currentPage = -1   // reset so dispatchPageSelected(0) always fires
        recycleAllPages()
        if (width > 0) {
            ensurePages()
            applyTranslations()
            dispatchScrolled()
            dispatchPageSelected(0, fromUser = false)
            dispatchStateChanged(SCROLL_STATE_IDLE)
        } else {
            // Width is 0 — the view has not been laid out yet.
            // Defer the initial page load until the first layout pass completes.
            post {
                if (this.adapter === adapter && width > 0 && isAttachedToWindow && isActivityAlive()) {
                    ensurePages()
                    applyTranslations()
                    dispatchScrolled()
                    dispatchPageSelected(0, fromUser = false)
                    dispatchStateChanged(SCROLL_STATE_IDLE)
                }
            }
        }
    }

    /**
     * Notifies the pager that the underlying data set has changed.
     * All active pages are recycled and reloaded. If the current scroll position
     * is now beyond the new end of the list, it is clamped to the last valid page.
     */
    fun notifyDataSetChanged() {
        cancelAnimation()
        recycleAllPages()
        if (canInfiniteScroll()) {
            // Re-anchor to the current real page; virtual keys are re-issued around it.
            currentPage = currentPage.coerceIn(0, maxLastPage())
            scrollPx = currentPage * pageStepPx()
        } else if (scrollPx > maxScrollPx()) {
            scrollPx = maxScrollPx()
        }
        if (width > 0) {
            ensurePages()
            applyTranslations()
        }
        dispatchScrolled()
    }

    /**
     * Duration in milliseconds used for programmatic smooth-scrolls triggered by
     * [setCurrentItem]. Values below 0 are clamped to 0 (instant jump).
     */
    var animationDurationMs: Long = 620L
        set(v) {
            field = v.coerceAtLeast(0L)
        }

    /**
     * Fraction of the page width that a drag must exceed in order to advance to the next
     * page on a slow (sub-fling) release. Default is 0.25 (25 % of page width).
     */
    private val advanceThreshold = 0.25f

    /** Minimum velocity (px/s, scaled for the display) required to trigger a fling. */
    private val minFlingVelocity =
        ViewConfiguration.get(context).scaledMinimumFlingVelocity * 1.35f

    /**
     * Number of pages to keep loaded on each side of the currently visible page.
     * A value of 1 loads the immediate neighbors; 2 loads two pages on each side, etc.
     */
    private val pageRadius = 2

    /**
     * Active pages currently attached to this [ViewGroup], keyed by adapter position.
     * Only pages within [pageRadius] of the current scroll position are kept here;
     * all others are recycled into [recyclePool].
     */
    private val activePages = HashMap<Int, View>()

    /**
     * A pool of detached views available for re-use. Views are placed here by [recyclePage]
     * and retrieved by [obtainView], avoiding repeated inflation for the same view type.
     */
    private val recyclePool = ArrayDeque<View>(8)

    /**
     * Returns a view for [position], either by rebinding a pooled view or by creating
     * a fresh one via [PageAdapter.onCreateView].
     */
    private fun obtainView(position: Int): View {
        val ad = adapter!!
        return recyclePool.removeLastOrNull()?.also { ad.onBindView(position, it) }
            ?: ad.onCreateView(position, this).also { ad.onBindView(position, it) }
    }

    /**
     * Recycles the active page at [position]: calls [PageAdapter.onRecycleView], moves the
     * view to [recyclePool], and removes it from this [ViewGroup].
     */
    private fun recyclePage(position: Int) {
        val v = activePages.remove(position) ?: return
        // In infinite mode [position] is a virtual index — report the real adapter position.
        val count = pageCount()
        val realPos = if (infiniteScrollEnabled && count > 1) floorMod(position, count) else position
        adapter?.onRecycleView(realPos, v)
        recyclePool.addLast(v)
        removeView(v)
    }

    /** Recycles every currently active page. */
    private fun recycleAllPages() {
        activePages.keys.toList().forEach { recyclePage(it) }
    }

    /**
     * Loads and attaches the page at real adapter [position], keyed by [key] in
     * [activePages]. In normal mode [key] equals [position]; in infinite mode [key] is the
     * virtual page index whose content is `floorMod(position, count)` — this allows the
     * same adapter position to be instantiated more than once (e.g. page 0 peeking in from
     * the right while the last page is centred).
     *
     * The view is immediately positioned via [applyTranslationTo] using the current
     * [width] so it lands in the correct place even before the next layout pass.
     *
     * Bails out immediately if the host activity is no longer alive to prevent stale
     * image-loader requests (e.g. Glide) from being issued against a destroyed context.
     */
    private fun loadPage(key: Int, position: Int) {
        // Guard against Glide / image-loader crashes when the activity has been destroyed
        // or is finishing. This can happen when a Choreographer frame fires during teardown.
        if (adapter == null || !isActivityAlive()) return
        if (activePages.containsKey(key)) return
        val v = obtainView(position)
        activePages[key] = v
        addView(v)
        // Measure and lay out the new child immediately so translation is meaningful.
        if (width > 0 && height > 0) {
            val cardSize = if (pagerMode == PagerMode.CAROUSEL) resolvedCarouselCardSize() else 0
            val cardW = if (pagerMode == PagerMode.CAROUSEL) cardSize else width
            val cardH = if (pagerMode == PagerMode.CAROUSEL) cardSize else height
            val leftOffset = if (pagerMode == PagerMode.CAROUSEL && slideDirection == SlideDirection.VERTICAL) (width - cardW) / 2 else 0
            val topOffset = if (pagerMode == PagerMode.CAROUSEL && slideDirection == SlideDirection.HORIZONTAL) (height - cardH) / 2 else 0
            v.measure(MeasureSpec.makeMeasureSpec(cardW, MeasureSpec.EXACTLY),
                      MeasureSpec.makeMeasureSpec(cardH, MeasureSpec.EXACTLY))
            v.layout(leftOffset, topOffset, leftOffset + cardW, topOffset + cardH)
        }
        applyTranslationTo(v, key)
    }

    /**
     * Ensures that all pages within `[center - pageRadius, center + pageRadius]` are loaded
     * and that any pages outside that window are recycled.
     *
     * The center is the page index closest to the current [scrollPx] (see [scrollPageIndex]).
     */
    private fun ensurePages() {
        val count = adapter?.getCount() ?: return
        if (count == 0) return
        if (canInfiniteScroll()) {
            ensurePagesInfinite(count)
            return
        }
        // Use the resolved current page rather than scrollPageIndex() when width is not
        // yet available, but guard against the sentinel value -1 used during adapter reset.
        val center = if (width > 0) scrollPageIndex() else currentPage.coerceAtLeast(0)
        val lo = max(0, center - pageRadius)
        val hi = minOf(count - 1, center + pageRadius)
        for (i in lo..hi) loadPage(i, i)
        activePages.keys.filter { it !in lo..hi }.forEach { recyclePage(it) }
    }

    /**
     * Infinite-mode variant of [ensurePages]: loads every virtual index within
     * [pageRadius] of the current scroll center. Each virtual index is mapped onto a
     * real adapter position with [floorMod]; two virtual indices may therefore show the
     * same page (e.g. page 0 peeking in from the right while page `count - 1` is centred).
     */
    private fun ensurePagesInfinite(count: Int) {
        // Use the resolved current page rather than scrollVirtualCenter() when width is not
        // yet available, but guard against the sentinel value -1 used during adapter reset.
        val center = if (width > 0) scrollVirtualCenter() else currentPage.coerceAtLeast(0)
        val lo = center - pageRadius
        val hi = center + pageRadius
        for (v in lo..hi) loadPage(v, floorMod(v, count))
        activePages.keys.filter { it !in lo..hi }.forEach { recyclePage(it) }
    }

    /**
     * Continuous horizontal scroll position in pixels.
     * Page N is centred when `scrollPx == N * width`.
     */
    private var scrollPx = 0f

    /** The adapter position of the page most recently reported as selected. */
    private var currentPage = 0

    /** Current scroll state: one of [SCROLL_STATE_IDLE], [SCROLL_STATE_DRAGGING], [SCROLL_STATE_SETTLING]. */
    private var scrollState = SCROLL_STATE_IDLE

    /**
     * The current scroll state exposed as a read-only property.
     * Useful for callers that need to know whether the user is actively dragging
     * before pushing a programmatic position update.
     *
     * @see SCROLL_STATE_IDLE
     * @see SCROLL_STATE_DRAGGING
     * @see SCROLL_STATE_SETTLING
     * @author Hamza417
     */
    val currentScrollState: Int get() = scrollState

    private fun pageCount() = adapter?.getCount() ?: 0
    private fun maxLastPage() = (pageCount() - 1).coerceAtLeast(0)
    private fun maxScrollPx() = maxLastPage() * pageStepPx()

    /**
     * Returns the number of pixels to advance in order to move exactly one page forward.
     * In [PagerMode.CAROUSEL] this is the card size plus the spacing gap — same for both
     * directions since the card is always square. In [PagerMode.NORMAL] it is the full
     * pager width (horizontal) or the full pager height (vertical).
     */
    private fun pageStepPx(): Float = when {
        pagerMode == PagerMode.CAROUSEL -> carouselStepPx()
        slideDirection == SlideDirection.VERTICAL -> height.toFloat()
        else -> width.toFloat()
    }

    /** The total pixel distance between the leading edges of two adjacent carousel cards. */
    private fun carouselStepPx(): Float =
        resolvedCarouselCardSize().toFloat() + carouselPageSpacingPx

    /**
     * Resolves the pixel size for carousel cards. The card is always square, so this single
     * value is used for both width and height.
     *
     * When [carouselCardSizePx] is 0 (the default), the card is auto-sized: in horizontal
     * mode it subtracts [carouselPeekPx] from both sides of the pager width, then caps at
     * the pager height to stay square. In vertical mode the same logic applies along the
     * vertical axis — peek is subtracted from the top and bottom, then capped at the pager
     * width. You can pass explicit parent dimensions when calling from [onMeasure] before
     * the layout pass has finished.
     */
    private fun resolvedCarouselCardSize(parentWidth: Int = width, parentHeight: Int = height): Int {
        if (carouselCardSizePx > 0) return carouselCardSizePx
        val peekEachSide = carouselPeekPx.toInt().coerceAtLeast(0)
        return if (slideDirection == SlideDirection.HORIZONTAL) {
            // Shrink the card so neighbors peek from the left and right.
            val maxWidthAfterPeek = (parentWidth - 2 * peekEachSide).coerceAtLeast(1)
            minOf(maxWidthAfterPeek, parentHeight).coerceAtLeast(1)
        } else {
            // Shrink the card so neighbors peek from the top and bottom.
            val maxHeightAfterPeek = (parentHeight - 2 * peekEachSide).coerceAtLeast(1)
            minOf(maxHeightAfterPeek, parentWidth).coerceAtLeast(1)
        }
    }

    /**
     * How far to offset the leading edge of each page from the pager's leading edge so that
     * the center card appears centered along the scroll axis. Returns 0 in [PagerMode.NORMAL]
     * so the same [applyTranslationTo] formula works for both modes without branching.
     *
     * In horizontal carousel mode this is a horizontal (left-edge) offset.
     * In vertical carousel mode this is a vertical (top-edge) offset.
     */
    private fun carouselInsetPx(): Float {
        if (pagerMode != PagerMode.CAROUSEL) return 0f
        val cardSize = resolvedCarouselCardSize()
        return if (slideDirection == SlideDirection.HORIZONTAL) (width - cardSize) / 2f
        else (height - cardSize) / 2f
    }

    /**
     * Returns the integer page index closest to the current [scrollPx].
     * Falls back to [currentPage] when the view width is not yet known.
     */
    private fun scrollPageIndex(): Int {
        val step = pageStepPx().takeIf { it > 0f } ?: return currentPage.coerceAtLeast(0)
        return (scrollPx / step).roundToInt().coerceIn(0, maxLastPage())
    }

    /**
     * The virtual page index closest to the current [scrollPx].
     * Unlike [scrollPageIndex] this is **not** clamped to the adapter range: in infinite
     * mode it can be any integer, which is what makes the loop seamless in both directions.
     */
    private fun scrollVirtualCenter(): Int {
        val step = pageStepPx().takeIf { it > 0f } ?: return currentPage.coerceAtLeast(0)
        return (scrollPx / step).roundToInt()
    }

    /** Whether the loop-around behavior is currently active (flag on and more than one page). */
    private fun canInfiniteScroll() = infiniteScrollEnabled && pageCount() > 1

    /**
     * Returns the non-negative remainder of [a] modulo [b].
     * Kotlin's `%` keeps the sign of the dividend, which is awkward when mapping negative
     * virtual page indices back onto real adapter positions.
     */
    private fun floorMod(a: Int, b: Int): Int {
        val r = a % b
        return if (r < 0) r + b else r
    }

    /**
     * The virtual page index for adapter position [real] that lies closest to
     * [centerVirtual], so programmatic jumps always take the shortest path around the loop.
     */
    private fun nearestVirtualIndex(real: Int, centerVirtual: Int, count: Int): Int {
        val delta = floorMod(real - centerVirtual, count)
        val shortest = if (delta <= count / 2) delta else delta - count
        return centerVirtual + shortest
    }

    /** Returns the adapter position of the currently selected page. */
    fun getCurrentItem(): Int = currentPage

    /**
     * Programmatically scrolls to [item].
     *
     * If [smoothScroll] is `false` (the default) the jump is instant; if `true` the pager
     * animates using [animationDurationMs]. If the view has not been laid out yet the call
     * is deferred until after the first layout pass.
     */
    fun setCurrentItem(item: Int, smoothScroll: Boolean = false) {
        if (width == 0) {
            // Defer until after layout, but only execute if the view is still attached
            // and the host activity is alive to avoid triggering loads post-destruction.
            post { if (isAttachedToWindow && isActivityAlive()) setCurrentItem(item, smoothScroll) }
            return
        }
        if (canInfiniteScroll()) {
            // Infinite mode: jump to the virtual instance of [item] nearest to the current
            // scroll center so the animation takes the shortest path around the loop.
            setCurrentItemInfinite(floorMod(item, pageCount()), smoothScroll)
            return
        }
        val bounded = item.coerceIn(0, maxLastPage())
        if (!smoothScroll) {
            cancelAnimation()
            scrollPx = bounded * pageStepPx()
            applyTranslations()
            ensurePages()
            dispatchScrolled()
            dispatchPageSelected(bounded, fromUser = false)
            dispatchStateChanged(SCROLL_STATE_IDLE)
        } else {
            smoothScrollTo(bounded * pageStepPx(), durationOverrideMs = null, fromUser = false)
        }
    }

    /**
     * Scrolls to the virtual instance of real page [realTarget] nearest to the current
     * scroll center. Used by [setCurrentItem] and auto-slide in infinite mode so a jump
     * from page 0 to the last page wraps backward instead of scrolling across the list.
     */
    private fun setCurrentItemInfinite(realTarget: Int, smoothScroll: Boolean) {
        val count = pageCount()
        if (count <= 1) return
        val target = nearestVirtualIndex(realTarget, scrollVirtualCenter(), count)
        if (!smoothScroll) {
            cancelAnimation()
            scrollPx = target * pageStepPx()
            applyTranslations()
            ensurePages()
            dispatchScrolled()
            dispatchPageSelected(realTarget, fromUser = false)
            dispatchStateChanged(SCROLL_STATE_IDLE)
        } else {
            smoothScrollTo(target * pageStepPx(), durationOverrideMs = null, fromUser = false)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        // Carousel cards are always square. Normal-mode pages fill the entire pager.
        val cardSize = if (pagerMode == PagerMode.CAROUSEL) {
            resolvedCarouselCardSize(measuredWidth, measuredHeight)
        } else 0
        val cardW = if (pagerMode == PagerMode.CAROUSEL) cardSize else measuredWidth
        val cardH = if (pagerMode == PagerMode.CAROUSEL) cardSize else measuredHeight
        val cw = MeasureSpec.makeMeasureSpec(cardW, MeasureSpec.EXACTLY)
        val ch = MeasureSpec.makeMeasureSpec(cardH, MeasureSpec.EXACTLY)
        for (i in 0 until childCount) getChildAt(i).measure(cw, ch)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l
        val h = b - t
        val cardSize = if (pagerMode == PagerMode.CAROUSEL) resolvedCarouselCardSize(w, h) else 0
        val cardW = if (pagerMode == PagerMode.CAROUSEL) cardSize else w
        val cardH = if (pagerMode == PagerMode.CAROUSEL) cardSize else h

        // Center the square card along the axis perpendicular to scrolling:
        // horizontal mode → center vertically; vertical mode → center horizontally.
        val leftOffset = if (pagerMode == PagerMode.CAROUSEL && slideDirection == SlideDirection.VERTICAL) (w - cardW) / 2 else 0
        val topOffset = if (pagerMode == PagerMode.CAROUSEL && slideDirection == SlideDirection.HORIZONTAL) (h - cardH) / 2 else 0

        for (i in 0 until childCount) {
            getChildAt(i).layout(leftOffset, topOffset, leftOffset + cardW, topOffset + cardH)
        }
        if (w > 0) {
            if (changed) {
                // Re-anchor scroll so the current page stays centred after a size change.
                // In infinite mode the active pages must be recycled first so their virtual
                // keys are re-issued around the new anchor.
                if (canInfiniteScroll()) recycleAllPages()
                scrollPx = currentPage.coerceAtLeast(0) * pageStepPx()
            }
            ensurePages()
            applyTranslations()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateFadeShader()
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (!fadeEnabled || fadePaint.shader == null) {
            super.dispatchDraw(canvas)
            return
        }
        val saveCount = canvas.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), null)
        super.dispatchDraw(canvas)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fadePaint)
        canvas.restoreToCount(saveCount)
    }

    /**
     * Recomputes the translation on every active page based on the current [scrollPx].
     * Uses [View.translationX] in horizontal mode and [View.translationY] in vertical mode.
     * Also applies the [carouselPageTransformer] (if any) and updates side-page visibility.
     */
    private fun applyTranslations() {
        val w = width.takeIf { it > 0 } ?: return
        for ((pos, view) in activePages) {
            applyTranslationTo(view, pos, w)
            if (pagerMode == PagerMode.CAROUSEL && pos != WRAP_PAGE_KEY) {
                applyCarouselTransform(view)
            }
        }
        if (pagerMode == PagerMode.CAROUSEL) updateSidePageVisibility()
    }

    /**
     * Positions [view] so that page [position] lands at the correct spot for the current
     * scroll position. In horizontal mode this sets [View.translationX]; in vertical mode
     * it sets [View.translationY] and zeroes out the other axis so switching directions
     * never leaves a stale offset behind. The same formula covers both [PagerMode.NORMAL]
     * and [PagerMode.CAROUSEL]: in normal mode [carouselInsetPx] is 0 and [pageStepPx]
     * equals the pager dimension, so the math is identical to the original single-axis behavior.
     */
    private fun applyTranslationTo(view: View, position: Int, w: Int = width) {
        if (w <= 0) return
        val shift = if (position >= removalShiftFromKey) removalShiftPx else 0f
        val offset = position * pageStepPx() - scrollPx + carouselInsetPx() + shift
        if (slideDirection == SlideDirection.VERTICAL) {
            view.translationY = offset
            view.translationX = 0f
        } else {
            view.translationX = offset
            view.translationY = 0f
        }
    }

    /**
     * Feeds the [carouselPageTransformer] with a normalized position so callers can layer
     * their own scale/alpha/rotation animations on top of the pager's horizontal scrolling.
     * A position of 0 means the card is perfectly centered; ±1 means one full step away.
     *
     * Before handing off to the transformer this method:
     *   1. Resets scaleX, scaleY, alpha, and rotationY to their neutral values so a
     *      transformer that was removed mid-scroll never leaves stale visual artifacts.
     *   2. Applies the built-in [carouselSideScaleDp] shrink effect (if non-zero).
     * The external transformer runs last and can override anything set in step 2.
     */
    private fun applyCarouselTransform(view: View) {
        val step = carouselStepPx().takeIf { it > 0f } ?: return
        val inset = carouselInsetPx()
        // Read the translation along the scroll axis so the normalized position is always correct
        // regardless of whether we are scrolling horizontally or vertically.
        val axisTranslation = if (slideDirection == SlideDirection.VERTICAL) view.translationY else view.translationX
        val normalizedPos = (axisTranslation - inset) / step
        val absPos = abs(normalizedPos).coerceIn(0f, 1f)

        // Always start from a clean slate so removing a transformer never leaves
        // a card frozen at a non-default scale, alpha, or rotation.
        view.scaleX = 1f
        view.scaleY = 1f
        view.alpha = 1f
        view.rotationY = 0f

        // Built-in center-prominent scale: the card shrinks as it slides away from center.
        if (carouselSideScaleDp > 0f) {
            val cardSize = resolvedCarouselCardSize().toFloat().coerceAtLeast(1f)
            val reductionPx = carouselSideScaleDp * resources.displayMetrics.density
            val sideScale = ((cardSize - reductionPx) / cardSize).coerceIn(0.1f, 1f)
            val scale = 1f - (1f - sideScale) * absPos
            view.scaleX = scale
            view.scaleY = scale
        }

        // The custom transformer runs last so it can stack on top of, or fully
        // replace, whatever the built-in scale just set.
        carouselPageTransformer?.transformPage(view, normalizedPos)
    }

    /**
     * Resets the visual transform properties (scale, alpha, rotation) on every currently
     * active card back to their neutral defaults. This is used when leaving carousel mode
     * so pages look completely normal in the standard full-width layout.
     */
    private fun resetAllCardTransforms() {
        for ((_, view) in activePages) {
            view.scaleX = 1f
            view.scaleY = 1f
            view.alpha = 1f
            view.rotationY = 0f
        }
    }

    /**
     * Hides or shows the left and right neighbor cards depending on [carouselShowSidePages].
     * The card closest to the current scroll center is always kept visible regardless of the toggle.
     * This is called every frame from [applyTranslations] while in carousel mode.
     */
    private fun updateSidePageVisibility() {
        // activePages is initialized after the init block in source order, so this can
        // be called before the backing field is ready during construction. Bail out early;
        // applyTranslations will call us again once the view is properly laid out.
        if (width == 0) return
        // Compare against the virtual center so infinite-mode keys match correctly.
        val centerPage = scrollVirtualCenter()
        for ((pos, view) in activePages) {
            if (pos == WRAP_PAGE_KEY) continue
            view.visibility = if (carouselShowSidePages || pos == centerPage) {
                VISIBLE
            } else {
                INVISIBLE
            }
        }
    }

    /**
     * Fires [OnPageChangeListener.onPageScrolled] on all registered listeners with the
     * position, fractional offset, and pixel offset derived from [scrollPx].
     */
    private fun dispatchScrolled() {
        val step = pageStepPx().takeIf { it > 0f } ?: return
        val posF = scrollPx / step
        // Floor (not truncate) so negative virtual positions map to the correct page and
        // offset in infinite mode.
        val virtual = floor(posF.toDouble()).toInt()
        val offset = (posF - virtual).coerceIn(0f, 1f)
        val px = (offset * step).toInt()
        val pos = if (canInfiniteScroll()) floorMod(virtual, pageCount())
        else virtual.coerceIn(0, maxLastPage())
        pageChangeListeners.forEach {
            it.onPageScrolled(pos, offset, px)
        }
    }

    /**
     * Fires [OnPageChangeListener.onPageSelected] on all registered listeners if [position]
     * differs from [currentPage], then updates [currentPage].
     *
     * @param fromUser `true` when the page change was triggered by a user gesture.
     */
    private fun dispatchPageSelected(position: Int, fromUser: Boolean) {
        if (position != currentPage) {
            currentPage = position
            pageChangeListeners.forEach { l ->
                l.onPageSelected(position, fromUser)
                l.onPageSelected(position)
            }
        }
    }

    /**
     * Fires [OnPageChangeListener.onPageScrollStateChanged] on all registered listeners if
     * [newState] differs from the current [scrollState], then updates [scrollState].
     */
    private fun dispatchStateChanged(newState: Int) {
        if (scrollState != newState) {
            scrollState = newState
            pageChangeListeners.forEach {
                it.onPageScrollStateChanged(newState)
            }
        }
    }

    private val gestureDetector = GestureDetector(context, this)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    /** Whether the user is currently performing a drag gesture. */
    private var isBeingDragged = false

    /** X coordinate of the last processed [MotionEvent], updated every [MotionEvent.ACTION_MOVE]. */
    private var lastMotionX = 0f

    /** Y coordinate of the last processed [MotionEvent] — used as the delta baseline in vertical mode. */
    private var lastMotionY = 0f

    /**
     * X coordinate recorded at [MotionEvent.ACTION_DOWN]. Used to measure cumulative
     * displacement so that slow drags (whose per-event delta never exceeds the touch slop)
     * still register once the total travel crosses the threshold.
     */
    private var initialMotionX = 0f

    /** Value of [scrollPx] at the moment the current drag gesture started. */
    private var dragStartScrollPx = 0f
    private var velocityTracker: VelocityTracker? = null

    /**
     * Y coordinate recorded at [MotionEvent.ACTION_DOWN]. Used together with [initialMotionX]
     * to determine the dominant swipe direction before committing to a horizontal or vertical drag.
     */
    private var initialMotionY = 0f

    /** Whether the current touch sequence has been identified as a primarily vertical drag. */
    private var isVerticalDrag = false

    /**
     * The currently registered [OnVerticalDragListener], or `null` if none is set.
     * Assign via [setOnVerticalDragListener].
     */
    private var verticalDragListener: OnVerticalDragListener? = null

    /**
     * Registers [listener] to receive vertical drag callbacks whenever the user swipes
     * primarily downward (or upward) on this pager. Pass `null` to remove any existing listener.
     *
     * @param listener The [OnVerticalDragListener] to register, or `null` to unregister.
     */
    fun setOnVerticalDragListener(listener: OnVerticalDragListener?) {
        verticalDragListener = listener
    }

    /**
     * Toggles the visibility of the left and right neighbor cards in [PagerMode.CAROUSEL].
     *
     * When [visible] is `true` (the default) the cards on both sides peek in, creating the
     * classic carousel effect. When `false`, only the center card is shown — handy for a
     * focused/spotlight layout. This is a convenience wrapper around [carouselShowSidePages].
     *
     * Has no visual effect outside of carousel mode.
     *
     * @param visible `true` to show neighboring cards, `false` to hide them.
     */
    fun setCarouselSidePagesVisible(visible: Boolean) {
        carouselShowSidePages = visible
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (pendingRemoval != null) return true
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                initialMotionX = ev.x
                initialMotionY = ev.y
                lastMotionX = ev.x
                lastMotionY = ev.y
                isBeingDragged = false
                isVerticalDrag = false

                // Capture the scroll position and start velocity tracking here so that
                // finishDrag() computes the snap-to-page target correctly even when a
                // child view (e.g. an ImageView with a click listener) consumes this
                // ACTION_DOWN, causing onTouchEvent(DOWN) to never be called.
                // Without this, dragStartScrollPx remains stale from the previous touch
                // session and the snap logic picks the wrong destination page.
                dragStartScrollPx = scrollPx
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }

                // Lock parent intercept right away so an ancestor cannot steal the gesture
                // before the dominant direction is confirmed. The lock is released below if
                // the cross-axis is stronger.
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(ev)
                val dx = abs(ev.x - initialMotionX)
                val dy = abs(ev.y - initialMotionY)

                if (slideDirection == SlideDirection.VERTICAL) {
                    // Vertical paging mode: a horizontal cross-swipe should pass through to
                    // an ancestor (e.g., a horizontal ViewPager). A vertical swipe is ours.
                    if (dx > touchSlop * 0.6f && dx > dy) {
                        parent?.requestDisallowInterceptTouchEvent(false)
                        return false
                    }
                    if (dy > touchSlop * 0.6f && dy > dx) return true
                } else {
                    // Horizontal paging mode (default): a vertical cross-swipe should pass
                    // through to ancestors such as a swipe-to-close handler or RecyclerView.
                    if (dy > touchSlop * 0.6f && dy > dx) {
                        parent?.requestDisallowInterceptTouchEvent(false)
                        return verticalDragListener != null
                    }
                    if (dx > touchSlop * 0.6f && dx > dy) return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                // If the child handled the full touch sequence (pager never intercepted),
                // clean up the velocity tracker that was allocated in ACTION_DOWN above.
                velocityTracker?.recycle()
                velocityTracker = null
                isBeingDragged = false
                isVerticalDrag = false
            }
        }
        return false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // Swallow touches while the removed page is still zooming out.
        if (pendingRemoval != null) return true
        // When the user is already doing a vertical drag to close the panel, we don't want
        // the gesture detector to secretly build up fling velocity on the horizontal axis.
        // If we let it run, it fires onFling() on finger-up and flips the page at the same
        // time the panel is sliding away — which is exactly the skip-song bug.
        if (!isVerticalDrag) {
            gestureDetector.onTouchEvent(event)
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelAnimation()
                initialMotionX = event.x
                initialMotionY = event.y
                lastMotionX = event.x
                lastMotionY = event.y
                dragStartScrollPx = scrollPx
                isVerticalDrag = false
                // onInterceptTouchEvent(DOWN) may have already allocated the tracker for
                // the same event; recycle it and start fresh so each drag session has a
                // clean baseline (adding the same DOWN event once is sufficient).
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().apply { addMovement(event) }
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(event)

                if (slideDirection == SlideDirection.VERTICAL) {
                    // In vertical paging mode, vertical swipes page through content.
                    // Horizontal swipes (cross-axis) are passed up to the parent unchanged.
                    val dy = event.y - lastMotionY
                    val totalDy = abs(event.y - initialMotionY)
                    val totalDx = abs(event.x - initialMotionX)

                    if (!isBeingDragged && !isVerticalDrag) {
                        when {
                            // Horizontal cross-swipe — let the parent handle it.
                            totalDx > touchSlop * 0.6f && totalDx > totalDy -> {
                                // Reuse isVerticalDrag as a "cross-axis, ignore" flag so we
                                // don't flip back to paging mid-gesture.
                                isVerticalDrag = true
                                parent?.requestDisallowInterceptTouchEvent(false)
                            }
                            // Vertical swipe — take ownership and start paging.
                            totalDy > touchSlop * 0.6f -> {
                                isBeingDragged = true
                                dispatchStateChanged(SCROLL_STATE_DRAGGING)
                                parent?.requestDisallowInterceptTouchEvent(true)
                                performDrag(-dy)
                            }
                        }
                    } else if (isVerticalDrag) {
                        // Cross-axis gesture in progress — keep passing to parent.
                        parent?.requestDisallowInterceptTouchEvent(false)
                    } else if (isBeingDragged) {
                        performDrag(-dy)
                    }
                    lastMotionY = event.y
                } else {
                    // Horizontal paging mode — original behavior.
                    val dx = event.x - lastMotionX
                    val totalDx = abs(event.x - initialMotionX)
                    val totalDy = event.y - initialMotionY // signed: positive = downward

                    if (!isBeingDragged && !isVerticalDrag) {
                        when {
                            // Primarily vertical — delegate to the vertical drag listener.
                            abs(totalDy) > touchSlop * 0.6f && abs(totalDy) > totalDx -> {
                                isVerticalDrag = true
                                // Allow ancestors to intercept this gesture sequence.
                                parent?.requestDisallowInterceptTouchEvent(false)
                                verticalDragListener?.onVerticalDragBegin()
                                verticalDragListener?.onVerticalDrag(totalDy, event)
                            }
                            // Primarily horizontal — commit to paging and lock the event.
                            totalDx > touchSlop * 0.6f -> {
                                isBeingDragged = true
                                dispatchStateChanged(SCROLL_STATE_DRAGGING)
                                parent?.requestDisallowInterceptTouchEvent(true)
                                performDrag(-dx)
                            }
                        }
                    } else if (isVerticalDrag) {
                        // Keep notifying while the finger is still moving vertically.
                        verticalDragListener?.onVerticalDrag(totalDy, event)
                        parent?.requestDisallowInterceptTouchEvent(false)
                    } else if (isBeingDragged) {
                        performDrag(-dx)
                    }
                    lastMotionX = event.x
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                velocityTracker?.addMovement(event)
                velocityTracker?.computeCurrentVelocity(1000)
                val vx = velocityTracker?.xVelocity ?: 0f
                val vy = velocityTracker?.yVelocity ?: 0f
                val totalDy = event.y - initialMotionY

                if (slideDirection == SlideDirection.VERTICAL) {
                    if (isBeingDragged) {
                        // Use Y velocity for vertical paging snap / fling decision.
                        finishDrag(vy)
                    } else if (event.actionMasked == MotionEvent.ACTION_UP && !isVerticalDrag) {
                        performClick()
                    }
                } else {
                    if (isVerticalDrag) {
                        verticalDragListener?.onVerticalDragEnd(totalDy, vy, event)
                    } else if (isBeingDragged) {
                        finishDrag(vx)
                    } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                        performClick()
                    }
                }
                velocityTracker?.recycle()
                velocityTracker = null
                isBeingDragged = false
                isVerticalDrag = false
            }
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    /**
     * Translates [scrollPx] by [deltaPixels] (positive = scroll right / forward),
     * then repaints all active pages and notifies listeners.
     */
    private fun performDrag(deltaPixels: Float) {
        // In infinite mode the scroll position is unbounded; otherwise clamp to the ends.
        scrollPx = if (canInfiniteScroll()) {
            scrollPx + deltaPixels
        } else {
            (scrollPx + deltaPixels).coerceIn(0f, maxScrollPx())
        }
        applyTranslations()
        ensurePages()
        dispatchScrolled()
    }

    /**
     * Called when the user lifts their finger. Decides whether to fling to a distant page
     * (when [velocity] exceeds [minFlingVelocity]) or to snap to the nearest page using
     * the [advanceThreshold] rule, then kicks off a settle animation.
     *
     * [velocity] is the signed velocity along the paging axis — X in horizontal mode, Y in
     * vertical mode. The caller is responsible for passing the correct component so this
     * method stays axis-agnostic.
     */
    private fun finishDrag(velocity: Float) {
        if (width <= 0) return
        val step = pageStepPx()
        val dragDeltaPages = (scrollPx - dragStartScrollPx) / step
        val forward = dragDeltaPages > 0f
        val infinite = canInfiniteScroll()

        if (abs(velocity) > minFlingVelocity) {
            val vPagesPerSec = abs(velocity) / step
            val windowSec = 0.18f
            val pages = max(1, (vPagesPerSec * windowSec).roundToInt().coerceAtMost(3))
            val dir = if (velocity < 0) +1 else -1
            // In infinite mode use floor semantics and no clamping — the loop is unbounded.
            val floorPage = if (infinite) floor((scrollPx / step).toDouble()).toInt()
            else (scrollPx / step).toInt()
            val ceilPage = if (infinite) floorPage + 1 else (floorPage + 1).coerceAtMost(maxLastPage())
            val base = if (dir > 0) ceilPage else floorPage
            val targetPage = if (infinite) base + (pages - 1) * dir
            else (base + (pages - 1) * dir).coerceIn(0, maxLastPage())
            val distPages = abs(targetPage - scrollPx / step)
            val durationMs = (if (vPagesPerSec > 0f) (distPages / vPagesPerSec) * 1000f * 0.95f else 420f)
                .coerceIn(200f, 900f).toLong()
            smoothScrollTo(targetPage * step, durationOverrideMs = durationMs, fromUser = true)
        } else {
            val snapStart = if (infinite) (dragStartScrollPx / step).roundToInt()
            else (dragStartScrollPx / step).roundToInt().coerceIn(0, maxLastPage())
            val rawTarget = if (abs(dragDeltaPages) > advanceThreshold) {
                if (forward) snapStart + 1 else snapStart - 1
            } else snapStart
            val target = if (infinite) rawTarget else rawTarget.coerceIn(0, maxLastPage())
            val distPages = abs(target - scrollPx / step)
            val durationMs = (300f + 180f * distPages).coerceIn(200f, 700f).toLong()
            smoothScrollTo(target * step, durationOverrideMs = durationMs, fromUser = true)
        }
        isBeingDragged = false
    }

    override fun onDown(e: MotionEvent): Boolean = true
    override fun onShowPress(e: MotionEvent) {}
    override fun onSingleTapUp(e: MotionEvent): Boolean {
        performClick(); return true
    }
    override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean = false
    override fun onLongPress(e: MotionEvent) {}

    override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
        if (scrollState == SCROLL_STATE_DRAGGING) return false
        // If the user was swiping vertically (e.g. to close the panel), ignore any residual
        // horizontal velocity entirely — we never want a page flip to sneak in here.
        if (isVerticalDrag) return false
        if (width <= 0) return false
        // Pick the velocity component that matches the paging axis.
        val velocity = if (slideDirection == SlideDirection.VERTICAL) velocityY else velocityX
        val step = pageStepPx()
        val vPagesPerSec = abs(velocity) / step
        val windowSec = 0.18f
        val pages = max(1, (vPagesPerSec * windowSec).roundToInt().coerceAtMost(3))
        val dir = if (velocity < 0) +1 else -1
        val infinite = canInfiniteScroll()
        // In infinite mode use floor semantics and no clamping — the loop is unbounded.
        val floorPage = if (infinite) floor((scrollPx / step).toDouble()).toInt()
        else (scrollPx / step).toInt()
        val ceilPage = if (infinite) floorPage + 1 else (floorPage + 1).coerceAtMost(maxLastPage())
        val base = if (dir > 0) ceilPage else floorPage
        val targetPage = if (infinite) base + (pages - 1) * dir
        else (base + (pages - 1) * dir).coerceIn(0, maxLastPage())
        val distPages = abs(targetPage - scrollPx / step)
        val durationMs = (if (vPagesPerSec > 0f) (distPages / vPagesPerSec) * 1000f * 0.95f else 420f)
            .coerceIn(200f, 900f).toLong()
        smoothScrollTo(targetPage * step, durationOverrideMs = durationMs, fromUser = true)
        return true
    }

    private var animating = false
    private var animStartTime = -1L   // -1 = latch on first vsync frame
    private var animDuration = 0L
    private var animFrom = 0f
    private var animTo = 0f
    private var animFromUser = false
    private var animPosted = false

    /** True for programmatic scrolls that begin at rest, so they ease in instead of lurching. */
    private var animSoftStart = false
    private var animLastFrameMs = 0L
    private var animElapsedMs = 0L
    private val softStartInterpolator = PathInterpolator(0.25f, 0f, 0f, 1f)
    private val choreographer: Choreographer by lazy { Choreographer.getInstance() }

    private val frameCallback = Choreographer.FrameCallback { frameTimeNanos ->
        animPosted = false
        advanceAnimation(frameTimeNanos / 1_000_000L)
    }

    /**
     * Starts or retargets a smooth-scroll animation toward [targetPx].
     *
     * If an animation is already running and the target has changed, the animation is pivoted
     * in-flight from the current [scrollPx] to [targetPx] without restarting from scratch.
     * Duration is recalculated proportionally to the remaining distance so apparent speed
     * stays consistent with no jerk or sudden acceleration.
     *
     * @param targetPx       Destination scroll position in pixels.
     * @param durationOverrideMs Override the default [animationDurationMs]; `null` uses the default.
     * @param fromUser       `true` when the scroll was initiated by a user gesture.
     */
    private fun smoothScrollTo(targetPx: Float, durationOverrideMs: Long?, fromUser: Boolean) {
        val clamped = if (canInfiniteScroll()) targetPx else targetPx.coerceIn(0f, maxScrollPx())
        // Already heading there: restarting would reset the easing curve and cause a visible hitch.
        if (animating && clamped == animTo) return
        animFromUser = fromUser
        if (scrollPx == clamped && !animating) {
            dispatchPageSelected(pageForPx(clamped), fromUser)
            dispatchStateChanged(SCROLL_STATE_IDLE)
            return
        }
        dispatchStateChanged(SCROLL_STATE_SETTLING)

        if (animating && clamped != animTo) {
            // Pivot the in-flight animation toward the new target without restarting.
            val distPx = abs(clamped - scrollPx)
            val pagesAway = distPx / pageStepPx().coerceAtLeast(1f)
            val baseDuration = durationOverrideMs ?: animationDurationMs
            val newDuration = (baseDuration * pagesAway.coerceAtLeast(0.5f))
                .toLong().coerceIn(150L, 900L)
            animFrom = scrollPx
            animTo = clamped
            animDuration = newDuration
            animStartTime = -1L   // latch fresh on next vsync frame
            // The page is already moving, so keep the punchy curve to preserve its velocity.
            animSoftStart = false
            // Animation loop is already running — no need to re-queue.
            return
        }

        animDuration = (durationOverrideMs ?: animationDurationMs).coerceAtLeast(0L)
        animFrom = scrollPx
        animTo = clamped
        animStartTime = -1L
        animSoftStart = !fromUser
        animating = true
        queueFrame()
    }

    /**
     * Posts [frameCallback] to [choreographer] if it is not already queued.
     * Calling this when a frame is already pending is safe and is a no-op.
     */
    private fun queueFrame() {
        if (!animPosted) {
            animPosted = true
            choreographer.postFrameCallback(frameCallback)
        }
    }

    /**
     * Advances the settle animation by one frame.
     *
     * The start timestamp is latched on the first call (when [animStartTime] == -1) to
     * avoid clock-source jitter between [System.currentTimeMillis] and the vsync clock.
     * When `t` reaches 1.0 the animation is finalized, [scrollPx] is snapped to [animTo],
     * and [dispatchPageSelected] / [dispatchStateChanged] are fired.
     */
    private fun advanceAnimation(nowMs: Long) {
        if (!animating) return
        // If the host activity died while a frame was already queued (e.g. the fragment
        // was hidden instead of replaced, or the timing window during teardown was hit),
        // abort and cancel so we never call loadPage / onBindView against a dead context.
        if (!isActivityAlive()) {
            cancelAnimation()
            return
        }
        if (animStartTime == -1L) {
            animStartTime = nowMs
            animLastFrameMs = nowMs
            animElapsedMs = 0L
        } else {
            // Cap each frame's contribution so a main-thread hitch (e.g. from a song change)
            // delays the animation instead of making it skip ahead abruptly.
            animElapsedMs += (nowMs - animLastFrameMs).coerceIn(0L, MAX_FRAME_DELTA_MS)
            animLastFrameMs = nowMs
        }
        val tRaw = if (animDuration > 0L) (animElapsedMs.toFloat() / animDuration).coerceIn(0f, 1f) else 1f
        val eased = if (animSoftStart) softStartInterpolator.getInterpolation(tRaw) else easeOutCubic(tRaw)
        scrollPx = animFrom + (animTo - animFrom) * eased
        applyTranslations()
        ensurePages()
        dispatchScrolled()
        if (tRaw < 1f) {
            queueFrame()
        } else {
            animating = false
            scrollPx = animTo
            applyTranslations()
            ensurePages()
            dispatchScrolled()
            dispatchPageSelected(pageForPx(scrollPx), animFromUser)
            dispatchStateChanged(SCROLL_STATE_IDLE)
        }
    }

    /**
     * Cancels any running settle animation and immediately transitions the scroll state
     * to [SCROLL_STATE_IDLE]. The pager stays at its current [scrollPx].
     * Also cancels any in-progress wrap-around animation.
     *
     * The Choreographer callback is removed unconditionally (not just when [animating] is set)
     * so that a desynchronized [animPosted] flag cannot leave a stale frame queued.
     */
    private fun cancelAnimation() {
        // Always remove the callback — guards against the edge case where animPosted
        // became true but animating was already reset to false.
        if (animPosted) choreographer.removeFrameCallback(frameCallback)
        animPosted = false
        if (animating) {
            animating = false
            dispatchStateChanged(SCROLL_STATE_IDLE)
        }
        cancelWrapAnimation()
        cancelRemovalShift()
    }

    /**
     * Removes the currently selected page with a zoom-out animation, then slides the page that
     * takes its place into the center.
     *
     * Call this when the item backing the visible page has been deleted. Once the zoom-out
     * finishes, [updateAdapter] is invoked so the caller can shrink the adapter's data set;
     * the pager then reloads its pages and slides in the neighbour that should now be current:
     * the next page when one exists, otherwise the previous one.
     *
     * Falls back to an instant refresh when the pager is not laid out or the page is not loaded.
     *
     * @param newItem       Adapter position that must be selected once the removal has finished.
     * @param updateAdapter Applies the data change to the adapter (must not call [notifyDataSetChanged]).
     */
    fun removeCurrentPageAnimated(newItem: Int, updateAdapter: () -> Unit) {
        finishPendingRemoval()
        cancelAnimation()
        val removedPage = currentPage
        val view = activePages[if (canInfiniteScroll()) scrollVirtualCenter() else removedPage]
        if (view == null || width <= 0 || !isShown) {
            updateAdapter()
            notifyDataSetChanged()
            setCurrentItem(newItem, smoothScroll = false)
            return
        }

        pendingRemoval = {
            view.animate().cancel()
            view.scaleX = 1f
            view.scaleY = 1f
            view.alpha = 1f
            updateAdapter()
            reloadAfterRemoval(removedPage, newItem)
        }

        view.animate()
            .scaleX(0.6f)
            .scaleY(0.6f)
            .alpha(0f)
            .setDuration(REMOVAL_ZOOM_OUT_MS)
            .setInterpolator(PathInterpolator(0.4f, 0f, 0.2f, 1f))
            .withEndAction { finishPendingRemoval() }
            .start()
    }

    /**
     * Immediately completes a removal started by [removeCurrentPageAnimated] that is still
     * zooming out, so callers can safely mutate the data set again.
     */
    fun finishPendingRemoval() {
        val action = pendingRemoval ?: return
        pendingRemoval = null
        action()
    }

    /**
     * Rebuilds the pages for the shrunken data set and animates the neighbour that replaced the
     * removed page into the center. Pages after the removed one slide in from the end side;
     * when the last page was removed the previous page slides in from the start side.
     */
    private fun reloadAfterRemoval(removedPage: Int, newItem: Int) {
        cancelAnimation()
        recycleAllPages()
        val count = pageCount()
        if (count == 0) {
            scrollPx = 0f
            dispatchScrolled()
            return
        }

        val target = newItem.coerceIn(0, count - 1)
        val forward = target >= removedPage
        val step = pageStepPx()
        scrollPx = target * step
        removalShiftPx = if (forward) step else -step
        removalShiftFromKey = if (forward) target else Int.MIN_VALUE
        ensurePages()
        applyTranslations()
        dispatchScrolled()
        dispatchPageSelected(target, fromUser = false)

        removalAnimator = ValueAnimator.ofFloat(removalShiftPx, 0f).apply {
            duration = REMOVAL_SLIDE_IN_MS
            interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
            addUpdateListener {
                removalShiftPx = it.animatedValue as Float
                applyTranslations()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (removalAnimator === animation) cancelRemovalShift()
                }
            })
            start()
        }
    }

    /** Stops the slide-in of a removal animation and snaps every page to its resting position. */
    private fun cancelRemovalShift() {
        removalAnimator?.let {
            removalAnimator = null
            it.cancel()
        }
        if (removalShiftPx != 0f || removalShiftFromKey != Int.MAX_VALUE) {
            removalShiftPx = 0f
            removalShiftFromKey = Int.MAX_VALUE
            if (width > 0) applyTranslations()
        }
    }

    /** Pending removal waiting for its zoom-out to finish; non-null while the zoom-out runs. */
    private var pendingRemoval: (() -> Unit)? = null

    /** Extra offset applied to pages whose key is at least [removalShiftFromKey] during a removal slide-in. */
    private var removalShiftPx = 0f
    private var removalShiftFromKey = Int.MAX_VALUE
    private var removalAnimator: ValueAnimator? = null

    /**
     * Cubic ease-out interpolator: starts fast and decelerates toward `t = 1`.
     * Returns values in `[0, 1]` for inputs in `[0, 1]`.
     */
    private fun easeOutCubic(t: Float): Float {
        val p = t - 1f; return p * p * p + 1f
    }

    /**
     * Converts a scroll position in pixels to the nearest integer page index.
     * In normal mode the result is clamped to `[0, maxLastPage()]`; in infinite mode
     * it is mapped onto a real adapter position via [floorMod] so positions always
     * stay within `0..count-1` even beyond the ends of the loop.
     */
    private fun pageForPx(px: Float): Int {
        val idx = (px / pageStepPx().coerceAtLeast(1f)).roundToInt()
        return if (canInfiniteScroll()) floorMod(idx, pageCount()) else idx.coerceIn(0, maxLastPage())
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var autoSlideInterval = 0L
    private var autoSlideLoop = true

    private val autoSlideRunnable = object : Runnable {
        override fun run() {
            val count = pageCount()
            // Stop the slide chain if the view has been detached (e.g. fragment hidden via
            // hide() so onDetachedFromWindow was never triggered) or if the activity is gone.
            if (!isAttachedToWindow || !isActivityAlive()) return
            if (autoSlideInterval > 0 && count > 1 && scrollState != SCROLL_STATE_DRAGGING) {
                if (canInfiniteScroll() && autoSlideLoop) {
                    // Infinite mode: advance one virtual page — wraps seamlessly past the
                    // last page instead of using the wrap-clone animation.
                    setCurrentItemInfinite(floorMod(currentPage + 1, count), smoothScroll = true)
                } else if (autoSlideLoop && currentPage >= count - 1) {
                    // Smooth wrap-around: scroll *forward* past last page to a virtual
                    // page-0 copy (train passing effect), then silently snap back once done.
                    smoothScrollToWrap()
                } else {
                    val next = if (autoSlideLoop) currentPage + 1 else (currentPage + 1).coerceAtMost(count - 1)
                    if (next != currentPage) setCurrentItem(next, smoothScroll = true)
                }
                mainHandler.postDelayed(this, autoSlideInterval)
            }
        }
    }

    /**
     * Scrolls forward from the last page to a virtual copy of page 0 placed immediately
     * after the last real page. When the animation completes the scroll position is
     * silently reset to 0 so the illusion of a circular tape is seamless.
     *
     * Visual effect: the images appear to slide forward in a continuous strip (train effect)
     * rather than cutting back abruptly to the start.
     */
    private fun smoothScrollToWrap() {
        if (width == 0) return
        val count = pageCount()
        if (count <= 1) return

        // Preload page 0 so it is visible as soon as we scroll past the last page.
        // Position it at scrollPx = count * pageStepPx() (one page beyond the last).
        val wrapPos = count   // virtual index of the page-0 clone
        val wrapPx = wrapPos * pageStepPx()

        // Load the real page 0 and position it at the wrap slot.
        adapter?.let { ad ->
            if (!activePages.containsKey(WRAP_PAGE_KEY)) {
                val v = recyclePool.removeLastOrNull()
                    ?.also { ad.onBindView(0, it) }
                    ?: ad.onCreateView(0, this).also { ad.onBindView(0, it) }
                activePages[WRAP_PAGE_KEY] = v
                addView(v)
                if (width > 0 && height > 0) {
                    val cardSize = if (pagerMode == PagerMode.CAROUSEL) resolvedCarouselCardSize() else 0
                    val cardW = if (pagerMode == PagerMode.CAROUSEL) cardSize else width
                    val cardH = if (pagerMode == PagerMode.CAROUSEL) cardSize else height
                    val leftOffset = if (pagerMode == PagerMode.CAROUSEL && slideDirection == SlideDirection.VERTICAL) (width - cardW) / 2 else 0
                    val topOffset = if (pagerMode == PagerMode.CAROUSEL && slideDirection == SlideDirection.HORIZONTAL) (height - cardH) / 2 else 0
                    v.measure(MeasureSpec.makeMeasureSpec(cardW, MeasureSpec.EXACTLY),
                              MeasureSpec.makeMeasureSpec(cardH, MeasureSpec.EXACTLY))
                    v.layout(leftOffset, topOffset, leftOffset + cardW, topOffset + cardH)
                }
                val wrapOffset = wrapPx - scrollPx + carouselInsetPx()
                if (slideDirection == SlideDirection.VERTICAL) {
                    v.translationY = wrapOffset
                    v.translationX = 0f
                } else {
                    v.translationX = wrapOffset
                    v.translationY = 0f
                }
            }
        }

        // Animate scrollPx from its current position (≈ last page) to wrapPx.
        val duration = (animationDurationMs * 1.1f).toLong().coerceIn(300L, 1200L)

        // Drive a manual animation so we can intercept the completion and reset.
        wrapAnimFrom = scrollPx
        wrapAnimTo = wrapPx
        wrapAnimDuration = duration
        wrapAnimStartMs = -1L
        wrapAnimating = true
        queueWrapFrame()
    }

    // Sentinel key for the virtual wrap-around page-0 clone in activePages.
    private val WRAP_PAGE_KEY = Int.MAX_VALUE

    private var wrapAnimating = false
    private var wrapAnimFrom = 0f
    private var wrapAnimTo = 0f
    private var wrapAnimDuration = 0L
    private var wrapAnimStartMs = -1L
    private var wrapAnimPosted = false

    private val wrapFrameCallback = Choreographer.FrameCallback { frameTimeNanos ->
        wrapAnimPosted = false
        advanceWrapAnimation(frameTimeNanos / 1_000_000L)
    }

    private fun queueWrapFrame() {
        if (!wrapAnimPosted) {
            wrapAnimPosted = true
            choreographer.postFrameCallback(wrapFrameCallback)
        }
    }

    private fun advanceWrapAnimation(nowMs: Long) {
        if (!wrapAnimating) return
        // Mirror the same activity-alive guard used in advanceAnimation to avoid
        // calling onBindView / Glide against a destroyed context during wrap scrolls.
        if (!isActivityAlive()) {
            cancelWrapAnimation()
            return
        }
        if (wrapAnimStartMs == -1L) wrapAnimStartMs = nowMs
        val elapsed = (nowMs - wrapAnimStartMs).coerceAtLeast(0L)
        val tRaw = if (wrapAnimDuration > 0L) (elapsed.toFloat() / wrapAnimDuration).coerceIn(0f, 1f) else 1f

        scrollPx = wrapAnimFrom + (wrapAnimTo - wrapAnimFrom) * easeOutCubic(tRaw)

        // Update translations for real pages + the wrap clone.
        applyTranslations()
        val wrapOffset = wrapAnimTo - scrollPx + carouselInsetPx()
        activePages[WRAP_PAGE_KEY]?.let { clone ->
            if (slideDirection == SlideDirection.VERTICAL) {
                clone.translationY = wrapOffset
                clone.translationX = 0f
            } else {
                clone.translationX = wrapOffset
                clone.translationY = 0f
            }
        }

        dispatchScrolled()

        if (tRaw < 1f) {
            queueWrapFrame()
        } else {
            // Animation complete — silently teleport back to page 0.
            wrapAnimating = false
            // Remove the clone
            activePages.remove(WRAP_PAGE_KEY)?.let { v ->
                adapter?.onRecycleView(0, v)
                recyclePool.addLast(v)
                removeView(v)
            }
            // Reset scroll to page 0 without any visual change (page 0 is already in view).
            scrollPx = 0f
            currentPage = -1   // force dispatchPageSelected to fire
            applyTranslations()
            ensurePages()
            dispatchScrolled()
            dispatchPageSelected(0, fromUser = false)
            dispatchStateChanged(SCROLL_STATE_IDLE)
        }
    }

    private fun cancelWrapAnimation() {
        // Always remove the callback to prevent stale frames from firing.
        if (wrapAnimPosted) choreographer.removeFrameCallback(wrapFrameCallback)
        wrapAnimPosted = false
        if (wrapAnimating) {
            wrapAnimating = false
            // Clean up the clone view if present.
            activePages.remove(WRAP_PAGE_KEY)?.let { v ->
                adapter?.onRecycleView(0, v)
                recyclePool.addLast(v)
                removeView(v)
            }
        }
    }

    /**
     * Starts automatic page advancement, switching to the next page every [intervalMs]
     * milliseconds. If [loop] is `true` (default) the pager wraps from the last page back
     * to page 0; otherwise it stops at the last page.
     *
     * Call [stopAutoSlide] to cancel.
     */
    fun startAutoSlide(intervalMs: Long, loop: Boolean = true) {
        autoSlideInterval = intervalMs
        autoSlideLoop = loop
        mainHandler.removeCallbacks(autoSlideRunnable)
        if (intervalMs > 0) mainHandler.postDelayed(autoSlideRunnable, intervalMs)
    }

    /**
     * Stops automatic page advancement started by [startAutoSlide].
     */
    fun stopAutoSlide() {
        autoSlideInterval = 0
        mainHandler.removeCallbacks(autoSlideRunnable)
        cancelWrapAnimation()
    }

    /**
     * Recycling is deferred after a detach so that transient detach/attach cycles (fragment
     * transitions moving the view through an overlay, cancelled predictive back, etc.) keep
     * the already bound pages instead of dropping and reloading every image.
     */
    private val recycleAfterDetachRunnable = Runnable {
        if (isAttachedToWindow) return@Runnable
        if (isActivityAlive()) {
            recycleAllPages()
        } else {
            activePages.clear()
            recyclePool.clear()
            removeAllViews()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        mainHandler.removeCallbacks(recycleAfterDetachRunnable)
        if (width > 0) {
            ensurePages()
            applyTranslations()
        } else {
            post {
                if (width > 0 && isAttachedToWindow && isActivityAlive()) {
                    ensurePages()
                    applyTranslations()
                }
            }
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        stopAutoSlide()
        cancelAnimation()
        cancelWrapAnimation()
        pendingRemoval = null
        for (page in activePages.values) {
            page.animate().cancel()
            page.scaleX = 1f
            page.scaleY = 1f
            page.alpha = 1f
        }
        if (isActivityAlive()) {
            mainHandler.removeCallbacks(recycleAfterDetachRunnable)
            mainHandler.postDelayed(recycleAfterDetachRunnable, RECYCLE_AFTER_DETACH_MS)
        } else {
            // Activity is destroyed or finishing; skip adapter callbacks to avoid
            // triggering Glide (or any other loader) against a dead context. Just
            // wipe internal state — the system will release the views anyway.
            activePages.clear()
            recyclePool.clear()
            removeAllViews()
        }
    }

    /**
     * Returns `true` when the host [Activity] is still in a usable state, i.e. it has not
     * been destroyed or is not in the process of finishing. Walks up the [ContextWrapper]
     * chain so that themed or wrapped contexts are handled correctly.
     *
     * When the [context] is not backed by an [Activity] at all (e.g. an application context
     * used in tests), the method conservatively returns `true`.
     */
    private fun isActivityAlive(): Boolean {
        var ctx: Context = context
        while (ctx is ContextWrapper) {
            if (ctx is Activity) {
                return !ctx.isDestroyed && !ctx.isFinishing
            }
            ctx = ctx.baseContext
        }
        return true
    }

    fun getCurrentImageView(): ImageView {
        // Keys are virtual indices in infinite mode, so locate the view nearest to the
        // current scroll center instead of looking up by [currentPage] directly.
        val center = scrollVirtualCenter()
        val currentView = activePages[center]
            ?: activePages.minByOrNull { abs(it.key - center) }?.value
        return currentView as? ImageView ?: ImageView(context)
    }

    // == Fade helpers ==============================================================

    /**
     * Rebuilds the [LinearGradient] shader on [fadePaint] based on the current [fadeDirection],
     * [fadeStartFraction], and view dimensions.
     *
     * Rather than a two-stop linear gradient (which can appear harsh), the alpha values across
     * [GRADIENT_STEPS] evenly-spaced stops are sampled from a cubic ease-in Bézier curve via
     * [bezierFadeAlpha]. This produces a softer, more natural-looking fade where the content
     * stays fully visible longest before accelerating toward full transparency.
     *
     * Areas before the start offset are clamped to fully opaque; areas beyond the far edge
     * are clamped to fully transparent.
     *
     * No-ops when the view has not yet been measured (width or height == 0).
     */
    private fun updateFadeShader() {
        if (width == 0 || height == 0) return

        val x0: Float
        val y0: Float
        val x1: Float
        val y1: Float

        when (fadeDirection) {
            FadeDirection.TOP_TO_BOTTOM -> {
                // Top stays opaque; fade begins at fadeStartFraction down and ends at the bottom.
                x0 = 0f; y0 = height * fadeStartFraction
                x1 = 0f; y1 = height.toFloat()
            }
            FadeDirection.BOTTOM_TO_TOP -> {
                // Bottom stays opaque; fade begins at (1 - fadeStartFraction) and ends at the top.
                x0 = 0f; y0 = height * (1f - fadeStartFraction)
                x1 = 0f; y1 = 0f
            }
            FadeDirection.LEFT_TO_RIGHT -> {
                // Left stays opaque; fade begins at fadeStartFraction across and ends at the right.
                x0 = width * fadeStartFraction; y0 = 0f
                x1 = width.toFloat(); y1 = 0f
            }
            FadeDirection.RIGHT_TO_LEFT -> {
                // Right stays opaque; fade begins at (1 - fadeStartFraction) across and ends at the left.
                x0 = width * (1f - fadeStartFraction); y0 = 0f
                x1 = 0f; y1 = 0f
            }
        }

        // Sample the cubic Bézier easing curve at GRADIENT_STEPS evenly-spaced positions
        // to build a smooth multi-stop gradient instead of a harsh two-stop linear one.
        val positions = FloatArray(GRADIENT_STEPS) { i -> i.toFloat() / (GRADIENT_STEPS - 1) }
        val colors = IntArray(GRADIENT_STEPS) { i ->
            val t = i.toFloat() / (GRADIENT_STEPS - 1)
            val alpha = (bezierFadeAlpha(t) * 255f).toInt().coerceIn(0, 255)
            Color.argb(alpha, 0, 0, 0)
        }

        fadePaint.shader = LinearGradient(
                x0, y0, x1, y1,
                colors, positions,
                Shader.TileMode.CLAMP
        )
    }

    /**
     * Evaluates a cubic ease-out Bézier alpha for a given normalized position along the gradient.
     *
     * The curve drops opacity quickly at the start, and then gently trails off as it approaches
     * full transparency — `alpha = (1 - t)³`. This prevents the eye from perceiving a hard edge
     * at the bottom of the fade.
     *
     * @param t Normalized position in [0..1] where 0 is the opaque end and 1 is transparent.
     * @return Eased alpha value in [0..1].
     */
    private fun bezierFadeAlpha(t: Float): Float {
        val invT = 1f - t
        return invT * invT * invT
    }
}
