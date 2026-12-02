package app.simple.felicity.ui.preferences.sub

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.fragment.app.viewModels
import androidx.lifecycle.lifecycleScope
import app.simple.felicity.R
import app.simple.felicity.adapters.ui.lists.AdapterMixesBlacklist
import app.simple.felicity.databinding.FragmentGenericRecyclerViewBinding
import app.simple.felicity.extensions.fragments.MediaFragment
import app.simple.felicity.viewmodels.panels.MixesBlacklistViewModel
import app.simple.felicity.viewmodels.panels.MixesBlacklistViewModel.MixesFolderRow
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.lifecycle.withCreationCallback
import kotlinx.coroutines.launch

/**
 * Picker for the folders excluded from the auto-generated mixes.
 *
 * Mirrors the granted music folders one level at a time: the root shows the top-level
 * granted trees, and tapping the enter arrow drills into a folder's sub-folders. Every
 * row is a checkbox; toggling it writes straight through to [LibraryPreferences], so
 * the mix generator picks up the change without a save step.
 *
 * @author Hamza417
 */
@AndroidEntryPoint
class MixesBlacklist : MediaFragment() {

    private lateinit var binding: FragmentGenericRecyclerViewBinding

    private val treeUriString: String? by lazy {
        requireArguments().getString(KEY_TREE_URI)
    }

    private val folderPath: String? by lazy {
        requireArguments().getString(KEY_FOLDER_PATH)
    }

    private val viewModel: MixesBlacklistViewModel by viewModels(
            extrasProducer = {
                defaultViewModelCreationExtras.withCreationCallback<MixesBlacklistViewModel.Factory> {
                    it.create(treeUriString = treeUriString, folderPath = folderPath)
                }
            }
    )

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        binding = FragmentGenericRecyclerViewBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        requireHiddenMiniPlayer()

        val adapter = AdapterMixesBlacklist(
                onToggle = { row -> toggle(row) },
                onEnter = { row -> enterFolder(row) },
                onClearAll = { clearAll() },
                onBack = { goBack() }
        )
        binding.recyclerView.adapter = adapter

        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.state.collect { adapter.submit(it) }
        }
    }

    private fun toggle(row: MixesFolderRow): Boolean {
        val changed = viewModel.toggle(row)
        if (!changed) {
            Toast.makeText(requireContext(), R.string.mixes_blacklist_excluded_by_parent, Toast.LENGTH_SHORT).show()
        }
        return changed
    }

    private fun enterFolder(row: MixesFolderRow) {
        openFragment(newInstance(row.treeUri, row.documentId), TAG)
    }

    private fun clearAll() {
        viewModel.clearAll()
        Toast.makeText(requireContext(), R.string.mixes_blacklist_cleared, Toast.LENGTH_SHORT).show()
    }

    override fun getTransitionType(): TransitionType {
        return TransitionType.DRIFT
    }

    override val wantsMiniPlayerVisible: Boolean
        get() = false

    companion object {
        const val TAG = "MixesBlacklist"

        private const val KEY_TREE_URI = "tree_uri"
        private const val KEY_FOLDER_PATH = "folder_path"

        /** Root level — shows all granted music folders. */
        fun newInstance(): MixesBlacklist {
            return MixesBlacklist().apply {
                arguments = Bundle()
            }
        }

        /** Opens the contents of one folder in a new level. */
        fun newInstance(treeUri: String, folderPath: String): MixesBlacklist {
            return MixesBlacklist().apply {
                arguments = Bundle().apply {
                    putString(KEY_TREE_URI, treeUri)
                    putString(KEY_FOLDER_PATH, folderPath)
                }
            }
        }
    }
}
