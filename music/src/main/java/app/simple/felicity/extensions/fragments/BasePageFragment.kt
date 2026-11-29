package app.simple.felicity.extensions.fragments

import android.content.SharedPreferences
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.children
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.simple.felicity.R
import app.simple.felicity.adapters.ui.page.PageAdapter
import app.simple.felicity.callbacks.GeneralAdapterCallbacks
import app.simple.felicity.constants.CommonPreferencesConstants
import app.simple.felicity.decorations.fastscroll.AlphabetIndexBar
import app.simple.felicity.decorations.fastscroll.SlideFastScroller
import app.simple.felicity.decorations.itemdecorations.FooterSpacingItemDecoration
import app.simple.felicity.decorations.itemdecorations.PageSpacingItemDecoration
import app.simple.felicity.decorations.utils.RecyclerViewUtils.addItemDecorationSafely
import app.simple.felicity.dialogs.pages.PageSortDialog.Companion.showPageSortDialog
import app.simple.felicity.dialogs.songs.ShuffleDialog.Companion.showShuffleDialog
import app.simple.felicity.extensions.alphabet.AlphabetSections
import app.simple.felicity.preferences.AppearancePreferences
import app.simple.felicity.preferences.PagePreferences
import app.simple.felicity.preferences.UserInterfacePreferences
import app.simple.felicity.repository.models.Album
import app.simple.felicity.repository.models.Artist
import app.simple.felicity.repository.models.Audio
import app.simple.felicity.repository.models.Genre
import app.simple.felicity.repository.models.PageData
import app.simple.felicity.repository.sort.PageSort
import app.simple.felicity.ui.pages.AlbumArtistPage
import app.simple.felicity.ui.pages.AlbumPage
import app.simple.felicity.ui.pages.ArtistPage
import app.simple.felicity.ui.pages.GenrePage
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject
import kotlin.math.max

/**
 * Base fragment shared by all page panels:
 * [app.simple.felicity.ui.pages.AlbumPage], [app.simple.felicity.ui.pages.ArtistPage],
 * [app.simple.felicity.ui.pages.GenrePage], [app.simple.felicity.ui.pages.FolderPage],
 * [app.simple.felicity.ui.pages.YearPage], and [app.simple.felicity.ui.pages.PlaylistPage].
 *
 * Centralizes the [app.simple.felicity.adapters.ui.page.PageAdapter] lifecycle,
 * [app.simple.felicity.decorations.itemdecorations.PageSpacingItemDecoration] setup,
 * and the common [app.simple.felicity.callbacks.GeneralAdapterCallbacks] (song playback,
 * long-click menu, play/shuffle buttons, and cross-page navigation to artist/album/genre pages).
 *
 * Subclasses are responsible for:
 * - Inflating and exposing their binding's [androidx.recyclerview.widget.RecyclerView] via [pageRecyclerView].
 * - Supplying the correct [app.simple.felicity.adapters.ui.page.PageAdapter.PageType] via [pageType].
 * - Calling [collectPageData] in [onViewCreated] with their ViewModel's [kotlinx.coroutines.flow.StateFlow].
 * - Implementing [onMenuClicked] to display the page-specific overflow popup.
 * - Implementing [resortPageData] to trigger a re-sort on the page's ViewModel.
 *
 * @author Hamza417
 */
abstract class BasePageFragment : MediaFragment() {

    /** The [app.simple.felicity.adapters.ui.page.PageAdapter] backing the page's RecyclerView. Cleared automatically in [onDestroyView]. */
    protected var pageAdapter: PageAdapter? = null

    /** Remembers the most recent [PageData] so the page can rebuild itself when layout preferences change. */
    private var latestPageData: PageData? = null

    /**
     * The [androidx.recyclerview.widget.RecyclerView] rendered by this page. Typically, sourced
     * directly from the fragment's view binding after inflation.
     */
    protected abstract val pageRecyclerView: RecyclerView

    /**
     * Identifies the specific page type and supplies the model needed to build the
     * [PageAdapter] header and sections.
     */
    protected abstract val pageType: PageAdapter.PageType

    /**
     * Song names in the order the page shows them. Kept so the alphabet bar can be rebuilt when
     * only the scroll style changes and the page data therefore stays identical.
     */
    private var alphabetNames: List<String?>? = null
    private var alphabetOffset = 0
    private var alphabetScrollListener: RecyclerView.OnScrollListener? = null
    private var attachedAlphabetBar: AlphabetIndexBar? = null

