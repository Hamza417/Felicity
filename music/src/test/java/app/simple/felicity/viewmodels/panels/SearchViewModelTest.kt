package app.simple.felicity.viewmodels.panels

import android.app.Application
import android.os.Looper
import androidx.core.content.edit
import app.simple.felicity.core.utils.StringUtils.normalizeForSearch
import app.simple.felicity.manager.SharedPreferences
import app.simple.felicity.models.SearchResults
import app.simple.felicity.preferences.SearchPreferences
import app.simple.felicity.repository.models.Audio
import app.simple.felicity.repository.repositories.AudioRepository
import io.mockk.every
import io.mockk.spyk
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
class SearchViewModelTest {

    private lateinit var application: Application
    private lateinit var repository: AudioRepository
    private lateinit var library: List<Audio>

    @Before
    fun setUp() {
        application = RuntimeEnvironment.getApplication()
        SharedPreferences.init(application)
        SharedPreferences.getSharedPreferences().edit(commit = true) { clear() }

        library = listOf(
                makeAudio(
                        id = 1L,
                        title = "Live Intro",
                        artist = "Live Quartet",
                        album = "Live 2024",
                        genre = "Live Jazz",
                        composer = "Live Writer",
                        year = "2024",
                        path = "/storage/emulated/0/Music/Recordings/2024/live_intro.mp3"
                ),
                makeAudio(
                        id = 2L,
                        title = "Live Encore",
                        artist = "Live Quartet",
                        album = "Live 2025",
                        genre = "Live Jazz",
                        composer = "Live Writer",
                        year = "2025",
                        path = "/storage/emulated/0/Music/Recordings/2025/live_encore.mp3"
                ),
                makeAudio(
                        id = 3L,
                        title = "Live Unplugged",
                        artist = "Acoustic Trio",
                        album = "Direct Recordings",
                        genre = "Folk",
                        composer = "Other Writer",
                        year = "2023",
                        path = "/storage/emulated/0/Music/Recordings/live_unplugged.mp3"
                ),
                makeAudio(
                        id = 4L,
                        title = "Live Outside",
                        artist = "Live Outsiders",
                        album = "Live 2024",
                        genre = "Live Rock",
                        composer = "Outside Live Composer",
                        year = "2024",
                        path = "/storage/emulated/0/Music/Studio/live_outside.mp3"
                )
        )

        repository = spyk(AudioRepository(application)).apply {
            every { searchByTitleFlow(any()) } answers {
                val q = firstArg<String>().normalizeForSearch()
                flowOf(
                        library.filter {
                            (it.titleNormalized?.contains(q) == true) ||
                                    (it.name?.contains(q, ignoreCase = true) == true) ||
                                    (it.path?.contains(q, ignoreCase = true) == true)
                        }.toMutableList()
                )
            }
            every { searchByArtistFlow(any()) } answers {
                val q = firstArg<String>().normalizeForSearch()
                flowOf(library.filter { it.artistNormalized?.contains(q) == true }.toMutableList())
            }
            every { searchByAlbumFlow(any()) } answers {
                val q = firstArg<String>().normalizeForSearch()
                flowOf(library.filter { it.albumNormalized?.contains(q) == true }.toMutableList())
            }
            every { searchByGenreFlow(any()) } answers {
                val q = firstArg<String>().normalizeForSearch()
                flowOf(library.filter { it.genreNormalized?.contains(q) == true }.toMutableList())
            }
            every { searchByComposerFlow(any()) } answers {
                val q = firstArg<String>().normalizeForSearch()
                flowOf(library.filter { it.composerNormalized?.contains(q) == true }.toMutableList())
            }
            every { searchByYearFlow(any()) } answers {
                val q = firstArg<String>().normalizeForSearch()
                flowOf(library.filter { it.year?.contains(q, ignoreCase = true) == true }.toMutableList())
            }
        }
    }

    @Test
    fun `single folder scope filters songs and derives all categories from scoped songs`() {
        SearchPreferences.setFolderFilters(setOf("/storage/emulated/0/Music/Recordings/2024"))
        SearchPreferences.setFolderFilterRecursive(true)

        val viewModel = SearchViewModel(application, repository)
        viewModel.setSearchQuery("live")

        val results = awaitResults(viewModel) { it.executedQuery == "live" }

        assertEquals(listOf(1L), results.songs.map { it.id })
        assertEquals(1, results.albums.size)
        assertEquals("Live 2024", results.albums.first().name)
        assertEquals(1, results.albums.first().songCount)
        assertEquals(listOf("Live Quartet"), results.artists.map { it.name })
        assertEquals(1, results.artists.first().trackCount)
        assertEquals(listOf("Live Jazz"), results.genres.map { it.name })
        assertEquals(1, results.genres.first().songCount)
        assertEquals(listOf("Live Writer"), results.composers.map { it.name })
        assertEquals(1, results.composers.first().trackCount)
    }

