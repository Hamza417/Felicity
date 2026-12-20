package app.simple.felicity.decorations.equalizer

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import androidx.core.graphics.ColorUtils
import app.simple.felicity.decorations.typeface.TypeFace
import app.simple.felicity.decorations.typeface.TypefaceStyle
import app.simple.felicity.preferences.AppearancePreferences
import app.simple.felicity.theme.interfaces.ThemeChangedListener
import app.simple.felicity.theme.managers.ThemeManager
import app.simple.felicity.theme.models.Theme
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

class SpeakersWaveView @JvmOverloads constructor(
        context: Context,
        attrs: AttributeSet? = null,
        defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), ThemeChangedListener {

    interface Listener {
        fun onBassChanged(bassDb: Float)
        fun onTrebleChanged(trebleDb: Float)
    }

    enum class Axis {
        TREBLE, STEREO, BASS, TAPE
    }

    companion object {
        private const val SAMPLE_COUNT = 300
        private const val T_BASS = 0.27f
        private const val T_TREBLE = 0.73f
        private const val LOBE_SIGMA = 0.29f
        private const val WARM_TERRACOTTA = 0xFFC27955.toInt()
    }

    private val density = resources.displayMetrics.density
    private val gridOvershoot = 8f * density
    private val textPadding = 8f * density
    private val endPadding = 8f * density
    private val verticalPadding = max(gridOvershoot + 10f * density, 18f * density)

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        strokeCap = Paint.Cap.ROUND
    }

    private val subGridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        strokeCap = Paint.Cap.ROUND
    }

    private val zeroLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.25f * density
        strokeCap = Paint.Cap.ROUND
        pathEffect = DashPathEffect(floatArrayOf(5f * density, 5f * density), 0f)
    }

    // Primary Tone Curve (Bass + Treble)
    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.25f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    // Stereo Widening Twin Ribbon
    private val stereoFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val stereoStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
        strokeCap = Paint.Cap.ROUND
    }

    private val stereoNarrowStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
        strokeCap = Paint.Cap.ROUND
        pathEffect = DashPathEffect(floatArrayOf(3f * density, 3f * density), 0f)
    }

    // Tape Saturation Underglow & Dotted Harmonic Shimmer
    private val tapeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val tapeOvertonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        strokeCap = Paint.Cap.ROUND
        pathEffect = DashPathEffect(floatArrayOf(1.5f * density, 4f * density), 0f)
    }

    // Control Nodes (Bass / Treble) - matched to ReverbWaveView
    private val nodeOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val nodeHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val nodeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    // Typography
    private val scalePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 9f, resources.displayMetrics)
        textAlign = Paint.Align.LEFT
        fontFeatureSettings = "tnum"
    }

    private val subScalePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 7f, resources.displayMetrics)
        textAlign = Paint.Align.LEFT
        fontFeatureSettings = "tnum"
    }

    // Pre-allocated geometry & sample buffers (zero allocations in onDraw)
    private val graphRect = RectF()
    private val dbLabels = arrayOf("+12", "+9", "+6", "+3", "0.0", "-3", "-6", "-9", "-12")

    private val mainPath = Path()
    private val upperStereoPath = Path()
    private val lowerStereoPath = Path()
    private val stereoRibbonPath = Path()
    private val tapeFillPath = Path()
    private val tapeOvertonePath = Path()

    private val sampleX = FloatArray(SAMPLE_COUNT)
    private val sampleY = FloatArray(SAMPLE_COUNT)

    // Raw Audio State
    private var bassDb = 0f          // -12..+12 dB
    private var trebleDb = 0f        // -12..+12 dB
    private var stereoWidth = 1f     // 0..2 (1.0 = 0%)
    private var tapeSaturation = 0f  // 0..4 (0.0 = Off)

    // Pre-formatted pill values
    private var bassLabel = "0.0 dB"
    private var trebleLabel = "0.0 dB"
    private var stereoLabel = "0%"
    private var tapeLabel = "Off"

    private var activeAxis: Axis? = null
    var listener: Listener? = null

    // Animated emphasis state
    private var bassHighlight = 0f
    private var trebleHighlight = 0f
    private var stereoHighlight = 0f
    private var tapeHighlight = 0f

    private var startBassHighlight = 0f
    private var startTrebleHighlight = 0f
    private var startStereoHighlight = 0f
    private var startTapeHighlight = 0f

    private var targetBassHighlight = 0f
    private var targetTrebleHighlight = 0f
    private var targetStereoHighlight = 0f
    private var targetTapeHighlight = 0f

    private val emphasisAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        interpolator = DecelerateInterpolator(1.6f)
        addUpdateListener { animator ->
            val f = animator.animatedValue as Float
            bassHighlight = startBassHighlight + (targetBassHighlight - startBassHighlight) * f
            trebleHighlight = startTrebleHighlight + (targetTrebleHighlight - startTrebleHighlight) * f
            stereoHighlight = startStereoHighlight + (targetStereoHighlight - startStereoHighlight) * f
            tapeHighlight = startTapeHighlight + (targetTapeHighlight - startTapeHighlight) * f
            postInvalidateOnAnimation()
        }
    }

    // Theme colors
    private var primaryAccent = 0xFF6B6554.toInt()
    private var secondaryAccent = 0xFF8C8573.toInt()
    private var warmAccent = WARM_TERRACOTTA
    private var primaryTextColor = 0xFF2B2924.toInt()
    private var secondaryTextColor = 0x882B2924.toInt()
    private var surfaceColor = 0xFFF7F5F0.toInt()
    private var dividerColor = 0x40000000.toInt()
    private var onAccentTextColor = Color.WHITE

    // Precomputed coupling constant for exact node intersection at T_BASS and T_TREBLE
    private val lobeCoupling: Float = run {
        val d = (T_TREBLE - T_BASS) / LOBE_SIGMA
        exp(-d * d)
    }

    init {
        if (!isInEditMode) {
            val regular = TypeFace.getTypeFace(
                    AppearancePreferences.getAppFont(), TypefaceStyle.REGULAR.style, context
            )
            scalePaint.typeface = regular
            subScalePaint.typeface = regular
        } else {
            bassDb = -5.7f
            trebleDb = 3.9f
            stereoWidth = 1.28f
            tapeSaturation = 1.68f
        }

        updateColors()
    }

    private fun updateColors() {
        if (!isInEditMode) {
            primaryAccent = ThemeManager.accent.primaryAccentColor
            secondaryAccent = ThemeManager.accent.secondaryAccentColor
            primaryTextColor = ThemeManager.theme.textViewTheme.primaryTextColor
            secondaryTextColor = ThemeManager.theme.textViewTheme.secondaryTextColor
            dividerColor = ThemeManager.theme.viewGroupTheme.dividerColor
            surfaceColor = ThemeManager.theme.viewGroupTheme.backgroundColor
        } else {
            primaryAccent = 0xFF6B6554.toInt()
            secondaryAccent = 0xFF8C8573.toInt()
            primaryTextColor = 0xFF2B2924.toInt()
            secondaryTextColor = 0x882B2924.toInt()
            dividerColor = 0x40000000.toInt()
            surfaceColor = 0xFFF7F5F0.toInt()
        }

        // Blend theme accent toward warm analog terracotta so Tape Saturation stays harmonious
        warmAccent = ColorUtils.blendARGB(primaryAccent, WARM_TERRACOTTA, 0.62f)

        onAccentTextColor = if (ColorUtils.calculateLuminance(primaryAccent) > 0.5) {
            Color.BLACK
        } else {
            Color.WHITE
        }

        gridPaint.color = ColorUtils.setAlphaComponent(dividerColor, 48)
        subGridPaint.color = ColorUtils.setAlphaComponent(dividerColor, 22)
        zeroLinePaint.color = ColorUtils.setAlphaComponent(dividerColor, 140)

        scalePaint.color = ColorUtils.setAlphaComponent(primaryTextColor, 180)
        subScalePaint.color = ColorUtils.setAlphaComponent(secondaryTextColor, 110)

        wavePaint.color = primaryAccent
        wavePaint.setShadowLayer(
                6f * density, 0f, 0f,
                ColorUtils.setAlphaComponent(primaryAccent, 70)
        )

        stereoFillPaint.color = ColorUtils.setAlphaComponent(primaryAccent, 26)
        stereoStrokePaint.color = ColorUtils.setAlphaComponent(primaryAccent, 115)
        stereoNarrowStrokePaint.color = ColorUtils.setAlphaComponent(primaryAccent, 130)

        tapeOvertonePaint.color = ColorUtils.setAlphaComponent(warmAccent, 200)

        nodeOutlinePaint.color = surfaceColor
        nodeHaloPaint.color = ColorUtils.setAlphaComponent(primaryAccent, 48)
        nodeFillPaint.color = primaryAccent

        updateShaders()
    }

    private fun updateLayoutBounds(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return

        val labelWidth = max(scalePaint.measureText("+12"), scalePaint.measureText("-12"))
        val plotLeft = labelWidth + textPadding + gridOvershoot
        val plotRight = (w - gridOvershoot - endPadding).coerceAtLeast(plotLeft + 48f * density)
        val plotTop = verticalPadding
        val plotBottom = (h - verticalPadding).coerceAtLeast(plotTop + 48f * density)

        graphRect.set(plotLeft, plotTop, plotRight, plotBottom)
    }

    private fun updateShaders() {
        if (graphRect.width() <= 0f || graphRect.height() <= 0f) return

        wavePaint.shader = LinearGradient(
                graphRect.left, graphRect.centerY(),
                graphRect.right, graphRect.centerY(),
                primaryAccent,
                secondaryAccent,
                Shader.TileMode.CLAMP
        )

        val tapeNorm = (tapeSaturation / 4f).coerceIn(0f, 1f)
        val peakAlpha = (18 + (tapeNorm * 102)).roundToInt().coerceIn(0, 130)
        val centerAlpha = (4 + (tapeNorm * 16)).roundToInt().coerceIn(0, 32)

        tapeFillPaint.shader = LinearGradient(
                graphRect.centerX(), graphRect.top,
                graphRect.centerX(), graphRect.bottom,
                intArrayOf(
                        ColorUtils.setAlphaComponent(warmAccent, peakAlpha),
                        ColorUtils.setAlphaComponent(warmAccent, centerAlpha),
                        ColorUtils.setAlphaComponent(warmAccent, peakAlpha)
                ),
                floatArrayOf(0.08f, 0.5f, 0.92f),
                Shader.TileMode.CLAMP
        )
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val wMode = MeasureSpec.getMode(widthMeasureSpec)
        val hMode = MeasureSpec.getMode(heightMeasureSpec)
        val wSize = MeasureSpec.getSize(widthMeasureSpec)
        val hSize = MeasureSpec.getSize(heightMeasureSpec)

        val width = if (wMode == MeasureSpec.UNSPECIFIED) (320f * density).roundToInt() else wSize
        val idealHeight = (width * 0.72f).roundToInt()

        val height = when (hMode) {
            MeasureSpec.EXACTLY -> hSize
            MeasureSpec.AT_MOST -> minOf(idealHeight, hSize)
            else -> idealHeight
        }

        setMeasuredDimension(width, height)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateLayoutBounds(w, h)
        updateShaders()
    }

    fun setState(bass: Float, treble: Float, stereoWidth: Float, tapeSaturation: Float) {
        val newTape = tapeSaturation.coerceIn(0f, 4f)
        val tapeChanged = newTape != this.tapeSaturation

        this.bassDb = bass.coerceIn(-12f, 12f)
        this.trebleDb = treble.coerceIn(-12f, 12f)
        this.stereoWidth = stereoWidth.coerceIn(0f, 2f)
        this.tapeSaturation = newTape

        bassLabel = formatDb(this.bassDb)
        trebleLabel = formatDb(this.trebleDb)
        stereoLabel = formatStereo(this.stereoWidth)
        tapeLabel = formatTape(this.tapeSaturation)

        if (tapeChanged) {
            updateShaders()
        }
        invalidate()
    }

    /** Smoothly highlight a specific parameter's visual layer and node while dragging. */
    fun setActiveAxis(axis: Axis?) {
        if (activeAxis == axis) return
        activeAxis = axis

        startBassHighlight = bassHighlight
        startTrebleHighlight = trebleHighlight
        startStereoHighlight = stereoHighlight
        startTapeHighlight = tapeHighlight

        targetBassHighlight = if (axis == Axis.BASS) 1f else 0f
        targetTrebleHighlight = if (axis == Axis.TREBLE) 1f else 0f
        targetStereoHighlight = if (axis == Axis.STEREO) 1f else 0f
        targetTapeHighlight = if (axis == Axis.TAPE) 1f else 0f

        if (isInEditMode) {
            bassHighlight = targetBassHighlight
            trebleHighlight = targetTrebleHighlight
            stereoHighlight = targetStereoHighlight
            tapeHighlight = targetTapeHighlight
            invalidate()
            return
        }

        val isActivating = axis != null
        emphasisAnimator.cancel()
        emphasisAnimator.duration = if (isActivating) 200L else 260L
        emphasisAnimator.start()
    }

    private fun formatDb(value: Float): String {
        if (abs(value) < 0.05f) return "0.0 dB"
        val sign = if (value > 0f) "+" else ""
        return String.format(Locale.getDefault(), "%s%.1f dB", sign, value)
    }

    private fun formatStereo(width: Float): String {
        val percent = ((width - 1f) * 100f).roundToInt()
        return when {
            percent > 0 -> "+$percent%"
            percent < 0 -> "$percent%"
            else -> "0%"
        }
    }

    private fun formatTape(saturation: Float): String {
        val percent = ((saturation / 4f) * 100f).roundToInt().coerceIn(0, 100)
        return if (percent <= 0) "Off" else "$percent%"
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (graphRect.width() <= 0f || graphRect.height() <= 0f) return

        drawGrid(canvas)
        drawGridLabels(canvas)

        sampleCurve()

        drawStereoLayer(canvas)
        drawTapeLayer(canvas)
        drawPrimaryCurve(canvas)
        drawControlNodes(canvas)
    }

    private fun drawGridLabels(canvas: Canvas) {
        val gridLeft = graphRect.left - gridOvershoot
        val top = graphRect.top
        val height = graphRect.height()

        for (i in dbLabels.indices) {
            val y = top + height * (i.toFloat() / (dbLabels.size - 1))
            val isMainLabel = i % 2 == 0
            val currentPaint = if (isMainLabel) scalePaint else subScalePaint
            val text = dbLabels[i]
            val textCenterOffset = -(currentPaint.ascent() + currentPaint.descent()) / 2f
            canvas.drawText(
                    text,
                    gridLeft - textPadding - currentPaint.measureText(text),
                    y + textCenterOffset,
                    currentPaint
            )
        }
    }

    private fun drawGrid(canvas: Canvas) {
        val gridLeft = graphRect.left - gridOvershoot
        val gridRight = graphRect.right + gridOvershoot
        val gridTop = graphRect.top - gridOvershoot
        val gridBottom = graphRect.bottom + gridOvershoot

        val left = graphRect.left
        val top = graphRect.top
        val width = graphRect.width()
        val height = graphRect.height()

        // Open-ended vertical divisions
        val verticalCols = 12
        for (i in 0..verticalCols) {
            val x = left + width * (i.toFloat() / verticalCols)
            val paint = if (i % 2 == 0) gridPaint else subGridPaint
            canvas.drawLine(x, gridTop, x, gridBottom, paint)
        }

        // Open-ended horizontal dB lines
        val horizontalRows = 8
        for (i in 0..horizontalRows) {
            val y = top + height * (i.toFloat() / horizontalRows)
            val paint = when {
                i == 4 -> zeroLinePaint
                i % 2 == 0 -> gridPaint
                else -> subGridPaint
            }
            canvas.drawLine(gridLeft, y, gridRight, y, paint)
        }
    }

    private fun sampleCurve() {
        val left = graphRect.left
        val width = graphRect.width()
        val zeroY = graphRect.centerY()
        val halfH = graphRect.height() / 2f

        // Solve 2x2 lobe weights so curve intersects exact Bass & Treble dB at T_BASS and T_TREBLE
        val det = 1f - lobeCoupling * lobeCoupling
        val weightBass = (bassDb - lobeCoupling * trebleDb) / det
        val weightTreble = (trebleDb - lobeCoupling * bassDb) / det

        mainPath.reset()
        for (i in 0 until SAMPLE_COUNT) {
            val t = i.toFloat() / (SAMPLE_COUNT - 1)
            val dB = (t - T_BASS) / LOBE_SIGMA
            val dT = (t - T_TREBLE) / LOBE_SIGMA
            val dbValue = (weightBass * exp(-dB * dB) + weightTreble * exp(-dT * dT))
                .coerceIn(-12f, 12f)

            val x = left + t * width
            val y = zeroY - (dbValue / 12f) * halfH

            sampleX[i] = x
            sampleY[i] = y

            if (i == 0) {
                mainPath.moveTo(x, y)
            } else {
                mainPath.lineTo(x, y)
            }
        }
    }

    private fun stereoSpreadPx(): Float {
        val delta = abs(stereoWidth - 1f).coerceIn(0f, 1f)
        if (delta < 0.005f) return 0f
        val maxSpread = if (stereoWidth > 1f) {
            graphRect.height() * 0.175f
        } else {
            graphRect.height() * 0.085f
        }
        return delta.pow(0.75f) * maxSpread
    }

    private fun drawStereoLayer(canvas: Canvas) {
        val spread = stereoSpreadPx()
        if (spread <= 0.5f) return

        upperStereoPath.reset()
        lowerStereoPath.reset()
        stereoRibbonPath.reset()

        for (i in 0 until SAMPLE_COUNT) {
            val x = sampleX[i]
            val yUp = (sampleY[i] - spread).coerceIn(graphRect.top, graphRect.bottom)
            val yDown = (sampleY[i] + spread).coerceIn(graphRect.top, graphRect.bottom)

            if (i == 0) {
                upperStereoPath.moveTo(x, yUp)
                lowerStereoPath.moveTo(x, yDown)
                stereoRibbonPath.moveTo(x, yUp)
            } else {
                upperStereoPath.lineTo(x, yUp)
                lowerStereoPath.lineTo(x, yDown)
                stereoRibbonPath.lineTo(x, yUp)
            }
        }

        for (i in SAMPLE_COUNT - 1 downTo 0) {
            val yDown = (sampleY[i] + spread).coerceIn(graphRect.top, graphRect.bottom)
            stereoRibbonPath.lineTo(sampleX[i], yDown)
        }
        stereoRibbonPath.close()

        stereoFillPaint.alpha = (24f + 20f * stereoHighlight).roundToInt()
        canvas.drawPath(stereoRibbonPath, stereoFillPaint)

        val edgePaint = if (stereoWidth >= 1f) stereoStrokePaint else stereoNarrowStrokePaint
        edgePaint.alpha = (115f + 70f * stereoHighlight).roundToInt()
        canvas.drawPath(upperStereoPath, edgePaint)
        canvas.drawPath(lowerStereoPath, edgePaint)
    }

    private fun drawTapeLayer(canvas: Canvas) {
        val tapeNorm = (tapeSaturation / 4f).coerceIn(0f, 1f)
        if (tapeNorm < 0.005f) return

        val zeroY = graphRect.centerY()

        // Warm harmonic underfill between the primary curve and 0.0 dB
        tapeFillPath.reset()
        tapeFillPath.moveTo(sampleX[0], zeroY)
        for (i in 0 until SAMPLE_COUNT) {
            tapeFillPath.lineTo(sampleX[i], sampleY[i])
        }
        tapeFillPath.lineTo(sampleX[SAMPLE_COUNT - 1], zeroY)
        tapeFillPath.close()

        canvas.drawPath(tapeFillPath, tapeFillPaint)

        // Dotted harmonic shimmer hugging the main contour
        val maxRipple = graphRect.height() * 0.075f * tapeNorm
        tapeOvertonePath.reset()
        for (i in 0 until SAMPLE_COUNT) {
            val t = i.toFloat() / (SAMPLE_COUNT - 1)
            val ripple = sin(t * 4.5f * PI.toFloat()) * maxRipple
            val y = (sampleY[i] + ripple).coerceIn(graphRect.top, graphRect.bottom)
            if (i == 0) {
                tapeOvertonePath.moveTo(sampleX[i], y)
            } else {
                tapeOvertonePath.lineTo(sampleX[i], y)
            }
        }

        val baseAlpha = 110f + 60f * tapeHighlight
        tapeOvertonePaint.alpha = (baseAlpha + tapeNorm * 85f)
            .roundToInt()
            .coerceIn(0, 255)
        canvas.drawPath(tapeOvertonePath, tapeOvertonePaint)
    }

    private fun drawPrimaryCurve(canvas: Canvas) {
        val curveEmphasis = max(bassHighlight, trebleHighlight)
        wavePaint.strokeWidth = (2.25f + 0.5f * curveEmphasis) * density
        canvas.drawPath(mainPath, wavePaint)
    }

    private fun bassNodeX(): Float = graphRect.left + T_BASS * graphRect.width()
    private fun bassNodeY(): Float = graphRect.centerY() - (bassDb / 12f) * (graphRect.height() / 2f)
    private fun trebleNodeX(): Float = graphRect.left + T_TREBLE * graphRect.width()
    private fun trebleNodeY(): Float = graphRect.centerY() - (trebleDb / 12f) * (graphRect.height() / 2f)

    private fun drawControlNodes(canvas: Canvas) {
        drawNode(canvas, bassNodeX(), bassNodeY(), bassHighlight)
        drawNode(canvas, trebleNodeX(), trebleNodeY(), trebleHighlight)
    }

    private fun drawNode(canvas: Canvas, x: Float, y: Float, highlightProgress: Float) {
        if (highlightProgress > 0.001f) {
            nodeHaloPaint.alpha = (52f * highlightProgress).toInt()
            val haloRadius = (6f + 9.5f * highlightProgress) * density
            canvas.drawCircle(x, y, haloRadius, nodeHaloPaint)
        }

        val handleGrow = 0.8f * highlightProgress
        nodeOutlinePaint.color = surfaceColor
        canvas.drawCircle(x, y, (7.5f + handleGrow) * density, nodeOutlinePaint)
        canvas.drawCircle(x, y, (5.5f + handleGrow) * density, nodeFillPaint)
    }

    private var draggingAxis: Axis? = null
    private var initialDragDb = 0f
    private var startDragY = 0f

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (graphRect.height() <= 0f) return super.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent.requestDisallowInterceptTouchEvent(true)

                val distBass = hypot(event.x - bassNodeX(), event.y - bassNodeY())
                val distTreble = hypot(event.x - trebleNodeX(), event.y - trebleNodeY())
                val directHitRadius = 36f * density

                draggingAxis = when {
                    distBass <= directHitRadius && distBass <= distTreble -> Axis.BASS
                    distTreble <= directHitRadius -> Axis.TREBLE
                    event.x < graphRect.centerX() -> Axis.BASS
                    else -> Axis.TREBLE
                }

                initialDragDb = if (draggingAxis == Axis.BASS) bassDb else trebleDb
                startDragY = event.y
                setActiveAxis(draggingAxis)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val axis = draggingAxis ?: return false
                val dy = event.y - startDragY
                val halfH = graphRect.height() / 2f
                val deltaDb = (-dy / halfH) * 12f
                val newDb = (initialDragDb + deltaDb).coerceIn(-12f, 12f)

                if (axis == Axis.BASS && newDb != bassDb) {
                    bassDb = newDb
                    bassLabel = formatDb(bassDb)
                    listener?.onBassChanged(bassDb)
                    invalidate()
                } else if (axis == Axis.TREBLE && newDb != trebleDb) {
                    trebleDb = newDb
                    trebleLabel = formatDb(trebleDb)
                    listener?.onTrebleChanged(trebleDb)
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent.requestDisallowInterceptTouchEvent(false)
                draggingAxis = null
                setActiveAxis(null)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onThemeChanged(theme: Theme, animate: Boolean) {
        updateColors()
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!isInEditMode) ThemeManager.addListener(this)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        emphasisAnimator.cancel()
        if (!isInEditMode) ThemeManager.removeListener(this)
    }
}