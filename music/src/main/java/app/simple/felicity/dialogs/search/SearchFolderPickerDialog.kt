package app.simple.felicity.dialogs.search

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedCallback
import androidx.fragment.app.FragmentManager
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.transition.TransitionManager
import app.simple.felicity.R
import app.simple.felicity.adapters.ui.dialogs.AdapterSearchFolderPicker
import app.simple.felicity.databinding.DialogSearchFolderPickerBinding
import app.simple.felicity.extensions.dialogs.ScopedBottomSheetFragment
import app.simple.felicity.viewmodels.panels.SearchFolderPickerViewModel
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

/**
 * Bottom-sheet directory browser for selecting one or more folders to scope Search results.
 * Reuses the app's existing folder hierarchy data via [SearchFolderPickerViewModel] and
 * supports drilling into subdirectories, selecting multiple directories, and clearing selection.
 *
 * @author Hamza417
 */
@AndroidEntryPoint
class SearchFolderPickerDialog : ScopedBottomSheetFragment() {

    private lateinit var binding: DialogSearchFolderPickerBinding
    private var adapter: AdapterSearchFolderPicker? = null
    private var lastHeaderState: Pair<Boolean, Boolean>? = null

    private val viewModel: SearchFolderPickerViewModel by viewModels()

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (!viewModel.navigateBack()) {
                isEnabled = false
                dismiss()
            }
        }
    }

    override fun onCreateView(
            inflater: LayoutInflater,
            container: ViewGroup?,
            savedInstanceState: Bundle?
    ): View {
        binding = DialogSearchFolderPickerBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        lastHeaderState = null

        (dialog as? ComponentDialog)?.onBackPressedDispatcher?.addCallback(viewLifecycleOwner, backCallback)

        adapter = AdapterSearchFolderPicker(
                onToggle = { row -> viewModel.toggleFolder(row.path) },
                onEnter = { row -> viewModel.navigateTo(row.path) }
        )

        binding.recyclerView.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerView.adapter = adapter

        binding.back.setOnClickListener {
            viewModel.navigateBack()
        }

        binding.clearAll.setOnClickListener {
            viewModel.clearAll()
        }

        binding.done.setOnClickListener {
            dismiss()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect { state ->
                    renderState(state)
                }
            }
        }
    }

    override fun onDestroyView() {
        adapter = null
        super.onDestroyView()
    }

    private fun renderState(state: SearchFolderPickerViewModel.State) {
        val headerState = state.isRoot to (state.selectedCount > 0)
        if (lastHeaderState != null && lastHeaderState != headerState) {
            val transitionRoot = (binding.root.parent as? ViewGroup) ?: (binding.root as ViewGroup)
            TransitionManager.beginDelayedTransition(transitionRoot)
        }
        lastHeaderState = headerState

        backCallback.isEnabled = !state.isRoot

        binding.back.visibility = if (state.isRoot) View.GONE else View.VISIBLE
        binding.selectCurrentFolder.visibility = if (state.isRoot) View.GONE else View.VISIBLE
        binding.clearAll.visibility = if (state.selectedCount > 0) View.VISIBLE else View.GONE

        binding.selectCurrentFolder.setOnCheckedChangeListener(null)
        if (binding.selectCurrentFolder.isChecked != state.isCurrentFolderSelected) {
            binding.selectCurrentFolder.setChecked(state.isCurrentFolderSelected, false)
        }
        binding.selectCurrentFolder.setOnCheckedChangeListener { _ ->
            viewModel.toggleCurrentFolder()
        }

        binding.title.text = if (state.isRoot) {
            getString(R.string.select_folders)
        } else {
            state.folderName ?: getString(R.string.select_folders)
        }

        binding.subtitle.text = if (state.isRoot) {
            getString(R.string.search_folders_summary)
        } else {
            state.folderReadablePath.orEmpty()
        }

        binding.selectedSummary.text = if (state.selectedCount > 0) {
            resources.getQuantityString(R.plurals.x_folders_selected, state.selectedCount, state.selectedCount)
        } else {
            getString(R.string.all_folders)
        }

        adapter?.submit(state.rows)
        binding.empty.visibility = if (!state.isLoading && state.rows.isEmpty()) View.VISIBLE else View.GONE
    }

    companion object {
        private const val TAG = "SearchFolderPickerDialog"

        fun newInstance(): SearchFolderPickerDialog {
            return SearchFolderPickerDialog().apply { arguments = Bundle() }
        }

        fun FragmentManager.showSearchFolderPicker(): SearchFolderPickerDialog {
            val existing = findFragmentByTag(TAG) as? SearchFolderPickerDialog
            if (existing != null && existing.isAdded) return existing
            val dialog = newInstance()
            dialog.show(this, TAG)
            return dialog
        }
    }
}
