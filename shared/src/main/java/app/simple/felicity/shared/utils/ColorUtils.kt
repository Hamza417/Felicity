package app.simple.felicity.shared.utils

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Resources
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.Interpolator
import android.widget.TextView
import androidx.annotation.AttrRes
import androidx.annotation.ColorInt
import androidx.annotation.Size
import androidx.appcompat.widget.AppCompatButton
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.graphics.ColorUtils
import androidx.core.math.MathUtils
import androidx.core.widget.TextViewCompat
import com.google.android.material.animation.ArgbEvaluatorCompat
import app.simple.felicity.shared.R

object ColorUtils {

    private const val DEFAULT_DESATURATION_AMOUNT = 0.75f
    private const val DEFAULT_DESATURATION_THRESHOLD = 0.25f

    @ColorInt
    fun Context.resolveAttrColor(@AttrRes attr: Int): Int {
        val a = theme.obtainStyledAttributes(intArrayOf(attr))
        val color: Int
        try {
            color = a.getColor(0, 0)
        } finally {
            a.recycle()
        }
        return color
    }

    @ColorInt
    fun Resources.Theme.resolveAttrColor(@AttrRes attr: Int): Int {
        val a = obtainStyledAttributes(intArrayOf(attr))
        val color: Int
        try {
            color = a.getColor(0, 0)
        } finally {
            a.recycle()
        }
        return color
    }

    /**
     * Changes the alpha of the given color to the user input alpha value.
     * alpha value should be between 0 and 255.
     */
    fun changeAlpha(origColor: Int, userInputAlpha: Int): Int {
        return origColor and 0x00ffffff or (userInputAlpha shl 24)
    }

    fun Int.toHalfAlpha(): Int {
        val alpha = Color.alpha(this) / 2
        return changeAlpha(this, alpha)
    }

    fun Int.toQuarterAlpha(): Int {
        val alpha = Color.alpha(this) / 4
        return changeAlpha(this, alpha)
    }

    fun Int.toHexColor(): String {
        return String.format("#%06X", 0xFFFFFF and this)
    }

    /**
     * Lightens the given color int
     *
     * @param value between 0.0F - 1.0F of which closer to 1.0F being
     *              the transparent while 0.0 will be original
     *              strength
     */
    @ColorInt
    fun lightenColor(@ColorInt color: Int, value: Float = 0.4F): Int {
        val hsl = colorToHSL(color)
        hsl[2] += value
        hsl[2] = 0f.coerceAtLeast(hsl[2].coerceAtMost(1f))
        return hslToColor(hsl)
    }

    @ColorInt
    fun darkenColor(@ColorInt color: Int, value: Float): Int {
        val hsl = colorToHSL(color)
        hsl[2] -= value
        hsl[2] = 0f.coerceAtLeast(hsl[2].coerceAtMost(1f))
        return hslToColor(hsl)
    }

    @Size(3)
    private fun colorToHSL(@ColorInt color: Int): FloatArray {
        val hsl = FloatArray(3)

        val r = Color.red(color) / 255f
        val g = Color.green(color) / 255f
        val b = Color.blue(color) / 255f

        val max = r.coerceAtLeast(g.coerceAtLeast(b))
        val min = r.coerceAtMost(g.coerceAtMost(b))

        hsl[2] = (max + min) / 2
        if (max == min) {
            hsl[1] = 0f
            hsl[0] = hsl[1]
        } else {
            val d = max - min
            hsl[1] = if (hsl[2] > 0.5f) d / (2f - max - min) else d / (max +
                    min)
            when (max) {
                r -> hsl[0] = (g - b) / d + (if (g < b) 6 else 0)
                g -> hsl[0] = (b - r) / d + 2
                b -> hsl[0] = (r - g) / d + 4
            }
            hsl[0] /= 6f
        }
        return hsl
    }

    @ColorInt
    private fun hslToColor(@Size(3) hsl: FloatArray): Int {
        val r: Float
        val g: Float
        val b: Float
        val h = hsl[0]
        val s = hsl[1]
        val l = hsl[2]
        if (s == 0f) {
            b = l
            g = b
            r = g
        } else {
            val q = if (l < 0.5f) l * (1 + s) else l + s - l * s
            val p = 2 * l - q
            r = hue2rgb(p, q, h + 1f / 3)
            g = hue2rgb(p, q, h)
            b = hue2rgb(p, q, h - 1f / 3)
        }
        return Color.rgb((r * 255).toInt(), (g * 255).toInt(), (b * 255).toInt())
    }

    fun Int.desaturateColor(): Int {
        return desaturate(this, DEFAULT_DESATURATION_AMOUNT, DEFAULT_DESATURATION_THRESHOLD)
    }

    @Suppress("MemberVisibilityCanBePrivate")
    fun desaturate(@ColorInt color: Int, amount: Float, minDesaturation: Float): Int {
        val originalAlpha = Color.alpha(color)
        if (color == Color.TRANSPARENT || originalAlpha == 0) {
            // can't desaturate transparent color
            return color
        }
        val colorWithFullAlpha: Int =
            ColorUtils.setAlphaComponent(color, 255)
        val hsl = FloatArray(3)
        ColorUtils.colorToHSL(colorWithFullAlpha, hsl)
        if (hsl[1] > minDesaturation) {
            hsl[1] = MathUtils.clamp(
                    hsl[1] - amount,
                    minDesaturation,
                    1f
            )
        }
        val desaturatedColorWithFullAlpha: Int = ColorUtils.HSLToColor(hsl)
        return ColorUtils.setAlphaComponent(
                desaturatedColorWithFullAlpha,
                originalAlpha
        )
    }

