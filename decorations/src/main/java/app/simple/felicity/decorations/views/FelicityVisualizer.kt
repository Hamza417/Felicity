package app.simple.felicity.decorations.views

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import androidx.core.content.withStyledAttributes
import androidx.core.graphics.ColorUtils
import app.simple.felicity.decoration.R
import app.simple.felicity.decorations.views.FelicityVisualizer.Companion.HIT_DECAY
import app.simple.felicity.decorations.views.FelicityVisualizer.Companion.PEAK_HOLD_FRAMES
import app.simple.felicity.decorations.views.FelicityVisualizer.Companion.WAVE_ECHO_FALL
import app.simple.felicity.decorations.views.FelicityVisualizer.Companion.WAVE_FALL
import app.simple.felicity.decorations.views.FelicityVisualizer.Companion.WAVE_RISE
import app.simple.felicity.decorations.views.FelicityVisualizer.Companion.WAVE_ZONE_COLORS
import app.simple.felicity.decorations.views.FelicityVisualizer.Companion.ZONE_COLORS
import app.simple.felicity.manager.SharedPreferences.registerListener
import app.simple.felicity.manager.SharedPreferences.unregisterListener
import app.simple.felicity.preferences.AppearancePreferences
import app.simple.felicity.preferences.PlayerPreferences
import app.simple.felicity.preferences.VisualizerPreferences
import app.simple.felicity.theme.interfaces.ThemeChangedListener
import app.simple.felicity.theme.managers.ThemeManager
import app.simple.felicity.theme.models.Accent
import app.simple.felicity.theme.models.Theme
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * A custom audio spectrum visualizer with six rendering modes: vertical frequency bars
 * ([VisualizerMode.BARS]), a fluid water-wave fill ([VisualizerMode.WAVE]), a retro
 * stack of rectangular blocks ([VisualizerMode.BLOCKS]), an LED dot matrix
 * ([VisualizerMode.DOTS]), shooting bars ([VisualizerMode.TRACERS]), and thin stems with
 * bouncing dots ([VisualizerMode.NEEDLES]), combined with four growth directions
 * ([VisualizerDirection]). Every mode can also be [mirrored].
 *
 * Audio data arrives through a lock-free twin-buffer pair. [bufferA] and [bufferB] are
 * pre-allocated on this class, and [isBufferAFront] is an [AtomicBoolean] that tracks which
 * buffer the UI thread is currently reading. The audio thread writes FFT-derived band
 * magnitudes into the back buffer via JNI, atomically promotes it to front, and calls
 * [postInvalidate]. No coroutines, flows, or intermediate queues are involved.
 *
 * In [onDraw], the front buffer is read once and a fast-attack, slow-release AGC is applied
 * inline to derive per-band targets. Those targets are then smoothed into [currentBands]
 * with separate rise and fall speeds before being rendered.
 *
 * In bars mode, [BAND_COUNT] bars are animated in real time with peak-hold caps. The bars
 * grow from the anchor edge toward the opposite edge according to [direction]. In wave mode,
 * the same spectrum data drives a smooth filled-wave curve anchored at the anchor edge.
 *
 * [maxRenderHeightFraction] (0.0 to 1.0) controls how much of the primary growth dimension
 * (height for vertical directions, width for horizontal) is available for bar or wave growth.
 *
 * Colors default to the current theme accent and update automatically on accent changes.
 * When [spectrumColorsEnabled] is on, bands are colored along the light spectrum, from red for
 * bass through yellow and green to blue and violet for treble, interpolated smoothly across bands.
 * Each band sits on its accent color, flashes into its spectrum color when it jumps, bleeds
 * softly into its neighbors, and relaxes back as the hit fades.
 * The active rendering mode, direction, and enabled state are read from
 * [PlayerPreferences] and [VisualizerPreferences], and react to live preference changes
 * while the view is attached.
 *
 * @author Hamza417
 */
