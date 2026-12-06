package app.simple.felicity.ui.pages

/**
 * Fragment that displays the artist page, showing all related data such as
 * songs, albums, and genres associated with a given [Artist].
 *
 * This fragment observes [ArtistViewerViewModel] and updates the UI reactively
 * whenever new [PageData] is emitted. All common interaction callbacks are
 * handled by [app.simple.felicity.extensions.fragments.BasePageFragment]; only the artist-specific overflow menu is
 * implemented here.
 *
 * @author Hamza417
 */

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.viewModels
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import app.simple.felicity.R
import app.simple.felicity.adapters.ui.page.PageAdapter
import app.simple.felicity.databinding.FragmentPageArtistBinding
import app.simple.felicity.decorations.popups.PopupMenuItem
import app.simple.felicity.decorations.popups.SharedScrollViewPopup
import app.simple.felicity.dialogs.playlists.AddMultipleToPlaylistDialog.Companion.showAddMultipleToPlaylistDialog
import app.simple.felicity.engine.managers.MediaPlaybackManager
import app.simple.felicity.extensions.fragments.BasePageFragment
import app.simple.felicity.repository.constants.BundleConstants
import app.simple.felicity.repository.models.Artist
import app.simple.felicity.utils.ParcelUtils.parcelable
import app.simple.felicity.viewmodels.viewer.ArtistViewerViewModel
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.lifecycle.withCreationCallback
import kotlinx.coroutines.launch
import app.simple.felicity.preferences.PagePreferences

@AndroidEntryPoint
class ArtistPage : BasePageFragment() {

    private lateinit var binding: FragmentPageArtistBinding

    private val artist: Artist by lazy {
        requireArguments().parcelable(BundleConstants.ARTIST)
            ?: throw IllegalArgumentException("Artist is required")
    }

    private val artistViewerViewModel: ArtistViewerViewModel by viewModels(
            ownerProducer = { this },
            extrasProducer = {
                defaultViewModelCreationExtras.withCreationCallback<ArtistViewerViewModel.Factory>() {
                    it.create(artist = artist)
                }
            }
    )

    override val pageRecyclerView: RecyclerView
        get() = binding.recyclerView

    override val pageType: PageAdapter.PageType by lazy {
        PageAdapter.PageType.ArtistPage(artist)
    }


    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        binding = FragmentPageArtistBinding.inflate(inflater, container, false)
        return binding.root
    }

    /**
     * Sets up the RecyclerView and begins collecting [PageData] from [ArtistViewerViewModel].
     */
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        collectPageData { artistViewerViewModel.data }
    }

    /**
     * Called once the adapter is ready. We start observing [ArtistViewerViewModel.artistInfo]
     * from here — not from [onViewCreated] — so we're guaranteed the adapter exists when
     * the first (possibly instant, cached) value arrives.
     *
     * Since [artistInfo] is a [kotlinx.coroutines.flow.StateFlow], it replays its most recent
     * value to every new collector, so a cache hit that resolved before this method was called
     * will still be delivered correctly.
     */
    override fun onPageAdapterCreated() {
        viewLifecycleOwner.lifecycleScope.launch {
            artistViewerViewModel.artistInfo.collect { info ->
                pageAdapter?.setArtistInfo(info)
            }
        }
    }

    /**
     * Delegates sort re-ordering to the [ArtistViewerViewModel] without a database round-trip.
     */
    override fun resortPageData() {
        artistViewerViewModel.resort()
    }

    /**
     * Displays the artist overflow menu with play, shuffle, and send actions.
     *
     * @param view The anchor [View] for the popup.
     */
    /** The bar only makes sense while this page's songs are ordered by name. */
    override fun pageSongSortField(): Int = PagePreferences.getArtistSort()

    override fun onMenuClicked(view: View) {
        viewLifecycleOwner.lifecycleScope.launch {
            val currentData = artistViewerViewModel.data.value ?: return@launch

            SharedScrollViewPopup(
                    container = requireContainerView(),
                    anchorView = view,
                    menuItems = listOf(
                            PopupMenuItem(title = R.string.play, icon = R.drawable.ic_play),
                            PopupMenuItem(title = R.string.shuffle, icon = R.drawable.ic_shuffle),
                            PopupMenuItem(title = R.string.add_to_queue, icon = R.drawable.ic_add_to_queue),
                            PopupMenuItem(title = R.string.add_to_playlist, icon = R.drawable.ic_add_to_playlist),
                            PopupMenuItem(title = R.string.send, icon = R.drawable.ic_send)
                    ),
                    onMenuItemClick = {
                        when (it) {
                            R.string.play -> setMediaItems(currentData.songs.toMutableList(), 0)
                            R.string.shuffle -> shuffleMediaItems(currentData.songs)
                            R.string.add_to_queue -> currentData.songs.forEach { song -> MediaPlaybackManager.addToQueue(song) }
                            R.string.add_to_playlist -> parentFragmentManager.showAddMultipleToPlaylistDialog(currentData.songs)
                            R.string.send -> shareAudioList(currentData.songs)
                        }
                    },
                    onDismiss = {}
            ).show()
        }
    }

    companion object {
        const val TAG = "ArtistPage"

        /**
         * Creates a new instance of [ArtistPage] with the given [artist] bundled as arguments.
         *
         * @param artist The [Artist] whose data will be displayed in this fragment.
         * @return A new [ArtistPage] instance ready to be committed via a fragment transaction.
         */
        fun newInstance(artist: Artist): ArtistPage {
            val args = Bundle()
            // Strip the song paths before parceling — they can be huge for big libraries
            // and will blow past the 1 MB Binder transaction limit in no time. The
            // ViewModel fetches the songs fresh from the repository anyway.
            args.putParcelable(BundleConstants.ARTIST, artist.copy(songPaths = emptyList()))
            val fragment = ArtistPage()
            fragment.arguments = args
            return fragment
        }
    }
}