    private fun hue2rgb(p: Float, q: Float, t: Float): Float {
        var valueT = t
        if (valueT < 0) valueT += 1f
        if (valueT > 1) valueT -= 1f
        if (valueT < 1f / 6) return p + (q - p) * 6f * valueT
        if (valueT < 1f / 2) return q
        return if (valueT < 2f / 3) p + (q - p) * (2f / 3 - valueT) * 6f else p
    }

    fun ViewGroup.animateColorChange(endColor: Int) {
        animateColorReusing(
                tagKey = R.id.tag_tint_animator,
                startColor = this.backgroundTintList?.defaultColor ?: endColor,
                endColor = endColor,
                duration = 500L,
                interpolator = DecelerateInterpolator()
        ) { color -> this.backgroundTintList = ColorStateList.valueOf(color) }
    }

    fun View.animateColorChange(endColor: Int) {
        animateColorReusing(
                tagKey = R.id.tag_tint_animator,
                startColor = this.backgroundTintList?.defaultColor ?: endColor,
                endColor = endColor,
                duration = 500L,
                interpolator = DecelerateInterpolator()
        ) { color -> this.backgroundTintList = ColorStateList.valueOf(color) }
    }

    fun TextView.animateColorChange(endColor: Int) {
        animateColorReusing(
                tagKey = R.id.tag_text_color_animator,
                startColor = this.currentTextColor,
                endColor = endColor,
                duration = 500L,
                interpolator = DecelerateInterpolator(1.5F)
        ) { color -> this.setTextColor(color) }
    }

    fun AppCompatButton.animateColorChange(endColor: Int) {
        animateColorReusing(
                tagKey = R.id.tag_tint_animator,
                startColor = this.backgroundTintList?.defaultColor ?: endColor,
                endColor = endColor,
                duration = 500L,
                interpolator = DecelerateInterpolator(1.5F)
        ) { color -> this.backgroundTintList = ColorStateList.valueOf(color) }
    }

    fun AppCompatTextView.animateDrawableColorChange(startColor: Int, endColor: Int) {
        animateColorReusing(
                tagKey = R.id.tag_drawable_color_animator,
                startColor = startColor,
                endColor = endColor,
                duration = 500L,
                interpolator = DecelerateInterpolator(1.5F)
        ) { color ->
            TextViewCompat.setCompoundDrawableTintList(this, ColorStateList.valueOf(color))
        }
    }

    /**
     * Restarts the one colour animator owned by this view, creating it only the first time.
     *
     * <p>Every accent change used to allocate a new [ValueAnimator], its update listener and
     * its internals for every themed view on screen. When the accent follows the album art
     * that happens on every track, which is a steady drip of main-thread garbage for no
     * visible gain — see issue #224 (R2). Restarting from the current colour keeps the
     * animation honest when a second change arrives mid-flight.</p>
     *
     * <p>The listener is bound once and never replaced, so [tagKey] must identify the
     * property being animated — never reuse one tag for two different properties on the
     * same view. Sharing a tag makes the second caller's colours run through the first
     * caller's listener (a drawable tint fade ends up repainting the text, and vice versa).</p>
     */
    private fun View.animateColorReusing(
            tagKey: Int,
            startColor: Int,
            endColor: Int,
            duration: Long,
            interpolator: Interpolator,
            onColor: (Int) -> Unit
    ) {
        var animator = getTag(tagKey) as? ValueAnimator

        if (animator == null) {
            animator = ValueAnimator.ofObject(ArgbEvaluatorCompat(), startColor, endColor)
            animator.duration = duration
            animator.interpolator = interpolator
            // The listener is bound once and only reads the animation value, so the same
            // instance can serve every later colour change on this view.
            animator.addUpdateListener { animation -> onColor(animation.animatedValue as Int) }
            setTag(tagKey, animator)
        } else {
            animator.cancel()
            animator.setObjectValues(startColor, endColor)
            animator.duration = duration
            animator.interpolator = interpolator
        }

        animator.start()
    }

    /**
     * Blend two colors based on a ratio.
     * @param colorFrom Starting color
     * @param colorTo Ending color
     * @param ratio Blend ratio (0 = colorFrom, 1 = colorTo)
     * @return Blended color
     */
    @ColorInt
    fun blendColors(@ColorInt colorFrom: Int, @ColorInt colorTo: Int, ratio: Float): Int {
        val inverseRatio = 1f - ratio
        val a = (Color.alpha(colorFrom) * inverseRatio + Color.alpha(colorTo) * ratio).toInt()
        val r = (Color.red(colorFrom) * inverseRatio + Color.red(colorTo) * ratio).toInt()
        val g = (Color.green(colorFrom) * inverseRatio + Color.green(colorTo) * ratio).toInt()
        val b = (Color.blue(colorFrom) * inverseRatio + Color.blue(colorTo) * ratio).toInt()
        return Color.argb(a, r, g, b)
    }

    /**
     * Returns true if the color is white or empty (0).
     */
    fun Int.isColorWhiteOrEmpty(): Boolean {
        return this == 0 || this == Color.WHITE
    }
}
