package app.simple.felicity.decorations.lrc.view;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.TypedArray;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.StaticLayout;
import android.text.TextDirectionHeuristic;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

import java.nio.CharBuffer;
import java.util.List;

import androidx.annotation.ColorInt;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.ColorUtils;
import app.simple.felicity.decoration.R;
import app.simple.felicity.decorations.lrc.model.LrcData;
import app.simple.felicity.decorations.lrc.model.LrcEntry;
import app.simple.felicity.decorations.lrc.model.WordEntry;
import app.simple.felicity.decorations.typeface.TypeFace;
import app.simple.felicity.preferences.AppearancePreferences;
import app.simple.felicity.theme.interfaces.ThemeChangedListener;
import app.simple.felicity.theme.managers.ThemeManager;
import app.simple.felicity.theme.models.Accent;
import app.simple.felicity.theme.models.Theme;

/**
 * A feather-light, single-line lyrics overlay designed to sit on top of album art
 * without stealing the show. It just shows the current lyric line — nothing more,
 * nothing less. No scrolling, no animations, no drama.
 *
 * <p>It supports both plain LRC (whole-line highlight) and word-by-word LRC
 * (each word lights up as it's sung). Word-by-word mode uses the app's accent color
 * so the active word really pops. Line-by-line mode uses the theme's primary text color
 * for a clean, readable look.</p>
 *
 * <p>It also handles RTL and LTR text automatically, so it works for any language
 * without extra setup.</p>
 *
 * <p>Usage is simple: call {@link #setLrcData(LrcData)} to load your lyrics,
 * then keep calling {@link #updateTime(long)} as the song plays and this view
 * takes care of the rest.</p>
 *
 * @author Hamza417
 */
public class FelicityLineLyricsView extends View implements ThemeChangedListener {
    
    /**
     * Default text size in SP — large enough to read on album art but not so big
     * it covers everything interesting.
     */
    private static final float DEFAULT_TEXT_SIZE_SP = 16f;
    
    /**
     * The color for words that haven't been sung yet. Used as a fallback before
     * the theme is applied for the first time.
     */
    private static final int DEFAULT_NORMAL_COLOR = 0xCCFFFFFF;
    
    /**
     * What to show when no lyrics are loaded or there's a gap between lines.
     * An empty string keeps things clean — no ugly placeholder text on album art.
     */
    private static final String DEFAULT_EMPTY_TEXT = "- - -";
    // Paint for measuring and drawing text
    private final TextPaint textPaint = new TextPaint(TextPaint.ANTI_ALIAS_FLAG);
    // Reusable rect and paint for the background rectangle — allocated once to keep onDraw allocation-free
    private final RectF pillRect = new RectF();
    private final Paint pillFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pillStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint quoteLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float quoteLineWidth;
    private float quoteLineMargin;
    // The loaded lyrics data — null means "nothing to show"
    private LrcData lrcData;
    // Which line we're on right now (-1 = before the first line)
    private int currentLineIndex = -1;
    // Which word within the current line is active (-1 = whole-line mode or no word yet)
    private int currentWordIndex = -1;
    // The pre-built layout for whatever we're about to draw — rebuilt only when something changes
    private StaticLayout cachedLayout;
    // The line index and word index that produced the cached layout
    private int cachedLineIndex = Integer.MIN_VALUE;
    private int cachedWordIndex = Integer.MIN_VALUE;
    
    private float rtlProgress = -1f;
    private boolean lastLineRtl = false;
    
    private final TextDirectionHeuristic majorityDirection = new TextDirectionHeuristic() {
        @Override
        public boolean isRtl(char[] array, int start, int count) {
            return isMostlyRtl(CharBuffer.wrap(array), start, count);
        }
        
        @Override
        public boolean isRtl(CharSequence text, int start, int count) {
            return isMostlyRtl(text, start, count);
        }
    };
    private ValueAnimator rtlAnimator;
    
    private boolean singleLine = false;
    private TextUtils.TruncateAt ellipsize = TextUtils.TruncateAt.END;
    private Layout.Alignment textAlignment = Layout.Alignment.ALIGN_CENTER;
    private boolean showQuoteLine = false;
    
