package app.simple.felicity.decorations.pager

import app.simple.felicity.core.singletons.AppOrientation
import kotlin.math.abs

/**
 * A set of ready-to-use carousel transformers that you can plug straight into
 * [FelicityPager.carouselPageTransformer]. Each one produces a slightly different
 * visual feel, from a gentle depth fade to a punchy 3D tilt. Mix and match or
 * use them as a starting point for your own custom effect.
 *
 * @author Hamza417
 */
object CarouselTransformers {

    /**
     * Shrinks and fades cards as they move away from center — the most natural-feeling
     * choice for image galleries. The center card is always full-size and fully opaque;
     * side cards are 85 % scale and 50 % alpha.
     */
    val DEPTH: CarouselPageTransformer = CarouselPageTransformer { page, position ->
        page.pivotX = page.width / 2f
        page.pivotY = page.height / 2f
        val absPos = abs(position).coerceIn(0f, 1f)
        val scale = 1f - 0.15f * absPos
        page.scaleX = scale
        page.scaleY = scale
        page.alpha = 1f - 0.5f * absPos
    }

    /**
     * Dims side cards toward transparency without resizing them. Works especially well
     * when you want the neighbor cards to stay the same physical size but feel "behind"
     * the active card, like flipping through a stack of photos.
     */
    val FADE: CarouselPageTransformer = CarouselPageTransformer { page, position ->
        page.pivotX = page.width / 2f
        page.pivotY = page.height / 2f
        page.alpha = 1f - 0.65f * abs(position).coerceIn(0f, 1f)
        page.scaleX = 1f
        page.scaleY = 1f
    }

    /**
     * Rotates cards around their vertical axis as they scroll off-center, creating a
     * subtle 3D book-flip effect. The center card faces the viewer straight on; side
     * cards tilt up to 20° and shrink slightly to reinforce the depth illusion.
     */
    val TILT: CarouselPageTransformer = CarouselPageTransformer { page, position ->
        page.pivotX = page.width / 2f
        page.pivotY = page.height / 2f
        val clampedPos = position.coerceIn(-1f, 1f)
        val absPos = abs(clampedPos)

        if (AppOrientation.isLandscape()) {
            page.rotationX = 20f * clampedPos
        } else {
            page.rotationY = -20f * clampedPos
        }

        val scale = 1f - 0.12f * absPos
        page.scaleX = scale
        page.scaleY = scale
        page.alpha = 1f - 0.3f * absPos
    }

    /**
     * Classic Artflow effect. Extreme rotation combined with some translation
     * to keep the cards closer together.
     */
    val ARTFLOW: CarouselPageTransformer = CarouselPageTransformer { page, position ->
        page.pivotX = page.width / 2f
        page.pivotY = page.height / 2f
        val clampedPos = position.coerceIn(-1f, 1f)
        val absPos = abs(clampedPos)

        if (AppOrientation.isLandscape()) {
            page.rotationX = 45f * clampedPos
            page.translationY += (if (position < 0) 1 else -1) * (page.height * 0.15f * absPos)
        } else {
            page.rotationY = -45f * clampedPos
            page.translationX += (if (position < 0) 1 else -1) * (page.width * 0.15f * absPos)
        }

        val scale = 1f - 0.2f * absPos
        page.scaleX = scale
        page.scaleY = scale
        page.alpha = 1f - 0.4f * absPos
    }

    /**
     * Rotates the cards around the Z axis (like a steering wheel) and pulls them down/up 
     * to form a curved wheel layout.
     */
    val WHEEL: CarouselPageTransformer = CarouselPageTransformer { page, position ->
        val clampedPos = position.coerceIn(-1f, 1f)
        val absPos = abs(clampedPos)

        if (AppOrientation.isLandscape()) {
            page.pivotX = page.width.toFloat()
            page.pivotY = page.height / 2f
            page.rotation = 45f * clampedPos
        } else {
            page.pivotX = page.width / 2f
            page.pivotY = page.height.toFloat()
            page.rotation = 45f * clampedPos
        }

        val scale = 1f - 0.15f * absPos
        page.scaleX = scale
        page.scaleY = scale
        page.alpha = 1f - 0.5f * absPos
    }
}