package app.simple.felicity.decorations.padding;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.TypedArray;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.util.AttributeSet;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.core.view.ViewCompat;
import androidx.dynamicanimation.animation.DynamicAnimation;
import androidx.dynamicanimation.animation.FloatValueHolder;
import androidx.dynamicanimation.animation.SpringAnimation;
import androidx.dynamicanimation.animation.SpringForce;
import app.simple.felicity.decoration.R;
import app.simple.felicity.decorations.theme.ThemeNestedScrollView;
import app.simple.felicity.preferences.AccessibilityPreferences;
import app.simple.felicity.theme.managers.ThemeManager;

public class PaddingAwareNestedScrollView extends ThemeNestedScrollView implements SharedPreferences.OnSharedPreferenceChangeListener {
    
    private static final float ARMED_SCALE = 1.12f;
    
    private boolean statusPaddingRequired = true;
    private boolean navigationPaddingRequired = true;
    
    private boolean isOverscrollingTop = false;
    private float topOverscrollProgress = 0f;
    private Drawable searchIcon;
    private Paint circlePaint;
    private final RectF arcRect = new RectF();
    
    private boolean isDismissing = false;
    private float lastActiveProgress = 0f;
    private float lastActiveGap = 0f;
    private float dismissStartProgress = 0f;
    private float dismissStartGap = 0f;
    private float dismissProgress = 0f;
    
    private boolean isCircleFull = false;
    private float iconScale = 1f;
    private final FloatValueHolder iconScaleHolder = new FloatValueHolder(1f);
    private SpringAnimation iconBounceSpring;
    
    public void setOverscrollingTop(boolean value) {
        if (this.isOverscrollingTop != value) {
            this.isOverscrollingTop = value;
            if (value) {
                isDismissing = false;
            } else {
                float gap = getChildCount() > 0 ? getChildAt(0).getTranslationY() : 0f;
                float startProgress = topOverscrollProgress > 0f ? topOverscrollProgress : lastActiveProgress;
                if (startProgress > 0f && gap > 0.5f) {
                    isDismissing = true;
                    dismissStartProgress = startProgress;
                    dismissStartGap = Math.max(lastActiveGap, gap);
                    dismissProgress = startProgress;
                    updateBounceState(false);
                } else {
                    finishDismiss();
                }
            }
            invalidate();
        }
    }
    
    public void setTopOverscrollProgress(float progress) {
        if (this.topOverscrollProgress != progress) {
            this.topOverscrollProgress = progress;
            invalidate();
        }
    }
    
    /**
     * Any extra bottom padding (in pixels) that an outside caller — like the floating
     * mini-player — needs to reserve at the bottom of this scroll view. This value is
     * baked into every insets callback so it survives the system re-dispatching window
     * insets (e.g. when the fragment becomes visible again after navigating back to it).
     * <p>
     * Use {@link #setExtraBottomPadding(int)} to update this value; it automatically
     * triggers a fresh insets pass so the new padding takes effect right away.
     */
    private int extraBottomPadding = 0;
    
    public PaddingAwareNestedScrollView(@NonNull Context context) {
        super(context);
        init(null);
    }
    
    public PaddingAwareNestedScrollView(@NonNull Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        init(attrs);
    }
    
    private void init(AttributeSet attrs) {
        iconBounceSpring = new SpringAnimation(iconScaleHolder);
        iconBounceSpring.setMinimumVisibleChange(DynamicAnimation.MIN_VISIBLE_CHANGE_SCALE);
        SpringForce springForce = new SpringForce(1f);
        springForce.setStiffness(500f);
        springForce.setDampingRatio(0.35f);
        iconBounceSpring.setSpring(springForce);
        iconBounceSpring.addUpdateListener((animation, value, velocity) -> {
            iconScale = value;
            invalidate();
        });
        
        searchIcon = ContextCompat.getDrawable(getContext(), R.drawable.ic_search);
        if (searchIcon != null) {
            searchIcon = searchIcon.mutate();
            searchIcon.setTint(ThemeManager.INSTANCE.getAccent().getSecondaryAccentColor());
        }
        
        try (TypedArray typedArray = getContext().obtainStyledAttributes(attrs, R.styleable.PaddingAwareNestedScrollView)) {
            statusPaddingRequired = typedArray.getBoolean(R.styleable.PaddingAwareNestedScrollView_statusPaddingRequired, true);
            navigationPaddingRequired = typedArray.getBoolean(R.styleable.PaddingAwareNestedScrollView_navigationPaddingRequired, true);
            
            Utils.applySystemBarPadding(this, statusPaddingRequired, navigationPaddingRequired, () -> extraBottomPadding);
        }
        
        if (isInEditMode()) {
            return;
        }
    }
    
    /**
     * Returns the extra bottom padding currently reserved by external callers.
     */
    public int getExtraBottomPadding() {
        return extraBottomPadding;
    }
    
