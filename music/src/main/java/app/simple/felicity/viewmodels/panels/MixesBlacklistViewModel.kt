package app.simple.felicity.viewmodels.panels

import android.app.Application
import android.content.SharedPreferences
import android.provider.DocumentsContract
import androidx.core.net.toUri
import androidx.lifecycle.viewModelScope
import app.simple.felicity.extensions.viewmodels.WrappedViewModel
import app.simple.felicity.preferences.LibraryPreferences
import app.simple.felicity.repository.models.Folder
import app.simple.felicity.repository.repositories.AudioRepository
import app.simple.felicity.repository.utils.MixesSourceFilter
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Backs one level of the Mixes blacklist picker.
 *
 * A level is either the root (all granted music folders) or the contents of one
 * folder. The selection itself always lives in [LibraryPreferences], so every level
 * sees the same state and the mix generator notices the change immediately.
 *
 * @param treeUriString The granted tree that [folderPath] belongs to, or null at root.
 * @param folderPath The document ID of the folder being displayed, or null at root.
 * @author Hamza417
 */
@HiltViewModel(assistedFactory = MixesBlacklistViewModel.Factory::class)
class MixesBlacklistViewModel @AssistedInject constructor(
        application: Application,
        @Assisted("treeUri") private val treeUriString: String?,
        @Assisted("folderPath") private val folderPath: String?,
        private val audioRepository: AudioRepository
) : WrappedViewModel(application) {

    /**
     * One selectable folder row.
     *
     * @param documentUri Tree-scoped URI stored in the blacklist when selected.
     * @param treeUri The tree URI, passed along when the user enters this folder.
     * @param documentId The folder's document ID inside its provider.
     * @param name Display name of the folder.
     * @param songCount Number of songs at or below this folder.
     * @param hasChildren True when at least one song lives in a nested folder.
     * @param isSelected True when this exact folder is blacklisted.
     */
    data class MixesFolderRow(
            val documentUri: String,
            val treeUri: String,
            val documentId: String,
            val name: String,
            val songCount: Int,
            val hasChildren: Boolean,
            val isSelected: Boolean
    )

    /**
     * Everything the picker needs to render one level.
     */
    data class State(
            val isRoot: Boolean = true,
            val folderName: String? = null,
            val folderPath: String? = null,
            val rows: List<MixesFolderRow> = emptyList(),
            val selectedCount: Int = 0
    )

    private val selection = MutableStateFlow(LibraryPreferences.getMixesFolderBlacklist())

    private val _state = MutableStateFlow(
            State(
                    isRoot = folderPath == null,
                    folderName = folderPath?.let { displayNameOf(it) },
                    folderPath = folderPath
            )
    )
    val state: StateFlow<State> = _state.asStateFlow()

    init {
        observeContents()
    }

    private fun observeContents() {
        val path = folderPath

        viewModelScope.launch {
            // Drop entries whose granted tree is gone before showing the list, so the
            // user never sees a folder that can no longer be resolved.
            if (path == null) {
                pruneStaleEntries()
            }

            val folders: Flow<List<Folder>> = if (path == null) {
                runCatching { audioRepository.getTopLevelFolders() }.getOrElse { flowOf(emptyList()) }
            } else {
                runCatching { audioRepository.getFolderContents(path) }.getOrElse {
                    flowOf(AudioRepository.FolderContents(emptyList(), emptyList()))
                }.let { flow ->
                    flow.map { it.subFolders }
                }
            }

            folders
                    .catch { emit(emptyList()) }
                    .combine(selection) { list, selectedUris ->
                        buildState(list, selectedUris)
                    }
                    .flowOn(Dispatchers.IO)
                    .collect { _state.value = it }
        }
    }

    private fun buildState(folders: List<Folder>, selectedUris: Set<String>): State {
        val selectedKeys = selectedUris.mapNotNull { MixesSourceFilter.parseKey(it) }

        val rows = if (folderPath == null) {
            val granted = grantedTrees()
            folders.mapNotNull { folder ->
                val authority = granted[folder.path] ?: return@mapNotNull null
                val treeUri = DocumentsContract.buildTreeDocumentUri(authority, folder.path)
                val documentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, folder.path)
                val key = MixesSourceFilter.FolderKey(authority, folder.path)

                MixesFolderRow(
                        documentUri = documentUri.toString(),
                        treeUri = treeUri.toString(),
                        documentId = folder.path,
                        name = folder.name,
                        songCount = folder.songCount,
                        hasChildren = folder.hasNestedFolder(),
                        isSelected = selectedKeys.any { it == key }
                )
            }
        } else {
            val treeUri = treeUriString?.toUri()
            val authority = treeUri?.authority

            if (treeUri == null || authority == null) {
                emptyList()
            } else {
                folders.map { folder ->
                    val documentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, folder.path)
                    val key = MixesSourceFilter.FolderKey(authority, folder.path)

                    MixesFolderRow(
                            documentUri = documentUri.toString(),
                            treeUri = treeUri.toString(),
                            documentId = folder.path,
                            name = folder.name,
                            songCount = folder.songCount,
                            hasChildren = folder.hasNestedFolder(),
                            isSelected = selectedKeys.any { it == key }
                    )
                }
            }
        }

        return State(
                isRoot = folderPath == null,
                folderName = folderPath?.let { displayNameOf(it) },
                folderPath = folderPath,
                rows = rows,
                selectedCount = selectedUris.size
        )
    }

    /**
     * Adds or removes [row] from the blacklist.
     *
     * Selecting a folder also drops any selected descendants (they are covered by the
     * parent). Selecting a folder whose parent is already excluded is refused, since
     * it would not change the effective filter.
     *
     * @return false when the selection was refused because a parent already covers it.
     */
    fun toggle(row: MixesFolderRow): Boolean {
        val key = MixesSourceFilter.parseKey(row.documentUri) ?: return false
        val current = LibraryPreferences.getMixesFolderBlacklist()
        val keyed = current.mapNotNull { entry ->
            MixesSourceFilter.parseKey(entry)?.let { entry to it }
        }

        val exactEntry = keyed.firstOrNull { it.second == key }?.first

        val updated = if (exactEntry != null) {
            current - exactEntry
        } else {
            if (keyed.any { (_, other) -> other.covers(key) }) {
                return false
            }

            keyed.filterNot { (_, other) -> key.covers(other) }
                    .map { it.first }
                    .toSet() + row.documentUri
        }

        LibraryPreferences.setMixesFolderBlacklist(updated)
        selection.value = updated
        return true
    }

    fun clearAll() {
        LibraryPreferences.clearMixesFolderBlacklist()
        selection.value = emptySet()
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        super.onSharedPreferenceChanged(sharedPreferences, key)

        if (key == LibraryPreferences.MIXES_FOLDER_BLACKLIST) {
            selection.value = LibraryPreferences.getMixesFolderBlacklist()
        }
    }

    /**
     * Removes entries whose tree is no longer granted. A selected sub-folder stays as
     * long as its parent tree is still accessible.
     */
    private suspend fun pruneStaleEntries() {
        val current = LibraryPreferences.getMixesFolderBlacklist()
        if (current.isEmpty()) return

        val grantedKeys = grantedTrees().map { (documentId, authority) ->
            MixesSourceFilter.FolderKey(authority, documentId)
        }

        val valid = current.filter { entry ->
            val key = MixesSourceFilter.parseKey(entry) ?: return@filter false
            grantedKeys.any { it.covers(key) }
        }.toSet()

        if (valid != current) {
            LibraryPreferences.setMixesFolderBlacklist(valid)
            selection.value = valid
        }
    }

    /**
     * Maps every granted tree document ID to its provider authority.
     */
    private fun grantedTrees(): Map<String, String> {
        val result = mutableMapOf<String, String>()

        for (permission in getApplication<Application>().contentResolver.persistedUriPermissions) {
            if (!permission.isReadPermission) continue

            val authority = permission.uri.authority ?: continue
            val treeDocumentId = runCatching {
                DocumentsContract.getTreeDocumentId(permission.uri)
            }.getOrNull() ?: continue

            result[treeDocumentId] = authority
        }

        return result
    }

    /**
     * True when any song below this folder sits in a nested folder. The repository
     * only returns folders that contain songs, so this is the same information the
     * picker needs to decide whether an "enter" arrow makes sense.
     */
    private fun Folder.hasNestedFolder(): Boolean {
        val prefix = "$path/"

        return songPaths.any { songUri ->
            val documentId = runCatching {
                DocumentsContract.getDocumentId(songUri.toUri())
            }.getOrNull() ?: return@any false

            val relative = documentId.removePrefix(prefix)
            relative != documentId && relative.contains('/')
        }
    }

    private fun displayNameOf(documentId: String): String {
        val segment = documentId.substringAfterLast('/')
        return if (segment.contains(':')) segment.substringAfter(':') else segment
    }

    @AssistedFactory
    interface Factory {
        fun create(
                @Assisted("treeUri") treeUriString: String?,
                @Assisted("folderPath") folderPath: String?
        ): MixesBlacklistViewModel
    }
}
