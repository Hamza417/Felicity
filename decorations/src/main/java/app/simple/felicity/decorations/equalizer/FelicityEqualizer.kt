package app.simple.felicity.decorations.equalizer

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.VibrationEffect
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.dynamicanimation.animation.FlingAnimation
import androidx.dynamicanimation.animation.FloatPropertyCompat
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.RecyclerView.Adapter
import app.simple.felicity.decoration.R
import app.simple.felicity.decorations.drawables.ThumbPillDrawable
import app.simple.felicity.decorations.equalizer.FelicityEqualizer.Companion.NO_ACTIVE_BAND
import app.simple.felicity.decorations.highlight.HighlightTextView
import app.simple.felicity.decorations.knobs.FelicityKnobListener
import app.simple.felicity.decorations.knobs.FelicityKnobView
import app.simple.felicity.decorations.knobs.KnobMode
import app.simple.felicity.decorations.seekbars.FelicitySeekbar
import app.simple.felicity.decorations.typeface.TypeFace
import app.simple.felicity.decorations.utils.TextViewUtils.setDrawableTint
import app.simple.felicity.decorations.utils.VibrateUtils.vibrateEffect
import app.simple.felicity.manager.SharedPreferences.registerSharedPreferenceChangeListener
import app.simple.felicity.manager.SharedPreferences.unregisterSharedPreferenceChangeListener
import app.simple.felicity.preferences.AppearancePreferences
import app.simple.felicity.theme.interfaces.ThemeChangedListener
import app.simple.felicity.theme.managers.ThemeManager
import app.simple.felicity.theme.models.Accent
import app.simple.felicity.theme.models.Theme
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln

/**
 * A 10-band graphic equalizer slider view plus a dedicated pre-amplifier slider,
 * spanning 31 Hz to 16 kHz with an overall gain stage.
 *
 * The preamp column is rendered at the far left with a tinted background highlight
 * and a vertical separator that visually distinguishes it from the 10 EQ-band columns.
 * Each band (including the preamp) is rendered as a vertical slider with a fader-style
 * pill thumb featuring three horizontal grip lines. A smooth Catmull-Rom spline
 * (EQ bands only) connects the 10 band-gain thumbs to represent the frequency curve.
 *
 * The text-gap calculation is restructured so [textGapPx] exclusively controls the gap
 * between the track and the label row without accumulating extra space at the bottom of
 * the view when the value is changed. [verticalPaddingDp] controls the top padding above
 * the slider track and the bottom padding below the label row simultaneously.
 *
 * @author Hamza417
 */
