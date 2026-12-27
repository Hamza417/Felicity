package app.simple.felicity.decorations.lrc.view;

import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.TypedArray;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.VibrationEffect;
import android.text.Layout;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.StaticLayout;
import android.text.TextDirectionHeuristics;
import android.text.TextPaint;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import android.widget.OverScroller;

import java.util.HashMap;
import java.util.List;

import androidx.annotation.ColorInt;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.dynamicanimation.animation.DynamicAnimation;
import androidx.dynamicanimation.animation.FlingAnimation;
import androidx.dynamicanimation.animation.FloatPropertyCompat;
import androidx.dynamicanimation.animation.SpringAnimation;
import androidx.dynamicanimation.animation.SpringForce;
import app.simple.felicity.decoration.R;
import app.simple.felicity.decorations.lrc.model.LrcData;
import app.simple.felicity.decorations.lrc.model.LrcEntry;
import app.simple.felicity.decorations.lrc.model.WordEntry;
import app.simple.felicity.decorations.lrc.parser.TxtParser;
import app.simple.felicity.decorations.ripple.FelicityRippleDrawable;
import app.simple.felicity.decorations.typeface.TypeFace;
import app.simple.felicity.decorations.utils.VibrateUtils;
import app.simple.felicity.preferences.AccessibilityPreferences;
import app.simple.felicity.preferences.AppearancePreferences;
import app.simple.felicity.shared.constants.AppConstants;
import app.simple.felicity.theme.interfaces.ThemeChangedListener;
import app.simple.felicity.theme.managers.ThemeManager;
import app.simple.felicity.theme.models.Accent;
import app.simple.felicity.theme.models.Theme;

/**
 * Modern LRC lyrics view with center prominence and smooth scrolling
 */
public class FelicityLrcView extends View implements ThemeChangedListener {
    
    private static final String TAG = "FelicityLrcView";
    
    // Default values
    private static final float DEFAULT_TEXT_SIZE = 22f; // sp
    private static final float DEFAULT_LINE_SPACING = 22f; // dp
    public static final float DEFAULT_FADE_LENGTH = 140f; // dp - length of vertical fade
    private static final float DEFAULT_SCROLL_MULTIPLIER = 1f; // Accelerated scroll multiplier
    private static final float DEFAULT_OVERSCROLL_DISTANCE = 250f; // dp - maximum overscroll distance
    private static final float OVERSCROLL_DAMPING = 0.25f; // Rubber band damping factor (0-1)
    private static final float FLING_FRICTION = 1.5f; // Friction for fling animation
    private static final float ARMED_ICON_SCALE = 1.12f;
    // How quickly the highlighted line cross-fades its accent color in and out (ms).
    private static final long HIGHLIGHT_FADE_IN_MS = 350;
    private static final long HIGHLIGHT_FADE_OUT_MS = 250;
    // Lower stiffness = more relaxed, unhurried auto-scroll animation.
    private static final float SCROLL_SPRING_STIFFNESS = 80f;
    private static final float MAX_BLUR_RADIUS = 15f; // Maximum blur radius at edges (in pixels)
    private static final int DEFAULT_NORMAL_COLOR = Color.GRAY;
    private static final int DEFAULT_CURRENT_COLOR = Color.WHITE;
    private static final String DEFAULT_EMPTY_TEXT = "No lyrics";
    private static final long AUTO_SCROLL_DELAY = 3000; // 3 seconds after manual scroll
    private static final float CURTAIN_INITIAL_BLUR = 30f; // Starting blur radius for curtain effect
    private static final float CURTAIN_INITIAL_SCALE = 1.2f; // Starting scale for curtain effect
    private static final long CURTAIN_STAGGER_MS = 40; // Delay between each line (ms)
    private static final long CURTAIN_DURATION_MS = 450; // Duration of each line's animation
    /**
     * Duration used for the plain fade-in animation that runs on subsequent lyric loads
     * (i.e., after the first curtain has already played). We keep this short so the new
     * song's lyrics appear quickly without a jarring swap.
     */
    private static final long FADE_IN_DURATION_MS = 300;
    /**
     * Extra overscroll room (in pixels, derived from dp) that the fling animation is allowed
     * to enter before the spring pulls everything back. This prevents the abrupt hard-stop
     * that happens when a fling hits the min/max boundary.
     */
    private static final float FLING_OVERSCROLL_DP = 100f;
    /**
     * Spring stiffness used specifically for snapping back from an overscroll position.
     * Higher than the auto-scroll stiffness so the rubber-band feel is snappy but not jarring.
     */
    private static final float OVERSCROLL_SPRING_STIFFNESS = 400f;
    
    /**
     * threshold of 5 seconds to avoid glitches during short instrumental breaks,
     * it defines when the box should just fade out.
     */
    private static final int INSTRUMENTAL_GAP_THRESHOLD = 5000;
    
    /**
     * How much the highlight box should fade when encountering the instrumental breaks.
     */
    private static final float INSTRUMENTAL_FADE_FACTOR = 0.3f;
    
    // Data
    private LrcData lrcData;
    private int currentLineIndex = -1;
    
    /**
     * Index of the word currently being sung within the active word-sync line.
     * Stays at -1 when the line has no word-sync data or nothing has started yet.
     */
    private int currentWordIndex = -1;
    // Cache for wrapped text layouts — one pass, one cache, no drama.
    private final HashMap <Integer, LrcLineLayout> normalLayoutCache = new HashMap <>();
    private TextPaint romPaint;
    
    // Animated color fractions for smooth highlight cross-fade.
    // highlightFraction goes 0→1 when a line becomes active (fade in accent color).
    // dehighlightFraction goes 1→0 when the previously active line moves off (fade back to normal).
    private float highlightFraction = 0f;
    private float dehighlightFraction = 0f;
    private android.animation.ValueAnimator highlightAnimator;
    private android.animation.ValueAnimator dehighlightAnimator;
    
    // Curtain reveal animation: per-line blur radius (X -> 0), scale (1.2 -> 1), alpha (0 -> 1)
    private final java.util.HashMap <Integer, Float> curtainBlur = new java.util.HashMap <>();
    private final java.util.HashMap <Integer, Float> curtainScale = new java.util.HashMap <>();
    private final java.util.HashMap <Integer, Float> curtainAlpha = new java.util.HashMap <>();
    private final java.util.ArrayList <android.animation.Animator> curtainAnimators = new java.util.ArrayList <>();
    
    // Paint objects
    private TextPaint normalPaint;
    private TextPaint currentPaint;
    private TextPaint adlibPaint;
    