    /**
     * Sets extra bottom padding that is added on top of whatever the system bar insets
     * contribute. This is the right way for the mini-player (or anything else) to add
     * footer spacing here — it won't get wiped out the next time the OS fires a fresh
     * insets event.
     * <p>
     * Calling this automatically requests a new insets pass so the change shows up
     * immediately without waiting for the next system event.
     *
     * @param padding extra padding in pixels, or 0 to clear it
     */
    public void setExtraBottomPadding(int padding) {
        if (extraBottomPadding != padding) {
            extraBottomPadding = padding;
            // Re-trigger the insets listener so our new extra padding is applied right away.
            ViewCompat.requestApplyInsets(this);
        }
    }
    
    @Override
    public void onSharedPreferenceChanged(SharedPreferences sharedPreferences, String key) {
    
    }
    
    @Override
    public void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (!isInEditMode()) {
            app.simple.felicity.manager.SharedPreferences.INSTANCE.getSharedPreferences().registerOnSharedPreferenceChangeListener(this);
        }
    }
    
    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        finishDismiss();
        app.simple.felicity.manager.SharedPreferences.INSTANCE.getSharedPreferences().unregisterOnSharedPreferenceChangeListener(this);
    }
    
    @Override
    protected void dispatchDraw(@NonNull Canvas canvas) {
        super.dispatchDraw(canvas);
        
        if (getChildCount() == 0) {
            finishDismiss();
            return;
        }
        
        float gap = getChildAt(0).getTranslationY();
        float displayProgress;
        
        if (isOverscrollingTop) {
            isDismissing = false;
            if (topOverscrollProgress <= 0f || gap <= 0f) {
                lastActiveProgress = 0f;
                lastActiveGap = 0f;
                resetBounce();
                return;
            }
            
            lastActiveProgress = topOverscrollProgress;
            lastActiveGap = gap;
            displayProgress = topOverscrollProgress;
            updateBounceState(topOverscrollProgress >= 1f);
        } else {
            if (!isDismissing || gap <= 0.5f || dismissStartGap <= 0f) {
                finishDismiss();
                return;
            }
            
            float ratio = Math.max(0f, Math.min(1f, gap / dismissStartGap));
            dismissProgress = Math.min(dismissProgress, dismissStartProgress * ratio);
            if (dismissProgress <= 0.005f) {
                finishDismiss();
                return;
            }
            
            displayProgress = dismissProgress;
        }
        
        drawSearchIndicator(canvas, gap, displayProgress);
    }
    
    private void drawSearchIndicator(@NonNull Canvas canvas, float gap, float progress) {
        if (searchIcon == null) {
            return;
        }
        
        float density = getResources().getDisplayMetrics().density;
        int alpha = Math.max(0, Math.min(255, (int) (progress * 255)));
        searchIcon.setAlpha(alpha);
        
        int iconSize = (int) (24 * density);
        int left = (getWidth() - iconSize) / 2;
        int top = (int) (getScrollY() + getPaddingTop() + (gap - iconSize) / 2f);
        float cx = left + iconSize / 2f;
        float cy = top + iconSize / 2f;
        
        canvas.save();
        canvas.scale(iconScale, iconScale, cx, cy);
        searchIcon.setBounds(left, top, left + iconSize, top + iconSize);
        searchIcon.draw(canvas);
        canvas.restore();
        
        if (circlePaint == null) {
            circlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            circlePaint.setStyle(Paint.Style.STROKE);
            circlePaint.setStrokeWidth(2f * density);
            circlePaint.setColor(ThemeManager.INSTANCE.getAccent().getSecondaryAccentColor());
            circlePaint.setStrokeCap(Paint.Cap.ROUND);
        }
        
        float radius = iconSize / 2f + 8f * density;
        circlePaint.setAlpha(alpha);
        arcRect.set(cx - radius, cy - radius, cx + radius, cy + radius);
        canvas.drawArc(arcRect, -90f, progress * 360f, false, circlePaint);
    }
    
    private void updateBounceState(boolean isFull) {
        if (isFull == isCircleFull) {
            return;
        }
        isCircleFull = isFull;
        
        if (AccessibilityPreferences.INSTANCE.isAnimationReduced()) {
            if (iconBounceSpring != null) {
                iconBounceSpring.cancel();
            }
            iconScale = isFull ? ARMED_SCALE : 1f;
            iconScaleHolder.setValue(iconScale);
            return;
        }
        
        if (iconBounceSpring == null) {
            return;
        }
        
        if (isFull) {
            iconBounceSpring.cancel();
            iconScaleHolder.setValue(iconScale);
            iconBounceSpring.setStartVelocity(4f);
            iconBounceSpring.animateToFinalPosition(ARMED_SCALE);
        } else {
            iconBounceSpring.animateToFinalPosition(1f);
        }
    }
    
    private void finishDismiss() {
        isDismissing = false;
        lastActiveProgress = 0f;
        lastActiveGap = 0f;
        dismissStartProgress = 0f;
        dismissStartGap = 0f;
        dismissProgress = 0f;
        resetBounce();
    }
    
    private void resetBounce() {
        if (!isCircleFull && iconScale == 1f && (iconBounceSpring == null || !iconBounceSpring.isRunning())) {
            return;
        }
        isCircleFull = false;
        if (iconBounceSpring != null) {
            iconBounceSpring.cancel();
        }
        iconScale = 1f;
        iconScaleHolder.setValue(1f);
    }
}