package app.simple.felicity.viewmodels.panels

import android.app.Application
import android.content.SharedPreferences
import androidx.lifecycle.viewModelScope
import app.simple.felicity.extensions.viewmodels.WrappedViewModel
import app.simple.felicity.preferences.SearchPreferences
import app.simple.felicity.repository.repositories.AudioRepository
import app.simple.felicity.repository.utils.SearchFolderFilter
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Backs [app.simple.felicity.dialogs.search.SearchFolderPickerDialog].
 *
 * Reuses [AudioRepository.getFolderHierarchyNodes] to navigate the user's library
 * directory tree without extra storage permissions, while persisting multi-folder
 * selections directly into [SearchPreferences].
 *
 * @author Hamza417
 */
@HiltViewModel
class SearchFolderPickerViewModel @Inject constructor(
        application: Application,
        private val audioRepository: AudioRepository
) : WrappedViewModel(application) {

    data class FolderRow(
            val path: String,
            val name: String,
            val readablePath: String,
            val songCount: Int,
            val directSongCount: Int,
            val isRecursive: Boolean,
            val hasChildren: Boolean,
            val isSelected: Boolean
    )

    data class State(
            val isRoot: Boolean = true,
            val currentFolderPath: String? = null,
            val isCurrentFolderSelected: Boolean = false,
            val folderName: String? = null,
            val folderReadablePath: String? = null,
            val rows: List<FolderRow> = emptyList(),
            val selectedCount: Int = 0,
            val isLoading: Boolean = true
    )

    private val currentPath = MutableStateFlow<String?>(null)
    private val pathStack = ArrayDeque<String?>()
    private val selectedFolders = MutableStateFlow(SearchPreferences.getFolderFilters())
    private val isRecursive = MutableStateFlow(SearchPreferences.isFolderFilterRecursive())

    private val _state = MutableStateFlow(State(selectedCount = selectedFolders.value.size))
    val state: StateFlow<State> = _state.asStateFlow()

    init {
        observeHierarchy()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observeHierarchy() {
        viewModelScope.launch {
            currentPath.flatMapLatest { path ->
                audioRepository.getFolderHierarchyNodes(path)
                    .catch { emit(emptyList()) }
                    .combine(selectedFolders) { nodes, selected ->
                        nodes to selected
                    }
                    .combine(isRecursive) { (nodes, selected), recursive ->
                        val rows = nodes.map { node ->
                            FolderRow(
                                    path = node.folder.path,
                                    name = node.folder.name,
                                    readablePath = SearchFolderFilter.readablePathOf(node.folder.path),
                                    songCount = node.folder.songCount,
                                    directSongCount = node.directSongCount,
                                    isRecursive = recursive,
                                    hasChildren = node.hasChildren,
                                    isSelected = node.folder.path in selected
                            )
                        }
                        State(
                                isRoot = path == null,
                                currentFolderPath = path,
                                isCurrentFolderSelected = path != null && path in selected,
                                folderName = path?.let { SearchFolderFilter.displayNameOf(it) },
                                folderReadablePath = path?.let { SearchFolderFilter.readablePathOf(it) },
                                rows = rows,
                                selectedCount = selected.size,
                                isLoading = false
                        )
                    }
            }.flowOn(Dispatchers.IO)
                .collect { _state.value = it }
        }
    }

    fun navigateTo(folderPath: String) {
        pathStack.addLast(currentPath.value)
        currentPath.value = folderPath
    }

    fun navigateBack(): Boolean {
        if (pathStack.isEmpty()) return false
        currentPath.value = pathStack.removeLast()
        return true
    }

    fun toggleFolder(folderPath: String) {
        val current = SearchPreferences.getFolderFilters()
        val updated = if (folderPath in current) {
            current - folderPath
        } else {
            current + folderPath
        }
        SearchPreferences.setFolderFilters(updated)
        selectedFolders.value = updated
    }

    fun toggleCurrentFolder() {
        currentPath.value?.let(::toggleFolder)
    }

    fun clearAll() {
        SearchPreferences.clearFolderFilters()
        selectedFolders.value = emptySet()
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        super.onSharedPreferenceChanged(sharedPreferences, key)
        when (key) {
            SearchPreferences.FILTER_FOLDERS -> {
                selectedFolders.value = SearchPreferences.getFolderFilters()
            }
            SearchPreferences.FILTER_FOLDERS_RECURSIVE -> {
                isRecursive.value = SearchPreferences.isFolderFilterRecursive()
            }
        }
    }
}
