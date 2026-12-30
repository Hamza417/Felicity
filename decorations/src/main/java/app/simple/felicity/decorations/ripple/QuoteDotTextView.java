package app.simple.felicity.decorations.ripple;

import android.content.Context;
import android.content.res.TypedArray;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.Gravity;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import app.simple.felicity.decoration.R;
import app.simple.felicity.theme.managers.ThemeManager;
import app.simple.felicity.theme.models.Accent;

public class QuoteDotTextView extends DynamicRippleTextView {
    
    private static final int MODE_NONE = 0;
    private static final int MODE_QUOTE = 1;
    private static final int MODE_DOT = 2;
    
    private int quoteDotMode = MODE_NONE;
    private float quoteLineWidth;
    private float quoteLineMargin;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    
    public QuoteDotTextView(@NonNull Context context) {
        this(context, null);
    }
    
    public QuoteDotTextView(@NonNull Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }
    
    public QuoteDotTextView(@NonNull Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init(context, attrs);
    }
    
    private void init(Context context, AttributeSet attrs) {
        if (attrs != null) {
            TypedArray a = context.obtainStyledAttributes(attrs, R.styleable.QuoteDotTextView);
            quoteDotMode = a.getInt(R.styleable.QuoteDotTextView_quoteDotMode, MODE_NONE);
            a.recycle();
        }
        
        quoteLineWidth = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 4f, context.getResources().getDisplayMetrics());
        quoteLineMargin = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 12f, context.getResources().getDisplayMetrics());
        
        paint.setStyle(Paint.Style.FILL);
        if (!isInEditMode()) {
            paint.setColor(ThemeManager.INSTANCE.getAccent().getPrimaryAccentColor());
        } else {
            paint.setColor(0xFF00FF00); // Dummy color for edit mode
        }
    }
    
    @Override
    public void onAccentChanged(@NonNull Accent accent) {
        super.onAccentChanged(accent);
        paint.setColor(accent.getPrimaryAccentColor());
        invalidate();
    }
    
    private float getStartOffset() {
        return (quoteDotMode != MODE_NONE) ? (quoteLineWidth + quoteLineMargin) : 0f;
    }
    
    @Override
    public int getCompoundPaddingLeft() {
        int padding = super.getCompoundPaddingLeft();
        if (getLayoutDirection() != LAYOUT_DIRECTION_RTL) {
            return padding + (int) getStartOffset();
        }
        return padding;
    }
    
    @Override
    public int getCompoundPaddingRight() {
        int padding = super.getCompoundPaddingRight();
        if (getLayoutDirection() == LAYOUT_DIRECTION_RTL) {
            return padding + (int) getStartOffset();
        }
        return padding;
    }
    
    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        
        if (quoteDotMode != MODE_NONE) {
            int width = getWidth();
            int height = getHeight();
            int paddingTop = getPaddingTop();
            int paddingBottom = getPaddingBottom();
            int paddingLeft = getPaddingLeft();
            int paddingRight = getPaddingRight();
            
            boolean isRtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
            
            float contentTop = paddingTop;
            float contentBottom = height - paddingBottom;
            float availableHeight = contentBottom - paddingTop;
            
            if (getLayout() != null) {
                int layoutHeight = getLayout().getHeight();
                if (layoutHeight < availableHeight) {
                    int gravity = getGravity() & Gravity.VERTICAL_GRAVITY_MASK;
                    if (gravity == Gravity.BOTTOM) {
                        contentTop = contentBottom - layoutHeight;
                    } else if (gravity == Gravity.CENTER_VERTICAL) {
                        contentTop = paddingTop + (availableHeight - layoutHeight) / 2f;
                        contentBottom = contentTop + layoutHeight;
                    } else {
                        contentBottom = contentTop + layoutHeight;
                    }
                }
            }
            float finalContentHeight = contentBottom - contentTop;
            
            float lineLeft;
            if (isRtl) {
                lineLeft = width - paddingRight - quoteLineWidth;
            } else {
                lineLeft = paddingLeft;
            }
            float lineRight = lineLeft + quoteLineWidth;
            
            if (quoteDotMode == MODE_QUOTE) {
                float cornerRadius = quoteLineWidth / 2f;
                canvas.drawRoundRect(
                        lineLeft,
                        paddingTop,
                        lineRight,
                        contentBottom,
                        cornerRadius,
                        cornerRadius,
                        paint);
            } else if (quoteDotMode == MODE_DOT) {
                float cy = contentTop + (finalContentHeight / 2f);
                float cx = lineLeft + (quoteLineWidth / 2f);
                float radius = quoteLineWidth / 2f;
                canvas.drawCircle(cx, cy, radius, paint);
            }
        }
    }
    
    public void setQuoteDotMode(int mode) {
        if (this.quoteDotMode != mode) {
            this.quoteDotMode = mode;
            requestLayout();
            invalidate();
        }
    }
}
