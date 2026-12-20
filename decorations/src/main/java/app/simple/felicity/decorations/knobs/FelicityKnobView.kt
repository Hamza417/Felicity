package app.simple.felicity.decorations.knobs

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.Interpolator
import android.view.animation.OvershootInterpolator
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.withRotation
import app.simple.felicity.decoration.R
import app.simple.felicity.decorations.knobs.FelicityKnobView.Companion.END
import app.simple.felicity.decorations.knobs.FelicityKnobView.Companion.HAPTIC_TICK_INTERVAL_DEG
import app.simple.felicity.decorations.knobs.FelicityKnobView.Companion.START
import app.simple.felicity.decorations.typeface.TypeFace
import app.simple.felicity.decorations.utils.VibrateUtils.vibrateEffect
import app.simple.felicity.manager.SharedPreferences.registerSharedPreferenceChangeListener
import app.simple.felicity.manager.SharedPreferences.unregisterSharedPreferenceChangeListener
import app.simple.felicity.preferences.AppearancePreferences
import app.simple.felicity.theme.interfaces.ThemeChangedListener
import app.simple.felicity.theme.managers.ThemeManager
import app.simple.felicity.theme.models.Accent
import app.simple.felicity.theme.models.Theme
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

enum class KnobMode {
    PROGRESS, FIXED
}

// Default idle color used for arc / tick paints before any theme is applied.
private const val DEFAULT_ARC_IDLE_COLOR = 0x7A464646

/**
 * A fully custom rotary knob view drawn entirely on canvas — no XML layout or child views.
 *
 * Layout (outward from center):
 *   [knob circle] → [gap] → [arc / division ring] → [gap] → [ticks]
 *
 * The arc ring is split into two visual regions:
 *  - **Progressed region** (min → current value): accent-colored division lines only, no arc stroke.
 *  - **Remaining region** (current value → max): idle-colored arc segments drawn in the gaps
 *    between division lines, no division lines.
 *
 * Division lines grow from 0 → full height as the knob sweeps over them (forward) and
 * shrink back when the knob retreats (backward), animated via a per-frame lerp.
 */
