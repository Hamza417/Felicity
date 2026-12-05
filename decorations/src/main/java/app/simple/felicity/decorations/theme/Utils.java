package app.simple.felicity.decorations.theme;

import android.animation.ValueAnimator;
import android.content.res.ColorStateList;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;

import app.simple.felicity.decoration.R;

public class Utils {
    /**
     * Animates a [ViewGroup]'s background tint to [endColor], reusing the animator that
     * already belongs to this view.
     *
     * <p>Every accent change used to build a brand-new {@link ValueAnimator} together with
     * its update listener and its `PropertyValuesHolder` internals. When the accent follows
     * the cover art — so it changes on every track — that is a per-view allocation storm on
     * the main thread for no visual benefit (issue #224, R2). Reusing one animator per view
     * keeps the frame callback but drops the setup cost to a value reset.</p>
     *
     * @return the (reused) animator, still handed back so callers can cancel it on detach.
     */
    static ValueAnimator animateBackgroundColor(ViewGroup viewGroup, int endColor) {
        int startColor = viewGroup.getBackgroundTintList() != null
                ? viewGroup.getBackgroundTintList().getDefaultColor()
                : endColor;

        ValueAnimator valueAnimator = (ValueAnimator) viewGroup.getTag(R.id.tag_background_animator);

        if (valueAnimator == null) {
            valueAnimator = ValueAnimator.ofArgb(startColor, endColor);
            valueAnimator.setDuration(viewGroup.getResources().getInteger(R.integer.animation_duration));
            valueAnimator.setInterpolator(new DecelerateInterpolator());
            valueAnimator.addUpdateListener(animation -> viewGroup.setBackgroundTintList(
                    ColorStateList.valueOf((int) animation.getAnimatedValue())));
            viewGroup.setTag(R.id.tag_background_animator, valueAnimator);
        } else {
            // Restart from wherever the colour is right now; the previous run may still be
            // mid-flight when the user skips again, and letting it finish would snap back.
            valueAnimator.cancel();
            valueAnimator.setIntValues(startColor, endColor);
        }

        valueAnimator.start();
        return valueAnimator;
    }
}