    @Test
    fun `multiple folders produce union and respect recursive toggle`() {
        SearchPreferences.setFolderFilters(
                setOf(
                        "/storage/emulated/0/Music/Recordings/2024",
                        "/storage/emulated/0/Music/Recordings/2025"
                )
        )
        SearchPreferences.setFolderFilterRecursive(true)

        val viewModel = SearchViewModel(application, repository)
        viewModel.setSearchQuery("live")

        val unionResults = awaitResults(viewModel) { it.executedQuery == "live" }
        assertEquals(setOf(1L, 2L), unionResults.songs.map { it.id }.toSet())
        assertEquals(2, unionResults.artists.first { it.name == "Live Quartet" }.trackCount)

        // Now scope to parent Recordings with recursion OFF: only direct child (id=3) matches
        SearchPreferences.setFolderFilters(setOf("/storage/emulated/0/Music/Recordings"))
        SearchPreferences.setFolderFilterRecursive(false)

        val directResults = awaitResults(viewModel) {
            it.executedQuery == "live" && it.songs.map { s -> s.id } == listOf(3L)
        }
        assertEquals(listOf(3L), directResults.songs.map { it.id })
        assertTrue(directResults.albums.isEmpty())
        assertTrue(directResults.artists.isEmpty())

        // Turning recursion ON includes direct child + 2024 + 2025 descendants
        SearchPreferences.setFolderFilterRecursive(true)
        val recursiveResults = awaitResults(viewModel) {
            it.executedQuery == "live" && it.songs.size == 3
        }
        assertEquals(setOf(1L, 2L, 3L), recursiveResults.songs.map { it.id }.toSet())
    }

    @Test
    fun `year category derives only from folder-scoped songs`() {
        SearchPreferences.setFolderFilters(setOf("/storage/emulated/0/Music/Recordings/2024"))
        val viewModel = SearchViewModel(application, repository)
        viewModel.setSearchQuery("2024")

        val results = awaitResults(viewModel) { it.executedQuery == "2024" }
        assertEquals(1, results.years.size)
        assertEquals("2024", results.years.first().year)
        assertEquals(1, results.years.first().songCount)
    }

    @Test
    fun `folder scope combines with category toggles survives recreation and clears cleanly`() {
        SearchPreferences.setFolderFilters(setOf("/storage/emulated/0/Music/Recordings/2024"))
        SearchPreferences.setAlbumsEnabled(false)

        val recreatedViewModel = SearchViewModel(application, repository)
        recreatedViewModel.setSearchQuery("live")

        val filtered = awaitResults(recreatedViewModel) { it.executedQuery == "live" }
        assertEquals(listOf(1L), filtered.songs.map { it.id })
        assertTrue(filtered.albums.isEmpty())
        assertFalse(filtered.artists.isEmpty())

        // Clear folder filter restores full-library songs (including id=4)
        recreatedViewModel.clearFolderFilters()
        val cleared = awaitResults(recreatedViewModel) {
            it.executedQuery == "live" && it.songs.size == 4
        }
        assertEquals(setOf(1L, 2L, 3L, 4L), cleared.songs.map { it.id }.toSet())
        assertTrue(SearchPreferences.getFolderFilters().isEmpty())
    }

    @Test
    fun `saf document ID folder scope filters SAF-backed tracks`() {
        val safAudio2024 = makeAudio(
                id = 10L,
                title = "Live SAF",
                artist = "Live SAF Band",
                album = "Live SAF Album",
                genre = "Electronic",
                composer = "SAF Composer",
                year = "2024",
                path = ""
        ).apply {
            path = null
            uri = "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2FRecordings%2F2024%2Flive.mp3"
        }
        val safAudioOther = makeAudio(
                id = 11L,
                title = "Live Other SAF",
                artist = "Live SAF Band",
                album = "Live SAF Album",
                genre = "Electronic",
                composer = "SAF Composer",
                year = "2024",
                path = ""
        ).apply {
            path = null
            uri = "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2FOther%2Flive.mp3"
        }
        library = listOf(safAudio2024, safAudioOther)

        SearchPreferences.setFolderFilters(setOf("primary:Music/Recordings/2024"))
        val viewModel = SearchViewModel(application, repository)
        viewModel.setSearchQuery("live")

        val results = awaitResults(viewModel) { it.executedQuery == "live" }
        assertEquals(listOf(10L), results.songs.map { it.id })
        assertEquals(1, results.artists.first().trackCount)
        assertEquals(1, results.albums.first().songCount)
    }

    private fun awaitResults(
            viewModel: SearchViewModel,
            timeoutMs: Long = 5_000L,
            predicate: (SearchResults) -> Boolean
    ): SearchResults {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            val current = viewModel.searchResults.value
            if (predicate(current)) return current
            Thread.sleep(20)
        }
        throw AssertionError("Timed out waiting for SearchResults; last=${viewModel.searchResults.value}")
    }

    private fun makeAudio(
            id: Long,
            title: String,
            artist: String,
            album: String,
            genre: String,
            composer: String,
            year: String,
            path: String
    ): Audio {
        return Audio().apply {
            this.id = id
            this.title = title
            this.titleNormalized = title.normalizeForSearch()
            this.artist = artist
            this.artistNormalized = artist.normalizeForSearch()
            this.album = album
            this.albumNormalized = album.normalizeForSearch()
            this.genre = genre
            this.genreNormalized = genre.normalizeForSearch()
            this.composer = composer
            this.composerNormalized = composer.normalizeForSearch()
            this.year = year
            this.path = path
            this.name = path.substringAfterLast('/')
            this.uri = "content://media/external/audio/media/$id"
            this.duration = 180_000L
            this.size = 5_000_000L
            this.isAvailable = true
        }
    }
}
