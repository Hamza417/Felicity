package app.simple.felicity.decorations.equalizer

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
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
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.withSave
import app.simple.felicity.decorations.typeface.TypeFace
import app.simple.felicity.decorations.typeface.TypefaceStyle
import app.simple.felicity.preferences.AppearancePreferences
import app.simple.felicity.theme.interfaces.ThemeChangedListener
import app.simple.felicity.theme.managers.ThemeManager
import app.simple.felicity.theme.models.Theme
import kotlin.math.exp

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

    // Grid and Box lines
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val subGridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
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
    }

    // Dry spike
    private val drySpikePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val handleOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    // Handle
    private val handleHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val handleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    // Text labels
    private val scalePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 9f, resources.displayMetrics)
        textAlign = Paint.Align.LEFT
    }

    // Paths
    private val mainPath = Path()
    private val fillPath = Path()
    private val dampPath = Path()
    private val clipPath = Path()
    private val borderRect = RectF()

    private val textPadding = 8f * density
    private var graphStartX = 0f
    private var graphH = 0f
    private var graphW = 0f
    private val bottomPadding = 16f * density

    // State
    private var mix = 0.5f // 0..1
    private var fade = 0.5f // 0..1 mapped to 0.35s..5.5s
    private var size = 0.5f // 0..1
    private var damp = 0.5f // 0..1

    private var activeAxis: Axis? = null
    var listener: Listener? = null

    // Colors
    private var primaryAccent = 0xFF6B6554.toInt()
    private var secondaryAccent = 0xFF8C8573.toInt()
    private var primaryTextColor = 0xFF2B2924.toInt()
    private var dividerColor = 0x40000000.toInt()
    private var surfaceColor = 0xFFF7F5F0.toInt()

    private val dbLabels = arrayOf("0", "-20", "-40", "-60")
    private val timeLabels = arrayOf("0s", "1s", "2s", "4s", "6s")
    private val vLabels = floatArrayOf(0f, 1f / 6f, 2f / 6f, 4f / 6f, 1f)

    // Animation targets
    private var waveAlpha = 180f
    private var dampAlpha = 100f
    private var sizeAlpha = 60f
    private var handleHaloAlpha = 0f

    init {
        if (!isInEditMode) {
            val regular = TypeFace.getTypeFace(AppearancePreferences.getAppFont(), TypefaceStyle.REGULAR.style, context)
            scalePaint.typeface = regular
        } else {
            mix = 0.6f
            fade = 0.7f
            size = 0.8f
            damp = 0.4f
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
            primaryAccent = 0xFF6B6554.toInt()
            secondaryAccent = 0xFF8C8573.toInt()
            primaryTextColor = 0xFF2B2924.toInt()
            dividerColor = 0x40000000.toInt()
            surfaceColor = 0xFFF7F5F0.toInt()
        }

        gridPaint.color = ColorUtils.setAlphaComponent(dividerColor, 64)
        subGridPaint.color = ColorUtils.setAlphaComponent(dividerColor, 20)
        scalePaint.color = primaryTextColor

        wavePaint.color = primaryAccent
        dampPaint.color = primaryAccent
        reflectionPaint.color = primaryAccent
        drySpikePaint.color = primaryTextColor

        handleFillPaint.color = primaryAccent
        handleHaloPaint.color = ColorUtils.setAlphaComponent(primaryAccent, 42)

        updateShaders()
    }

    private fun updateShaders() {
        if (graphW <= 0f || graphH <= 0f) return

        fillPaint.shader = LinearGradient(
                graphStartX, 0f, graphStartX, graphH,
                ColorUtils.setAlphaComponent(primaryAccent, 80),
                ColorUtils.setAlphaComponent(primaryAccent, 0),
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
        if (this.activeAxis != axis) {
            this.activeAxis = axis
            invalidate()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val textWidth = scalePaint.measureText("-60")
        graphStartX = textWidth + textPadding
        graphW = w - graphStartX - textPadding
        graphH = h - bottomPadding

        borderRect.set(graphStartX, 0f, graphStartX + graphW, graphH)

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
        if (graphW <= 0 || graphH <= 0) return

        bgPaint.color = surfaceColor
        canvas.drawRect(borderRect, bgPaint)

        // Draw grid labels outside
        for (i in dbLabels.indices) {
            val y = graphH * (i / (dbLabels.size - 1).toFloat())
            val textY = y - ((scalePaint.descent() + scalePaint.ascent()) / 2f)
            canvas.drawText(dbLabels[i], graphStartX - textPadding - scalePaint.measureText(dbLabels[i]), textY, scalePaint)
        }

        // Time labels bottom
        val timeY = height - scalePaint.descent()
        for (i in timeLabels.indices) {
            val tPos = when (i) {
                0 -> 0f
                1 -> 1f / 6f
                2 -> 2f / 6f
                3 -> 4f / 6f
                else -> 1f
            }
            val x = graphStartX + tPos * graphW
            val text = timeLabels[i]
            canvas.drawText(text, x - scalePaint.measureText(text) / 2f, timeY, scalePaint)
        }

        canvas.withSave {
            clipPath.reset()
            clipPath.addRect(borderRect, Path.Direction.CW)
            canvas.clipPath(clipPath)

            // Faint Grid lines
            for (i in 0 until 4) { // H
                val y = graphH * (i / 3f)
                canvas.drawLine(graphStartX, y, graphStartX + graphW, y, gridPaint)
            }
            for (tPos in vLabels) {
                val x = graphStartX + tPos * graphW
                canvas.drawLine(x, 0f, x, graphH, subGridPaint)
            }

            val preDelay = 0.02f // 2% of width
            val tauMin = 0.35f
            val tauMax = 5.5f
            val tau = tauMin + fade * (tauMax - tauMin)
            val hfTau = tau * (1.0f - damp * 0.78f)

            val tauNorm = tau / 6f
            val hfTauNorm = hfTau / 6f

            // Fill & Curves
            val points = 200
            mainPath.reset()
            fillPath.reset()
            dampPath.reset()

            for (i in 0..points) {
                val t = i.toFloat() / points
                if (t < preDelay) {
                    val ramp = mix * (t / preDelay)
                    val x = graphStartX + t * graphW
                    val y = graphH * (1f - ramp)
                    if (i == 0) {
                        mainPath.moveTo(x, graphH)
                        fillPath.moveTo(x, graphH)
                        dampPath.moveTo(x, graphH)
                    }
                    mainPath.lineTo(x, y)
                    fillPath.lineTo(x, y)
                    dampPath.lineTo(x, y)
                } else {
                    val tAfter = t - preDelay
                    val amp = mix * exp(-tAfter / tauNorm)
                    val hfAmp = mix * exp(-tAfter / hfTauNorm)

                    val x = graphStartX + t * graphW
                    val y = graphH * (1f - amp)
                    val hfY = graphH * (1f - hfAmp)

                    mainPath.lineTo(x, y)
                    fillPath.lineTo(x, y)
                    dampPath.lineTo(x, hfY)
                }
            }

            fillPath.lineTo(graphStartX + graphW, graphH)
            fillPath.close()

            // Emphasize layers based on activeAxis
            val targetWaveAlpha = if (activeAxis == Axis.FADE || activeAxis == Axis.MIX) 255f else 180f
            val targetDampAlpha = if (activeAxis == Axis.DAMP) 255f else 100f
            val targetSizeAlpha = if (activeAxis == Axis.SIZE) 200f else 60f
            val targetHandleHalo = if (activeAxis == Axis.FADE || activeAxis == Axis.MIX) 42f else 0f

            var needsNextFrame = false
            val speed = 12f // pixels/alpha units per frame

            if (kotlin.math.abs(waveAlpha - targetWaveAlpha) > 1f) {
                waveAlpha += (targetWaveAlpha - waveAlpha).coerceIn(-speed, speed)
                needsNextFrame = true
            }
            if (kotlin.math.abs(dampAlpha - targetDampAlpha) > 1f) {
                dampAlpha += (targetDampAlpha - dampAlpha).coerceIn(-speed, speed)
                needsNextFrame = true
            }
            if (kotlin.math.abs(sizeAlpha - targetSizeAlpha) > 1f) {
                sizeAlpha += (targetSizeAlpha - sizeAlpha).coerceIn(-speed, speed)
                needsNextFrame = true
            }
            if (kotlin.math.abs(handleHaloAlpha - targetHandleHalo) > 1f) {
                handleHaloAlpha += (targetHandleHalo - handleHaloAlpha).coerceIn(-speed, speed)
                needsNextFrame = true
            }

            if (needsNextFrame) {
                invalidate()
            }

            wavePaint.alpha = waveAlpha.toInt()
            dampPaint.alpha = dampAlpha.toInt()
            reflectionPaint.alpha = sizeAlpha.toInt()
            fillPaint.alpha = (255f * mix).toInt() // Scale the base shader alpha

            canvas.drawPath(fillPath, fillPaint)
            canvas.drawPath(mainPath, wavePaint)
            if (mix > 0.05f) {
                canvas.drawPath(dampPath, dampPaint)
            }

            // Early Reflections
            if (mix > 0.05f) {
                val numBars = 16
                val sizeScale = 0.1f + size * 0.9f
                val barSpacing = sizeScale * (graphW * 0.5f) / numBars
                for (i in 0 until numBars) {
                    // pseudo-random but deterministic spacing/weights
                    val tOff = i * barSpacing * (1f + (i % 3) * 0.2f)
                    val t = preDelay + tOff / graphW
                    if (t < 1f) {
                        val amp = mix * exp(-(t - preDelay) / tauNorm) * (0.4f + (i % 4) * 0.15f)
                        val x = graphStartX + t * graphW
                        val y = graphH * (1f - amp)
                        canvas.drawLine(x, graphH, x, y, reflectionPaint)
                    }
                }
            }

            // Dry Spike
            val dryHeight = 1f - mix * 0.7f // Reduces slightly as mix goes to 1
            drySpikePaint.alpha = (255 * (1f - mix * 0.3f)).toInt()
            canvas.drawLine(graphStartX, graphH, graphStartX, graphH * (1f - dryHeight), drySpikePaint)
        }

        // Handle (draw outside clip so it's never cut off)
        val tauN = (0.35f + fade * (5.5f - 0.35f)) / 6f
        val handleT = 0.02f + tauN * 0.65f
        if (handleT < 1f) {
            val handleAmp = mix * exp(-(handleT - 0.02f) / tauN)
            val handleX = graphStartX + handleT * graphW
            val handleY = graphH * (1f - handleAmp)

            if (handleHaloAlpha > 0f) {
                // Smoothly animated single subtle highlight ring
                handleHaloPaint.alpha = handleHaloAlpha.toInt()
                canvas.drawCircle(handleX, handleY, 14f * density, handleHaloPaint)
            }

            // Draw a white border around the handle so it stands out from the curve
            handleOutlinePaint.color = surfaceColor
            canvas.drawCircle(handleX, handleY, 7.5f * density, handleOutlinePaint)
            canvas.drawCircle(handleX, handleY, 5.5f * density, handleFillPaint)
        }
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
                activeAxis = Axis.FADE
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - startDragX
                val dy = event.y - startDragY

                // The handle moves across ~55.79% of the graph width, so scaling dx by this makes 
                // the handle track the finger exactly 1:1 if you grab it directly.
                val deltaFade = dx / (graphW * 0.5579f)
                val deltaMix = -dy / graphH

                val newFade = (initialDragFade + deltaFade).coerceIn(0f, 1f)
                val newMix = (initialDragMix + deltaMix).coerceIn(0f, 1f)

                if (newFade != fade || newMix != mix) {
                    fade = newFade
                    mix = newMix

                    listener?.onFadeChanged(fade)
                    listener?.onMixChanged(mix)

                    activeAxis = Axis.FADE
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent.requestDisallowInterceptTouchEvent(false)
                activeAxis = null
                invalidate()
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
        if (!isInEditMode) ThemeManager.removeListener(this)
    }
}