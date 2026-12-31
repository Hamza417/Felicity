package app.simple.felicity.preferences

import androidx.core.content.edit
import app.simple.felicity.manager.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import android.content.SharedPreferences as AndroidSharedPreferences

@RunWith(RobolectricTestRunner::class)
class SearchPreferencesTest {

    @Before
    fun setUp() {
        SharedPreferences.init(RuntimeEnvironment.getApplication())
        SharedPreferences.getSharedPreferences().edit(commit = true) { clear() }
    }

    @Test
    fun `folder filters default to empty and recursive defaults to true`() {
        assertTrue(SearchPreferences.getFolderFilters().isEmpty())
        assertTrue(SearchPreferences.isFolderFilterRecursive())
    }

    @Test
    fun `add remove and clear folder filters persist across reads`() {
        SearchPreferences.addFolderFilter("primary:Music/Recordings/2024")
        SearchPreferences.addFolderFilter("primary:Music/Recordings/2025")

        assertEquals(
                setOf("primary:Music/Recordings/2024", "primary:Music/Recordings/2025"),
                SearchPreferences.getFolderFilters()
        )

        SearchPreferences.removeFolderFilter("primary:Music/Recordings/2024")
        assertEquals(setOf("primary:Music/Recordings/2025"), SearchPreferences.getFolderFilters())

        SearchPreferences.clearFolderFilters()
        assertTrue(SearchPreferences.getFolderFilters().isEmpty())
    }

    @Test
    fun `setFolderFilters ignores blank entries and returns defensive copy`() {
        SearchPreferences.setFolderFilters(setOf("primary:Music", "", "  "))
        val retrieved = SearchPreferences.getFolderFilters()
        assertEquals(setOf("primary:Music"), retrieved)
    }

    @Test
    fun `recursive toggle persists and notifies preference change listeners`() {
        val changedKeys = mutableListOf<String?>()
        val listener = AndroidSharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            changedKeys.add(key)
        }
        SharedPreferences.registerListener(listener)

        try {
            SearchPreferences.setFolderFilterRecursive(false)
            assertFalse(SearchPreferences.isFolderFilterRecursive())

            SearchPreferences.setFolderFilters(setOf("primary:Music"))
            assertTrue(SearchPreferences.FILTER_FOLDERS_RECURSIVE in changedKeys)
            assertTrue(SearchPreferences.FILTER_FOLDERS in changedKeys)
        } finally {
            SharedPreferences.unregisterListener(listener)
        }
    }
}
