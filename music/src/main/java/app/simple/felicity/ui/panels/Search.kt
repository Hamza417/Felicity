package app.simple.felicity.ui.panels

import android.content.SharedPreferences
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import app.simple.felicity.R
import app.simple.felicity.adapters.ui.lists.AdapterSearch
import app.simple.felicity.callbacks.GeneralAdapterCallbacks
import app.simple.felicity.databinding.FragmentSearchBinding
import app.simple.felicity.databinding.HeaderSearchBinding
import app.simple.felicity.decorations.highlight.HighlightTextView
import app.simple.felicity.decorations.views.AppHeader
import app.simple.felicity.dialogs.app.GenericListStyleDialog
import app.simple.felicity.dialogs.app.GenericListStyleDialog.Companion.showListStyleDialog
import app.simple.felicity.dialogs.app.TotalTime.Companion.showTotalTime
import app.simple.felicity.dialogs.search.SearchFilter.Companion.showSearchFilter
import app.simple.felicity.dialogs.search.SearchSort.Companion.showSearchSort
import app.simple.felicity.extensions.fragments.PanelFragment
import app.simple.felicity.models.SearchCategoryFilter
import app.simple.felicity.models.SearchResults
import app.simple.felicity.preferences.SearchPreferences
import app.simple.felicity.repository.models.Album
import app.simple.felicity.repository.models.Artist
import app.simple.felicity.repository.models.Audio
import app.simple.felicity.repository.models.Genre
import app.simple.felicity.repository.models.YearGroup
import app.simple.felicity.repository.sort.SearchSort.setSearchSort
import app.simple.felicity.repository.utils.SearchFolderFilter
import app.simple.felicity.shared.utils.TimeUtils.toDynamicTimeString
import app.simple.felicity.shared.utils.ViewUtils.gone
import app.simple.felicity.shared.utils.ViewUtils.visible
import app.simple.felicity.ui.pages.AlbumPage
import app.simple.felicity.ui.pages.ArtistPage
import app.simple.felicity.ui.pages.ComposerPage
import app.simple.felicity.ui.pages.GenrePage
import app.simple.felicity.ui.pages.YearPage
import app.simple.felicity.viewmodels.panels.SearchViewModel
import kotlinx.coroutines.launch

/**
 * Search panel that performs a full-library search across songs, albums, artists,
 * genres, composers, and years using a single [AdapterSearch] with multiple view types.
 * Results are separated by labeled section headers that are part of the same flat item
 * list. A filter button allows toggling which categories are searched.
 * Search queries are debounced by 300 ms in [SearchViewModel] to avoid excessive
 * database queries while the user is typing.
 *
 * @author Hamza417
 */
class Search : PanelFragment() {

    private lateinit var binding: FragmentSearchBinding
    private lateinit var headerBinding: HeaderSearchBinding

    private var adapterSearch: AdapterSearch? = null
    private var gridLayoutManager: GridLayoutManager? = null
    private var wasFolderFilterActive = false

    /**
     * This will keep the query and search results until the activity is alive.
     */
    private val searchViewModel: SearchViewModel by viewModels({ requireActivity() })

    override fun onCreateView(
            inflater: LayoutInflater,
            container: ViewGroup?,
            savedInstanceState: Bundle?): View {
        binding = FragmentSearchBinding.inflate(inflater, container, false)
        headerBinding = HeaderSearchBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        wasFolderFilterActive = false

        binding.recyclerView.requireAttachedMiniPlayer()
        binding.appHeader.setContentView(headerBinding.root)
        binding.appHeader.attachTo(binding.recyclerView, AppHeader.ScrollMode.HIDE_ON_SCROLL)
        binding.recyclerView.attachSlideFastScroller()
        headerBinding.clearButton.gone()

        headerBinding.editText.showInput()

        gridLayoutManager = GridLayoutManager(
                requireContext(), SearchPreferences.getGridSize().spanCount
        )
        binding.recyclerView.layoutManager = gridLayoutManager

        setupAdapters()
        setupClickListeners()
        updateEmptyStatePadding()

        binding.appHeader.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateEmptyStatePadding()
        }

