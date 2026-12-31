package app.simple.felicity.repository.repositories

import android.app.Application
import android.content.UriPermission
import androidx.core.content.edit
import androidx.core.net.toUri
import app.simple.felicity.manager.SharedPreferences
import app.simple.felicity.repository.database.dao.AudioDao
import app.simple.felicity.repository.database.instances.AudioDatabase
import app.simple.felicity.repository.models.Audio
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class AudioRepositoryFolderHierarchyTest {

    private lateinit var application: Application
    private lateinit var audioDao: AudioDao
    private lateinit var repository: AudioRepository

    private val library = mutableListOf<Audio>()

    @Before
    fun setUp() {
        application = RuntimeEnvironment.getApplication()
        SharedPreferences.init(application)
        SharedPreferences.getSharedPreferences().edit(commit = true) { clear() }

        audioDao = mockk(relaxed = true)
        every { audioDao.getFilteredAudio(any(), any()) } answers { flowOf(library.toMutableList()) }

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
    fun `falls back to Audio path hierarchy when no SAF permissions are granted`() = runBlocking {
        library.clear()
        library.addAll(
                listOf(
                        audio(1L, "/storage/emulated/0/Music/Recordings/direct.mp3", "content://media/1"),
                        audio(2L, "/storage/emulated/0/Music/Recordings/2024/a.mp3", "content://media/2"),
                        audio(3L, "/storage/emulated/0/Music/Recordings/2025/b.mp3", "content://media/3")
                )
        )

        val rootNodes = repository.getFolderHierarchyNodes(null).first()
        assertEquals(1, rootNodes.size)
        assertEquals("/storage/emulated/0/Music/Recordings", rootNodes.first().folder.path)
        assertEquals("Recordings", rootNodes.first().folder.name)
        assertEquals(3, rootNodes.first().folder.songCount)
        assertEquals(1, rootNodes.first().directSongCount)
        assertTrue(rootNodes.first().hasChildren)

        val childNodes = repository.getFolderHierarchyNodes("/storage/emulated/0/Music/Recordings").first()
        assertEquals(listOf("2024", "2025"), childNodes.map { it.folder.name })
        assertEquals(1, childNodes[0].directSongCount)
        assertEquals(1, childNodes[1].directSongCount)
        assertFalse(childNodes[0].hasChildren)
        assertFalse(childNodes[1].hasChildren)
    }

    @Test
    fun `uses SAF granted trees and document IDs when persisted permissions exist`() = runBlocking {
        val treeUri = "content://com.android.externalstorage.documents/tree/primary%3AMusic".toUri()
        val perm = mockk<UriPermission>()
        every { perm.isReadPermission } returns true
        every { perm.uri } returns treeUri

        val resolverSpy = spyk(application.contentResolver)
        every { resolverSpy.persistedUriPermissions } returns listOf(perm)

        val contextSpy = spyk(application)
        every { contextSpy.contentResolver } returns resolverSpy

        val safRepo = AudioRepository(contextSpy)

        library.clear()
        library.addAll(
                listOf(
                        audio(
                                1L,
                                "/storage/emulated/0/Music/Recordings/2024/a.mp3",
                                "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2FRecordings%2F2024%2Fa.mp3"
                        ),
                        audio(
                                2L,
                                "/storage/emulated/0/Music/Recordings/2025/b.mp3",
                                "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2FRecordings%2F2025%2Fb.mp3"
                        )
                )
        )

        val rootNodes = safRepo.getFolderHierarchyNodes(null).first()
        assertEquals(1, rootNodes.size)
        assertEquals("primary:Music", rootNodes.first().folder.path)
        assertEquals("Music", rootNodes.first().folder.name)
        assertEquals(2, rootNodes.first().folder.songCount)
        assertEquals(0, rootNodes.first().directSongCount)
        assertTrue(rootNodes.first().hasChildren)

        val musicChildren = safRepo.getFolderHierarchyNodes("primary:Music").first()
        assertEquals(listOf("primary:Music/Recordings"), musicChildren.map { it.folder.path })
        assertEquals(0, musicChildren.first().directSongCount)
        assertTrue(musicChildren.first().hasChildren)

        val recordingsChildren = safRepo.getFolderHierarchyNodes("primary:Music/Recordings").first()
        assertEquals(listOf("primary:Music/Recordings/2024", "primary:Music/Recordings/2025"), recordingsChildren.map { it.folder.path })
        assertEquals(1, recordingsChildren[0].directSongCount)
        assertEquals(1, recordingsChildren[1].directSongCount)
        assertFalse(recordingsChildren[0].hasChildren)
        assertFalse(recordingsChildren[1].hasChildren)
    }

    private fun audio(id: Long, path: String, uri: String): Audio {
        return Audio().apply {
            this.id = id
            this.path = path
            this.uri = uri
            this.duration = 120_000L
            this.size = 1_000_000L
            this.isAvailable = true
        }
    }
}
