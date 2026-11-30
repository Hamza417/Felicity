package app.simple.felicity.decorations.ime

import android.view.View
import android.view.ViewGroup
import androidx.core.graphics.Insets
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import kotlin.math.abs

/**
 * A [WindowInsetsAnimationCompat.Callback] which will translate/move the given view during any
 * inset animations of the given inset type.
 *
 * This class works in tandem with [RootViewDeferringInsetsCallback] to support the deferring of
 * certain [WindowInsetsCompat.Type] values during a [WindowInsetsAnimationCompat], provided in
 * [deferredInsetTypes]. The values passed into this constructor should match those which
 * the [RootViewDeferringInsetsCallback] is created with.
 *
 * @param view the view to translate from it's start to end state
 * @param persistentInsetTypes the bitmask of any inset types which were handled as part of the
 * layout
 * @param deferredInsetTypes the bitmask of insets types which should be deferred until after
 * any [WindowInsetsAnimationCompat]s have ended
 * @param dispatchMode The dispatch mode for this callback.
 * See [WindowInsetsAnimationCompat.Callback.getDispatchMode].
 */
class HeightDeferringInsetsAnimationCallback(private val view: View, val persistentInsetTypes: Int, val deferredInsetTypes: Int, dispatchMode: Int = DISPATCH_MODE_STOP) : WindowInsetsAnimationCompat.Callback(dispatchMode) {

    /**
     * Height of the view when the current inset animation started.
     *
     * Captured in [onPrepare] instead of reading [View.getHeight] on every progress callback:
     * the layout params written below change the view height, so reading the live value would
     * subtract the inset again on each frame and shrink the view to nothing.
     */
    private var startHeight = 0

    /** Layout height the view had before the animation, restored once it ends. */
    private var originalHeight = ViewGroup.LayoutParams.MATCH_PARENT

    /** `true` while this callback has modified the layout params. */
    private var heightChanged = false

    init {
        require(persistentInsetTypes and deferredInsetTypes == 0) {
            "persistentInsetTypes and deferredInsetTypes can not contain any of " +
                    " same WindowInsetsCompat.Type values"
        }
    }

    /**
     * Animations are dispatched to every view in the hierarchy, including a view that was just
     * added and has not been laid out yet — for example a fragment restored while the outgoing
     * screen's insets animation is still running. Such a view has no height to animate, and
     * writing the captured 0 back into its layout params would collapse it for good, leaving
     * the screen blank until something else requests a layout.
     */
    override fun onPrepare(animation: WindowInsetsAnimationCompat) {
        startHeight = view.height
        originalHeight = view.layoutParams?.height ?: ViewGroup.LayoutParams.MATCH_PARENT
        heightChanged = false
    }

    override fun onProgress(insets: WindowInsetsCompat, runningAnimations: List<WindowInsetsAnimationCompat>): WindowInsetsCompat {
        // onProgress() is called when any of the running animations progress...

        // Nothing to animate for a view without bounds, and nothing to shrink when the deferred
        // insets do not actually change: leave the layout params untouched in both cases.
        if (startHeight <= 0) return insets

        // First we get the insets which are potentially deferred
        val typesInset = insets.getInsets(deferredInsetTypes)
        // Then we get the persistent inset types which are applied as padding during layout
        val otherInset = insets.getInsets(persistentInsetTypes)

        // Now that we subtract the two insets, to calculate the difference. We also coerce
        // the insets to be >= 0, to make sure we don't use negative insets.
        val diff = Insets.subtract(typesInset, otherInset).let {
            Insets.max(it, Insets.NONE)
        }

        // The resulting `diff` insets contain the values for us to apply as a translation
        // to the view
        // val x = (diff.left - diff.right)
        val yBottom = (diff.top - diff.bottom)

        if (abs(yBottom) == 0) return insets

        val targetHeight = (startHeight - abs(yBottom)).coerceAtLeast(0)

        with(view) {
            if (this.height != targetHeight) {
                updateLayoutParams {
                    this.height = targetHeight
                }
                heightChanged = true
            }
        }

        return insets
    }

    override fun onEnd(animation: WindowInsetsAnimationCompat) {
        // The animation ended (or was cancelled): the deferred insets are applied as padding
        // again, so the view must go back to the layout height it had before we touched it.
        if (!heightChanged) return

        with(view) {
            updateLayoutParams {
                height = originalHeight
            }
        }

        heightChanged = false
    }
}