    private static int applyAlpha(int color, float factor) {
        int alpha = Math.round(Color.alpha(color) * factor);
        return Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color));
    }
    
    private Paint fadePaint;
    // Cache for blur mask filters to avoid constant recreation
    private final HashMap <Float, BlurMaskFilter> blurMaskFilters = new HashMap <>();
    // Styling properties
    private float normalTextSize;
    private float lineSpacing;
    private int normalTextColor;
    private int currentTextColor;
    private Alignment textAlignment = Alignment.LEFT;
    // 0.0f = LEFT, 0.5f = CENTER, 1.0f = RIGHT – animated on alignment changes
    private float alignmentFraction = 0f;
    private android.animation.ValueAnimator alignmentAnimator;
    private String emptyText;
    private float fadeLength;
    private boolean enableFade = true;
    private int previousLineIndex = -1;
    // Scrolling
    private OverScroller scroller;
    private GestureDetector gestureDetector;
    private float scrollY = 0f;
    private float targetScrollY = 0f;
    private boolean isUserScrolling = false;
    private boolean isAutoScrollEnabled = true;
    private boolean isAlbumArtBackground = false;
    private boolean isTapSeek = true; // Flag to prevent auto-scroll after tap seek
    private float scrollMultiplier;
    private float maxOverscrollDistance;
    private SpringAnimation scrollSpringAnimation; // For auto-scroll
    private FlingAnimation flingAnimation;
    private boolean isInOverscroll = false;
    
    // Blur/fade interaction state
    // 0f = fully blurred (default), 1f = fully unblurred (finger down)
    private float blurInterpolation = 0f;
    
    /**
     * When true the view will yield touch control to its parent (e.g. BottomSheetBehavior) once
     * the user has scrolled past the bottom of the lyrics so the sheet can be dragged to dismiss.
     * Set to false (default) in a Fragment where there is no dismissible parent.
     */
    private boolean parentDismissEnabled = false;
    
    // Pull-to-search overscroll state
    private boolean isOverscrollingTop = false;
    private float topOverscrollProgress = 0f;
    private boolean searchTriggered = false;
    private Paint circlePaint;
    private Paint searchIndicatorTextPaint;
    private final RectF searchArcRect = new RectF();
    
    private boolean isDismissingTopOverscroll = false;
    private float lastActiveProgress = 0f;
    private float lastActiveGap = 0f;
    private float dismissStartProgress = 0f;
    private float dismissStartGap = 0f;
    private float dismissProgress = 0f;
    
    private boolean isCircleFull = false;
    private float iconScale = 1f;
    private final FloatPropertyCompat <FelicityLrcView> ICON_SCALE = new FloatPropertyCompat <>("iconScale") {
        @Override
        public float getValue(FelicityLrcView view) {
            return view.iconScale;
        }
        
        @Override
        public void setValue(FelicityLrcView view, float value) {
            view.iconScale = value;
            view.invalidate();
        }
    };
    private SpringAnimation iconBounceSpring;
    
    public interface OnOverscrollTopSearchListener {
        void onOverscrollTopSearch();
    }
    
    private OnOverscrollTopSearchListener onOverscrollTopSearchListener;
    
    public void setOnOverscrollTopSearchListener(OnOverscrollTopSearchListener listener) {
        this.onOverscrollTopSearchListener = listener;
    }
    
    /**
     * Total song duration in milliseconds, used for proportional scrolling in static (TXT) mode.
     * Set via {@link #setDuration(long)}.
     */
    private long durationMs = 0L;
    
    // Auto scroll resume
    private final Runnable autoScrollRunnable = () -> {
        isUserScrolling = false;
        if (isAutoScrollEnabled && currentLineIndex >= 0) {
            scrollToLine(currentLineIndex);
        }
    };
    // Callbacks
    private OnLrcClickListener onLrcClickListener;
    
    // Ripple effect
    private FelicityRippleDrawable rippleDrawable;
    private int tappedLineIndex = -1;
    private float rippleX = 0f;
    private float rippleY = 0f;
    
    // Word box highlight state
    private final android.graphics.RectF currentBoxBounds = new android.graphics.RectF();
    private final android.graphics.RectF targetBoxBounds = new android.graphics.RectF();
    private final FloatPropertyCompat <FelicityLrcView> BOX_LEFT = new FloatPropertyCompat <>("boxLeft") {
        @Override
        public float getValue(FelicityLrcView view) {
            return view.currentBoxBounds.left;
        }
        
        @Override
        public void setValue(FelicityLrcView view, float value) {
            view.currentBoxBounds.left = value;
            view.invalidate();
        }
    };
    private final FloatPropertyCompat <FelicityLrcView> BOX_RIGHT = new FloatPropertyCompat <>("boxRight") {
        @Override
        public float getValue(FelicityLrcView view) {
            return view.currentBoxBounds.right;
        }
        
        @Override
        public void setValue(FelicityLrcView view, float value) {
            view.currentBoxBounds.right = value;
            view.invalidate();
        }
    };
    private final FloatPropertyCompat <FelicityLrcView> BOX_TOP = new FloatPropertyCompat <>("boxTop") {
        @Override
        public float getValue(FelicityLrcView view) {
            return view.currentBoxBounds.top;
        }
        
        @Override
        public void setValue(FelicityLrcView view, float value) {
            view.currentBoxBounds.top = value;
            view.invalidate();
        }
    };
    private final FloatPropertyCompat <FelicityLrcView> BOX_BOTTOM = new FloatPropertyCompat <>("boxBottom") {
        @Override
        public float getValue(FelicityLrcView view) {
            return view.currentBoxBounds.bottom;
        }
        
        @Override
        public void setValue(FelicityLrcView view, float value) {
            view.currentBoxBounds.bottom = value;
            view.invalidate();
        }
    };
    private float boxAlpha = 0f;
    private float targetBoxAlpha = 0f;
    private android.animation.ValueAnimator boxAlphaAnimator;
    private SpringAnimation boxLeftSpring;
    private SpringAnimation boxRightSpring;
    private SpringAnimation boxTopSpring;
    private SpringAnimation boxBottomSpring;
    private Paint boxPaint;
    private Paint boxFillPaint;
    private int boxTargetWordIndex = -1;
    private int boxTargetLineIndex = -1;
    
    public FelicityLrcView(Context context) {
        this(context, null);
    }
    
    public FelicityLrcView(Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }
    
    public FelicityLrcView(Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init(context, attrs);
    }
    
    /**
     * Maps an {@link Alignment} to its canonical fraction (LEFT=0, CENTER=0.5, RIGHT=1).
     */
    private static float alignmentFractionFor(Alignment alignment) {
        return switch (alignment) {
            case LEFT ->
                    0f;
            case CENTER ->
                    0.5f;
            case RIGHT ->
                    1f;
        };
    }
    
    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);
        
        if (lrcData == null || lrcData.isEmpty()) {
            drawEmptyText(canvas);
            return;
        }
        
        drawLyrics(canvas);
        drawTopOverscrollSearchIndicator(canvas);
    }
    
    private void drawTopOverscrollSearchIndicator(@NonNull Canvas canvas) {
        float gap = -scrollY;
        float displayProgress;
        
        if (isOverscrollingTop) {
            isDismissingTopOverscroll = false;
            if (topOverscrollProgress <= 0f || gap <= 0f) {
                lastActiveProgress = 0f;
                lastActiveGap = 0f;
                resetIconBounce();
                return;
            }
            
            lastActiveProgress = topOverscrollProgress;
            lastActiveGap = gap;
            displayProgress = topOverscrollProgress;
        } else {
            if (!isDismissingTopOverscroll || gap <= 0.5f || dismissStartGap <= 0f) {
                finishTopOverscrollDismiss();
                return;
            }
            
            float ratio = Math.max(0f, Math.min(1f, gap / dismissStartGap));
            dismissProgress = Math.min(dismissProgress, dismissStartProgress * ratio);
            if (dismissProgress <= 0.005f) {
                finishTopOverscrollDismiss();
                return;
            }
            
            displayProgress = dismissProgress;
        }
        
        float density = getResources().getDisplayMetrics().density;
        int alpha = Math.max(0, Math.min(255, (int) (displayProgress * 255)));

        if (searchIndicatorTextPaint == null) {
            searchIndicatorTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            searchIndicatorTextPaint.setColor(ThemeManager.INSTANCE.getAccent().getSecondaryAccentColor());
            searchIndicatorTextPaint.setTextSize(14f * density);
            searchIndicatorTextPaint.setTextAlign(Paint.Align.LEFT);
            searchIndicatorTextPaint.setTypeface(android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD));
        }

        String text = getContext().getString(R.string.search_continuous);
        if (searchIndicatorTextPaint != null) {
            searchIndicatorTextPaint.setTypeface(app.simple.felicity.decorations.typeface.TypeFace.INSTANCE.getRegularTypeFace(getContext()));
        }

        float textWidth = searchIndicatorTextPaint != null ? searchIndicatorTextPaint.measureText(text) : 0f;
        float textGap = 8f * density;
        int iconSize = (int) (24 * density);

        float totalWidth = iconSize + textGap + textWidth;
        float startX = (getWidth() - totalWidth) / 2f;

        int top = (int) (getPaddingTop() + (gap - iconSize) / 2f);
        float cx = startX + iconSize / 2f;
        float cy = top + iconSize / 2f;

        if (circlePaint == null) {
            circlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            circlePaint.setStyle(Paint.Style.STROKE);
            circlePaint.setStrokeWidth(2.5f * density);
            circlePaint.setColor(ThemeManager.INSTANCE.getAccent().getSecondaryAccentColor());
            circlePaint.setStrokeCap(Paint.Cap.ROUND);
        }

        if (circlePaint != null) {
            circlePaint.setAlpha(alpha);

            canvas.save();
            canvas.scale(iconScale, iconScale, cx, cy);

            float radius = 7f * density;
            float offsetX = -2f * density;
            float offsetY = -2f * density;
            float glassCx = cx + offsetX;
            float glassCy = cy + offsetY;

            float circleProgress = Math.max(0f, Math.min(1f, displayProgress / 0.75f));
            searchArcRect.set(glassCx - radius, glassCy - radius, glassCx + radius, glassCy + radius);
            canvas.drawArc(searchArcRect, 45f, circleProgress * 360f, false, circlePaint);

            float handleProgress = Math.max(0f, Math.min(1f, (displayProgress - 0.75f) / 0.25f));
            if (handleProgress > 0f) {
                float startXLine = glassCx + radius * 0.7071f;
                float startYLine = glassCy + radius * 0.7071f;

                float handleLength = 8f * density;
                float endX = startXLine + handleLength * handleProgress * 0.7071f;
                float endY = startYLine + handleLength * handleProgress * 0.7071f;

                canvas.drawLine(startXLine, startYLine, endX, endY, circlePaint);
            }

            canvas.restore();
        }

        if (searchIndicatorTextPaint != null) {
            searchIndicatorTextPaint.setAlpha(alpha);

            float textProgress = Math.max(0f, Math.min(1f, (displayProgress - 0.75f) / 0.25f));
            if (textProgress > 0f) {
                searchIndicatorTextPaint.setAlpha((int) (textProgress * 255));

                float textX = startX + iconSize + textGap;
                float textY = cy - (searchIndicatorTextPaint.descent() + searchIndicatorTextPaint.ascent()) / 2f;

                canvas.drawText(text, textX, textY, searchIndicatorTextPaint);
            }
        }
    }
    
    private float getTopOverscrollThreshold() {
        float maxThresholdDp = AppConstants.MAX_OVERSCROLL_THRESHOLD_DP * getResources().getDisplayMetrics().density;
        // Use 40% of the view's height as a baseline, but cap it so it doesn't get too large on tall screens
        float threshold = Math.min(getHeight() * AppConstants.MAX_SCREEN_HEIGHT_TRIGGER_THRESHOLD, maxThresholdDp);
        if (maxOverscrollDistance > 0f) {
            return Math.min(threshold, maxOverscrollDistance * 0.85f);
        }
        return threshold;
    }
    
    private void updateTopOverscrollState() {
        if (scrollY < 0f && onOverscrollTopSearchListener != null) {
            float gap = -scrollY;
            float threshold = getTopOverscrollThreshold();
            isOverscrollingTop = true;
            isDismissingTopOverscroll = false;
            topOverscrollProgress = threshold > 0f
                    ? Math.clamp(gap / threshold, 0f, 1f)
                    : 0f;
            lastActiveProgress = topOverscrollProgress;
            lastActiveGap = gap;
            
            boolean isFull = topOverscrollProgress >= 1f;
            updateIconBounceState(isFull);
            if (isFull && !searchTriggered) {
                searchTriggered = true;
                VibrateUtils.INSTANCE.vibrateEffect(getContext(), VibrationEffect.EFFECT_TICK, TAG);
            } else if (!isFull && searchTriggered) {
                searchTriggered = false;
                VibrateUtils.INSTANCE.vibrateEffect(getContext(), VibrationEffect.EFFECT_TICK, TAG);
            }
        } else {
            if (isOverscrollingTop) {
                isOverscrollingTop = false;
                topOverscrollProgress = 0f;
                if (searchTriggered) {
                    searchTriggered = false;
                    VibrateUtils.INSTANCE.vibrateEffect(getContext(), VibrationEffect.EFFECT_TICK, TAG);
                }
                finishTopOverscrollDismiss();
            }
        }
    }
    
    private void updateIconBounceState(boolean isFull) {
        if (isFull == isCircleFull) {
            return;
        }
        isCircleFull = isFull;
        
        if (!isInEditMode() && AccessibilityPreferences.INSTANCE.isAnimationReduced()) {
            if (iconBounceSpring != null) {
                iconBounceSpring.cancel();
            }
            iconScale = isFull ? ARMED_ICON_SCALE : 1f;
            invalidate();
            return;
        }
        
        if (iconBounceSpring == null) {
            return;
        }
        
        if (isFull) {
            iconBounceSpring.cancel();
            iconBounceSpring.setStartVelocity(4f);
            iconBounceSpring.animateToFinalPosition(ARMED_ICON_SCALE);
        } else {
            iconBounceSpring.animateToFinalPosition(1f);
        }
    }
    
    private void finishTopOverscrollDismiss() {
        isDismissingTopOverscroll = false;
        lastActiveProgress = 0f;
        lastActiveGap = 0f;
        dismissStartProgress = 0f;
        dismissStartGap = 0f;
        dismissProgress = 0f;
        resetIconBounce();
    }
    
    private void resetIconBounce() {
        if (!isCircleFull && iconScale == 1f && (iconBounceSpring == null || !iconBounceSpring.isRunning())) {
            return;
        }
        isCircleFull = false;
        if (iconBounceSpring != null) {
            iconBounceSpring.cancel();
        }
        iconScale = 1f;
    }
    
    private void init(Context context, @Nullable AttributeSet attrs) {
        iconBounceSpring = new SpringAnimation(this, ICON_SCALE, 1f);
        iconBounceSpring.setMinimumVisibleChange(DynamicAnimation.MIN_VISIBLE_CHANGE_SCALE);
        iconBounceSpring.getSpring().setStiffness(500f);
        iconBounceSpring.getSpring().setDampingRatio(0.35f);
        
        // Initialize default values
        normalTextSize = sp2px(context, DEFAULT_TEXT_SIZE);
        lineSpacing = dp2px(context, DEFAULT_LINE_SPACING);
        fadeLength = dp2px(context, DEFAULT_FADE_LENGTH);
        scrollMultiplier = DEFAULT_SCROLL_MULTIPLIER;
        maxOverscrollDistance = dp2px(context, DEFAULT_OVERSCROLL_DISTANCE);
        normalTextColor = DEFAULT_NORMAL_COLOR;
        currentTextColor = DEFAULT_CURRENT_COLOR;
        emptyText = DEFAULT_EMPTY_TEXT;
        alignmentFraction = alignmentFractionFor(textAlignment);
        
        // Read attributes if provided
        if (attrs != null) {
            TypedArray a = context.obtainStyledAttributes(attrs, R.styleable.FelicityLrcView);
            try {
                normalTextSize = a.getDimension(R.styleable.FelicityLrcView_lrcTextSize, normalTextSize);
                normalTextColor = a.getColor(R.styleable.FelicityLrcView_lrcNormalTextColor, normalTextColor);
                currentTextColor = a.getColor(R.styleable.FelicityLrcView_lrcCurrentTextColor, currentTextColor);
            } finally {
                a.recycle();
            }
        }
        
        // Initialize paints
        // All lyrics lines use the bold typeface — no fake bold tricks needed anywhere.
        // The highlight is purely a color change, so every line looks consistent and sits
        // at exactly the same vertical position regardless of whether it's active or not.
        normalPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        normalPaint.setTextSize(normalTextSize);
        normalPaint.setColor(normalTextColor);
        if (!isInEditMode()) {
            normalPaint.setTypeface(TypeFace.INSTANCE.getBlackTypeFace(context));
        }
        
        currentPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        currentPaint.setTextSize(normalTextSize);
        currentPaint.setColor(currentTextColor);
        if (!isInEditMode()) {
            currentPaint.setTypeface(TypeFace.INSTANCE.getBlackTypeFace(context));
        }
        
        romPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        romPaint.setTextSize(normalTextSize * 0.75f);
        romPaint.setColor(applyAlpha(normalTextColor, 0.7f));
        if (!isInEditMode()) {
            romPaint.setTypeface(TypeFace.INSTANCE.getBlackTypeFace(context));
        }
        
        adlibPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        adlibPaint.setTextSize(normalTextSize * 0.70f);
        adlibPaint.setColor(applyAlpha(normalTextColor, 0.5f));
        if (!isInEditMode()) {
            adlibPaint.setTypeface(TypeFace.INSTANCE.getBlackTypeFace(context));
        }
        
        boxPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        boxPaint.setStyle(Paint.Style.STROKE);
        boxPaint.setStrokeWidth(dp2px(context, 1.5f));
        boxPaint.setStrokeJoin(Paint.Join.ROUND);
        boxPaint.setStrokeCap(Paint.Cap.ROUND);
        
        boxFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        boxFillPaint.setStyle(Paint.Style.FILL);
        
        // Initialize fade paint for vertical gradient effect
        fadePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        fadePaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_OUT));
        
        updateTextAlignment();
        
        // Initialize scroller
        scroller = new OverScroller(context, new DecelerateInterpolator());
        
        // Initialize gesture detector
        gestureDetector = new GestureDetector(context, new GestureListener());
        
        // Initialize ripple drawable
        if (!isInEditMode()) {
            rippleDrawable = new FelicityRippleDrawable(ThemeManager.INSTANCE.getAccent().getPrimaryAccentColor());
            rippleDrawable.setCornerRadius(AppearancePreferences.INSTANCE.getCornerRadius());
            rippleDrawable.setCallback(this);
        }
        
        if (!isInEditMode()) {
            updateColorsFromTheme(ThemeManager.INSTANCE.getTheme());
            updateColorsFromAccent(ThemeManager.INSTANCE.getAccent());
        }
    }
    
    @Override
    protected void onSizeChanged(int w, int h, int oldWidth, int oldHeight) {
        super.onSizeChanged(w, h, oldWidth, oldHeight);
        if (w != oldWidth || h != oldHeight) {
            normalLayoutCache.clear();
        }
    }
    
    private void drawEmptyText(Canvas canvas) {
        normalPaint.setTextAlign(Paint.Align.CENTER);
        float x = getWidth() / 2f;
        float y = getHeight() / 2f - ((normalPaint.descent() + normalPaint.ascent()) / 2);
        canvas.drawText(emptyText, x, y, normalPaint);
        normalPaint.setTextAlign(Paint.Align.LEFT);
    }
    
    /**
     * Draw vertical fade gradient at top and bottom
     */
    private void drawVerticalFade(Canvas canvas) {
        int width = getWidth();
        int height = getHeight();
        
        // Scale the opaque end of the gradient by (1 - blurInterpolation).
        // When blurInterpolation = 0 (idle) the gradient is fully opaque (0xFF) → normal fade.
        // When blurInterpolation = 1 (finger down) the gradient is transparent (0x00) → no fade.
        int alpha = Math.round(0xFF * (1f - blurInterpolation));
        int opaqueBlack = (alpha << 24);
        
        // Top fade gradient
        LinearGradient topGradient = new LinearGradient(
                0, 0,
                0, fadeLength,
                opaqueBlack, 0x00000000,
                Shader.TileMode.CLAMP
        );
        fadePaint.setShader(topGradient);
        canvas.drawRect(-width, 0, width * 2f, fadeLength, fadePaint);
        
        // Bottom fade gradient
        LinearGradient bottomGradient = new LinearGradient(
                0, height - fadeLength,
                0, height,
                0x00000000, opaqueBlack,
                Shader.TileMode.CLAMP
        );
        fadePaint.setShader(bottomGradient);
        canvas.drawRect(-width, height - fadeLength, width * 2f, height, fadePaint);
    }
    
    /**
     * Calculate blur amount based on Y position
     * Returns blur radius (0 = no blur, MAX_BLUR_RADIUS = maximum blur)
     * Blur is proportional to fade effect
     */
    private float calculateBlurAmount(float y, int viewHeight) {
        float blurAmount = 0f;
        
        // Top edge blur (within fadeLength from top)
        if (y < fadeLength) {
            float fadeProgress = y / fadeLength;
            blurAmount = (1f - fadeProgress) * MAX_BLUR_RADIUS;
        }
        // Bottom edge blur (within fadeLength from bottom)
        else if (y > viewHeight - fadeLength) {
            float distanceFromBottom = viewHeight - y;
            float fadeProgress = distanceFromBottom / fadeLength;
            blurAmount = (1f - fadeProgress) * MAX_BLUR_RADIUS;
        }
        
        // Scale down towards zero as the user's finger is down (blurInterpolation → 1)
        blurAmount *= (1f - blurInterpolation);
        
        return blurAmount;
    }
    
    /**
     * Calculate cumulative Y offset for a given line.
     * Since all lines share the same text size, we just look up the cached layout height
     * (which is stable once measured) and sum them up — no per-frame recalculation needed.
     */
    private float getLineOffset(int lineIndex) {
        float offset = 0f;
        
        for (int i = 0; i < lineIndex; i++) {
            LrcLineLayout layout = normalLayoutCache.get(i);
            float height = (layout != null) ? layout.totalHeight : normalTextSize;
            offset += height + lineSpacing;
        }
        
        // Add half height of the target line so the view centers on that line.
        LrcLineLayout targetLayout = normalLayoutCache.get(lineIndex);
        float targetHeight = (targetLayout != null) ? targetLayout.totalHeight : normalTextSize;
        offset += targetHeight / 2f;
        
        return offset;
    }
    
    private void drawLyrics(Canvas canvas) {
        float centerY = getHeight() / 2f;
        float offsetY = centerY - scrollY;
        
        int entryCount = lrcData.size();
        
        // Use hardware layer for fade effect
        int layerId = -1;
        if (enableFade) {
            // Expand layer bounds to not clip overflowing content horizontally
            layerId = canvas.saveLayer(-getWidth(), 0, getWidth() * 2f, getHeight(), null);
        }
        
        // Save canvas state and apply clipping to respect padding
        canvas.save();
        // canvas.clipRect(
        //         getPaddingLeft(),
        //         0,
        //         getWidth() - getPaddingRight(),
        //         getHeight());
        
        for (int i = 0; i < entryCount; i++) {
            LrcEntry entry = lrcData.getEntries().get(i);
            String text = entry.getText();
            
            LrcLineLayout lrcLayout = getOrCreateLayout(entry, normalPaint, i);
            
            // Calculate Y position for this line AFTER ensuring the layout is cached
            float y = offsetY + getLineOffset(i);
            
            // Skip lines that are completely off-screen (accounting for multi-line height)
            float lineHeight = lrcLayout.totalHeight;
            if (y < -lineHeight || y > getHeight() + lineHeight) {
                continue;
            }
            
            // Calculate and apply blur based on distance from center (proportional to fade)
            // Also blend in any curtain-reveal blur for this line
            Float cBlur = curtainBlur.get(i);
            if (enableFade) {
                float blurAmount = calculateBlurAmount(y, getHeight());
                if (cBlur != null) {
                    blurAmount = Math.max(blurAmount, cBlur);
                }
                if (blurAmount > 0.5f) {
                    float roundedBlur = Math.round(blurAmount * 2f) / 2f;
                    BlurMaskFilter blurFilter = blurMaskFilters.get(roundedBlur);
                    if (blurFilter == null) {
                        blurFilter = new BlurMaskFilter(roundedBlur, BlurMaskFilter.Blur.NORMAL);
                        blurMaskFilters.put(roundedBlur, blurFilter);
                    }
                    normalPaint.setMaskFilter(blurFilter);
                    if (romPaint != null) {
                        romPaint.setMaskFilter(blurFilter);
                    }
                    if (adlibPaint != null) {
                        adlibPaint.setMaskFilter(blurFilter);
                    }
                } else {
                    normalPaint.setMaskFilter(null);
                    if (romPaint != null) {
                        romPaint.setMaskFilter(null);
                    }
                    if (adlibPaint != null) {
                        adlibPaint.setMaskFilter(null);
                    }
                }
            } else {
                if (cBlur != null && cBlur > 0.5f) {
                    float roundedBlur = Math.round(cBlur * 2f) / 2f;
                    BlurMaskFilter blurFilter = blurMaskFilters.get(roundedBlur);
                    if (blurFilter == null) {
                        blurFilter = new BlurMaskFilter(roundedBlur, BlurMaskFilter.Blur.NORMAL);
                        blurMaskFilters.put(roundedBlur, blurFilter);
                    }
                    normalPaint.setMaskFilter(blurFilter);
                    if (romPaint != null) {
                        romPaint.setMaskFilter(blurFilter);
                    }
                    if (adlibPaint != null) {
                        adlibPaint.setMaskFilter(blurFilter);
                    }
                } else {
                    normalPaint.setMaskFilter(null);
                    if (romPaint != null) {
                        romPaint.setMaskFilter(null);
                    }
                    if (adlibPaint != null) {
                        adlibPaint.setMaskFilter(null);
                    }
                }
            }
            
            // Draw ripple effect for tapped line (behind the text)
            if (i == tappedLineIndex && rippleDrawable != null) {
                float yOffset = y - (lineHeight / 2f);
                int paddingLeft = getPaddingLeft();
                int paddingRight = getPaddingRight();
                int availableWidth = Math.max(0, getWidth() - paddingLeft - paddingRight);
                
                rippleDrawable.setBounds(
                        paddingLeft,
                        (int) yOffset,
                        paddingLeft + availableWidth,
                        (int) (yOffset + lineHeight));
                rippleDrawable.draw(canvas);
            }
            
            // Draw the wrapped text using StaticLayout
            canvas.save();
            
            float yOffset = y - (lineHeight / 2f);
            canvas.translate(0, yOffset);
            
            // Apply curtain reveal scale (centered on the line's mid-point)
            Float cScale = curtainScale.get(i);
            if (cScale != null && Math.abs(cScale - 1f) > 0.001f) {
                float halfW = lrcLayout.mainLayout.getWidth() / 2f;
                float halfH = lineHeight / 2f;
                canvas.scale(cScale, cScale, halfW, halfH);
            }
            
            // Decide whether this line is the current highlight or the one that just stepped down.
            // Only the color changes here — typeface is the same bold weight for every line,
            // so nothing shifts vertically as the highlight moves through the lyrics.
            boolean isCurrentHighlight = !isStaticMode()
                    && i == currentLineIndex
                    && text != null && !text.trim().isEmpty();
            boolean isPreviousHighlight = !isStaticMode()
                    && i == previousLineIndex
                    && text != null && !text.trim().isEmpty()
                    && dehighlightFraction > 0f;
            
            int savedColor = normalPaint.getColor();
            int savedRomColor = romPaint.getColor();
            int savedAdlibColor = adlibPaint.getColor();
            
            if (isCurrentHighlight) {
                // Blend from normal gray toward accent color as highlightFraction rises (0→1).
                normalPaint.setColor(blendColors(normalTextColor, currentTextColor, highlightFraction));
                romPaint.setColor(blendColors(applyAlpha(normalTextColor, 0.7f), applyAlpha(currentTextColor, 0.7f), highlightFraction));
                adlibPaint.setColor(blendColors(applyAlpha(normalTextColor, 0.5f), applyAlpha(currentTextColor, 0.5f), highlightFraction));
            } else if (isPreviousHighlight) {
                // Blend back from accent color to normal gray as dehighlightFraction falls (1→0).
                normalPaint.setColor(blendColors(normalTextColor, currentTextColor, dehighlightFraction));
                romPaint.setColor(blendColors(applyAlpha(normalTextColor, 0.7f), applyAlpha(currentTextColor, 0.7f), dehighlightFraction));
                adlibPaint.setColor(blendColors(applyAlpha(normalTextColor, 0.5f), applyAlpha(currentTextColor, 0.5f), dehighlightFraction));
            }
            
            // Apply curtain reveal alpha (0 -> 1 spawn-in effect)
            Float cAlpha = curtainAlpha.get(i);
            int savedAlpha = normalPaint.getAlpha();
            int savedRomAlpha = romPaint.getAlpha();
            int savedAdlibAlpha = adlibPaint.getAlpha();
            
            if (cAlpha != null) {
                normalPaint.setAlpha(Math.round(savedAlpha * cAlpha));
                romPaint.setAlpha(Math.round(savedRomAlpha * cAlpha));
                adlibPaint.setAlpha(Math.round(savedAdlibAlpha * cAlpha));
            }
            
            float currentY = 0f;
            
            canvas.save();
            canvas.translate(calculateXPositionForLayout(lrcLayout.mainLayout, normalPaint, i), currentY);
            lrcLayout.mainLayout.draw(canvas);
            canvas.restore();
            
            currentY += lrcLayout.mainLayout.getHeight();
            
            if (lrcLayout.romLayout != null) {
                currentY += dp2px(getContext(), 8f);
                canvas.save();
                canvas.translate(calculateXPositionForLayout(lrcLayout.romLayout, romPaint, i), currentY);
                lrcLayout.romLayout.draw(canvas);
                canvas.restore();
                currentY += lrcLayout.romLayout.getHeight();
            }
            
            if (lrcLayout.adlibLayout != null) {
                currentY += dp2px(getContext(), 6f);
                canvas.save();
                canvas.translate(calculateXPositionForLayout(lrcLayout.adlibLayout, adlibPaint, i), currentY);
                lrcLayout.adlibLayout.draw(canvas);
                canvas.restore();
            }
            
            // Restore paint state so nothing leaks between lines
            if (cAlpha != null) {
                normalPaint.setAlpha(savedAlpha);
                romPaint.setAlpha(savedRomAlpha);
                adlibPaint.setAlpha(savedAdlibAlpha);
            }
            if (isCurrentHighlight || isPreviousHighlight) {
                normalPaint.setColor(savedColor);
                romPaint.setColor(savedRomColor);
                adlibPaint.setColor(savedAdlibColor);
            }
            
            canvas.restore();
        }
        
        // Clear mask filter so the paint is clean for the next draw pass
        normalPaint.setMaskFilter(null);
        if (romPaint != null) {
            romPaint.setMaskFilter(null);
        }
        if (adlibPaint != null) {
            adlibPaint.setMaskFilter(null);
        }
        
        // Draw the moving word box
        if (!isStaticMode() && boxAlpha > 0f && boxPaint != null) {
            canvas.save();
            canvas.translate(0, offsetY);
            
            int boxColor = currentTextColor;
            float corner = dp2px(getContext(), 8f);
            
            if (boxFillPaint != null) {
                boxFillPaint.setColor(boxColor);
                if (isAlbumArtBackground) {
                    boxFillPaint.setAlpha(Math.round(255 * boxAlpha * 0.35f)); // 35% alpha of the box fill
                } else {
                    boxFillPaint.setAlpha(Math.round(255 * boxAlpha * 0.15f)); // 15% alpha of the box fill
                }
                canvas.drawRoundRect(currentBoxBounds, corner, corner, boxFillPaint);
            }
            
            boxPaint.setColor(boxColor);
            boxPaint.setAlpha(Math.round(255 * boxAlpha));
            canvas.drawRoundRect(currentBoxBounds, corner, corner, boxPaint);
            
            canvas.restore();
        }
        
        // Restore canvas state
        canvas.restore();
        
        // Apply vertical fade effect
        if (enableFade && fadeLength > 0) {
            drawVerticalFade(canvas);
            canvas.restoreToCount(layerId);
        }
    }
    
    /**
     * Linearly blend two ARGB colors by a fraction (0 = fully "from", 1 = fully "to").
     * This is the same math that Android's ArgbEvaluator uses, just inlined here so we
     * don't need to allocate an object every frame.
     */
    private static int blendColors(int from, int to, float fraction) {
        float inv = 1f - fraction;
        int a = Math.round(Color.alpha(from) * inv + Color.alpha(to) * fraction);
        int r = Math.round(Color.red(from) * inv + Color.red(to) * fraction);
        int g = Math.round(Color.green(from) * inv + Color.green(to) * fraction);
        int b = Math.round(Color.blue(from) * inv + Color.blue(to) * fraction);
        return Color.argb(a, r, g, b);
    }
    
    /**
     * Kick off the color-transition animations when the highlighted line changes.
     * The new active line fades in to accent color; the old one fades back to normal.
     */
    private void startHighlightTransition() {
        // Fade the new line in from normal → accent
        if (highlightAnimator != null && highlightAnimator.isRunning()) {
            highlightAnimator.cancel();
        }
        highlightFraction = 0f;
        highlightAnimator = android.animation.ValueAnimator.ofFloat(0f, 1f);
        highlightAnimator.setDuration(HIGHLIGHT_FADE_IN_MS);
        highlightAnimator.setInterpolator(new DecelerateInterpolator());
        highlightAnimator.addUpdateListener(a -> {
            highlightFraction = (float) a.getAnimatedValue();
            invalidate();
        });
        highlightAnimator.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                highlightFraction = 1f;
                invalidate();
            }
        });
        highlightAnimator.start();
        
        // Fade the old line out from accent → normal (only if there was a previous line)
        if (dehighlightAnimator != null && dehighlightAnimator.isRunning()) {
            dehighlightAnimator.cancel();
        }
        dehighlightFraction = 1f;
        dehighlightAnimator = android.animation.ValueAnimator.ofFloat(1f, 0f);
        dehighlightAnimator.setDuration(HIGHLIGHT_FADE_OUT_MS);
        dehighlightAnimator.setInterpolator(new DecelerateInterpolator());
        dehighlightAnimator.addUpdateListener(a -> {
            dehighlightFraction = (float) a.getAnimatedValue();
            invalidate();
        });
        dehighlightAnimator.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                dehighlightFraction = 0f;
                invalidate();
            }
        });
        dehighlightAnimator.start();
    }
    
    /**
     * Get or create a StaticLayout for wrapped text
     * Uses cached layouts at fixed sizes to avoid constant recreation
     */
    @SuppressWarnings ("unused")
    private LrcLineLayout getOrCreateLayout(LrcEntry entry, TextPaint paint, int lineIndex) {
        LrcLineLayout cachedLayout = normalLayoutCache.get(lineIndex);
        if (cachedLayout != null) {
            return cachedLayout;
        }
        
        CharSequence mainText;
        if (!isStaticMode() && entry.hasWordSync()) {
            mainText = buildWordSyncSpannable(entry, lineIndex);
        } else {
            mainText = entry.getText().replaceAll("<\\d{1,2}:\\d{2}\\.\\d{2,3}>", "");
        }
        
        StaticLayout mainLayout = createSingleStaticLayout(mainText, normalPaint);
        float totalHeight = mainLayout.getHeight();
        
        StaticLayout romLayout = null;
        if (entry.getRomanization() != null && !entry.getRomanization().trim().isEmpty()) {
            String cleanRom = entry.getRomanization().replaceAll("<\\d{1,2}:\\d{2}\\.\\d{2,3}>", "");
            romLayout = createSingleStaticLayout(cleanRom, romPaint);
            totalHeight += dp2px(getContext(), 8f) + romLayout.getHeight();
        }
        
        StaticLayout adlibLayout = null;
        if (entry.getAdlib() != null && !entry.getAdlib().trim().isEmpty()) {
            String cleanAdlib = entry.getAdlib().replaceAll("<\\d{1,2}:\\d{2}\\.\\d{2,3}>", "");
            adlibLayout = createSingleStaticLayout(cleanAdlib, adlibPaint);
            totalHeight += dp2px(getContext(), 6f) + adlibLayout.getHeight();
        }
        
        LrcLineLayout layout = new LrcLineLayout(mainLayout, romLayout, adlibLayout, totalHeight);
        normalLayoutCache.put(lineIndex, layout);
        
        return layout;
    }
    
    private StaticLayout createSingleStaticLayout(CharSequence text, TextPaint paint) {
        int paddingLeft = getPaddingLeft();
        int paddingRight = getPaddingRight();
        int availableWidth = Math.max(0, getWidth() - paddingLeft - paddingRight);
        
        Layout.Alignment multiLineAlignment = switch (textAlignment) {
            case RIGHT ->
                    Layout.Alignment.ALIGN_OPPOSITE;
            case CENTER ->
                    Layout.Alignment.ALIGN_CENTER;
            default ->
                    Layout.Alignment.ALIGN_NORMAL;
        };
        
        float textWidth = paint.measureText(text, 0, text.length());
        boolean needsWrapping = textWidth > availableWidth;
        
        if (!needsWrapping) {
            return StaticLayout.Builder.obtain(text, 0, text.length(), paint, availableWidth)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setLineSpacing(0f, 1f)
                    .setIncludePad(false)
                    .setMaxLines(1)
                    .build();
        } else {
            return StaticLayout.Builder.obtain(text, 0, text.length(), paint, availableWidth)
                    .setAlignment(multiLineAlignment)
                    .setLineSpacing(0f, 1f)
                    .setIncludePad(false)
                    .build();
        }
    }
    
    private void updateLineBoxTarget(int lineIndex) {
        if (lrcData == null || lineIndex < 0 || lineIndex >= lrcData.size()) {
            return;
        }
        
        if (this.boxTargetWordIndex == -1 && this.boxTargetLineIndex == lineIndex) {
            return;
        }
        this.boxTargetWordIndex = -1;
        this.boxTargetLineIndex = lineIndex;
        
        LrcEntry entry = lrcData.getEntries().get(lineIndex);
        LrcLineLayout lrcLayout = getOrCreateLayout(entry, normalPaint, lineIndex);
        StaticLayout layout = lrcLayout.mainLayout;
        
        float left = Float.MAX_VALUE;
        float right = Float.MIN_VALUE;
        
        for (int i = 0; i < layout.getLineCount(); i++) {
            left = Math.min(left, layout.getLineLeft(i));
            right = Math.max(right, layout.getLineRight(i));
        }
        
        float top = 0f;
        float bottom = layout.getHeight();
        
        float actualLeft = Math.min(left, right);
        float actualRight = Math.max(left, right);
        
        float layoutX = calculateXPositionForLayout(layout, normalPaint, lineIndex);
        float layoutY = getLineOffset(lineIndex) - (lrcLayout.totalHeight / 2f);
        
        actualLeft += layoutX;
        actualRight += layoutX;
        top += layoutY;
        bottom += layoutY;
        
        float paddingX = dp2px(getContext(), 8f);
        float paddingY = dp2px(getContext(), 4f);
        
        targetBoxBounds.set(actualLeft - paddingX, top - paddingY, actualRight + paddingX, bottom + paddingY);
        
        initBoxSprings();
        
        if (boxAlpha == 0f) {
            // Box is invisible, so jump to new position instead of animating from nowhere
            currentBoxBounds.set(targetBoxBounds);
            // Sync springs to target to avoid them animating from 0
            boxLeftSpring.getSpring().setFinalPosition(targetBoxBounds.left);
            boxRightSpring.getSpring().setFinalPosition(targetBoxBounds.right);
            boxTopSpring.getSpring().setFinalPosition(targetBoxBounds.top);
            boxBottomSpring.getSpring().setFinalPosition(targetBoxBounds.bottom);
            boxLeftSpring.cancel();
            boxRightSpring.cancel();
            boxTopSpring.cancel();
            boxBottomSpring.cancel();
        } else {
            // Box is visible, smoothly animate to new bounds
            boxLeftSpring.animateToFinalPosition(targetBoxBounds.left);
            boxRightSpring.animateToFinalPosition(targetBoxBounds.right);
            boxTopSpring.animateToFinalPosition(targetBoxBounds.top);
            boxBottomSpring.animateToFinalPosition(targetBoxBounds.bottom);
        }
    }
    
    /**
     * Calculate X position for StaticLayout based on alignment, with full RTL support.
     *
     * <p>Multi-line layouts have their alignment baked in by StaticLayout and are always
     * placed at {@code paddingLeft}.</p>
     *
     * <p>For single-line layouts the canvas is translated so that:</p>
     * <ul>
     *   <li><b>LTR text</b> – {@code ALIGN_NORMAL} draws text starting at x=0 in the layout.
     *       Canvas is shifted right by {@code fraction * slack}:<br>
     *       LEFT → {@code paddingLeft}, CENTER → {@code paddingLeft + slack/2},
     *       RIGHT → {@code paddingLeft + slack}</li>
     *   <li><b>RTL text</b> – {@code ALIGN_NORMAL} draws text starting at x={@code slack} in
     *       the layout (natural right-side origin). The same fraction is instead subtracted so
     *       that the net rendered position is correct:<br>
     *       LEFT → natural right edge ({@code paddingLeft}),
     *       CENTER → centered ({@code paddingLeft - slack/2}),
     *       RIGHT → left edge ({@code paddingLeft - slack})</li>
     * </ul>
     *
     * <p>{@link #alignmentFraction} (0=LEFT, 0.5=CENTER, 1=RIGHT) is animated on alignment
     * changes so the text slides smoothly between positions.</p>
     */
    @SuppressWarnings ("unused")
    private float calculateXPositionForLayout(StaticLayout layout, TextPaint paint, int lineIndex) {
        int paddingLeft = getPaddingLeft();
        int paddingRight = getPaddingRight();
        int availableWidth = Math.max(0, getWidth() - paddingLeft - paddingRight);
        
        // Multi-line layouts have their alignment baked in by StaticLayout (ALIGN_NORMAL /
        // ALIGN_CENTER / ALIGN_OPPOSITE), so they are always placed at paddingLeft.
        if (layout.getLineCount() > 1) {
            return paddingLeft;
        }
        
        String text = layout.getText().toString();
        float textWidth = Math.min(paint.measureText(text), availableWidth);
        // Amount of free horizontal space beside the text within the available width.
        float slack = availableWidth - textWidth;
        float fraction = alignmentFraction;
        
        // Detect the paragraph direction of this individual line.
        // FIRSTSTRONG_LTR returns true for RTL when the first strongly directional character
        // (e.g. an Arabic letter) is right-to-left.
        boolean isRtl = TextDirectionHeuristics.FIRSTSTRONG_LTR.isRtl(text, 0, text.length());
        
        if (isRtl) {
            // For RTL text, ALIGN_NORMAL places the text at x = slack within the layout
            // (its natural right-side origin). The canvas translation is inverted so that:
            //   fraction=0.0 (LEFT)   → canvas at paddingLeft         → text renders at paddingLeft + slack (right edge)
            //   fraction=0.5 (CENTER) → canvas at paddingLeft - slack/2 → text renders at paddingLeft + slack/2 (centered)
            //   fraction=1.0 (RIGHT)  → canvas at paddingLeft - slack    → text renders at paddingLeft (left edge)
            return paddingLeft - fraction * slack;
        }
        
        // For LTR text, ALIGN_NORMAL places text at x=0. Canvas is shifted right by fraction * slack:
        //   fraction=0.0 (LEFT)   → paddingLeft
        //   fraction=0.5 (CENTER) → paddingLeft + slack/2
        //   fraction=1.0 (RIGHT)  → paddingLeft + slack
        return paddingLeft + fraction * slack;
    }
    
    /**
     * Returns {@code true} when the loaded lyrics data was parsed from a plain-text file
     * (no timestamps).  In this mode the view acts as a scrollable text display rather than
     * a time-synced karaoke view – no line is highlighted and {@link #updateTime} is a no-op.
     */
    public boolean isStaticMode() {
        if (lrcData == null || lrcData.isEmpty()) {
            return false;
        }
        //noinspection SequencedCollectionMethodCanBeUsed
        return lrcData.getEntries().get(0).getTimeInMillis() == TxtParser.NO_TIMESTAMP;
    }
    
    private void initBoxSprings() {
        if (boxLeftSpring == null) {
            boxLeftSpring = new SpringAnimation(this, BOX_LEFT, 0f);
            boxLeftSpring.getSpring().setStiffness(SpringForce.STIFFNESS_LOW);
            boxLeftSpring.getSpring().setDampingRatio(SpringForce.DAMPING_RATIO_NO_BOUNCY);
            
            boxRightSpring = new SpringAnimation(this, BOX_RIGHT, 0f);
            boxRightSpring.getSpring().setStiffness(SpringForce.STIFFNESS_LOW);
            boxRightSpring.getSpring().setDampingRatio(SpringForce.DAMPING_RATIO_NO_BOUNCY);
            
            boxTopSpring = new SpringAnimation(this, BOX_TOP, 0f);
            boxTopSpring.getSpring().setStiffness(SpringForce.STIFFNESS_LOW);
            boxTopSpring.getSpring().setDampingRatio(SpringForce.DAMPING_RATIO_NO_BOUNCY);
            
            boxBottomSpring = new SpringAnimation(this, BOX_BOTTOM, 0f);
            boxBottomSpring.getSpring().setStiffness(SpringForce.STIFFNESS_LOW);
            boxBottomSpring.getSpring().setDampingRatio(SpringForce.DAMPING_RATIO_NO_BOUNCY);
        }
    }
    
    private void setBoxAlphaTarget(float target) {
        if (targetBoxAlpha == target) {
            return;
        }
        targetBoxAlpha = target;
        if (boxAlphaAnimator != null) {
            boxAlphaAnimator.cancel();
        }
        boxAlphaAnimator = android.animation.ValueAnimator.ofFloat(boxAlpha, target);
        boxAlphaAnimator.setDuration(150);
        boxAlphaAnimator.addUpdateListener(a -> {
            boxAlpha = (float) a.getAnimatedValue();
            invalidate();
        });
        boxAlphaAnimator.start();
    }
    
    private void updateWordBoxTarget(int wordIndex, int lineIndex) {
        if (wordIndex < 0 || lrcData == null || lineIndex < 0 || lineIndex >= lrcData.size()) {
            return;
        }
        
        if (this.boxTargetWordIndex == wordIndex && this.boxTargetLineIndex == lineIndex) {
            return;
        }
        this.boxTargetWordIndex = wordIndex;
        this.boxTargetLineIndex = lineIndex;
        
        LrcEntry entry = lrcData.getEntries().get(lineIndex);
        if (wordIndex >= entry.getWords().size()) {
            return;
        }
        
        LrcLineLayout lrcLayout = getOrCreateLayout(entry, normalPaint, lineIndex);
        StaticLayout layout = lrcLayout.mainLayout;
        WordEntry word = entry.getWords().get(wordIndex);
        
        int charStart = 0;
        for (int i = 0; i < wordIndex; i++) {
            charStart += entry.getWords().get(i).getText().length();
        }
        int charEnd = charStart + word.getText().trim().length();
        if (charEnd <= charStart) {
            charEnd = charStart + word.getText().length(); // fallback for empty or space-only words
        }
        
        float left = layout.getPrimaryHorizontal(charStart);
        float right = layout.getPrimaryHorizontal(charEnd);
        
        int lineStart = layout.getLineForOffset(charStart);
        float top = layout.getLineTop(lineStart);
        float bottom = layout.getLineBottom(lineStart);
        
        float actualLeft = Math.min(left, right);
        float actualRight = Math.max(left, right);
        
        float layoutX = calculateXPositionForLayout(layout, normalPaint, lineIndex);
        float layoutY = getLineOffset(lineIndex) - (lrcLayout.totalHeight / 2f);
        
        actualLeft += layoutX;
        actualRight += layoutX;
        top += layoutY;
        bottom += layoutY;
        
        float paddingX = dp2px(getContext(), 8f);
        float paddingY = dp2px(getContext(), 4f);
        
        targetBoxBounds.set(actualLeft - paddingX, top - paddingY, actualRight + paddingX, bottom + paddingY);
        
        initBoxSprings();
        
        if (boxAlpha == 0f) {
            // Box is invisible, so jump to new position instead of animating from nowhere
            currentBoxBounds.set(targetBoxBounds);
            // Sync springs to target to avoid them animating from 0
            boxLeftSpring.getSpring().setFinalPosition(targetBoxBounds.left);
            boxRightSpring.getSpring().setFinalPosition(targetBoxBounds.right);
            boxTopSpring.getSpring().setFinalPosition(targetBoxBounds.top);
            boxBottomSpring.getSpring().setFinalPosition(targetBoxBounds.bottom);
            boxLeftSpring.cancel();
            boxRightSpring.cancel();
            boxTopSpring.cancel();
            boxBottomSpring.cancel();
        } else {
            // Box is visible, smoothly animate to new bounds
            boxLeftSpring.animateToFinalPosition(targetBoxBounds.left);
            boxRightSpring.animateToFinalPosition(targetBoxBounds.right);
            boxTopSpring.animateToFinalPosition(targetBoxBounds.top);
            boxBottomSpring.animateToFinalPosition(targetBoxBounds.bottom);
        }
    }
    
    /**
     * Find which line was tapped based on Y coordinate
     */
    private int findTappedLineIndex(float touchY) {
        if (lrcData == null || lrcData.isEmpty()) {
            return -1;
        }
        
        float centerY = getHeight() / 2f;
        float offsetY = centerY - scrollY;
        
        for (int i = 0; i < lrcData.size(); i++) {
            float lineY = offsetY + getLineOffset(i);
            
            // Get layout height for this line
            LrcLineLayout layout = normalLayoutCache.get(i);
            float lineHeight = (layout != null) ? layout.totalHeight : normalTextSize;
            
            float topBound = lineY - (lineHeight / 2f);
            float bottomBound = lineY + (lineHeight / 2f);
            
            if (touchY >= topBound && touchY <= bottomBound) {
                return i;
            }
        }
        
        return -1;
    }
    
    /**
     * Figures out which word inside {@code entry} is currently active based on
     * the playback position.  We return the index of the last word whose start
     * time is at or before {@code timeMs}, or -1 if the line hasn't started yet.
     *
     * <p>Think of it as the "last word the singer has begun" — once a word starts,
     * it stays lit until the next one takes over.</p>
     */
    private int findCurrentWordIndex(LrcEntry entry, long timeMs) {
        List <WordEntry> words = entry.getWords();
        int wordIdx = -1;
        for (int i = 0; i < words.size(); i++) {
            if (timeMs >= words.get(i).getStartMs()) {
                wordIdx = i;
            } else {
                break;
            }
        }
        return wordIdx;
    }
    
    /**
     * Builds a {@link SpannableString} for the given word-sync entry where words
     * that have already been reached (index ≤ {@link #currentWordIndex}) are painted
     * in the highlight color and upcoming words stay in the normal dimmed color.
     *
     * <p>Character positions in the spannable are derived directly from each
     * {@link WordEntry}'s text length, so they always match what was parsed — no
     * trimming or other transformations that could shift the boundaries.</p>
     */
    private CharSequence buildWordSyncSpannable(LrcEntry entry, int lineIndex) {
        List <WordEntry> words = entry.getWords();
        String fullText = entry.getText();
        SpannableString spannable = new SpannableString(fullText);
        
        int charPos = 0;
        for (int i = 0; i < words.size(); i++) {
            WordEntry word = words.get(i);
            int wordStart = charPos;
            int wordEnd = Math.min(charPos + word.getText().length(), fullText.length());
            
            if (wordStart < wordEnd) {
                spannable.setSpan(
                        new DynamicMarginSpan(lineIndex, i),
                        wordStart, wordEnd,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                                 );
            }
            
            charPos += word.getText().length();
            if (charPos >= fullText.length()) {
                break;
            }
        }
        
        return spannable;
    }
    
    /**
     * Update both normal and current (highlight) text sizes in one atomic call.
     *
     * <p>Clears the layout caches once so that every line's {@link StaticLayout} is rebuilt
     * at the new size on the next draw pass.  The existing per-line height spring-animations
     * then automatically transition the spacing from the old layout heights to the new ones,
     * giving the elastic resize feel without any extra work here.</p>
     *
     * <p>Text-size spring animations are restarted for every visible line so the font itself
     * also scales smoothly rather than snapping.</p>
     *
     * @param normalSizeSp  new normal-line text size in <b>sp</b>
     * @param currentSizeSp new highlighted-line text size in <b>sp</b>
     */
    public void setTextSizes(float normalSizeSp, @SuppressWarnings ("unused") float currentSizeSp) {
        float newNormal = sp2px(getContext(), normalSizeSp);
        
        if (Math.abs(newNormal - normalTextSize) < 0.1f) {
            return;
        }
        
        normalTextSize = newNormal;
        
        // Both paints use the same size — only the color and boldness differ.
        normalPaint.setTextSize(normalTextSize);
        currentPaint.setTextSize(normalTextSize);
        if (romPaint != null) {
            romPaint.setTextSize(normalTextSize * 0.75f);
        }
        if (adlibPaint != null) {
            adlibPaint.setTextSize(normalTextSize * 0.70f);
        }
        
        // Clear the layout cache so every line gets remeasured at the new size.
        normalLayoutCache.clear();
        
        invalidate();
    }
    
    /**
     * Updates the lyrics data reference and re-evaluates the highlighted line without
     * resetting the user's manual scroll position or blowing away existing caches.
     *
     * @param data         new {@link LrcData} (typically with shifted timestamps for sync
     *                     offset adjustments; same logical line count as the previous data)
     * @param timeInMillis current playback position in milliseconds
     * @noinspection unused
     *
     * <p>Unlike {@link #setLrcData(LrcData)}, caches are kept intact so that lines which
     * have already been measured keep their correct positions.  Only the highlighted line
     * is re-evaluated and its text-size animated accordingly.</p>
     *
     * <p>The scroll snap is deferred via {@link #post} so that layout heights are fully
     * populated from the first draw pass before {@link #getLineOffset} is consulted.
     * This prevents the highlight from landing at a wrong position when the view's cache
     * is empty (e.g. immediately after {@link #reset()}).</p>
     */
    public void updateLrcDataInPlace(LrcData data, long timeInMillis) {
        this.lrcData = data;
        int newLineIndex = findLineIndexByTime(timeInMillis + (data != null ? data.getOffset() : 0));
        
        if (newLineIndex != currentLineIndex) {
            previousLineIndex = currentLineIndex;
            currentLineIndex = newLineIndex;
            
            currentWordIndex = -1;
            
            // This assigns the index directly (no startHighlightTransition() call), so make
            // sure the new active line is immediately shown as fully highlighted rather than
            // staying unhighlighted until the line changes again.
            if (highlightAnimator != null && highlightAnimator.isRunning()) {
                highlightAnimator.cancel();
            }
            if (dehighlightAnimator != null && dehighlightAnimator.isRunning()) {
                dehighlightAnimator.cancel();
            }
            highlightFraction = 1f;
            dehighlightFraction = 0f;
        }
        
        invalidate();
        
        // Defer the scroll snap until after at least one draw pass so that animatedHeights
        // are populated and getLineOffset() returns the correct value.
        if (isAutoScrollEnabled && currentLineIndex >= 0 && !isUserScrolling) {
            final int lineToSnap = currentLineIndex;
            post(() -> {
                if (!isUserScrolling && isAutoScrollEnabled) {
                    float targetY = getLineOffset(lineToSnap);
                    scrollY = targetY;
                    targetScrollY = targetY;
                    if (scrollSpringAnimation != null && scrollSpringAnimation.isRunning()) {
                        scrollSpringAnimation.cancel();
                    }
                    invalidate();
                }
            });
        }
        // No curtain or ripple here — this method is called during normal playback
        // (e.g. when the sync offset is nudged) and should be completely invisible to the user.
    }
    
    /**
     * Set lyrics data. The first time this is called with actual lyrics (coming from an empty
     * or null state), it plays the full curtain reveal animation — blur, scale, stagger and all.
     * For every subsequent song change it just fades lines in smoothly so nobody gets a seizure
     * from the constant motion overload.
     */
    public void setLrcData(LrcData data) {
        // Remember whether we had any lyrics before so we know which animation to play.
        boolean wasEmpty = (this.lrcData == null || this.lrcData.isEmpty());
        
        this.lrcData = data;
        this.currentLineIndex = -1;
        this.scrollY = 0f;
        this.targetScrollY = 0f;
        this.normalLayoutCache.clear();
        this.blurMaskFilters.clear();
        this.currentWordIndex = -1;
        setBoxAlphaTarget(0f);
        
        // Cancel any running curtain animations
        for (android.animation.Animator anim : curtainAnimators) {
            if (anim != null && anim.isRunning()) {
                anim.cancel();
            }
        }
        curtainAnimators.clear();
        curtainBlur.clear();
        curtainScale.clear();
        curtainAlpha.clear();
        
        // Pre-populate curtainAlpha = 0 for every line BEFORE we call invalidate(),
        // so the very first drawn frame already shows transparent lines rather than
        // a flash of fully-visible text that disappears once the animation kicks in.
        if (data != null && !data.isEmpty()) {
            for (int i = 0; i < data.size(); i++) {
                curtainAlpha.put(i, 0f);
            }
        }
        
        invalidate();
        
        if (data != null && !data.isEmpty()) {
            if (wasEmpty) {
                // First arrival of lyrics — play the grand curtain entrance.
                post(this :: triggerCurtainAnimation);
            } else {
                // Song changed while we already had lyrics — a subtle fade is plenty.
                post(this :: triggerFadeInAnimation);
            }
        }
    }
    
    public void setEmptyLrcData() {
        setBoxAlphaTarget(0f);
        setLrcData(new LrcData());
    }
    
    /**
     * Trigger the curtain reveal animation for all lines top-to-bottom (used by {@link #setLrcData}).
     * Each line animates individually with a staggered delay:
     * - alpha:  0 → 1
     * - blur:   CURTAIN_INITIAL_BLUR → 0
     * - scale:  CURTAIN_INITIAL_SCALE → 1.0
     */
    private void triggerCurtainAnimation() {
        if (lrcData == null || lrcData.isEmpty()) {
            return;
        }
        
        // Cancel any previous curtain animations
        for (android.animation.Animator anim : curtainAnimators) {
            if (anim != null && anim.isRunning()) {
                anim.cancel();
            }
        }
        curtainAnimators.clear();
        
        int count = lrcData.size();
        for (int i = 0; i < count; i++) {
            animateCurtainLine(i, (long) i * CURTAIN_STAGGER_MS);
        }
    }
    
    /**
     * Trigger the ripple-from-highlight curtain when {@link #setLrcData} is used.
     * Lines radiate outward from {@code anchorLine}:
     * - Lines at/below anchor stagger downward (anchorLine first, then anchor+1, anchor+2 …)
     * - Lines above anchor stagger upward   (anchor-1, anchor-2 …)
     *
     * @param anchorLine the currently highlighted line index to ripple from
     */
    private void triggerRippleCurtainAnimation(int anchorLine) {
        if (lrcData == null || lrcData.isEmpty()) {
            return;
        }
        
        for (android.animation.Animator anim : curtainAnimators) {
            if (anim != null && anim.isRunning()) {
                anim.cancel();
            }
        }
        curtainAnimators.clear();
        
        int count = lrcData.size();
        int clampedAnchor = Math.max(0, Math.min(anchorLine, count - 1));
        
        // Lines from anchor downward
        for (int i = clampedAnchor; i < count; i++) {
            long delay = (long) (i - clampedAnchor) * CURTAIN_STAGGER_MS;
            animateCurtainLine(i, delay);
        }
        
        // Lines above anchor, going up
        for (int i = clampedAnchor - 1; i >= 0; i--) {
            long delay = (long) (clampedAnchor - i) * CURTAIN_STAGGER_MS;
            animateCurtainLine(i, delay);
        }
    }
    
    /**
     * A lighter alternative to the full curtain that runs when switching songs after the
     * first load. Every line simply fades from invisible to fully visible at once — no blur,
     * no scale, no staggered chaos. It is fast, calm, and friendly to people who are sensitive
     * to heavy motion effects.
     */
    private void triggerFadeInAnimation() {
        if (lrcData == null || lrcData.isEmpty()) {
            return;
        }
        
        for (android.animation.Animator anim : curtainAnimators) {
            if (anim != null && anim.isRunning()) {
                anim.cancel();
            }
        }
        curtainAnimators.clear();
        
        // Make sure every line starts at 0 (they should already be from setLrcData, but
        // defensive programming never hurt anyone).
        int count = lrcData.size();
        for (int i = 0; i < count; i++) {
            curtainAlpha.put(i, 0f);
        }
        
        android.animation.ValueAnimator fadeAnim = android.animation.ValueAnimator.ofFloat(0f, 1f);
        fadeAnim.setDuration(FADE_IN_DURATION_MS);
        fadeAnim.setInterpolator(new DecelerateInterpolator(1.5f));
        fadeAnim.addUpdateListener(anim -> {
            float alpha = (float) anim.getAnimatedValue();
            for (int i = 0; i < count; i++) {
                curtainAlpha.put(i, alpha);
            }
            invalidate();
        });
        fadeAnim.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                // Lines are fully visible now — remove the per-line alpha entries so
                // normal rendering (no extra alpha multiplier) takes over.
                curtainAlpha.clear();
                invalidate();
            }
        });
        
        curtainAnimators.add(fadeAnim);
        fadeAnim.start();
    }
    
    /**
     * Animate a single line's curtain reveal (alpha 0→1, blur X→0, scale 1.2→1) after the given delay.
     * Each line blooms into view on its own schedule, which is what gives the curtain effect its
     * satisfying cascade feel.
     */
    private void animateCurtainLine(int index, long startDelay) {
        // Set initial state
        curtainAlpha.put(index, 0f);
        curtainBlur.put(index, CURTAIN_INITIAL_BLUR);
        curtainScale.put(index, CURTAIN_INITIAL_SCALE);
        
        // Alpha: 0 -> 1
        android.animation.ValueAnimator alphaAnim = android.animation.ValueAnimator.ofFloat(0f, 1f);
        alphaAnim.setDuration(CURTAIN_DURATION_MS);
        alphaAnim.setStartDelay(startDelay);
        alphaAnim.setInterpolator(new DecelerateInterpolator(1.5f));
        alphaAnim.addUpdateListener(anim -> {
            curtainAlpha.put(index, (float) anim.getAnimatedValue());
            invalidate();
        });
        alphaAnim.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                curtainAlpha.remove(index);
                invalidate();
            }
        });
        
        // Blur: CURTAIN_INITIAL_BLUR -> 0
        android.animation.ValueAnimator blurAnim = android.animation.ValueAnimator.ofFloat(CURTAIN_INITIAL_BLUR, 0f);
        blurAnim.setDuration(CURTAIN_DURATION_MS);
        blurAnim.setStartDelay(startDelay);
        blurAnim.setInterpolator(new DecelerateInterpolator(1.5f));
        blurAnim.addUpdateListener(anim -> {
            curtainBlur.put(index, (float) anim.getAnimatedValue());
            invalidate();
        });
        blurAnim.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                curtainBlur.remove(index);
                invalidate();
            }
        });
        
        // Scale: CURTAIN_INITIAL_SCALE -> 1.0
        android.animation.ValueAnimator scaleAnim = android.animation.ValueAnimator.ofFloat(CURTAIN_INITIAL_SCALE, 1f);
        scaleAnim.setDuration(CURTAIN_DURATION_MS);
        scaleAnim.setStartDelay(startDelay);
        scaleAnim.setInterpolator(new DecelerateInterpolator(1.5f));
        scaleAnim.addUpdateListener(anim -> {
            curtainScale.put(index, (float) anim.getAnimatedValue());
            invalidate();
        });
        scaleAnim.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                curtainScale.remove(index);
                invalidate();
            }
        });
        
        curtainAnimators.add(alphaAnim);
        curtainAnimators.add(blurAnim);
        curtainAnimators.add(scaleAnim);
        alphaAnim.start();
        blurAnim.start();
        scaleAnim.start();
    }
    
    /**
     * Convenience method that sets lyrics data <em>and</em> immediately positions the view at
     * the given playback time in a single call.
     * <p>
     * Unlike calling {@link #setLrcData} followed by {@link #setPosition}, this method uses a
     * <b>ripple curtain</b> reveal animation instead of the top-to-bottom curtain:
     * <ul>
     *   <li>The highlighted line and all lines below it animate outward downward.</li>
     *   <li>All lines above the highlighted line animate outward upward.</li>
     * </ul>
     * The scroll position is snapped immediately to the correct line so there is no
     * "stuck-at-top" delay.
     *
     * @param data         the {@link LrcData} to display
     * @param timeInMillis current playback position in milliseconds
     */
    public void setLrcData(LrcData data, long timeInMillis) {
        // Remember if we had lyrics before so we know which animation to use afterward.
        boolean wasEmpty = (this.lrcData == null || this.lrcData.isEmpty());
        
        this.lrcData = data;
        this.currentLineIndex = -1;
        this.previousLineIndex = -1;
        this.scrollY = 0f;
        this.targetScrollY = 0f;
        this.normalLayoutCache.clear();
        this.blurMaskFilters.clear();
        this.currentWordIndex = -1;
        setBoxAlphaTarget(0f);
        
        for (android.animation.Animator anim : curtainAnimators) {
            if (anim != null && anim.isRunning()) {
                anim.cancel();
            }
        }
        curtainAnimators.clear();
        curtainBlur.clear();
        curtainScale.clear();
        curtainAlpha.clear();
        
        if (data == null || data.isEmpty()) {
            invalidate();
            return;
        }
        
        // Pre-populate curtainAlpha = 0 so the very first frame shows invisible lines
        // rather than a flash of opaque text that vanishes once the animation begins.
        for (int i = 0; i < data.size(); i++) {
            curtainAlpha.put(i, 0f);
        }
        
        // All lines share normalTextSize, so no per-line size priming is needed here.
        float fraction = 0f;
        if (!isStaticMode()) {
            long adjustedTime = timeInMillis + data.getOffset();
            currentLineIndex = findLineIndexByTime(adjustedTime);
            // The initial active line is set directly (no startHighlightTransition() call),
            // so make sure it renders fully highlighted right away instead of staying at
            // the default unhighlighted color until the *next* line change animates it in.
            if (highlightAnimator != null && highlightAnimator.isRunning()) {
                highlightAnimator.cancel();
            }
            if (dehighlightAnimator != null && dehighlightAnimator.isRunning()) {
                dehighlightAnimator.cancel();
            }
            highlightFraction = 1f;
            dehighlightFraction = 0f;
        } else if (durationMs > 0) {
            float maxScroll = getMaxScrollY();
            if (maxScroll > 0) {
                fraction = Math.clamp((float) timeInMillis / (float) durationMs, 0f, 1f);
                scrollY = fraction * maxScroll;
                targetScrollY = scrollY;
            }
        }
        
        invalidate();
        
        // For plain (static) lyrics there is no real "current line", so we estimate
        // which line would be near the middle of the viewport based on the playback
        // fraction. This way the curtain reveal radiates outward from where the user
        // is actually looking instead of always starting from the very first line.
        final int anchorLine;
        if (isStaticMode() && !data.isEmpty() && durationMs > 0) {
            anchorLine = Math.round(fraction * (data.size() - 1));
        } else {
            anchorLine = currentLineIndex;
        }
        
        final boolean firstLoad = wasEmpty;
        post(() -> {
            // Snap scroll to the active line now that heights are known.
            // For static mode the proportional scroll position is already set above,
            // so we only snap when there is a real timestamp-based current line.
            if (!isStaticMode() && anchorLine >= 0) {
                float targetY = getLineOffset(anchorLine);
                scrollY = targetY;
                targetScrollY = targetY;
                if (scrollSpringAnimation != null && scrollSpringAnimation.isRunning()) {
                    scrollSpringAnimation.cancel();
                }
            }
            if (firstLoad) {
                // Grand entrance — ripple outward from the current line.
                triggerRippleCurtainAnimation(anchorLine);
            } else {
                // Just fade everything in quietly; the scroll already moved to the right spot.
                triggerFadeInAnimation();
            }
        });
    }
    
    /**
     * <p>
     * This is the recommended method to call when opening a fragment / activity so that the
     * view instantly shows the correct highlighted line and scroll position rather than
     * staying at the top until the first {@code updateTime()} fires.
     * <p>
     * Unlike {@link #updateTime}, this method:
     * <ul>
     *   <li>Immediately applies {@code currentLineIndex} and text-size state.</li>
     *   <li>Snaps the scroll position directly to the correct line (no spring animation delay).</li>
     *   <li>Does NOT override user manual scrolling.</li>
     * </ul>
     *
     * @param timeInMillis current playback position in milliseconds
     */
    public void setPosition(long timeInMillis) {
        if (lrcData == null || lrcData.isEmpty()) {
            return;
        }
        
        if (isStaticMode()) {
            if (durationMs > 0) {
                float maxScroll = getMaxScrollY();
                if (maxScroll > 0) {
                    float fraction = Math.max(0f, Math.min(1f, (float) timeInMillis / (float) durationMs));
                    scrollY = fraction * maxScroll;
                    targetScrollY = scrollY;
                    invalidate();
                }
            }
            return;
        }
        
        long adjustedTime = timeInMillis + lrcData.getOffset();
        int newLineIndex = findLineIndexByTime(adjustedTime);
        
        // Apply line change immediately (same logic as updateTime but synchronous)
        if (newLineIndex != currentLineIndex) {
            previousLineIndex = currentLineIndex;
            currentLineIndex = newLineIndex;
            
            // Directly assigning the index (unlike updateTime()) bypasses
            // startHighlightTransition(), so the new current line would otherwise stay
            // rendered in the unhighlighted color until the line advances again. Snap the
            // highlight state to "fully highlighted" immediately instead.
            if (highlightAnimator != null && highlightAnimator.isRunning()) {
                highlightAnimator.cancel();
            }
            if (dehighlightAnimator != null && dehighlightAnimator.isRunning()) {
                dehighlightAnimator.cancel();
            }
            highlightFraction = 1f;
            dehighlightFraction = 0f;
        }
        
        invalidate();
        
        // If the current line has word-sync data, prime the active word index immediately
        // so the first drawn frame already shows the correct word highlighted.
        if (currentLineIndex >= 0 && currentLineIndex < lrcData.size()) {
            LrcEntry posEntry = lrcData.getEntries().get(currentLineIndex);
            if (posEntry.hasWordSync()) {
                currentWordIndex = findCurrentWordIndex(posEntry, adjustedTime);
            }
        }
        
        // Post the scroll snap so that layout heights are guaranteed to be populated
        // (getLineOffset relies on animatedHeights which are filled during the first draw pass)
        final int lineToSnap = currentLineIndex;
        post(() -> {
            if (lineToSnap >= 0) {
                float targetY = getLineOffset(lineToSnap);
                scrollY = targetY;
                targetScrollY = targetY;
                if (scrollSpringAnimation != null && scrollSpringAnimation.isRunning()) {
                    scrollSpringAnimation.cancel();
                }
                invalidate();
            }
        });
    }
    
    /**
     * Update current playback time.
     * <p>
     * For time-synced (LRC) lyrics: highlights the current line and auto-scrolls to it.
     * <p>
     * For static (plain-text / TXT) lyrics: scrolls the view proportionally from top to
     * bottom based on the current position relative to the total song duration. Call
     * {@link #setDuration} with the song length before calling this method.
     * Manual user scrolling is respected – auto-scroll resumes after
     * {@link #AUTO_SCROLL_DELAY} ms of inactivity.
     */
    public void updateTime(long timeInMillis) {
        if (lrcData == null || lrcData.isEmpty()) {
            return;
        }
        
        // Plain-text lyrics have no timestamps; scroll proportionally through the content.
        if (isStaticMode()) {
            if (!isUserScrolling && isAutoScrollEnabled && durationMs > 0) {
                float maxScroll = getMaxScrollY();
                if (maxScroll > 0) {
                    float fraction = Math.max(0f, Math.min(1f, (float) timeInMillis / (float) durationMs));
                    float targetY = fraction * maxScroll;
                    if (Math.abs(targetY - scrollY) > 1f) {
                        animateScroll(scrollY, targetY);
                    }
                }
            }
            return;
        }
        
        // Apply offset if present
        timeInMillis += lrcData.getOffset();
        
        // Find the current line based on time
        int newLineIndex = findLineIndexByTime(timeInMillis);
        
        if (newLineIndex != currentLineIndex) {
            // Store previous line index
            previousLineIndex = currentLineIndex;
            currentLineIndex = newLineIndex;
            
            // A new line means the active word from the old line is gone — start fresh.
            currentWordIndex = -1;
            
            // Kick off a smooth color cross-fade between the old and new highlighted lines.
            startHighlightTransition();
            
            // Only auto-scroll if not user scrolling, auto-scroll is enabled, and not from a tap seek
            if (!isUserScrolling && isAutoScrollEnabled && !isTapSeek) {
                scrollToLine(currentLineIndex);
            }
            
            // Reset tap seek flag after processing
            isTapSeek = false;
            
            // Only invalidate once per line change, not on every time update
            invalidate();
        }
        
        // Track the active word within the current line (for word-sync files).
        // This runs on every updateTime call — words change inside the same line, so
        // we can't limit this check to when the line index changes.
        if (!isStaticMode() && currentLineIndex >= 0 && lrcData != null
                && currentLineIndex < lrcData.size()) {
            LrcEntry wordSyncEntry = lrcData.getEntries().get(currentLineIndex);
            if (wordSyncEntry.hasWordSync()) {
                int newWordIdx = findCurrentWordIndex(wordSyncEntry, timeInMillis);
                if (newWordIdx != currentWordIndex) {
                    currentWordIndex = newWordIdx;
                    
                    if (currentWordIndex >= 0) {
                        updateWordBoxTarget(currentWordIndex, currentLineIndex);
                        setBoxAlphaTarget(1f);
                    }
                    
                    invalidate();
                }
                
                // Continuous logic to handle gaps, slides, and fading.
                if (currentWordIndex >= 0) {
                    WordEntry currentWord = wordSyncEntry.getWords().get(currentWordIndex);
                    boolean isFinished = timeInMillis > currentWord.getEndMs() + 100;
                    if (isFinished) {
                        long nextStartMs = -1;
                        int nextWordIdx = -1;
                        int nextLineIdx = -1;
                        
                        if (currentWordIndex + 1 < wordSyncEntry.getWords().size()) {
                            nextStartMs = wordSyncEntry.getWords().get(currentWordIndex + 1).getStartMs();
                            nextWordIdx = currentWordIndex + 1;
                            nextLineIdx = currentLineIndex;
                        } else if (currentLineIndex + 1 < lrcData.size()) {
                            LrcEntry nextEntry = lrcData.getEntries().get(currentLineIndex + 1);
                            if (nextEntry.hasWordSync() && !nextEntry.getWords().isEmpty()) {
                                @SuppressWarnings ("SequencedCollectionMethodCanBeUsed")
                                long startMs = nextEntry.getWords().get(0).getStartMs();
                                nextStartMs = startMs;
                                nextWordIdx = 0;
                                nextLineIdx = currentLineIndex + 1;
                            }
                        }
                        
                        if (nextStartMs != -1) {
                            long gapToNext = nextStartMs - timeInMillis;
                            
                            if (gapToNext > INSTRUMENTAL_GAP_THRESHOLD) {
                                // Long gap, fade out partially
                                setBoxAlphaTarget(INSTRUMENTAL_FADE_FACTOR);
                            } else {
                                // Short gap, stay visible. But only slide when close to the next word.
                                setBoxAlphaTarget(1f);
                                if (gapToNext <= 400) {
                                    updateWordBoxTarget(nextWordIdx, nextLineIdx);
                                }
                            }
                        } else {
                            // No next word
                            setBoxAlphaTarget(INSTRUMENTAL_FADE_FACTOR);
                        }
                    } else {
                        // Currently singing this word
                        if (targetBoxAlpha == 0f) {
                            updateWordBoxTarget(currentWordIndex, currentLineIndex);
                            setBoxAlphaTarget(1f);
                        }
                    }
                } else if (!wordSyncEntry.getWords().isEmpty()) {
                    // Waiting for the very first word of the current line
                    @SuppressWarnings ("SequencedCollectionMethodCanBeUsed")
                    long nextStartMs = wordSyncEntry.getWords().get(0).getStartMs();
                    long gapToNext = nextStartMs - timeInMillis;
                    
                    if (gapToNext > INSTRUMENTAL_GAP_THRESHOLD) {
                        setBoxAlphaTarget(INSTRUMENTAL_FADE_FACTOR);
                    } else {
                        setBoxAlphaTarget(1f);
                        if (gapToNext <= 400) {
                            updateWordBoxTarget(0, currentLineIndex);
                        }
                    }
                }
            } else {
                long activeTime = timeInMillis - wordSyncEntry.getTimeInMillis();
                long nextStartMs = -1;
                int nextLineIdx = -1;
                
                if (currentLineIndex + 1 < lrcData.size()) {
                    LrcEntry nextEntry = lrcData.getEntries().get(currentLineIndex + 1);
                    nextStartMs = nextEntry.getTimeInMillis();
                    nextLineIdx = currentLineIndex + 1;
                }
                
                if (nextStartMs != -1) {
                    long gapToNext = nextStartMs - timeInMillis;
                    
                    if (gapToNext > INSTRUMENTAL_GAP_THRESHOLD && activeTime > 5000) {
                        setBoxAlphaTarget(INSTRUMENTAL_FADE_FACTOR);
                    } else if (gapToNext <= 400) {
                        setBoxAlphaTarget(1f);
                        updateLineBoxTarget(nextLineIdx);
                    } else {
                        setBoxAlphaTarget(1f);
                        updateLineBoxTarget(currentLineIndex);
                    }
                } else {
                    if (activeTime > 8000) {
                        setBoxAlphaTarget(INSTRUMENTAL_FADE_FACTOR);
                    } else {
                        setBoxAlphaTarget(1f);
                        updateLineBoxTarget(currentLineIndex);
                    }
                }
            }
        }
    }
    
    /**
     * Find line index for given time
     */
    private int findLineIndexByTime(long timeInMillis) {
        if (lrcData == null || lrcData.isEmpty()) {
            return -1;
        }
        
        int lineIndex = -1;
        for (int i = 0; i < lrcData.size(); i++) {
            LrcEntry entry = lrcData.getEntries().get(i);
            if (timeInMillis >= entry.getTimeInMillis()) {
                lineIndex = i;
            } else {
                break;
            }
        }
        
        return lineIndex;
    }
    
    public void setNormalTextColor(@ColorInt int color) {
        this.normalTextColor = color;
        normalPaint.setColor(color);
        if (romPaint != null) {
            romPaint.setColor(applyAlpha(color, 0.7f));
        }
        if (adlibPaint != null) {
            adlibPaint.setColor(applyAlpha(color, 0.5f));
        }
        invalidate();
    }
    
    /**
     * Scroll to specific line with animation
     */
    private void scrollToLine(int lineIndex) {
        if (lineIndex < 0 || lrcData == null || lineIndex >= lrcData.size()) {
            return;
        }
        
        targetScrollY = getLineOffset(lineIndex);
        animateScroll(scrollY, targetScrollY);
    }
    
    /**
     * Animate scroll to target position using Spring animation
     */
    private void animateScroll(float from, float to) {
        // Cancel any existing scroll spring animation
        if (scrollSpringAnimation != null && scrollSpringAnimation.isRunning()) {
            scrollSpringAnimation.cancel();
        }
        
        // Also cancel fling if it's running (user interaction)
        if (flingAnimation != null && flingAnimation.isRunning()) {
            flingAnimation.cancel();
        }
        
        // Create a holder for the scroll position
        FloatValueHolder holder = new FloatValueHolder();
        holder.setValue(from);
        
        // Use a relaxed spring so the scroll glides in gently rather than rushing.
        scrollSpringAnimation = new SpringAnimation(holder, holder.getProperty());
        scrollSpringAnimation.setSpring(new SpringForce(to)
                .setStiffness(SCROLL_SPRING_STIFFNESS)
                .setDampingRatio(SpringForce.DAMPING_RATIO_NO_BOUNCY));
        
        scrollSpringAnimation.addUpdateListener((animation, value, velocity) -> {
            scrollY = value;
            invalidate();
        });
        
        scrollSpringAnimation.addEndListener((animation, canceled, value, velocity) -> {
            if (!canceled) {
                scrollY = to;
                invalidate();
            }
        });
        
        scrollSpringAnimation.start();
    }
    
    @SuppressLint ("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (lrcData == null || lrcData.isEmpty()) {
            return super.onTouchEvent(event);
        }
        
        // Handle ripple effect based on touch events
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            // When parentDismissEnabled the parent (BottomSheet) must not steal our events until
            // we decide to hand back control at the bottom boundary.
            if (parentDismissEnabled && getParent() != null) {
                getParent().requestDisallowInterceptTouchEvent(true);
            }
            
            // Find which line was touched and show ripple immediately.
            // In static (plain-text) mode lines are not seekable, so skip the ripple.
            if (!isStaticMode()) {
                int touchedIndex = findTappedLineIndex(event.getY());
                if (touchedIndex >= 0) {
                    tappedLineIndex = touchedIndex;
                    rippleX = event.getX();
                    rippleY = event.getY();
                    
                    // Set hotspot and trigger ripple press state
                    if (rippleDrawable != null) {
                        rippleDrawable.setHotspot(rippleX, rippleY);
                        rippleDrawable.setState(new int[] {android.R.attr.state_pressed, android.R.attr.state_enabled});
                        invalidate();
                    }
                }
            }
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            // Release ripple state
            if (rippleDrawable != null) {
                rippleDrawable.setState(new int[] {});
                // Clear tapped line after ripple animation completes
                postDelayed(() -> {
                    tappedLineIndex = -1;
                    invalidate();
                }, 600);
            }
            
            // Snap back from overscroll if needed
            snapBackFromOverscroll(action == MotionEvent.ACTION_CANCEL);
            
            if (isUserScrolling) {
                // Resume auto-scrolling after delay
                postDelayed(autoScrollRunnable, AUTO_SCROLL_DELAY);
            }
        } else if (action == MotionEvent.ACTION_MOVE) {
            // If user starts scrolling, cancel the ripple
            if (isUserScrolling && rippleDrawable != null) {
                rippleDrawable.setState(new int[] {});
                tappedLineIndex = -1;
                invalidate();
            }
        }
        
        boolean handled = gestureDetector.onTouchEvent(event);
        
        return handled || super.onTouchEvent(event);
    }
    
    @Override
    public void computeScroll() {
        if (scroller.computeScrollOffset()) {
            scrollY = scroller.getCurrY();
            invalidate();
        }
    }
    
    /**
     * Get maximum scroll Y value
     */
    private float getMaxScrollY() {
        if (lrcData == null || lrcData.isEmpty()) {
            return 0f;
        }
        return getLineOffset(lrcData.size() - 1);
    }
    
    /**
     * When the finger lifts while the content is stretched past its natural boundary,
     * we spring it back smoothly — like a rubber band gently releasing rather than
     * a door slamming shut. Nobody likes abrupt stops.
     */
    private void snapBackFromOverscroll(boolean canceled) {
        float maxScroll = getMaxScrollY();
        float targetY = scrollY;
        
        boolean shouldOpenSearch = false;
        
        if (scrollY < 0f) {
            targetY = 0f;
            if (isOverscrollingTop) {
                shouldOpenSearch = !canceled && topOverscrollProgress >= 1f;
                
                float currentGap = -scrollY;
                float startProgress = topOverscrollProgress > 0f ? topOverscrollProgress : lastActiveProgress;
                if (startProgress > 0f && currentGap > 0.5f) {
                    isDismissingTopOverscroll = true;
                    dismissStartProgress = startProgress;
                    dismissStartGap = Math.max(lastActiveGap, currentGap);
                    dismissProgress = startProgress;
                    updateIconBounceState(false);
                } else {
                    finishTopOverscrollDismiss();
                }
                
                isOverscrollingTop = false;
                topOverscrollProgress = 0f;
                searchTriggered = false;
            }
        } else if (scrollY > maxScroll) {
            targetY = maxScroll;
            if (isOverscrollingTop) {
                isOverscrollingTop = false;
                topOverscrollProgress = 0f;
                searchTriggered = false;
                finishTopOverscrollDismiss();
            }
        } else if (isOverscrollingTop) {
            isOverscrollingTop = false;
            topOverscrollProgress = 0f;
            searchTriggered = false;
            finishTopOverscrollDismiss();
        }
        
        if (shouldOpenSearch && onOverscrollTopSearchListener != null) {
            onOverscrollTopSearchListener.onOverscrollTopSearch();
        }
        
        // Only spring back if we are actually past the valid range.
        if (targetY != scrollY) {
            isInOverscroll = false;
            
            // Cancel any pending fling so they don't fight the spring.
            if (flingAnimation != null && flingAnimation.isRunning()) {
                flingAnimation.cancel();
            }
            if (scrollSpringAnimation != null && scrollSpringAnimation.isRunning()) {
                scrollSpringAnimation.cancel();
            }
            
            // Use a snappy spring so the rubber-band release feels quick but not jarring.
            final float snapTarget = targetY;
            FloatValueHolder holder = new FloatValueHolder();
            holder.setValue(scrollY);
            
            scrollSpringAnimation = new SpringAnimation(holder, holder.getProperty());
            scrollSpringAnimation.setSpring(new SpringForce(snapTarget)
                    .setStiffness(OVERSCROLL_SPRING_STIFFNESS)
                    .setDampingRatio(SpringForce.DAMPING_RATIO_NO_BOUNCY));
            
            scrollSpringAnimation.addUpdateListener((anim, value, velocity) -> {
                scrollY = value;
                invalidate();
            });
            scrollSpringAnimation.addEndListener((anim, animCanceled, value, velocity) -> {
                if (!animCanceled) {
                    scrollY = snapTarget;
                    if (snapTarget == 0f) {
                        finishTopOverscrollDismiss();
                    }
                    invalidate();
                }
            });
            scrollSpringAnimation.start();
        } else {
            invalidate();
        }
    }
    
    public void setScrollMultiplier(float multiplier) {
        this.scrollMultiplier = Math.max(0.1f, multiplier); // Ensure positive value
        invalidate();
    }
    
    private float dp2px(Context context, float dp) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp,
                context.getResources().getDisplayMetrics());
    }
    
    private float sp2px(Context context, float sp) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp,
                context.getResources().getDisplayMetrics());
    }
    
    /**
     * Update text alignment for paints.
     * Paint.Align only affects canvas.drawText() (used for the empty-text placeholder).
     * StaticLayout.draw() also honors Paint.Align internally, so we always keep it LEFT
     * and handle alignment entirely via canvas translation in calculateXPositionForLayout().
     */
    private void updateTextAlignment() {
        normalPaint.setTextAlign(Paint.Align.LEFT);
        currentPaint.setTextAlign(Paint.Align.LEFT);
    }
    
    // Utility methods
    public void setTextAlignment(Alignment alignment, boolean animate) {
        if (this.textAlignment == alignment) {
            return;
        }
        this.textAlignment = alignment;
        
        // Clear layout caches so new layouts are built with the correct StaticLayout alignment
        normalLayoutCache.clear();
        
        if (animate) {
            // Animate alignmentFraction toward the target value for a smooth visual shift
            float targetFraction = alignmentFractionFor(alignment);
            if (alignmentAnimator != null && alignmentAnimator.isRunning()) {
                alignmentAnimator.cancel();
            }
            alignmentAnimator = ValueAnimator.ofFloat(alignmentFraction, targetFraction);
            alignmentAnimator.setDuration(350);
            alignmentAnimator.setInterpolator(new DecelerateInterpolator());
            alignmentAnimator.addUpdateListener(anim -> {
                alignmentFraction = (float) anim.getAnimatedValue();
                invalidate();
            });
            alignmentAnimator.addListener(new android.animation.AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(android.animation.Animator animation) {
                    alignmentFraction = targetFraction;
                    invalidate();
                }
            });
            alignmentAnimator.start();
            
        } else {
            // No animation, just update immediately
            alignmentFraction = alignmentFractionFor(alignment);
        }
        
        updateTextAlignment();
        invalidate();
    }
    
    private static class LrcLineLayout {
        final StaticLayout mainLayout;
        final StaticLayout romLayout;
        final StaticLayout adlibLayout;
        final float totalHeight;
        
        LrcLineLayout(StaticLayout mainLayout, StaticLayout romLayout, StaticLayout adlibLayout, float totalHeight) {
            this.mainLayout = mainLayout;
            this.romLayout = romLayout;
            this.adlibLayout = adlibLayout;
            this.totalHeight = totalHeight;
        }
    }
    
    public void setNormalTextSize(float size) {
        setTextSizes(size, size);
    }
    
    // Public API
    
    public void setCurrentTextSize(float size) {
        setTextSizes(size, size);
    }
    
    public void setLineSpacing(float spacing) {
        this.lineSpacing = dp2px(getContext(), spacing);
        invalidate();
    }
    
    private class DynamicMarginSpan extends android.text.style.ReplacementSpan {
        private final int lineIndex;
        private final int wordIndex;
        
        public DynamicMarginSpan(int lineIndex, int wordIndex) {
            this.lineIndex = lineIndex;
            this.wordIndex = wordIndex;
        }
        
        @Override
        public int getSize(@NonNull Paint paint, CharSequence text, int start, int end, @Nullable Paint.FontMetricsInt fm) {
            return Math.round(paint.measureText(text, start, end));
        }
        
        @Override
        public void draw(@NonNull Canvas canvas, CharSequence text, int start, int end, float x, int top, int y, int bottom, @NonNull Paint paint) {
            boolean isCurrentLine = (lineIndex == currentLineIndex);
            boolean isPreviousLine = (lineIndex == previousLineIndex);
            boolean isWordHighlighted = isCurrentLine && (wordIndex <= currentWordIndex);
            
            int targetColor = normalTextColor;
            if (isCurrentLine) {
                int wColor = isWordHighlighted ? currentTextColor : normalTextColor;
                targetColor = blendColors(normalTextColor, wColor, highlightFraction);
            } else if (isPreviousLine) {
                targetColor = blendColors(normalTextColor, currentTextColor, dehighlightFraction);
            }
            
            Float cAlpha = curtainAlpha.get(lineIndex);
            if (cAlpha != null) {
                int a = Math.round(Color.alpha(targetColor) * cAlpha);
                targetColor = Color.argb(a, Color.red(targetColor), Color.green(targetColor), Color.blue(targetColor));
            }
            paint.setColor(targetColor);
            
            float shift = 0f;
            if (boxAlpha > 0f) {
                LrcLineLayout layoutForThisLine = normalLayoutCache.get(lineIndex);
                if (layoutForThisLine != null && layoutForThisLine.mainLayout != null) {
                    float layoutX = calculateXPositionForLayout(layoutForThisLine.mainLayout, normalPaint, lineIndex);
                    float layoutY = getLineOffset(lineIndex) - (layoutForThisLine.totalHeight / 2f);
                    
                    float wordWidth = paint.measureText(text, start, end);
                    float cx = layoutX + x + wordWidth / 2f;
                    float cy = layoutY + top + (bottom - top) / 2f;
                    
                    float boxCenterX = (currentBoxBounds.left + currentBoxBounds.right) / 2f;
                    float boxCenterY = (currentBoxBounds.top + currentBoxBounds.bottom) / 2f;
                    float halfWidth = (currentBoxBounds.right - currentBoxBounds.left) / 2f;
                    
                    float normalizedDistance = 0f;
                    if (halfWidth > 0) {
                        normalizedDistance = (cx - boxCenterX) / halfWidth;
                        normalizedDistance = Math.clamp(normalizedDistance, -1f, 1f);
                    }
                    
                    float diffY = Math.abs(cy - boxCenterY);
                    float maxDiffY = (currentBoxBounds.bottom - currentBoxBounds.top);
                    float yFactor = 0f;
                    if (maxDiffY > 0) {
                        yFactor = Math.max(0f, 1f - (diffY / maxDiffY));
                    }
                    
                    float maxShift = dp2px(getContext(), 8f);
                    shift = normalizedDistance * maxShift * yFactor;
                }
            }
            
            canvas.drawText(text, start, end, x + shift, y, paint);
        }
    }
    
    public void setCurrentTextColor(@ColorInt int color) {
        this.currentTextColor = color;
        currentPaint.setColor(color);
        invalidate();
    }
    
    public void setEmptyText(String text) {
        this.emptyText = text;
        invalidate();
    }
    
    public void setFadeEnabled(boolean enabled) {
        this.enableFade = enabled;
        invalidate();
    }
    
    public void setFadeLength(float lengthInDp) {
        this.fadeLength = dp2px(getContext(), lengthInDp);
        invalidate();
    }
    
    public void setMaxOverscrollDistance(float distanceInDp) {
        this.maxOverscrollDistance = dp2px(getContext(), distanceInDp);
        invalidate();
    }
    
    /**
     * Enable/disable yielding touch control to the parent when the user scrolls past the
     * bottom of the lyrics content.  Enable this inside a BottomSheetDialog so the sheet can
     * be dragged to dismiss after the user reaches the end of the lyrics.  Leave disabled (the
     * default) inside a plain Fragment where there is no dismissible parent.
     */
    public void setParentDismissEnabled(boolean enabled) {
        this.parentDismissEnabled = enabled;
    }
    
    /**
     * FloatValueHolder for Spring and Fling animations
     * Uses FloatPropertyCompat for proper DynamicAnimation support
     */
    private static class FloatValueHolder {
        private final FloatPropertyCompat <FloatValueHolder> property;
        private float value;
        
        FloatValueHolder() {
            property = new FloatPropertyCompat <>("scrollY") {
                @Override
                public float getValue(FloatValueHolder object) {
                    return object.value;
                }
                
                @Override
                public void setValue(FloatValueHolder object, float value) {
                    object.value = value;
                }
            };
        }
        
        float getValue() {
            return value;
        }
        
        void setValue(float value) {
            this.value = value;
        }
        
        FloatPropertyCompat <FloatValueHolder> getProperty() {
            return property;
        }
    }
    
    public void setAutoScrollEnabled(boolean enabled) {
        this.isAutoScrollEnabled = enabled;
    }
    
    /**
     * Set the total song duration in milliseconds.
     * This is used in static (plain-text / TXT) mode to drive proportional auto-scrolling.
     * Call this whenever a new song is loaded, before (or immediately after) calling
     * {@link #setLrcData(LrcData)}.
     *
     * @param durationMs song duration in milliseconds (0 disables static auto-scroll)
     */
    public void setDuration(long durationMs) {
        this.durationMs = durationMs;
    }
    
    public void reset() {
        this.lrcData = null;
        this.currentLineIndex = -1;
        this.scrollY = 0f;
        this.targetScrollY = 0f;
        this.isUserScrolling = false;
        this.durationMs = 0L;
        this.normalLayoutCache.clear();
        this.blurMaskFilters.clear();
        this.currentWordIndex = -1;
        this.isOverscrollingTop = false;
        this.topOverscrollProgress = 0f;
        this.searchTriggered = false;
        finishTopOverscrollDismiss();
        setBoxAlphaTarget(0f);
        
        removeCallbacks(autoScrollRunnable);
        if (highlightAnimator != null && highlightAnimator.isRunning()) {
            highlightAnimator.cancel();
        }
        if (dehighlightAnimator != null && dehighlightAnimator.isRunning()) {
            dehighlightAnimator.cancel();
        }
        highlightFraction = 0f;
        dehighlightFraction = 0f;
        blurInterpolation = 0f;
        
        // Cancel and clear curtain animations
        for (android.animation.Animator anim : curtainAnimators) {
            if (anim != null && anim.isRunning()) {
                anim.cancel();
            }
        }
        
        curtainAnimators.clear();
        curtainBlur.clear();
        curtainScale.clear();
        curtainAlpha.clear();
        
        if (scrollSpringAnimation != null && scrollSpringAnimation.isRunning()) {
            scrollSpringAnimation.cancel();
        }
        if (flingAnimation != null && flingAnimation.isRunning()) {
            flingAnimation.cancel();
        }
        invalidate();
    }
    
    public void setOnLrcClickListener(OnLrcClickListener listener) {
        this.onLrcClickListener = listener;
    }
    
    @Override
    public void onAccentChanged(@NonNull Accent accent) {
        ThemeChangedListener.super.onAccentChanged(accent);
        updateColorsFromAccent(accent);
    }
    
    @Override
    public void onThemeChanged(@NonNull Theme theme, boolean animate) {
        ThemeChangedListener.super.onThemeChanged(theme, animate);
        updateColorsFromTheme(theme);
    }
    
    private void updateColorsFromTheme(Theme theme) {
        if (isAlbumArtBackground) {
            setNormalTextColor(Color.LTGRAY);
        } else {
            setNormalTextColor(theme.getTextViewTheme().getTertiaryTextColor());
        }
    }
    
    public void setAlbumArtBackground(boolean isAlbumArtBackground) {
        this.isAlbumArtBackground = isAlbumArtBackground;
        updateColorsFromTheme(ThemeManager.INSTANCE.getTheme());
        updateColorsFromAccent(ThemeManager.INSTANCE.getAccent());
    }
    
    private void updateColorsFromAccent(Accent accent) {
        if (isAlbumArtBackground) {
            setCurrentTextColor(Color.WHITE);
        } else {
            setCurrentTextColor(accent.getPrimaryAccentColor());
        }
        
        if (circlePaint != null) {
            circlePaint.setColor(accent.getSecondaryAccentColor());
        }
        if (searchIndicatorTextPaint != null) {
            searchIndicatorTextPaint.setColor(accent.getSecondaryAccentColor());
        }
        
        // Update ripple color
        if (rippleDrawable != null) {
            rippleDrawable.setRippleColor(accent.getPrimaryAccentColor());
        }
    }
    
    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (!isInEditMode()) {
            ThemeManager.INSTANCE.addListener(this);
        }
    }
    
    @Override
    protected boolean verifyDrawable(@NonNull android.graphics.drawable.Drawable who) {
        return who == rippleDrawable || super.verifyDrawable(who);
    }
    
    @Override
    public void invalidateDrawable(@NonNull android.graphics.drawable.Drawable drawable) {
        if (drawable == rippleDrawable) {
            invalidate();
        } else {
            super.invalidateDrawable(drawable);
        }
    }
    
    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        finishTopOverscrollDismiss();
        if (!isInEditMode()) {
            ThemeManager.INSTANCE.removeListener(this);
        }
    }
    
    // Alignment options
    public enum Alignment {
        LEFT, CENTER, RIGHT
    }
    
    /**
     * Callback interface for LRC click events
     */
    public interface OnLrcClickListener {
        void onLrcClick(long timeInMillis, String text);
    }
    
    /**
     * Gesture listener for touch events
     */
    private class GestureListener extends GestureDetector.SimpleOnGestureListener {
        
        @Override
        public boolean onDown(@NonNull MotionEvent e) {
            searchTriggered = false;
            isOverscrollingTop = false;
            topOverscrollProgress = 0f;
            if (scrollY >= 0f) {
                finishTopOverscrollDismiss();
            }
            removeCallbacks(autoScrollRunnable);
            
            // Reset user scrolling flag
            isUserScrolling = false;
            
            // Immediately cancel all animations
            if (scrollSpringAnimation != null && scrollSpringAnimation.isRunning()) {
                scrollSpringAnimation.cancel();
            }
            if (flingAnimation != null && flingAnimation.isRunning()) {
                flingAnimation.cancel();
            }
            if (!scroller.isFinished()) {
                scroller.abortAnimation();
            }
            
            // Reset overscroll state
            isInOverscroll = false;
            
            return true;
        }
        
        @Override
        public boolean onScroll(MotionEvent e1, @NonNull MotionEvent e2, float distanceX, float distanceY) {
            isUserScrolling = true;
            
            // Cancel any ongoing fling animations
            if (flingAnimation != null && flingAnimation.isRunning()) {
                flingAnimation.cancel();
            }
            
            // Get max scroll bounds
            float maxScroll = getMaxScrollY();
            
            // When parentDismissEnabled: hand control back to parent (BottomSheet) once the
            // user has scrolled to the very bottom and keeps dragging downward (distanceY < 0
            // means finger moving up → content scrolling down / sheet dragging down to dismiss).
            if (parentDismissEnabled && getParent() != null) {
                boolean atBottom = scrollY >= maxScroll;
                boolean draggingPastBottom = distanceY < 0; // negative = finger moving up = scroll-down
                if (atBottom && draggingPastBottom) {
                    // Release the parent so BottomSheetBehavior can take over and dismiss
                    getParent().requestDisallowInterceptTouchEvent(false);
                    return false; // Don't consume; let the parent handle it
                } else {
                    // Re-claim the touch so we can scroll freely
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
            }
            
            // Apply scroll multiplier for base scrolling
            float acceleratedDistance = distanceY * scrollMultiplier;
            
            // Calculate where we would be after applying the distance
            float newScrollY = scrollY + acceleratedDistance;
            
            // Apply progressive resistance when trying to scroll beyond bounds
            if (newScrollY < 0) {
                // Trying to overscroll at top
                float currentOverscroll = Math.abs(scrollY); // How far we already are in overscroll
                float resistance = calculateDragResistance(currentOverscroll);
                acceleratedDistance *= resistance; // Apply decay to the drag movement itself
                isInOverscroll = true;
            } else if (newScrollY > maxScroll) {
                // Trying to overscroll at bottom
                float currentOverscroll = scrollY - maxScroll; // How far we already are in overscroll
                if (currentOverscroll < 0) {
                    currentOverscroll = 0; // Just crossing the boundary
                }
                float resistance = calculateDragResistance(currentOverscroll);
                acceleratedDistance *= resistance; // Apply decay to the drag movement itself
                isInOverscroll = true;
            } else {
                // Within normal bounds - no resistance
                isInOverscroll = false;
            }
            
            // Apply the resistance-adjusted distance
            scrollY += acceleratedDistance;
            
            // Hard cap at maximum overscroll distance (but don't jump there)
            if (scrollY < -maxOverscrollDistance) {
                scrollY = -maxOverscrollDistance;
            } else if (scrollY > maxScroll + maxOverscrollDistance) {
                scrollY = maxScroll + maxOverscrollDistance;
            }
            
            updateTopOverscrollState();
            invalidate();
            return true;
        }
        
        /**
         * Calculate progressive drag resistance based on current overscroll distance
         * Returns a multiplier between 0 and 1 that decreases as overscroll increases
         */
        private float calculateDragResistance(float currentOverscroll) {
            // Use exponential decay -> resistance = e^(-k * distance)
            // This creates smooth, progressive resistance that gets stronger as you drag further
            float k = 0.004f; // Decay rate - higher = faster resistance increase
            float resistance = (float) Math.exp(-k * currentOverscroll);
            
            // Ensure minimum resistance of 5% to prevent complete lockup
            return Math.max(0.05f, resistance);
        }
        
        @Override
        public boolean onFling(MotionEvent e1, @NonNull MotionEvent e2, float velocityX, float velocityY) {
            float maxScroll = getMaxScrollY();
            
            // If already in overscroll territory, don't fling further.
            // Let the snapBackFromOverscroll (triggered on ACTION_UP) handle the rubber band release.
            if (scrollY < 0 || scrollY > maxScroll) {
                return true;
            }
            
            // Cancel any existing fling before starting a fresh one.
            if (flingAnimation != null && flingAnimation.isRunning()) {
                flingAnimation.cancel();
            }
            
            // Apply scroll multiplier to fling velocity.
            float acceleratedVelocity = -velocityY * scrollMultiplier;
            
            // Use the full drag-overscroll range as fling bounds so that a fling started
            // while the content is already stretched (e.g. user swiped past the edge then
            // flicked) never puts the starting value outside the allowed range — that would
            // cause an IllegalArgumentException inside DynamicAnimation.
            float flingBoundExtra = maxOverscrollDistance;
            float flingMin = -flingBoundExtra;
            float flingMax = maxScroll + flingBoundExtra;
            
            // Make sure scrollY itself is inside the bounds we're about to hand the animator.
            // It could be just slightly past them due to floating-point drift during dragging.
            float clampedStart = Math.max(flingMin, Math.min(flingMax, scrollY));
            scrollY = clampedStart;
            
            FloatValueHolder holder = new FloatValueHolder();
            holder.setValue(clampedStart);
            
            flingAnimation = new FlingAnimation(holder, holder.getProperty());
            flingAnimation.setStartVelocity(acceleratedVelocity);
            flingAnimation.setFriction(FLING_FRICTION);
            
            flingAnimation.setMinValue(flingMin);
            flingAnimation.setMaxValue(flingMax);
            
            flingAnimation.addUpdateListener((animation, value, velocity) -> {
                scrollY = value;
                invalidate();
            });
            
            flingAnimation.addEndListener((animation, canceled, value, velocity) -> {
                if (!canceled) {
                    // If the fling coasted into overscroll territory, spring it back gently.
                    if (scrollY < 0 || scrollY > getMaxScrollY()) {
                        isInOverscroll = true;
                        snapBackFromOverscroll(true);
                    } else {
                        isInOverscroll = false;
                    }
                }
            });
            
            flingAnimation.start();
            return true;
        }
        
        @Override
        public boolean onSingleTapConfirmed(@NonNull MotionEvent e) {
            // Plain-text lyrics are not seekable — ignore taps entirely.
            if (isStaticMode()) {
                return true;
            }
            
            // Find which line was tapped
            int tappedIndex = findTappedLineIndex(e.getY());
            
            if (tappedIndex >= 0 && lrcData != null && tappedIndex < lrcData.size()) {
                // Get the entry for the tapped line
                LrcEntry entry = lrcData.getEntries().get(tappedIndex);
                
                // Set flag to prevent auto-scroll on the next updateTime call
                isTapSeek = true;
                
                // Notify listener to seek
                if (onLrcClickListener != null) {
                    onLrcClickListener.onLrcClick(entry.getTimeInMillis(), entry.getText());
                }
                
                return true;
            }
            
            // Fallback to old behavior if no specific line was tapped
            if (onLrcClickListener != null && currentLineIndex >= 0 && lrcData != null) {
                LrcEntry entry = lrcData.getEntries().get(currentLineIndex);
                isTapSeek = true;
                onLrcClickListener.onLrcClick(entry.getTimeInMillis(), entry.getText());
            }
            return true;
        }
    }
}