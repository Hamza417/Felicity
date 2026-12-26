package app.simple.felicity.decorations.behaviors

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.core.view.ViewCompat
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import app.simple.felicity.decorations.padding.PaddingAwareNestedScrollView
import app.simple.felicity.decorations.utils.VibrateUtils.vibrateEffect
import app.simple.felicity.preferences.BehaviourPreferences
import app.simple.felicity.shared.constants.AppConstants

class OverScrollBehavior(context: Context, attributeSet: AttributeSet?) : CoordinatorLayout.Behavior<View>(context, attributeSet) {

    var onOverscrollTopSearch: (() -> Unit)? = null

    /**
     * Used to store all [SpringAnimation] objects used to animate
     * sub views inside the NestedScrollView so that they can be
     * cancelled accordingly once they are not needed.
     *
     * Cancel the views in [onStartNestedScroll] and once all
     * the animations are cancelled, clear the list since
     * these objects will then be obsolete and to avoid any
     * exceptions.
     *
     * Add all newly created animation objects in [moveToDefPosition]
     * called inside [onStopNestedScroll].
     */
    private val animationObjects = arrayListOf<SpringAnimation>()

    private var overScrollY = 0f
    private var isTouchOverscrollingTop = false
    private var topOverscrollProgress = 0f
    private var searchTriggered = false

    companion object {
        private const val OVER_SCROLL_AREA = 1.5F
    }

    override fun onStartNestedScroll(
            coordinatorLayout: CoordinatorLayout,
            child: View,
            directTargetChild: View,
            target: View,
            axes: Int,
            type: Int
    ): Boolean {
        if (axes and ViewCompat.SCROLL_AXIS_VERTICAL == 0) {
            return false
        }

        // Never let a non-touch fling hijack an active touch pull-to-search gesture
        if (type != ViewCompat.TYPE_TOUCH && isTouchOverscrollingTop) {
            return false
        }

        val group = target as? ViewGroup ?: return false
        val count = group.childCount

        /**
         * Cancel all [SpringAnimation] animations
         */
        for (animation in animationObjects) {
            animation.cancel()
        }

        /**
         * Unnecessary but added as a precautionary measure,
         * clear any animation running over the views
         */
        for (i in 0 until count) {
            with(group.getChildAt(i)) {
                clearAnimation()
                overScrollY = translationY
            }
        }

        /**
         * Clear obsolete [SpringAnimation] objects
         * from the list
         */
        animationObjects.clear()

        if (type == ViewCompat.TYPE_TOUCH) {
            isTouchOverscrollingTop = false
            topOverscrollProgress = 0f
            searchTriggered = false
        }

        return true
    }

    override fun onNestedPreScroll(
            coordinatorLayout: CoordinatorLayout,
            child: View,
            target: View,
            dx: Int,
            dy: Int,
            consumed: IntArray,
            type: Int
    ) {
        if (type != ViewCompat.TYPE_TOUCH || dy == 0 || overScrollY == 0f) return

        // Pull back smoothly toward 0 before letting NestedScrollView scroll its own content
        if (overScrollY > 0f && dy > 0) {
            val deltaY = dy / OVER_SCROLL_AREA
            if (overScrollY - deltaY <= 0f) {
                consumed[1] = (overScrollY * OVER_SCROLL_AREA).toInt().coerceAtMost(dy)
                overScrollY = 0f
            } else {
                consumed[1] = dy
                overScrollY -= deltaY
            }
            applyTranslation(target)
            updateTopOverscrollState(target)
        } else if (overScrollY < 0f && dy < 0) {
            val deltaY = dy / OVER_SCROLL_AREA
            if (overScrollY - deltaY >= 0f) {
                consumed[1] = (overScrollY * OVER_SCROLL_AREA).toInt().coerceAtLeast(dy)
                overScrollY = 0f
            } else {
                consumed[1] = dy
                overScrollY -= deltaY
            }
            applyTranslation(target)
        }
    }

    override fun onNestedScroll(
            coordinatorLayout: CoordinatorLayout,
            child: View,
            target: View,
            dxConsumed: Int,
            dyConsumed: Int,
            dxUnconsumed: Int,
            dyUnconsumed: Int,
            type: Int,
            consumed: IntArray
    ) {
        if (dyUnconsumed == 0) return

        overScrollY -= dyUnconsumed / OVER_SCROLL_AREA
        applyTranslation(target)

        if (type == ViewCompat.TYPE_TOUCH) {
            updateTopOverscrollState(target)
        }
    }