class FelicityEqualizer @JvmOverloads constructor(
        context: Context,
        attrs: AttributeSet? = null,
        defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr), ThemeChangedListener, SharedPreferences.OnSharedPreferenceChangeListener {

    // -------------------------------------------------------------------------
    // Public interface
    // -------------------------------------------------------------------------

    /**
     * Callback fired whenever a band's gain changes due to user interaction.
     */
    fun interface OnBandChangedListener {
        /**
         * @param bandIndex [PREAMP_BAND_INDEX] for the preamp, 0-9 for EQ bands
         * @param gain      current gain in dB, range [MIN_DB .. MAX_DB]
         * @param fromUser  true when the change originated from a touch event
         */
        fun onBandChanged(bandIndex: Int, gain: Float, fromUser: Boolean)
    }

    /**
     * Callback fired in real-time whenever any parametric EQ band changes — whether
     * the user is dragging the gain slider, turning the Q knob, or turning the
     * frequency knob. The full band list is provided so the listener can push a
     * complete snapshot to the DSP without having to query the view again.
     */
    fun interface OnPeqBandChangedListener {
        /**
         * @param bands A snapshot of all PEQ bands in their updated state.
         */
        fun onPeqBandsChanged(bands: List<PeqBand>)
    }

    fun interface OnBandLongClickListener {
        fun onBandLongClick(bandIndex: Int, currentGain: Float)
    }

    fun interface OnPeqBandEditClickListener {
        fun onPeqBandEditClick(bandIndex: Int, band: PeqBand)
    }

    private var bandChangedListener: OnBandChangedListener? = null
    private var peqBandChangedListener: OnPeqBandChangedListener? = null
    private var bandLongClickListener: OnBandLongClickListener? = null
    private var peqBandEditClickListener: OnPeqBandEditClickListener? = null

    fun setOnBandChangedListener(listener: OnBandChangedListener?) {
        bandChangedListener = listener
    }

    fun setOnPeqBandChangedListener(listener: OnPeqBandChangedListener?) {
        peqBandChangedListener = listener
    }

    fun setOnBandLongClickListener(listener: OnBandLongClickListener?) {
        bandLongClickListener = listener
    }

    fun setOnPeqBandEditClickListener(listener: OnPeqBandEditClickListener?) {
        peqBandEditClickListener = listener
    }

    // -------------------------------------------------------------------------
    // Constants
    // -------------------------------------------------------------------------

    companion object {
        /** Number of EQ frequency bands (31 Hz → 16 kHz). */
        private const val BAND_COUNT = 10

        /** Total visual columns: 1 preamp + 10 EQ bands. */
        private const val TOTAL_COLUMNS = BAND_COUNT + 1

        const val MIN_DB = -15f
        const val MAX_DB = 15f
        private const val DEFAULT_DB = 0f

        /**
         * Band index used in [OnBandChangedListener] callbacks to identify the
         * pre-amplifier slider. The 10 EQ bands use indices 0–9.
         */
        const val PREAMP_BAND_INDEX = -1

        /** Sentinel value for [activeBandIndex] meaning no band is currently touched. */
        private const val NO_ACTIVE_BAND = Int.MIN_VALUE

        /** Human-readable frequency labels for each EQ band. */
        val FREQUENCY_LABELS = arrayOf(
                "31 Hz", "62 Hz", "125 Hz", "250 Hz", "500 Hz",
                "1 kHz", "2 kHz", "4 kHz", "8 kHz", "16 kHz"
        )

        private const val OVERSCROLL_DECAY_FACTOR = 400f
        private const val MAX_OVERSCROLL_DP = 128f
        private const val TAG = "FelicityEqualizer"

        /** Minimum Q value exposed by the frequency knob. */
        const val PEQ_Q_MIN = 0.1f

        /** Maximum Q value exposed by the frequency knob. */
        const val PEQ_Q_MAX = 12f

        /** Minimum frequency in Hz for the freq knob (log scale). */
        const val PEQ_FREQ_MIN_HZ = 20f

        /** Maximum frequency in Hz for the freq knob (log scale). */
        const val PEQ_FREQ_MAX_HZ = 20000f

        /**
         * Holds the gain, Q, and center frequency for a single parametric EQ band.
         * All values are in their real units — normalization only happens during drawing.
         */
        data class PeqBand(
                var gain: Float = 0f,
                var q: Float = 1.0f,
                var frequencyHz: Float = 1000f,
                @ColorInt var color: Int = 0,
                var type: Int = 0
        )

        /** The available display modes for this equalizer widget. */
        enum class Mode { GRAPHIC, PARAMETRIC }
    }

    private inner class PEQBandViewHolder(root: View) : RecyclerView.ViewHolder(root) {
        val gainSlider: FelicitySeekbar = root.findViewById(R.id.peq_gain_slider)
        val gainValue: HighlightTextView = root.findViewById(R.id.peq_gain_value)
        val qKnob: FelicityKnobView = root.findViewById(R.id.q_knob)
        val freqKnob: FelicityKnobView = root.findViewById(R.id.frequency_knob)
        val editBtn: View = root.findViewById(R.id.peq_edit_button)
        val deleteBtn: View = root.findViewById(R.id.peq_delete_button)
        val currentBand: TextView = root.findViewById(R.id.current_band)
        val bgDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
        }

        init {
            root.background = bgDrawable
            setupListeners()
        }

        private fun setupListeners() {
            gainSlider.dualMode = true
            gainSlider.setOnSeekChangeListener(object : FelicitySeekbar.OnSeekChangeListener {
                override fun onProgressChanged(seekbar: FelicitySeekbar, progress: Float, fromUser: Boolean) {
                    if (fromUser) {
                        val index = bindingAdapterPosition
                        if (index in peqBands.indices) {
                            peqBands[index].gain = MIN_DB + (progress / 100f) * (MAX_DB - MIN_DB)
                            peqBandChangedListener?.onPeqBandsChanged(peqBands)
                        }
                    }

                    gainValue.text = formatGain(MIN_DB + (progress / 100f) * (MAX_DB - MIN_DB))
                }

                override fun onStartTrackingTouch(seekbar: FelicitySeekbar) {
                    isUserInteracting = true
                }

                override fun onStopTrackingTouch(seekbar: FelicitySeekbar) {
                    isUserInteracting = false
                }
            })

            gainSlider.setOnLongClickListener {
                val index = bindingAdapterPosition
                if (index in peqBands.indices) {
                    bandLongClickListener?.onBandLongClick(index, peqBands[index].gain)
                }
                true
            }

            gainValue.setOnClickListener {
                val index = bindingAdapterPosition
                if (index in peqBands.indices) {
                    peqBandEditClickListener?.onPeqBandEditClick(index, peqBands[index])
                }
            }

            qKnob.knobMode = KnobMode.FIXED
            qKnob.majorTickCount = 12
            qKnob.minorTicksPerInterval = 3
            qKnob.setTickTexts(formatQLabel(PEQ_Q_MIN), formatQLabel(PEQ_Q_MAX))
            qKnob.setListener(object : FelicityKnobListener {
                override fun onIncrement(value: Float) {}
                override fun onRotate(value: Float) {
                    val index = bindingAdapterPosition
                    if (index in peqBands.indices) {
                        peqBands[index].q = normalizedToQ(value / 100f)
                        peqBandChangedListener?.onPeqBandsChanged(peqBands)
                    }
                }

                override fun onLabel(value: Float): String = "Q ${formatQLabel(normalizedToQ(value / 100f))}"
                override fun onUserInteractionStart(value: Float) {
                    isUserInteracting = true
                }

                override fun onUserInteractionEnd(value: Float) {
                    isUserInteracting = false
                }
            })

            freqKnob.knobMode = KnobMode.FIXED
            freqKnob.majorTickCount = 20
            freqKnob.minorTicksPerInterval = 5
            freqKnob.setTickTexts(formatFreqLabel(PEQ_FREQ_MIN_HZ), formatFreqLabel(PEQ_FREQ_MAX_HZ))
            freqKnob.setListener(object : FelicityKnobListener {
                override fun onIncrement(value: Float) {}
                override fun onRotate(value: Float) {
                    val index = bindingAdapterPosition
                    if (index in peqBands.indices) {
                        peqBands[index].frequencyHz = normalizedToFreq(value / 100f)
                        peqBandChangedListener?.onPeqBandsChanged(peqBands)
                    }
                }

                override fun onLabel(value: Float): String = formatFreqLabel(normalizedToFreq(value / 100f))
                override fun onUserInteractionStart(value: Float) {
                    isUserInteracting = true
                }

                override fun onUserInteractionEnd(value: Float) {
                    isUserInteracting = false
                }
            })

            editBtn.setOnClickListener {
                val index = bindingAdapterPosition
                if (index in peqBands.indices) {
                    peqBandEditClickListener?.onPeqBandEditClick(index, peqBands[index])
                }
            }

            deleteBtn.setOnClickListener {
                val index = bindingAdapterPosition
                if (index in peqBands.indices) {
                    peqBands.removeAt(index)
                    peqAdapter.notifyItemRemoved(index)

                    // Delay the label update slightly to let the remove animation run
                    peqContainerRecyclerView.postDelayed({
                                                             val size = peqBands.size
                                                             if (size > index) {
                                                                 peqAdapter.notifyItemRangeChanged(index, size - index, "LABEL_ONLY")
                                                             }
                                                         }, 250)

                    // Do NOT recalculate layout or invalidate here, let RecyclerView handle its bounds
                    peqBandChangedListener?.onPeqBandsChanged(peqBands)
                }
            }
        }

        fun bind(band: PeqBand, index: Int) {
            val currentProgress = ((band.gain - MIN_DB) / (MAX_DB - MIN_DB) * 100f).coerceIn(0f, 100f)
            if (abs(gainSlider.getProgress() - currentProgress) > 0.01f) {
                gainSlider.setProgress(currentProgress, false)
            }

            val qTarget = qToNormalized(band.q) * 100f
            if (abs(qKnob.getKnobPosition() - qTarget) > 0.01f) {
                qKnob.setKnobPosition(qTarget, animate = false)
            }

            val freqTarget = freqToNormalized(band.frequencyHz) * 100f
            if (abs(freqKnob.getKnobPosition() - freqTarget) > 0.01f) {
                freqKnob.setKnobPosition(freqTarget, animate = false)
            }

            val bandColor = if (band.color == 0) accentColor else band.color
            bgDrawable.cornerRadius = 10f * d
            bgDrawable.setColor(
                    Color.argb(18, Color.red(bandColor), Color.green(bandColor), Color.blue(bandColor))
            )

            gainValue.text = formatGain(band.gain)
            gainValue.setCustomHighlightColor(bandColor)

            gainSlider.setProgressColor(bandColor)
            gainSlider.setLabelBackgroundColor(bandColor)
            currentBand.setDrawableTint(bandColor)
            currentBand.text = buildString {
                append("B")
                append(index + 1)
            }
        }
    }

    private inner class AddBandViewHolder(root: View) : RecyclerView.ViewHolder(root) {
        private val bgDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
        }

        init {
            root.background = bgDrawable
            root.setOnClickListener { addPeqBand() }
            root.findViewById<View>(R.id.add_band_button).setOnClickListener { addPeqBand() }
        }

        fun bind() {
            bgDrawable.cornerRadius = 10f * d
            bgDrawable.setColor(
                    Color.argb(18, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
            )
        }
    }

    private inner class PeqAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private val VIEW_TYPE_BAND = 0
        private val VIEW_TYPE_ADD = 1

        override fun getItemViewType(position: Int): Int {
            return if (position == peqBands.size) VIEW_TYPE_ADD else VIEW_TYPE_BAND
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            if (viewType == VIEW_TYPE_ADD) {
                val view = LayoutInflater.from(context).inflate(R.layout.layout_peq_add_band, parent, false)
                val layoutParams = view.layoutParams as RecyclerView.LayoutParams
                val marginH = (4f * d).toInt()
                layoutParams.setMargins(marginH, 0, marginH, 0)
                view.layoutParams = layoutParams
                return AddBandViewHolder(view)
            } else {
                val view = LayoutInflater.from(context).inflate(R.layout.layout_peq_band, parent, false)
                val layoutParams = RecyclerView.LayoutParams(
                        RecyclerView.LayoutParams.WRAP_CONTENT,
                        RecyclerView.LayoutParams.MATCH_PARENT
                ).apply {
                    val marginH = (4f * d).toInt()
                    setMargins(marginH, 0, marginH, 0)
                }
                view.layoutParams = layoutParams
                return PEQBandViewHolder(view)
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when {
                getItemViewType(position) == VIEW_TYPE_BAND -> {
                    (holder as PEQBandViewHolder).bind(peqBands[position], position)
                }
                getItemViewType(position) == VIEW_TYPE_ADD -> {
                    (holder as AddBandViewHolder).bind()
                }
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
            when {
                payloads.contains("LABEL_ONLY") && holder is PEQBandViewHolder -> {
                    holder.currentBand.text = buildString {
                        append("B")
                        append(position + 1)
                    }
                }
                else -> {
                    super.onBindViewHolder(holder, position, payloads)
                }
            }
        }

        override fun getItemCount(): Int = peqBands.size + 1
    }

    private val peqAdapter = PeqAdapter().apply {
        stateRestorationPolicy = Adapter.StateRestorationPolicy.ALLOW
    }

    // -------------------------------------------------------------------------
    // State
    // -------------------------------------------------------------------------

    /** Raw gain values for EQ bands 0–9 in dB. */
    private val gains = FloatArray(BAND_COUNT)

    /** Animated display values for EQ bands 0–9 (driven by ValueAnimator). */
    private val displayGains = FloatArray(BAND_COUNT)
    private val gainAnimators = arrayOfNulls<ValueAnimator>(BAND_COUNT)

    /** Raw gain for the preamp in dB. */
    private var preampGain: Float = DEFAULT_DB

    /** Animated display value for the preamp. */
    private var preampDisplayGain: Float = DEFAULT_DB
    private var preampGainAnimator: ValueAnimator? = null

    private var isUserInteracting = false

    // -------------------------------------------------------------------------
    // Scroll state
    // -------------------------------------------------------------------------

    private var scrollOffset = 0f
    private var maxScroll = 0f
    private var centeredMode = false
    private var centeringOffset = 0f

    // -------------------------------------------------------------------------
    // Mode and PEQ state
    // -------------------------------------------------------------------------

    /**
     * Container for parametric EQ band views.
     */
    private val peqContainerRecyclerView = RecyclerView(context).apply {
        id = android.R.id.list
        layoutManager = LinearLayoutManager(context, RecyclerView.HORIZONTAL, false)
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        visibility = GONE
        clipChildren = true
        clipToPadding = true
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, 10f * resources.displayMetrics.density)
            }
        }
        overScrollMode = OVER_SCROLL_NEVER
        itemAnimator = DefaultItemAnimator().apply {
            addDuration = 250L
            removeDuration = 250L
            moveDuration = 250L
        }
    }

    /**
     * Switches between the 10-band graphic EQ and the parametric EQ.
     * Changing this triggers a full layout recalculation and redraw, while deferring
     * PEQ band inflation until parametric mode is actually visible.
     */
    var mode: Mode = Mode.GRAPHIC
        set(value) {
            if (field == value) return
            field = value
            peqContainerRecyclerView.visibility = if (value == Mode.PARAMETRIC) VISIBLE else GONE
            if (width > 0 && height > 0) recalculateLayout(width, height)
            invalidate()
        }

    /** The list of parametric bands the user has added. Starts with two default bands. */
    private val peqBands = mutableListOf(
            PeqBand(gain = 0f, q = 1f, frequencyHz = 200f),
            PeqBand(gain = 0f, q = 1f, frequencyHz = 2000f)
    )

    // -------------------------------------------------------------------------
    // Overscroll spring / fling
    // -------------------------------------------------------------------------

    private val maxOverscrollPx get() = MAX_OVERSCROLL_DP * resources.displayMetrics.density

    private val scrollOffsetProperty = object : FloatPropertyCompat<FelicityEqualizer>("scrollOffset") {
        override fun getValue(view: FelicityEqualizer): Float = view.scrollOffset
        override fun setValue(view: FelicityEqualizer, value: Float) {
            view.scrollOffset = value.coerceIn(-maxOverscrollPx, maxScroll + maxOverscrollPx)
            view.invalidate()
        }
    }

    private val scrollSpring = SpringAnimation(this, scrollOffsetProperty).apply {
        spring = SpringForce().apply {
            stiffness = SpringForce.STIFFNESS_LOW
            dampingRatio = SpringForce.DAMPING_RATIO_NO_BOUNCY
        }
    }

    private val scrollFling = FlingAnimation(this, scrollOffsetProperty).apply {
        friction = 1.1f
        addEndListener { _, _, _, velocity ->
            snapScrollToBounds(velocity)
        }
    }

    private var velocityTracker: VelocityTracker? = null

    // -------------------------------------------------------------------------
    // Touch state
    // -------------------------------------------------------------------------

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var activeBandIndex = NO_ACTIVE_BAND
    private var isScrollGesture = false
    private var isBandGesture = false
    private var touchStartX = 0f
    private var touchStartY = 0f
    private var scrollOffsetAtDown = 0f
    private var thumbYAtDown = 0f
    private var isLongPressTriggered = false

    private val longPressRunnable = Runnable {
        if (!isScrollGesture && !isBandGesture) {
            isLongPressTriggered = true
            context.vibrateEffect(VibrationEffect.EFFECT_HEAVY_CLICK, TAG)
            if (mode == Mode.GRAPHIC && activeBandIndex != NO_ACTIVE_BAND) {
                val gain = if (activeBandIndex == PREAMP_BAND_INDEX) preampDisplayGain else displayGains[activeBandIndex]
                bandLongClickListener?.onBandLongClick(activeBandIndex, gain)
            } else if (mode == Mode.PARAMETRIC && activeBandIndex == PREAMP_BAND_INDEX) {
                bandLongClickListener?.onBandLongClick(activeBandIndex, preampDisplayGain)
            }
        }
    }

    // -------------------------------------------------------------------------
    // Press-scale animations per band (EQ bands 0–9 + preamp)
    // -------------------------------------------------------------------------

    private val pressScales = FloatArray(BAND_COUNT) { 1f }
    private val pressScaleAnimators = arrayOfNulls<ValueAnimator>(BAND_COUNT)
    private var preampPressScale: Float = 1f
    private var preampPressScaleAnimator: ValueAnimator? = null

    // -------------------------------------------------------------------------
    // Layout geometry (recomputed in onSizeChanged)
    // -------------------------------------------------------------------------

    private var columnWidth = 0f
    private var trackTop = 0f
    private var trackBottom = 0f
    private var trackLength = 0f

    /**
     * Top of the label row, computed in [recalculateLayout] as a fixed position
     * relative to the view bottom. [textGapPx] controls the gap between [trackBottom]
     * and this point without affecting the bottom margin.
     */
    private var textRegionTop = 0f
    private var contentWidth = 0f

    // -------------------------------------------------------------------------
    // Dimension constants
    // -------------------------------------------------------------------------

    private val d = resources.displayMetrics.density

    var bandSpacingDp: Float = 50f
        set(value) {
            field = value.coerceAtLeast(36f)
            if (width > 0 && height > 0) {
                recalculateLayout(width, height)
                invalidate()
            }
        }

    private val thumbHalfWidthPx = 12f * d
    private val thumbHalfHeightPx = 24f * d
    private val trackStrokePx = 5f * d
    private val bezierStrokePx = 2.5f * d
    private val thumbRingStrokePx = 3f * d
    private val gripLineStrokePx = 1.5f * d
    private val gripLineHalfLengthFraction = 0.42f
    private val gripLineSpacingFraction = 0.22f
    private val sliderVerticalPaddingPx = thumbHalfHeightPx + 4f * d
    private val pressRingOutsetPx = 5f * d

    /**
     * Gap between the bottom of the track and the top of the label row.
     * Changing this moves the labels closer to or farther from the sliders
     * without touching the bottom edge of the view.
     */
    private val textGapPx = 30f * d

    /**
     * Uniform vertical padding applied to both the top of the slider track and the
     * bottom of the label row. Increase this to add breathing room above the sliders
     * and below the frequency/value text; decrease it to make the widget more compact.
     */
    var verticalPaddingDp: Float = 16f
        set(value) {
            field = value.coerceAtLeast(0f)
            if (width > 0 && height > 0) {
                recalculateLayout(width, height)
                invalidate()
            }
        }

    // -------------------------------------------------------------------------
    // Shadow / glow state
    // -------------------------------------------------------------------------

    private var shadowEffectEnabled = false

    // -------------------------------------------------------------------------
    // Colors
    // -------------------------------------------------------------------------

    @ColorInt
    private var trackColor = Color.DKGRAY

    @ColorInt
    private var accentColor = Color.WHITE

    @ColorInt
    private var thumbRingColor = Color.WHITE

    @ColorInt
    private var thumbInnerColor = Color.WHITE

    @ColorInt
    private var primaryTextColor = Color.WHITE

    @ColorInt
    private var secondaryTextColor = Color.GRAY

    @ColorInt
    private var centerLineColor = Color.GRAY

    @ColorInt
    private var bezierColor = Color.WHITE

    // -------------------------------------------------------------------------
    // Paints
    // -------------------------------------------------------------------------

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
    }
    private val bezierPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }

    /**
     * Filled gradient paint used to draw the translucent fade below the Bézier curve.
     */
    private val bezierFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    /** Unified pill-thumb drawable shared across all columns (including the preamp). */
    private val thumbPillDrawable = ThumbPillDrawable(ThumbPillDrawable.Orientation.VERTICAL).apply {
        ringStrokePx = thumbRingStrokePx
        gripLineStrokePx = this@FelicityEqualizer.gripLineStrokePx
        gripLineHalfLengthFraction = this@FelicityEqualizer.gripLineHalfLengthFraction
        gripLineSpacingFraction = this@FelicityEqualizer.gripLineSpacingFraction
    }

    private val trackProgressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
    }

    private val pressRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val centerLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
    }
    private val freqTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val valueTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }

    /**
     * Semi-transparent fill drawn behind the preamp column to visually distinguish it
     * from the 10 EQ-band columns.
     */
    private val preampBackgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    /**
     * Vertical separator line drawn between the preamp column and the first EQ-band column.
     */
    private val separatorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
    }

    private val bezierPath = Path()
    private val bezierFillPath = Path()
    private val bezierPtsX = FloatArray(BAND_COUNT)
    private val bezierPtsY = FloatArray(BAND_COUNT)
    private val bezierFillMatrix = Matrix()
    private var bezierGradient: LinearGradient? = null
    private val pressRingRect = RectF()

    /** Background arc track drawn behind each PEQ knob's progress arc. */
    private val knobArcTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    /** Filled arc showing how far a knob has been turned. */
    private val knobArcProgressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    /** Body fill of each PEQ knob circle. */
    private val knobBodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    /** Outer ring stroke on each PEQ knob. */
    private val knobRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    /** The small indicator dot inside each knob that shows its rotational position. */
    private val knobIndicatorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    /** Label text drawn below each knob (e.g., "Q" or "FREQ"). */
    private val knobLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
    }

    /**
     * Tinted background drawn behind each PEQ section so the gain slider and its
     * two knobs read as a single grouped unit.
     */
    private val peqSectionBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    /** "ADD BAND" button background. */
    private val addBandButtonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    /** Text drawn inside the "ADD BAND" button. */
    private val addBandTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
    }

    /** Background pill drawn above each knob to show its type ("Q" or "FREQ"). */
    private val knobTypeLabelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    /** Text inside the type label pill above each knob. */
    private val knobTypeLabelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
    }

    /** The × stroke drawn inside the delete button circle. */
    private val deleteBtnXPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    /**
     * Translucent background circle drawn behind the delete icon so the button
     * has a clear visual boundary and the icon doesn't float directly on the
     * section background.
     */
    private val deleteBtnBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    // -------------------------------------------------------------------------
    // Init
    // -------------------------------------------------------------------------

    init {
        clipChildren = false
        clipToPadding = false
        setWillNotDraw(false)
        peqContainerRecyclerView.adapter = peqAdapter
        addView(peqContainerRecyclerView)
        isClickable = true
        isFocusable = true
        if (!isInEditMode) {
            applyThemeColors()
        }
        applyPaintColors()
        setupTextPaints()
        if (!isInEditMode) {
            updateShadowEffect()
        }
    }

    // -------------------------------------------------------------------------
    // Theme application
    // -------------------------------------------------------------------------

    private fun applyThemeColors() {
        accentColor = ThemeManager.accent.primaryAccentColor
        trackColor = ThemeManager.theme.viewGroupTheme.highlightColor
        thumbRingColor = Color.WHITE
        thumbInnerColor = accentColor
        primaryTextColor = ThemeManager.theme.textViewTheme.primaryTextColor
        secondaryTextColor = ThemeManager.theme.textViewTheme.secondaryTextColor
        centerLineColor = ThemeManager.theme.viewGroupTheme.dividerColor
        bezierColor = accentColor
    }

    private fun applyPaintColors() {
        trackPaint.color = trackColor
        trackPaint.strokeWidth = trackStrokePx

        bezierPaint.color = bezierColor
        bezierPaint.strokeWidth = bezierStrokePx

        thumbPillDrawable.fillColor = thumbInnerColor
        thumbPillDrawable.ringColor = thumbRingColor

        trackProgressPaint.color = accentColor
        trackProgressPaint.strokeWidth = trackStrokePx

        pressRingPaint.color = accentColor
        pressRingPaint.strokeWidth = 1.5f * d

        centerLinePaint.color = centerLineColor
        centerLinePaint.strokeWidth = 1f * d
        centerLinePaint.alpha = 80

        freqTextPaint.color = secondaryTextColor
        freqTextPaint.textSize = 9.5f * d

        valueTextPaint.color = primaryTextColor
        valueTextPaint.textSize = 10.5f * d

        // Preamp background: accent color with low alpha
        preampBackgroundPaint.color = accentColor
        preampBackgroundPaint.alpha = 18

        separatorPaint.color = centerLineColor
        separatorPaint.strokeWidth = 1f * d
        separatorPaint.alpha = 90

        // PEQ knob paints
        knobArcTrackPaint.color = trackColor
        knobArcTrackPaint.strokeWidth = 3f * d
        knobArcProgressPaint.color = accentColor
        knobArcProgressPaint.strokeWidth = 3f * d
        knobBodyPaint.color = trackColor
        knobRingPaint.color = centerLineColor
        knobRingPaint.strokeWidth = 1.5f * d
        knobIndicatorPaint.color = accentColor
        knobLabelPaint.color = secondaryTextColor
        knobLabelPaint.textSize = 8.5f * d
        peqSectionBgPaint.color = accentColor
        peqSectionBgPaint.alpha = 12
        addBandButtonPaint.color = accentColor
        addBandButtonPaint.alpha = 30
        addBandTextPaint.color = accentColor
        addBandTextPaint.textSize = 10f * d
        knobTypeLabelBgPaint.color = accentColor
        knobTypeLabelBgPaint.alpha = 35
        knobTypeLabelTextPaint.color = accentColor
        knobTypeLabelTextPaint.textSize = 8f * d
        deleteBtnXPaint.color = Color.argb(200, 25, 25, 25)
        deleteBtnXPaint.strokeWidth = 1.8f * d
        deleteBtnBgPaint.color = Color.argb(60, 220, 60, 60)

        // Re-apply shadow layers so the glow color tracks accent/theme changes.
        applyShadowLayers()

        // Refresh already-inflated PEQ band accents and the add-band button background
        if (peqContainerRecyclerView.adapter != null) {
            peqAdapter.notifyDataSetChanged()
        }
    }

    private fun setupTextPaints() {
        if (!isInEditMode) {
            val tf = TypeFace.getBoldTypeFace(context)
            freqTextPaint.typeface = tf
            valueTextPaint.typeface = tf
            knobLabelPaint.typeface = tf
            addBandTextPaint.typeface = tf
            knobTypeLabelTextPaint.typeface = tf
        }
    }

    /**
     * Applies or removes GPU shadow layers on [bezierPaint] and [trackProgressPaint].
     */
    private fun applyShadowLayers() {
        val r = Color.red(bezierColor)
        val g = Color.green(bezierColor)
        val b = Color.blue(bezierColor)

        if (shadowEffectEnabled) {
            val glowColor = Color.argb(200, r, g, b)
            val progressGlowColor = Color.argb(160, r, g, b)

            bezierPaint.setShadowLayer(10f * d, 0f, 0f, glowColor)
            trackProgressPaint.setShadowLayer(8f * d, 0f, 0f, progressGlowColor)
        } else {
            bezierPaint.clearShadowLayer()
            trackProgressPaint.clearShadowLayer()
        }

        bezierGradient = LinearGradient(
                0f, 0f, 0f, 1f,
                Color.argb(52, r, g, b), Color.TRANSPARENT,
                Shader.TileMode.CLAMP
        )
        bezierFillPaint.shader = bezierGradient
    }

    /**
     * Reads the shadow-effect preference, updates the shadow layers on the relevant
     * paints, and ensures the view stays on the hardware-accelerated layer at all times.
     */
    private fun updateShadowEffect() {
        shadowEffectEnabled = AppearancePreferences.isShadowEffectOn()
        applyShadowLayers()
        setLayerType(LAYER_TYPE_HARDWARE, null)
        invalidate()
    }

    // -------------------------------------------------------------------------
    // Layout geometry
    // -------------------------------------------------------------------------

    override fun verifyDrawable(who: Drawable): Boolean {
        return super.verifyDrawable(who)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val peqLeft = (centeringOffset + columnWidth).toInt()
        val bgTop = (trackTop - sliderVerticalPaddingPx * 0.5f).toInt()
        val bgBottom = (bottom - top) - paddingBottom
        val peqRight = (right - left) - paddingEnd
        peqContainerRecyclerView.layout(peqLeft, bgTop, peqRight, bgBottom)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        recalculateLayout(w, h)
    }

    private fun recalculateLayout(w: Int, h: Int) {
        val availableWidth = w - paddingStart - paddingEnd
        columnWidth = bandSpacingDp * d
        contentWidth = columnWidth * TOTAL_COLUMNS

        val twoLineTextHeight = freqTextPaint.fontSpacing + valueTextPaint.fontSpacing
        val bottomPaddingPx = verticalPaddingDp * d
        textRegionTop = (h - paddingBottom).toFloat() - twoLineTextHeight - bottomPaddingPx

        trackTop = paddingTop + sliderVerticalPaddingPx
        trackBottom = textRegionTop - textGapPx
        trackLength = trackBottom - trackTop

        val effectiveContentWidth = if (mode == Mode.PARAMETRIC) availableWidth.toFloat() else contentWidth
        centeredMode = effectiveContentWidth <= availableWidth
        centeringOffset = paddingStart.toFloat() + if (centeredMode) (availableWidth - effectiveContentWidth) / 2f else 0f
        maxScroll = if (centeredMode) 0f else (effectiveContentWidth - availableWidth).coerceAtLeast(0f)

        if (mode == Mode.GRAPHIC) {
            scrollOffset = scrollOffset.coerceIn(0f, maxScroll)
        }
    }

    // -------------------------------------------------------------------------
    // Public gain API
    // -------------------------------------------------------------------------

    /**
     * Sets the gain for an EQ band.
     *
     * @param bandIndex 0-based EQ band index (0 = 31 Hz, 9 = 16 kHz).
     * @param gain      Gain in dB, clamped to the range -15..+15.
     * @param animate   Animate the thumb to the new position.
     * @param fromUser  True when the change was initiated by the user.
     */
    fun setBandGain(bandIndex: Int, gain: Float, animate: Boolean = false, fromUser: Boolean = false) {
        if (bandIndex !in 0 until BAND_COUNT) return
        val clamped = gain.coerceIn(MIN_DB, MAX_DB)
        gains[bandIndex] = clamped
        gainAnimators[bandIndex]?.cancel()
        if (animate) {
            val start = displayGains[bandIndex]
            gainAnimators[bandIndex] = ValueAnimator.ofFloat(start, clamped).apply {
                duration = 300L
                interpolator = DecelerateInterpolator()
                addUpdateListener { displayGains[bandIndex] = it.animatedValue as Float; invalidate() }
                start()
            }
        } else {
            displayGains[bandIndex] = clamped
            invalidate()
        }
        if (fromUser) bandChangedListener?.onBandChanged(bandIndex, clamped, true)
    }

    /** Returns the current gain for EQ [bandIndex] in dB. */
    fun getBandGain(bandIndex: Int): Float = if (bandIndex in 0 until BAND_COUNT) gains[bandIndex] else 0f

    /**
     * Sets the pre-amplifier gain.
     *
     * @param gain     Gain in dB, clamped to the range -15..+15.
     * @param animate  Animate the thumb to the new position.
     * @param fromUser True when the change was initiated by the user.
     */
    fun setPreampGain(gain: Float, animate: Boolean = false, fromUser: Boolean = false) {
        val clamped = gain.coerceIn(MIN_DB, MAX_DB)
        preampGain = clamped
        preampGainAnimator?.cancel()
        if (animate) {
            val start = preampDisplayGain
            preampGainAnimator = ValueAnimator.ofFloat(start, clamped).apply {
                duration = 300L
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    preampDisplayGain = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        } else {
            preampDisplayGain = clamped
            invalidate()
        }

        if (fromUser) {
            bandChangedListener?.onBandChanged(PREAMP_BAND_INDEX, clamped, true)
        }
    }

    /** Returns the current preamp gain in dB. */
    fun getPreampGain(): Float = preampGain

    /** Resets all EQ bands and the preamp to 0 dB. */
    fun resetAllBands(animate: Boolean = true) {
        for (i in 0 until BAND_COUNT) setBandGain(i, DEFAULT_DB, animate)
        setPreampGain(DEFAULT_DB, animate)
    }

    /** Sets all EQ band gains from an array (does not affect the preamp). */
    fun setAllGains(allGains: FloatArray, animate: Boolean = false) {
        for (i in 0 until BAND_COUNT) {
            setBandGain(i, if (i < allGains.size) allGains[i] else DEFAULT_DB, animate)
        }
    }

    /** Returns a snapshot of all parametric bands in their current state. */
    fun getPeqBands(): List<PeqBand> = peqBands.toList()

    // -------------------------------------------------------------------------
    // Drawing
    // -------------------------------------------------------------------------
    private fun gainToThumbY(gain: Float): Float {
        val fraction = (gain - MIN_DB) / (MAX_DB - MIN_DB)
        return trackBottom - fraction * trackLength
    }

    private fun thumbYToGain(y: Float): Float {
        if (trackLength <= 0f) return DEFAULT_DB
        return (MIN_DB + (trackBottom - y) / trackLength * (MAX_DB - MIN_DB)).coerceIn(MIN_DB, MAX_DB)
    }

    /** Returns the view-space X center of the given internal column (0 = preamp, 1–10 = EQ). */
    private fun columnCenterX(columnIndex: Int): Float {
        val base = centeringOffset + columnIndex * columnWidth + columnWidth / 2f
        return if (columnIndex == 0) base else base - scrollOffset
    }

    /** Returns the view-space X center of EQ [bandIndex] (0–9). */
    private fun bandCenterX(bandIndex: Int): Float = columnCenterX(bandIndex + 1)

    /** Returns the view-space X center of the preamp column. */
    private fun preampCenterX(): Float = columnCenterX(0)

    /**
     * Returns [PREAMP_BAND_INDEX] when [x] is over the preamp column, 0–9 for EQ bands,
     * or [NO_ACTIVE_BAND] when outside all columns.
     */
    private fun bandIndexAtX(x: Float): Int {
        val relX = x - centeringOffset
        if (relX < 0f) return NO_ACTIVE_BAND

        if (relX < columnWidth) {
            return PREAMP_BAND_INDEX
        }

        if (mode == Mode.PARAMETRIC) {
            val peqContentWidth = columnWidth + peqContainerRecyclerView.measuredWidth
            if (relX < peqContentWidth) return NO_ACTIVE_BAND // PEQ bands handle their own touches
            return NO_ACTIVE_BAND
        }

        val scrolledRelX = relX + scrollOffset
        if (scrolledRelX < contentWidth) {
            val col = (scrolledRelX / columnWidth).toInt()
            return if (col > 0) col - 1 else NO_ACTIVE_BAND
        }

        return NO_ACTIVE_BAND
    }

    fun setPeqBands(bands: List<PeqBand>) {
        if (isUserInteracting) return

        if (bands.size == peqBands.size) {
            for (i in bands.indices) {
                peqBands[i].gain = bands[i].gain
                peqBands[i].q = bands[i].q
                peqBands[i].frequencyHz = bands[i].frequencyHz
                peqBands[i].color = bands[i].color
                peqBands[i].type = bands[i].type
            }
            if (mode == Mode.PARAMETRIC) {
                peqAdapter.notifyItemRangeChanged(0, bands.size)
            }
            invalidate()
            return
        }

        val state = peqContainerRecyclerView.layoutManager?.onSaveInstanceState()
        peqBands.clear()
        peqBands.addAll(bands)
        peqAdapter.notifyDataSetChanged()
        peqContainerRecyclerView.layoutManager?.onRestoreInstanceState(state)

        if (mode == Mode.PARAMETRIC) {
            peqContainerRecyclerView.scheduleLayoutAnimation()
        }
        if (width > 0 && height > 0) recalculateLayout(width, height)
        invalidate()
    }

    @SuppressLint("UseKtx")
    fun addPeqBand(band: PeqBand = PeqBand()) {
        if (isUserInteracting) return
        peqBands.add(band)

        if (mode == Mode.PARAMETRIC) {
            val insertedIndex = peqBands.size - 1
            peqAdapter.notifyItemInserted(insertedIndex)
        }
    }

    // -------------------------------------------------------------------------
    // Drawing
    // -------------------------------------------------------------------------

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (trackLength <= 0f) return

        when (mode) {
            Mode.GRAPHIC -> drawGraphicMode(canvas)
            Mode.PARAMETRIC -> drawParametricMode(canvas)
        }
    }

    private fun drawGraphicMode(canvas: Canvas) {
        val visibleLeft = centeringOffset + columnWidth
        val visibleRight = width.toFloat() + columnWidth

        for (i in 0 until BAND_COUNT) {
            bezierPtsX[i] = bandCenterX(i)
            bezierPtsY[i] = gainToThumbY(displayGains[i])
        }

        drawPreampBackground(canvas)
        drawPreampSeparator(canvas)
        drawCenterLine(canvas)

        canvas.save()
        canvas.clipRect(visibleLeft, 0f, width.toFloat(), height.toFloat())

        drawBezierFill(canvas)
        drawBezierCurve(canvas)
        drawTracksAndThumbs(canvas, visibleLeft - columnWidth, visibleRight)
        drawLabels(canvas, visibleLeft - columnWidth, visibleRight)

        canvas.restore()

        drawPreampTrackAndThumb(canvas)
        drawPreampLabel(canvas)
    }

    /**
     * Draws the tinted highlight rectangle behind the preamp column so it reads as
     * a distinct region from the 10 EQ-band columns.
     */
    private fun drawPreampBackground(canvas: Canvas) {
        val left = centeringOffset + 3f * d
        val right = left + columnWidth - 6f * d
        val top = trackTop - sliderVerticalPaddingPx * 0.5f
        val bottom = (height - paddingBottom).toFloat()
        canvas.drawRoundRect(left, top, right, bottom, 10f * d, 10f * d, preampBackgroundPaint)
    }

    /**
     * Draws a hairline vertical separator between the preamp column and the first EQ column
     * to reinforce the visual boundary.
     */
    private fun drawPreampSeparator(canvas: Canvas) {
        val x = centeringOffset + columnWidth
        val top = trackTop - sliderVerticalPaddingPx * 0.5f
        val bottom = (height - paddingBottom).toFloat()
        canvas.drawLine(x, top, x, bottom, separatorPaint)
    }

    private fun drawCenterLine(canvas: Canvas) {
        val zeroY = gainToThumbY(0f)
        val lineLeft = centeringOffset
        val lineRight = lineLeft + contentWidth - scrollOffset
        canvas.drawLine(lineLeft, zeroY, lineRight, zeroY, centerLinePaint)
    }

    /**
     * Draws the track, thumb, progress segment, and grip lines for the preamp column.
     */
    private fun drawPreampTrackAndThumb(canvas: Canvas) {
        val cx = preampCenterX()
        val thumbY = gainToThumbY(preampDisplayGain)
        val zeroY = gainToThumbY(0f)
        drawColumnTrackAndThumb(canvas, cx, thumbY, zeroY, preampPressScale)
    }

    private fun drawTracksAndThumbs(canvas: Canvas, visibleLeft: Float, visibleRight: Float) {
        val zeroY = gainToThumbY(0f)
        for (i in 0 until BAND_COUNT) {
            val cx = bandCenterX(i)
            if (cx !in visibleLeft..visibleRight) continue
            drawColumnTrackAndThumb(canvas, cx, gainToThumbY(displayGains[i]), zeroY, pressScales[i])
        }
    }

    /**
     * Draws the track line, progress segment (with optional glow), and pill thumb for a
     * single column at [cx] with the thumb positioned at [thumbY].
     */
    private fun drawColumnTrackAndThumb(
            canvas: Canvas,
            cx: Float,
            thumbY: Float,
            zeroY: Float,
            scale: Float,
            @ColorInt bandColor: Int = accentColor
    ) {
        val originalTrackColor = trackProgressPaint.color
        val originalPressColor = pressRingPaint.color
        val originalThumbColor = thumbPillDrawable.fillColor

        trackProgressPaint.color = bandColor
        pressRingPaint.color = bandColor
        thumbPillDrawable.fillColor = bandColor

        canvas.drawLine(cx, trackTop, cx, trackBottom, trackPaint)

        val progressTop = minOf(zeroY, thumbY)
        val progressBottom = maxOf(zeroY, thumbY)
        if (progressBottom > progressTop) {
            canvas.drawLine(cx, progressTop, cx, progressBottom, trackProgressPaint)
        }

        val halfW = thumbHalfWidthPx * scale
        val halfH = thumbHalfHeightPx * scale

        if (scale > 1f) {
            val haloAlpha = ((scale - 1f) / 0.12f * 80f).toInt().coerceIn(0, 80)
            pressRingRect.set(
                    cx - halfW - pressRingOutsetPx,
                    thumbY - halfH - pressRingOutsetPx,
                    cx + halfW + pressRingOutsetPx,
                    thumbY + halfH + pressRingOutsetPx
            )
            pressRingPaint.alpha = haloAlpha
            canvas.drawRoundRect(
                    pressRingRect,
                    thumbHalfHeightPx + pressRingOutsetPx,
                    thumbHalfHeightPx + pressRingOutsetPx,
                    pressRingPaint
            )
        }

        thumbPillDrawable.setBoundsF(cx - halfW, thumbY - halfH, cx + halfW, thumbY + halfH)
        thumbPillDrawable.draw(canvas)

        trackProgressPaint.color = originalTrackColor
        pressRingPaint.color = originalPressColor
        thumbPillDrawable.fillColor = originalThumbColor
    }

    /**
     * Draws the Catmull-Rom spline connecting the 10 EQ-band thumbs (not the preamp).
     */
    private fun drawBezierCurve(canvas: Canvas) {
        bezierPath.reset()

        bezierPath.moveTo(bezierPtsX[0], bezierPtsY[0])
        for (i in 0 until BAND_COUNT - 1) {
            val p0x = if (i > 0) bezierPtsX[i - 1] else bezierPtsX[i]
            val p0y = if (i > 0) bezierPtsY[i - 1] else bezierPtsY[i]
            val p1x = bezierPtsX[i]
            val p1y = bezierPtsY[i]
            val p2x = bezierPtsX[i + 1]
            val p2y = bezierPtsY[i + 1]
            val p3x = if (i < BAND_COUNT - 2) bezierPtsX[i + 2] else bezierPtsX[i + 1]
            val p3y = if (i < BAND_COUNT - 2) bezierPtsY[i + 2] else bezierPtsY[i + 1]

            val cp1x = p1x + (p2x - p0x) / 6f
            val cp1y = p1y + (p2y - p0y) / 6f
            val cp2x = p2x - (p3x - p1x) / 6f
            val cp2y = p2y - (p3y - p1y) / 6f
            bezierPath.cubicTo(cp1x, cp1y, cp2x, cp2y, p2x, p2y)
        }

        canvas.drawPath(bezierPath, bezierPaint)
    }

    /**
     * Draws a translucent gradient fill below the Catmull-Rom spline to add visual depth.
     */
    private fun drawBezierFill(canvas: Canvas) {
        bezierFillPath.reset()

        bezierFillPath.moveTo(bezierPtsX[0], bezierPtsY[0])
        for (i in 0 until BAND_COUNT - 1) {
            val p0x = if (i > 0) bezierPtsX[i - 1] else bezierPtsX[i]
            val p0y = if (i > 0) bezierPtsY[i - 1] else bezierPtsY[i]
            val p1x = bezierPtsX[i]
            val p1y = bezierPtsY[i]
            val p2x = bezierPtsX[i + 1]
            val p2y = bezierPtsY[i + 1]
            val p3x = if (i < BAND_COUNT - 2) bezierPtsX[i + 2] else bezierPtsX[i + 1]
            val p3y = if (i < BAND_COUNT - 2) bezierPtsY[i + 2] else bezierPtsY[i + 1]

            val cp1x = p1x + (p2x - p0x) / 6f
            val cp1y = p1y + (p2y - p0y) / 6f
            val cp2x = p2x - (p3x - p1x) / 6f
            val cp2y = p2y - (p3y - p1y) / 6f
            bezierFillPath.cubicTo(cp1x, cp1y, cp2x, cp2y, p2x, p2y)
        }

        bezierFillPath.lineTo(bezierPtsX.last(), trackBottom)
        bezierFillPath.lineTo(bezierPtsX.first(), trackBottom)
        bezierFillPath.close()

        var topY = bezierPtsY[0]
        for (i in 1 until BAND_COUNT) {
            if (bezierPtsY[i] < topY) topY = bezierPtsY[i]
        }

        if (topY < trackBottom) {
            bezierFillMatrix.setScale(1f, trackBottom - topY)
            bezierFillMatrix.postTranslate(0f, topY)
            bezierGradient?.setLocalMatrix(bezierFillMatrix)
        }

        canvas.drawPath(bezierFillPath, bezierFillPaint)
    }

    /** Draws frequency and dB-value labels for the 10 EQ bands. */
    private fun drawLabels(canvas: Canvas, visibleLeft: Float, visibleRight: Float) {
        val freqY = textRegionTop + freqTextPaint.fontSpacing * 0.85f
        val valueY = freqY + freqTextPaint.fontSpacing
        for (i in 0 until BAND_COUNT) {
            val cx = bandCenterX(i)
            if (cx !in visibleLeft..visibleRight) continue
            canvas.drawText(FREQUENCY_LABELS[i], cx, freqY, freqTextPaint)
            val gain = displayGains[i]
            valueTextPaint.color = if (abs(gain) < 0.05f) secondaryTextColor else accentColor
            canvas.drawText(formatGain(gain), cx, valueY, valueTextPaint)
        }
    }

    /**
     * Draws the "PREAMP" label and current dB value below the preamp column.
     */
    private fun drawPreampLabel(canvas: Canvas) {
        val cx = preampCenterX()
        if (cx < -columnWidth || cx > width + columnWidth) return
        val freqY = textRegionTop + freqTextPaint.fontSpacing * 0.85f
        val valueY = freqY + freqTextPaint.fontSpacing

        val savedFreqColor = freqTextPaint.color
        freqTextPaint.color = accentColor
        canvas.drawText("PREAMP", cx, freqY, freqTextPaint)
        freqTextPaint.color = savedFreqColor

        valueTextPaint.color = if (abs(preampDisplayGain) < 0.05f) secondaryTextColor else accentColor
        canvas.drawText(formatGain(preampDisplayGain), cx, valueY, valueTextPaint)
    }

    // -------------------------------------------------------------------------
    // Parametric EQ drawing
    // -------------------------------------------------------------------------

    /**
     * Draws the parametric EQ preamp column on the left; PEQ band views are hosted
     * inside [peqContainerRecyclerView].
     */
    private fun drawParametricMode(canvas: Canvas) {
        drawPreampBackground(canvas)
        drawPreampSeparator(canvas)
        drawPreampTrackAndThumb(canvas)
        drawPreampLabel(canvas)
    }

    /** Returns a compact Q label string (e.g., "1.0" or "0.5"). */
    private fun formatQLabel(q: Float): String = "%.1f".format(q)

    /** Maps Q factor (0.1..12) to a normalized 0..1 value on a log scale. */
    private fun qToNormalized(q: Float): Float {
        val clamped = q.coerceIn(PEQ_Q_MIN, PEQ_Q_MAX)
        return (ln(clamped.toDouble()) - ln(PEQ_Q_MIN.toDouble())).toFloat() /
                (ln(PEQ_Q_MAX.toDouble()) - ln(PEQ_Q_MIN.toDouble())).toFloat()
    }

    /** Converts a normalized 0..1 value back to a Q factor on a log scale. */
    private fun normalizedToQ(norm: Float): Float {
        val logMin = ln(PEQ_Q_MIN.toDouble())
        val logMax = ln(PEQ_Q_MAX.toDouble())
        return exp(logMin + norm.coerceIn(0f, 1f) * (logMax - logMin)).toFloat()
    }

    /** Maps a frequency in Hz (20..20000) to a normalized 0..1 value on a log scale. */
    private fun freqToNormalized(hz: Float): Float {
        val clamped = hz.coerceIn(PEQ_FREQ_MIN_HZ, PEQ_FREQ_MAX_HZ)
        return (ln(clamped.toDouble()) - ln(PEQ_FREQ_MIN_HZ.toDouble())).toFloat() /
                (ln(PEQ_FREQ_MAX_HZ.toDouble()) - ln(PEQ_FREQ_MIN_HZ.toDouble())).toFloat()
    }

    /** Converts a normalized 0..1 value back to a frequency in Hz on a log scale. */
    private fun normalizedToFreq(norm: Float): Float {
        val logMin = ln(PEQ_FREQ_MIN_HZ.toDouble())
        val logMax = ln(PEQ_FREQ_MAX_HZ.toDouble())
        return exp(logMin + norm.coerceIn(0f, 1f) * (logMax - logMin)).toFloat()
    }

    /** Returns a short human-readable frequency string (e.g., "1.2 kHz", "250 Hz"). */
    private fun formatFreqLabel(hz: Float): String = when {
        hz >= 1000f -> "${"%.1f".format(hz / 1000f)} kHz"
        else -> "${hz.toInt()} Hz"
    }

    private fun formatGain(gain: Float): String = when {
        abs(gain) < 0.05f -> "0"
        gain > 0f -> "+${"%.1f".format(gain)}"
        else -> "%.1f".format(gain)
    }

    // -------------------------------------------------------------------------
    // Touch handling
    // -------------------------------------------------------------------------

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        // We no longer intercept touches for Parametric mode because RecyclerView handles its own scrolling natively.
        return false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!isTouchWithinContentBounds(event.x)) return false
                handleDown(event)
            }
            MotionEvent.ACTION_MOVE -> {
                handleMove(event)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                handleUp(event)
            }
        }
        performClick()
        return true
    }

    private fun isTouchWithinContentBounds(x: Float): Boolean {
        val contentLeft = centeringOffset
        val effectiveWidth = if (mode == Mode.PARAMETRIC) {
            columnWidth + peqContainerRecyclerView.measuredWidth
        } else {
            contentWidth - scrollOffset
        }
        val contentRight = contentLeft + effectiveWidth
        return x in contentLeft..contentRight
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun handleDown(event: MotionEvent) {
        touchStartX = event.x
        touchStartY = event.y
        scrollOffsetAtDown = scrollOffset
        isScrollGesture = false
        isBandGesture = false
        isLongPressTriggered = false

        if (scrollSpring.isRunning) scrollSpring.cancel()
        if (scrollFling.isRunning) scrollFling.cancel()

        velocityTracker?.recycle()
        velocityTracker = VelocityTracker.obtain()
        velocityTracker?.addMovement(event)

        val band = bandIndexAtX(event.x)
        if (band != NO_ACTIVE_BAND) {
            thumbYAtDown = gainToThumbY(
                    if (band == PREAMP_BAND_INDEX) preampDisplayGain else displayGains[band]
            )
            startBandPressAnimation(band, true)
            context.vibrateEffect(VibrationEffect.EFFECT_TICK, TAG)
            postDelayed(longPressRunnable, ViewConfiguration.getLongPressTimeout().toLong())
        }
        activeBandIndex = band
        parent?.requestDisallowInterceptTouchEvent(true)
    }

    private fun handleMove(event: MotionEvent) {
        velocityTracker?.addMovement(event)
        val dx = event.x - touchStartX
        val dy = event.y - touchStartY

        if (isLongPressTriggered) return

        if (!isScrollGesture && !isBandGesture) {
            val adx = abs(dx)
            val ady = abs(dy)
            if (adx > touchSlop || ady > touchSlop) {
                removeCallbacks(longPressRunnable)
                isBandGesture = activeBandIndex != NO_ACTIVE_BAND && ady > adx * 0.8f
                isScrollGesture = !isBandGesture && adx > ady * 0.8f
                if (isScrollGesture && activeBandIndex != NO_ACTIVE_BAND) {
                    startBandPressAnimation(activeBandIndex, false)
                }
            }
        }

        when {
            isBandGesture && activeBandIndex != NO_ACTIVE_BAND -> {
                if (isEnabled) {
                    val newGain = thumbYToGain(thumbYAtDown + (event.y - touchStartY)).coerceIn(MIN_DB, MAX_DB)
                    if (activeBandIndex == PREAMP_BAND_INDEX) {
                        val prev = preampGain
                        if (newGain != prev) {
                            if (prev.toInt() != newGain.toInt()) context.vibrateEffect(VibrationEffect.EFFECT_CLICK, TAG)
                            val hitLimit = (newGain == MIN_DB && prev > MIN_DB) || (newGain == MAX_DB && prev < MAX_DB)
                            if (hitLimit) context.vibrateEffect(VibrationEffect.EFFECT_HEAVY_CLICK, TAG)
                            preampGain = newGain
                            preampGainAnimator?.cancel()
                            preampDisplayGain = newGain
                            bandChangedListener?.onBandChanged(PREAMP_BAND_INDEX, newGain, true)
                            invalidate()
                        }
                    } else {
                        val band = activeBandIndex
                        val prev = gains[band]
                        if (newGain != prev) {
                            if (prev.toInt() != newGain.toInt()) context.vibrateEffect(VibrationEffect.EFFECT_CLICK, TAG)
                            val hitLimit = (newGain == MIN_DB && prev > MIN_DB) || (newGain == MAX_DB && prev < MAX_DB)
                            if (hitLimit) context.vibrateEffect(VibrationEffect.EFFECT_HEAVY_CLICK, TAG)
                            gains[band] = newGain
                            gainAnimators[band]?.cancel()
                            displayGains[band] = newGain
                            bandChangedListener?.onBandChanged(band, newGain, true)
                            invalidate()
                        }
                    }
                }
            }
            isScrollGesture -> {
                if (mode == Mode.PARAMETRIC || centeredMode) return
                scrollOffset = applyOverscrollResistance(scrollOffsetAtDown - dx)
                invalidate()
            }
        }
    }

    private fun handleUp(@Suppress("UNUSED_PARAMETER") event: MotionEvent) {
        removeCallbacks(longPressRunnable)
        if (activeBandIndex != NO_ACTIVE_BAND) startBandPressAnimation(activeBandIndex, false)

        if (mode == Mode.GRAPHIC && !centeredMode) {
            val isOutOfBounds = scrollOffset !in 0f..maxScroll
            var flung = false
            if (isScrollGesture && !isOutOfBounds) {
                velocityTracker?.computeCurrentVelocity(1000)
                val flingVelocity = -(velocityTracker?.xVelocity ?: 0f)
                if (abs(flingVelocity) > 50f) {
                    if (scrollFling.isRunning) scrollFling.cancel()
                    scrollFling.setMinValue(-maxOverscrollPx)
                    scrollFling.setMaxValue(maxScroll + maxOverscrollPx)
                    scrollFling.setStartVelocity(flingVelocity)
                    scrollFling.setStartValue(scrollOffset)
                    scrollFling.start()
                    flung = true
                }
            }
            if (!flung) {
                velocityTracker?.computeCurrentVelocity(1000)
                val springVelocity = if (isScrollGesture) -(velocityTracker?.xVelocity ?: 0f) else 0f
                snapScrollToBounds(springVelocity)
            }
        }

        velocityTracker?.recycle()
        velocityTracker = null
        activeBandIndex = NO_ACTIVE_BAND
        isScrollGesture = false
        isBandGesture = false
        parent?.requestDisallowInterceptTouchEvent(false)
    }

    // -------------------------------------------------------------------------
    // Overscroll
    // -------------------------------------------------------------------------

    private fun applyOverscrollResistance(rawTarget: Float): Float = when {
        rawTarget < 0f -> {
            val r = -rawTarget
            -(maxOverscrollPx * (1f - exp(-r / OVERSCROLL_DECAY_FACTOR)))
        }
        rawTarget > maxScroll -> {
            val r = rawTarget - maxScroll
            maxScroll + maxOverscrollPx * (1f - exp(-r / OVERSCROLL_DECAY_FACTOR))
        }
        else -> rawTarget
    }

    private fun snapScrollToBounds(velocity: Float = 0f) {
        val target = scrollOffset.coerceIn(0f, maxScroll)
        if (scrollOffset == target) return
        if (scrollSpring.isRunning) scrollSpring.cancel()
        scrollSpring.setStartValue(scrollOffset)
        scrollSpring.setStartVelocity(velocity)
        scrollSpring.animateToFinalPosition(target)
    }

    // -------------------------------------------------------------------------
    // Press-scale animations
    // -------------------------------------------------------------------------

    private fun startBandPressAnimation(bandIndex: Int, pressed: Boolean) {
        when (bandIndex) {
            PREAMP_BAND_INDEX -> startPreampPressAnimation(pressed)
            in 0 until BAND_COUNT -> startPressAnimation(bandIndex, pressed)
        }
    }

    private fun startPressAnimation(bandIndex: Int, pressed: Boolean) {
        val target = if (pressed) 1.10f else 1f
        pressScaleAnimators[bandIndex]?.cancel()
        val start = pressScales[bandIndex]
        pressScaleAnimators[bandIndex] = ValueAnimator.ofFloat(start, target).apply {
            duration = if (pressed) 140L else 200L
            interpolator = DecelerateInterpolator()
            addUpdateListener { pressScales[bandIndex] = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    private fun startPreampPressAnimation(pressed: Boolean) {
        val target = if (pressed) 1.10f else 1f
        preampPressScaleAnimator?.cancel()
        val start = preampPressScale
        preampPressScaleAnimator = ValueAnimator.ofFloat(start, target).apply {
            duration = if (pressed) 140L else 200L
            interpolator = DecelerateInterpolator()
            addUpdateListener { preampPressScale = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    // -------------------------------------------------------------------------
    // ThemeChangedListener
    // -------------------------------------------------------------------------

    override fun onThemeChanged(theme: Theme, animate: Boolean) {
        super.onThemeChanged(theme, animate)
        applyThemeColors()
        applyPaintColors()
        updateShadowEffect()
    }

    override fun onAccentChanged(accent: Accent) {
        super.onAccentChanged(accent)
        accentColor = accent.primaryAccentColor
        thumbInnerColor = accentColor
        bezierColor = accentColor
        applyPaintColors()
        updateShadowEffect()
    }

    // -------------------------------------------------------------------------
    // SharedPreferences
    // -------------------------------------------------------------------------

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        when (key) {
            AppearancePreferences.APP_FONT -> {
                setupTextPaints()
                invalidate()
            }
            AppearancePreferences.SHADOW_EFFECT -> updateShadowEffect()
        }
    }

    // -------------------------------------------------------------------------
    // Lifecycle
    // -------------------------------------------------------------------------

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!isInEditMode) {
            registerSharedPreferenceChangeListener()
            ThemeManager.addListener(this)
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(longPressRunnable)
        if (!isInEditMode) {
            unregisterSharedPreferenceChangeListener()
            ThemeManager.removeListener(this)
        }
        scrollSpring.cancel()
        scrollFling.cancel()
        velocityTracker?.recycle()
        velocityTracker = null
        gainAnimators.forEach { it?.cancel() }
        pressScaleAnimators.forEach { it?.cancel() }
        preampGainAnimator?.cancel()
        preampPressScaleAnimator?.cancel()
    }

    // -------------------------------------------------------------------------
    // Measurement
    // -------------------------------------------------------------------------

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val resolvedWidth = resolveSize(suggestedMinimumWidth, widthMeasureSpec)
        val resolvedHeight = resolveSize(
                (paddingTop + paddingBottom + 240f * d).toInt(),
                heightMeasureSpec
        )

        setMeasuredDimension(resolvedWidth, resolvedHeight)

        if (mode == Mode.PARAMETRIC) {
            val bgTop = (paddingTop + sliderVerticalPaddingPx - sliderVerticalPaddingPx * 0.5f).toInt()
            val bgBottom = resolvedHeight - paddingBottom
            val hSpec = MeasureSpec.makeMeasureSpec(bgBottom - bgTop, MeasureSpec.EXACTLY)
            val availableW = resolvedWidth - paddingStart - paddingEnd - columnWidth
            val wSpec = MeasureSpec.makeMeasureSpec(availableW.toInt().coerceAtLeast(0), MeasureSpec.EXACTLY)
            peqContainerRecyclerView.measure(wSpec, hSpec)
        }

        if (resolvedWidth > 0 && resolvedHeight > 0) recalculateLayout(resolvedWidth, resolvedHeight)
    }
}
