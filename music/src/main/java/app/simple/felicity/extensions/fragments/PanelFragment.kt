package app.simple.felicity.extensions.fragments

import android.view.View
import android.view.ViewGroup
import android.view.animation.AlphaAnimation
import android.view.animation.Animation
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.children
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.simple.felicity.R
import app.simple.felicity.constants.CommonPreferencesConstants
import app.simple.felicity.decorations.fastscroll.AlphabetIndexBar
import app.simple.felicity.decorations.itemdecorations.FooterSpacingItemDecoration
import app.simple.felicity.decorations.fastscroll.SectionedFastScroller
import app.simple.felicity.decorations.fastscroll.SlideFastScroller
import app.simple.felicity.decorations.utils.TextViewUtils.setStartDrawable
import app.simple.felicity.decorations.views.AppHeader
import app.simple.felicity.extensions.alphabet.AlphabetSections
import android.content.SharedPreferences
import app.simple.felicity.preferences.BehaviourPreferences
import app.simple.felicity.preferences.MainPreferences
import app.simple.felicity.preferences.UserInterfacePreferences
import app.simple.felicity.shared.utils.BarHeight
import app.simple.felicity.shared.utils.ViewUtils.gone
import app.simple.felicity.shared.utils.ViewUtils.visible
import app.simple.felicity.ui.panels.Search

open class PanelFragment : MediaFragment() {

    protected val isLandscape: Boolean by lazy {
        BarHeight.isLandscape(requireContext())
    }

    protected fun RecyclerView.requireAttachedSectionScroller(
            sections: List<SectionedFastScroller.Position>,
            header: AppHeader,
            view: View) {
        val sectionedFastScroller = SectionedFastScroller.attach(this)
        sectionedFastScroller.setPositions(sections)
        sectionedFastScroller.setOnPositionSelectedListener { position ->
            val layoutManager = this.layoutManager as? GridLayoutManager ?: return@setOnPositionSelectedListener
            layoutManager.scrollToPositionWithOffset(
                    /* position = */ position.index,
                    /* offset = */ resources.getDimensionPixelSize(R.dimen.padding_8) + header.height + paddingTop)

            if (position.index > 10) {
                header.hideHeader()
            } else {
                header.showHeader()
            }

            header.resumeAutoBehavior()

            post {
                val currentSectionIndex = sections.indexOf(position)
                val nextIndex = if (currentSectionIndex + 1 < sections.size) {
                    sections[currentSectionIndex + 1].index
                } else {
                    sections.last().index
                }

                for (i in position.index until nextIndex) {
                    try {
                        val itemView = layoutManager.findViewByPosition(i)
                        itemView?.let { view ->
                            val blink = AlphaAnimation(1f, 0f).apply {
                                duration = 300
                                repeatCount = 3 // 2 blinks
                                repeatMode = Animation.REVERSE
                            }
                            view.startAnimation(blink)
                        }
                    } catch (_: IndexOutOfBoundsException) {
                        // Ignore
                    }
                }
            }
        }

        sectionedFastScroller.setVisibilityListener(object : SectionedFastScroller.VisibilityListener {
            override fun onShowStart() {
                super.onShowStart()
                hideMiniPlayer()
            }

            override fun onHideStart() {
                super.onHideStart()
                showMiniPlayer()
            }
        })

        view.setOnClickListener {
            sectionedFastScroller.show(animated = true)
        }
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        super.onSharedPreferenceChanged(sharedPreferences, key)

        if (key == UserInterfacePreferences.SONG_LIST_SCROLL_STYLE) {
            lastAlphabetBind?.invoke()
        }
    }

    private val alphabetScrollListener = object : RecyclerView.OnScrollListener() {
        override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
            syncAlphabetBarWithScroll(recyclerView)
        }