    /**
     * Sort field the page's song list uses, or -1 when the page has no name sort. Subclasses
     * override this with the matching [PagePreferences] getter so the bar only appears where
     * letters actually mean something.
     */
    protected open fun pageSongSortField(): Int = -1

    /**
     * Called when the user taps the overflow menu button in the page header.
     * Each subclass shows its own popup with the appropriate action items.
     *
     * @param view The anchor [android.view.View] for the popup.
     */
    protected abstract fun onMenuClicked(view: View)

    /**
     * Called exactly once, right after [pageAdapter] is first created and attached to the
     * RecyclerView. Subclasses can override this to push additional data into the adapter
     * that wasn't available when the adapter was constructed — for example, a remotely
     * fetched artist info block that may have arrived before the adapter existed.
     *
     * The default implementation does nothing.
     */
    protected open fun onPageAdapterCreated() = Unit

    /**
     * Called when a page sort preference changes. Each subclass delegates to its
     * ViewModel's [resort][app.simple.felicity.viewmodels.viewer.AlbumViewerViewModel.resort]
     * method so that the song list is re-ordered without an additional database trip.
     */
    protected abstract fun resortPageData()

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        pageRecyclerView.requireAttachedMiniPlayer()
        pageRecyclerView.attachSlideScroller()
        postponeEnterTransition()
    }

    override fun onDestroyView() {
        alphabetScrollListener?.let { pageRecyclerView.removeOnScrollListener(it) }
        alphabetScrollListener = null
        alphabetNames = null
        removeAttachedAlphabetBar()
        pageAdapter = null
        super.onDestroyView()
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        super.onSharedPreferenceChanged(sharedPreferences, key)
        if (key != null && key in PagePreferences.ALL_PAGE_PREF_KEYS) {
            resortPageData()
        }
        if (key == UserInterfacePreferences.SONGS_FIRST_IN_PAGES) {
            latestPageData?.let { onPageData(it) }
        }
        if (key == UserInterfacePreferences.SONG_LIST_SCROLL_STYLE) {
            applyPageAlphabetBar()
        }
    }

    /**
     * Shows the alphabet bar for the page's songs, or the plain slider when the page is not
     * ordered by name. The bar is placed past the adapter's header and info blocks, so a cell
     * jump lands on the first song of that bucket.
     */
    private fun applyPageAlphabetBar() {
        val songCount = latestPageData?.songs?.size ?: 0
        // Ask the adapter where the songs begin: counting backwards from the item count also
        // swallows the sections pages put after the songs.
        val offset = (pageRecyclerView.adapter as? PageAdapter)
                ?.firstSongPosition()
                ?.takeIf { it != RecyclerView.NO_POSITION }
                ?: ((pageRecyclerView.adapter?.itemCount ?: 0) - songCount).coerceAtLeast(0)
        alphabetOffset = offset
        val sections = alphabetNames
                ?.let { AlphabetSections.forNames(it, UserInterfacePreferences.getSongListScrollStyle()) }
                ?.map { AlphabetSections.Section(it.label, it.position + offset) }

        if (sections.isNullOrEmpty()) {
            removeAttachedAlphabetBar()
            pageRecyclerView.setSlideScrollerVisible(true)
            return
        }

        // All pages share the activity's container, so a bar left behind by the previous page
        // still carries its own cells; drop it and attach a fresh one for this page.
        removeAttachedAlphabetBar()
        val bar = AlphabetIndexBar.attach(pageRecyclerView)
        attachedAlphabetBar = bar
        bar.setContentInsets(top = statusBarInset() + dp(8), bottom = pageFooterInset())
        bar.setCells(sections.map { AlphabetIndexBar.Cell(it.label, it.position) })
        bar.post { pageRecyclerView.takeIf { isAdded }?.let { syncPageAlphabetBar(it) } }
        bar.setOnCellSelectedListener { cell ->
            if (cell.position >= 0) {
                (pageRecyclerView.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(
                        /* position = */ cell.position,
                        /* offset = */ dp(8))
            }
        }

        if (alphabetScrollListener == null) {
            alphabetScrollListener = object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    syncPageAlphabetBar(recyclerView)
                }

                override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                    syncPageAlphabetBar(recyclerView)
                }
            }.also { pageRecyclerView.addOnScrollListener(it) }
        }
        syncPageAlphabetBar(pageRecyclerView)
        pageRecyclerView.setSlideScrollerVisible(false)
    }

    /** Keeps the filled cell on the bucket of the first visible row. */
    private fun syncPageAlphabetBar(recyclerView: RecyclerView) {
        val bar = attachedAlphabetBar ?: return
        val layoutManager = recyclerView.layoutManager as? LinearLayoutManager ?: return
        // The row straddling the top edge usually belongs to the previous letter, so prefer the
        // first completely visible row before falling back to the partially visible one.
        val position = layoutManager.findFirstCompletelyVisibleItemPosition()
                .takeIf { it != RecyclerView.NO_POSITION }
                ?: layoutManager.findFirstVisibleItemPosition()
        if (position != RecyclerView.NO_POSITION) {
            // Cells already key by adapter position, so the raw first-visible position maps onto
            // them directly; the header and info blocks simply fall before the first cell.
            bar.setCurrentPosition(position)
        }
    }

    /** Pages draw their header inside the list, so only the status bar has to be cleared. */
    private fun statusBarInset(): Int {
        val insets = runCatching { ViewCompat.getRootWindowInsets(requireView()) }.getOrNull()
        return insets?.getInsets(WindowInsetsCompat.Type.statusBars())?.top ?: 0
    }

    /** The list already reserves the mini player's footprint through a footer decoration. */
    private fun pageFooterInset(): Int {
        for (i in 0 until pageRecyclerView.itemDecorationCount) {
            val decoration = pageRecyclerView.getItemDecorationAt(i)
            if (decoration is FooterSpacingItemDecoration) {
                return decoration.footerHeight + dp(8)
            }
        }
        return dp(80)
    }

    private fun RecyclerView.attachSlideScroller() {
        // Same shared container: drop whatever slider the previous page left behind.
        (parent as? ViewGroup)?.children?.filterIsInstance<SlideFastScroller>()
                ?.forEach { (it.parent as? ViewGroup)?.removeView(it) }
        val scroller = SlideFastScroller.attach(this)
        scroller.setFadeToIdleMode(true)
        scroller.setEnabledWhileEmpty(false)
        scroller.setIdleAlpha(0.4F)
        // Pages carry no spacing decorations, so hand the track its insets: otherwise the thumb
        // travels under the status bar and hides behind the mini player.
        applyScrollerInsets(scroller)
    }

    private fun applyScrollerInsets(scroller: SlideFastScroller) {
        val apply = {
            scroller.setTrackTopPadding(statusBarInset() + dp(8))
            scroller.setTrackBottomPadding(pageFooterInset())
        }
        apply()
        // The window insets and the footer spacing can settle a frame later.
        scroller.post { if (isAdded) apply() }
    }

    /** The slide scroller drops its instance on attach, so look it up by type to toggle it. */
    private fun RecyclerView.setSlideScrollerVisible(visible: Boolean) {
        (parent as? ViewGroup)?.children?.filterIsInstance<SlideFastScroller>()
                ?.forEach { it.visibility = if (visible) View.VISIBLE else View.GONE }
    }

    private fun RecyclerView.detachPageAlphabetBar() {
        val container = parent as? ViewGroup ?: return
        container.children.filterIsInstance<AlphabetIndexBar>().forEach { container.removeView(it) }
    }

    /** Drops the bar this page attached, or any bar a previous page left in the shared container. */
    private fun removeAttachedAlphabetBar() {
        val bar = attachedAlphabetBar
                ?: (pageRecyclerView.parent as? ViewGroup)
                        ?.children
                        ?.filterIsInstance<AlphabetIndexBar>()
                        ?.firstOrNull()
        (bar?.parent as? ViewGroup)?.removeView(bar)
        attachedAlphabetBar = null
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    /**
     * Collects [app.simple.felicity.repository.models.PageData] emissions from [dataFlow] on
     * the [androidx.lifecycle.Lifecycle.State.CREATED] lifecycle and forwards each non-null
     * value to [onPageData]. Call this once from [onViewCreated], passing your ViewModel's
     * data [kotlinx.coroutines.flow.StateFlow].
     *
     * @param dataFlow A lambda returning the [kotlinx.coroutines.flow.StateFlow] to observe.
     */
    protected fun collectPageData(dataFlow: () -> StateFlow<PageData?>) {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.CREATED) {
                dataFlow().collect { data ->
                    data?.let { onPageData(it) }
                }
            }
        }
    }

    /**
     * Applies [app.simple.felicity.decorations.itemdecorations.PageSpacingItemDecoration]
     * (only once, guarded by class-type check), creates or updates the [PageAdapter], and
     * starts the shared-element transition. Invoked for every new [PageData] emission.
     *
     * @param data The latest [PageData] with songs, albums, artists, and genres.
     */
    private fun onPageData(data: PageData) {
        latestPageData = data
        val horPad = resources.getDimensionPixelSize(R.dimen.padding_10)
        pageRecyclerView.addItemDecorationSafely(
                PageSpacingItemDecoration(horPad, AppearancePreferences.getListSpacing().toInt()))

        if (pageAdapter == null) {
            pageAdapter = PageAdapter(data, pageType)
            pageRecyclerView.adapter = pageAdapter
            setupAdapterCallbacks()
            onPageAdapterCreated()
        } else {
            pageAdapter?.updateData(data)
            if (pageRecyclerView.adapter == null) {
                pageRecyclerView.adapter = pageAdapter
            }
        }

        alphabetNames = if (pageSongSortField() == CommonPreferencesConstants.BY_TITLE) {
            data.songs.map { it.title ?: it.name }
        } else {
            null
        }
        applyPageAlphabetBar()

        requireView().startTransitionOnPreDraw()
    }

    /**
     * Called when the user taps the sort button. Defaults to opening [PageSortDialog]
     * with the current page's type key. Subclasses like PlaylistPage can override this
     * to show a per-playlist sort dialog that persists the preference to the database
     * instead of using the shared global sort preference.
     */
    protected open fun onSortDialogRequested(view: View) {
        childFragmentManager.showPageSortDialog(resolvePageTypeKey())
    }

    /**
     * Returns the [PageSort] page-type string constant that matches the current [pageType].
     * Used when opening the [app.simple.felicity.dialogs.pages.PageSortDialog].
     */
    private fun resolvePageTypeKey(): String {
        return when (pageType) {
            is PageAdapter.PageType.AlbumPage -> PageSort.PAGE_TYPE_ALBUM
            is PageAdapter.PageType.ArtistPage -> PageSort.PAGE_TYPE_ARTIST
            is PageAdapter.PageType.ComposerPage -> PageSort.PAGE_TYPE_COMPOSER
            is PageAdapter.PageType.GenrePage -> PageSort.PAGE_TYPE_GENRE
            is PageAdapter.PageType.FolderPage -> PageSort.PAGE_TYPE_FOLDER
            is PageAdapter.PageType.YearPage -> PageSort.PAGE_TYPE_YEAR
            is PageAdapter.PageType.PlaylistPage -> PageSort.PAGE_TYPE_PLAYLIST
        }
    }

    /**
     * Registers all shared [app.simple.felicity.callbacks.GeneralAdapterCallbacks] on the
     * [PageAdapter]. Navigation callbacks (artist, album, genre) and playback callbacks
     * (song click, play, shuffle) are identical across all page types. The menu callback
     * delegates to [onMenuClicked]; the sort callback opens [app.simple.felicity.dialogs.pages.PageSortDialog].
     */
    private fun setupAdapterCallbacks() {
        pageAdapter?.setArtistAdapterListener(object : GeneralAdapterCallbacks {
            override fun onSongClicked(songs: MutableList<Audio>, position: Int, view: View) {
                
            }

            override fun onSongLongClicked(songs: List<Audio>, position: Int, imageView: ImageView?) {
                openSongsMenu(songs, position, imageView)
            }

            override fun onPlayClicked(audios: MutableList<Audio>, position: Int) {
                
            }

            override fun onShuffleClicked(audios: MutableList<Audio>, position: Int) {
                
            }

            override fun onShuffleLongClicked(audios: List<Audio?>?, position: Int) {
                childFragmentManager.showShuffleDialog()
            }

                        override fun onArtistClicked(artists: List<Artist>, position: Int, view: View) {
                openFragment(ArtistPage.newInstance(artists[position]), ArtistPage.TAG)
            }

            override fun onAlbumArtistClicked(artists: List<Artist>, position: Int, view: View) {
                openFragment(AlbumArtistPage.newInstance(artists[position]), AlbumArtistPage.TAG)
            }

            override fun onAlbumClicked(albums: List<Album>, position: Int, view: View) {
                openFragment(AlbumPage.newInstance(albums[position]), AlbumPage.TAG)
            }

            override fun onGenreClicked(genre: Genre, view: View) {
                openFragment(GenrePage.newInstance(genre), GenrePage.TAG)
            }

            override fun onMenuClicked(view: View) {
                this@BasePageFragment.onMenuClicked(view)
            }

            override fun onSortClicked(view: View) {
                onSortDialogRequested(view)
            }
        })
    }
}