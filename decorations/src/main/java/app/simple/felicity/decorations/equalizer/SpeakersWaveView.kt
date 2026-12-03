package app.simple.felicity.decorations.equalizer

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
import android.view.View
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.withSave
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
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

class SpeakersWaveView @JvmOverloads constructor(
        context: Context,
        attrs: AttributeSet? = null,
        defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), ThemeChangedListener {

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

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }

    private val subGridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }

    private val zeroLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.25f * density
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

    // Control Nodes (Bass / Treble)
    private val nodeHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val nodeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    // Typography
    private val scalePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 9f, resources.displayMetrics)
        textAlign = Paint.Align.RIGHT
    }

    private val subScalePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 7f, resources.displayMetrics)
        textAlign = Paint.Align.RIGHT
    }

    private val cardRadius = if (isInEditMode) {
        20f
    } else {
        AppearancePreferences.getCornerRadius()
    }

    // Pre-allocated geometry & sample buffers (zero allocations in onDraw)
    private val cardRect = RectF()
    private val graphRect = RectF()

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
            // Sample preview state matching mockup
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


        gridPaint.color = ColorUtils.setAlphaComponent(dividerColor, 64)
        subGridPaint.color = ColorUtils.setAlphaComponent(dividerColor, 20)
        zeroLinePaint.color = ColorUtils.setAlphaComponent(dividerColor, 175)

        scalePaint.color = secondaryTextColor
        subScalePaint.color = ColorUtils.setAlphaComponent(secondaryTextColor, 100)


        wavePaint.color = primaryAccent
        wavePaint.setShadowLayer(
                6f * density, 0f, 0f,
                ColorUtils.setAlphaComponent(primaryAccent, 70)
        )

        stereoFillPaint.color = ColorUtils.setAlphaComponent(primaryAccent, 26)
        stereoStrokePaint.color = ColorUtils.setAlphaComponent(primaryAccent, 115)
        stereoNarrowStrokePaint.color = ColorUtils.setAlphaComponent(primaryAccent, 130)

        tapeOvertonePaint.color = ColorUtils.setAlphaComponent(warmAccent, 200)

        nodeHaloPaint.color = ColorUtils.setAlphaComponent(primaryAccent, 42)
        nodeFillPaint.color = primaryAccent

        updateShaders()
    }

    private fun updateLayoutBounds(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return

        val strokeInset = 1f * density
        cardRect.set(strokeInset, strokeInset, w - strokeInset, h - strokeInset)

        graphRect.set(
                36f * density,
                18f * density,
                w - 22f * density,
                (h - 18f * density).coerceAtLeast(48f * density)
        )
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

        borderPaint.shader = LinearGradient(
                graphRect.left, graphRect.top,
                graphRect.right, graphRect.bottom,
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
        val idealHeight = (width * 0.86f).roundToInt()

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
        this.bassDb = bass.coerceIn(-12f, 12f)
        this.trebleDb = treble.coerceIn(-12f, 12f)
        this.stereoWidth = stereoWidth.coerceIn(0f, 2f)
        this.tapeSaturation = tapeSaturation.coerceIn(0f, 4f)

        bassLabel = formatDb(this.bassDb)
        trebleLabel = formatDb(this.trebleDb)
        stereoLabel = formatStereo(this.stereoWidth)
        tapeLabel = formatTape(this.tapeSaturation)

        updateShaders()
        invalidate()
    }

    /** Highlight a specific parameter's visual layer and bottom pill while dragging its knob. */
    fun setActiveAxis(axis: Axis?) {
        if (activeAxis != axis) {
            activeAxis = axis
            invalidate()
        }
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

    private val clipPath = Path()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (graphRect.width() <= 0f || graphRect.height() <= 0f) return

        // Draw values (dB labels) outside the clip
        drawGridLabels(canvas)

        sampleCurve()

        // Clip plotted waveforms cleanly to the graph area
        canvas.withSave {
            clipPath.reset()
            clipPath.addRoundRect(graphRect, cardRadius, cardRadius, Path.Direction.CW)
            canvas.clipPath(clipPath)

            drawGrid(canvas)
            drawStereoLayer(canvas)
            drawTapeLayer(canvas)
            drawPrimaryCurve(canvas)

        }

        // Draw the rounded border outline around the graph area
        canvas.drawRoundRect(graphRect, cardRadius, cardRadius, borderPaint)

        drawControlNodes(canvas)
    }

    private fun drawGridLabels(canvas: Canvas) {
        val left = graphRect.left
        val top = graphRect.top
        val height = graphRect.height()

        val dbLabels = arrayOf("+12", "+9", "+6", "+3", "0.0", "-3", "-6", "-9", "-12")
        val labelX = left - 6f * density

        for (i in dbLabels.indices) {
            val y = top + height * (i.toFloat() / (dbLabels.size - 1))
            val isMainLabel = i % 2 == 0
            val currentPaint = if (isMainLabel) scalePaint else subScalePaint
            val textCenterOffset = -(currentPaint.ascent() + currentPaint.descent()) / 2f
            canvas.drawText(dbLabels[i], labelX, y + textCenterOffset, currentPaint)
        }
    }

    private fun drawGrid(canvas: Canvas) {
        val left = graphRect.left
        val right = graphRect.right
        val top = graphRect.top
        val bottom = graphRect.bottom
        val height = graphRect.height()
        val width = graphRect.width()

        // Vertical divisions (12 columns for softer sub values)
        val verticalCols = 12
        for (i in 0..verticalCols) {
            val x = left + width * (i.toFloat() / verticalCols)
            val paint = if (i % 2 == 0) gridPaint else subGridPaint
            canvas.drawLine(x, top, x, bottom, paint)
        }

        // Horizontal dB lines (8 intervals for sub values)
        val horizontalRows = 8
        for (i in 0..horizontalRows) {
            val y = top + height * (i.toFloat() / horizontalRows)
            val paint = when {
                i == 4 -> zeroLinePaint
                i % 2 == 0 -> gridPaint
                else -> subGridPaint
            }
            canvas.drawLine(left, y, right, y, paint)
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

        val isStereoActive = activeAxis == Axis.STEREO
        stereoFillPaint.alpha = if (isStereoActive) 44 else 24
        canvas.drawPath(stereoRibbonPath, stereoFillPaint)

        val edgePaint = if (stereoWidth >= 1f) stereoStrokePaint else stereoNarrowStrokePaint
        edgePaint.alpha = if (isStereoActive) 185 else 115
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

        val isTapeActive = activeAxis == Axis.TAPE
        tapeOvertonePaint.alpha = ((if (isTapeActive) 170 else 110) + tapeNorm * 85)
            .roundToInt()
            .coerceIn(0, 255)
        canvas.drawPath(tapeOvertonePath, tapeOvertonePaint)
    }

    private fun drawPrimaryCurve(canvas: Canvas) {
        val emphasized = activeAxis == Axis.BASS || activeAxis == Axis.TREBLE
        wavePaint.strokeWidth = (if (emphasized) 2.75f else 2.25f) * density
        canvas.drawPath(mainPath, wavePaint)
    }

    private fun drawControlNodes(canvas: Canvas) {
        val bassX = graphRect.left + T_BASS * graphRect.width()
        val bassY = graphRect.centerY() - (bassDb / 12f) * (graphRect.height() / 2f)

        val trebleX = graphRect.left + T_TREBLE * graphRect.width()
        val trebleY = graphRect.centerY() - (trebleDb / 12f) * (graphRect.height() / 2f)

        drawNode(canvas, bassX, bassY, activeAxis == Axis.BASS)
        drawNode(canvas, trebleX, trebleY, activeAxis == Axis.TREBLE)
    }

    private fun drawNode(canvas: Canvas, x: Float, y: Float, isActive: Boolean) {
        if (isActive) {
            canvas.drawCircle(x, y, 10.5f * density, nodeHaloPaint)
        }
        val radius = (if (isActive) 5.5f else 4.5f) * density
        canvas.drawCircle(x, y, radius, nodeFillPaint)
    }

    override fun onThemeChanged(theme: Theme, animate: Boolean) {
        updateColors()
        invalidate()
    }
}