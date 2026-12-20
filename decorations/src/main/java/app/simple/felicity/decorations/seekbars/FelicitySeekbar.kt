package app.simple.felicity.decorations.seekbars

import android.animation.Animator
import android.animation.ValueAnimator
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.util.TypedValue
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import androidx.annotation.ColorInt
import androidx.dynamicanimation.animation.FloatPropertyCompat
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import app.simple.felicity.decoration.R
import app.simple.felicity.decorations.drawables.ThumbPillDrawable
import app.simple.felicity.decorations.typeface.TypeFace
import app.simple.felicity.manager.SharedPreferences.registerSharedPreferenceChangeListener
import app.simple.felicity.manager.SharedPreferences.unregisterSharedPreferenceChangeListener
import app.simple.felicity.preferences.AppearancePreferences
import app.simple.felicity.theme.interfaces.ThemeChangedListener
import app.simple.felicity.theme.managers.ThemeManager
import app.simple.felicity.theme.models.Accent
import app.simple.felicity.theme.models.Theme
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

@Suppress("unused")
class FelicitySeekbar @JvmOverloads constructor(
        context: Context,
        attrs: AttributeSet? = null,
        defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), SharedPreferences.OnSharedPreferenceChangeListener, ThemeChangedListener {

    interface OnSeekChangeListener {
        fun onProgressChanged(seekbar: FelicitySeekbar, progress: Float, fromUser: Boolean)
        fun onStartTrackingTouch(seekbar: FelicitySeekbar) {}
        fun onStopTrackingTouch(seekbar: FelicitySeekbar) {}
    }

    interface OnStepSeekChangeListener {
        fun onStepChanged(seekbar: FelicitySeekbar, step: Int, fromUser: Boolean)
        fun onStartTrackingTouch(seekbar: FelicitySeekbar) {}
        fun onStopTrackingTouch(seekbar: FelicitySeekbar) {}
    }

    fun interface SideLabelProvider {
        /**
         * Called whenever the seekbar needs to render the side labels.
         * Return a [Pair] where [Pair.first] is the left label and [Pair.second] is the right label.
         * Return null strings to hide a specific label.
         */
        fun getLabels(progress: Float, min: Float, max: Float): Pair<String?, String?>
    }

    /** Provides the formatted string for the left-side label. */
    fun interface LeftLabelProvider {
        fun getLabel(progress: Float, min: Float, max: Float): String?
    }

    /** Provides the formatted string for the right-side label. */
    fun interface RightLabelProvider {
        fun getLabel(progress: Float, min: Float, max: Float): String?
    }

    private var listener: OnSeekChangeListener? = null
    private var stepListener: OnStepSeekChangeListener? = null

    // Range: [minProgress..maxProgress]
    private var minProgress = 0f
    private var maxProgress = 100f
    private var progressInternal = 0f // current float progress for animation, in absolute units within [min..max]
    private var defaultProgress = 0f // value to reset to on double tap
    private var hasDefaultSet = false // only reset if explicitly configured
    private var defaultIndicatorEnabled = true // can be disabled explicitly

    // Initial-draw / first-call guards so opening a panel draws as-is without running entry animations
    private var hasDrawnOnce = false
    private var hasInitialProgressApplied = false
    private var hasInitialLeftLabelApplied = false
    private var hasInitialRightLabelApplied = false

    @ColorInt
    private var trackColor: Int = if (isInEditMode) {
        Color.LTGRAY
    } else {
        ThemeManager.theme.viewGroupTheme.highlightColor
    }

    @ColorInt
    private var progressColor: Int = if (isInEditMode) {
        Color.BLUE
    } else {
        ThemeManager.accent.primaryAccentColor
    }

    // Fixed visual dimensions – tweak these two numbers to adjust the appearance for the whole app.
    // trackHeightPx : height of the progress track bar.
    // thumbRadiusPx : half-height of the pill thumb; width is always thumbRadiusPx × 4.
    private var trackHeightPx: Float = 0f
    private var thumbRadiusPx: Float = 0f
    private var thumbWidthPx: Float = 0f

    private var smudgeEnabled = true
    private var smudgeRadius = 10f
    private var smudgeColor = progressColor
    private var smudgeOffsetY = 0f

    /**
     * Animated smudge (bleed) radius driven by the shadow-effect preference transition.
     * This value is what actually gets fed to the paint's shadow layer each frame.
     */
    private var useVerticalMode = false

    private var currentSmudgeRadius = 0f

    /**
     * When true, the progress bar originates from the center of the track
     * (e.g. for a pan or dual-mode gain slider).
     */
    var dualMode = false
        set(value) {
            field = value
            invalidate()
        }

    /** Drives the animated cross-fade between shadow-on and shadow-off states. */
    private var shadowEffectAnimator: ValueAnimator? = null

    /**
     * Pill-shaped thumb drawable.
     */
    private var thumbPillDrawable: ThumbPillDrawable = ThumbPillDrawable(ThumbPillDrawable.Orientation.HORIZONTAL)

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val centerLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val smudgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    // Press ring paint (MD2-style halo around thumb on press)
    private val thumbPressRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    // New: default indicator paint (drawn above progress)
    private val defaultIndicatorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private val trackRect = RectF()
    private val smudgeRect = RectF()
    private val progressRect = RectF()

    // Reuse rect for default indicator to avoid allocations during draw
    private val defaultIndicatorRect = RectF()
    private val stepIndicatorRect = RectF()

    // ----- Step mode -----
    /**
     * When true the seekbar operates in discrete step mode.
     * Progress is quantized to integer multiples of [stepSize].
     * Touch drag has an elastic snap: the thumb sticks to each step until the finger
     * moves far enough away to detach it to the next step.
     */
    private var stepMode = false

    /** Number of raw units per step. Must be ≥ 1. */
    private var stepSize = 1

    /** Currently snapped step index (in units of [stepSize] from [minProgress]). */
    private var currentStep = 0

    /**
     * Fraction (0..1) of the half-step distance that the finger must travel beyond the
     * step boundary before the thumb detaches and snaps to the next step.
     * Higher = stickier.
     */
    private val stepStickyFactor = 0.45f

    /**
     * The raw x-position the finger is currently at during a step-mode drag.
     * Used to compute the elastic pull between thumb and finger.
     */
    private var stepDragRawX = 0f

    /** Step indicator marks (small tick lines on the track) */
    private val stepIndicatorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    @ColorInt
    private var stepIndicatorColor: Int = Color.WHITE   // overwritten in applyThemeProps

    /** Height (px) of step indicator ticks above/below the track center */
    private var stepIndicatorHeightPx: Float = 0f      // set in init

    /** Width (px) of each step indicator tick */
    private var stepIndicatorWidthPx: Float = 0f       // set in init

    // Reusable rect for the press ring drawn when the thumb is tapped
    private val thumbPressRingRect = RectF()

    // ----- Side label support -----
    private var leftLabelEnabled = false
    private var rightLabelEnabled = false
    private var leftLabelProvider: LeftLabelProvider? = null
    private var rightLabelProvider: RightLabelProvider? = null

    @ColorInt
    private var labelTextColor: Int = if (isInEditMode) Color.WHITE
    else ThemeManager.theme.textViewTheme.secondaryTextColor

    @ColorInt
    private var labelHighlightColor: Int = progressColor

    private var labelTextSize: Float  // set in init

    /**
     * Extra gap in px added on top of the mandatory minimum clearance.
     * Minimum clearance = thumb half-width + press-ring outset (computed at draw time).
     * This value is customizable via [setLabelGap] or the XML attr felicityLabelGap.
     */
    private var labelGapPx: Float = 0f // set in init; 0 means "just the mandatory clearance"

    // Per-side animated widths (text width only — gap is added on top when computing reserve)
    private var leftLabelAnimatedWidth = 0f
    private var rightLabelAnimatedWidth = 0f

    // Per-side animated alpha
    private var leftLabelAlpha = 0f
    private var rightLabelAlpha = 0f

    // Optional solid background pill drawn behind each label
    private var labelBackgroundEnabled = false

    @ColorInt
    private var labelBackgroundColor: Int = if (isInEditMode) Color.DKGRAY
    else ThemeManager.theme.viewGroupTheme.highlightColor

    private var labelBackgroundCornerRadius = 0f
    private var labelBackgroundPaddingH = 0f
    private var labelBackgroundPaddingV = 0f

    private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val labelBgRect = RectF()

    private var leftLabelWidthAnimator: ValueAnimator? = null
    private var rightLabelWidthAnimator: ValueAnimator? = null
    private var leftLabelAlphaAnimator: ValueAnimator? = null
    private var rightLabelAlphaAnimator: ValueAnimator? = null

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        textAlign = Paint.Align.CENTER
    }

    // Cached label strings — refreshed when progress or providers change, never inside onDraw
    private var cachedLeftLabel: String? = null
    private var cachedRightLabel: String? = null

    // setMaxWithReset sequencing flag
    private var pendingMaxAfterReset: Float? = null
    private var pendingProgressAfterReset: Float? = null
    private var isResetAnimationInFlight = false

    // Default indicator configuration
    @ColorInt
    private var defaultIndicatorColor: Int = if (isInEditMode) {
        Color.WHITE
    } else {
        ThemeManager.accent.secondaryAccentColor
    }
    private var defaultIndicatorWidthPx: Float

    private var isDragging = false
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var downOnThumb = false

    // Press ring animation
    private var pressRingProgress = 0f // 0..1
    private var pressRingAnimator: ValueAnimator? = null
    private var pressRingOutsetPx: Float
    private var pressRingStrokePx: Float

    @ColorInt
    private var pressRingColor: Int

    // Helper: total outward outset for press ring including half the stroke
    private fun pressRingTotalOutset(): Float = pressRingOutsetPx + (pressRingStrokePx / 2f)

    // Gesture detection for double-tap to reset (lazy + main looper so AsyncLayoutInflater stays off-thread)
    private var consumedDoubleTap = false
    private val gestureListener = object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true
        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (hasDefaultSet) {
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                resetToDefault(animate = true)
                consumedDoubleTap = true
                startPressRing(false)
                return true
            }
            return false
        }
    }
    private val gestureDetector by lazy(LazyThreadSafetyMode.NONE) {
        GestureDetector(context, gestureListener, Handler(Looper.getMainLooper())).apply {
            setOnDoubleTapListener(gestureListener)
        }
    }

    // Spring animation support
    private val progressProperty = object : FloatPropertyCompat<FelicitySeekbar>("felicityProgress") {
        override fun getValue(view: FelicitySeekbar): Float = view.progressInternal
        override fun setValue(view: FelicitySeekbar, value: Float) {
            view.progressInternal = value.coerceIn(minProgress, maxProgress)
            invalidate()
            // During animation, treat as programmatic (fromUser = false)
            listener?.onProgressChanged(this@FelicitySeekbar, getProgress(), false)
        }
    }

    private var animateFromUser = false

    private val springAnimation = SpringAnimation(this, progressProperty).apply {
        spring = SpringForce().apply {
            stiffness = SpringForce.STIFFNESS_VERY_LOW
            dampingRatio = SpringForce.DAMPING_RATIO_NO_BOUNCY
        }
        addEndListener { _, _, _, _ ->
            listener?.onProgressChanged(this@FelicitySeekbar, getProgress(), animateFromUser)
            // restore base spring if it was altered for fast snap
            spring?.stiffness = baseStiffness
            spring?.dampingRatio = baseDamping
        }
    }

    private val baseStiffness = SpringForce.STIFFNESS_LOW
    private val baseDamping = SpringForce.DAMPING_RATIO_NO_BOUNCY

    private val fastStiffness = SpringForce.STIFFNESS_HIGH
    private val fastDamping = SpringForce.DAMPING_RATIO_NO_BOUNCY

    // Animator to drive progress changes smoothly (replaces spring for progress)
    private var progressAnimator: ValueAnimator? = null
    private var progressAnimFromUser: Boolean = false

    init {
        val d = resources.displayMetrics.density
        trackHeightPx = 5f * d   // 5 dp
        thumbRadiusPx = 12f * d   // 12 dp half-height → 24 dp tall pill
        thumbWidthPx = thumbRadiusPx * 4f   // 48 dp wide → natural 2:1 proportion
        // MD2 press ring defaults
        pressRingOutsetPx = 3f * d
        pressRingStrokePx = 1.5f * d
        pressRingColor = progressColor
        // Default indicator stroke width
        defaultIndicatorWidthPx = 2f * d
        // Label defaults
        labelTextSize = 12f * d
        labelGapPx = 8f * d          // extra gap on top of the mandatory thumb+ring clearance
        labelBackgroundCornerRadius = 6f * d
        labelBackgroundPaddingH = 6f * d
        labelBackgroundPaddingV = 3f * d
        // Step indicator defaults
        stepIndicatorHeightPx = trackHeightPx * 2.5f
        stepIndicatorWidthPx = 2f * d

        context.theme.obtainStyledAttributes(attrs, R.styleable.FelicitySeekbar, defStyleAttr, 0).apply {
            try {
                if (hasValue(R.styleable.FelicitySeekbar_felicityMin)) {
                    setMinInternal(getFloat(R.styleable.FelicitySeekbar_felicityMin, minProgress))
                }
                if (hasValue(R.styleable.FelicitySeekbar_felicityMax)) {
                    setMaxInternal(getFloat(R.styleable.FelicitySeekbar_felicityMax, maxProgress))
                }
                if (hasValue(R.styleable.FelicitySeekbar_felicityProgress)) {
                    val tv = peekValue(R.styleable.FelicitySeekbar_felicityProgress)
                    progressInternal = when (tv.type) {
                        TypedValue.TYPE_FLOAT -> getFloat(R.styleable.FelicitySeekbar_felicityProgress, minProgress)
                        else -> getFloat(R.styleable.FelicitySeekbar_felicityProgress, minProgress)
                    }
                }
                progressInternal = progressInternal.coerceIn(minProgress, maxProgress)

                trackColor = getColor(R.styleable.FelicitySeekbar_felicityTrackColor, trackColor)
                progressColor = getColor(R.styleable.FelicitySeekbar_felicityProgressColor, progressColor)
                smudgeEnabled = getBoolean(R.styleable.FelicitySeekbar_felicitySmudgeEnabled, smudgeEnabled)
                smudgeRadius = getDimension(R.styleable.FelicitySeekbar_felicitySmudgeRadius, 2f * d)
                smudgeColor = getColor(R.styleable.FelicitySeekbar_felicitySmudgeColor, smudgeColor)
                smudgeOffsetY = getDimension(R.styleable.FelicitySeekbar_felicitySmudgeOffsetY, 0f)
                defaultIndicatorColor = getColor(R.styleable.FelicitySeekbar_felicityDefaultIndicatorColor, defaultIndicatorColor)
                // Label attrs
                val labelsEnabledXml = getBoolean(R.styleable.FelicitySeekbar_felicityLabelsEnabled, false)
                labelTextSize = getDimension(R.styleable.FelicitySeekbar_felicityLabelTextSize, labelTextSize)
                labelTextColor = getColor(R.styleable.FelicitySeekbar_felicityLabelTextColor, labelTextColor)
                labelGapPx = getDimension(R.styleable.FelicitySeekbar_felicityLabelGap, labelGapPx)
                labelBackgroundEnabled = getBoolean(R.styleable.FelicitySeekbar_felicityLabelBackgroundEnabled, labelBackgroundEnabled)
                labelBackgroundColor = getColor(R.styleable.FelicitySeekbar_felicityLabelBackgroundColor, labelBackgroundColor)
                labelBackgroundCornerRadius = getDimension(R.styleable.FelicitySeekbar_felicityLabelBackgroundCornerRadius, labelBackgroundCornerRadius)
                if (labelsEnabledXml) {
                    leftLabelEnabled = true
                    rightLabelEnabled = true
                }
                // Step mode
                stepMode = getBoolean(R.styleable.FelicitySeekbar_felicityStepMode, stepMode)
                stepSize = getInt(R.styleable.FelicitySeekbar_felicityStepSize, stepSize).coerceAtLeast(1)
                useVerticalMode = getBoolean(R.styleable.FelicitySeekbar_felicityUseVerticalMode, useVerticalMode)
            } finally {
                recycle()
            }
        }

        // Seed animated smudge radius from the configured XML value before first paint setup.
        currentSmudgeRadius = smudgeRadius

        thumbPillDrawable = ThumbPillDrawable(if (useVerticalMode) ThumbPillDrawable.Orientation.VERTICAL else ThumbPillDrawable.Orientation.HORIZONTAL)

        // Configure the thumb pill drawable dimensions (dp-based values)
        thumbPillDrawable.ringStrokePx = 3f * d
        thumbPillDrawable.gripLineStrokePx = 1.5f * d

        applyPaintColors()
        setupSmudgeAndShadow()
        applyThemeProps()
        setupLabelPaint()

        // Labels enabled via XML: mark alpha as fully visible; width is resolved cleanly once a provider attaches.
        if (leftLabelEnabled) leftLabelAlpha = 1f
        if (rightLabelEnabled) rightLabelAlpha = 1f

        isClickable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        contentDescription = context.getString(android.R.string.untitled)
        // Ensure no outline-based clipping occurs (elevation/outline providers)
        clipToOutline = false
        clipBounds = null
        outlineProvider = null
    }

    private fun rangeSpan(): Float = (maxProgress - minProgress)

    private fun valueToFraction(value: Float): Float {
        val span = rangeSpan()
        return if (span <= 0f) 0f else (value - minProgress) / span
    }

    private fun fractionToValue(fraction: Float): Float {
        val span = rangeSpan()
        return if (span <= 0f) minProgress else minProgress + (fraction * span)
    }

    fun setProgressColor(@ColorInt color: Int) {
        progressColor = color
        applyPaintColors()
        invalidate()
    }

    private fun applyPaintColors() {
        trackPaint.color = trackColor
        val density = resources.displayMetrics.density
        centerLinePaint.color = if (isInEditMode) Color.DKGRAY else ThemeManager.theme.viewGroupTheme.dividerColor
        centerLinePaint.strokeWidth = 1.5f * density
        centerLinePaint.alpha = 80
        progressPaint.color = progressColor
        // Press ring picks accent color with dynamic alpha
        thumbPressRingPaint.color = progressColor
        thumbPressRingPaint.strokeWidth = pressRingStrokePx
        // Default indicator paint
        defaultIndicatorPaint.color = defaultIndicatorColor
        // Step indicator paint
        stepIndicatorPaint.color = stepIndicatorColor
        // Update pill drawable colors
        thumbPillDrawable.fillColor = progressColor
        thumbPillDrawable.ringColor = if (isInEditMode) Color.WHITE else ThemeManager.theme.viewGroupTheme.backgroundColor
    }

    private fun applyThemeProps() {
        if (isInEditMode.not()) {
            progressColor = ThemeManager.accent.primaryAccentColor
            trackColor = ThemeManager.theme.viewGroupTheme.highlightColor
            smudgeColor = progressColor
            pressRingColor = progressColor
            defaultIndicatorColor = ThemeManager.accent.secondaryAccentColor
            stepIndicatorColor = ThemeManager.theme.viewGroupTheme.backgroundColor
            labelTextColor = ThemeManager.theme.textViewTheme.secondaryTextColor
            labelHighlightColor = ThemeManager.accent.primaryAccentColor
            labelBackgroundColor = ThemeManager.theme.viewGroupTheme.highlightColor
            applyPaintColors()
            applyShadowEffect(AppearancePreferences.isShadowEffectOn(), animate = false)
            setupLabelPaint()
        }
    }

    private fun setupLabelPaint() {
        labelPaint.textSize = labelTextSize
        labelPaint.color = labelTextColor
        labelBgPaint.color = labelBackgroundColor
        if (isInEditMode.not()) {
            TypeFace.getMediumTypeFace(context).let { labelPaint.typeface = it }
        }
    }

    private fun setupSmudgeAndShadow() {
        val smudgeActive = smudgeEnabled && currentSmudgeRadius > 0f
        if (smudgeActive) {
            setLayerType(LAYER_TYPE_SOFTWARE, null)
            smudgePaint.color = smudgeColor
            smudgePaint.setShadowLayer(currentSmudgeRadius, 0f, smudgeOffsetY, smudgeColor)
        } else {
            setLayerType(LAYER_TYPE_NONE, null)
            smudgePaint.clearShadowLayer()
        }
    }

    /**
     * Applies the shadow-effect preference by animating [currentSmudgeRadius] toward its
     * target value (full radius when enabled, zero when disabled). When [animate] is false
     * or the view has not completed its first draw yet, the change is instant.
     *
     * @param enabled whether the smudge/bleed effect should be active.
     * @param animate whether to cross-fade the radius with a [ValueAnimator].
     */
    private fun applyShadowEffect(enabled: Boolean, animate: Boolean) {
        val targetSmudge = if (enabled && smudgeEnabled) smudgeRadius else 0f

        shadowEffectAnimator?.cancel()

        if (!animate || !isLaidOut || !hasDrawnOnce) {
            currentSmudgeRadius = targetSmudge
            setupSmudgeAndShadow()
            invalidate()
            return
        }

        val startSmudge = currentSmudgeRadius
        if (startSmudge == targetSmudge) return

        // Keep the software layer active for the full duration of the animation.
        setLayerType(LAYER_TYPE_SOFTWARE, null)

        shadowEffectAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 400L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                currentSmudgeRadius = startSmudge + (targetSmudge - startSmudge) * t
                setupSmudgeAndShadow()
                invalidate()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    currentSmudgeRadius = targetSmudge
                    setupSmudgeAndShadow()
                    invalidate()
                }
            })
            start()
        }
    }

    fun setOnSeekChangeListener(listener: OnSeekChangeListener?) {
        this.listener = listener
    }

    fun setOnStepSeekChangeListener(listener: OnStepSeekChangeListener?) {
        this.stepListener = listener
    }

    /**
     * Enable or disable step (discrete) mode.
     *
     * In step mode the seekbar:
     *  - Snaps to integer multiples of [stepSize] (from [minProgress]).
     *  - Draws a small tick mark at each step position on the track.
     *  - Emits integer values via [OnStepSeekChangeListener].
     *  - Applies elastic/sticky snap behavior: the thumb sticks to the current step
     *    until the finger drags far enough to release it to the adjacent step.
     */
    fun setStepMode(enabled: Boolean) {
        if (stepMode == enabled) return
        stepMode = enabled
        if (enabled) {
            // Snap current progress to nearest step immediately
            currentStep = progressToNearestStep(progressInternal)
            progressInternal = stepToProgress(currentStep)
        }
        invalidate()
    }

    fun isStepMode(): Boolean = stepMode

    /**
     * Set the step size (in the same units as [minProgress] / [maxProgress]).
     * Must be ≥ 1. Only meaningful when step mode is enabled.
     */
    fun setStepSize(size: Int) {
        stepSize = size.coerceAtLeast(1)
        if (stepMode) {
            currentStep = progressToNearestStep(progressInternal)
            progressInternal = stepToProgress(currentStep)
            invalidate()
        }
    }

    fun getStepSize(): Int = stepSize

    /** Returns the current step index (integer). Only meaningful in step mode. */
    fun getCurrentStep(): Int = if (stepMode) progressToNearestStep(progressInternal) else 0

    /**
     * Programmatically set the step by its integer index.
     * Does nothing when step mode is off.
     */
    fun setStep(step: Int, animate: Boolean = false) {
        if (!stepMode) return
        val target = stepToProgress(step.coerceIn(0, totalSteps()))
        setProgress(target, fromUser = false, animate = animate)
    }

    /** Set the color of step indicator ticks. */
    fun setStepIndicatorColor(@ColorInt color: Int) {
        stepIndicatorColor = color
        stepIndicatorPaint.color = color
        invalidate()
    }

    /** Set the height of step indicator ticks in pixels. */
    fun setStepIndicatorHeight(heightPx: Float) {
        stepIndicatorHeightPx = heightPx.coerceAtLeast(0f)
        invalidate()
    }

    /** Set the width of step indicator ticks in pixels. */
    fun setStepIndicatorWidth(widthPx: Float) {
        stepIndicatorWidthPx = widthPx.coerceAtLeast(0f)
        invalidate()
    }

    /**
     * Animates the thumb back to [minProgress] first, then applies the new max and any
     * [setProgress] call that arrived while the animation was running.
     *
     * On first initialization (before the view has been drawn or had initial progress set),
     * the new max and progress are applied immediately without animation.
     */
    fun setMaxWithReset(max: Float, progress: Float? = null) {
        if (!hasInitialProgressApplied || !isLaidOut || !hasDrawnOnce) {
            pendingMaxAfterReset = null
            pendingProgressAfterReset = null
            isResetAnimationInFlight = false
            setMax(max)
            if (progress != null) {
                setProgress(progress, fromUser = false, animate = false)
            } else {
                hasInitialProgressApplied = true
                refreshCachedLabels()
                invalidate()
            }
            return
        }

        if (getMax() == max) {
            // No change, just apply progress if provided
            if (progress != null) setProgress(progress, fromUser = false, animate = true)
            return
        }

        // Store what we eventually want to apply
        pendingMaxAfterReset = max
        if (progress != null) pendingProgressAfterReset = progress

        // If already at min (or range is trivially small), apply immediately without animation
        val epsilon = (rangeSpan() * 0.001f).coerceAtLeast(0.0001f)
        if (progressInternal <= minProgress + epsilon && !isResetAnimationInFlight) {
            applyPendingMaxAndProgress()
            return
        }

        // If a reset is already running, just update the pending values and let it finish
        if (isResetAnimationInFlight) return

        // Cancel any ongoing progress animation — we're taking full control
        if (springAnimation.isRunning) springAnimation.cancel()
        progressAnimator?.cancel()

        isResetAnimationInFlight = true
        val start = progressInternal
        progressAnimFromUser = false

        progressAnimator = ValueAnimator.ofFloat(start, minProgress).apply {
            duration = 500L
            interpolator = DecelerateInterpolator(1.5F)
            addUpdateListener { anim ->
                // Only write if we're still the authoritative animation (not canceled by another call)
                if (isResetAnimationInFlight) {
                    progressInternal = (anim.animatedValue as Float).coerceIn(minProgress, maxProgress)
                    // Refresh the cached label text so the left label tracks the sweep back to zero.
                    refreshCachedLabels()
                    invalidate()
                }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (isResetAnimationInFlight) {
                        isResetAnimationInFlight = false
                        applyPendingMaxAndProgress()
                    }
                }

                override fun onAnimationCancel(animation: Animator) {
                    isResetAnimationInFlight = false
                }
            })
            start()
        }
    }

    private fun applyPendingMaxAndProgress() {
        val newMax = pendingMaxAfterReset ?: return
        val newProgress = pendingProgressAfterReset
        pendingMaxAfterReset = null
        pendingProgressAfterReset = null

        // Apply new max first — progress is at minProgress so no jump possible
        setMax(newMax)

        // Now animate (or snap) to the desired progress within the new range
        if (newProgress != null) {
            setProgress(newProgress.coerceIn(minProgress, maxProgress), fromUser = false, animate = true)
        } else {
            // Ensure progress is still valid within the new range
            progressInternal = progressInternal.coerceIn(minProgress, maxProgress)
            invalidate()
            listener?.onProgressChanged(this, getProgress(), false)
        }
    }

    fun setMax(max: Float) {
        setMaxInternal(max)
        if (progressInternal > maxProgress) {
            progressInternal = maxProgress
            invalidate()
        }
        if (defaultProgress > maxProgress) {
            defaultProgress = maxProgress
        }
    }

    private fun setMaxInternal(max: Float) {
        maxProgress = max
        if (maxProgress < minProgress) {
            // Keep range valid: shift min down to max
            minProgress = maxProgress
        }
    }

    fun getMax(): Float = maxProgress

    fun setMin(min: Float) {
        setMinInternal(min)
        if (progressInternal < minProgress) {
            progressInternal = minProgress
            invalidate()
        }
        if (defaultProgress < minProgress) {
            defaultProgress = minProgress
        }
    }

    private fun setMinInternal(min: Float) {
        minProgress = min
        if (maxProgress < minProgress) {
            // Keep range valid: raise max up to min
            maxProgress = minProgress
        }
    }

    fun getMin(): Float = minProgress

    // ---------- Step mode helpers ----------

    /** Total number of discrete steps across the range. */
    private fun totalSteps(): Int {
        val range = (maxProgress - minProgress).toInt()
        return if (stepSize <= 0) 0 else range / stepSize
    }

    /** Convert a step index to its absolute progress value. */
    private fun stepToProgress(step: Int): Float =
        (minProgress + step.coerceIn(0, totalSteps()) * stepSize).coerceIn(minProgress, maxProgress)

    /** Convert an absolute progress value to the nearest step index. */
    private fun progressToNearestStep(progress: Float): Int {
        val range = progress - minProgress
        val raw = range / stepSize
        return raw.toInt().coerceIn(0, totalSteps())
    }

    /** Notify step listener when step changes. */
    private fun notifyStepChanged(step: Int, fromUser: Boolean) {
        stepListener?.onStepChanged(this, step, fromUser)
    }

    /**
     * Snap the thumb elastically to [targetStep].
     * Uses a spring so the snap feels physical.
     */
    private fun snapToStep(targetStep: Int, fromUser: Boolean) {
        val targetProgress = stepToProgress(targetStep)
        if (springAnimation.isRunning) springAnimation.cancel()
        progressAnimator?.cancel()
        // Use high-stiffness spring for snappy feel
        springAnimation.spring?.stiffness = SpringForce.STIFFNESS_HIGH
        springAnimation.spring?.dampingRatio = SpringForce.DAMPING_RATIO_LOW_BOUNCY
        animateFromUser = fromUser
        springAnimation.setStartValue(progressInternal)
        springAnimation.animateToFinalPosition(targetProgress)
    }

    /**
     * Compute the visually elastic thumb position during a step-mode drag.
     */
    private fun elasticThumbX(fingerX: Float, left: Float, right: Float): Float {
        val trackWidth = right - left
        if (trackWidth <= 0f || totalSteps() <= 0) return fingerX.coerceIn(left, right)

        val stepWidthPx = trackWidth / totalSteps()
        val stepCentreX = left + currentStep * stepWidthPx
        val delta = fingerX - stepCentreX
        val stickyZone = stepWidthPx * stepStickyFactor

        return if (abs(delta) <= stickyZone) {
            stepCentreX
        } else {
            val beyond = abs(delta) - stickyZone
            val rubberBand = stickyZone + beyond * 0.35f
            stepCentreX + rubberBand * (if (delta > 0) 1f else -1f)
        }
    }

    private fun elasticThumbY(fingerY: Float, bottom: Float, top: Float): Float {
        val trackHeight = bottom - top
        if (trackHeight <= 0f || totalSteps() <= 0) return fingerY.coerceIn(top, bottom)

        val stepHeightPx = trackHeight / totalSteps()
        val stepCentreY = bottom - currentStep * stepHeightPx
        val delta = fingerY - stepCentreY
        val stickyZone = stepHeightPx * stepStickyFactor

        return if (abs(delta) <= stickyZone) {
            stepCentreY
        } else {
            val beyond = abs(delta) - stickyZone
            val rubberBand = stickyZone + beyond * 0.35f
            stepCentreY + rubberBand * (if (delta > 0) 1f else -1f)
        }
    }

    fun setRange(min: Float, max: Float) {
        // Preserve intent even if min>max: collapse to single point at the midpoint after ordering
        if (min <= max) {
            minProgress = min
            maxProgress = max
        } else {
            minProgress = max
            maxProgress = min
        }
        progressInternal = progressInternal.coerceIn(minProgress, maxProgress)
        defaultProgress = defaultProgress.coerceIn(minProgress, maxProgress)
        invalidate()
    }

    fun setProgress(progress: Float, fromUser: Boolean = false, animate: Boolean = false) {
        // If a reset animation is in flight, queue this progress to be applied after max is set.
        if (isResetAnimationInFlight) {
            pendingProgressAfterReset = progress
            return
        }

        // Never animate programmatic initial calls (before first draw or first progress bind)
        val isInitialCall = !fromUser && (!hasInitialProgressApplied || !isLaidOut || !hasDrawnOnce)
        val shouldAnimate = animate && !isInitialCall
        hasInitialProgressApplied = true

        // In step mode, quantize the target to the nearest step
        val rawTarget = progress.coerceIn(minProgress, maxProgress)
        val target = if (stepMode) stepToProgress(progressToNearestStep(rawTarget)) else rawTarget

        if (!shouldAnimate) {
            if (springAnimation.isRunning) springAnimation.cancel()
            progressAnimator?.cancel()
            if (progressInternal == target) {
                // Still notify step if mode just toggled
                if (stepMode) {
                    val step = progressToNearestStep(target)
                    if (step != currentStep) {
                        currentStep = step
                        notifyStepChanged(currentStep, fromUser)
                    }
                }
                if (isInitialCall) {
                    refreshCachedLabels()
                    invalidate()
                }
                return
            }
            progressInternal = target
            if (stepMode) {
                val step = progressToNearestStep(target)
                if (step != currentStep) {
                    currentStep = step
                    notifyStepChanged(currentStep, fromUser)
                }
            }
            refreshCachedLabels()
            invalidate()
            listener?.onProgressChanged(this, getProgress(), fromUser)
        } else {
            animateFromUser = fromUser
            if (springAnimation.isRunning) springAnimation.cancel()
            progressAnimator?.cancel()
            progressAnimFromUser = fromUser
            val start = progressInternal
            if (start == target) {
                // Progress hasn't moved, but the label cache may be stale (e.g. after a
                // song change while paused where both old and new seek position are 0).
                refreshCachedLabels()
                invalidate()
                return
            }
            progressAnimator = ValueAnimator.ofFloat(start, target).apply {
                duration = if (fromUser) 420L else 460L
                interpolator = DecelerateInterpolator()
                addUpdateListener { anim ->
                    progressInternal = (anim.animatedValue as Float).coerceIn(minProgress, maxProgress)
                    if (stepMode) {
                        val step = progressToNearestStep(progressInternal)
                        if (step != currentStep) {
                            currentStep = step
                            notifyStepChanged(currentStep, progressAnimFromUser)
                        }
                    }
                    refreshCachedLabels()
                    invalidate()
                    listener?.onProgressChanged(this@FelicitySeekbar, getProgress(), progressAnimFromUser)
                }
                start()
            }
        }
    }

    fun getProgress(): Float = progressInternal

    fun setDefaultProgress(value: Float) {
        if (value < 0f) {
            // Negative value: disable the default indicator entirely
            hasDefaultSet = false
            defaultIndicatorEnabled = false
            invalidate()
            return
        }
        hasDefaultSet = true
        defaultProgress = value.coerceIn(minProgress, maxProgress)
        invalidate()
    }

    /**
     * Explicitly enable or disable drawing of the default indicator line.
     * When disabled, the indicator will not be drawn regardless of [setDefaultProgress].
     */
    fun setDefaultIndicatorEnabled(enabled: Boolean) {
        defaultIndicatorEnabled = enabled
        invalidate()
    }

    fun isDefaultIndicatorEnabled(): Boolean = defaultIndicatorEnabled

    fun resetToDefault(animate: Boolean = true) {
        setProgress(defaultProgress, fromUser = true, animate = animate)
    }

    // -------- Side label API --------

    private fun shouldAnimateSideLabel(left: Boolean): Boolean {
        if (!isLaidOut || !hasDrawnOnce) return false
        return if (left) hasInitialLeftLabelApplied else hasInitialRightLabelApplied
    }

    private fun markSideLabelApplied(left: Boolean, hasText: Boolean) {
        if (!hasText) return
        if (left) hasInitialLeftLabelApplied = true else hasInitialRightLabelApplied = true
    }

    /** Show or hide the left label with an animation (snaps on first call / before first draw). */
    fun setLeftLabelEnabled(enabled: Boolean) {
        if (leftLabelEnabled == enabled) return
        leftLabelEnabled = enabled
        animateSideLabel(left = true, show = enabled)
    }

    /** Show or hide the right label with an animation (snaps on first call / before first draw). */
    fun setRightLabelEnabled(enabled: Boolean) {
        if (rightLabelEnabled == enabled) return
        rightLabelEnabled = enabled
        animateSideLabel(left = false, show = enabled)
    }

    /** Convenience — enable/disable both sides at once. */
    fun setLabelsEnabled(enabled: Boolean) {
        setLeftLabelEnabled(enabled)
        setRightLabelEnabled(enabled)
    }

    fun isLeftLabelEnabled(): Boolean = leftLabelEnabled
    fun isRightLabelEnabled(): Boolean = rightLabelEnabled

    /**
     * Set the provider for the left-side label.
     * Automatically enables the left label if it isn't already.
     * Pass null to clear the provider and hide the left label.
     */
    fun setLeftLabelProvider(provider: LeftLabelProvider?) {
        leftLabelProvider = provider
        if (provider != null) {
            cachedLeftLabel = provider.getLabel(progressInternal, minProgress, maxProgress)
            if (!leftLabelEnabled) {
                leftLabelEnabled = true
                animateSideLabel(left = true, show = true)
            } else {
                // Already enabled — re-measure and resize if the text width changed
                remeasureSideLabel(left = true)
            }
        } else {
            cachedLeftLabel = null
            leftLabelEnabled = false
            animateSideLabel(left = true, show = false)
        }
        invalidate()
    }

    /**
     * Set the provider for the right-side label.
     * Automatically enables the right label if it isn't already.
     * Pass null to clear the provider and hide the right label.
     */
    fun setRightLabelProvider(provider: RightLabelProvider?) {
        rightLabelProvider = provider
        if (provider != null) {
            cachedRightLabel = provider.getLabel(progressInternal, minProgress, maxProgress)
            if (!rightLabelEnabled) {
                rightLabelEnabled = true
                animateSideLabel(left = false, show = true)
            } else {
                remeasureSideLabel(left = false)
            }
        } else {
            cachedRightLabel = null
            rightLabelEnabled = false
            animateSideLabel(left = false, show = false)
        }
        invalidate()
    }

    /** Refresh cached label strings from providers (call when progress changes). */
    private fun refreshCachedLabels() {
        cachedLeftLabel = leftLabelProvider?.getLabel(progressInternal, minProgress, maxProgress)
        cachedRightLabel = rightLabelProvider?.getLabel(progressInternal, minProgress, maxProgress)
        // Keep the reserved label zone in sync with the text so it never overflows and clips
        if (leftLabelEnabled && leftLabelAnimatedWidth > 0f) remeasureSideLabel(left = true)
        if (rightLabelEnabled && rightLabelAnimatedWidth > 0f) remeasureSideLabel(left = false)
    }

    /** Width of the label zone: text width plus the background pill padding when it is shown. */
    private fun measureTextWidth(text: String?): Float {
        if (text.isNullOrEmpty()) return 0f
        return if (useVerticalMode) {
            val padding = if (labelBackgroundEnabled) labelBackgroundPaddingV * 2f else 0f
            labelPaint.descent() - labelPaint.ascent() + padding
        } else {
            val padding = if (labelBackgroundEnabled) labelBackgroundPaddingH * 2f else 0f
            labelPaint.measureText(text) + padding
        }
    }

    private fun animateSideLabel(left: Boolean, show: Boolean) {
        val currentText = if (left) cachedLeftLabel else cachedRightLabel
        val targetWidth = if (show) measureTextWidth(currentText).coerceAtLeast(1f) else 0f
        val targetAlpha = if (show) 1f else 0f

        // Snap immediately before first draw or on the first label bind to avoid per-frame requestLayout() on open
        if (!shouldAnimateSideLabel(left)) {
            if (left) {
                leftLabelWidthAnimator?.cancel()
                leftLabelAlphaAnimator?.cancel()
                leftLabelAnimatedWidth = targetWidth
                leftLabelAlpha = targetAlpha
            } else {
                rightLabelWidthAnimator?.cancel()
                rightLabelAlphaAnimator?.cancel()
                rightLabelAnimatedWidth = targetWidth
                rightLabelAlpha = targetAlpha
            }
            if (show) markSideLabelApplied(left, !currentText.isNullOrEmpty())
            requestLayout()
            invalidate()
            return
        }

        val currentWidth = if (left) leftLabelAnimatedWidth else rightLabelAnimatedWidth
        val currentAlpha = if (left) leftLabelAlpha else rightLabelAlpha

        // Width animator
        val widthAnim = ValueAnimator.ofFloat(currentWidth, targetWidth).apply {
            duration = 300L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val v = anim.animatedValue as Float
                if (left) leftLabelAnimatedWidth = v else rightLabelAnimatedWidth = v
                requestLayout()
                invalidate()
            }
        }

        // Alpha animator
        val alphaAnim = ValueAnimator.ofFloat(currentAlpha, targetAlpha).apply {
            duration = 250L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val v = anim.animatedValue as Float
                if (left) leftLabelAlpha = v else rightLabelAlpha = v
                invalidate()
            }
        }

        if (left) {
            leftLabelWidthAnimator?.cancel()
            leftLabelAlphaAnimator?.cancel()
            leftLabelWidthAnimator = widthAnim
            leftLabelAlphaAnimator = alphaAnim
        } else {
            rightLabelWidthAnimator?.cancel()
            rightLabelAlphaAnimator?.cancel()
            rightLabelWidthAnimator = widthAnim
            rightLabelAlphaAnimator = alphaAnim
        }

        widthAnim.start()
        alphaAnim.start()
    }

    /** Re-animate to the new measured width if text content changed while already visible. */
    private fun remeasureSideLabel(left: Boolean) {
        val text = if (left) cachedLeftLabel else cachedRightLabel
        val newWidth = measureTextWidth(text).coerceAtLeast(1f)
        val currentWidth = if (left) leftLabelAnimatedWidth else rightLabelAnimatedWidth
        if (newWidth == currentWidth) {
            markSideLabelApplied(left, !text.isNullOrEmpty())
            return
        }

        // Snap immediately before first draw or on first label bind
        if (!shouldAnimateSideLabel(left)) {
            if (left) {
                leftLabelWidthAnimator?.cancel()
                leftLabelAnimatedWidth = newWidth
            } else {
                rightLabelWidthAnimator?.cancel()
                rightLabelAnimatedWidth = newWidth
            }
            markSideLabelApplied(left, !text.isNullOrEmpty())
            requestLayout()
            invalidate()
            return
        }

        val widthAnim = ValueAnimator.ofFloat(currentWidth, newWidth).apply {
            duration = 200L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val v = anim.animatedValue as Float
                if (left) leftLabelAnimatedWidth = v else rightLabelAnimatedWidth = v
                requestLayout()
                invalidate()
            }
        }

        if (left) {
            leftLabelWidthAnimator?.cancel()
            leftLabelWidthAnimator = widthAnim
        } else {
            rightLabelWidthAnimator?.cancel()
            rightLabelWidthAnimator = widthAnim
        }
        widthAnim.start()
    }

    /**
     * Show or hide the solid background pill drawn behind each label.
     * The pill uses [labelBackgroundColor] which defaults to the theme highlight color.
     */
    fun setLabelBackgroundEnabled(enabled: Boolean) {
        if (labelBackgroundEnabled == enabled) return
        labelBackgroundEnabled = enabled
        if (leftLabelEnabled && leftLabelAnimatedWidth > 0f) remeasureSideLabel(left = true)
        if (rightLabelEnabled && rightLabelAnimatedWidth > 0f) remeasureSideLabel(left = false)
        invalidate()
    }

    fun isLabelBackgroundEnabled(): Boolean = labelBackgroundEnabled

    /** Override the label background fill color. */
    fun setLabelBackgroundColor(@ColorInt color: Int) {
        labelBackgroundColor = color
        labelBgPaint.color = color
        setLabelBackgroundEnabled(true)
        invalidate()
    }

    /** Override the label text color. */
    fun setLabelTextColor(@ColorInt color: Int) {
        labelTextColor = color
        invalidate()
    }

    /** Override the highlighted label text color. */
    fun setLabelHighlightColor(@ColorInt color: Int) {
        labelHighlightColor = color
        invalidate()
    }

    /** Override the label background corner radius in pixels. */
    fun setLabelBackgroundCornerRadius(radiusPx: Float) {
        labelBackgroundCornerRadius = radiusPx.coerceAtLeast(0f)
        invalidate()
    }

    /**
     * Set the extra gap in pixels added between the label text's right edge and the thumb's
     * left edge (at position 0). The mandatory minimum is always enforced:
     *   minimum = thumb half-width + press-ring outset
     * This value is an *extra* cushion on top of that minimum.
     * Default is 8dp.
     */
    fun setLabelGap(gapPx: Float) {
        labelGapPx = gapPx.coerceAtLeast(0f)
        requestLayout()
        invalidate()
    }

    fun getLabelGap(): Float = labelGapPx

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val baseSize = max(trackHeightPx, thumbRadiusPx * 2f) + (pressRingTotalOutset() * 2f)
        val blur = if (smudgeEnabled) (smudgeRadius + abs(smudgeOffsetY)) else 0f
        val desiredSize = (baseSize + blur * 2f).toInt()

        val startReserve = if (leftLabelAnimatedWidth > 0f) totalLabelReserve(leftLabelAnimatedWidth).toInt() else 0
        val endReserve = if (rightLabelAnimatedWidth > 0f) totalLabelReserve(rightLabelAnimatedWidth).toInt() else 0

        if (useVerticalMode) {
            val resolvedWidth = resolveSize(desiredSize + paddingLeft + paddingRight, widthMeasureSpec)
            val resolvedHeight = resolveSize(suggestedMinimumHeight + paddingTop + paddingBottom + startReserve + endReserve, heightMeasureSpec)
            setMeasuredDimension(resolvedWidth, resolvedHeight)
        } else {
            val resolvedWidth = resolveSize(suggestedMinimumWidth + paddingLeft + paddingRight + startReserve + endReserve, widthMeasureSpec)
            val resolvedHeight = resolveSize(desiredSize + paddingTop + paddingBottom, heightMeasureSpec)
            setMeasuredDimension(resolvedWidth, resolvedHeight)
        }
    }

    private fun horizontalOutset(): Float = max(if (smudgeEnabled) smudgeRadius else 0f, pressRingTotalOutset())

    /**
     * The minimum gap between label text and the nearest edge of the thumb when the
     * thumb is at position 0 (left label) or max (right label).
     */
    private fun mandatoryLabelClearance(): Float {
        return thumbWidthPx / 2f + pressRingTotalOutset() + labelGapPx
    }

    /**
     * Total horizontal space to reserve for one label on its side.
     * = text width + mandatory clearance (thumb half + ring + extra gap)
     */
    private fun totalLabelReserve(textWidth: Float): Float = textWidth + mandatoryLabelClearance()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val hOut = horizontalOutset()
        val baseSafeInset = thumbWidthPx / 2f
        val leftTotalReserve = if (leftLabelAnimatedWidth > 0f) totalLabelReserve(leftLabelAnimatedWidth) else 0f
        val rightTotalReserve = if (rightLabelAnimatedWidth > 0f) totalLabelReserve(rightLabelAnimatedWidth) else 0f

        if (useVerticalMode) {
            val bottom = if (leftTotalReserve > 0f) {
                height - paddingBottom - hOut - leftTotalReserve
            } else {
                height - paddingBottom - hOut - baseSafeInset
            }
            val top = if (rightTotalReserve > 0f) {
                paddingTop + hOut + rightTotalReserve
            } else {
                paddingTop + hOut + baseSafeInset
            }

            if (top >= bottom) return
            val centerX = width / 2f + if (smudgeEnabled) smudgeOffsetY else 0f
            val trackRadius = trackHeightPx / 2f
            trackRect.set(centerX - trackRadius, top, centerX + trackRadius, bottom)

            val clampedFraction = valueToFraction(progressInternal).coerceIn(0f, 1f)
            val progressTop = bottom - (bottom - top) * clampedFraction

            val anchorFraction = if (dualMode) 0.5f else 0f
            val anchorTop = bottom - (bottom - top) * anchorFraction
            val pTop = if (dualMode) minOf(anchorTop, progressTop) else progressTop
            val pBottom = if (dualMode) maxOf(anchorTop, progressTop) else bottom

            if (smudgeEnabled && currentSmudgeRadius > 0f && pTop < pBottom) {
                smudgeRect.set(trackRect.left, pTop, trackRect.right, pBottom)
                canvas.drawRoundRect(smudgeRect, trackRadius, trackRadius, smudgePaint)
            }
            canvas.drawRoundRect(trackRect, trackRadius, trackRadius, trackPaint)
            if (pTop < pBottom) {
                progressRect.set(trackRect.left, pTop, trackRect.right, pBottom)
                canvas.drawRoundRect(progressRect, trackRadius, trackRadius, progressPaint)
            }

            if (dualMode) {
                val lineHalfW = thumbWidthPx / 3f
                canvas.drawLine(centerX - lineHalfW, anchorTop, centerX + lineHalfW, anchorTop, centerLinePaint)
            }

            // Default indicator
            val indicatorEpsilon = (rangeSpan() * 0.001f).coerceAtLeast(0.0001f)
            if (hasDefaultSet && defaultIndicatorEnabled && (defaultProgress - minProgress) > indicatorEpsilon) {
                val df = valueToFraction(defaultProgress).coerceIn(0f, 1f)
                val dy = bottom - (bottom - top) * df
                val halfW = defaultIndicatorWidthPx / 2f
                defaultIndicatorRect.set(trackRect.left, dy - halfW, trackRect.right, dy + halfW)
                defaultIndicatorPaint.color = defaultIndicatorColor
                canvas.drawRoundRect(defaultIndicatorRect, halfW, halfW, defaultIndicatorPaint)
            }

            // Step indicators
            if (stepMode && stepIndicatorHeightPx > 0f && totalSteps() > 0) {
                val steps = totalSteps()
                val trackHeight = bottom - top
                val halfTickH = (stepIndicatorWidthPx / 2f).coerceAtLeast(1f)
                val tickHalf = stepIndicatorHeightPx / 2f
                val tickLeft = centerX - tickHalf
                val tickRight = centerX + tickHalf
                for (i in 0..steps) {
                    val tickY = bottom - trackHeight * (i.toFloat() / steps)
                    val fraction = i.toFloat() / steps
                    val isPassed = fraction <= clampedFraction
                    stepIndicatorPaint.color = if (isPassed) {
                        (stepIndicatorColor and 0x00FFFFFF) or (0xCC shl 24)
                    } else {
                        (stepIndicatorColor and 0x00FFFFFF) or (0x99 shl 24)
                    }
                    stepIndicatorRect.set(tickLeft, tickY - halfTickH, tickRight, tickY + halfTickH)
                    canvas.drawRoundRect(stepIndicatorRect, halfTickH, halfTickH, stepIndicatorPaint)
                }
            }

            // Thumb
            val thumbCy = if (stepMode && isDragging && stepDragRawX != 0f) {
                elasticThumbY(stepDragRawX, bottom, top)
            } else {
                progressTop
            }
            val cx = trackRect.centerX()
            val halfH = thumbWidthPx / 2f
            val halfW = thumbRadiusPx

            if (pressRingProgress > 0f) {
                val extra = pressRingOutsetPx * pressRingProgress
                thumbPressRingRect.set(cx - halfW - extra, thumbCy - halfH - extra, cx + halfW + extra, thumbCy + halfH + extra)
                val pressRingCornerR = 100f + extra
                val alpha = (0.35f * pressRingProgress * 255).toInt().coerceIn(0, 255)
                thumbPressRingPaint.color = (pressRingColor and 0x00FFFFFF) or (alpha shl 24)
                thumbPressRingPaint.strokeWidth = pressRingStrokePx
                canvas.drawRoundRect(thumbPressRingRect, pressRingCornerR, pressRingCornerR, thumbPressRingPaint)
            }

            thumbPillDrawable.setBoundsF(cx - halfW, thumbCy - halfH, cx + halfW, thumbCy + halfH)
            thumbPillDrawable.draw(canvas)

            // Labels
            val fontHeight = labelPaint.descent() - labelPaint.ascent()
            val textOffset = (labelPaint.ascent() + labelPaint.descent()) / 2f

            val isHighlighted = isDragging || (if (dualMode) abs(clampedFraction - 0.5f) > 0.005f else clampedFraction > 0.005f)
            labelPaint.color = if (isHighlighted) labelHighlightColor else labelTextColor

            if (leftLabelAlpha > 0f && leftLabelAnimatedWidth > 0f) {
                val text = cachedLeftLabel
                if (!text.isNullOrEmpty()) {
                    val alpha = (leftLabelAlpha * 255f).toInt().coerceIn(0, 255)
                    val bottomLabelCy = height - paddingBottom - hOut - leftLabelAnimatedWidth / 2f
                    val textHalfW = labelPaint.measureText(text) / 2f
                    if (labelBackgroundEnabled) {
                        labelBgPaint.color = (labelBackgroundColor and 0x00FFFFFF) or (alpha shl 24)
                        labelBgRect.set(
                                centerX - textHalfW - labelBackgroundPaddingH,
                                bottomLabelCy - fontHeight / 2f - labelBackgroundPaddingV,
                                centerX + textHalfW + labelBackgroundPaddingH,
                                bottomLabelCy + fontHeight / 2f + labelBackgroundPaddingV
                        )
                        canvas.drawRoundRect(labelBgRect, labelBackgroundCornerRadius, labelBackgroundCornerRadius, labelBgPaint)
                    }
                    labelPaint.alpha = alpha
                    canvas.drawText(text, centerX, bottomLabelCy - textOffset, labelPaint)
                }
            }

            if (rightLabelAlpha > 0f && rightLabelAnimatedWidth > 0f) {
                val text = cachedRightLabel
                if (!text.isNullOrEmpty()) {
                    val alpha = (rightLabelAlpha * 255f).toInt().coerceIn(0, 255)
                    val topLabelCy = paddingTop + hOut + rightLabelAnimatedWidth / 2f
                    val textHalfW = labelPaint.measureText(text) / 2f
                    if (labelBackgroundEnabled) {
                        labelBgPaint.color = (labelBackgroundColor and 0x00FFFFFF) or (alpha shl 24)
                        labelBgRect.set(
                                centerX - textHalfW - labelBackgroundPaddingH,
                                topLabelCy - fontHeight / 2f - labelBackgroundPaddingV,
                                centerX + textHalfW + labelBackgroundPaddingH,
                                topLabelCy + fontHeight / 2f + labelBackgroundPaddingV
                        )
                        canvas.drawRoundRect(labelBgRect, labelBackgroundCornerRadius, labelBackgroundCornerRadius, labelBgPaint)
                    }
                    labelPaint.alpha = alpha
                    canvas.drawText(text, centerX, topLabelCy - textOffset, labelPaint)
                }
            }
        } else {
            val left = if (leftTotalReserve > 0f) {
                paddingLeft.toFloat() + hOut + leftTotalReserve
            } else {
                paddingLeft.toFloat() + hOut + baseSafeInset
            }
            val right = if (rightTotalReserve > 0f) {
                (width - paddingRight).toFloat() - hOut - rightTotalReserve
            } else {
                (width - paddingRight).toFloat() - hOut - baseSafeInset
            }

            if (right <= left) return
            val centerY = height / 2f + if (smudgeEnabled) smudgeOffsetY else 0f
            val trackRadius = trackHeightPx / 2f
            trackRect.set(left, centerY - trackRadius, right, centerY + trackRadius)

            val clampedFraction = valueToFraction(progressInternal).coerceIn(0f, 1f)
            val progressRight = left + (right - left) * clampedFraction

            val anchorFraction = if (dualMode) 0.5f else 0f
            val anchorRight = left + (right - left) * anchorFraction
            val pLeft = if (dualMode) minOf(anchorRight, progressRight) else left
            val pRight = if (dualMode) maxOf(anchorRight, progressRight) else progressRight

            if (smudgeEnabled && currentSmudgeRadius > 0f && pRight > pLeft) {
                smudgeRect.set(pLeft, trackRect.top, pRight, trackRect.bottom)
                canvas.drawRoundRect(smudgeRect, trackRadius, trackRadius, smudgePaint)
            }
            canvas.drawRoundRect(trackRect, trackRadius, trackRadius, trackPaint)
            if (pRight > pLeft) {
                progressRect.set(pLeft, trackRect.top, pRight, trackRect.bottom)
                canvas.drawRoundRect(progressRect, trackRadius, trackRadius, progressPaint)
            }

            if (dualMode) {
                val lineHalfH = thumbWidthPx / 3f
                canvas.drawLine(anchorRight, centerY - lineHalfH, anchorRight, centerY + lineHalfH, centerLinePaint)
            }

            // Default indicator
            val indicatorEpsilon = (rangeSpan() * 0.001f).coerceAtLeast(0.0001f)
            if (hasDefaultSet && defaultIndicatorEnabled && (defaultProgress - minProgress) > indicatorEpsilon) {
                val df = valueToFraction(defaultProgress).coerceIn(0f, 1f)
                val dx = left + (right - left) * df
                val halfW = defaultIndicatorWidthPx / 2f
                defaultIndicatorRect.set(dx - halfW, trackRect.top, dx + halfW, trackRect.bottom)
                defaultIndicatorPaint.color = defaultIndicatorColor
                canvas.drawRoundRect(defaultIndicatorRect, halfW, halfW, defaultIndicatorPaint)
            }

            // Step indicators — draw small tick marks at each step position
            if (stepMode && stepIndicatorHeightPx > 0f && totalSteps() > 0) {
                val steps = totalSteps()
                val trackWidth = right - left
                val halfTickW = (stepIndicatorWidthPx / 2f).coerceAtLeast(1f)
                val tickHalf = stepIndicatorHeightPx / 2f
                val tickTop = centerY - tickHalf
                val tickBottom = centerY + tickHalf
                for (i in 0..steps) {
                    val tickX = left + trackWidth * (i.toFloat() / steps)
                    val fraction = i.toFloat() / steps
                    val isPassed = fraction <= clampedFraction
                    stepIndicatorPaint.color = if (isPassed) {
                        (stepIndicatorColor and 0x00FFFFFF) or (0xCC shl 24)
                    } else {
                        (stepIndicatorColor and 0x00FFFFFF) or (0x99 shl 24)
                    }

                    stepIndicatorRect.set(tickX - halfTickW, tickTop, tickX + halfTickW, tickBottom)
                    canvas.drawRoundRect(stepIndicatorRect, halfTickW, halfTickW, stepIndicatorPaint)
                }
            }

            // Thumb — in step mode during drag, render elastic offset from current step
            val thumbCx = if (stepMode && isDragging && stepDragRawX != 0f) {
                elasticThumbX(stepDragRawX, left, right)
            } else {
                progressRight
            }
            val cy = trackRect.centerY()
            val halfW = thumbWidthPx / 2f
            val halfH = thumbRadiusPx

            // Draw the faint press-ring outline before the thumb so the pill renders on top
            if (pressRingProgress > 0f) {
                val extra = pressRingOutsetPx * pressRingProgress
                thumbPressRingRect.set(thumbCx - halfW - extra, cy - halfH - extra, thumbCx + halfW + extra, cy + halfH + extra)
                val pressRingCornerR = 100f + extra
                val alpha = (0.35f * pressRingProgress * 255).toInt().coerceIn(0, 255)
                thumbPressRingPaint.color = (pressRingColor and 0x00FFFFFF) or (alpha shl 24)
                thumbPressRingPaint.strokeWidth = pressRingStrokePx
                canvas.drawRoundRect(thumbPressRingRect, pressRingCornerR, pressRingCornerR, thumbPressRingPaint)
            }

            // Draw the unified horizontal pill thumb
            thumbPillDrawable.setBoundsF(thumbCx - halfW, cy - halfH, thumbCx + halfW, cy + halfH)
            thumbPillDrawable.draw(canvas)

            // ---- Draw side labels ----
            val textY = centerY - ((labelPaint.ascent() + labelPaint.descent()) / 2f)
            val fontHalfHeight = (labelPaint.descent() - labelPaint.ascent()) / 2f

            val isHighlighted = isDragging || (if (dualMode) abs(clampedFraction - 0.5f) > 0.005f else clampedFraction > 0.005f)
            labelPaint.color = if (isHighlighted) labelHighlightColor else labelTextColor

            if (leftLabelAlpha > 0f && leftLabelAnimatedWidth > 0f) {
                val text = cachedLeftLabel
                if (!text.isNullOrEmpty()) {
                    val alpha = (leftLabelAlpha * 255f).toInt().coerceIn(0, 255)
                    val leftLabelCx = paddingLeft.toFloat() + hOut + leftLabelAnimatedWidth / 2f
                    if (labelBackgroundEnabled) {
                        val textHalfW = labelPaint.measureText(text) / 2f
                        labelBgPaint.color = (labelBackgroundColor and 0x00FFFFFF) or (alpha shl 24)
                        labelBgRect.set(
                                leftLabelCx - textHalfW - labelBackgroundPaddingH,
                                centerY - fontHalfHeight - labelBackgroundPaddingV,
                                leftLabelCx + textHalfW + labelBackgroundPaddingH,
                                centerY + fontHalfHeight + labelBackgroundPaddingV
                        )
                        canvas.drawRoundRect(labelBgRect, labelBackgroundCornerRadius, labelBackgroundCornerRadius, labelBgPaint)
                    }
                    labelPaint.alpha = alpha
                    canvas.drawText(text, leftLabelCx, textY, labelPaint)
                }
            }

            if (rightLabelAlpha > 0f && rightLabelAnimatedWidth > 0f) {
                val text = cachedRightLabel
                if (!text.isNullOrEmpty()) {
                    val alpha = (rightLabelAlpha * 255f).toInt().coerceIn(0, 255)
                    val rightLabelCx = (width - paddingRight).toFloat() - hOut - rightLabelAnimatedWidth / 2f
                    if (labelBackgroundEnabled) {
                        val textHalfW = labelPaint.measureText(text) / 2f
                        labelBgPaint.color = (labelBackgroundColor and 0x00FFFFFF) or (alpha shl 24)
                        labelBgRect.set(
                                rightLabelCx - textHalfW - labelBackgroundPaddingH,
                                centerY - fontHalfHeight - labelBackgroundPaddingV,
                                rightLabelCx + textHalfW + labelBackgroundPaddingH,
                                centerY + fontHalfHeight + labelBackgroundPaddingV
                        )
                        canvas.drawRoundRect(labelBgRect, labelBackgroundCornerRadius, labelBackgroundCornerRadius, labelBgPaint)
                    }
                    labelPaint.alpha = alpha
                    canvas.drawText(text, rightLabelCx, textY, labelPaint)
                }
            }
        }

        hasDrawnOnce = true
    }

    @Suppress("UnnecessaryVariable")
    private fun isPointOnThumb(x: Float, y: Float): Boolean {
        val hOut = horizontalOutset()
        val baseSafeInset = thumbWidthPx / 2f
        if (useVerticalMode) {
            val bottom = if (leftLabelAnimatedWidth > 0f) {
                height - paddingBottom - hOut - totalLabelReserve(leftLabelAnimatedWidth)
            } else {
                height - paddingBottom - hOut - baseSafeInset
            }
            val top = if (rightLabelAnimatedWidth > 0f) {
                paddingTop + hOut + totalLabelReserve(rightLabelAnimatedWidth)
            } else {
                paddingTop + hOut + baseSafeInset
            }
            if (top >= bottom) return false
            val progressY = bottom - (bottom - top) * valueToFraction(progressInternal).coerceIn(0f, 1f)
            val cx = width / 2f + if (smudgeEnabled) smudgeOffsetY else 0f
            val dx = x - cx
            val dy = y - progressY
            val halfW = thumbRadiusPx
            val halfH = thumbWidthPx / 2f
            val cornerR = min(halfH, halfW)
            val bodyHalfH = max(0f, halfH - cornerR)
            if (abs(dx) <= halfW && abs(dy) <= bodyHalfH) return true
            val dty = dy - (-bodyHalfH)
            val dby = dy - bodyHalfH
            return (dx * dx + dty * dty <= cornerR * cornerR) || (dx * dx + dby * dby <= cornerR * cornerR)
        } else {
            val left = if (leftLabelAnimatedWidth > 0f) {
                paddingLeft.toFloat() + hOut + totalLabelReserve(leftLabelAnimatedWidth)
            } else {
                paddingLeft.toFloat() + hOut + baseSafeInset
            }
            val right = if (rightLabelAnimatedWidth > 0f) {
                (width - paddingRight).toFloat() - hOut - totalLabelReserve(rightLabelAnimatedWidth)
            } else {
                (width - paddingRight).toFloat() - hOut - baseSafeInset
            }
            if (right <= left) return false
            val progressX = left + (right - left) * valueToFraction(progressInternal).coerceIn(0f, 1f)
            val cy = height / 2f + if (smudgeEnabled) smudgeOffsetY else 0f
            val dx = x - progressX
            val dy = y - cy
            val halfH = thumbRadiusPx
            val halfW = thumbWidthPx / 2f

            // Always pill hit-test: rectangular center body + two semicircular end caps
            val cornerR = min(halfH, halfW)
            val bodyHalfW = max(0f, halfW - cornerR)
            if (abs(dx) <= bodyHalfW && abs(dy) <= halfH) return true
            val dlx = dx - (-bodyHalfW)
            val drx = dx - bodyHalfW
            return (dlx * dlx + dy * dy <= cornerR * cornerR) || (drx * drx + dy * dy <= cornerR * cornerR)
        }
    }

    private fun startPressRing(show: Boolean) {
        val target = if (show) 1f else 0f
        if (pressRingProgress == target) return
        pressRingAnimator?.cancel()
        pressRingAnimator = ValueAnimator.ofFloat(pressRingProgress, target).apply {
            duration = if (show) 160 else 200
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                pressRingProgress = anim.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // First pass events to gesture detector to catch double-tap
        consumedDoubleTap = false
        gestureDetector.onTouchEvent(event)
        if (consumedDoubleTap) {
            // Avoid triggering drag/tap behaviors for this gesture
            isDragging = false
            startPressRing(false)
            invalidate()
            return true
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!isEnabled) return false
                parent?.requestDisallowInterceptTouchEvent(true)
                isDragging = true
                downX = event.x
                downY = event.y
                downOnThumb = isPointOnThumb(downX, downY)
                if (downOnThumb) {
                    startPressRing(true)
                } else {
                    val hOut2 = horizontalOutset()
                    val baseSafeInset2 = thumbWidthPx / 2f
                    if (useVerticalMode) {
                        val bottom = if (leftLabelAnimatedWidth > 0f) {
                            height - paddingBottom - hOut2 - totalLabelReserve(leftLabelAnimatedWidth)
                        } else {
                            height - paddingBottom - hOut2 - baseSafeInset2
                        }
                        val top = if (rightLabelAnimatedWidth > 0f) {
                            paddingTop + hOut2 + totalLabelReserve(rightLabelAnimatedWidth)
                        } else {
                            paddingTop + hOut2 + baseSafeInset2
                        }
                        if (stepMode && totalSteps() > 0) {
                            val clamped = min(max(event.y, top), bottom)
                            val fraction = if (bottom > top) (bottom - clamped) / (bottom - top) else 0f
                            val newProgress = fractionToValue(fraction).coerceIn(minProgress, maxProgress)
                            val tappedStep = progressToNearestStep(newProgress)
                            if (tappedStep != currentStep) {
                                currentStep = tappedStep
                                snapToStep(currentStep, fromUser = true)
                                notifyStepChanged(currentStep, true)
                            }
                            stepDragRawX = event.y.coerceIn(top, bottom)
                        } else {
                            val clamped = min(max(event.y, top), bottom)
                            val fraction = if (bottom > top) (bottom - clamped) / (bottom - top) else 0f
                            val newProgress = fractionToValue(fraction).coerceIn(minProgress, maxProgress)
                            setProgress(newProgress, fromUser = true, animate = true)
                        }
                    } else {
                        val tapLeft = if (leftLabelAnimatedWidth > 0f) {
                            paddingLeft.toFloat() + hOut2 + totalLabelReserve(leftLabelAnimatedWidth)
                        } else {
                            paddingLeft.toFloat() + hOut2 + baseSafeInset2
                        }
                        val tapRight = if (rightLabelAnimatedWidth > 0f) {
                            (width - paddingRight).toFloat() - hOut2 - totalLabelReserve(rightLabelAnimatedWidth)
                        } else {
                            (width - paddingRight).toFloat() - hOut2 - baseSafeInset2
                        }
                        if (stepMode && totalSteps() > 0) {
                            val clamped = min(max(event.x, tapLeft), tapRight)
                            val fraction = if (tapRight > tapLeft) (clamped - tapLeft) / (tapRight - tapLeft) else 0f
                            val newProgress = fractionToValue(fraction).coerceIn(minProgress, maxProgress)
                            val tappedStep = progressToNearestStep(newProgress)
                            if (tappedStep != currentStep) {
                                currentStep = tappedStep
                                snapToStep(currentStep, fromUser = true)
                                notifyStepChanged(currentStep, true)
                            }
                            stepDragRawX = event.x.coerceIn(tapLeft, tapRight)
                        } else {
                            val clamped = min(max(event.x, tapLeft), tapRight)
                            val fraction = if (tapRight > tapLeft) (clamped - tapLeft) / (tapRight - tapLeft) else 0f
                            val newProgress = fractionToValue(fraction).coerceIn(minProgress, maxProgress)
                            setProgress(newProgress, fromUser = true, animate = true)
                        }
                    }
                }
                if (stepMode) {
                    // init drag raw pos so elastic works from first move
                    stepDragRawX = if (useVerticalMode) event.y else event.x
                }
                listener?.onStartTrackingTouch(this)
                stepListener?.onStartTrackingTouch(this)
                performClick()
                return true
            }
            MotionEvent.ACTION_MOVE -> if (isDragging) {
                updateFromTouch(event.x, event.y, true)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isDragging) {
                    isDragging = false
                    if (stepMode) {
                        // Spring-snap the thumb precisely to the current step on release
                        stepDragRawX = 0f
                        snapToStep(currentStep, fromUser = true)
                        notifyStepChanged(currentStep, true)
                        stepListener?.onStopTrackingTouch(this)
                    }
                    listener?.onStopTrackingTouch(this)
                }
                if (downOnThumb) startPressRing(false)
                downOnThumb = false
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun updateFromTouch(x: Float, y: Float, fromUser: Boolean) {
        val hOut = horizontalOutset()
        val baseSafeInset = thumbWidthPx / 2f
        if (useVerticalMode) {
            val bottom = if (leftLabelAnimatedWidth > 0f) {
                height - paddingBottom - hOut - totalLabelReserve(leftLabelAnimatedWidth)
            } else {
                height - paddingBottom - hOut - baseSafeInset
            }
            val top = if (rightLabelAnimatedWidth > 0f) {
                paddingTop + hOut + totalLabelReserve(rightLabelAnimatedWidth)
            } else {
                paddingTop + hOut + baseSafeInset
            }
            if (top >= bottom) return

            if (stepMode && totalSteps() > 0) {
                stepDragRawX = y.coerceIn(top, bottom)

                val trackHeight = bottom - top
                val steps = totalSteps()
                val stepHeightPx = trackHeight / steps

                val stepCentreY = bottom - currentStep * stepHeightPx
                val releaseThreshold = stepHeightPx * (stepStickyFactor + 0.1f)

                val delta = y - stepCentreY
                if (abs(delta) >= releaseThreshold) {
                    val newStep = if (delta < 0) (currentStep + 1).coerceAtMost(steps)
                    else (currentStep - 1).coerceAtLeast(0)
                    if (newStep != currentStep) {
                        currentStep = newStep
                        val targetProgress = stepToProgress(currentStep)
                        if (springAnimation.isRunning) springAnimation.cancel()
                        progressAnimator?.cancel()
                        progressInternal = targetProgress
                        refreshCachedLabels()
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        listener?.onProgressChanged(this, getProgress(), fromUser)
                        notifyStepChanged(currentStep, fromUser)
                    }
                }
                invalidate()
            } else {
                val clamped = min(max(y, top), bottom)
                val fraction = if (bottom > top) (bottom - clamped) / (bottom - top) else 0f
                val newProgress = fractionToValue(fraction).coerceIn(minProgress, maxProgress)
                setProgress(newProgress, fromUser, animate = false)
            }
        } else {
            val left = if (leftLabelAnimatedWidth > 0f) {
                paddingLeft.toFloat() + hOut + totalLabelReserve(leftLabelAnimatedWidth)
            } else {
                paddingLeft.toFloat() + hOut + baseSafeInset
            }
            val right = if (rightLabelAnimatedWidth > 0f) {
                (width - paddingRight).toFloat() - hOut - totalLabelReserve(rightLabelAnimatedWidth)
            } else {
                (width - paddingRight).toFloat() - hOut - baseSafeInset
            }
            if (right <= left) return

            if (stepMode && totalSteps() > 0) {
                // Track raw finger for elastic rendering
                stepDragRawX = x.coerceIn(left, right)

                val trackWidth = right - left
                val steps = totalSteps()
                val stepWidthPx = trackWidth / steps

                // Current step centre x
                val stepCentreX = left + currentStep * stepWidthPx

                // Distance from step center at which we release to adjacent step
                val releaseThreshold = stepWidthPx * (stepStickyFactor + 0.1f)

                val delta = x - stepCentreX
                if (abs(delta) >= releaseThreshold) {
                    val newStep = if (delta > 0) (currentStep + 1).coerceAtMost(steps)
                    else (currentStep - 1).coerceAtLeast(0)
                    if (newStep != currentStep) {
                        currentStep = newStep
                        val targetProgress = stepToProgress(currentStep)
                        // Silently update internal progress (no animation yet; snap springs on UP)
                        if (springAnimation.isRunning) springAnimation.cancel()
                        progressAnimator?.cancel()
                        progressInternal = targetProgress
                        refreshCachedLabels()
                        // Haptic click per step
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        listener?.onProgressChanged(this, getProgress(), fromUser)
                        notifyStepChanged(currentStep, fromUser)
                    }
                }

                // Always redraw for elastic visual
                invalidate()
            } else {
                val clamped = min(max(x, left), right)
                val fraction = (clamped - left) / (right - left)
                val newProgress = fractionToValue(fraction).coerceIn(minProgress, maxProgress)
                setProgress(newProgress, fromUser, animate = false)
            }
        }
    }

    // Configure default indicator color
    fun setDefaultIndicatorColor(@ColorInt color: Int) {
        defaultIndicatorColor = color
        defaultIndicatorPaint.color = color
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (isInEditMode.not()) {
            registerSharedPreferenceChangeListener()
            ThemeManager.addListener(this)
        }
    }

    override fun onSharedPreferenceChanged(p0: SharedPreferences?, p1: String?) {
        when (p1) {
            AppearancePreferences.APP_FONT -> {
                setupLabelPaint()
                invalidate()
            }
            AppearancePreferences.SHADOW_EFFECT -> {
                applyShadowEffect(AppearancePreferences.isShadowEffectOn(), animate = true)
            }
        }
    }

    override fun onThemeChanged(theme: Theme, animate: Boolean) {
        super.onThemeChanged(theme, animate)
        applyThemeProps()
    }

    override fun onAccentChanged(accent: Accent) {
        super.onAccentChanged(accent)
        applyThemeProps()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        unregisterSharedPreferenceChangeListener()
        hasDrawnOnce = false
        hasInitialProgressApplied = false
        hasInitialLeftLabelApplied = false
        hasInitialRightLabelApplied = false
        isResetAnimationInFlight = false
        pendingMaxAfterReset = null
        pendingProgressAfterReset = null
        stepDragRawX = 0f
        progressAnimator?.cancel()
        pressRingAnimator?.cancel()
        shadowEffectAnimator?.cancel()
        leftLabelWidthAnimator?.cancel()
        rightLabelWidthAnimator?.cancel()
        leftLabelAlphaAnimator?.cancel()
        rightLabelAlphaAnimator?.cancel()
        if (springAnimation.isRunning) springAnimation.cancel()
        ThemeManager.removeListener(this)
    }
}
