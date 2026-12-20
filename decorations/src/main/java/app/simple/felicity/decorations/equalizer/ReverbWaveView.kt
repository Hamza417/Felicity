package app.simple.felicity.decorations.equalizer

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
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
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow

class ReverbWaveView @JvmOverloads constructor(
        context: Context,
        attrs: AttributeSet? = null,
        defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), ThemeChangedListener {

    interface Listener {
        fun onMixChanged(mix: Float)
        fun onFadeChanged(fade: Float) // fade in [0..1]
    }

    enum class Axis {
        MIX, FADE, SIZE, DAMP
    }

    private val density = resources.displayMetrics.density
    private val gridOvershoot = 8f * density

    // Grid lines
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

    // Main curve and fill
    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.25f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    // Damp curve
    private val dampPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        strokeCap = Paint.Cap.ROUND
        pathEffect = DashPathEffect(floatArrayOf(4f * density, 4f * density), 0f)
    }

    // Early reflections
    private val reflectionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        strokeCap = Paint.Cap.ROUND
    }

    // Dry spike
    private val drySpikePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        strokeCap = Paint.Cap.ROUND
    }

    // Handle
    private val handleOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val handleHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val handleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    // Text labels
    private val scalePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 9f, resources.displayMetrics)
        textAlign = Paint.Align.LEFT
        fontFeatureSettings = "tnum"
    }

    // Pre-allocated paths
    private val mainPath = Path()
    private val fillPath = Path()
    private val dampPath = Path()

    private val textPadding = 8f * density
    private val topPadding = gridOvershoot + 10f * density
    private val endPadding = 8f * density

    private var plotStartX = 0f
    private var plotEndX = 0f
    private var plotW = 0f
    private var plotTop = 0f
    private var plotBottom = 0f
    private var plotH = 0f

    // State
    private var mix = 0.5f // 0..1
    private var fade = 0.5f // 0..1 mapped to 0.35s..5.5s
    private var size = 0.5f // 0..1
    private var damp = 0.5f // 0..1

    private var activeAxis: Axis? = null
    var listener: Listener? = null

    // Colors
    private var primaryAccent = 0xFF6B5360.toInt()
    private var secondaryAccent = 0xFF8C7380.toInt()
    private var primaryTextColor = 0xFF2B2924.toInt()
    private var dividerColor = 0x40000000.toInt()
    private var surfaceColor = 0xFFF7F5F0.toInt()

    private val dbLabels = arrayOf("0", "-20", "-40", "-60")
    private val timeLabels = arrayOf("0s", "1s", "2s", "3s", "4s", "5s", "6s")
    private val vLabels = floatArrayOf(0f, 1f / 6f, 2f / 6f, 3f / 6f, 4f / 6f, 5f / 6f, 1f)

    // Deterministic reflection height weights
    private val reflectionWeights = floatArrayOf(
            0.92f, 0.68f, 0.86f, 0.54f, 0.90f, 0.62f, 0.78f, 0.48f,
            0.84f, 0.58f, 0.74f, 0.50f, 0.80f, 0.46f, 0.70f, 0.52f,
            0.66f, 0.44f, 0.60f, 0.42f, 0.56f, 0.38f
    )

    // Animated emphasis state
    private var waveAlpha = 215f
    private var dampAlpha = 125f
    private var sizeAlpha = 95f
    private var handleHighlightProgress = 0f

    private var startWaveAlpha = waveAlpha
    private var startDampAlpha = dampAlpha
    private var startSizeAlpha = sizeAlpha
    private var startHandleHighlight = handleHighlightProgress

    private var targetWaveAlpha = waveAlpha
    private var targetDampAlpha = dampAlpha
    private var targetSizeAlpha = sizeAlpha
    private var targetHandleHighlight = handleHighlightProgress

    private val emphasisAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        interpolator = DecelerateInterpolator(1.6f)
        addUpdateListener { animator ->
            val fraction = animator.animatedValue as Float
            waveAlpha = startWaveAlpha + (targetWaveAlpha - startWaveAlpha) * fraction
            dampAlpha = startDampAlpha + (targetDampAlpha - startDampAlpha) * fraction
            sizeAlpha = startSizeAlpha + (targetSizeAlpha - startSizeAlpha) * fraction
            handleHighlightProgress = startHandleHighlight + (targetHandleHighlight - startHandleHighlight) * fraction
            postInvalidateOnAnimation()
        }
    }

    init {
        if (!isInEditMode) {
            val regular = TypeFace.getTypeFace(AppearancePreferences.getAppFont(), TypefaceStyle.REGULAR.style, context)
            scalePaint.typeface = regular
        } else {
            mix = 0.41f
            fade = 0.85f
            size = 0.74f
            damp = 0.77f
        }
        updateColors()
    }

    private fun updateColors() {
        if (!isInEditMode) {
            primaryAccent = ThemeManager.accent.primaryAccentColor
            secondaryAccent = ThemeManager.accent.secondaryAccentColor
            primaryTextColor = ThemeManager.theme.textViewTheme.primaryTextColor
            dividerColor = ThemeManager.theme.viewGroupTheme.dividerColor
            surfaceColor = ThemeManager.theme.viewGroupTheme.backgroundColor
        } else {
            primaryAccent = 0xFF6B5360.toInt()
            secondaryAccent = 0xFF8C7380.toInt()
            primaryTextColor = 0xFF2B2924.toInt()
            dividerColor = 0x40000000.toInt()
            surfaceColor = 0xFFF7F5F0.toInt()
        }

        gridPaint.color = ColorUtils.setAlphaComponent(dividerColor, 48)
        subGridPaint.color = ColorUtils.setAlphaComponent(dividerColor, 32)
        scalePaint.color = ColorUtils.setAlphaComponent(primaryTextColor, 180)

        wavePaint.color = primaryAccent
        dampPaint.color = primaryAccent
        reflectionPaint.color = primaryAccent
        drySpikePaint.color = primaryTextColor

        handleFillPaint.color = primaryAccent
        handleHaloPaint.color = ColorUtils.setAlphaComponent(primaryAccent, 48)

        updateShaders()
    }

    private fun updateShaders() {
        if (plotW <= 0f || plotH <= 0f) return

        fillPaint.shader = LinearGradient(
                plotStartX, plotTop,
                plotStartX, plotBottom,
                ColorUtils.setAlphaComponent(primaryAccent, 115),
                ColorUtils.setAlphaComponent(primaryAccent, 8),
                Shader.TileMode.CLAMP
        )
    }

    fun setState(mix: Float, fade: Float, size: Float, damp: Float) {
        this.mix = mix.coerceIn(0f, 1f)
        this.fade = fade.coerceIn(0f, 1f)
        this.size = size.coerceIn(0f, 1f)
        this.damp = damp.coerceIn(0f, 1f)
        invalidate()
    }

    fun setActiveAxis(axis: Axis?) {
        if (this.activeAxis == axis) return
        this.activeAxis = axis

        startWaveAlpha = waveAlpha
        startDampAlpha = dampAlpha
        startSizeAlpha = sizeAlpha
        startHandleHighlight = handleHighlightProgress

        targetWaveAlpha = if (axis == Axis.FADE || axis == Axis.MIX) 255f else 215f
        targetDampAlpha = if (axis == Axis.DAMP) 255f else 125f
        targetSizeAlpha = if (axis == Axis.SIZE) 210f else 95f
        targetHandleHighlight = if (axis == Axis.FADE || axis == Axis.MIX) 1f else 0f

        if (isInEditMode) {
            waveAlpha = targetWaveAlpha
            dampAlpha = targetDampAlpha
            sizeAlpha = targetSizeAlpha
            handleHighlightProgress = targetHandleHighlight
            invalidate()
            return
        }

        emphasisAnimator.cancel()
        emphasisAnimator.duration = if (targetHandleHighlight > startHandleHighlight) 200L else 260L
        emphasisAnimator.start()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val labelWidth = scalePaint.measureText("-60")
        val lastLabelHalfWidth = scalePaint.measureText(timeLabels.last()) / 2f
        val fontHeight = scalePaint.descent() - scalePaint.ascent()

        plotStartX = labelWidth + textPadding + gridOvershoot
        plotEndX = w - max(gridOvershoot + endPadding, lastLabelHalfWidth + 4f * density)
        plotW = (plotEndX - plotStartX).coerceAtLeast(1f)

        plotTop = topPadding
        plotBottom = h - (fontHeight + textPadding + gridOvershoot + 2f * density)
        plotH = (plotBottom - plotTop).coerceAtLeast(1f)

        updateShaders()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val wMode = MeasureSpec.getMode(widthMeasureSpec)
        val hMode = MeasureSpec.getMode(heightMeasureSpec)
        val wSize = MeasureSpec.getSize(widthMeasureSpec)
        val hSize = MeasureSpec.getSize(heightMeasureSpec)

        val width = if (wMode == MeasureSpec.UNSPECIFIED) (320f * density).toInt() else wSize
        val idealHeight = (width * 0.65f).toInt()

        val height = when (hMode) {
            MeasureSpec.EXACTLY -> hSize
            MeasureSpec.AT_MOST -> minOf(idealHeight, hSize)
            else -> idealHeight
        }

        setMeasuredDimension(width, height)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (plotW <= 1f || plotH <= 1f) return

        val gridLeft = plotStartX - gridOvershoot
        val gridRight = plotEndX + gridOvershoot
        val gridTop = plotTop - gridOvershoot
        val gridBottom = plotBottom + gridOvershoot

        // Open-ended horizontal grid lines & Y-axis dB labels
        val textVerticalOffset = (scalePaint.descent() + scalePaint.ascent()) / 2f
        for (i in dbLabels.indices) {
            val y = plotTop + plotH * (i / (dbLabels.size - 1).toFloat())
            canvas.drawLine(gridLeft, y, gridRight, y, gridPaint)

            val label = dbLabels[i]
            canvas.drawText(
                    label,
                    gridLeft - textPadding - scalePaint.measureText(label),
                    y - textVerticalOffset,
                    scalePaint
            )
        }

        // Open-ended vertical grid lines & X-axis time labels
        val timeY = height - scalePaint.descent() - 2f * density
        for (i in timeLabels.indices) {
            val x = plotStartX + vLabels[i] * plotW
            canvas.drawLine(x, gridTop, x, gridBottom, subGridPaint)

            val text = timeLabels[i]
            canvas.drawText(text, x - scalePaint.measureText(text) / 2f, timeY, scalePaint)
        }

        // Perceptual vertical scaling so mid-mix uses the canvas generously
        val visualMix = if (mix <= 0.001f) 0f else mix.pow(0.55f) * 0.94f

        val tauMin = 0.35f
        val tauMax = 5.5f
        val tau = tauMin + fade * (tauMax - tauMin)
        val hfTau = tau * (1.0f - damp * 0.78f)

        val tauNorm = tau / 6f
        val hfTauNorm = hfTau / 6f

        // Smooth continuous attack-decay parameters
        val attackTau = 0.009f + size * 0.011f
        val peakT = attackTau * ln(1f + tauNorm / attackTau)
        val peakVal = (1f - exp(-peakT / attackTau)) * exp(-peakT / tauNorm)
        val normFactor = if (peakVal > 0f) 1f / peakVal else 1f

        // Build curves
        val points = 180
        mainPath.reset()
        fillPath.reset()
        dampPath.reset()

        for (i in 0..points) {
            val t = i.toFloat() / points
            val x = plotStartX + t * plotW

            val attack = 1f - exp(-t / attackTau)
            val amp = (visualMix * attack * exp(-t / tauNorm) * normFactor).coerceIn(0f, 1f)
            val hfAmp = (visualMix * attack * exp(-t / hfTauNorm) * normFactor).coerceIn(0f, amp)

            val y = plotBottom - amp * plotH
            val hfY = plotBottom - hfAmp * plotH

            if (i == 0) {
                mainPath.moveTo(x, plotBottom)
                fillPath.moveTo(x, plotBottom)
                dampPath.moveTo(x, plotBottom)
            } else {
                mainPath.lineTo(x, y)
                fillPath.lineTo(x, y)
                dampPath.lineTo(x, hfY)
            }
        }

        fillPath.lineTo(plotEndX, plotBottom)
        fillPath.close()

        wavePaint.alpha = waveAlpha.toInt()
        dampPaint.alpha = dampAlpha.toInt()
        fillPaint.alpha = if (visualMix <= 0.001f) 0 else (255f * (0.45f + 0.55f * visualMix)).toInt()

        if (visualMix > 0.001f) {
            canvas.drawPath(fillPath, fillPaint)
        }

        // Early Reflections with smooth tail fade
        if (mix > 0.03f) {
            val numBars = reflectionWeights.size
            val spread = 0.22f + size * 0.66f
            val preOffset = 0.014f + size * 0.018f
            for (i in 0 until numBars) {
                val progress = i.toFloat() / (numBars - 1)
                val t = preOffset + spread * (progress * 0.55f + progress * progress * 0.45f)
                if (t < 0.99f) {
                    val attack = 1f - exp(-t / attackTau)
                    val envAmp = (visualMix * attack * exp(-t / tauNorm) * normFactor).coerceIn(0f, 1f)
                    val barAmp = envAmp * reflectionWeights[i]
                    val x = plotStartX + t * plotW
                    val y = plotBottom - barAmp * plotH

                    val tailFade = (1f - progress * 0.82f).coerceIn(0.12f, 1f)
                    reflectionPaint.alpha = (sizeAlpha * tailFade).toInt()
                    canvas.drawLine(x, plotBottom, x, y, reflectionPaint)
                }
            }
        }

        canvas.drawPath(mainPath, wavePaint)
        if (mix > 0.03f) {
            canvas.drawPath(dampPath, dampPaint)
        }

        // Dry Impulse Spike
        val dryHeight = (0.94f - mix * mix * 0.64f).coerceIn(0.26f, 0.94f)
        drySpikePaint.alpha = (255f * (1f - mix * 0.35f)).toInt()
        canvas.drawLine(plotStartX, plotBottom, plotStartX, plotBottom - dryHeight * plotH, drySpikePaint)

        // Draggable handle with smooth animated highlight
        val handleT = (peakT + tauNorm * 0.55f).coerceIn(0.08f, 0.92f)
        val handleAttack = 1f - exp(-handleT / attackTau)
        val handleAmp = (visualMix * handleAttack * exp(-handleT / tauNorm) * normFactor).coerceIn(0f, 1f)
        val handleX = plotStartX + handleT * plotW
        val handleY = plotBottom - handleAmp * plotH

        if (handleHighlightProgress > 0.001f) {
            handleHaloPaint.alpha = (52f * handleHighlightProgress).toInt()
            val haloRadius = (6f + 9.5f * handleHighlightProgress) * density
            canvas.drawCircle(handleX, handleY, haloRadius, handleHaloPaint)
        }

        val handleGrow = 0.8f * handleHighlightProgress
        handleOutlinePaint.color = surfaceColor
        canvas.drawCircle(handleX, handleY, (7.5f + handleGrow) * density, handleOutlinePaint)
        canvas.drawCircle(handleX, handleY, (5.5f + handleGrow) * density, handleFillPaint)
    }

    private var initialDragFade = 0f
    private var initialDragMix = 0f
    private var startDragX = 0f
    private var startDragY = 0f

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent.requestDisallowInterceptTouchEvent(true)
                initialDragFade = fade
                initialDragMix = mix
                startDragX = event.x
                startDragY = event.y
                setActiveAxis(Axis.FADE)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - startDragX
                val dy = event.y - startDragY

                val deltaFade = dx / (plotW * 0.48f)
                val deltaMix = -dy / plotH

                val newFade = (initialDragFade + deltaFade).coerceIn(0f, 1f)
                val newMix = (initialDragMix + deltaMix).coerceIn(0f, 1f)

                if (newFade != fade || newMix != mix) {
                    fade = newFade
                    mix = newMix

                    listener?.onFadeChanged(fade)
                    listener?.onMixChanged(mix)
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent.requestDisallowInterceptTouchEvent(false)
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