class FelicityVisualizer @JvmOverloads constructor(
        context: Context,
        attrs: AttributeSet? = null,
        defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), ThemeChangedListener {

    /** Selects whether bars, a fluid wave, or a retro block stack is rendered. */
    enum class VisualizerMode {
        /** Vertical frequency bar spectrum with peak-hold caps. */
        BARS,

        /** Filled smooth-wave shape derived from the frequency spectrum, resembling water waves. */
        WAVE,

        /** Columns of discrete stacked square blocks, like the spectrum displays of old low-resolution devices. */
        BLOCKS,

        /** A glowing LED matrix of round dots, where lit dots follow the spectrum and leave a fading trail of shrinking dots behind. */
        DOTS,

        /**
         * Bars shot from the anchor edge in every lane, like reverse piano tiles. Thin short
         * tracers stream out continuously while a band is active, and each band hit fires a
         * longer, wider, colored tracer that fades out as it flies toward its target point.
         */
        TRACERS,

        /** Hairline stems that follow the spectrum, each topped by a glowing dot that is tossed up on hits and bounces back. */
        NEEDLES
    }

    /**
     * Determines the edge from which bars and waves grow.
     *
     * The gradient always runs along the band-distribution axis so that the color sweep
     * remains perceptually consistent regardless of the chosen direction.
     */
    enum class VisualizerDirection {
        /** Bars and waves emerge from the bottom edge and grow upward (default). */
        BOTTOM_TO_TOP,

        /** Bars and waves emerge from the top edge and grow downward. */
        TOP_TO_BOTTOM,

        /** Bars and waves emerge from the left edge and grow rightward. */
        LEFT_TO_RIGHT,

        /** Bars and waves emerge from the right edge and grow leftward. */
        RIGHT_TO_LEFT
    }

    /**
     * Active rendering mode. Defaults to [VisualizerMode.BARS].
     * Changing this while attached triggers an immediate redraw.
     */
    var mode: VisualizerMode = VisualizerMode.BARS
        set(value) {
            field = value
            invalidate()
        }

    /**
     * Whether the spectrum is mirrored across the band axis, with the lowest bands at both edges
     * and the highest in the middle. Each half has half the lanes, so every lane shows the
     * stronger of two neighbouring bands.
     */
    var mirrored: Boolean = false
        set(value) {
            field = value
            updateZoneColors()
            invalidate()
        }

    /**
     * Active growth direction. Defaults to [VisualizerDirection.BOTTOM_TO_TOP].
     *
     * Changing this rebuilds the gradient shader so that it always runs along the
     * band-distribution axis (horizontal for vertical directions, vertical for
     * horizontal directions), then triggers an immediate redraw.
     */
    var direction: VisualizerDirection = VisualizerDirection.BOTTOM_TO_TOP
        set(value) {
            field = value
            gradient = null
            rebuildGradient(width, height)
            invalidate()
        }

    /**
     * Buffer A of the lock-free twin-buffer pair.
     *
     * The audio thread writes directly into whichever of [bufferA] / [bufferB] is
     * currently the back buffer (determined by [isBufferAFront]). The UI thread reads
     * only from the front buffer inside [onDraw]. No synchronization primitives are
     * needed because the [AtomicBoolean] swap guarantees that writer and reader never
     * touch the same buffer simultaneously.
     */
    val bufferA = FloatArray(BAND_COUNT)

    /**
     * Buffer B of the lock-free twin-buffer pair.
     * See [bufferA] for the full protocol description.
     */
    val bufferB = FloatArray(BAND_COUNT)

    /**
     * Tracks which buffer the UI is currently reading.
     * When true, [bufferA] is the front (readable) buffer and [bufferB] is the back
     * (writable) buffer, and vice versa when false. Toggled atomically by the audio
     * thread after each successful write.
     */
    val isBufferAFront = AtomicBoolean(true)

    /** Current smoothed magnitude for each band, which is the value actually rendered. */
    private val currentBands = FloatArray(BAND_COUNT)

    /** Highest magnitude reached by each band; the peak cap tracks this value. */
    private val peakBands = FloatArray(BAND_COUNT)

    /** Downward velocity of each peak cap in normalized units per frame; gravity accumulates here. */
    private val peakVelocities = FloatArray(BAND_COUNT)

    /** Remaining hold frames before gravity starts pulling each peak cap down. */
    private val peakHoldCounters = IntArray(BAND_COUNT)

    /**
     * Smoothed peak across all bands used as the AGC reference.
     * Fast attack, slow release; updated once per [onDraw] call from the front buffer.
     */
    private var smoothedMax = MIN_SMOOTHED_MAX

    /** Paint for the frequency bars and the primary wave fill. Its shader is rebuilt when size or colors change. */
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    /**
     * Paint for the secondary (depth) wave layer in [VisualizerMode.WAVE].
     * Shares the same gradient shader as [barPaint] but renders at roughly 47% opacity
     * to simulate visual depth behind the primary wave.
     */
    private val secondaryWavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        alpha = 120
    }

    /** Paint for the peak-hold cap pill above each bar. */
    private val capPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
        alpha = 220
    }

    /** Reusable rect that avoids per-frame allocation in [onDraw]. */
    private val drawRect = RectF()

    /**
     * Paint used instead of [barPaint] when [spectrumColorsEnabled] is on. Bars and blocks set
     * its flat color per band, while the wave attaches a per-band gradient shader to it.
     */
    private val spectrumPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    /** Depth-layer counterpart of [spectrumPaint] for the secondary wave. */
    private val spectrumSecondaryPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        alpha = 120
    }

    /** Accent gradient color sampled at each band position, used as the low-intensity color. */
    private val baseBandColors = IntArray(BAND_COUNT)

    /** Zone color of each lane, sampled from [ZONE_COLORS] at the frequency the lane shows. */
    private val zoneBandColors = IntArray(BAND_COUNT) { i -> sampleZoneColor(ZONE_COLORS, (i + 0.5f) / BAND_COUNT) }

    /** Pastel zone color of each lane, sampled from [WAVE_ZONE_COLORS] and used by [VisualizerMode.WAVE]. */
    private val waveZoneBandColors = IntArray(BAND_COUNT) { i -> sampleZoneColor(WAVE_ZONE_COLORS, (i + 0.5f) / BAND_COUNT) }

    /** Strength multiplier of a hit by band distance, used to spread hit colors across the wave. */
    private val waveSpreadFalloff = FloatArray(WAVE_SPREAD_RADIUS + 1) { d -> WAVE_SPREAD_FALLOFF.pow(d) }

    /** Same as [waveSpreadFalloff] but narrower, so bars and blocks blend softly into their neighbors. */
    private val barSpreadFalloff = FloatArray(BAR_SPREAD_RADIUS + 1) { d -> BAR_SPREAD_FALLOFF.pow(d) }

    /** Per-band color flash strength from 0 to 1. It jumps when the band jumps and then decays. */
    private val hitEnergies = FloatArray(BAND_COUNT)

    /** Per-band hit energy for peak caps. It follows [hitEnergies] but decays more slowly. */
    private val capHitEnergies = FloatArray(BAND_COUNT)

    /** Final color of each band for the current frame while [spectrumColorsEnabled] is on. */
    private val spectrumBandColors = IntArray(BAND_COUNT)

    /** Gradient shader shared by [barPaint] and [secondaryWavePaint], or null when it must be rebuilt. */
    private var gradient: LinearGradient? = null

    /** View width the current [gradient] was built for. */
    private var cachedWidth = 0

    /**
     * Current gradient color stops. Reassigned by [setColors] or when the theme accent changes.
     * Triggers a gradient rebuild on the next [onDraw].
     */
    private var barColors: IntArray = buildAccentColors()

    /**
     * Corner radius expressed as a fraction of one bar's cross-section width [0..0.5].
     * Derived from [AppearancePreferences.getCornerRadius] scaled by [CORNER_RADIUS_FACTOR]
     * and updated live via [prefsListener].
     */
    private var cornerRadiusFraction = computeCornerFraction()

    /**
     * Listens for live SharedPreferences changes.
     * Handles the app corner-radius slider, the visualizer mode switch, and the visualizer
     * enabled toggle so the view manages its own rendering state.
     */
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            AppearancePreferences.APP_CORNER_RADIUS -> {
                cornerRadiusFraction = computeCornerFraction()
                invalidate()
            }
            VisualizerPreferences.VISUALIZER_TYPE -> {
                applyModePreferences()
            }
            VisualizerPreferences.MIRROR_ENABLED -> {
                mirrored = VisualizerPreferences.isMirrorEnabled()
            }
            VisualizerPreferences.SPECTRUM_COLORS_ENABLED -> {
                spectrumColorsEnabled = VisualizerPreferences.isSpectrumColorsEnabled()
            }
            PlayerPreferences.VISUALIZER_ENABLED -> {
                visibility = if (PlayerPreferences.isVisualizerEnabled()) VISIBLE else GONE
            }
        }
    }

    /** Reusable [Path] for rendering bars with rounded growing-end corners and a flat anchor base. */
    private val barPath = Path()

    /**
     * Eight-element radii array for [Path.addRoundRect].
     * The four indices corresponding to the growing end (top for [VisualizerDirection.BOTTOM_TO_TOP],
     * bottom for [VisualizerDirection.TOP_TO_BOTTOM], right for [VisualizerDirection.LEFT_TO_RIGHT],
     * left for [VisualizerDirection.RIGHT_TO_LEFT]) carry the active corner radius. The anchor-end
     * indices are always 0 so bar bases stay flat.
     */
    private val barCornerRadii = FloatArray(8)

    /** Reusable [Path] for rendering both the primary and secondary wave shapes. */
    private val wavePathBuffer = Path()

    /** Smoothed, eased height of the front wave per band in the range [0..1]. */
    private val waveHeights = FloatArray(BAND_COUNT)

    /** Height of the trailing echo wave per band; it rises with [waveHeights] and sinks slowly. */
    private val waveEcho = FloatArray(BAND_COUNT)

    /** Scratch buffer for blurring [currentBands] across neighboring bands. */
    private val waveScratch = FloatArray(BAND_COUNT)

    /** Reusable wave coordinates: band centers along the band axis, and the front and echo edges along the growth axis. */
    private val waveAxis = FloatArray(BAND_COUNT)
    private val waveFrontEdge = FloatArray(BAND_COUNT)
    private val waveEchoEdge = FloatArray(BAND_COUNT)

    /** Gap between each band's target and its current value this frame; large values mean the band was just hit. */
    private val bandGaps = FloatArray(BAND_COUNT)

    /** Glow of every dot in [VisualizerMode.DOTS], band-major. A lit dot is 1 and a dot the bar left behind fades toward 0. */
    private var dotTrail = FloatArray(0)

    /** Height of each dot in [VisualizerMode.NEEDLES], as a fraction of the render length. */
    private val needleDots = FloatArray(BAND_COUNT)

    /** Upward velocity of each dot in [VisualizerMode.NEEDLES], in render lengths per frame. */
    private val needleVelocities = FloatArray(BAND_COUNT)

    /** Timestamp of the previous needle frame, or 0 before the first one. */
    private var needleLastFrameNanos = 0L

    /** Paint for [VisualizerMode.TRACERS]; it carries the accent gradient, or a per-tracer color with spectrum colors on. */
    private val tracerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private val tracerRandom = Random(TRACER_SEED)

    /** Whether each pooled tracer is in flight. */
    private val tracerAlive = BooleanArray(TRACER_POOL_SIZE)

    /** Whether each pooled tracer was fired by a band hit rather than by steady activity. */
    private val tracerIsHit = BooleanArray(TRACER_POOL_SIZE)

    /** Lane (band index) of each pooled tracer. */
    private val tracerLane = IntArray(TRACER_POOL_SIZE)

    /** Leading-edge distance from the anchor edge of each tracer, as a fraction of the render length. */
    private val tracerHead = FloatArray(TRACER_POOL_SIZE)

    /** Body length of each tracer as a fraction of the render length. */
    private val tracerLength = FloatArray(TRACER_POOL_SIZE)

    /** Distance the leading edge moves per frame, as a fraction of the render length. */
    private val tracerSpeed = FloatArray(TRACER_POOL_SIZE)

    /** Leading-edge distance at which each tracer has faded out completely, as a fraction of the render length. */
    private val tracerTarget = FloatArray(TRACER_POOL_SIZE)

    /** Fractional number of steady tracers owed to each lane, accumulated from its band magnitude. */
    private val tracerCredit = FloatArray(BAND_COUNT)

    /** Frames left before a lane may fire another hit tracer. */
    private val tracerCooldown = FloatArray(BAND_COUNT)

    /** Timestamp of the previous tracer frame, or 0 before the first one. */
    private var tracerLastFrameNanos = 0L

    /** Slot where the next free-tracer search starts. */
    private var tracerCursor = 0

    /**
     * Maximum bar or wave render length expressed as a fraction of the view's primary
     * growth dimension, in the range [0.0..1.0]. The primary dimension is the height for
     * [VisualizerDirection.BOTTOM_TO_TOP] and [VisualizerDirection.TOP_TO_BOTTOM], and the
     * width for [VisualizerDirection.LEFT_TO_RIGHT] and [VisualizerDirection.RIGHT_TO_LEFT].
     *
     * Can also be configured via the `vizMaxRenderHeight` XML attribute.
     */
    var maxRenderHeightFraction: Float = 1f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }

    init {
        setBackgroundColor(Color.TRANSPARENT)
        isClickable = false
        isFocusable = false
        setLayerType(LAYER_TYPE_HARDWARE, null)
        if (!isInEditMode && attrs != null) {
            context.withStyledAttributes(attrs, R.styleable.FelicityVisualizer, defStyleAttr, 0) {
                maxRenderHeightFraction = getFloat(R.styleable.FelicityVisualizer_vizMaxRenderHeight, 1f)
                mode = when (getInt(R.styleable.FelicityVisualizer_vizMode, 0)) {
                    1 -> VisualizerMode.WAVE
                    2 -> VisualizerMode.BLOCKS
                    4 -> VisualizerMode.DOTS
                    5 -> VisualizerMode.TRACERS
                    6 -> VisualizerMode.NEEDLES
                    else -> VisualizerMode.BARS
                }
                direction = when (getInt(R.styleable.FelicityVisualizer_vizDirection, 0)) {
                    1 -> VisualizerDirection.TOP_TO_BOTTOM
                    2 -> VisualizerDirection.LEFT_TO_RIGHT
                    3 -> VisualizerDirection.RIGHT_TO_LEFT
                    else -> VisualizerDirection.BOTTOM_TO_TOP
                }
            }
        }
    }

    /**
     * Delivers a new spectrum snapshot through the legacy (non-direct) path.
     *
     * Writes [bands] into the current back buffer, atomically promotes it to front,
     * and calls [postInvalidate]. The AGC and normalization are applied lazily in
     * [onDraw] on the next frame, keeping this call allocation-free.
     *
     * Prefer the direct twin-buffer path ([bufferA], [bufferB], [isBufferAFront])
     * for audio-thread writes. This method is retained for callers that cannot
     * participate in the JNI direct path.
     *
     * @param bands Raw FFT-derived band magnitudes in any positive float scale.
     *              Length should equal [BAND_COUNT]; extra elements are silently ignored.
     */
    fun setBands(bands: FloatArray) {
        val len = minOf(bands.size, BAND_COUNT)
        val back = if (isBufferAFront.get()) bufferB else bufferA
        System.arraycopy(bands, 0, back, 0, len)
        if (len < BAND_COUNT) back.fill(0f, len, BAND_COUNT)
        isBufferAFront.set(!isBufferAFront.get())
        postInvalidate()
    }

    /**
     * Replaces the bar gradient color stops.
     *
     * @param colors ARGB color integers for the gradient stops (at least two).
     *               Pass an empty array to revert to the current theme accent colors.
     */
    fun setColors(colors: IntArray) {
        barColors = if (colors.size >= 2) colors else buildAccentColors()
        gradient = null
        invalidate()
    }

    /**
     * Sets the color of all peak-hold cap pills.
     *
     * @param color ARGB color integer.
     */
    fun setCapColor(color: Int) {
        capPaint.color = color
        invalidate()
    }

    /**
     * Whether the frequency bars themselves should be drawn.
     * When set to false the bars disappear but the peak caps are still drawn,
     * which gives a "caps-only" look.
     */
    var barsEnabled: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    /**
     * Whether bands are colored by frequency zone and hits. While off, every band uses the
     * accent gradient. While on, each band sits on its accent color and flashes into the color
     * of its zone (see [ZONE_COLORS]) when it jumps, then relaxes back. Kept in sync with
     * [VisualizerPreferences.isSpectrumColorsEnabled] while the view is attached.
     */
    var spectrumColorsEnabled: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    /** Animates all bars and peaks down to zero by zeroing the back buffer and swapping it to front. */
    fun clear() {
        val back = if (isBufferAFront.get()) bufferB else bufferA
        back.fill(0f)
        isBufferAFront.set(!isBufferAFront.get())
        postInvalidate()
    }

    /**
     * Builds the default gradient colors from the current theme accent, or fixed
     * placeholder colors when shown in the layout editor.
     */
    private fun buildAccentColors(): IntArray {
        return if (isInEditMode) {
            intArrayOf(0xFFFF6200.toInt(), 0xFF00B0FF.toInt())
        } else {
            intArrayOf(
                    ThemeManager.accent.primaryAccentColor,
                    ThemeManager.accent.secondaryAccentColor
            )
        }
    }

    /** Rebuilds the gradient shader whenever the view size changes. */
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildGradient(w, h)
    }

    /**
     * Rebuilds the linear gradient shader, orienting it along the band-distribution axis.
     *
     * For [VisualizerDirection.BOTTOM_TO_TOP] and [VisualizerDirection.TOP_TO_BOTTOM] the
     * bands run left-to-right, so the gradient is horizontal. For
     * [VisualizerDirection.LEFT_TO_RIGHT] and [VisualizerDirection.RIGHT_TO_LEFT] the bands
     * run top-to-bottom, so the gradient is vertical.
     *
     * @param w Current view width in pixels.
     * @param h Current view height in pixels.
     */
    private fun rebuildGradient(w: Int, h: Int = height) {
        if (w == 0 || h == 0) return
        cachedWidth = w

        val colors = barColors
        val positions = FloatArray(colors.size) { i -> i.toFloat() / (colors.size - 1) }

        for (i in 0 until BAND_COUNT) {
            baseBandColors[i] = sampleColors(colors, (i + 0.5f) / BAND_COUNT)
        }

        val newGradient = when (direction) {
            VisualizerDirection.LEFT_TO_RIGHT, VisualizerDirection.RIGHT_TO_LEFT ->
                LinearGradient(0f, 0f, 0f, h.toFloat(), colors, positions, Shader.TileMode.CLAMP)
            else ->
                LinearGradient(0f, 0f, w.toFloat(), 0f, colors, positions, Shader.TileMode.CLAMP)
        }
        gradient = newGradient
        barPaint.shader = newGradient
        secondaryWavePaint.shader = newGradient
    }

    /**
     * Reads the front buffer, applies the AGC, smooths each band toward its target,
     * and delegates rendering to [drawBars] or [drawWave] based on [mode].
     * Keeps requesting frames while any band or peak cap is still moving.
     */
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return
        if (cachedWidth != width || gradient == null) rebuildGradient(width, height)

        // Read the front buffer once so the snapshot stays consistent even if the audio thread swaps mid-draw.
        val frontBuffer = if (isBufferAFront.get()) bufferA else bufferB

        // Fast-attack, slow-release AGC derived from the front buffer.
        var frameMax = MIN_SMOOTHED_MAX
        for (i in 0 until BAND_COUNT) {
            if (frontBuffer[i] > frameMax) frameMax = frontBuffer[i]
        }
        smoothedMax = if (frameMax > smoothedMax) {
            smoothedMax + (frameMax - smoothedMax) * AGC_ATTACK
        } else {
            (smoothedMax + (frameMax - smoothedMax) * AGC_RELEASE).coerceAtLeast(MIN_SMOOTHED_MAX)
        }
        val invMax = 1f / smoothedMax

        // Smooth every band toward the AGC-normalized front-buffer target.
        var stillMoving = false
        for (i in 0 until BAND_COUNT) {
            val magnitude = if (mirrored) {
                val band = mirroredBand(i)
                max(frontBuffer[band], frontBuffer[band + 1])
            } else {
                frontBuffer[i]
            }
            val linear = (magnitude * invMax).coerceIn(0f, 1f)
            // Noise floor gate: suppress FFT leakage below 1.5% of the normalized peak.
            val target = if (linear < NOISE_FLOOR) 0f else sqrt(linear)
            val current = currentBands[i]
            val speed = if (target > current) RISE_SPEED else FALL_SPEED
            val next = (current + (target - current) * speed).coerceIn(0f, 1f)
            currentBands[i] = next
            bandGaps[i] = target - current
            if (abs(next - current) > IDLE_THRESHOLD) stillMoving = true

            if (spectrumColorsEnabled) {
                val kick = ((target - current - HIT_MIN_JUMP) / (HIT_FULL_JUMP - HIT_MIN_JUMP)).coerceIn(0f, 1f)
                val held = hitEnergies[i] * HIT_DECAY
                val attack = HIT_ATTACK + (1f - HIT_ATTACK) * kick * kick
                hitEnergies[i] = if (kick > held) held + (kick - held) * attack else held
                capHitEnergies[i] = max(capHitEnergies[i] * CAP_HIT_DECAY, hitEnergies[i])
                if (capHitEnergies[i] > HIT_IDLE) stillMoving = true
            }
        }

        if (spectrumColorsEnabled) updateSpectrumColors()

        stillMoving = when (mode) {
            VisualizerMode.BARS -> drawBars(canvas, stillMoving)
            VisualizerMode.WAVE -> drawWave(canvas, stillMoving)
            VisualizerMode.BLOCKS -> drawBlocks(canvas, stillMoving)
            VisualizerMode.DOTS -> drawDots(canvas, stillMoving)
            VisualizerMode.TRACERS -> drawTracers(canvas, stillMoving)
            VisualizerMode.NEEDLES -> drawNeedles(canvas, stillMoving)
        }

        if (stillMoving) {
            postInvalidateOnAnimation()
        }
    }

    /** First of the two neighbouring bands shown by [lane] while [mirrored]. */
    private fun mirroredBand(lane: Int): Int {
        return min(lane, BAND_COUNT - 1 - lane) * 2
    }

    /** Matches the zone color of every lane to the frequency it shows. */
    private fun updateZoneColors() {
        for (i in 0 until BAND_COUNT) {
            val fraction = if (mirrored) (mirroredBand(i) + 1f) / BAND_COUNT else (i + 0.5f) / BAND_COUNT
            zoneBandColors[i] = sampleZoneColor(ZONE_COLORS, fraction)
            waveZoneBandColors[i] = sampleZoneColor(WAVE_ZONE_COLORS, fraction)
        }
    }

    /**
     * Computes the color of every band for the current frame. A band sits on its accent
     * gradient color and flashes to its zone color when it jumps, then relaxes back as its
     * hit energy decays. In [VisualizerMode.WAVE] each hit also spreads to nearby bands with a
     * geometric falloff and uses the pastel [WAVE_ZONE_COLORS], so the curve shows broad soft
     * washes of color instead of narrow spikes.
     */
    private fun updateSpectrumColors() {
        val isWave = mode == VisualizerMode.WAVE
        val radius = if (isWave) WAVE_SPREAD_RADIUS else BAR_SPREAD_RADIUS
        val falloff = if (isWave) waveSpreadFalloff else barSpreadFalloff
        val zoneColors = if (isWave) waveZoneBandColors else zoneBandColors
        for (i in 0 until BAND_COUNT) {
            var spread = 0f
            for (j in maxOf(0, i - radius)..minOf(BAND_COUNT - 1, i + radius)) {
                val reach = punchyWeight(hitEnergies[j]) * falloff[abs(i - j)]
                if (reach > spread) spread = reach
            }
            spectrumBandColors[i] = ColorUtils.blendARGB(baseBandColors[i], zoneColors[i], spread)
        }
    }

    /**
     * Maps a hit energy to a blend weight that avoids washed-out in-between tones. Weak hits stay
     * on the accent color, and anything past the midpoint snaps close to the pure zone color.
     */
    private fun punchyWeight(energy: Float): Float {
        val t = ((sqrt(energy) - PUNCH_START) / (PUNCH_END - PUNCH_START)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /**
     * Builds a gradient shader that carries [spectrumBandColors] along the band-distribution
     * axis, so the wave takes the color of the band beneath each point.
     */
    private fun buildSpectrumShader(): LinearGradient {
        return when (direction) {
            VisualizerDirection.LEFT_TO_RIGHT, VisualizerDirection.RIGHT_TO_LEFT ->
                LinearGradient(0f, 0f, 0f, height.toFloat(), spectrumBandColors, SPECTRUM_POSITIONS, Shader.TileMode.CLAMP)
            else ->
                LinearGradient(0f, 0f, width.toFloat(), 0f, spectrumBandColors, SPECTRUM_POSITIONS, Shader.TileMode.CLAMP)
        }
    }

    /**
     * Renders the bar-spectrum visualization including peak-hold caps. All geometry,
     * corner rounding, and cap positions adapt to the active [direction].
     *
     * @param canvas        Canvas to draw into.
     * @param initialMoving Whether any band was already considered animating before this call.
     * @return `true` if any element is still animating.
     */
    private fun drawBars(canvas: Canvas, initialMoving: Boolean): Boolean {
        val isHorizontal = direction == VisualizerDirection.LEFT_TO_RIGHT ||
                direction == VisualizerDirection.RIGHT_TO_LEFT

        // Dimension computations adapt to whether bands run along the horizontal or vertical axis.
        val slotDim: Float
        val maxBarLength: Float
        if (isHorizontal) {
            slotDim = height.toFloat() / BAND_COUNT
            maxBarLength = width * maxRenderHeightFraction.coerceIn(0f, 1f)
        } else {
            slotDim = width.toFloat() / BAND_COUNT
            maxBarLength = height * maxRenderHeightFraction.coerceIn(0f, 1f)
        }
        val gapDim = slotDim * BAR_GAP_FRACTION
        val barThickness = slotDim - gapDim
        val cornerRadius = (cornerRadiusFraction * barThickness).coerceIn(0f, barThickness / 2f)
        val capPillDim = (barThickness * 0.3f).coerceAtLeast(3f)
        val viewBottom = height.toFloat()
        val viewRight = width.toFloat()

        // Only the growing end of each bar is rounded. Radii are ordered top-left, top-right,
        // bottom-right, bottom-left, with two entries (x, y) per corner.
        when (direction) {
            VisualizerDirection.BOTTOM_TO_TOP -> {
                barCornerRadii[0] = cornerRadius; barCornerRadii[1] = cornerRadius
                barCornerRadii[2] = cornerRadius; barCornerRadii[3] = cornerRadius
                barCornerRadii[4] = 0f; barCornerRadii[5] = 0f
                barCornerRadii[6] = 0f; barCornerRadii[7] = 0f
            }
            VisualizerDirection.TOP_TO_BOTTOM -> {
                barCornerRadii[0] = 0f; barCornerRadii[1] = 0f
                barCornerRadii[2] = 0f; barCornerRadii[3] = 0f
                barCornerRadii[4] = cornerRadius; barCornerRadii[5] = cornerRadius
                barCornerRadii[6] = cornerRadius; barCornerRadii[7] = cornerRadius
            }
            VisualizerDirection.LEFT_TO_RIGHT -> {
                barCornerRadii[0] = 0f; barCornerRadii[1] = 0f
                barCornerRadii[2] = cornerRadius; barCornerRadii[3] = cornerRadius
                barCornerRadii[4] = cornerRadius; barCornerRadii[5] = cornerRadius
                barCornerRadii[6] = 0f; barCornerRadii[7] = 0f
            }
            VisualizerDirection.RIGHT_TO_LEFT -> {
                barCornerRadii[0] = cornerRadius; barCornerRadii[1] = cornerRadius
                barCornerRadii[2] = 0f; barCornerRadii[3] = 0f
                barCornerRadii[4] = 0f; barCornerRadii[5] = 0f
                barCornerRadii[6] = cornerRadius; barCornerRadii[7] = cornerRadius
            }
        }

        var stillMoving = initialMoving
        if (spectrumColorsEnabled) spectrumPaint.shader = null

        for (i in 0 until BAND_COUNT) {
            val next = currentBands[i]
            val barLengthPx = (next * maxBarLength).coerceIn(MIN_BAR_PX, maxBarLength)
            val slotOffset = i * slotDim + gapDim / 2f

            // Set bar rect coordinates based on the growth direction.
            when (direction) {
                VisualizerDirection.BOTTOM_TO_TOP ->
                    drawRect.set(slotOffset, viewBottom - barLengthPx, slotOffset + barThickness, viewBottom)
                VisualizerDirection.TOP_TO_BOTTOM ->
                    drawRect.set(slotOffset, 0f, slotOffset + barThickness, barLengthPx)
                VisualizerDirection.LEFT_TO_RIGHT ->
                    drawRect.set(0f, slotOffset, barLengthPx, slotOffset + barThickness)
                VisualizerDirection.RIGHT_TO_LEFT ->
                    drawRect.set(viewRight - barLengthPx, slotOffset, viewRight, slotOffset + barThickness)
            }

            barPath.reset()
            barPath.addRoundRect(drawRect, barCornerRadii, Path.Direction.CW)
            if (barsEnabled) canvas.drawPath(barPath, bandPaint(i))

            // The peak cap is pushed out by the bar tip, then retreats under gravity.
            if (updatePeak(i, next)) stillMoving = true

            // Draw the peak cap pill at the peak position along the growth axis.
            if (peakBands[i] > 0.02f) {
                val peakPos = when (direction) {
                    VisualizerDirection.BOTTOM_TO_TOP -> viewBottom - peakBands[i] * maxBarLength
                    VisualizerDirection.TOP_TO_BOTTOM -> peakBands[i] * maxBarLength
                    VisualizerDirection.LEFT_TO_RIGHT -> peakBands[i] * maxBarLength
                    VisualizerDirection.RIGHT_TO_LEFT -> viewRight - peakBands[i] * maxBarLength
                }
                if (isHorizontal) {
                    drawRect.set(
                            (peakPos - capPillDim / 2f).coerceAtLeast(0f),
                            slotOffset,
                            (peakPos + capPillDim / 2f).coerceAtMost(viewRight),
                            slotOffset + barThickness
                    )
                } else {
                    drawRect.set(
                            slotOffset,
                            (peakPos - capPillDim / 2f).coerceAtLeast(0f),
                            slotOffset + barThickness,
                            (peakPos + capPillDim / 2f).coerceAtMost(viewBottom)
                    )
                }
                canvas.drawRoundRect(drawRect, cornerRadius, cornerRadius, peakPaint(i))
            }
        }

        return stillMoving
    }

    /**
     * Advances the peak-hold state of a single band for one frame. The peak is pushed out
     * by the band magnitude, held for [PEAK_HOLD_FRAMES], then retreats under gravity.
     *
     * @param band Index of the band to update.
     * @param magnitude Current smoothed magnitude of the band in the range [0..1].
     * @return `true` if the peak is still retreating and more frames are needed.
     */
    private fun updatePeak(band: Int, magnitude: Float): Boolean {
        if (magnitude >= peakBands[band]) {
            peakBands[band] = magnitude
            peakVelocities[band] = 0f
            peakHoldCounters[band] = PEAK_HOLD_FRAMES
            return false
        }

        if (peakHoldCounters[band] > 0) {
            peakHoldCounters[band]--
        } else {
            peakVelocities[band] = (peakVelocities[band] + GRAVITY).coerceAtMost(MAX_PEAK_VELOCITY)
            peakBands[band] = (peakBands[band] - peakVelocities[band]).coerceAtLeast(0f)
        }
        return peakBands[band] > IDLE_THRESHOLD
    }

    /**
     * Renders the retro block-stack visualization, where each band is a column of
     * discrete rectangular blocks stacked from the anchor edge, like the spectrum displays
     * of old low-resolution devices. Each block spans the band slot across the stack axis and
     * is shorter along it, so the segments read as wide, flat bricks. The number of lit blocks
     * follows the band magnitude and a single floating block marks the peak. All geometry
     * adapts to the active [direction].
     *
     * @param canvas        Canvas to draw into.
     * @param initialMoving Whether any band was already considered animating before this call.
     * @return `true` if any element is still animating.
     */
    private fun drawBlocks(canvas: Canvas, initialMoving: Boolean): Boolean {
        val isHorizontal = direction == VisualizerDirection.LEFT_TO_RIGHT ||
                direction == VisualizerDirection.RIGHT_TO_LEFT

        val slotDim = (if (isHorizontal) height else width).toFloat() / BAND_COUNT
        val maxLength = (if (isHorizontal) width else height) * maxRenderHeightFraction.coerceIn(0f, 1f)

        // The gap is shared by both axes. Across the stack the block fills the slot, along it
        // the block is shorter because the row pitch is only a fraction of the slot size.
        val gap = slotDim * BLOCK_GAP_FRACTION
        val blockWidth = slotDim - gap
        val pitch = slotDim * BLOCK_PITCH_FRACTION
        val blockLength = pitch - gap
        val rowCount = (maxLength / pitch).toInt()
        if (rowCount < 1 || blockWidth <= 0f || blockLength <= 0f) return initialMoving

        val shortSide = min(blockWidth, blockLength)
        val cornerRadius = (cornerRadiusFraction * shortSide).coerceIn(0f, shortSide / 2f)
        val viewBottom = height.toFloat()
        val viewRight = width.toFloat()
        var stillMoving = initialMoving
        if (spectrumColorsEnabled) spectrumPaint.shader = null

        for (i in 0 until BAND_COUNT) {
            val next = currentBands[i]
            val crossStart = i * slotDim + gap / 2f
            val litCount = ceil(next * rowCount).toInt().coerceIn(1, rowCount)

            if (updatePeak(i, next)) stillMoving = true
            val peakRow = ceil(peakBands[i] * rowCount).toInt().coerceIn(0, rowCount)

            for (row in 0 until rowCount) {
                val isLit = row < litCount
                val isPeak = row == peakRow - 1 && peakRow > litCount
                if (!isLit && !isPeak) continue
                if (isLit && !barsEnabled) continue

                val start = row * pitch
                val end = start + blockLength
                when (direction) {
                    VisualizerDirection.BOTTOM_TO_TOP ->
                        drawRect.set(crossStart, viewBottom - end, crossStart + blockWidth, viewBottom - start)
                    VisualizerDirection.TOP_TO_BOTTOM ->
                        drawRect.set(crossStart, start, crossStart + blockWidth, end)
                    VisualizerDirection.LEFT_TO_RIGHT ->
                        drawRect.set(start, crossStart, end, crossStart + blockWidth)
                    VisualizerDirection.RIGHT_TO_LEFT ->
                        drawRect.set(viewRight - end, crossStart, viewRight - start, crossStart + blockWidth)
                }
                canvas.drawRoundRect(drawRect, cornerRadius, cornerRadius, if (isLit) bandPaint(i) else peakPaint(i))
            }
        }

        return stillMoving
    }

    /**
     * Renders the LED dot-matrix visualization. Every band is a column of round dots stacked from
     * the anchor edge. Lit dots follow the band magnitude, a floating dot marks the peak, and the
     * dots the bar has left fade out and shrink away, and relight if the bar rises over them again. All geometry adapts to the active [direction].
     *
     * @param canvas        Canvas to draw into.
     * @param initialMoving Whether any band was already considered animating before this call.
     * @return `true` if any element is still animating.
     */
    private fun drawDots(canvas: Canvas, initialMoving: Boolean): Boolean {
        val isHorizontal = direction == VisualizerDirection.LEFT_TO_RIGHT ||
                direction == VisualizerDirection.RIGHT_TO_LEFT

        val slotDim = (if (isHorizontal) height else width).toFloat() / BAND_COUNT
        val maxLength = (if (isHorizontal) width else height) * maxRenderHeightFraction.coerceIn(0f, 1f)
        val rowCount = (maxLength / slotDim).toInt()
        val dotRadius = slotDim * (1f - DOT_GAP_FRACTION) / 2f
        if (rowCount < 1 || dotRadius <= 0f) return initialMoving

        val viewBottom = height.toFloat()
        val viewRight = width.toFloat()
        var stillMoving = initialMoving
        if (spectrumColorsEnabled) spectrumPaint.shader = null

        if (dotTrail.size != BAND_COUNT * rowCount) dotTrail = FloatArray(BAND_COUNT * rowCount)

        for (i in 0 until BAND_COUNT) {
            val next = currentBands[i]
            val cross = (i + 0.5f) * slotDim
            val litCount = ceil(next * rowCount).toInt().coerceIn(1, rowCount)

            if (updatePeak(i, next)) stillMoving = true
            val peakRow = ceil(peakBands[i] * rowCount).toInt().coerceIn(0, rowCount)

            for (row in 0 until rowCount) {
                val isLit = row < litCount
                val isPeak = row == peakRow - 1 && peakRow > litCount
                val trailIndex = i * rowCount + row
                if (isLit && !barsEnabled) continue

                val along = (row + 0.5f) * slotDim
                val x: Float
                val y: Float
                when (direction) {
                    VisualizerDirection.BOTTOM_TO_TOP -> {
                        x = cross; y = viewBottom - along
                    }
                    VisualizerDirection.TOP_TO_BOTTOM -> {
                        x = cross; y = along
                    }
                    VisualizerDirection.LEFT_TO_RIGHT -> {
                        x = along; y = cross
                    }
                    VisualizerDirection.RIGHT_TO_LEFT -> {
                        x = viewRight - along; y = cross
                    }
                }

                when {
                    isLit -> {
                        dotTrail[trailIndex] = 1f
                        canvas.drawCircle(x, y, dotRadius, bandPaint(i))
                    }
                    isPeak -> {
                        dotTrail[trailIndex] = 1f
                        canvas.drawCircle(x, y, dotRadius, peakPaint(i))
                    }
                    dotTrail[trailIndex] > DOT_TRAIL_IDLE -> {
                        // A dot the bar has left fades and shrinks until it disappears, and relights when the bar returns.
                        val trail = dotTrail[trailIndex] * DOT_TRAIL_DECAY
                        dotTrail[trailIndex] = trail
                        stillMoving = true

                        // The paint is shared, so the alpha is restored right after the dim dot.
                        val paint = bandPaint(i)
                        val alpha = paint.alpha
                        paint.alpha = (alpha * DOT_GHOST_ALPHA * trail).toInt()
                        canvas.drawCircle(x, y, dotRadius * (DOT_GHOST_SCALE + (1f - DOT_GHOST_SCALE) * trail), paint)
                        paint.alpha = alpha
                    }
                    else -> dotTrail[trailIndex] = 0f
                }
            }
        }

        return stillMoving
    }

    /**
     * Renders the shooting-bar visualization. Every band is a lane that fires tracers from the
     * anchor edge. While a band is active it streams thin, short tracers at a rate that follows
     * its magnitude. When the band jumps, it fires one long, wide, colored tracer that flies
     * faster. Each tracer fades out as it nears its target point, which follows the band magnitude
     * at the time it was fired. All geometry adapts to the active [direction].
     *
     * @param canvas        Canvas to draw into.
     * @param initialMoving Whether any band was already considered animating before this call.
     * @return `true` if any element is still animating.
     */
    private fun drawTracers(canvas: Canvas, initialMoving: Boolean): Boolean {
        val isHorizontal = direction == VisualizerDirection.LEFT_TO_RIGHT ||
                direction == VisualizerDirection.RIGHT_TO_LEFT

        val slotDim = (if (isHorizontal) height else width).toFloat() / BAND_COUNT
        val maxLength = (if (isHorizontal) width else height) * maxRenderHeightFraction.coerceIn(0f, 1f)
        if (slotDim <= 0f || maxLength <= 0f) return initialMoving

        // Tracer motion is timed in 60 fps frames, so it flies at the same speed on 90 and 120 Hz screens.
        val now = System.nanoTime()
        val step = if (tracerLastFrameNanos == 0L) 1f else ((now - tracerLastFrameNanos) / FRAME_NANOS).coerceIn(0.25f, 3f)
        tracerLastFrameNanos = now

        for (i in 0 until BAND_COUNT) {
            val level = currentBands[i]
            if (tracerCooldown[i] > 0f) tracerCooldown[i] -= step
            if (bandGaps[i] > TRACER_HIT_GAP && tracerCooldown[i] <= 0f) {
                spawnTracer(i, true, level)
                tracerCooldown[i] = TRACER_HIT_COOLDOWN
            }

            if (level > TRACER_MIN_LEVEL) {
                tracerCredit[i] += level * TRACER_RATE * step
                while (tracerCredit[i] >= 1f) {
                    tracerCredit[i] -= 1f
                    spawnTracer(i, false, level)
                }
            } else {
                tracerCredit[i] = 0f
            }
        }

        val thinWidth = slotDim * TRACER_THIN_FRACTION
        val wideWidth = slotDim * (1f - BAR_GAP_FRACTION)
        val viewBottom = height.toFloat()
        val viewRight = width.toFloat()
        tracerPaint.shader = if (spectrumColorsEnabled) null else gradient
        var anyAlive = false

        // Thin tracers first so the wide hit tracers always sit on top of them.
        for (pass in 0..1) {
            val drawingHits = pass == 1
            val barWidth = if (drawingHits) wideWidth else thinWidth
            val cornerRadius = (cornerRadiusFraction * barWidth).coerceIn(0f, barWidth / 2f)

            for (t in 0 until TRACER_POOL_SIZE) {
                if (!tracerAlive[t] || tracerIsHit[t] != drawingHits) continue

                tracerHead[t] += tracerSpeed[t] * step
                val progress = tracerHead[t] / tracerTarget[t]
                if (progress >= 1f) {
                    tracerAlive[t] = false
                    continue
                }
                anyAlive = true

                val lane = tracerLane[t]
                val fade = (1f - progress).pow(if (drawingHits) TRACER_HIT_FADE else TRACER_THIN_FADE)
                val alpha = (fade * (if (drawingHits) 255f else TRACER_THIN_ALPHA)).toInt().coerceIn(0, 255)
                val baseColor = when {
                    !spectrumColorsEnabled -> Color.WHITE
                    drawingHits -> zoneBandColors[lane]
                    else -> baseBandColors[lane]
                }
                tracerPaint.color = ColorUtils.setAlphaComponent(baseColor, alpha)

                val headPx = tracerHead[t] * maxLength
                val tailPx = (headPx - tracerLength[t] * maxLength).coerceAtLeast(0f)
                val crossStart = lane * slotDim + (slotDim - barWidth) / 2f
                when (direction) {
                    VisualizerDirection.BOTTOM_TO_TOP ->
                        drawRect.set(crossStart, viewBottom - headPx, crossStart + barWidth, viewBottom - tailPx)
                    VisualizerDirection.TOP_TO_BOTTOM ->
                        drawRect.set(crossStart, tailPx, crossStart + barWidth, headPx)
                    VisualizerDirection.LEFT_TO_RIGHT ->
                        drawRect.set(tailPx, crossStart, headPx, crossStart + barWidth)
                    VisualizerDirection.RIGHT_TO_LEFT ->
                        drawRect.set(viewRight - headPx, crossStart, viewRight - tailPx, crossStart + barWidth)
                }
                canvas.drawRoundRect(drawRect, cornerRadius, cornerRadius, tracerPaint)
            }
        }

        return anyAlive || initialMoving
    }

    /**
     * Fires a tracer in [lane] if the pool has a free slot.
     *
     * @param lane  Band index the tracer flies along.
     * @param isHit `true` for the long, wide, colored tracer fired by a band jump.
     * @param level Current magnitude of the band, which sets how far the tracer flies.
     */
    private fun spawnTracer(lane: Int, isHit: Boolean, level: Float) {
        for (step in 0 until TRACER_POOL_SIZE) {
            val slot = (tracerCursor + step) % TRACER_POOL_SIZE
            if (tracerAlive[slot]) continue

            tracerAlive[slot] = true
            tracerIsHit[slot] = isHit
            tracerLane[slot] = lane
            tracerHead[slot] = 0f
            if (isHit) {
                tracerLength[slot] = TRACER_HIT_LENGTH + tracerRandom.nextFloat() * TRACER_HIT_LENGTH_JITTER
                tracerSpeed[slot] = TRACER_HIT_SPEED
                tracerTarget[slot] = (level * TRACER_HIT_REACH + TRACER_HIT_REACH_BONUS).coerceAtMost(1f)
            } else {
                tracerLength[slot] = TRACER_THIN_LENGTH + tracerRandom.nextFloat() * TRACER_THIN_LENGTH_JITTER
                tracerSpeed[slot] = TRACER_THIN_SPEED + tracerRandom.nextFloat() * TRACER_THIN_SPEED_JITTER
                tracerTarget[slot] = (level * (TRACER_THIN_REACH_MIN + tracerRandom.nextFloat() * (TRACER_THIN_REACH_MAX - TRACER_THIN_REACH_MIN)))
                    .coerceIn(TRACER_MIN_TARGET, 1f)
            }
            tracerCursor = (slot + 1) % TRACER_POOL_SIZE
            return
        }
    }

    /**
     * Renders the needle visualization. Every band is a hairline stem that follows its magnitude,
     * topped by a dot with a soft halo. A band hit tosses the dot above its stem, and gravity
     * brings it back to bounce on the tip until it settles. All geometry adapts to the active
     * [direction].
     *
     * @param canvas        Canvas to draw into.
     * @param initialMoving Whether any band was already considered animating before this call.
     * @return `true` if any element is still animating.
     */
    private fun drawNeedles(canvas: Canvas, initialMoving: Boolean): Boolean {
        val isHorizontal = direction == VisualizerDirection.LEFT_TO_RIGHT ||
                direction == VisualizerDirection.RIGHT_TO_LEFT

        val slotDim = (if (isHorizontal) height else width).toFloat() / BAND_COUNT
        val dotRadius = slotDim * NEEDLE_DOT_FRACTION / 2f
        val haloRadius = dotRadius * NEEDLE_HALO_SCALE
        val stemHalfWidth = max(slotDim * NEEDLE_STEM_FRACTION, 1f) / 2f
        val primary = (if (isHorizontal) width else height) * maxRenderHeightFraction.coerceIn(0f, 1f)
        // Keeps the halo of the highest dot inside the view.
        val maxLength = primary - dotRadius - haloRadius
        if (maxLength <= 0f || dotRadius <= 0f) return initialMoving

        // Timed in 60 fps frames, so dots fall at the same speed on 90 and 120 Hz screens.
        val now = System.nanoTime()
        val step = if (needleLastFrameNanos == 0L) 1f else ((now - needleLastFrameNanos) / FRAME_NANOS).coerceIn(0.25f, 3f)
        needleLastFrameNanos = now

        var stillMoving = initialMoving
        if (spectrumColorsEnabled) spectrumPaint.shader = null

        for (i in 0 until BAND_COUNT) {
            val tip = currentBands[i]
            var velocity = needleVelocities[i]
            if (bandGaps[i] > NEEDLE_HIT_GAP && needleDots[i] - tip < NEEDLE_CONTACT) {
                velocity = max(velocity, bandGaps[i] * NEEDLE_KICK)
            }
            velocity -= NEEDLE_GRAVITY * step
            var dot = needleDots[i] + velocity * step

            if (dot <= tip) {
                dot = tip
                // Slow landings come to rest instead of jittering on the tip.
                velocity = if (velocity < -NEEDLE_REST_VELOCITY) -velocity * NEEDLE_BOUNCE else 0f
            } else if (dot >= 1f) {
                dot = 1f
                velocity = min(velocity, 0f)
            }
            needleDots[i] = dot
            needleVelocities[i] = velocity
            if (velocity != 0f || dot - tip > IDLE_THRESHOLD) stillMoving = true

            val cross = (i + 0.5f) * slotDim
            val stemLength = dotRadius + tip * maxLength
            val along = dotRadius + dot * maxLength
            val x: Float
            val y: Float
            when (direction) {
                VisualizerDirection.BOTTOM_TO_TOP -> {
                    drawRect.set(cross - stemHalfWidth, height - stemLength, cross + stemHalfWidth, height.toFloat())
                    x = cross; y = height - along
                }
                VisualizerDirection.TOP_TO_BOTTOM -> {
                    drawRect.set(cross - stemHalfWidth, 0f, cross + stemHalfWidth, stemLength)
                    x = cross; y = along
                }
                VisualizerDirection.LEFT_TO_RIGHT -> {
                    drawRect.set(0f, cross - stemHalfWidth, stemLength, cross + stemHalfWidth)
                    x = along; y = cross
                }
                VisualizerDirection.RIGHT_TO_LEFT -> {
                    drawRect.set(width - stemLength, cross - stemHalfWidth, width.toFloat(), cross + stemHalfWidth)
                    x = width - along; y = cross
                }
            }

            if (barsEnabled) canvas.drawRect(drawRect, bandPaint(i))

            // The paint is shared, so the alpha is restored right after the halo.
            val paint = peakPaint(i)
            val alpha = paint.alpha
            paint.alpha = (alpha * NEEDLE_HALO_ALPHA).toInt()
            canvas.drawCircle(x, y, haloRadius, paint)
            paint.alpha = alpha
            canvas.drawCircle(x, y, dotRadius, paint)
        }

        return stillMoving
    }

    /**
     * Returns the paint used to fill the bar or block of [band]. With [spectrumColorsEnabled]
     * this is [spectrumPaint] set to the band's current color, otherwise the shared [barPaint].
     */
    private fun bandPaint(band: Int): Paint {
        if (!spectrumColorsEnabled) return barPaint
        spectrumPaint.color = spectrumBandColors[band]
        return spectrumPaint
    }

    /**
     * Returns the paint used to fill the peak cap of [band]. With [spectrumColorsEnabled] the
     * cap blends from the cap color toward the band's zone color according to its peak height,
     * otherwise the shared [capPaint] is used.
     */
    private fun peakPaint(band: Int): Paint {
        if (!spectrumColorsEnabled) return capPaint
        spectrumPaint.color = ColorUtils.blendARGB(capPaint.color, zoneBandColors[band], punchyWeight(capHitEnergies[band]))
        return spectrumPaint
    }

    /**
     * Attaches a gradient shader built from the current band colors to the spectrum wave paints.
     * Does nothing unless [spectrumColorsEnabled] is on.
     */
    private fun applyWavePaints() {
        if (spectrumColorsEnabled) {
            val shader = buildSpectrumShader()
            spectrumPaint.shader = shader
            spectrumSecondaryPaint.shader = shader
        }
    }

    /**
     * Renders the fluid wave visualization using two stacked filled paths.
     *
     * The front wave follows the spectrum but is smoothed across neighboring bands and eased over
     * time, so it flows like liquid instead of twitching band by band. Behind it, a translucent
     * echo wave rises with the front wave but sinks much slower, leaving a soft trail of the
     * recent loudness. Both waves adapt to the active [direction].
     *
     * @param canvas        Canvas to draw into.
     * @param initialMoving Whether any band was already considered animating before this call.
     * @return `true` if any band is still animating.
     */
    private fun drawWave(canvas: Canvas, initialMoving: Boolean): Boolean {
        val viewBottom = height.toFloat()
        val viewRight = width.toFloat()
        val stillMoving = updateWaveHeights() || initialMoving

        applyWavePaints()
        val frontPaint = if (spectrumColorsEnabled) spectrumPaint else barPaint
        val echoPaint = if (spectrumColorsEnabled) spectrumSecondaryPaint else secondaryWavePaint

        val fraction = maxRenderHeightFraction.coerceIn(0f, 1f)
        when (direction) {
            VisualizerDirection.BOTTOM_TO_TOP, VisualizerDirection.TOP_TO_BOTTOM -> {
                val fromBottom = direction == VisualizerDirection.BOTTOM_TO_TOP
                val anchor = if (fromBottom) viewBottom else 0f
                val sign = if (fromBottom) -1f else 1f
                val maxH = height * fraction
                val slotW = viewRight / BAND_COUNT
                for (i in 0 until BAND_COUNT) {
                    waveAxis[i] = (i + 0.5f) * slotW
                    waveFrontEdge[i] = anchor + sign * waveHeights[i] * maxH
                    waveEchoEdge[i] = anchor + sign * waveEcho[i] * maxH
                }
                buildWavePath(wavePathBuffer, waveAxis, waveEchoEdge, anchor)
                canvas.drawPath(wavePathBuffer, echoPaint)
                buildWavePath(wavePathBuffer, waveAxis, waveFrontEdge, anchor)
                canvas.drawPath(wavePathBuffer, frontPaint)
            }
            else -> {
                val fromLeft = direction == VisualizerDirection.LEFT_TO_RIGHT
                val anchor = if (fromLeft) 0f else viewRight
                val sign = if (fromLeft) 1f else -1f
                val maxW = width * fraction
                val slotH = viewBottom / BAND_COUNT
                for (i in 0 until BAND_COUNT) {
                    waveAxis[i] = (i + 0.5f) * slotH
                    waveFrontEdge[i] = anchor + sign * waveHeights[i] * maxW
                    waveEchoEdge[i] = anchor + sign * waveEcho[i] * maxW
                }
                buildWavePathHorizontal(wavePathBuffer, waveEchoEdge, waveAxis, anchor, viewBottom)
                canvas.drawPath(wavePathBuffer, echoPaint)
                buildWavePathHorizontal(wavePathBuffer, waveFrontEdge, waveAxis, anchor, viewBottom)
                canvas.drawPath(wavePathBuffer, frontPaint)
            }
        }

        return stillMoving
    }

    /**
     * Advances [waveHeights] and [waveEcho] by one frame. The front heights come from
     * [currentBands] blurred twice with a 1-2-1 kernel, which removes single-band spikes, and are
     * then eased toward that target at [WAVE_RISE] and [WAVE_FALL]. The echo jumps up with the
     * front wave and relaxes down at [WAVE_ECHO_FALL].
     *
     * @return `true` if any height is still moving.
     */
    private fun updateWaveHeights(): Boolean {
        for (i in 0 until BAND_COUNT) waveScratch[i] = currentBands[i]
        repeat(WAVE_BLUR_PASSES) {
            var previous = waveScratch[0]
            for (i in 0 until BAND_COUNT) {
                val current = waveScratch[i]
                val following = waveScratch[min(i + 1, BAND_COUNT - 1)]
                waveScratch[i] = (previous + 2f * current + following) * 0.25f
                previous = current
            }
        }

        var moving = false
        for (i in 0 until BAND_COUNT) {
            val target = (waveScratch[i] * WAVE_GAIN).coerceAtMost(1f)
            val height = waveHeights[i]
            val next = height + (target - height) * if (target > height) WAVE_RISE else WAVE_FALL
            waveHeights[i] = next
            waveEcho[i] = if (next > waveEcho[i]) next else waveEcho[i] + (next - waveEcho[i]) * WAVE_ECHO_FALL
            if (waveEcho[i] > IDLE_THRESHOLD) moving = true
        }
        return moving
    }

    /**
     * Populates [path] with a filled wave shape for vertical growth directions
     * ([VisualizerDirection.BOTTOM_TO_TOP] and [VisualizerDirection.TOP_TO_BOTTOM]).
     *
     * The top edge of the wave passes smoothly through the provided [by] y-coordinates
     * using midpoint quadratic Bézier interpolation.
     *
     * @param path    Reusable [Path] that is reset before use.
     * @param bx      X-center coordinate for each band (length = [BAND_COUNT]).
     * @param by      Y-coordinate of the wave edge for each band (length = [BAND_COUNT]).
     * @param anchorY Y-coordinate of the anchor edge:
     *                [height] for [VisualizerDirection.BOTTOM_TO_TOP],
     *                0 for [VisualizerDirection.TOP_TO_BOTTOM].
     */
    private fun buildWavePath(path: Path, bx: FloatArray, by: FloatArray, anchorY: Float) {
        path.reset()

        // Anchor the path at the left edge, then rise to the first band.
        path.moveTo(0f, anchorY)
        path.lineTo(0f, by[0])

        // Each quadTo uses the band center as the control point and the midpoint to the next
        // band as the end point, which keeps tangents continuous at every junction.
        for (i in 0 until BAND_COUNT - 1) {
            val midX = (bx[i] + bx[i + 1]) / 2f
            val midY = (by[i] + by[i + 1]) / 2f
            path.quadTo(bx[i], by[i], midX, midY)
        }

        // Extend the last band to the right edge, then close the fill area.
        path.lineTo(bx[BAND_COUNT - 1], by[BAND_COUNT - 1])
        path.lineTo(width.toFloat(), by[BAND_COUNT - 1])
        path.lineTo(width.toFloat(), anchorY)
        path.close()
    }

    /**
     * Populates [path] with a filled wave shape for horizontal growth directions
     * ([VisualizerDirection.LEFT_TO_RIGHT] and [VisualizerDirection.RIGHT_TO_LEFT]).
     *
     * The leading edge of the wave passes smoothly through the provided [bx] x-coordinates
     * using midpoint quadratic Bézier interpolation, with bands distributed vertically.
     *
     * @param path       Reusable [Path] that is reset before use.
     * @param bx         X-coordinate of the wave edge for each band (length = [BAND_COUNT]).
     * @param by         Y-center coordinate for each band (length = [BAND_COUNT]).
     * @param anchorX    X-coordinate of the anchor edge: 0 for [VisualizerDirection.LEFT_TO_RIGHT],
     *                   view width for [VisualizerDirection.RIGHT_TO_LEFT].
     * @param viewBottom Y-coordinate of the view's physical bottom edge.
     */
    private fun buildWavePathHorizontal(
            path: Path,
            bx: FloatArray,
            by: FloatArray,
            anchorX: Float,
            viewBottom: Float
    ) {
        path.reset()

        // Anchor the path at the top corner, then run along the top edge to the first band.
        path.moveTo(anchorX, 0f)
        path.lineTo(bx[0], 0f)

        for (i in 0 until BAND_COUNT - 1) {
            val midX = (bx[i] + bx[i + 1]) / 2f
            val midY = (by[i] + by[i + 1]) / 2f
            path.quadTo(bx[i], by[i], midX, midY)
        }

        // Extend the last band to the bottom edge, then close along the anchor edge.
        path.lineTo(bx[BAND_COUNT - 1], by[BAND_COUNT - 1])
        path.lineTo(bx[BAND_COUNT - 1], viewBottom)
        path.lineTo(anchorX, viewBottom)
        path.close()
    }

    /** Registers theme and preference listeners and syncs the view with the persisted state. */
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!isInEditMode) {
            ThemeManager.addListener(this)
            registerListener(prefsListener)
            cornerRadiusFraction = computeCornerFraction()
            applyModePreferences()
            mirrored = VisualizerPreferences.isMirrorEnabled()
            visibility = if (PlayerPreferences.isVisualizerEnabled()) VISIBLE else GONE
            capPaint.color = ThemeManager.accent.primaryAccentColor
            spectrumColorsEnabled = VisualizerPreferences.isSpectrumColorsEnabled()
        }
    }

    /** Unregisters the theme and preference listeners registered in [onAttachedToWindow]. */
    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        ThemeManager.removeListener(this)
        unregisterListener(prefsListener)
    }

    /** Applies the persisted visualizer type from [VisualizerPreferences] to [mode]. */
    private fun applyModePreferences() {
        mode = when (VisualizerPreferences.getVisualizerType()) {
            VisualizerPreferences.TYPE_WAVE -> VisualizerMode.WAVE
            VisualizerPreferences.TYPE_BLOCKS -> VisualizerMode.BLOCKS
            VisualizerPreferences.TYPE_DOTS -> VisualizerMode.DOTS
            VisualizerPreferences.TYPE_TRACERS -> VisualizerMode.TRACERS
            VisualizerPreferences.TYPE_NEEDLES -> VisualizerMode.NEEDLES
            else -> VisualizerMode.BARS
        }
    }

    /** Rebuilds the gradient and recolors the peak caps when the theme accent changes. */
    override fun onAccentChanged(accent: Accent) {
        super.onAccentChanged(accent)
        barColors = buildAccentColors()
        rebuildGradient(width, height)
        capPaint.color = accent.primaryAccentColor
        invalidate()
    }

    /** No-op, since the bars use accent colors and not theme background colors. */
    override fun onThemeChanged(theme: Theme, animate: Boolean) {
    }

    /**
     * Computes the corner radius as a fraction of the bar cross-section width
     * from the current app corner radius preference.
     */
    private fun computeCornerFraction(): Float {
        if (isInEditMode) return 0.35f
        return (AppearancePreferences.getCornerRadius() / AppearancePreferences.MAX_CORNER_RADIUS) * CORNER_RADIUS_FACTOR
    }

    /**
     * Samples a multi-stop gradient at [fraction] without building a shader.
     *
     * @param colors ARGB stops spread evenly from 0 to 1 (at least two).
     * @param fraction Position along the gradient in the range [0..1].
     */
    private fun sampleColors(colors: IntArray, fraction: Float): Int {
        val scaled = fraction.coerceIn(0f, 1f) * (colors.size - 1)
        val index = scaled.toInt().coerceAtMost(colors.size - 2)
        return ColorUtils.blendARGB(colors[index], colors[index + 1], scaled - index)
    }

    /**
     * Samples [palette] with a smoothstep blend across each full segment, so neighboring bands
     * always differ slightly and the colors flow into each other without flat plateaus.
     */
    private fun sampleZoneColor(palette: IntArray, fraction: Float): Int {
        val scaled = fraction.coerceIn(0f, 1f) * (palette.size - 1)
        val index = scaled.toInt().coerceAtMost(palette.size - 2)
        val t = scaled - index
        return ColorUtils.blendARGB(palette[index], palette[index + 1], t * t * (3f - 2f * t))
    }

    companion object {
        /** Number of frequency bands rendered. Must match the engine's VisualizerAudioProcessor band count. */
        const val BAND_COUNT = 40

        /** Gradient stop positions for the wave shader, one per band center. */
        private val SPECTRUM_POSITIONS = FloatArray(BAND_COUNT) { i -> (i + 0.5f) / BAND_COUNT }

        /**
         * Colors of the frequency spectrum, spread evenly from the lowest band to the highest in
         * the order of the visible light spectrum: warm red for the heavy bass, through orange and
         * yellow for the low mids and mids, green for the upper mids, then cyan, blue and violet
         * for the treble. Every band takes a smoothly interpolated color between two stops.
         */
        private val ZONE_COLORS = intArrayOf(
                0xFFFF1744.toInt(),
                0xFFFF7A00.toInt(),
                0xFFFFD600.toInt(),
                0xFF00E676.toInt(),
                0xFF00E5FF.toInt(),
                0xFF2979FF.toInt(),
                0xFF9D4DFF.toInt()
        )

        /** Square-rooted hit energy at which a band starts to leave the accent color. */
        private const val PUNCH_START = 0.12f

        /** Square-rooted hit energy at which a band shows the pure zone color. */
        private const val PUNCH_END = 0.75f

        /**
         * Zone colors used in [VisualizerMode.WAVE], in the same order as [ZONE_COLORS]. They are
         * bold pastel tones: saturated enough to read clearly, soft enough to suit a filled curve.
         */
        private val WAVE_ZONE_COLORS = intArrayOf(
                0xFFFF6B81.toInt(),
                0xFFFFA45C.toInt(),
                0xFFFFE066.toInt(),
                0xFF5CF2A0.toInt(),
                0xFF5CE1FF.toInt(),
                0xFF5AA9FF.toInt(),
                0xFFC77DFF.toInt()
        )

        /** Number of neighboring bands on each side that a hit color spreads to in the wave. */
        private const val WAVE_SPREAD_RADIUS = 6

        /** Strength kept by the hit color for each band of distance from the band that was hit. */
        private const val WAVE_SPREAD_FALLOFF = 0.78f

        /** Number of neighboring bands on each side that a hit color spreads to in bars and blocks. */
        private const val BAR_SPREAD_RADIUS = 3

        /** Strength kept by the hit color per band of distance in bars and blocks. */
        private const val BAR_SPREAD_FALLOFF = 0.65f

        /**
         * Smallest per-frame jump of a band that starts to tint it. Smaller changes are treated
         * as ordinary movement and keep the accent color.
         */
        private const val HIT_MIN_JUMP = 0.06f

        /** Per-frame jump of a band that tints it fully with its zone color. */
        private const val HIT_FULL_JUMP = 0.3f

        /**
         * Per-frame multiplier that relaxes a band's hit energy back toward the accent color.
         * Closer to 1 makes the color linger longer.
         */
        private const val HIT_DECAY = 0.95f

        /**
         * Fraction of the gap to the target hit energy closed each frame for a mild hit, so colors
         * ease in instead of snapping. The fraction rises with the hit strength and reaches 1 for
         * the strongest hits, which therefore show the full zone color immediately.
         */
        private const val HIT_ATTACK = 0.3f

        /** Per-frame multiplier for a peak cap's hit energy, slower than [HIT_DECAY] so caps linger. */
        private const val CAP_HIT_DECAY = 0.975f

        /** Hit energy below which color animation is considered finished. */
        private const val HIT_IDLE = 0.01f

        /** Fraction of each band slot occupied by the gap between adjacent bars. */
        private const val BAR_GAP_FRACTION = 0.22f

        /** Fraction of each band slot left empty between adjacent blocks in [VisualizerMode.BLOCKS]. */
        private const val BLOCK_GAP_FRACTION = 0.2f

        /**
         * Distance between the start of consecutive blocks along the stack axis, as a fraction of
         * the band slot size. Values below 1 make blocks shorter than they are wide.
         */
        private const val BLOCK_PITCH_FRACTION = 0.6f

        /** Fraction of each band slot left empty between adjacent dots in [VisualizerMode.DOTS]. */
        private const val DOT_GAP_FRACTION = 0.3f

        /** Opacity multiplier of a freshly left dot in [VisualizerMode.DOTS], before it fades away. */
        private const val DOT_GHOST_ALPHA = 0.4f

        /** Radius multiplier a left-behind dot shrinks to in [VisualizerMode.DOTS] as it fades out. */
        private const val DOT_GHOST_SCALE = 0.45f

        /** Per-frame multiplier of a left-behind dot's glow in [VisualizerMode.DOTS]. */
        private const val DOT_TRAIL_DECAY = 0.92f

        /** Glow below which a left-behind dot in [VisualizerMode.DOTS] is gone. */
        private const val DOT_TRAIL_IDLE = 0.03f

        /** Diameter of a dot in [VisualizerMode.NEEDLES] as a fraction of the band slot. */
        private const val NEEDLE_DOT_FRACTION = 0.7f

        /** Width of a stem in [VisualizerMode.NEEDLES] as a fraction of the band slot. */
        private const val NEEDLE_STEM_FRACTION = 0.14f

        /** Halo radius relative to the dot radius, and its opacity relative to the dot. */
        private const val NEEDLE_HALO_SCALE = 1.9f
        private const val NEEDLE_HALO_ALPHA = 0.25f

        /** Band-to-target gap that counts as a hit and tosses the dot. */
        private const val NEEDLE_HIT_GAP = 0.1f

        /** Largest distance from the stem tip at which a hit still reaches the dot. */
        private const val NEEDLE_CONTACT = 0.05f

        /** Upward velocity given to a dot per unit of band-to-target gap. */
        private const val NEEDLE_KICK = 0.08f

        /** Velocity a dot loses each frame. */
        private const val NEEDLE_GRAVITY = 0.0022f

        /** Share of its speed a dot keeps when it bounces. */
        private const val NEEDLE_BOUNCE = 0.5f

        /** Landing speed below which a dot stops bouncing. */
        private const val NEEDLE_REST_VELOCITY = 0.008f

        /** Lerp factor per frame when a bar is rising toward a louder target. */
        private const val RISE_SPEED = 0.25f

        /** Lerp factor per frame when a bar is falling toward a quieter target. */
        private const val FALL_SPEED = 0.04f

        /**
         * Gravity added to a cap's velocity each frame while it is retreating.
         * Normalized units (0..1 per frame squared).
         */
        private const val GRAVITY = 0.0018f

        /** Terminal velocity cap for the retreating peak pill. */
        private const val MAX_PEAK_VELOCITY = 0.04f

        /** Frames the peak cap holds its highest position before gravity starts. */
        private const val PEAK_HOLD_FRAMES = 60

        /** Change threshold below which a bar is considered idle and animation may stop. */
        private const val IDLE_THRESHOLD = 0.0008f

        /** Minimum bar length in pixels so silent bars remain perceptible. */
        private const val MIN_BAR_PX = 4f

        /** AGC attack: how quickly [smoothedMax] rises to a louder signal. */
        private const val AGC_ATTACK = 0.4f

        /** AGC release: how slowly [smoothedMax] decays during quiet passages. */
        private const val AGC_RELEASE = 0.004f

        /** Floor for [smoothedMax] to prevent division-by-zero during silence. */
        private const val MIN_SMOOTHED_MAX = 0.0001f

        /**
         * Normalized magnitude below which a band is treated as silence (noise floor gate).
         * Kept intentionally low so quiet treble content remains visible; only true
         * FFT-leakage noise (sub-1.5% of peak) is suppressed.
         */
        private const val NOISE_FLOOR = 0.015f

        /**
         * Scale factor applied to the normalized app corner radius when mapping it to bar width.
         * Values above 1.0 produce pill-shaped bars at maximum app corner radius.
         */
        const val CORNER_RADIUS_FACTOR = 1.5f

        /** Number of 1-2-1 blur passes that spread each band over its neighbors in [VisualizerMode.WAVE]. */
        private const val WAVE_BLUR_PASSES = 2

        /** Gain that restores the height lost to blurring, so the wave still reaches the top on loud peaks. */
        private const val WAVE_GAIN = 1.2f

        /** Fraction of the gap the wave closes per frame while rising. */
        private const val WAVE_RISE = 0.22f

        /** Fraction of the gap the wave closes per frame while falling. */
        private const val WAVE_FALL = 0.12f

        /** Fraction of the gap the trailing echo wave closes per frame while sinking. */
        private const val WAVE_ECHO_FALL = 0.025f

        /** Number of tracers that can be in flight at once in [VisualizerMode.TRACERS]. */
        private const val TRACER_POOL_SIZE = 800

        /** Duration of one 60 fps frame in nanoseconds, the unit of tracer motion. */
        private const val FRAME_NANOS = 16_666_667f

        /** Fixed seed so the tracer spread looks the same on every start. */
        private const val TRACER_SEED = 417L

        /** Band magnitude below which a lane stops streaming steady tracers. */
        private const val TRACER_MIN_LEVEL = 0.05f

        /** Steady tracers fired per frame by a lane at full magnitude. */
        private const val TRACER_RATE = 0.15f

        /** Band-to-target gap that counts as a hit and fires a hit tracer. */
        private const val TRACER_HIT_GAP = 0.1f

        /** Frames a lane waits between hit tracers, so one long jump does not fire a burst. */
        private const val TRACER_HIT_COOLDOWN = 6f

        /** Fraction of the band slot taken by a thin tracer. */
        private const val TRACER_THIN_FRACTION = 0.26f

        /** Length of a thin tracer, as a fraction of the render length, plus up to the jitter. */
        private const val TRACER_THIN_LENGTH = 0.05f
        private const val TRACER_THIN_LENGTH_JITTER = 0.05f

        /** Per-frame travel of a thin tracer, as a fraction of the render length, plus up to the jitter. */
        private const val TRACER_THIN_SPEED = 0.021f
        private const val TRACER_THIN_SPEED_JITTER = 0.006f

        /** Smallest share of the band magnitude that a thin tracer flies to; the rest is random per tracer. */
        private const val TRACER_THIN_REACH_MIN = 0.8f

        /** Largest share of the band magnitude that a thin tracer flies to; above 1 it overshoots the bar height. */
        private const val TRACER_THIN_REACH_MAX = 1.25f

        /** Shortest distance a thin tracer flies, as a fraction of the render length. */
        private const val TRACER_MIN_TARGET = 0.08f

        /** Peak opacity of a thin tracer on the 0 to 255 scale. */
        private const val TRACER_THIN_ALPHA = 190f

        /** Exponent of the thin tracer fade; higher values fade sooner. */
        private const val TRACER_THIN_FADE = 1f

        /** Length of a hit tracer, as a fraction of the render length, plus up to the jitter. */
        private const val TRACER_HIT_LENGTH = 0.2f
        private const val TRACER_HIT_LENGTH_JITTER = 0.08f

        /** Per-frame travel of a hit tracer, as a fraction of the render length. */
        private const val TRACER_HIT_SPEED = 0.022f

        /** A hit tracer flies to the band magnitude times this factor, plus the bonus. */
        private const val TRACER_HIT_REACH = 1.1f
        private const val TRACER_HIT_REACH_BONUS = 0.3f

        /** Exponent of the hit tracer fade; higher values make it fade out quicker after emitting. */
        private const val TRACER_HIT_FADE = 1.5f
    }
}
