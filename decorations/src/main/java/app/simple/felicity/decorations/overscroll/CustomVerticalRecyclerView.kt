@file:Suppress("UsePropertyAccessSyntax")

package app.simple.felicity.decorations.overscroll

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.graphics.drawable.ShapeDrawable
import android.util.AttributeSet
import android.util.Log
import android.view.MotionEvent
import android.widget.EdgeEffect
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import app.simple.felicity.decoration.R
import app.simple.felicity.decorations.fastscroll.SectionedFastScroller
import app.simple.felicity.decorations.itemdecorations.DividerItemDecoration
import app.simple.felicity.decorations.theme.ThemeRecyclerView
import app.simple.felicity.decorations.utils.RecyclerViewUtils.flingTranslationMagnitude
import app.simple.felicity.decorations.utils.RecyclerViewUtils.overScrollTranslationMagnitude
import app.simple.felicity.decorations.utils.VibrateUtils.vibrateEffect
import app.simple.felicity.preferences.AccessibilityPreferences
import app.simple.felicity.preferences.AppearancePreferences
import app.simple.felicity.shared.constants.AppConstants
import app.simple.felicity.shared.utils.BarHeight
import app.simple.felicity.shared.utils.ConditionUtils.invert
import app.simple.felicity.shared.utils.WindowUtil.applyBarPadding
import app.simple.felicity.theme.managers.ThemeManager

/**
 * Custom recycler view with nice layout animation and
 * smooth overscroll effect and various states retention
 */