        // Restore previous query to the EditText
        viewLifecycleOwner.lifecycleScope.launch {
            searchViewModel.searchQuery.collect { query ->
                if (headerBinding.editText.text.toString() != query) {
                    headerBinding.editText.setText(query)
                    headerBinding.editText.setSelection(query.length)
                }
                if (query.isNotEmpty()) {
                    headerBinding.clearButton.visible(animate = true)
                } else {
                    headerBinding.clearButton.gone(animate = true)
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    searchViewModel.searchResults.collect { results ->
                        updateSearchResults(results)
                        updateEmptyState(results, searchViewModel.folderFilter.value)

                        if (results.isEmpty()) {
                            headerBinding.scroll.gone(true)
                        } else {
                            headerBinding.scroll.visible(true)
                        }
                    }
                }

                launch {
                    searchViewModel.folderFilter.collect { folderFilter ->
                        updateFolderFilterIndicator(folderFilter)
                        updateFilterButtonHighlight(searchViewModel.categoryFilter.value, folderFilter)
                        updateEmptyState(searchViewModel.searchResults.value, folderFilter)
                    }
                }

                launch {
                    searchViewModel.categoryFilter.collect { categoryFilter ->
                        updateFilterButtonHighlight(categoryFilter, searchViewModel.folderFilter.value)
                    }
                }
            }
        }
    }

    override fun onDestroyView() {
        adapterSearch = null
        gridLayoutManager = null
        super.onDestroyView()
    }

    private fun setupAdapters() {
        adapterSearch = AdapterSearch().also { adapter ->
            adapter.setGeneralAdapterCallbacks(object : GeneralAdapterCallbacks {
                override fun onSongClicked(songs: MutableList<Audio>, position: Int, view: View) {
                    setMediaItems(songs, position)
                }

                override fun onSongLongClicked(audios: MutableList<Audio>, position: Int, imageView: ImageView?) {
                    openSongsMenu(audios, position, imageView)
                }

                override fun onAlbumClicked(albums: MutableList<Album>, position: Int, view: View) {
                    openFragment(AlbumPage.newInstance(albums[position]), AlbumPage.TAG)
                }

                override fun onAlbumLongClicked(albums: List<Album>, position: Int, imageView: ImageView?) {
                    openAlbumMenu(albums[position], imageView)
                }

                override fun onArtistClicked(artist: MutableList<Artist>, position: Int, view: View) {
                    openFragment(ArtistPage.newInstance(artist[position]), ArtistPage.TAG)
                }

                override fun onArtistLongClicked(artists: List<Artist>, position: Int, imageView: ImageView?) {
                    openArtistMenu(artists[position], imageView)
                }

                override fun onGenreClicked(genre: Genre, view: View) {
                    openFragment(GenrePage.newInstance(genre), GenrePage.TAG)
                }

                override fun onComposerClicked(composers: List<Artist>, position: Int, view: View) {
                    openFragment(ComposerPage.newInstance(composers[position]), ComposerPage.TAG)
                }

                override fun onYearGroupClicked(yearGroup: YearGroup, view: View) {
                    openFragment(YearPage.newInstance(yearGroup), YearPage.TAG)
                }
            })
        }

        binding.recyclerView.adapter = adapterSearch

        gridLayoutManager?.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int {
                val spanCount = gridLayoutManager?.spanCount ?: 1
                val adapter = adapterSearch ?: return 1
                if (position < 0 || position >= adapter.itemCount) return 1
                return when (adapter.getItemViewType(position)) {
                    AdapterSearch.VIEW_TYPE_SONG_LIST,
                    AdapterSearch.VIEW_TYPE_SONG_GRID,
                    AdapterSearch.VIEW_TYPE_SONG_LABEL,
                    AdapterSearch.VIEW_TYPE_ALBUM_GRID,
                    AdapterSearch.VIEW_TYPE_ARTIST_GRID,
                    AdapterSearch.VIEW_TYPE_GENRE_GRID,
                    AdapterSearch.VIEW_TYPE_COMPOSER_GRID,
                    AdapterSearch.VIEW_TYPE_YEAR_GRID -> 1
                    else -> spanCount
                }
            }
        }
    }

    private fun setupClickListeners() {
        headerBinding.editText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) =
                Unit

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) =
                Unit

            override fun afterTextChanged(s: Editable?) {
                searchViewModel.setSearchQuery(s?.toString() ?: "")
                if (s?.isNotEmpty() == true) {
                    headerBinding.clearButton.visible(true)
                } else {
                    headerBinding.clearButton.gone(true)
                }
            }
        })

        headerBinding.filter.setOnClickListener {
            childFragmentManager.showSearchFilter()
        }

        headerBinding.menu.setOnClickListener {
            openPreferencesPanel()
        }

        headerBinding.listStyle.setOnClickListener {
            childFragmentManager.showListStyleDialog(GenericListStyleDialog.Companion.PANEL.SEARCH)
        }

        headerBinding.sortStyle.setOnClickListener {
            childFragmentManager.showSearchSort()
        }

        headerBinding.scroll.setOnClickListener {
            binding.recyclerView.smoothScrollToPosition(0)
        }

        headerBinding.clearButton.setOnClickListener {
            headerBinding.editText.text?.clear()
        }

        headerBinding.folderFilterChip.setOnClickListener {
            childFragmentManager.showSearchFilter()
        }

        headerBinding.folderFilterClear.setOnClickListener {
            searchViewModel.clearFolderFilters()
        }

        binding.emptyClearFolderFilter.setOnClickListener {
            searchViewModel.clearFolderFilters()
        }
    }

    private fun updateEmptyStatePadding() {
        val horizontal = resources.getDimensionPixelSize(R.dimen.padding_30)
        val top = binding.appHeader.height + resources.getDimensionPixelSize(R.dimen.padding_15)
        val bottom = resources.getDimensionPixelSize(R.dimen.mini_player_height)
        binding.emptyState.setPadding(horizontal, top, horizontal, bottom)
    }

    private fun updateFolderFilterIndicator(folderFilter: SearchFolderFilter) {
        if (!folderFilter.isActive()) {
            wasFolderFilterActive = false
            headerBinding.folderFilterChip.gone()
            headerBinding.folderFilterClear.gone()
            return
        }

        val folders = folderFilter.folderPaths
        headerBinding.folderFilterChip.text = if (folders.size == 1) {
            SearchFolderFilter.displayNameOf(folders.first())
        } else {
            resources.getQuantityString(R.plurals.x_folders_count, folders.size, folders.size)
        }
        headerBinding.folderFilterChip.visible()
        headerBinding.folderFilterClear.visible()

        if (!wasFolderFilterActive) {
            headerBinding.strip.post { headerBinding.strip.smoothScrollTo(0, 0) }
        }
        wasFolderFilterActive = true
    }

    private fun updateFilterButtonHighlight(categoryFilter: SearchCategoryFilter, folderFilter: SearchFolderFilter) {
        val categoryRestricted = !categoryFilter.songsEnabled ||
                !categoryFilter.albumsEnabled ||
                !categoryFilter.artistsEnabled ||
                !categoryFilter.genresEnabled ||
                !categoryFilter.composersEnabled ||
                !categoryFilter.yearsEnabled

        headerBinding.filter.setUseAccentColor(folderFilter.isActive() || categoryRestricted)
    }

    private fun updateEmptyState(results: SearchResults, folderFilter: SearchFolderFilter) {
        val showEmpty = results.executedQuery.isNotBlank() && results.isEmpty()
        if (!showEmpty) {
            binding.emptyState.gone()
            return
        }

        binding.emptyState.visible()

        if (folderFilter.isActive()) {
            val folders = folderFilter.folderPaths
            val folderSummary = if (folders.size == 1) {
                SearchFolderFilter.readablePathOf(folders.first())
            } else {
                resources.getQuantityString(R.plurals.x_folders_selected, folders.size, folders.size)
            }

            binding.emptyIcon.setIcon(R.drawable.ic_folder, false)
            binding.emptySubtitle.text = if (folderFilter.recursive) {
                getString(R.string.no_results_in_folder_hint, folderSummary)
            } else {
                getString(R.string.no_results_in_folder_direct_hint, folderSummary)
            }
            binding.emptyClearFolderFilter.visible()
        } else {
            binding.emptyIcon.setIcon(R.drawable.ic_search, false)
            binding.emptySubtitle.text = getString(R.string.no_results_hint)
            binding.emptyClearFolderFilter.gone()
        }
    }

    override fun getShuffleButton(): HighlightTextView {
        return headerBinding.shuffle
    }

    override fun onShuffleClicked() {
        super.onShuffleClicked()
        shuffleMediaItems(searchViewModel.searchResults.value.songs)
    }

    private fun updateSearchResults(results: SearchResults) {
        val songsHeader = getString(R.string.songs)
        val albumsHeader = getString(R.string.albums)
        val artistsHeader = getString(R.string.artists)
        val genresHeader = getString(R.string.genres)
        val composersHeader = getString(R.string.composers)
        val yearsHeader = getString(R.string.years)

        adapterSearch?.submitResults(
                results = results,
                songsHeader = songsHeader,
                albumsHeader = albumsHeader,
                artistsHeader = artistsHeader,
                genresHeader = genresHeader,
                composersHeader = composersHeader,
                yearsHeader = yearsHeader
        )

        headerBinding.sortStyle.setSearchSort()

        if (results.songs.isNotEmpty()) {
            headerBinding.chipSongs.visible()
            headerBinding.hours.visible()
            headerBinding.shuffle.visible()
            headerBinding.chipSongs.text = getString(R.string.x_songs, results.songs.size)
            headerBinding.hours.text = results.songs.sumOf { it.duration }.toDynamicTimeString()
            headerBinding.chipSongs.setOnClickListener {
                scrollToSection(songsHeader)
            }
        } else {
            headerBinding.chipSongs.gone()
            headerBinding.hours.gone()
            headerBinding.shuffle.gone()
        }

        // Albums chip: show count and wire scroll, hide when empty.
        if (results.albums.isNotEmpty()) {
            headerBinding.chipAlbums.visible()
            headerBinding.chipAlbums.text = getString(R.string.x_albums, results.albums.size)
            headerBinding.chipAlbums.setOnClickListener {
                scrollToSection(albumsHeader)
            }
        } else {
            headerBinding.chipAlbums.gone()
        }

        // Artists chip: show count and wire scroll, hide when empty.
        if (results.artists.isNotEmpty()) {
            headerBinding.chipArtists.visible()
            headerBinding.chipArtists.text = getString(R.string.x_artists, results.artists.size)
            headerBinding.chipArtists.setOnClickListener {
                scrollToSection(artistsHeader)
            }
        } else {
            headerBinding.chipArtists.gone()
        }

        // Genres chip: show count and wire scroll, hide when empty.
        if (results.genres.isNotEmpty()) {
            headerBinding.chipGenres.visible()
            headerBinding.chipGenres.text = getString(R.string.x_genres, results.genres.size)
            headerBinding.chipGenres.setOnClickListener {
                scrollToSection(genresHeader)
            }
        } else {
            headerBinding.chipGenres.gone()
        }

        // Composers chip: show count and wire scroll, hide when empty.
        if (results.composers.isNotEmpty()) {
            headerBinding.chipComposers.visible()
            headerBinding.chipComposers.text = getString(R.string.x_composers, results.composers.size)
            headerBinding.chipComposers.setOnClickListener {
                scrollToSection(composersHeader)
            }
        } else {
            headerBinding.chipComposers.gone()
        }

        // Years chip: show count and wire scroll, hide when empty.
        if (results.years.isNotEmpty()) {
            headerBinding.chipYears.visible()
            headerBinding.chipYears.text = getString(R.string.x_years, results.years.size)
            headerBinding.chipYears.setOnClickListener {
                scrollToSection(yearsHeader)
            }
        } else {
            headerBinding.chipYears.gone()
        }

        headerBinding.hours.setOnClickListener {
            childFragmentManager.showTotalTime(
                    totalTime = results.songs.sumOf { it.duration },
                    count = results.songs.size
            )
        }
    }

    /**
     * Smoothly scrolls the RecyclerView to the section header whose title matches [headerTitle].
     * If the section is not present in the current adapter list, this is a no-op.
     *
     * @param headerTitle The exact label used for the target section header.
     */
    private fun scrollToSection(headerTitle: String) {
        val position = adapterSearch?.getSectionPosition(headerTitle) ?: return
        if (position >= 0) {
            (binding.recyclerView.layoutManager as GridLayoutManager)
                .scrollToPositionWithOffset(
                        position,
                        /* offset = */
                        binding.appHeader.height + resources.getDimensionPixelSize(R.dimen.padding_8))
        }
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        super.onSharedPreferenceChanged(sharedPreferences, key)
        when (key) {
            SearchPreferences.SONG_SORT -> {
                headerBinding.sortStyle.setSearchSort()
            }

            SearchPreferences.GRID_SIZE_PORTRAIT, SearchPreferences.GRID_SIZE_LANDSCAPE -> {
                val newMode = SearchPreferences.getGridSize()
                gridLayoutManager?.spanCount = newMode.spanCount
                adapterSearch?.layoutMode = newMode
                binding.recyclerView.beginDelayedTransition()
                adapterSearch?.notifyItemRangeChanged(0, binding.recyclerView.adapter?.itemCount ?: 0)
            }
        }
    }

    companion object {
        const val TAG = "Search"

        fun newInstance(): Search {
            val args = Bundle()
            val fragment = Search()
            fragment.arguments = args
            return fragment
        }
    }
}