    /**
     * The color for words that haven't been sung yet. Pulled from the theme's secondary
     * text color so it always looks intentional rather than just "dimmed white".
     */
    @ColorInt
    private int normalColor = DEFAULT_NORMAL_COLOR;
    /**
     * The color for the currently active word or line — pulled from the theme so it
     * always matches the rest of the app. Falls back to white if no theme is set yet.
     */
    @ColorInt
    private int highlightColor = Color.WHITE;
    /**
     * The color used to highlight the active word in word-by-word mode. This is
     * pulled from the app's accent color so it matches buttons, sliders, and other
     * interactive elements — giving the karaoke effect a cohesive look.
     */
    @ColorInt
    private int accentColor = Color.WHITE;
    @ColorInt
    private int secondaryAccentColor = Color.WHITE;
    /**
     * When true, a rounded rectangle is drawn behind the lyrics text. Useful on screens
     * where the album art can be both very light and very dark, making white or black
     * text equally problematic — the background gives the text its own readable backdrop.
     */
    private boolean showBackground = false;
    
    public FelicityLineLyricsView(@NonNull Context context) {
        this(context, null);
    }
    
    public FelicityLineLyricsView(@NonNull Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }
    
    public FelicityLineLyricsView(@NonNull Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init(context, attrs);
    }
    
    /**
     * Sets up the paint with sensible defaults. We do this once so the rest of the
     * lifecycle is as cheap as possible.
     */
    private void init(Context context, @Nullable AttributeSet attrs) {
        if (attrs != null) {
            TypedArray a = context.obtainStyledAttributes(attrs, R.styleable.FelicityLineLyricsView);
            singleLine = a.getBoolean(R.styleable.FelicityLineLyricsView_lrcSingleLine, singleLine);
            
            int ellipsizeValue = a.getInt(R.styleable.FelicityLineLyricsView_lrcEllipsize, 3);
            switch (ellipsizeValue) {
                case 1:
                    ellipsize = TextUtils.TruncateAt.START;
                    break;
                case 2:
                    ellipsize = TextUtils.TruncateAt.MIDDLE;
                    break;
                case 3:
                    ellipsize = TextUtils.TruncateAt.END;
                    break;
                case 4:
                    ellipsize = TextUtils.TruncateAt.MARQUEE;
                    break;
            }
            
            int alignmentValue = a.getInt(R.styleable.FelicityLineLyricsView_lrcTextAlignment, 1);
            switch (alignmentValue) {
                case 0:
                    textAlignment = Layout.Alignment.ALIGN_NORMAL;
                    break;
                case 1:
                    textAlignment = Layout.Alignment.ALIGN_CENTER;
                    break;
                case 2:
                    textAlignment = Layout.Alignment.ALIGN_OPPOSITE;
                    break;
            }
            showQuoteLine = a.getBoolean(R.styleable.FelicityLineLyricsView_lrcShowQuoteLine, showQuoteLine);
            a.recycle();
        }
        
        float textSizePx = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP,
                DEFAULT_TEXT_SIZE_SP,
                context.getResources().getDisplayMetrics());
        textPaint.setTextSize(textSizePx);
        textPaint.setColor(highlightColor);
        if (!isInEditMode()) {
            textPaint.setTypeface(TypeFace.INSTANCE.getBoldTypeFace(context));
        }
        pillFillPaint.setStyle(Paint.Style.FILL);
        
