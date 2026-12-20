package app.simple.felicity.glide.util

import android.content.Context
import android.graphics.Bitmap
import android.widget.ImageView
import app.simple.felicity.R
import app.simple.felicity.glide.transformation.BezierGradientTransformation
import app.simple.felicity.glide.transformation.Blur
import app.simple.felicity.glide.transformation.BlurShadow
import app.simple.felicity.glide.transformation.Darken
import app.simple.felicity.glide.transformation.Greyscale
import app.simple.felicity.glide.transformation.Padding
import app.simple.felicity.glide.transformation.RoundedCorners
import app.simple.felicity.glide.transformation.VignetteTransformation
import app.simple.felicity.glide.transitions.AlwaysFadeInTransition
import app.simple.felicity.preferences.AlbumArtPreferences
import app.simple.felicity.preferences.AppearancePreferences
import com.bumptech.glide.GenericTransitionOptions
import com.bumptech.glide.Glide
import com.bumptech.glide.load.Transformation
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.bumptech.glide.load.resource.bitmap.CenterCrop
import com.bumptech.glide.request.target.CustomTarget
import com.bumptech.glide.request.transition.Transition

object AudioCoverUtils {

    /**
     * Default debounce applied to album-art requests coming from the player pager.
     *
     * Skipping tracks faster than this window means the page is almost always recycled
     * before the timer fires, so the in-flight request is dropped instead of decoding a
     * 1280² bitmap that nobody will ever see. See issue #224 (R1).
     */
    const val DEFAULT_ART_DEBOUNCE_MS: Long = 300L

    fun ImageView.loadArtCover(
            item: Any,
            shadow: Boolean = false,
            roundedCorners: Boolean = false,
            blur: Boolean = false,
            greyscale: Boolean = false,
            darken: Boolean = false,
            crop: Boolean = true,
            vignette: Boolean = false,
            bezierGradient: Boolean = false,
            alwaysFade: Boolean = false
    ) {
        val transformations = mutableListOf<Transformation<Bitmap>>()

        if (crop) transformations.add(CenterCrop())
        if (bezierGradient) transformations.add(BezierGradientTransformation())
        if (blur) transformations.add(Blur(72))
        if (greyscale) transformations.add(Greyscale())
        if (darken) transformations.add(Darken(0.3F))
        if (vignette) transformations.add(VignetteTransformation())
        if (roundedCorners) transformations.add(RoundedCorners(AppearancePreferences.getCornerRadius().toInt()))
        if (shadow) {
            transformations.add(Padding(BlurShadow.DEFAULT_SHADOW_SIZE.toInt()))

            transformations.add(
                    BlurShadow(this.context)
                        .setElevation(25F)
                        .setBlurRadius(BlurShadow.DEFAULT_SHADOW_SIZE)
            )
        }

        var glideRequest = Glide.with(this)
            .asBitmap()
            .dontTransform() // This way we can apply our own transformations and skip the module specific ones
            .transform(*transformations.toTypedArray())
            .load(item)
            .diskCacheStrategy(DiskCacheStrategy.ALL)
        
        if (alwaysFade) {
            glideRequest = glideRequest.transition(GenericTransitionOptions.with(AlwaysFadeInTransition()))
        }
            
        glideRequest = glideRequest.error(R.drawable.ic_felicity)

        glideRequest.into(this)
    }

    fun ImageView.loadArtCoverWithPayload(item: Any, alwaysFade: Boolean = false) {
        loadArtCover(
                item = item,
                shadow = AlbumArtPreferences.isShadowEnabled(),
                blur = false,
                greyscale = AlbumArtPreferences.isGreyscaleEnabled(),
                darken = false,
                crop = AlbumArtPreferences.isCropEnabled(),
                roundedCorners = AlbumArtPreferences.isRoundedCornersEnabled(),
                alwaysFade = alwaysFade)
    }

    /**
     * Debounced variant of [loadArtCover] for views that are rebound in quick succession,
     * such as the album-art pager in the player screen.
     *
     * The request is parked on the [ImageView] as a [Runnable] tagged with
     * [R.id.tag_art_cover_request], so that [cancelArtCover] — or the next call to this
     * function on the same view — can drop it before it ever reaches Glide. A recycled
     * page therefore costs one allocation and zero bitmap decodes instead of a full
     * request per skip.
     *
     * Passing `delayMs = 0` degrades to the plain (synchronous) path, which is what the
     * first page of a freshly opened player screen uses so the cover still appears
     * immediately.
     *
     * @param delayMs how long the view must stay bound before the load is started
     */
    fun ImageView.loadArtCoverDebounced(
            item: Any,
            delayMs: Long = DEFAULT_ART_DEBOUNCE_MS,
            shadow: Boolean = false,
            roundedCorners: Boolean = false,
            blur: Boolean = false,
            greyscale: Boolean = false,
            darken: Boolean = false,
            crop: Boolean = true,
            vignette: Boolean = false,
            bezierGradient: Boolean = false,
            alwaysFade: Boolean = false
    ) {
        scheduleArtCover(delayMs) {
            loadArtCover(
                    item = item,
                    shadow = shadow,
                    roundedCorners = roundedCorners,
                    blur = blur,
                    greyscale = greyscale,
                    darken = darken,
                    crop = crop,
                    vignette = vignette,
                    bezierGradient = bezierGradient,
                    alwaysFade = alwaysFade
            )
        }
    }