    override fun onStopNestedScroll(
            coordinatorLayout: CoordinatorLayout,
            child: View,
            target: View,
            type: Int
    ) {
        if (type == ViewCompat.TYPE_TOUCH) {
            val shouldOpenSearch = isTouchOverscrollingTop && topOverscrollProgress >= 1f
            isTouchOverscrollingTop = false
            topOverscrollProgress = 0f
            searchTriggered = false

            if (target is PaddingAwareNestedScrollView) {
                target.setOverscrollingTop(false)
                target.setTopOverscrollProgress(0f)
            }

            if (shouldOpenSearch) {
                onOverscrollTopSearch?.invoke()
            }
        }

        /**
         * Smooth animate to 0 when the user stops scrolling.
         *
         * This is where the list will start to go back once
         * the finger is lifted from the screen.
         */
        moveToDefPosition(target)
    }

    override fun onNestedPreFling(
            coordinatorLayout: CoordinatorLayout,
            child: View,
            target: View,
            velocityX: Float,
            velocityY: Float
    ): Boolean {
        // Consume any fling while overscrolled so NestedScrollView does not kick off
        // a TYPE_NON_TOUCH fling that fights the spring-back or cancels the search trigger.
        return overScrollY != 0f
    }

    private fun applyTranslation(target: View) {
        val group = target as? ViewGroup ?: return
        val count = group.childCount
        for (i in 0 until count) {
            group.getChildAt(i).translationY = overScrollY
        }
        target.invalidate()
    }

    private fun updateTopOverscrollState(target: View) {
        val threshold =
            AppConstants.MAX_OVERSCROLL_THRESHOLD_DP * target.context.resources.displayMetrics.density

        if (overScrollY > 0f) {
            isTouchOverscrollingTop = true
            topOverscrollProgress = (overScrollY / (threshold / 2f)).coerceIn(0f, 1f)
            if (target is PaddingAwareNestedScrollView) {
                target.setOverscrollingTop(true)
                target.setTopOverscrollProgress(topOverscrollProgress)
            }
        } else {
            topOverscrollProgress = 0f
            if (isTouchOverscrollingTop) {
                isTouchOverscrollingTop = false
                if (target is PaddingAwareNestedScrollView) {
                    target.setOverscrollingTop(false)
                    target.setTopOverscrollProgress(0f)
                }
            }
        }

        val isFull = isTouchOverscrollingTop && topOverscrollProgress >= 1f
        if (isFull && !searchTriggered) {
            searchTriggered = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                target.context.vibrateEffect(VibrationEffect.EFFECT_CLICK)
            } else {
                target.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            }
        } else if (!isFull && searchTriggered) {
            searchTriggered = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                target.context.vibrateEffect(VibrationEffect.EFFECT_TICK)
            } else {
                target.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            }
        }
    }

    /**
     * [SpringForce.DAMPING_RATIO_NO_BOUNCY] will remove the bouncy effect, bouncy effect
     * is a short lived animation pleasure and not feasible for having to see a view
     * bouncing all the time
     *
     * [SpringForce.STIFFNESS_LOW] will give smooth over-scroll restoration effect
     */
    private fun moveToDefPosition(target: View) {
        val group = target as? ViewGroup ?: return
        val count = group.childCount
        var startedAny = false

        for (i in 0 until count) {
            val view = group.getChildAt(i)
            if (view.translationY == 0f) continue

            val springAnimation = SpringAnimation(view, DynamicAnimation.TRANSLATION_Y)
            springAnimation.spring = SpringForce()
                .setFinalPosition(0f)
                .setDampingRatio(BehaviourPreferences.getDampingRatio())
                .setStiffness(BehaviourPreferences.getStiffness())

            if (i == 0) {
                springAnimation.addUpdateListener { _, value, _ ->
                    overScrollY = value
                    target.invalidate()
                }
            }

            springAnimation.start()
            startedAny = true

            /**
             * Add [SpringAnimation] objects in the list
             * so that they can be cancelled later if
             * needed.
             */
            animationObjects.add(springAnimation)
        }

        if (!startedAny) {
            overScrollY = 0f
        }
    }
}