@SuppressLint("ClickableViewAccessibility")
class FelicityKnobView @JvmOverloads constructor(
        context: Context,
        attrs: AttributeSet? = null,
        defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), ThemeChangedListener, SharedPreferences.OnSharedPreferenceChangeListener {

    /** The drawable used to paint the rotating knob circle. Must be a [BaseKnobDrawable]. */
    private var knobDrawable: BaseKnobDrawable = SimpleBaseKnobDrawable()

    /** Current angular position of the knob in degrees, clamped to [START]..[END]. */
    private var knobRotation = 0f

    private var lastMoveAngle = 0f
    private var rotationAnimator: ValueAnimator? = null

    /** True until the first animated [setKnobPosition] call — selects overshoot vs decelerate. */
    private var firstPositionSet = true

    private val debounceHandler = Handler(Looper.getMainLooper())
    private var debounceRunnable: Runnable? = null
    private var pendingVolume = 0f
    private var value = 130

    /** Enable / disable all haptic feedback. Defaults to true. */
    var hapticEnabled: Boolean = true

    private var listener: FelicityKnobListener? = null

    /** Accumulated rotation since the last tick vibration, in degrees. */
    private var hapticAccumulator = 0f

    /** Current display string sourced from [FelicityKnobListener.onLabel]. */
    private var labelText: String = ""

    /** Per-line scale factors: 0.0 = fully idle, 1.0 = fully progressed. Written by animators, read in onDraw. */
    private var divisionScales = FloatArray(0)

    /** Pre-computed canvas-space angle (degrees) for each division line. Set in [recalcGeometry]. */
    private var divisionAngles = FloatArray(0)

    /** Start times (uptimeMillis) for each line's animation to avoid ValueAnimator overhead. */
    private var divisionStartTimes = LongArray(0)

    /** The scale value at the moment the animation started. */
    private var divisionStartScales = FloatArray(0)

    /** Target scale for each line (0f or 1f). Tracked so redundant animator restarts are skipped. */
    private var divisionTargets = FloatArray(0)

    /** Coordinate array used to batch drawLines calls for progressed division lines. */
    private var progressedLinesCoordinates = FloatArray(0)

    private var overshootInterpolator = OvershootInterpolator(2.0f)
    private var decelerateInterpolator = DecelerateInterpolator(1.5f)
    private var lineInterpolator: Interpolator = decelerateInterpolator

    /**
     * Pre-computed cosine of each division angle, populated in [recalcGeometry].
     * Eliminates a [Math.toRadians] + [cos] call per progressed line per frame in [onDraw].
     */
    private var divisionCos = FloatArray(0)

    /**
     * Pre-computed sine of each division angle, populated in [recalcGeometry].
     * Eliminates a [Math.toRadians] + [sin] call per progressed line per frame in [onDraw].
     */
    private var divisionSin = FloatArray(0)

    /**
     * Angular half-width of a single division line in degrees.
     * Pre-computed in [recalcGeometry] because it is identical for every line in the loop
     * and depends only on [divStrokeWidthPx] and [arcCentreRadiusPx], both of which are
     * fixed per layout pass. Hoisting it eliminates 200+ [Math.toDegrees] calls per frame.
     */
    private var halfLineAngleDegCached = 0f

    /** Paint for idle arc segments drawn between division lines in the remaining region. */
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
    }

    /** Paint for the min/max end-stop tick marks. */
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    /** Paint for accent (progressed) division lines. */
    private val divisionAccentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    /** Paint for the value label drawn below the knob. */
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        if (!isInEditMode) {
            typeface = TypeFace.getMediumTypeFace(context)
            color = ThemeManager.theme.textViewTheme.primaryTextColor
        }
    }

    /**
     * Paint for the tiny text labels rendered just beyond each end-stop tick mark.
     * Text size is governed by [tickLabelTextSizeFraction].
     */
    private val tickLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        if (!isInEditMode) {
            typeface = TypeFace.getMediumTypeFace(context)
            color = ThemeManager.theme.textViewTheme.secondaryTextColor
        }
    }

    /** Fallback arc/tick color used before the first theme change arrives. */
    @ColorInt
    private var arcColor: Int = DEFAULT_ARC_IDLE_COLOR

    /**
     * Fraction of the total available radius (= min(w,h)/2) occupied by the knob circle.
     * The remaining fraction is shared between gap, arc ring, gap, and ticks.
     * Clamped to 0.1..0.95.
     */
    var knobRadiusFraction: Float = 0.70f
        set(value) {
            field = value.coerceIn(0.1f, 0.95f)
            recalcGeometry()
        }

    /** Gap between the knob outer edge and the arc/division ring, as fraction of available radius. */
    var arcGapFraction: Float = 0.15f
        set(value) {
            field = value
            recalcGeometry()
        }

    /**
     * Stroke width of the arc segments drawn in the remaining (idle) region,
     * as a fraction of available radius.
     */
    var arcStrokeWidthFraction: Float = 0.01f
        set(value) {
            field = value
            recalcGeometry()
        }

    /** Gap between the far edge of the arc ring and the near end of the end-stop ticks. */
    var tickGapFraction: Float = 0.08f
        set(value) {
            field = value
            recalcGeometry()
        }

    /** Length of the end-stop tick marks at min and max, as fraction of available radius. */
    var tickLengthFraction: Float = 0.03f
        set(value) {
            field = value
            recalcGeometry()
        }

    /** Stroke width of the end-stop ticks, as fraction of available radius. */
    var tickStrokeWidthFraction: Float = 0.01f
        set(value) {
            field = value
            invalidate()
        }

    /**
     * Number of division lines distributed evenly across the full 300° arc range.
     * Must be ≥ 2. Changing this resets all scale factors to 0.
     */
    var divisionCount: Int = 200
        set(value) {
            field = value.coerceAtLeast(2)
            resetDivisions()
            recalcGeometry()
        }

    /**
     * Height of a fully-progressed division line, as fraction of available radius.
     * Lines grow from [divisionIdleLengthFraction] to this value.
     */
    var divisionProgressLengthFraction: Float = 0.07f
        set(value) {
            field = value
            recalcGeometry()
        }

    /**
     * Height of a not-yet-progressed division line, as fraction of available radius.
     * In the new gutter design idle lines are not drawn — this is used only as the
     * animation start height when a line begins growing.
     */
    var divisionIdleLengthFraction: Float = 0.03f
        set(value) {
            field = value
            recalcGeometry()
        }

    /** Stroke width of every division line, as fraction of available radius. */
    var divisionStrokeWidthFraction: Float = 0.008f
        set(value) {
            field = value
            invalidate()
        }

    /** Color of accent (progressed) division lines. */
    @ColorInt
    var divisionAccentColor: Int = 0xFF2D85E6.toInt()
        set(value) {
            field = value
            invalidate()
        }

    /** Color of idle (remaining-region) arc segments. */
    @ColorInt
    var divisionIdleColor: Int = DEFAULT_ARC_IDLE_COLOR
        set(value) {
            field = value
            invalidate()
        }

    /** Label text size as fraction of available radius. */
    var labelTextSizeFraction: Float = 0.10f
        set(value) {
            field = value
            recalcGeometry()
        }

    /** Color of the value label rendered between the end-stop ticks. */
    @ColorInt
    var labelColor: Int = DEFAULT_ARC_IDLE_COLOR
        set(value) {
            field = value
            invalidate()
        }

    /**
     * Text drawn just beyond the **minimum** (start) end-stop tick.
     * Set to an empty string to hide the label (default).
     */
    var tickStartText: String = ""
        set(value) {
            field = value
            invalidate()
        }

    /**
     * Text drawn just beyond the **maximum** (end) end-stop tick.
     * Set to an empty string to hide the label (default).
     */
    var tickEndText: String = ""
        set(value) {
            field = value
            invalidate()
        }

    /**
     * Size of the tick label text as a fraction of the available radius.
     * Intentionally very small — 0.05 = 5 % — so it never crowds the arc ring.
     * Changing this triggers a geometry recalculation.
     */
    var tickLabelTextSizeFraction: Float = 0.05f
        set(value) {
            field = value
            recalcGeometry()
        }

    /**
     * Color applied to both tick label texts.
     * Defaults to the theme secondary text color, updated automatically on theme changes.
     */
    @ColorInt
    var tickLabelColor: Int = DEFAULT_ARC_IDLE_COLOR
        set(value) {
            field = value
            invalidate()
        }

    /** Duration of the programmatic rotation animation in milliseconds. */
    var animationDuration: Long = 400L

    /**
     * Duration in milliseconds for each individual division line grow/shrink animation.
     * Shorter values produce a tighter trailing wave; longer values a more fluid sweep.
     * Default 120 ms gives a smooth trail at normal knob speeds.
     */
    var divisionLineDuration: Long = 160L

    /**
     * When true a prominent tick mark is drawn at the top-center (50 % / 0°) position and
     * the knob snaps back to 50 when the user lifts their finger within [snapThreshold] degrees.
     */
    var centerSnapEnabled: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    /**
     * Angular dead-zone (degrees) on either side of the center tick within which a finger-up
     * causes the knob to snap to 50.  Default is 16°.
     */
    var snapThreshold: Float = 16f

    /** Mode for the knob: progress (animated division lines) or fixed (static major/minor ticks). */
    var knobMode: KnobMode = KnobMode.PROGRESS
        set(value) {
            field = value
            recalcGeometry()
        }

    /** Number of major ticks drawn when in FIXED mode. */
    var majorTickCount: Int = 11
        set(value) {
            field = value
            recalcGeometry()
        }

    /** Number of minor ticks between each major tick in FIXED mode. */
    var minorTicksPerInterval: Int = 4
        set(value) {
            field = value
            recalcGeometry()
        }

    /** Paint for the center-snap tick mark. */
    private val centerTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private var cx = 0f
    private var cy = 0f
    private var knobRadiusPx = 0f
    private var arcCentreRadiusPx = 0f
    private var arcStrokeWidthPx = 0f
    private var tickStartRadiusPx = 0f
    private var tickEndRadiusPx = 0f
    private var tickLabelRadiusPx = 0f
    private var tickStrokeWidthPx = 0f
    private var labelYPx = 0f
    private var divStrokeWidthPx = 0f
    private var divProgressLengthPx = 0f
    private var divIdleLengthPx = 0f
    private val arcOval = RectF()

    init {
        context.theme.obtainStyledAttributes(attrs, R.styleable.RotaryKnobView, 0, 0).apply {
            try {
                value = getInt(R.styleable.RotaryKnobView_initialValue, 50)
            } finally {
                recycle()
            }
        }

        setOnTouchListener { _, event -> handleTouch(event) }

        if (isInEditMode.not()) {
            setThemeColors(ThemeManager.theme)
            setAccentColor(ThemeManager.accent)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        knobDrawable.callback = this
        knobDrawable.onAttachedToKnobView()
        applyLayerType()
        if (isInEditMode.not()) {
            ThemeManager.addListener(this)
            registerSharedPreferenceChangeListener()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        knobDrawable.onDetachedFromKnobView()
        knobDrawable.callback = null
        rotationAnimator?.cancel()
        if (isInEditMode.not()) {
            ThemeManager.removeListener(this)
            unregisterSharedPreferenceChangeListener()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        recalcGeometry()
    }

    /**
     * Tells [android.view.View] that [knobDrawable] is a managed drawable of this view so
     * that [android.graphics.drawable.Drawable.invalidateSelf] propagates correctly through
     * [invalidateDrawable] → [invalidate]. Without this, [View.invalidateDrawable] silently
     * drops the call and state-color animations triggered by touch-down are never reflected in
     * the arc and tick marks until the view is redrawn for another reason (e.g., finger move).
     */
    override fun verifyDrawable(who: Drawable): Boolean = who === knobDrawable || super.verifyDrawable(who)

    override fun onAccentChanged(accent: Accent) {
        super.onAccentChanged(accent)
        setAccentColor(accent)
    }

    override fun onThemeChanged(theme: Theme, animate: Boolean) {
        super.onThemeChanged(theme, animate)
        setThemeColors(theme)
    }

    /**
     * Applies the accent color to the view's own progressed-region division lines.
     * The knob drawable manages its own accent color internally via [ThemeChangedListener].
     */
    fun setAccentColor(accent: Accent) {
        divisionAccentColor = accent.primaryAccentColor
    }

    /**
     * Applies theme colors to the view's own arc, tick, and label paints.
     * The knob drawable manages its own colors internally via [ThemeChangedListener].
     */
    fun setThemeColors(theme: Theme) {
        labelPaint.color = theme.textViewTheme.primaryTextColor
        labelColor = theme.textViewTheme.primaryTextColor
        tickLabelColor = theme.textViewTheme.secondaryTextColor
        tickLabelPaint.color = theme.textViewTheme.secondaryTextColor
        arcColor = ColorUtils.setAlphaComponent(theme.textViewTheme.primaryTextColor, 20)
        divisionIdleColor = ColorUtils.setAlphaComponent(theme.textViewTheme.primaryTextColor, 20)
    }

    /**
     * Reacts to runtime preference changes relevant to the knob view.
     *
     * When [AppearancePreferences.SHADOW_EFFECT] is toggled the layer type is re-evaluated
     * so the view switches between software (glow enabled) and hardware (glow disabled)
     * rendering without requiring an app restart.
     */
    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        when (key) {
            AppearancePreferences.SHADOW_EFFECT -> {
                applyLayerType()
                invalidate()
            }
        }
    }

    /**
     * Recomputes all pixel geometry from the current view size and fraction properties.
     *
     * Visual layout (outward from center):
     * ```
     * |← knobRadius →|← arcGap →|← arcStroke →|← tickGap →|← tick →|
     * ```
     * All values are derived from `availableRadius = min(width, height) / 2` so the
     * entire composition always fits within the view bounds.
     */
    private fun recalcGeometry() {
        if (width == 0 || height == 0) return
        cx = width / 2f
        cy = height / 2f
        val r = min(width, height) / 2f

        knobRadiusPx = r * knobRadiusFraction
        arcStrokeWidthPx = r * arcStrokeWidthFraction
        arcCentreRadiusPx = knobRadiusPx + r * arcGapFraction + arcStrokeWidthPx / 2f
        tickStrokeWidthPx = r * tickStrokeWidthFraction
        tickStartRadiusPx = arcCentreRadiusPx + arcStrokeWidthPx / 2f + r * tickGapFraction
        tickEndRadiusPx = tickStartRadiusPx + r * tickLengthFraction

        // Tick label -> tiny text placed just beyond the outer end of the tick mark.
        val tickLabelSizePx = r * tickLabelTextSizeFraction
        tickLabelPaint.textSize = tickLabelSizePx
        // Center the glyph one full text-size beyond the tick end so it clears the mark.
        tickLabelRadiusPx = tickEndRadiusPx + tickLabelSizePx

        divStrokeWidthPx = r * divisionStrokeWidthFraction
        divProgressLengthPx = r * divisionProgressLengthFraction
        divIdleLengthPx = r * divisionIdleLengthFraction

        arcOval.set(
                cx - arcCentreRadiusPx, cy - arcCentreRadiusPx,
                cx + arcCentreRadiusPx, cy + arcCentreRadiusPx
        )

        // Distribute division lines evenly across the full sweep, endpoints included.
        // If in FIXED mode, we pre-calculate exactly the ticks we need instead of the progress segments.
        val n = if (knobMode == KnobMode.FIXED) {
            (majorTickCount - 1) * (minorTicksPerInterval + 1) + 1
        } else {
            divisionCount
        }

        if (divisionAngles.size != n
                || divisionScales.size != n
                || divisionTargets.size != n
                || divisionStartTimes.size != n
                || divisionCos.size != n
                || divisionSin.size != n) {
            divisionAngles = FloatArray(n)
            divisionScales = FloatArray(n)
            divisionTargets = FloatArray(n)
            divisionStartTimes = LongArray(n)
            divisionStartScales = FloatArray(n)
            divisionCos = FloatArray(n)
            divisionSin = FloatArray(n)
            progressedLinesCoordinates = FloatArray(n * 4)
        }
        for (i in 0 until n) {
            val fraction = if (n > 1) i.toFloat() / (n - 1).toFloat() else 0f
            divisionAngles[i] = ARC_START_ANGLE + fraction * ARC_SWEEP
            val rad = Math.toRadians(divisionAngles[i].toDouble())
            divisionCos[i] = cos(rad).toFloat()
            divisionSin[i] = sin(rad).toFloat()
        }
        // Pre-compute the angular half-width that is constant for all lines in a given layout.
        halfLineAngleDegCached = Math.toDegrees((divStrokeWidthPx / 2f / arcCentreRadiusPx).toDouble()).toFloat()

        val labelSizePx = r * labelTextSizeFraction
        labelPaint.textSize = labelSizePx
        val knobBottom = cy + knobRadiusPx
        labelYPx = knobBottom + (height - knobBottom) / 2f + labelSizePx / 2f

        val kr = knobRadiusPx.toInt()
        knobDrawable.setBounds(
                (cx - knobRadiusPx).toInt(), (cy - knobRadiusPx).toInt(),
                (cx - knobRadiusPx).toInt() + kr * 2, (cy - knobRadiusPx).toInt() + kr * 2
        )

        // Snap division scales to match the current knobRotation every time geometry is
        // (re)computed.  Without this, setKnobPosition(animate=false) called before the first
        // layout pass is a no-op (divisionAngles is empty at that point), and the scales remain
        // all-zero after the layout pass because recalcGeometry never re-syncs them.  Calling
        // snapDivisionScales here guarantees the correct filled/unfilled state is reflected on
        // the very first draw regardless of the order in which layout and setKnobPosition occur.
        onKnobRotationChanged(snapDivisions = true)
        invalidate()
    }

    /** Resets scale and target arrays to match [divisionCount]. */
    private fun resetDivisions() {
        val n = divisionCount
        divisionScales = FloatArray(n)
        divisionAngles = FloatArray(n)
        divisionTargets = FloatArray(n)
        divisionStartTimes = LongArray(n)
        divisionStartScales = FloatArray(n)
        divisionCos = FloatArray(n)
        divisionSin = FloatArray(n)
        progressedLinesCoordinates = FloatArray(n * 4)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return

        val idleColor = divisionIdleColor
        val accentColor = divisionAccentColor

        /**
         * Draw the arc/division ring as two non-overlapping gutter regions:
         *
         *  - PROGRESSED: accent division lines only (scale > 0). No arc stroke here.
         *  - REMAINING:  idle arc segments in the angular gaps between idle lines. No lines here.
         *
         * Together the two regions tile the full 300° sweep without overlap.
         */
        arcPaint.color = idleColor
        arcPaint.strokeWidth = arcStrokeWidthPx
        divisionAccentPaint.color = accentColor
        divisionAccentPaint.strokeWidth = divStrokeWidthPx

        val n = divisionAngles.size
        val now = android.os.SystemClock.uptimeMillis()
        var needsInvalidate = false
        val duration = divisionLineDuration.toFloat()
        var progressedCount = 0

        if (knobMode == KnobMode.FIXED) {
            val knobCanvasAngle = ARC_START_ANGLE + ((knobRotation - START) / (END - START)) * ARC_SWEEP
            val highlightThreshold = 30f // degrees
            val baseFixedColor = ColorUtils.setAlphaComponent(labelColor, 80)

            for (i in 0 until n) {
                val angleDeg = divisionAngles[i]
                val cosA = divisionCos[i]
                val sinA = divisionSin[i]

                val isMajor = i % (minorTicksPerInterval + 1) == 0
                val lineLen = if (isMajor) divProgressLengthPx else divIdleLengthPx

                val innerR = arcCentreRadiusPx - lineLen / 2f
                val outerR = arcCentreRadiusPx + lineLen / 2f

                val distance = abs(angleDeg - knobCanvasAngle)
                val highlightFraction = (1f - (distance / highlightThreshold)).coerceIn(0f, 1f)

                divisionAccentPaint.color = ColorUtils.blendARGB(baseFixedColor, accentColor, highlightFraction)

                canvas.drawLine(
                        cx + cosA * innerR, cy + sinA * innerR,
                        cx + cosA * outerR, cy + sinA * outerR,
                        divisionAccentPaint
                )
            }
        } else {
            for (i in 0 until n) {
                val target = divisionTargets[i]
                var scale = divisionScales[i]

                if (scale != target) {
                    val elapsed = now - divisionStartTimes[i]
                    if (elapsed >= duration) {
                        scale = target
                        divisionScales[i] = scale
                    } else {
                        val fraction = elapsed / duration
                        val interpolated = lineInterpolator.getInterpolation(fraction)
                        scale = divisionStartScales[i] + (target - divisionStartScales[i]) * interpolated
                        divisionScales[i] = scale
                        needsInvalidate = true
                    }
                }

                val lineAngle = divisionAngles[i]
                val lineLen = divIdleLengthPx + (divProgressLengthPx - divIdleLengthPx) * scale.coerceAtLeast(0.001f)
                val halfLineAngleDeg = halfLineAngleDegCached

                if (scale > 0.001f) {
                    // PROGRESSED — add to batched drawLines array.
                    val innerR = arcCentreRadiusPx - lineLen / 2f
                    val outerR = arcCentreRadiusPx + lineLen / 2f
                    val cosA = divisionCos[i]
                    val sinA = divisionSin[i]
                    progressedLinesCoordinates[progressedCount++] = cx + cosA * innerR
                    progressedLinesCoordinates[progressedCount++] = cy + sinA * innerR
                    progressedLinesCoordinates[progressedCount++] = cx + cosA * outerR
                    progressedLinesCoordinates[progressedCount++] = cy + sinA * outerR
                } else {
                    // IDLE —> draw an arc segment in the gap leading up to this line position.
                    // The segment runs from the midpoint after the previous line to just before this one.
                    val prevMidAngle = if (i == 0) ARC_START_ANGLE
                    else (divisionAngles[i - 1] + lineAngle) / 2f
                    val segEnd = lineAngle - halfLineAngleDeg
                    val sweep = segEnd - prevMidAngle
                    if (sweep > 0f) {
                        canvas.drawArc(arcOval, prevMidAngle, sweep, false, arcPaint)
                    }

                    // Also draw the segment from this line to the midpoint toward the next line,
                    // only if the next line is also idle, otherwise the next iteration handles it.
                    val nextMidAngle = if (i == n - 1) ARC_START_ANGLE + ARC_SWEEP
                    else (lineAngle + divisionAngles[i + 1]) / 2f
                    val seg2Start = lineAngle + halfLineAngleDeg
                    val seg2Sweep = nextMidAngle - seg2Start
                    if (seg2Sweep > 0f && (i == n - 1 || divisionScales[i + 1] <= 0.001f)) {
                        canvas.drawArc(arcOval, seg2Start, seg2Sweep, false, arcPaint)
                    }
                }
            }
        }

        if (progressedCount > 0) {
            canvas.drawLines(progressedLinesCoordinates, 0, progressedCount, divisionAccentPaint)
        }

        // End-stop tick marks at the min (ARC_START_ANGLE) and max (ARC_START_ANGLE + ARC_SWEEP).
        tickPaint.strokeWidth = tickStrokeWidthPx
        tickPaint.color = currentArcColor()
        drawTick(canvas, START_TICK_COS, START_TICK_SIN, tickStartText)
        drawTick(canvas, END_TICK_COS, END_TICK_SIN, tickEndText)

        // Center-snap tick: a taller, accent-colored mark at the exact midpoint of the arc.
        if (centerSnapEnabled) {
            val innerR = arcCentreRadiusPx - divProgressLengthPx
            val outerR = arcCentreRadiusPx + divProgressLengthPx

            // Center tick is always drawn at full accent color — it's a fixed reference mark.
            centerTickPaint.strokeWidth = divStrokeWidthPx * 2f
            centerTickPaint.color = divisionAccentColor
            canvas.drawLine(
                    /* startX = */ cx + CENTRE_TICK_COS * innerR,
                    /* startY = */ cy + CENTRE_TICK_SIN * innerR,
                    /* stopX = */ cx + CENTRE_TICK_COS * outerR,
                    /* stopY = */ cy + CENTRE_TICK_SIN * outerR,
                    /* paint = */ centerTickPaint
            )
        }

        // Value label centred below the knob, between the two end-stop ticks.
        if (labelText.isNotEmpty()) {
            labelPaint.color = labelColor
            canvas.drawText(labelText, cx, labelYPx, labelPaint)
        }

        // Knob circle — rotated around the view center; visually clamped to START..END.
        canvas.withRotation(knobRotation.coerceIn(START, END), cx, cy) {
            knobDrawable.draw(this)
        }

        if (needsInvalidate) {
            invalidate()
        }
    }

    /** Returns the current state color from the knob drawable for use on static arc / tick elements. */
    private fun currentArcColor(): Int = knobDrawable.getCurrentStateColor()

    /**
     * Compares each line's desired target against [knobCanvasAngle] and starts a new
     * [ValueAnimator] only when the target has actually changed (0 → 1 or 1 → 0).
     *
     * When [centreCanvasAngle] is finite (center-snap / balance mode) a line is progressed
     * only when it lies **between the center and the current knob position** — i.e. the
     * accent region grows outward from the center tick toward whichever side the knob leans.
     * When [centreCanvasAngle] is [Float.NaN] the original left-to-knob sweep is used.
     */
    private fun updateDivisionAnimators(knobCanvasAngle: Float, centreCanvasAngle: Float = Float.NaN) {
        if (knobMode == KnobMode.FIXED) return // No animators in fixed mode
        lineInterpolator = if (firstPositionSet) overshootInterpolator else decelerateInterpolator
        val centreMode = centreCanvasAngle.isFinite()
        val now = android.os.SystemClock.uptimeMillis()
        var needsInvalidate = false

        for (i in divisionAngles.indices) {
            val lineAngle = divisionAngles[i]
            val newTarget = if (centreMode) {
                // Progress outward from center: line is lit when it sits in the arc segment
                // that runs from centreCanvasAngle toward knobCanvasAngle (either direction).
                val isBetween = if (knobCanvasAngle >= centreCanvasAngle) {
                    lineAngle in centreCanvasAngle..knobCanvasAngle
                } else {
                    lineAngle in knobCanvasAngle..centreCanvasAngle
                }
                if (isBetween) 1f else 0f
            } else {
                if (lineAngle <= knobCanvasAngle) 1f else 0f
            }
            if (newTarget == divisionTargets[i]) continue  // target unchanged — nothing to do

            divisionTargets[i] = newTarget
            divisionStartScales[i] = divisionScales[i]
            divisionStartTimes[i] = now
            needsInvalidate = true
        }

        if (needsInvalidate) {
            invalidate()
        }
    }

    /**
     * Draws a single end-stop tick mark radiating outward from [tickStartRadiusPx] to
     * [tickEndRadiusPx] at the given precomputed canvas-space angle cosines/sines,
     * then renders [label] just beyond the tick end along the same radial direction
     * when the string is non-empty.
     *
     * The label text is sized by [tickLabelTextSizeFraction] — intentionally tiny so it
     * never competes visually with the arc ring or value label.
     */
    private fun drawTick(canvas: Canvas, cosA: Float, sinA: Float, label: String = "") {
        // Tick line
        canvas.drawLine(
                cx + cosA * tickStartRadiusPx, cy + sinA * tickStartRadiusPx,
                cx + cosA * tickEndRadiusPx, cy + sinA * tickEndRadiusPx,
                tickPaint
        )

        // Optional label centred just beyond the outer end of the tick, along the same radial axis.
        if (label.isNotEmpty()) {
            tickLabelPaint.color = tickLabelColor
            // Offset by half the text height to optically center the glyph on the radial direction.
            val textOffset = (tickLabelPaint.descent() - tickLabelPaint.ascent()) / 2f - tickLabelPaint.descent()
            canvas.drawText(
                    label,
                    cx + cosA * tickLabelRadiusPx,
                    cy + sinA * tickLabelRadiusPx + textOffset,
                    tickLabelPaint
            )
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun handleTouch(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                rotationAnimator?.cancel()
                rotationAnimator = null
                knobDrawable.onPressedStateChanged(true, 300)
                lastMoveAngle = calculateAngle(event.x, event.y)
                hapticAccumulator = 0f
                vibrateTouchDown()
                listener?.onUserInteractionStart(getKnobPosition())
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val currentAngle = calculateAngle(event.x, event.y)
                var delta = currentAngle - lastMoveAngle
                if (delta > 180f) delta -= 360f
                if (delta < -180f) delta += 360f

                val prevRotation = knobRotation
                knobRotation = (knobRotation + delta).coerceIn(START, END)
                lastMoveAngle = currentAngle

                // Rotation tick haptics: accumulate travel and fire a light tick every HAPTIC_TICK_INTERVAL_DEG.
                val actualDelta = knobRotation - prevRotation
                if (actualDelta != 0f) {
                    hapticAccumulator += abs(actualDelta)
                    if (hapticAccumulator >= HAPTIC_TICK_INTERVAL_DEG) {
                        hapticAccumulator %= HAPTIC_TICK_INTERVAL_DEG
                        vibrateRotationTick()
                    }
                }

                // End-stop heavy click: fire once when the knob first clamps against START or END.
                if ((knobRotation == START && prevRotation > START) ||
                        (knobRotation == END && prevRotation < END)) {
                    hapticAccumulator = 0f
                    vibrateHeavyTick()
                }

                // Center-snap heavy click: fire once each time the knob crosses the center angle.
                if (centerSnapEnabled) {
                    val centreAngle = valueToAngle(50f)
                    val crossedCentre = (prevRotation < centreAngle && knobRotation >= centreAngle) ||
                            (centreAngle in knobRotation..prevRotation)
                    if (crossedCentre) {
                        hapticAccumulator = 0f
                        vibrateHeavyTick()
                    }
                }

                val v = angleToValue(knobRotation)
                labelText = listener?.onLabel(v) ?: ""
                listener?.onRotate(v)
                listener?.onIncrement(abs(delta))
                onKnobRotationChanged()
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                knobDrawable.onPressedStateChanged(false, 300)
                var finalValue = getKnobPosition()
                // Snap to center (50 %) if within the snap threshold
                if (centerSnapEnabled) {
                    val centreAngle = valueToAngle(50f)
                    if (abs(knobRotation - centreAngle) <= snapThreshold) {
                        val wasAlreadyAtCentre = knobRotation == centreAngle
                        animateTo(centreAngle)
                        finalValue = 50f
                        labelText = listener?.onLabel(finalValue) ?: ""
                        listener?.onRotate(finalValue)
                        if (!wasAlreadyAtCentre) vibrateHeavyTick()
                    }
                }
                listener?.onUserInteractionEnd(finalValue)
                return true
            }
        }
        return false
    }

    /**
     * Converts a touch-event (x, y) to a knob angle in degrees, with 0° at 12 o'clock
     * and positive values clockwise. Returns a value in -180..180.
     */
    private fun calculateAngle(x: Float, y: Float): Float {
        val dx = x - cx
        val dy = cy - y // Y goes down on screen, so invert
        var angle = (-Math.toDegrees(atan2(dy.toDouble(), dx.toDouble()))).toFloat() + 90f
        if (angle > 180f) angle -= 360f
        return angle
    }

    /**
     * Moves the knob to the given [volume] (0..100).
     *
     * If [animate] is true the move is debounced and driven by a [ValueAnimator] using
     * [OvershootInterpolator] on the first call and [DecelerateInterpolator] thereafter.
     * If [animate] is false the knob snaps instantly.
     *
     * In either path a brief indicator-only glow pulse is fired via
     * [BaseKnobDrawable.onProgrammaticPositionChanged] so the user can see the knob
     * respond to an external volume change without the ring or arc elements lighting up.
     * The pulse is skipped on the very first call (initial position setup) to avoid a
     * spurious glow when the view first appears.
     */
    fun setKnobPosition(volume: Float, animate: Boolean = true) {
        if (animate) {
            pendingVolume = volume
            debounceRunnable?.let { debounceHandler.removeCallbacks(it) }
            debounceRunnable = Runnable {
                animateTo(valueToAngle(pendingVolume))
            }
            debounceHandler.postDelayed(debounceRunnable!!, 100)
        } else {
            rotationAnimator?.cancel()
            knobRotation = valueToAngle(volume)
            labelText = listener?.onLabel(volume) ?: ""
            firstPositionSet = false
            onKnobRotationChanged(snapDivisions = true)
            invalidate()
        }
    }

    fun getKnobPosition(): Float = angleToValue(knobRotation)

    private fun animateTo(targetAngle: Float) {
        val clamped = targetAngle.coerceIn(START, END)
        rotationAnimator?.cancel()
        val interpolator = if (firstPositionSet) overshootInterpolator
        else decelerateInterpolator
        firstPositionSet = false
        val from = knobRotation
        rotationAnimator = ValueAnimator.ofFloat(from, clamped).apply {
            duration = animationDuration
            this.interpolator = interpolator
            addUpdateListener { anim ->
                knobRotation = anim.animatedValue as Float
                labelText = listener?.onLabel(angleToValue(knobRotation)) ?: ""
                onKnobRotationChanged()
                invalidate()
            }
            start()
        }
    }

    /**
     * Attaches a [FelicityKnobListener] to receive rotation callbacks and supply the
     * display label string. Calling this also seeds the initial label text.
     */
    fun setListener(felicityKnobListener: FelicityKnobListener) {
        listener = felicityKnobListener
        labelText = felicityKnobListener.onLabel(angleToValue(knobRotation))
        invalidate()
    }

    /**
     * Sets the tiny labels that appear just beyond the min and max end-stop tick marks.
     *
     * Both labels are rendered at [tickLabelTextSizeFraction] of the available radius —
     * typically very small (≈ 5 %) — so they sit neatly outside the arc ring without
     * cluttering the design.
     *
     * @param startText  Label for the minimum (start) tick. Pass an empty string to hide it.
     * @param endText    Label for the maximum (end) tick. Pass an empty string to hide it.
     */
    fun setTickTexts(startText: String, endText: String) {
        tickStartText = startText
        tickEndText = endText
        // invalidate() is triggered by each property setter individually.
    }

    /**
     * Sets the view's rendering layer type based on what the current [knobDrawable] requires.
     * If the drawable uses [android.graphics.Paint.setShadowLayer] for glow effects it returns
     * `true` from [BaseKnobDrawable.requiresSoftwareLayer] and the view switches to
     * [LAYER_TYPE_SOFTWARE]; otherwise hardware acceleration is restored.
     */
    private fun applyLayerType() {
        setLayerType(
                if (knobDrawable.requiresSoftwareLayer()) {
                    LAYER_TYPE_SOFTWARE
                } else LAYER_TYPE_HARDWARE,
                null
        )
    }

    /** Maps a knob angle in [START]..[END] to a value in 0..100. */
    private fun angleToValue(angle: Float): Float =
        ((angle - START) / (END - START) * 100f).coerceIn(0f, 100f)

    /** Maps a value in 0..100 to a knob angle in [START]..[END]. */
    private fun valueToAngle(volume: Float): Float =
        START + (volume / 100f) * (END - START)

    /**
     * Called whenever [knobRotation] changes to synchronize the division line states.
     *
     * Keeping [ValueAnimator] decisions out of [onDraw] means the draw path never allocates
     * or cancels animator objects — those decisions are made exactly once at the source of
     * each rotation change, not re-evaluated on every rendered frame.
     *
     * @param snapDivisions When true all division scales jump instantly to their computed
     *                      targets without starting any [ValueAnimator]. Used by the
     *                      non-animated path of [setKnobPosition] so that a programmatic
     *                      snap feels immediate and never spawns per-line animators.
     */
    private fun onKnobRotationChanged(snapDivisions: Boolean = false) {
        val knobCanvasAngle = ARC_START_ANGLE + ((knobRotation - START) / (END - START)) * ARC_SWEEP
        val centreCanvasAngle = if (centerSnapEnabled) ARC_START_ANGLE + ARC_SWEEP / 2f else Float.NaN
        if (snapDivisions) {
            snapDivisionScales(knobCanvasAngle, centreCanvasAngle)
        } else {
            updateDivisionAnimators(knobCanvasAngle, centreCanvasAngle)
        }
    }

    /**
     * Immediately sets all division scales and targets to their computed values for the
     * current knob position, canceling any in-flight [ValueAnimator] instances.
     *
     * Used by [setKnobPosition] with `animate = false` so that programmatic position
     * restores (e.g., restoring saved state when the panel opens) never trigger a
     * cascading wave of per-line animators that choke the main thread.
     */
    private fun snapDivisionScales(knobCanvasAngle: Float, centreCanvasAngle: Float) {
        if (knobMode == KnobMode.FIXED) return // No division scales in fixed mode
        val centreMode = centreCanvasAngle.isFinite()
        for (i in divisionAngles.indices) {
            val lineAngle = divisionAngles[i]
            val target = if (centreMode) {
                val isBetween = if (knobCanvasAngle >= centreCanvasAngle) {
                    lineAngle in centreCanvasAngle..knobCanvasAngle
                } else {
                    lineAngle in knobCanvasAngle..centreCanvasAngle
                }
                if (isBetween) 1f else 0f
            } else {
                if (lineAngle <= knobCanvasAngle) 1f else 0f
            }
            divisionScales[i] = target
            divisionTargets[i] = target
            divisionStartScales[i] = target
        }
    }

    /** Light tick fired every [HAPTIC_TICK_INTERVAL_DEG] degrees of rotation. */
    private fun vibrateRotationTick() {
        if (!hapticEnabled) return
        context.vibrateEffect(VibrationEffect.EFFECT_CLICK, TAG)
    }

    /** Heavy click fired when the knob hits an end-stop or the center snap position. */
    private fun vibrateHeavyTick() {
        if (!hapticEnabled) return
        context.vibrateEffect(VibrationEffect.EFFECT_HEAVY_CLICK, TAG)
    }

    /** Single tap fired on finger-down to acknowledge the touch. */
    private fun vibrateTouchDown() {
        if (!hapticEnabled) return
        context.vibrateEffect(VibrationEffect.EFFECT_TICK, TAG)
    }

    companion object {
        /** Knob minimum angle, degrees from 12 o'clock (clockwise positive). */
        private const val START = -150f

        /** Knob maximum angle, degrees from 12 o'clock. */
        private const val END = 150f

        /**
         * Android canvas angle for the start of the arc (= knob minimum position).
         * Canvas 0° = 3 o'clock, CW+. Knob −150° from 12 o'clock = −90° − 150° = −240° ≡ 120°.
         */
        private const val ARC_START_ANGLE = 120f

        /** Total angular sweep of the arc from min to max (END − START = 300°). */
        private const val ARC_SWEEP = 300f

        private val START_TICK_COS = cos(Math.toRadians(ARC_START_ANGLE.toDouble())).toFloat()
        private val START_TICK_SIN = sin(Math.toRadians(ARC_START_ANGLE.toDouble())).toFloat()
        
        private val END_TICK_COS = cos(Math.toRadians((ARC_START_ANGLE + ARC_SWEEP).toDouble())).toFloat()
        private val END_TICK_SIN = sin(Math.toRadians((ARC_START_ANGLE + ARC_SWEEP).toDouble())).toFloat()
        
        private val CENTRE_TICK_COS = cos(Math.toRadians((ARC_START_ANGLE + ARC_SWEEP / 2f).toDouble())).toFloat()
        private val CENTRE_TICK_SIN = sin(Math.toRadians((ARC_START_ANGLE + ARC_SWEEP / 2f).toDouble())).toFloat()

        /**
         * Minimum cumulative rotation in degrees between successive light-tick haptic pulses.
         * 3° over a 300° arc with 200 division lines ≈ one tick every ~2 division lines,
         * giving a natural detent feel without over-firing.
         */
        private const val HAPTIC_TICK_INTERVAL_DEG = 12f

        private const val TAG = "FelicityKnobView"
    }
}
