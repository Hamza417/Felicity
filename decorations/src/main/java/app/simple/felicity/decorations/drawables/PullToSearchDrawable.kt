package app.simple.felicity.decorations.drawables

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import androidx.core.graphics.withScale
import app.simple.felicity.decorations.typeface.TypeFace
import app.simple.felicity.shared.R
import app.simple.felicity.theme.interfaces.ThemeChangedListener
import app.simple.felicity.theme.managers.ThemeManager
import app.simple.felicity.theme.models.Accent

class PullToSearchDrawable(private val context: Context) : Drawable(), ThemeChangedListener {

    var progress: Float = 0f
        set(value) {
            if (field != value) {
                field = value
                invalidateSelf()
            }
        }

    var iconScale: Float = 1f
        set(value) {
            if (field != value) {
                field = value
                invalidateSelf()
            }
        }

    private val density = context.resources.displayMetrics.density
    private val iconSize = (24 * density).toInt()
    private val textGap = 8f * density
    private val text = context.getString(R.string.search_continuous)

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ThemeManager.accent.secondaryAccentColor
        textSize = 14f * density
        textAlign = Paint.Align.LEFT
        typeface = TypeFace.getRegularTypeFace(context)
    }

    private val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
        color = ThemeManager.accent.secondaryAccentColor
        strokeCap = Paint.Cap.ROUND
    }

    private val arcRect = RectF()

    init {
        ThemeManager.addListener(this)
    }

    override fun getIntrinsicWidth(): Int {
        return (iconSize + textGap + textPaint.measureText(text)).toInt()
    }

    override fun getIntrinsicHeight(): Int = iconSize

    override fun draw(canvas: Canvas) {
        val alpha = (progress * 255).toInt().coerceIn(0, 255)
        if (alpha == 0) return

        textPaint.typeface = TypeFace.getRegularTypeFace(context)

        val textWidth = textPaint.measureText(text)
        val totalWidth = iconSize + textGap + textWidth

        val startX = bounds.left + (bounds.width() - totalWidth) / 2f
        val gap = bounds.height().toFloat()

        val top = bounds.top + (gap - iconSize) / 2f
        val cx = startX + iconSize / 2f
        val cy = top + iconSize / 2f

        circlePaint.alpha = alpha

        canvas.withScale(iconScale, iconScale, cx, cy) {
            val radius = 7f * density
            val offsetX = -2f * density
            val offsetY = -2f * density
            val glassCx = cx + offsetX
            val glassCy = cy + offsetY

            val circleProgress = (progress / 0.75f).coerceIn(0f, 1f)
            arcRect.set(glassCx - radius, glassCy - radius, glassCx + radius, glassCy + radius)
            drawArc(arcRect, 45f, circleProgress * 360f, false, circlePaint)

            val handleProgress = ((progress - 0.75f) / 0.25f).coerceIn(0f, 1f)
            if (handleProgress > 0f) {
                val startXLine = glassCx + radius * 0.7071f
                val startYLine = glassCy + radius * 0.7071f

                val handleLength = 8f * density
                val endX = startXLine + handleLength * handleProgress * 0.7071f
                val endY = startYLine + handleLength * handleProgress * 0.7071f

                drawLine(startXLine, startYLine, endX, endY, circlePaint)
            }
        }

        val textProgress = ((progress - 0.75f) / 0.25f).coerceIn(0f, 1f)
        if (textProgress > 0f) {
            textPaint.alpha = (textProgress * 255).toInt()
            val textX = startX + iconSize + textGap
            val textY = cy - (textPaint.descent() + textPaint.ascent()) / 2f
            canvas.drawText(text, textX, textY, textPaint)
        }
    }

    override fun setAlpha(alpha: Int) {
        // Alpha is driven by progress
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        circlePaint.colorFilter = colorFilter
        textPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java", ReplaceWith("PixelFormat.TRANSLUCENT", "android.graphics.PixelFormat"))
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    override fun onAccentChanged(accent: Accent) {
        val color = accent.secondaryAccentColor
        circlePaint.color = color
        textPaint.color = color
        invalidateSelf()
    }

    fun detach() {
        ThemeManager.removeListener(this)
    }
}