        override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
            syncAlphabetBarWithScroll(recyclerView)
        }
    }

    // Keyed to the RecyclerView rather than a boolean: the panel's view is recreated when the
    // user navigates away and back, and a plain flag would survive the view and make the new
    // list skip the listener, leaving the alphabet bar without a highlight.
    private var alphabetScrollListenerRecyclerView: RecyclerView? = null
    private var alphabetHeader: AppHeader? = null

    /** Keeps the filled cell on the bucket of the first row the user can actually read. */
    private fun syncAlphabetBarWithScroll(recyclerView: RecyclerView) {
        val parent = recyclerView.parent as? ViewGroup ?: return
        val bar = parent.children.filterIsInstance<AlphabetIndexBar>().firstOrNull() ?: return
        val layoutManager = recyclerView.layoutManager as? LinearLayoutManager ?: return
        val topInset = alphabetHeader?.let { headerBottom(it) } ?: bar.contentTopInset
        val position = firstReadablePosition(layoutManager, topInset)
        if (position != RecyclerView.NO_POSITION) {
            bar.setCurrentPosition(position)
        }
    }

    /**
     * The floating header covers the top rows, and the layout manager still counts them as
     * visible, so anchoring on the viewport would mark the bucket hidden behind the header.
     * Using the header's current bottom keeps the marker on the first readable row, which is
     * also the row a jump parks at that line - so the tapped bucket stays lit.
     */
    private fun firstReadablePosition(layoutManager: LinearLayoutManager, topInset: Int): Int {
        val first = layoutManager.findFirstVisibleItemPosition()
        if (first == RecyclerView.NO_POSITION) return first

        if (topInset <= 0) {
            return layoutManager.findFirstCompletelyVisibleItemPosition()
                    .takeIf { it != RecyclerView.NO_POSITION }
                    ?: first
        }

        for (i in first..layoutManager.findLastVisibleItemPosition()) {
            val row = layoutManager.findViewByPosition(i) ?: continue
            if (row.top >= topInset) return i
        }
        return first
    }

    /**
     * Bottom edge of the floating header in list coordinates. It shrinks with the header's
     * translation, but never rises above the status bar the list also draws underneath.
     */
    private fun headerBottom(header: AppHeader): Int {
        val statusBar = view?.let { root ->
            runCatching { ViewCompat.getRootWindowInsets(root) }
                    .getOrNull()
                    ?.getInsets(WindowInsetsCompat.Type.statusBars())
                    ?.top ?: 0
        } ?: 0
        return maxOf(statusBar, header.height + header.translationY.toInt())
    }

    /**
     * Attaches (or reuses) the alphabet index bar and wires jumps to the same offset
     * formula used by the grid overlay scroller.
     */
    protected fun RecyclerView.requireAttachedAlphabetBar(
            sections: List<AlphabetSections.Section>,
            header: AppHeader): AlphabetIndexBar {
        val bar = AlphabetIndexBar.attach(this) // idempotent
        pinInsetsToHeader(bar, header)
        alphabetHeader = header
        bar.setCells(sections.map { AlphabetIndexBar.Cell(it.label, it.position) })
        bar.setOnCellSelectedListener { cell ->
            if (cell.position >= 0) {
                (layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(
                        /* position = */ cell.position,
                        /* offset = */ resources.getDimensionPixelSize(R.dimen.padding_8) + headerBottom(header) + paddingTop
                )
            }
        }

        if (alphabetScrollListenerRecyclerView !== this) {
            alphabetScrollListenerRecyclerView?.removeOnScrollListener(alphabetScrollListener)
            addOnScrollListener(alphabetScrollListener)
            alphabetScrollListenerRecyclerView = this
        }
        syncAlphabetBarWithScroll(this)
        // The list is usually restored before its first layout, when no row reports a position
        // yet; re-sync once the layout has placed the rows so the marker is lit on return.
        val list = this
        post { syncAlphabetBarWithScroll(list) }
        return bar
    }

    /**
     * Draws the grid overlay scroller and, when [names] is not null, swaps the slider for the
     * alphabet bar built from those names. Pass null to keep the default affordances.
     */
    private var lastAlphabetBind: (() -> Unit)? = null

    protected fun RecyclerView.bindAlphabetBar(
            names: List<String?>?,
            header: AppHeader,
            view: View,
            fallback: () -> List<SectionedFastScroller.Position>) {
        // The list rarely changes when only the scroll style does, so remember how the bar was
        // built and rebuild it from the same names instead of waiting for a new data emission.
        lastAlphabetBind = { bindAlphabetBar(names, header, view, fallback) }

        val sections = names?.let {
            AlphabetSections.forNames(it, UserInterfacePreferences.getSongListScrollStyle())
        }

        // In alphabet mode the grid overlay and the vertical bar share one set of buckets.
        requireAttachedSectionScroller(
                sections = sections?.map { SectionedFastScroller.Position(it.label, it.position) } ?: fallback(),
                header = header,
                view = view
        )

        if (sections != null) {
            requireAttachedAlphabetBar(sections, header)
            showSlideFastScroller(visible = false)
        } else {
            detachAlphabetBar()
            showSlideFastScroller(visible = true)
        }
    }

    protected fun RecyclerView.detachAlphabetBar() {
        removeOnScrollListener(alphabetScrollListener)
        alphabetScrollListenerRecyclerView = null
        alphabetHeader = null
        val parent = parent as? ViewGroup ?: return
        parent.children.filterIsInstance<AlphabetIndexBar>().forEach { parent.removeView(it) }
    }

    /** The slide scroller drops its instance on attach, so look it up by type to toggle it. */
    protected fun RecyclerView.showSlideFastScroller(visible: Boolean) {
        val parent = parent as? ViewGroup ?: return
        parent.children.filterIsInstance<SlideFastScroller>()
                .forEach { it.visibility = if (visible) View.VISIBLE else View.GONE }
    }

    /**
     * The list already reserves the mini player's footprint through a footer decoration, so the
     * bar borrows the same number instead of guessing at the card height.
     */
    private fun RecyclerView.miniPlayerInset(): Int {
        for (i in 0 until itemDecorationCount) {
            val decoration = getItemDecorationAt(i)
            if (decoration is FooterSpacingItemDecoration) {
                return decoration.footerHeight + dp(8)
            }
        }
        return resources.getDimensionPixelSize(R.dimen.mini_player_height) + dp(8)
    }

    /**
     * The header may still be unmeasured when the first list arrives, so pin the bar inside the
     * visible list area now and again as soon as the header actually has a height.
     */
    private fun RecyclerView.pinInsetsToHeader(bar: AlphabetIndexBar, header: AppHeader) {
        val bottomInset = miniPlayerInset()

        if (header.height > 0) {
            bar.setContentInsets(top = header.height, bottom = bottomInset)
            return
        }

        header.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                    view: View,
                    left: Int,
                    top: Int,
                    right: Int,
                    bottom: Int,
                    oldLeft: Int,
                    oldTop: Int,
                    oldRight: Int,
                    oldBottom: Int) {
                if (header.height > 0) {
                    bar.setContentInsets(top = header.height, bottom = bottomInset)
                    header.removeOnLayoutChangeListener(this)
                }
            }
        })
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    fun AppCompatTextView.setGridTypeValue(gridType: Int) {
        when (gridType) {
            CommonPreferencesConstants.GRID_TYPE_LIST -> {
                text = getString(R.string.list)
                setStartDrawable(R.drawable.ic_list_16dp)
            }
            CommonPreferencesConstants.GRID_TYPE_GRID -> {
                text = getString(R.string.grid)
                setStartDrawable(R.drawable.ic_grid_16dp)
            }
            else -> {
                text = getString(R.string.list) // Default to list
                setStartDrawable(R.drawable.ic_list_16dp)
            }
        }
    }

    protected fun AppCompatTextView.setAppLabel() {
        this.text = MainPreferences.getAppLabel(requireContext())
    }

    protected fun openSearch() {
        openFragment(Search.newInstance(), Search.TAG)
    }

    protected fun View.hideOnUnfavorableSort(sorts: List<Int>, preference: Int) {
        if (sorts.contains(preference)) {
            visible(animate = true)
        } else {
            gone(animate = true)
        }
    }

    /**
     * Attaches a SlideFastScroller to the RecyclerView.
     */
    protected fun RecyclerView.attachSlideFastScroller() {
        SlideFastScroller.attach(this).apply {
            setFadeToIdleMode(enabled = BehaviourPreferences.getFastScrollBehavior() == BehaviourPreferences.FADE_FAST_SCROLLBAR)
            setEnabledWhileEmpty(enable = false)
            setIdleAlpha(0.4F)
        }
    }
}