        pillStrokePaint.setStyle(Paint.Style.STROKE);
        pillStrokePaint.setStrokeWidth(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, 1f,
                context.getResources().getDisplayMetrics()));
        pillStrokePaint.setStrokeJoin(Paint.Join.ROUND);
        pillStrokePaint.setStrokeCap(Paint.Cap.ROUND);
        
        quoteLineWidth = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 4f, context.getResources().getDisplayMetrics());
        quoteLineMargin = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 12f, context.getResources().getDisplayMetrics());
        quoteLinePaint.setStyle(Paint.Style.FILL);
    }
    
    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (!isInEditMode()) {
            // Sign up for theme changes so we stay in sync with the rest of the app
            ThemeManager.INSTANCE.addListener(this);
            // Apply the current theme right away so the first draw looks correct
            highlightColor = ThemeManager.INSTANCE.getTheme().getTextViewTheme().getPrimaryTextColor();
            normalColor = ThemeManager.INSTANCE.getTheme().getTextViewTheme().getSecondaryTextColor();
            accentColor = ThemeManager.INSTANCE.getAccent().getPrimaryAccentColor();
            secondaryAccentColor = ThemeManager.INSTANCE.getAccent().getSecondaryAccentColor();
            applyBackgroundAlpha();
        }
        invalidateCache();
    }
    
    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        // Clean up so we don't leak memory or receive callbacks after we're gone
        ThemeManager.INSTANCE.removeListener(this);
    }
    
    @Override
    public void onThemeChanged(@NonNull Theme theme, boolean animate) {
        // The user switched themes — grab the new primary text color and repaint
        highlightColor = theme.getTextViewTheme().getPrimaryTextColor();
        normalColor = theme.getTextViewTheme().getSecondaryTextColor();
        applyBackgroundAlpha();
        invalidateCache();
        invalidate();
    }
    
    @Override
    public void onAccentChanged(@NonNull Accent accent) {
        // The accent color is used for word-by-word highlights, so update it here
        accentColor = accent.getPrimaryAccentColor();
        secondaryAccentColor = accent.getSecondaryAccentColor();
        applyBackgroundAlpha();
        invalidateCache();
        invalidate();
    }
    
    /**
     * Loads a full set of lyrics. Call this whenever you have a new song, or pass
     * {@code null} to clear the view back to its empty state.
     *
     * @param lrcData the parsed lyrics, or null to clear
     */
    public void setLrcData(@Nullable LrcData lrcData) {
        this.lrcData = lrcData;
        currentLineIndex = -1;
        currentWordIndex = -1;
        invalidateCache();
        requestLayout();
        invalidate();
    }
    
    /**
     * Convenience overload that loads lyrics and immediately seeks to the given position.
     * Handy when you're resuming playback mid-song.
     *
     * @param lrcData           the parsed lyrics, or null to clear
     * @param initialPositionMs the playback position to jump to right away
     */
    public void setLrcData(@Nullable LrcData lrcData, long initialPositionMs) {
        setLrcData(lrcData);
        updateTime(initialPositionMs);
    }
    
    /**
     * Tell the view what time the song is at right now. Call this frequently
     * (e.g. from a playback callback) — the view only redraws when the visible
     * content actually changes, so there's no wasted work.
     *
     * @param positionMs current playback position in milliseconds
     */
    public void updateTime(long positionMs) {
        if (lrcData == null || lrcData.isEmpty()) {
            return;
        }
        
        int newLineIndex = findCurrentLineIndex(positionMs);
        int newWordIndex = -1;
        
        if (newLineIndex >= 0) {
            LrcEntry entry = lrcData.getEntries().get(newLineIndex);
            if (entry.hasWordSync()) {
                newWordIndex = findCurrentWordIndex(entry, positionMs);
            }
        }
        
        // Only do any work if something actually changed
        if (newLineIndex != currentLineIndex || newWordIndex != currentWordIndex) {
            boolean lineChanged = newLineIndex != currentLineIndex;
            currentLineIndex = newLineIndex;
            currentWordIndex = newWordIndex;
            // When the line itself changes the text content may wrap differently,
            // so we need a full remeasure — not just a redraw.
            if (lineChanged) {
                invalidateCache();
                requestLayout();
            }
            invalidate();
        }
    }
    
    public void reset() {
        currentLineIndex = -1;
        currentWordIndex = -1;
        invalidateCache();
        requestLayout();
        invalidate();
    }
    
    public void clear() {
        setLrcData(null);
        reset();
    }
    
    private float getStartOffset() {
        return showQuoteLine ? (quoteLineWidth + quoteLineMargin) : 0f;
    }
    
    /**
     * Scans the lyric entries to find which line is active at {@code positionMs}.
     * We stop as soon as we find an entry that's in the future — since the list is
     * sorted, everything after that point can be skipped.
     */
    private int findCurrentLineIndex(long positionMs) {
        List <LrcEntry> entries = lrcData.getEntries();
        int result = -1;
        for (int i = 0; i < entries.size(); i++) {
            LrcEntry entry = entries.get(i);
            if (entry.getTimeInMillis() <= positionMs) {
                // If the previous entry was word-synced, ignore any non-word-synced parallel lines
                // (like unmerged translations) that start while the word-synced line is still singing.
                if (result >= 0 && !entry.hasWordSync()) {
                    LrcEntry prevEntry = entries.get(result);
                    if (prevEntry.hasWordSync()) {
                        List <WordEntry> prevWords = prevEntry.getWords();
                        if (!prevWords.isEmpty()) {
                            long prevEndMs = prevWords.get(prevWords.size() - 1).getEndMs();
                            if (entry.getTimeInMillis() < prevEndMs) {
                                continue;
                            }
                        }
                    }
                }
                result = i;
            } else {
                break;
            }
        }
        return result;
    }
    
    /**
     * Within a word-synced line, finds which word is currently being sung.
     * Returns -1 if no word has started yet.
     */
    private int findCurrentWordIndex(@NonNull LrcEntry entry, long positionMs) {
        List <WordEntry> words = entry.getWords();
        int result = -1;
        for (int i = 0; i < words.size(); i++) {
            if (words.get(i).getStartMs() <= positionMs) {
                result = i;
            } else {
                break;
            }
        }
        return result;
    }
    
    /**
     * Whether the text has any strongly LTR or RTL character. Symbols, digits,
     * punctuation and emoji don't count.
     */
    private boolean hasStrongDirection(@NonNull CharSequence text) {
        for (int i = 0; i < text.length(); ) {
            int codePoint = Character.codePointAt(text, i);
            byte direction = Character.getDirectionality(codePoint);
            if (direction == Character.DIRECTIONALITY_LEFT_TO_RIGHT
                    || direction == Character.DIRECTIONALITY_RIGHT_TO_LEFT
                    || direction == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC) {
                return true;
            }
            i += Character.charCount(codePoint);
        }
        return false;
    }
    
    /**
     * RTL if most of the directional letters are RTL. A tie goes to the first one, and
     * text without any keeps the previous line's direction.
     */
    private boolean isMostlyRtl(@NonNull CharSequence text, int start, int count) {
        int balance = 0; // RTL letters minus LTR letters
        boolean firstIsRtl = lastLineRtl;
        boolean foundFirst = false;
        for (int i = start; i < start + count; ) {
            int codePoint = Character.codePointAt(text, i);
            i += Character.charCount(codePoint);
            byte direction = Character.getDirectionality(codePoint);
            boolean rtl = direction == Character.DIRECTIONALITY_RIGHT_TO_LEFT
                    || direction == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC;
            if (rtl || direction == Character.DIRECTIONALITY_LEFT_TO_RIGHT) {
                balance += rtl ? 1 : -1;
                if (!foundFirst) {
                    firstIsRtl = rtl;
                    foundFirst = true;
                }
            }
        }
        return balance == 0 ? firstIsRtl : balance > 0;
    }
    
    private void updateRtlState(boolean isRtl) {
        float targetProgress = isRtl ? 1f : 0f;
        if (rtlProgress < 0) {
            rtlProgress = targetProgress;
        } else if (rtlProgress != targetProgress) {
            if (rtlAnimator != null && rtlAnimator.isRunning()) {
                rtlAnimator.cancel();
            }
            
            rtlAnimator = ValueAnimator.ofFloat(rtlProgress, targetProgress);
            rtlAnimator.setDuration(1000); // Slightly longer for the droplet effect to be visible
            rtlAnimator.setInterpolator(new DecelerateInterpolator(3F));
            rtlAnimator.addUpdateListener(animation -> {
                rtlProgress = (float) animation.getAnimatedValue();
                invalidate();
            });
            
            rtlAnimator.start();
        }
    }
    
    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = MeasureSpec.getSize(widthMeasureSpec);
        int resolvedWidth = resolveSize(width, widthMeasureSpec);
        int contentWidth = resolvedWidth - getPaddingLeft() - getPaddingRight();
        contentWidth -= (int) getStartOffset();
        
        // We need to know how tall the actual text will be, so we build a temporary
        // layout using the resolved width. This accounts for line wrapping properly —
        // a two-line lyric really does need twice the height, no surprises.
        int textHeight;
        if (contentWidth > 0) {
            CharSequence text = buildDisplayText();
            if (TextUtils.isEmpty(text)) {
                text = TextUtils.isEmpty(DEFAULT_EMPTY_TEXT) ? " " : DEFAULT_EMPTY_TEXT;
            }
            
            StaticLayout measureLayout = createStaticLayout(text, contentWidth);
            textHeight = measureLayout.getHeight();
        } else {
            // No width yet — fall back to a single-line estimate so we're not zero-height
            android.graphics.Paint.FontMetrics fm = textPaint.getFontMetrics();
            textHeight = (int) Math.ceil(fm.descent - fm.ascent);
        }
        
        int desiredHeight = textHeight + getPaddingTop() + getPaddingBottom();
        int resolvedHeight = resolveSize(desiredHeight, heightMeasureSpec);
        setMeasuredDimension(resolvedWidth, resolvedHeight);
    }
    
    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);
        
        StaticLayout layout = getOrBuildLayout();
        if (layout == null) {
            return; // Nothing to draw — stay invisible
        }
        
        int width = getWidth();
        int height = getHeight();
        int contentWidth = width - getPaddingLeft() - getPaddingRight();
        float leftOffset = getStartOffset();
        boolean isRtl = layout.getParagraphDirection(0) == Layout.DIR_RIGHT_TO_LEFT;
        
        if (rtlProgress < 0) {
            rtlProgress = isRtl ? 1f : 0f;
        }
        
        // Draw the background rectangle sized to match only the actual text width,
        // not the full screen. Nobody wants a thick colored bar stretching edge-to-edge
        // when the lyric is just a short phrase.
        if (showBackground) {
            float themeRadius = isInEditMode()
                    ? TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 8f,
                    getResources().getDisplayMetrics())
                    : AppearancePreferences.INSTANCE.getCornerRadius();
            
            // Find the widest line in the layout so the background fits snugly
            float maxLineWidth = 0f;
            for (int i = 0; i < layout.getLineCount(); i++) {
                maxLineWidth = Math.max(maxLineWidth, layout.getLineWidth(i));
            }
            
            // Clamp to the available content width so it never overflows the view
            float availableWidth = contentWidth - leftOffset;
            float bgWidth = Math.min(maxLineWidth, availableWidth);
            
            // Center the background horizontally within the padded area
            float left;
            float right;
            boolean isLeftAligned = (textAlignment == Layout.Alignment.ALIGN_NORMAL && !isRtl) ||
                    (textAlignment == Layout.Alignment.ALIGN_OPPOSITE && isRtl);
            boolean isRightAligned = (textAlignment == Layout.Alignment.ALIGN_NORMAL && isRtl) ||
                    (textAlignment == Layout.Alignment.ALIGN_OPPOSITE && !isRtl);
            
            float startX = getPaddingLeft() + leftOffset * (1f - rtlProgress);
            
            if (isLeftAligned) {
                left = startX;
                right = left + bgWidth;
            } else if (isRightAligned) {
                right = startX + availableWidth;
                left = right - bgWidth;
            } else {
                float centerX = startX + availableWidth / 2f;
                float halfBgWidth = bgWidth / 2f;
                left = centerX - halfBgWidth;
                right = centerX + halfBgWidth;
            }
            
            // Add a little extra padding so the background box doesn't tightly hug the text
            float horizontalPadding = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP, 8f,
                    getResources().getDisplayMetrics());
            float verticalPadding = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP, 3f,
                    getResources().getDisplayMetrics());
            
            pillRect.set(
                    left - horizontalPadding,
                    getPaddingTop() - verticalPadding,
                    right + horizontalPadding,
                    height - getPaddingBottom() + verticalPadding);
            
            canvas.drawRoundRect(pillRect, themeRadius, themeRadius, pillFillPaint);
            canvas.drawRoundRect(pillRect, themeRadius, themeRadius, pillStrokePaint);
        }
        
        // Center the text vertically within the padded content area
        float contentHeight = height - getPaddingTop() - getPaddingBottom();
        float textHeight = layout.getHeight();
        float textTop = getPaddingTop() + (contentHeight - textHeight) / 2f;
        
        // Draw Quote Line
        if (showQuoteLine) {
            quoteLinePaint.setColor(accentColor);
            
            float targetLineLeftLtr = getPaddingLeft();
            float targetLineLeftRtl = width - getPaddingRight() - quoteLineWidth;
            float distance = targetLineLeftRtl - targetLineLeftLtr;
            
            // Horizontal movement is now a direct smooth translation
            float lineLeft = targetLineLeftLtr + distance * rtlProgress;
            float lineRight = lineLeft + quoteLineWidth;
            
            // Vertical shrink: it shrinks as it moves across the middle, creating a squishing effect
            // Math.sin(rtlProgress * Math.PI) goes from 0 (at edges) to 1 (in the middle)
            float shrinkAmount = (float) Math.sin(rtlProgress * Math.PI) * 0.5f; // Shrinks up to 50%
            float currentScale = 1f - shrinkAmount;
            
            float centerY = textTop + textHeight / 2f;
            float currentHeight = textHeight * currentScale;
            float lineTop = centerY - currentHeight / 2f;
            float lineBottom = centerY + currentHeight / 2f;
            
            float cornerRadius = Math.min(quoteLineWidth / 2f, currentHeight / 2f);
            canvas.drawRoundRect(
                    lineLeft,
                    lineTop,
                    lineRight,
                    lineBottom,
                    cornerRadius,
                    cornerRadius,
                    quoteLinePaint);
        }
        
        // The layout handles horizontal alignment internally (including RTL),
        // so we just need to drop down to the right vertical position.
        canvas.save();
        float textTranslateX = getPaddingLeft() + leftOffset * (1f - rtlProgress);
        canvas.translate(textTranslateX, textTop);
        layout.draw(canvas);
        canvas.restore();
    }
    
    /**
     * Returns the cached layout if it's still valid, or builds a new one if the
     * line or word has changed. Building a {@link StaticLayout} is relatively
     * expensive so we only do it when the content actually changes.
     */
    @Nullable
    private StaticLayout getOrBuildLayout() {
        if (cachedLayout != null
                && cachedLineIndex == currentLineIndex
                && cachedWordIndex == currentWordIndex) {
            return cachedLayout;
        }
        
        cachedLayout = buildLayout();
        cachedLineIndex = currentLineIndex;
        cachedWordIndex = currentWordIndex;
        
        // Lines without a direction of their own (empty, "♪", etc.) leave the quote line
        // where it is until the next directional line arrives
        if (cachedLayout != null && cachedLayout.getLineCount() > 0
                && hasStrongDirection(cachedLayout.getText())) {
            boolean isRtl = cachedLayout.getParagraphDirection(0) == Layout.DIR_RIGHT_TO_LEFT;
            
            lastLineRtl = isRtl;
            
            // Post the animation start so we don't start it directly inside onDraw
            post(() -> updateRtlState(isRtl));
        }
        
        return cachedLayout;
    }
    
    /**
     * Builds a fresh {@link StaticLayout} for whatever the view needs to show right now.
     * Returns null when there's genuinely nothing to display, so {@link #onDraw} can
     * skip the draw call entirely without doing any extra work.
     */
    @Nullable
    private StaticLayout buildLayout() {
        int width = getWidth();
        int contentWidth = width - getPaddingLeft() - getPaddingRight();
        contentWidth -= (int) getStartOffset();
        if (contentWidth <= 0) {
            return null; // We'll be called again once the view is properly laid out
        }
        
        CharSequence text = buildDisplayText();
        
        if (TextUtils.isEmpty(text)) {
            if (TextUtils.isEmpty(DEFAULT_EMPTY_TEXT)) {
                return null;
            }
            // Use the dimmer normal color for the fallback text — it's not important enough
            // to fight for attention with the album art
            textPaint.setColor(getUnsungWordColor());
            text = DEFAULT_EMPTY_TEXT;
        }
        
        return createStaticLayout(text, contentWidth);
    }
    
    /**
     * Builds a {@link StaticLayout} with consistent single-line, newline-flattening,
     * and ellipsize handling across both {@link #onMeasure} and {@link #onDraw}.
     */
    private StaticLayout createStaticLayout(@NonNull CharSequence text, int contentWidth) {
        CharSequence layoutText = singleLine ? flattenToSingleLine(text) : text;
        TextUtils.TruncateAt effectiveEllipsize = null;
        
        if (singleLine) {
            // StaticLayout ignores setMaxLines(1) within a paragraph if ellipsize is null or MARQUEE.
            effectiveEllipsize = (ellipsize == null || ellipsize == TextUtils.TruncateAt.MARQUEE)
                    ? TextUtils.TruncateAt.END
                    : ellipsize;
            layoutText = TextUtils.ellipsize(layoutText, textPaint, contentWidth, effectiveEllipsize);
        }
        
        // Let Android detect the text direction automatically. It handles Arabic, Hebrew,
        // mixed scripts, and everything in between — we just stay out of the way.
        // Pick the direction from the whole paragraph rather than its first letter, so one
        // English word at the start doesn't flip an Urdu line
        StaticLayout.Builder builder = StaticLayout.Builder
                .obtain(layoutText, 0, layoutText.length(), textPaint, contentWidth)
                .setAlignment(textAlignment)
                .setTextDirection(majorityDirection)
                .setIncludePad(false);
        
        if (singleLine) {
            builder.setMaxLines(1);
            builder.setEllipsizedWidth(contentWidth);
            builder.setEllipsize(effectiveEllipsize);
        } else {
            builder.setMaxLines(Integer.MAX_VALUE);
            builder.setEllipsize(null);
        }
        
        return builder.build();
    }
    
    /**
     * Replaces embedded line breaks with spaces so multi-line LRC entries stay on
     * a single line without stripping word-sync color spans.
     */
    private CharSequence flattenToSingleLine(@NonNull CharSequence text) {
        if (TextUtils.indexOf(text, '\n') < 0 && TextUtils.indexOf(text, '\r') < 0) {
            return text;
        }
        SpannableStringBuilder ssb = new SpannableStringBuilder(text);
        for (int i = 0; i < ssb.length(); i++) {
            char c = ssb.charAt(i);
            if (c == '\r') {
                if (i + 1 < ssb.length() && ssb.charAt(i + 1) == '\n') {
                    ssb.replace(i, i + 2, " ");
                } else {
                    ssb.replace(i, i + 1, " ");
                }
            } else if (c == '\n') {
                ssb.replace(i, i + 1, " ");
            }
        }
        return ssb;
    }
    
    /**
     * Assembles the text (and optional color spans) for the current moment in the song.
     *
     * <p>For plain LRC, the whole line is returned in the theme's primary text color.
     * For word-by-word LRC, sung words are highlighted using the accent color so the
     * active word really stands out — like a tiny karaoke prompt right on the album art.</p>
     */
    @Nullable
    private CharSequence buildDisplayText() {
        if (lrcData == null) {
            return null;
        }
        
        if (lrcData.isEmpty()) {
            textPaint.setColor(getUnsungWordColor());
            return getContext().getString(R.string.no_lyrics_found);
        }
        
        if (currentLineIndex < 0) {
            return null;
        }
        
        LrcEntry entry = lrcData.getEntries().get(currentLineIndex);
        
        if (!entry.hasWordSync()) {
            // Plain line mode — use the theme's primary text color, nothing fancy
            textPaint.setColor(getLineColor());
            String text = entry.getText();
            return text.trim().isEmpty() ? DEFAULT_EMPTY_TEXT : text;
        }
        
        List <WordEntry> words = entry.getWords();
        if (words.isEmpty()) {
            textPaint.setColor(getLineColor());
            String text = entry.getText();
            return text.trim().isEmpty() ? DEFAULT_EMPTY_TEXT : text;
        }
        
        if (entry.getText().trim().isEmpty()) {
            textPaint.setColor(getLineColor());
            return DEFAULT_EMPTY_TEXT;
        }
        
        @ColorInt int sungColor = getSungWordColor();
        @ColorInt int unsungColor = getUnsungWordColor();
        
        // Word-by-word karaoke mode — sung words get the accent color, upcoming
        // words stay dimmer so the active word is impossible to miss
        SpannableStringBuilder builder = new SpannableStringBuilder();
        for (int i = 0; i < words.size(); i++) {
            String wordText = words.get(i).getText();
            int start = builder.length();
            builder.append(wordText);
            int end = builder.length();
            
            @ColorInt int color = (i <= currentWordIndex) ? sungColor : unsungColor;
            builder.setSpan(new ForegroundColorSpan(color), start, end,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        
        textPaint.setColor(sungColor);
        return builder;
    }
    
    /**
     * The fill drawn behind the text when the background is on.
     */
    @ColorInt
    private int getBackgroundFillColor() {
        return pillFillPaint.getColor();
    }
    
    /**
     * Picks black or white, whichever reads better on the background fill. The accent
     * fill can be light or dark depending on the theme, so the theme's text color
     * (white in dark mode) can't be trusted to be readable on it.
     */
    @ColorInt
    private int getOnBackgroundColor() {
        int fill = ColorUtils.setAlphaComponent(getBackgroundFillColor(), 255);
        return ColorUtils.calculateLuminance(fill) > 0.5 ? Color.BLACK : Color.WHITE;
    }
    
    @ColorInt
    private int getLineColor() {
        return showBackground ? getOnBackgroundColor() : highlightColor;
    }
    
    @ColorInt
    private int getSungWordColor() {
        return showBackground ? getOnBackgroundColor() : accentColor;
    }
    
    @ColorInt
    private int getUnsungWordColor() {
        return showBackground
                ? ColorUtils.setAlphaComponent(getOnBackgroundColor(), 140)
                : normalColor;
    }
    
    /**
     * Marks the cached layout as stale so the next draw rebuilds it from scratch.
     */
    private void invalidateCache() {
        cachedLayout = null;
        cachedLineIndex = Integer.MIN_VALUE;
        cachedWordIndex = Integer.MIN_VALUE;
    }
    
    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        // If the width changed, the text might reflow, so we need a fresh layout
        invalidateCache();
    }
    
    /**
     * Sets the text size in SP. The layout is rebuilt on the next draw automatically.
     *
     * @param textSizeSp the desired text size in scale-independent pixels
     */
    public void setTextSizeSp(float textSizeSp) {
        float px = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP,
                textSizeSp,
                getResources().getDisplayMetrics()
                                            );
        textPaint.setTextSize(px);
        invalidateCache();
        // Height might change too, so ask the parent to re-measure us
        requestLayout();
        invalidate();
    }
    
    /**
     * Overrides the color used for words that haven't been sung yet. The default is a
     * semi-transparent white which looks good over most album art without being too noisy.
     *
     * @param color the color as an ARGB integer
     */
    public void setNormalColor(@ColorInt int color) {
        this.normalColor = color;
        invalidateCache();
        invalidate();
    }
    
    /**
     * Manually overrides the highlight color. Normally this is pulled from the theme
     * automatically, but you can call this if you need a custom color for a specific screen.
     *
     * @param color the color as an ARGB integer
     */
    public void setHighlightColor(@ColorInt int color) {
        this.highlightColor = color;
        applyBackgroundAlpha();
        invalidateCache();
        invalidate();
    }
    
    /**
     * Turns the background rectangle on or off. When on, a filled rounded rectangle is
     * drawn behind the lyrics text using the theme's highlight color. This helps when
     * album art contrast is unpredictable — the background ensures the text is always
     * readable regardless of what's behind it.
     *
     * @param show true to show the background, false to hide it (default is false)
     */
    public void setShowBackground(boolean show) {
        this.showBackground = show;
        invalidateCache();
        invalidate();
    }
    
    public boolean isSingleLine() {
        return singleLine;
    }
    
    public void setShowQuoteLine(boolean showQuoteLine) {
        if (this.showQuoteLine != showQuoteLine) {
            this.showQuoteLine = showQuoteLine;
            invalidateCache();
            requestLayout();
            invalidate();
        }
    }
    
    public boolean isShowQuoteLine() {
        return showQuoteLine;
    }
    
    public void setSingleLine(boolean singleLine) {
        if (this.singleLine != singleLine) {
            this.singleLine = singleLine;
            invalidateCache();
            requestLayout();
            invalidate();
        }
    }
    
    public TextUtils.TruncateAt getEllipsize() {
        return ellipsize;
    }
    
    public void setEllipsize(TextUtils.TruncateAt ellipsize) {
        if (this.ellipsize != ellipsize) {
            this.ellipsize = ellipsize;
            invalidateCache();
            requestLayout();
            invalidate();
        }
    }
    
    public Layout.Alignment getLrcTextAlignment() {
        return textAlignment;
    }
    
    public void setLrcTextAlignment(Layout.Alignment textAlignment) {
        if (this.textAlignment != textAlignment) {
            this.textAlignment = textAlignment;
            invalidateCache();
            requestLayout();
            invalidate();
        }
    }
    
    /**
     * Applies the current background alpha to the background paint. We use
     * 90% alpha for the fill and 100% for the stroke to match the standard
     * lyric highlight design over album art.
     */
    private void applyBackgroundAlpha() {
        pillFillPaint.setColor(secondaryAccentColor);
        pillFillPaint.setAlpha(Math.round(255 * 0.9f));
        
        pillStrokePaint.setColor(accentColor);
        pillStrokePaint.setAlpha(255);
    }
}
