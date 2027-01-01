package app.simple.felicity.viewmodels.panels

import android.app.Application
import android.os.Looper
import androidx.core.content.edit
import app.simple.felicity.manager.SharedPreferences
import app.simple.felicity.preferences.SearchPreferences
import app.simple.felicity.repository.models.Folder
import app.simple.felicity.repository.repositories.AudioRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows

@RunWith(RobolectricTestRunner::class)
class SearchFolderPickerViewModelTest {

    private lateinit var application: Application
    private lateinit var repository: AudioRepository

    @Before
    fun setUp() {
        application = RuntimeEnvironment.getApplication()
        SharedPreferences.init(application)
        SharedPreferences.getSharedPreferences().edit(commit = true) { clear() }

        repository = mockk(relaxed = true)
        every { repository.getFolderHierarchyNodes(null) } returns flowOf(
                listOf(
                        AudioRepository.FolderHierarchyNode(
                                folder = Folder(1L, "primary:Music", "Music", emptyList(), 10),
                                hasChildren = true,
                                directSongCount = 2
                        )
                )
        )
        every { repository.getFolderHierarchyNodes("primary:Music") } returns flowOf(
                listOf(
                        AudioRepository.FolderHierarchyNode(
                                folder = Folder(2L, "primary:Music/Recordings", "Recordings", emptyList(), 5),
                                hasChildren = true,
                                directSongCount = 1
                        ),
                        AudioRepository.FolderHierarchyNode(
                                folder = Folder(3L, "primary:Music/Podcasts", "Podcasts", emptyList(), 2),
                                hasChildren = false,
                                directSongCount = 2
                        )
                )
        )
    }

    @Test
    fun `navigates hierarchy toggles multiple folders and clears selection`() {
        val viewModel = SearchFolderPickerViewModel(application, repository)

        val rootState = awaitState(viewModel) { !it.isLoading && it.rows.isNotEmpty() }
        assertTrue(rootState.isRoot)
        assertEquals(listOf("primary:Music"), rootState.rows.map { it.path })
        assertEquals(2, rootState.rows.first().directSongCount)
        assertTrue(rootState.rows.first().isRecursive)

        SearchPreferences.setFolderFilterRecursive(false)
        val nonRecursiveState = awaitState(viewModel) { it.rows.firstOrNull()?.isRecursive == false }
        assertFalse(nonRecursiveState.rows.first().isRecursive)

        viewModel.navigateTo("primary:Music")
        val childState = awaitState(viewModel) { !it.isRoot && it.rows.size == 2 }
        assertEquals("Music", childState.folderName)
        assertEquals("primary:Music", childState.currentFolderPath)
        assertFalse(childState.isCurrentFolderSelected)
        assertEquals(listOf("primary:Music/Recordings", "primary:Music/Podcasts"), childState.rows.map { it.path })

        viewModel.toggleCurrentFolder()
        val currentSelectedState = awaitState(viewModel) { it.isCurrentFolderSelected }
        assertTrue("primary:Music" in SearchPreferences.getFolderFilters())
        assertEquals(1, currentSelectedState.selectedCount)
        viewModel.toggleCurrentFolder()
        awaitState(viewModel) { !it.isCurrentFolderSelected && it.selectedCount == 0 }

        viewModel.toggleFolder("primary:Music/Recordings")
        viewModel.toggleFolder("primary:Music/Podcasts")
        val selectedState = awaitState(viewModel) { it.selectedCount == 2 }
        assertTrue(selectedState.rows.all { it.isSelected })
        assertEquals(
                setOf("primary:Music/Recordings", "primary:Music/Podcasts"),
                SearchPreferences.getFolderFilters()
        )

        assertTrue(viewModel.navigateBack())
        val backAtRoot = awaitState(viewModel) { it.isRoot }
        assertEquals(2, backAtRoot.selectedCount)
        assertFalse(viewModel.navigateBack())

        viewModel.clearAll()
        val clearedState = awaitState(viewModel) { it.selectedCount == 0 }
        assertTrue(SearchPreferences.getFolderFilters().isEmpty())
        assertEquals(0, clearedState.selectedCount)
    }

    private fun awaitState(
            viewModel: SearchFolderPickerViewModel,
            timeoutMs: Long = 5_000L,
            predicate: (SearchFolderPickerViewModel.State) -> Boolean
    ): SearchFolderPickerViewModel.State {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            val current = viewModel.state.value
            if (predicate(current)) return current
            Thread.sleep(20)
        }
        throw AssertionError("Timed out waiting for picker state; last=${viewModel.state.value}")
    }
}