    /** Debounced variant of [loadArtCoverWithPayload]; see [loadArtCoverDebounced]. */
    fun ImageView.loadArtCoverWithPayloadDebounced(
            item: Any,
            delayMs: Long = DEFAULT_ART_DEBOUNCE_MS,
            alwaysFade: Boolean = false
    ) {
        scheduleArtCover(delayMs) { loadArtCoverWithPayload(item, alwaysFade) }
    }

    /**
     * Drops a pending debounced request for this view and releases whatever Glide is
     * currently holding, so a recycled page cannot flash the previous track's cover and
     * canceled requests stop pinning pixel buffers.
     */
    fun ImageView.cancelArtCover() {
        (getTag(R.id.tag_art_cover_request) as? Runnable)?.let { removeCallbacks(it) }
        setTag(R.id.tag_art_cover_request, null)

        // Glide.with(view) throws for a destroyed activity, and a detached view is
        // already cleared by Glide's own ViewTarget lifecycle, so only clear when live.
        if (isAttachedToWindow) Glide.with(this).clear(this)
    }

    /**
     * Parks [request] on this view for [delayMs], replacing any request that was already
     * waiting. The timer is removed on recycle via [cancelArtCover].
     */
    private fun ImageView.scheduleArtCover(delayMs: Long, request: () -> Unit) {
        (getTag(R.id.tag_art_cover_request) as? Runnable)?.let { removeCallbacks(it) }
        setTag(R.id.tag_art_cover_request, null)

        if (delayMs <= 0L) {
            ArtCoverDiag.onRequestIssued()
            request()
            return
        }

        val runnable = Runnable {
            setTag(R.id.tag_art_cover_request, null)
            // The view may have been detached (screen closed) while the timer was in
            // flight; loading into it then would target a destroyed activity.
            if (!isAttachedToWindow) return@Runnable
            ArtCoverDiag.onRequestIssued()
            request()
        }

        setTag(R.id.tag_art_cover_request, runnable)
        postDelayed(runnable, delayMs)
    }

    fun ImageView.loadPlainArtCover(item: Any) {
        Glide.with(this)
            .asBitmap()
            .dontTransform()
            .dontAnimate()
            .transform(CenterCrop())
            .load(item)
            .into(this)
    }

    fun Context.loadPlainArtCover(item: Any, onBitmap: (Bitmap) -> Unit) {
        Glide.with(this)
            .asBitmap()
            .dontTransform()
            .dontAnimate()
            .transform(CenterCrop())
            .load(item)
            .into(object : CustomTarget<Bitmap>() {
                override fun onResourceReady(resource: Bitmap, transition: Transition<in Bitmap>?) {
                    onBitmap(resource)
                }

                override fun onLoadCleared(placeholder: android.graphics.drawable.Drawable?) {
                    // No action needed
                }

                override fun onLoadFailed(errorDrawable: android.graphics.drawable.Drawable?) {
                    // No action needed
                }
            })
    }

    fun Context.getArtCoverForWidget(
            item: Any,
            height: Int,
            width: Int,
            shadow: Boolean = false,
            roundedCorners: Boolean = false,
            blur: Boolean = false,
            greyscale: Boolean = false,
            darken: Boolean = false,
            crop: Boolean = true
    ): Bitmap {
        val transformations = mutableListOf<Transformation<Bitmap>>()

        if (crop) transformations.add(CenterCrop())
        if (blur) transformations.add(Blur(16))
        if (greyscale) transformations.add(Greyscale())
        if (darken) transformations.add(Darken(0.6F))
        if (roundedCorners) transformations.add(RoundedCorners(AppearancePreferences.getCornerRadius().toInt()))
        if (shadow) {
            transformations.add(Padding(BlurShadow.DEFAULT_SHADOW_SIZE.toInt()))

            transformations.add(
                    BlurShadow(this)
                        .setElevation(25F)
                        .setBlurRadius(BlurShadow.DEFAULT_SHADOW_SIZE)
            )
        }

        val glideRequest = Glide.with(this)
            .asBitmap()
            .dontTransform() // This way we can apply our own transformations and skip the module specific ones
            .transform(*transformations.toTypedArray())
            .load(item)
            .diskCacheStrategy(DiskCacheStrategy.ALL)
            .error(R.drawable.ic_felicity)

        return glideRequest.submit(width, height).get()
    }

    /**
     * Loads album art for [item] into a plain [Bitmap] delivered via [onBitmap].
     * Designed for canvas-drawn views such as [app.simple.felicity.decorations.miniplayer.MiniPlayer] that do not hold
     * an [ImageView] reference.  Cancellation is caller-managed — call
     * [Glide.with(context).clear(target)] with the returned target if needed;
     * here we simply pass `null` on clear.
     */
    fun Context.loadArtIntoBitmap(item: Any, onBitmap: (Bitmap?) -> Unit) {
        Glide.with(this)
            .asBitmap()
            .dontTransform()
            .dontAnimate()
            .transform(CenterCrop())
            .load(item)
            .into(object : CustomTarget<Bitmap>() {
                override fun onResourceReady(resource: Bitmap, transition: Transition<in Bitmap>?) {
                    onBitmap(resource)
                }

                override fun onLoadCleared(placeholder: android.graphics.drawable.Drawable?) {
                    onBitmap(null)
                }

                override fun onLoadFailed(errorDrawable: android.graphics.drawable.Drawable?) {
                    onBitmap(null)
                }
            })
    }
}