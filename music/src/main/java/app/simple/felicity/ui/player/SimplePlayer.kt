package app.simple.felicity.ui.player

import android.graphics.Typeface
import android.os.Bundle
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import app.simple.felicity.databinding.FragmentSimplePlayerBinding
import app.simple.felicity.decorations.highlight.HighlightTextView
import app.simple.felicity.decorations.lrc.view.LrcLineView
import app.simple.felicity.decorations.pager.CarouselTransformers
import app.simple.felicity.decorations.pager.FelicityPager
import app.simple.felicity.decorations.ripple.DynamicRippleImageButton
import app.simple.felicity.decorations.seekbars.WaveformSeekbar
import app.simple.felicity.decorations.views.FavoriteButton
import app.simple.felicity.decorations.views.FelicityMediaControls
import app.simple.felicity.decorations.views.FelicityVisualizer
import app.simple.felicity.decorations.views.FlexStackLayout
import app.simple.felicity.extensions.fragments.BasePlayerFragment
import app.simple.felicity.preferences.PlayerPreferences
import dagger.hilt.android.AndroidEntryPoint

/**
 * Default player interface. Inflates [FragmentDefaultPlayerBinding] and wires each
 * abstract view property in [BasePlayerFragment] to the corresponding binding field.
 * All playback, seekbar, visualizer, and album-art-pager logic is inherited from the
 * base class.
 *
 * @author Hamza417
 */
@AndroidEntryPoint
class SimplePlayer : BasePlayerFragment() {

    private lateinit var binding: FragmentSimplePlayerBinding

    override val pager: FelicityPager
        get() = binding.pager

    override val count: TextView
        get() = binding.count

    override val mediaControls: FelicityMediaControls
        get() = binding.mediaControls

    override val search: View
        get() = binding.search

    override val sleepTimer: DynamicRippleImageButton
        get() = binding.sleepTimer

    override val menu: View
        get() = binding.menu

    override val repeat: ImageView
        get() = binding.repeat

    override val pcmInfo: TextView
        get() = binding.pcmInfo

    override val waveformSeekbar: WaveformSeekbar
        get() = binding.seekbar

    override val lyrics: View
        get() = binding.lyrics

    override val favorite: FavoriteButton
        get() = binding.favorite

    override val equalizer: View
        get() = binding.equalizer

    override val visualizerButton: View
        get() = binding.visualizerButton

    override val visualizer: FelicityVisualizer
        get() = binding.visualizer

    override val title: TextView
        get() = binding.title

    override val artist: TextView
        get() = binding.artist

    override val album: TextView
        get() = binding.album

    override val shuffle: HighlightTextView
        get() = binding.shuffle

    override val lrc: LrcLineView
        get() = binding.lrc

    override val seekbarContainer: FlexStackLayout
        get() = binding.seekbarContainer

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        binding = FragmentSimplePlayerBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.pcmInfo.typeface = Typeface.MONOSPACE

        if (PlayerPreferences.isShowLyrics()) {
            binding.lrc.setShowBackground(false)
            binding.lrc.setTextSizeSp(12F)
            binding.lrc.isSingleLine = true
        }

        binding.pager.setCarouselSidePagesVisible(visible = true)

        binding.seekbarContainer.justifyMode = FlexStackLayout.JustifyMode.SPACE_EVENLY

        binding.pager.carouselPageTransformer = when (PlayerPreferences.getCarouselAnimation()) {
            PlayerPreferences.CAROUSEL_ANIMATION_DEPTH -> CarouselTransformers.DEPTH
            PlayerPreferences.CAROUSEL_ANIMATION_FADE -> CarouselTransformers.FADE
            PlayerPreferences.CAROUSEL_ANIMATION_ARTFLOW -> CarouselTransformers.ARTFLOW
            PlayerPreferences.CAROUSEL_ANIMATION_TILT -> CarouselTransformers.TILT
            else -> CarouselTransformers.DEPTH
        }
    }

    override fun fadeImmersiveViews(show: Boolean, animate: Boolean) {
        super.fadeImmersiveViews(show, animate)

        if (animate) {
            val transition = AutoTransition()
            transition.duration = 500L
            transition.excludeChildren(binding.pager, true)
            TransitionManager.beginDelayedTransition(binding.root, transition)
        }

        binding.stripContainer.visibility = if (show) View.VISIBLE else View.GONE
    }

    companion object {
        /**
         * Creates a new instance of [SimplePlayer] with an empty argument bundle.
         *
         * @return a fresh [SimplePlayer] fragment instance
         */
        fun newInstance(): SimplePlayer {
            val args = Bundle()
            val fragment = SimplePlayer()
            fragment.arguments = args
            return fragment
        }

        const val TAG = "SimplePlayer"
    }
}