package app.simple.felicity.repository.repositories

import android.app.Application
import androidx.core.content.edit
import app.simple.felicity.constants.CommonPreferencesConstants
import app.simple.felicity.core.utils.StringUtils.normalizeForSearch
import app.simple.felicity.manager.SharedPreferences
import app.simple.felicity.preferences.SearchPreferences
import app.simple.felicity.repository.database.dao.AudioDao
import app.simple.felicity.repository.database.instances.AudioDatabase
import app.simple.felicity.repository.models.Audio
import app.simple.felicity.repository.sort.SearchSort.searchSorted
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class AudioRepositorySearchTest {

    private lateinit var application: Application
    private lateinit var audioDao: AudioDao
    private lateinit var repository: AudioRepository

    @Before
    fun setUp() {
        application = RuntimeEnvironment.getApplication()
        SharedPreferences.init(application)
        SharedPreferences.getSharedPreferences().edit(commit = true) { clear() }

        audioDao = mockk(relaxed = true)
        val mockDb = mockk<AudioDatabase>(relaxed = true)
        every { mockDb.audioDao() } returns audioDao

        mockkObject(AudioDatabase.Companion)
        every { AudioDatabase.getInstance(any()) } returns mockDb

        repository = AudioRepository(application)
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `searchAudioFlow normalizes query and delegates to single searchAudioFiltered DAO query`() = runBlocking {
        val sample = audio(id = 1L, title = "Café", artist = "Artist", album = "Album", composer = null)
        every { audioDao.searchAudioFiltered("cafe", any(), any()) } returns flowOf(mutableListOf(sample))

        val result = repository.searchAudioFlow("Café").first()

        assertEquals(listOf(sample), result)
        verify(exactly = 1) { audioDao.searchAudioFiltered("cafe", any(), any()) }
    }

    @Test
    fun `deriveMatchingArtists honors whitelist case-insensitively and splits collaborations`() {
        val acdc1 = audio(id = 1L, title = "T1", artist = "ac/dc", album = "Back in Black", composer = null)
        val acdc2 = audio(id = 2L, title = "T2", artist = "AC/DC", album = "Highway to Hell", composer = null)
        val collab = audio(id = 3L, title = "T3", artist = "Live One feat. Other Guy", album = "Collab", composer = null)

        val whitelisted = repository.deriveMatchingArtists(listOf(acdc1, acdc2), "ac/dc")
        assertEquals(listOf("ac/dc", "AC/DC"), whitelisted.map { it.name })

        val split = repository.deriveMatchingArtists(listOf(collab), "live")
        assertEquals(listOf("Live One"), split.map { it.name })
        assertEquals(1, split.first().trackCount)
        assertEquals(1, split.first().albumCount)
    }

    @Test
    fun `deriveMatchingComposers groups matches accurately ignores blanks and sorts case-insensitively`() {
        val songs = listOf(
                audio(id = 1L, title = "A", artist = "X", album = "Alb1", composer = "zeta Live"),
                audio(id = 2L, title = "B", artist = "X", album = "Alb1", composer = "zeta Live"),
                audio(id = 3L, title = "C", artist = "X", album = "Alb2", composer = "zeta Live"),
                audio(id = 4L, title = "D", artist = "Y", album = "Alb3", composer = "Alpha Live"),
                audio(id = 5L, title = "E", artist = "Z", album = "Alb4", composer = "   "),
                audio(id = 6L, title = "F", artist = "Z", album = "Alb5", composer = "Unrelated")
        )

        val composers = repository.deriveMatchingComposers(songs, "live")

        assertEquals(listOf("Alpha Live", "zeta Live"), composers.map { it.name })
        assertEquals(1, composers[0].trackCount)
        assertEquals(1, composers[0].albumCount)
        assertEquals(3, composers[1].trackCount)
        assertEquals(2, composers[1].albumCount)
    }

    @Test
    fun `searchSorted sorts case-insensitively and preserves null-first ascending and null-last descending`() {
        val a = audio(id = 1L, title = "alpha", artist = "A", album = "X", composer = null)
        val b = audio(id = 2L, title = "Beta", artist = "B", album = "Y", composer = null)
        val nullTitle = audio(id = 3L, title = null, artist = "C", album = "Z", composer = null)

        SearchPreferences.setSongSort(CommonPreferencesConstants.BY_TITLE)
        SearchPreferences.setSortingStyle(CommonPreferencesConstants.ASCENDING)
        assertEquals(listOf(nullTitle, a, b), listOf(b, a, nullTitle).searchSorted())

        SearchPreferences.setSortingStyle(CommonPreferencesConstants.DESCENDING)
        assertEquals(listOf(b, a, nullTitle), listOf(nullTitle, a, b).searchSorted())
    }

    private fun audio(
            id: Long,
            title: String?,
            artist: String?,
            album: String?,
            composer: String?
    ): Audio {
        return Audio().apply {
            this.id = id
            this.title = title
            this.titleNormalized = title?.normalizeForSearch()
            this.artist = artist
            this.artistNormalized = artist?.normalizeForSearch()
            this.album = album
            this.albumNormalized = album?.normalizeForSearch()
            this.composer = composer
            this.composerNormalized = composer?.normalizeForSearch()
            this.uri = "content://media/external/audio/media/$id"
            this.path = "/storage/emulated/0/Music/$id.mp3"
            this.isAvailable = true
        }
    }
}
