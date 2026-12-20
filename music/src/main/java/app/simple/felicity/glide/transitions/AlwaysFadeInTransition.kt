package app.simple.felicity.glide.transitions

import android.animation.ObjectAnimator
import android.graphics.Bitmap
import android.widget.ImageView
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.request.transition.Transition
import com.bumptech.glide.request.transition.TransitionFactory

class AlwaysFadeInTransition : TransitionFactory<Bitmap> {
    override fun build(dataSource: DataSource, isFirstResource: Boolean): Transition<Bitmap> {
        return Transition { _, adapter ->
            val view = adapter.view as? ImageView ?: return@Transition false
            view.imageAlpha = 0
            ObjectAnimator.ofInt(view, "imageAlpha", 0, 255).apply {
                duration = 300
                start()
            }
            false // Return false so Glide still sets the bitmap
        }
    }
}