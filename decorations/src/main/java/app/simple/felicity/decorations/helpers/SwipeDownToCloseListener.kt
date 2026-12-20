package app.simple.felicity.decorations.helpers

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import androidx.transition.TransitionValues
import androidx.transition.Visibility
import kotlin.math.roundToInt

class SwipeDownToCloseListener(
        private val fragment: Fragment,
        private val view: View
) : View.OnTouchListener {

    private var initialY = 0f
    private val dismissThreshold = 100f // How far down they need to swipe
    private var isDragging = false

    /**
     * Drives the snap-back and slide-out runs. Unlike a [android.view.ViewPropertyAnimator]
     * it writes [View.setTranslationY] through [snapToWholePixel] on every frame, because an
     * interpolated translation is fractional by nature and a fractional offset is the one
     * thing this class must never produce. See [snapToWholePixel].
     */
    private var settleAnimator: ValueAnimator? = null

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouch(v: View, event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                // A new gesture wins over an in-flight snap-back animator, which would
                // otherwise keep writing translationY and fight the drag.
                cancelSettle()
                resetTransform()
                initialY = event.rawY
                isDragging = true
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!isDragging) return false
                val deltaY = event.rawY - initialY

                // Only allow swiping downwards. Do not scale the fragment root: shrinking
                // a full-screen view exposes the container along all four edges, and the
                // anti-aliased boundary shows up as a thin bright hairline. A slight
                // sideways drift also scrolls the album-art pager, making that seam flash
                // at the left and right edges.
                view.translationY = if (deltaY > 0f) snapToWholePixel(deltaY) else 0f
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isDragging = false
                val deltaY = event.rawY - initialY

                if (deltaY > dismissThreshold) {
                    // Threshold met: override the default exit transition so the sliding
                    // view isn't scaled/faded by the SharedAxis pop transition, and the
                    // main thread block from popBackStack doesn't jitter the animation.
                    fragment.returnTransition = SwipeExitTransition(view.translationY, view.height.toFloat())
                    fragment.parentFragmentManager.popBackStack()
                } else {
                    // Threshold not met: Snap back to original position
                    settle()
                }
                return true
            }
        }
        return false
    }

    /** Keep the root full-screen and axis-aligned; any scale would expose the container. */
    private fun resetTransform() {
        view.scaleX = 1f
        view.scaleY = 1f
        view.translationX = 0f
    }

    fun passOnTouchEvent(event: MotionEvent): Boolean {
        return onTouch(view, event)
    }

    /**
     * Passes a continuous [MotionEvent.ACTION_MOVE] event that originates from a child view's
     * vertical-drag delegate (e.g. [app.simple.felicity.decorations.pager.FelicityPager]).
     *
     * Because [MotionEvent.ACTION_DOWN] is consumed by the child, this listener never receives
     * it directly. This method bootstraps [initialY] and [isDragging] on the first call so
     * that subsequent move events are processed correctly.
     *
     * @param event            The current [MotionEvent.ACTION_MOVE] event.
     * @param gestureStartRawY The raw screen Y coordinate at which the drag gesture began.
     *                         Pass `event.rawY - totalDeltaY` when calling from an
     *                         [app.simple.felicity.decorations.pager.FelicityPager.OnVerticalDragListener].
     */
    fun passExternalDrag(event: MotionEvent, gestureStartRawY: Float) {
        if (!isDragging) {
            // The pager consumed ACTION_DOWN, so cancel a pending snap-back here too.
            cancelSettle()
            resetTransform()
            initialY = gestureStartRawY
            isDragging = true
        }
        onTouch(view, event)
    }

    /**
     * Finalizes an externally-driven drag gesture, applying the same dismiss-or-snap-back
     * logic that would normally be triggered by [MotionEvent.ACTION_UP].
     *
     * Call this from
     * [app.simple.felicity.decorations.pager.FelicityPager.OnVerticalDragListener.onVerticalDragEnd]
     * so that releasing the finger over the pager region correctly closes or restores the fragment.
     *
     * @param finalRawY The raw screen Y coordinate at the moment the finger was lifted.
     *                  Do not reconstruct it from the pager's local delta: once the root
     *                  is translated the two coordinate spaces differ.
     */
    fun endExternalDrag(finalRawY: Float) {
        isDragging = false
        val deltaY = finalRawY - initialY

        if (deltaY > dismissThreshold) {
            fragment.returnTransition = SwipeExitTransition(view.translationY, view.height.toFloat())
            fragment.parentFragmentManager.popBackStack()
        } else {
            settle()
        }
    }

    /** Returns the root to its resting position after a drag that missed the threshold. */
    private fun settle() {
        resetTransform()
        animateTranslationTo(targetY = 0f, fadeOut = false)
    }

    /**
     * Animates the root to [targetY] over [SETTLE_DURATION_MS], stepping the translation in
     * whole pixels, and optionally fades the root out on the way (used for the slide-out so
     * the fragment can be popped once it is no longer visible).
     *
     * @param targetY destination [View.getTranslationY], in pixels
     * @param fadeOut whether to fade the root from its current alpha down to `0`
     * @param onEnd   invoked once the animation finishes, not when it is canceled
     */
    private fun animateTranslationTo(targetY: Float, fadeOut: Boolean, onEnd: (() -> Unit)? = null) {
        cancelSettle()
        val startY = view.translationY
        val startAlpha = view.alpha

        settleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = SETTLE_DURATION_MS
            // Same curve ViewPropertyAnimator used before, so the motion feel is unchanged.
            interpolator = FastOutSlowInInterpolator()
            addUpdateListener {
                val t = it.animatedValue as Float
                view.translationY = snapToWholePixel(startY + (targetY - startY) * t)
                if (fadeOut) {
                    view.alpha = startAlpha * (1f - t)
                }
            }
            if (onEnd != null) {
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        onEnd()
                    }
                })
            }
            start()
        }
    }

    /** Stops any in-flight settle run so a new gesture owns the translation again. */
    private fun cancelSettle() {
        settleAnimator?.cancel()
        settleAnimator = null
        view.animate().cancel()
    }

    /**
     * Rounds [value] to the nearest whole device pixel.
     *
     * Motion events report fractional coordinates, so translating the root by the raw drag
     * delta places it on a half pixel. The Faded player draws its album art through
     * `saveLayer` + a `DST_IN` fade mask ([app.simple.felicity.decorations.pager.FelicityPager]),
     * and an offscreen layer composited between pixels lets its outermost scanline escape the
     * mask: a one-pixel light line along the bottom edge of the waveform area that flickers
     * with the finger and disappears at rest. Whole-pixel offsets keep every layer in the
     * subtree pixel-aligned, so there is no fractional sample to leak.
     */
    private fun snapToWholePixel(value: Float): Float = value.roundToInt().toFloat()

    private companion object {
        /** Duration of the snap-back and slide-out runs, in milliseconds. */
        const val SETTLE_DURATION_MS = 200L
    }

    private class SwipeExitTransition(
            private val startY: Float,
            private val targetY: Float
    ) : Visibility() {
        override fun onDisappear(
                sceneRoot: ViewGroup,
                view: View,
                startValues: TransitionValues?,
                endValues: TransitionValues?
        ): Animator? {
            return ValueAnimator.ofFloat(0f, 1f).apply {
                duration = SETTLE_DURATION_MS
                // Same curve ViewPropertyAnimator used before, so the motion feel is unchanged.
                interpolator = FastOutSlowInInterpolator()
                addUpdateListener {
                    val t = it.animatedValue as Float
                    view.translationY = (startY + (targetY - startY) * t).roundToInt().toFloat()
                }
            }
        }
    }
}