open class CustomVerticalRecyclerView(context: Context, attrs: AttributeSet?) : ThemeRecyclerView(context, attrs),
                                                                                DynamicAnimation.OnAnimationUpdateListener {

    constructor(context: Context) : this(context, null)

    @Suppress("unused")
    constructor(context: Context, attrs: AttributeSet?, defStyleAttr: Int) : this(context, attrs)

    var onOverscrollTopSearch: (() -> Unit)? = null
    var isOverscrollingTop = false
        private set
    var topOverscrollProgress = 0f
        private set

    private var accumulatedTopPull = 0f
    private var searchTriggered = false
    private val topPullThreshold: Float
        get() {
            val maxThresholdDp = AppConstants.MAX_OVERSCROLL_THRESHOLD_DP * context.resources.displayMetrics.density
            // Use 40% of the view's height as a baseline, but cap it so it doesn't get too large on tall screens
            return (height * AppConstants.MAX_SCREEN_HEIGHT_TRIGGER_THRESHOLD).coerceAtMost(maxThresholdDp)
        }

    private var manuallyAnimated = false
    private var fastScroll = true
    private var isEdgeColorRequired = true
    private var statusBarPaddingRequired = true
    private var navigationBarPaddingRequired = true

    private var dividerItemDecoration: DividerItemDecoration? = null

    private var edgeColor = 0

    init {
        if (isInEditMode.invert()) {
            context.theme.obtainStyledAttributes(attrs, R.styleable.RecyclerView, 0, 0).apply {
                try {
                    edgeColor = ThemeManager.accent.primaryAccentColor

                    if (getBoolean(R.styleable.RecyclerView_isFadingEdgeRequired, false)) {
                        isVerticalFadingEdgeEnabled = true
                        setFadingEdgeLength(BarHeight.getStatusBarHeight(resources) + paddingTop)
                    }

                    fastScroll = getBoolean(R.styleable.RecyclerView_isFastScrollRequired, true)
                    manuallyAnimated = getBoolean(R.styleable.RecyclerView_manuallyAnimated, false)
                    isEdgeColorRequired = getBoolean(R.styleable.RecyclerView_isEdgeColorRequired, true)

                    statusBarPaddingRequired = getBoolean(R.styleable.RecyclerView_statusPaddingRequired, true)
                    navigationBarPaddingRequired = getBoolean(R.styleable.RecyclerView_navigationPaddingRequired, true)

                    if (statusBarPaddingRequired && navigationBarPaddingRequired) {
                        fitsSystemWindows = true
                    } else {
                        applyBarPadding(applyStatusBar = statusBarPaddingRequired, applyNavigationBar = navigationBarPaddingRequired)
                    }

                    if (AccessibilityPreferences.isAnimationReduced()) {
                        layoutAnimation = null
                    }
                } finally {
                    recycle()
                }
            }

            (itemAnimator as SimpleItemAnimator).supportsChangeAnimations = !AccessibilityPreferences.isAnimationReduced()
            layoutManager = LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false)
            // Do NOT call setHasFixedSize(true) — item count changes (add/remove) require
            // RecyclerView to remeasure itself so the animated item animator can play correctly.

            if (statusBarPaddingRequired || navigationBarPaddingRequired) {
                clipToPadding = false
            }

            addDividers()

            this.edgeEffectFactory = object : EdgeEffectFactory() {
                override fun createEdgeEffect(recyclerView: RecyclerView, direction: Int): EdgeEffect {
                    return object : EdgeEffect(recyclerView.context) {

                        // Override only the 2-arg onPull: both 1-arg onPull(delta) and
                        // API 31+ onPullDistance(delta, displacement) delegate here once.
                        override fun onPull(deltaDistance: Float, displacement: Float) {
                            super.onPull(deltaDistance, displacement)

                            if (direction == DIRECTION_TOP) {
                                if (onOverscrollTopSearch != null) {
                                    isOverscrollingTop = true
                                    accumulatedTopPull =
                                        (accumulatedTopPull + deltaDistance * recyclerView.height).coerceAtLeast(0f)
                                    topOverscrollProgress =
                                        (accumulatedTopPull / topPullThreshold).coerceIn(0f, 1f)
                                    checkTrigger()
                                }
                            }

                            handlePull(deltaDistance)
                            setEdgeColor()
                        }

                        private fun checkTrigger() {
                            val isFull = topOverscrollProgress >= 1f
                            if (isFull && !searchTriggered) {
                                searchTriggered = true
                                context.vibrateEffect(android.os.VibrationEffect.EFFECT_CLICK)
                            } else if (!isFull && searchTriggered) {
                                searchTriggered = false
                                context.vibrateEffect(android.os.VibrationEffect.EFFECT_TICK)
                            }
                        }

                        private fun handlePull(deltaDistance: Float) {
                            /**
                             * This is called on every touch event while the list is scrolled with a finger.
                             * simply update the view properties without animation.
                             */
                            val sign = if (direction == DIRECTION_BOTTOM) -1 else 1

                            /**
                             * This value decides how fast the recycler view views should move when
                             * they're being overscrolled. Often it is determined using the area of the
                             * recycler view because its length is how far the finger can move hence
                             * the overscroll value.
                             */
                            val translationYDelta =
                                sign * recyclerView.height / 2 * deltaDistance * overScrollTranslationMagnitude

                            recyclerView.forEachVisibleHolder { holder: VerticalListViewHolder ->
                                holder.translationY.cancel()
                                val nextTranslation = holder.itemView.translationY + translationYDelta
                                holder.itemView.translationY = when (direction) {
                                    DIRECTION_TOP -> nextTranslation.coerceAtLeast(0f)
                                    DIRECTION_BOTTOM -> nextTranslation.coerceAtMost(0f)
                                    else -> nextTranslation
                                }
                            }

                            if (direction == DIRECTION_TOP) {
                                recyclerView.invalidate()
                            }
                        }

                        override fun onRelease() {
                            super.onRelease()
                            setEdgeColor()

                            if (direction == DIRECTION_TOP && consumeTopOverscrollTrigger()) {
                                onOverscrollTopSearch?.invoke()
                            }

                            /**
                             * The finger is lifted. This is when we should start the animations to bring
                             * the view property values back to their resting states.
                             */
                            animateHoldersToRest()
                        }

                        override fun onAbsorb(velocity: Int) {
                            super.onAbsorb(velocity)
                            setEdgeColor()

                            val wasOverscrolling = direction == DIRECTION_TOP && isOverscrollingTop
                            val shouldOpenSearch =
                                direction == DIRECTION_TOP && consumeTopOverscrollTrigger()

                            val sign = if (direction == DIRECTION_BOTTOM) -1 else 1
                            val translationVelocity = if (wasOverscrolling) {
                                0f
                            } else {
                                sign * velocity * flingTranslationMagnitude
                            }

                            if (shouldOpenSearch) {
                                onOverscrollTopSearch?.invoke()
                            }

                            animateHoldersToRest(translationVelocity)
                        }

                        /**
                         * Have to call from all [EdgeEffect.onPull], [EdgeEffect.onRelease],
                         * [EdgeEffect.onAbsorb] functions to make sure the edge colors don't appear
                         * on non-required places. This is how it is but works.
                         */
                        private fun setEdgeColor() {
                            @Suppress("LiftReturnOrAssignment")
                            if (!isEdgeColorRequired) {
                                color = ThemeManager.theme.viewGroupTheme.backgroundColor
                            } else {
                                color = edgeColor
                            }
                        }
                    }
                }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_CANCEL && isOverscrollingTop) {
            resetTopOverscrollState()
            animateHoldersToRest()
        }

        val handled = super.onTouchEvent(e)

        // Fallback if a lift starts a fling without immediately invoking onRelease()/onAbsorb()
        if (e.actionMasked == MotionEvent.ACTION_UP && isOverscrollingTop) {
            if (consumeTopOverscrollTrigger()) {
                onOverscrollTopSearch?.invoke()
            }
            animateHoldersToRest()
        }

        return handled
    }

    private fun consumeTopOverscrollTrigger(): Boolean {
        val shouldTrigger = isOverscrollingTop && topOverscrollProgress >= 1f
        resetTopOverscrollState()
        return shouldTrigger
    }

    private fun resetTopOverscrollState() {
        isOverscrollingTop = false
        topOverscrollProgress = 0f
        accumulatedTopPull = 0f
        searchTriggered = false
        invalidate()
    }

    private fun animateHoldersToRest(startVelocity: Float = 0f) {
        forEachVisibleHolder { holder: VerticalListViewHolder ->
            try {
                holder.translationY.cancel()
                holder.translationY.removeUpdateListener(this@CustomVerticalRecyclerView)
            } catch (e: UnsupportedOperationException) {
                Log.e("CustomVerticalRecyclerView", "animateHoldersToRest: ", e)
            }

            try {
                holder.translationY.addUpdateListener(this@CustomVerticalRecyclerView)
            } catch (e: UnsupportedOperationException) {
                Log.e("CustomVerticalRecyclerView", "animateHoldersToRest: ${e.message}")
            }

            holder.translationY
                .setStartVelocity(startVelocity)
                .start()
        }
    }

    private fun addDividers() {
        if (AccessibilityPreferences.isDividerEnabled()) {
            dividerItemDecoration = DividerItemDecoration(context, DividerItemDecoration.VERTICAL)

            dividerItemDecoration!!.setDrawable(ShapeDrawable().apply {
                intrinsicHeight = 1
                paint.color = ThemeManager.theme.viewGroupTheme.dividerColor
            })

            addItemDecoration(dividerItemDecoration!!)
        }
    }

    override fun setAdapter(adapter: Adapter<*>?) {
        clearAnimation()

        try {
            if (adapter is ConcatAdapter) {
                adapter.adapters.forEach {
                    it.stateRestorationPolicy = Adapter.StateRestorationPolicy.ALLOW
                }
            } else {
                adapter?.stateRestorationPolicy = Adapter.StateRestorationPolicy.ALLOW
            }
        } catch (e: UnsupportedOperationException) {
            e.printStackTrace()
        }

        if (this.adapter != null && this.adapter !== adapter) {
            // Different adapter — animate the swap
            this.clearAnimation()
            this.animate()
                .alpha(0F)
                .setDuration(300L)
                .withEndAction {
                    super.setAdapter(adapter)
                    this.animate()
                        .alpha(1f)
                        .setDuration(300L)
                        .start()
                }
        } else {
            // No existing adapter, or re-attaching the same instance — skip the fade
            super.setAdapter(adapter)
        }

        if (!manuallyAnimated && isInEditMode.invert()) {
            if (!AccessibilityPreferences.isAnimationReduced()) {
                scheduleLayoutAnimation()
            }
        }

        SectionedFastScroller.attach(this)
    }

    override fun isPaddingOffsetRequired(): Boolean {
        return statusBarPaddingRequired || navigationBarPaddingRequired
    }

    override fun getTopPaddingOffset(): Int {
        return if (statusBarPaddingRequired) {
            -paddingTop
        } else {
            0
        }
    }

    override fun getBottomPaddingOffset(): Int {
        return if (navigationBarPaddingRequired) {
            paddingBottom
        } else {
            0
        }
    }

    override fun getBottomFadingEdgeStrength(): Float {
        return super.getBottomFadingEdgeStrength()
    }

    private inline fun <reified T : VerticalListViewHolder> RecyclerView.forEachVisibleHolder(action: (T) -> Unit) {
        for (i in 0 until childCount) {
            action(getChildViewHolder(getChildAt(i)) as T)
        }
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        when (key) {
            AppearancePreferences.ACCENT_COLOR -> {
                edgeColor = ThemeManager.accent.primaryAccentColor
            }
        }
    }

    override fun onAnimationUpdate(animation: DynamicAnimation<*>?, value: Float, velocity: Float) {
        invalidateItemDecorations()
        invalidate()
    }
}