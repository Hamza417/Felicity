package app.simple.felicity.dialogs.search

import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.FragmentManager
import androidx.transition.TransitionManager
import app.simple.felicity.R
import app.simple.felicity.databinding.DialogSearchFilterBinding
import app.simple.felicity.decorations.views.Chip
import app.simple.felicity.dialogs.search.SearchFolderPickerDialog.Companion.showSearchFolderPicker
import app.simple.felicity.extensions.dialogs.ScopedBottomSheetFragment
import app.simple.felicity.preferences.SearchPreferences
import app.simple.felicity.repository.utils.SearchFolderFilter
import app.simple.felicity.theme.managers.ThemeManager

/**
 * Bottom-sheet dialog that lets the user toggle which result categories
 * (Songs, Albums, Artists, Genres, Composers, Years) are included in the Search panel
 * output and configure folder-scoped filtering (single/multiple directories, recursion,
 * and clear action).
 * Preference changes are persisted immediately and picked up by [SearchViewModel]
 * through the shared-preference change listener.
 *
 * @author Hamza417
 */
class SearchFilter : ScopedBottomSheetFragment() {

    private lateinit var binding: DialogSearchFilterBinding
    private var isSyncingRecursiveSwitch = false
    private var lastRenderedFolders: List<String>? = null

    override fun onCreateView(
            inflater: LayoutInflater,
            container: ViewGroup?,
            savedInstanceState: Bundle?): View {
        binding = DialogSearchFilterBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        lastRenderedFolders = null
        initChipStates()
        syncFolderSection(animate = false)
        syncRecursiveSwitch(animate = false)
        attachChipListeners()
        attachFolderListeners()
    }

    override fun onResume() {
        super.onResume()
        syncFolderSection(animate = false)
        syncRecursiveSwitch(animate = false)
    }

    private fun initChipStates() {
        binding.songs.isChecked = SearchPreferences.isSongsEnabled()
        binding.albums.isChecked = SearchPreferences.isAlbumsEnabled()
        binding.artists.isChecked = SearchPreferences.isArtistsEnabled()
        binding.genres.isChecked = SearchPreferences.isGenresEnabled()
        binding.composers.isChecked = SearchPreferences.isComposersEnabled()
        binding.years.isChecked = SearchPreferences.isYearsEnabled()
    }

    private fun attachChipListeners() {
        binding.songs.setOnCheckedChangeListener { _, isChecked ->
            SearchPreferences.setSongsEnabled(isChecked)
        }
        binding.albums.setOnCheckedChangeListener { _, isChecked ->
            SearchPreferences.setAlbumsEnabled(isChecked)
        }
        binding.artists.setOnCheckedChangeListener { _, isChecked ->
            SearchPreferences.setArtistsEnabled(isChecked)
        }
        binding.genres.setOnCheckedChangeListener { _, isChecked ->
            SearchPreferences.setGenresEnabled(isChecked)
        }
        binding.composers.setOnCheckedChangeListener { _, isChecked ->
            SearchPreferences.setComposersEnabled(isChecked)
        }
        binding.years.setOnCheckedChangeListener { _, isChecked ->
            SearchPreferences.setYearsEnabled(isChecked)
        }
    }

    private fun attachFolderListeners() {
        binding.selectFoldersRow.setOnClickListener {
            openFolderPicker()
        }

        binding.clearFolders.setOnClickListener {
            SearchPreferences.clearFolderFilters()
        }

        binding.recursiveSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (!isSyncingRecursiveSwitch) {
                SearchPreferences.setFolderFilterRecursive(isChecked)
            }
        }

        binding.recursiveRow.setOnClickListener {
            binding.recursiveSwitch.toggle()
        }
    }

    private fun openFolderPicker() {
        parentFragmentManager.showSearchFolderPicker()
    }

    private fun syncFolderSection(animate: Boolean) {
        val selected = SearchPreferences.getFolderFilters()
            .sortedBy { SearchFolderFilter.readablePathOf(it).lowercase() }

        if (selected == lastRenderedFolders) return
        lastRenderedFolders = selected

        if (animate) {
            val transitionRoot = (binding.root.parent as? ViewGroup) ?: (binding.root as ViewGroup)
            TransitionManager.beginDelayedTransition(transitionRoot)
        }

        binding.clearFolders.visibility = if (selected.isNotEmpty()) View.VISIBLE else View.GONE

        val targetRecursiveAlpha = if (selected.isEmpty()) 0.5f else 1.0f

        if (animate) {
            binding.recursiveRow.animate().alpha(targetRecursiveAlpha).setDuration(150L).start()
        } else {
            binding.recursiveRow.alpha = targetRecursiveAlpha
        }

        binding.foldersSummary.text = if (selected.isEmpty()) {
            getString(R.string.all_folders)
        } else {
            resources.getQuantityString(R.plurals.x_folders_selected, selected.size, selected.size)
        }

        binding.selectedFoldersChipGroup.removeAllViews()
        if (selected.isEmpty()) {
            binding.selectedFoldersChipGroup.visibility = View.GONE
            return
        }

        binding.selectedFoldersChipGroup.visibility = View.VISIBLE
        selected.forEach { folderPath ->
            val chip = Chip(requireContext()).apply {
                text = SearchFolderFilter.readablePathOf(folderPath)
                isCheckable = false
                setChipBackgroundColor(ThemeManager.accent.primaryAccentColor)
                setTextColor(Color.WHITE)
                isCloseIconVisible = true
                setCloseIconResource(R.drawable.ic_cross_16dp)
                setCloseIconTint(ColorStateList.valueOf(Color.WHITE))
                setOnCloseIconClickListener {
                    SearchPreferences.removeFolderFilter(folderPath)
                }
                setOnClickListener {
                    openFolderPicker()
                }
            }
            binding.selectedFoldersChipGroup.addView(chip)
        }
    }

    private fun syncRecursiveSwitch(animate: Boolean) {
        val target = SearchPreferences.isFolderFilterRecursive()
        if (binding.recursiveSwitch.isChecked != target) {
            isSyncingRecursiveSwitch = true
            binding.recursiveSwitch.setChecked(target, animate)
            isSyncingRecursiveSwitch = false
        }
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        super.onSharedPreferenceChanged(sharedPreferences, key)
        if (!isAdded || view == null) return
        when (key) {
            SearchPreferences.FILTER_FOLDERS -> syncFolderSection(animate = true)
            SearchPreferences.FILTER_FOLDERS_RECURSIVE -> syncRecursiveSwitch(animate = true)
        }
    }

    companion object {
        private const val TAG = "SearchFilter"

        fun newInstance(): SearchFilter {
            return SearchFilter().apply { arguments = Bundle() }
        }

        /**
         * Creates and displays a new [SearchFilter] dialog using [childFragmentManager].
         */
        fun FragmentManager.showSearchFilter(): SearchFilter {
            val dialog = newInstance()
            dialog.show(this, TAG)
            return dialog
        }
    }
}
