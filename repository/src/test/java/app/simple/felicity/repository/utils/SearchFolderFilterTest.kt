package app.simple.felicity.repository.utils

import app.simple.felicity.repository.models.Audio
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchFolderFilterTest {

    private val externalRoot = "/storage/emulated/0"

    private val docIdMap = mapOf(
            "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2FRecordings%2Flive_direct.mp3" to
                    "primary:Music/Recordings/live_direct.mp3",
            "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2FRecordings%2F2024%2Flive_2024.mp3" to
                    "primary:Music/Recordings/2024/live_2024.mp3",
            "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2FRecordings%2F2025%2Flive_2025.mp3" to
                    "primary:Music/Recordings/2025/live_2025.mp3",
            "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2FRecordings%2F2025%2FBonus%2Flive_bonus.mp3" to
                    "primary:Music/Recordings/2025/Bonus/live_bonus.mp3",
            "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2FPop%20Rock%2Flive_pop_rock.mp3" to
                    "primary:Music/Pop Rock/live_pop_rock.mp3",
            "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2FPop%2Flive_pop.mp3" to
                    "primary:Music/Pop/live_pop.mp3"
    )

    private fun extractDocId(uri: String): String? = docIdMap[uri]

    private fun audio(path: String?, uri: String = ""): Audio {
        return Audio().apply {
            this.path = path
            this.uri = uri
        }
    }

    @Test
    fun `inactive filter matches every track`() {
        val filter = SearchFolderFilter(folderPaths = emptySet(), recursive = false)

        assertFalse(filter.isActive())
        assertTrue(filter.matches(audio("/storage/emulated/0/Music/a.mp3"), externalRoot, ::extractDocId))
        assertTrue(filter.matches(audio(null, "content://other"), externalRoot, ::extractDocId))
    }

    @Test
    fun `single folder recursive matches descendants and rejects siblings`() {
        val filter = SearchFolderFilter(
                folderPaths = setOf("/storage/emulated/0/Music/Recordings/2024"),
                recursive = true
        )

        assertTrue(filter.matches(audio("/storage/emulated/0/Music/Recordings/2024/live.mp3"), externalRoot, ::extractDocId))
        assertTrue(filter.matches(audio("/storage/emulated/0/Music/Recordings/2024/Sub/live.mp3"), externalRoot, ::extractDocId))
        assertFalse(filter.matches(audio("/storage/emulated/0/Music/Recordings/live_direct.mp3"), externalRoot, ::extractDocId))
        assertFalse(filter.matches(audio("/storage/emulated/0/Music/Recordings/2025/live.mp3"), externalRoot, ::extractDocId))
    }

    @Test
    fun `single folder non recursive matches only direct children`() {
        val filter = SearchFolderFilter(
                folderPaths = setOf("/storage/emulated/0/Music/Recordings"),
                recursive = false
        )

        assertTrue(filter.matches(audio("/storage/emulated/0/Music/Recordings/live_direct.mp3"), externalRoot, ::extractDocId))
        assertFalse(filter.matches(audio("/storage/emulated/0/Music/Recordings/2024/live_2024.mp3"), externalRoot, ::extractDocId))
        assertFalse(filter.matches(audio("/storage/emulated/0/Music/Recordings/2025/Bonus/live.mp3"), externalRoot, ::extractDocId))
    }

    @Test
    fun `folder prefix boundary prevents Pop from matching Pop Rock`() {
        val filter = SearchFolderFilter(
                folderPaths = setOf("primary:Music/Pop"),
                recursive = true
        )

        assertTrue(filter.matches(audio("/storage/emulated/0/Music/Pop/live.mp3"), externalRoot, ::extractDocId))
        assertFalse(filter.matches(audio("/storage/emulated/0/Music/Pop Rock/live.mp3"), externalRoot, ::extractDocId))

        val popRockUriOnly = audio(
                path = null,
                uri = "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2FPop%20Rock%2Flive_pop_rock.mp3"
        )
        val popUriOnly = audio(
                path = null,
                uri = "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2FPop%2Flive_pop.mp3"
        )
        assertTrue(filter.matches(popUriOnly, externalRoot, ::extractDocId))
        assertFalse(filter.matches(popRockUriOnly, externalRoot, ::extractDocId))
    }

    @Test
    fun `multiple folders produce union with recursion on and off`() {
        val folders = setOf("primary:Music/Recordings/2024", "primary:Music/Recordings/2025")

        val recursiveFilter = SearchFolderFilter(folderPaths = folders, recursive = true)
        assertTrue(recursiveFilter.matches(audio("/storage/emulated/0/Music/Recordings/2024/a.mp3"), externalRoot, ::extractDocId))
        assertTrue(recursiveFilter.matches(audio("/storage/emulated/0/Music/Recordings/2025/b.mp3"), externalRoot, ::extractDocId))
        assertTrue(recursiveFilter.matches(audio("/storage/emulated/0/Music/Recordings/2025/Bonus/c.mp3"), externalRoot, ::extractDocId))
        assertFalse(recursiveFilter.matches(audio("/storage/emulated/0/Music/Recordings/direct.mp3"), externalRoot, ::extractDocId))

        val directOnlyFilter = SearchFolderFilter(folderPaths = folders, recursive = false)
        assertTrue(directOnlyFilter.matches(audio("/storage/emulated/0/Music/Recordings/2024/a.mp3"), externalRoot, ::extractDocId))
        assertTrue(directOnlyFilter.matches(audio("/storage/emulated/0/Music/Recordings/2025/b.mp3"), externalRoot, ::extractDocId))
        assertFalse(directOnlyFilter.matches(audio("/storage/emulated/0/Music/Recordings/2025/Bonus/c.mp3"), externalRoot, ::extractDocId))
    }

    @Test
    fun `matches via SAF document ID when Audio path is null`() {
        val filter = SearchFolderFilter(
                folderPaths = setOf("primary:Music/Recordings"),
                recursive = false
        )

        val directSafOnly = audio(
                path = null,
                uri = "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2FRecordings%2Flive_direct.mp3"
        )
        val nestedSafOnly = audio(
                path = null,
                uri = "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2FRecordings%2F2024%2Flive_2024.mp3"
        )

        assertTrue(filter.matches(directSafOnly, externalRoot, ::extractDocId))
        assertFalse(filter.matches(nestedSafOnly, externalRoot, ::extractDocId))
    }

    @Test
    fun `supports root volume docId for direct and recursive matches`() {
        val rootTrackUri = "content://root/primary:direct.mp3"
        val nestedTrackUri = "content://root/primary:Music/nested.mp3"
        val customExtractor: (String) -> String? = { uri ->
            when (uri) {
                rootTrackUri -> "primary:direct.mp3"
                nestedTrackUri -> "primary:Music/nested.mp3"
                else -> null
            }
        }

        val directOnly = SearchFolderFilter(folderPaths = setOf("primary:"), recursive = false)
        assertTrue(directOnly.matches(audio(null, rootTrackUri), externalRoot, customExtractor))
        assertFalse(directOnly.matches(audio(null, nestedTrackUri), externalRoot, customExtractor))

        val recursive = SearchFolderFilter(folderPaths = setOf("primary:"), recursive = true)
        assertTrue(recursive.matches(audio(null, rootTrackUri), externalRoot, customExtractor))
        assertTrue(recursive.matches(audio(null, nestedTrackUri), externalRoot, customExtractor))
    }

    @Test
    fun `sd card docId maps to storage volume path`() {
        val filter = SearchFolderFilter(folderPaths = setOf("1234-5678:Audio/Live"), recursive = true)
        assertTrue(filter.matches(audio("/storage/1234-5678/Audio/Live/set.flac"), externalRoot, ::extractDocId))
        assertFalse(filter.matches(audio("/storage/1234-5678/Audio/Studio/set.flac"), externalRoot, ::extractDocId))
    }

    @Test
    fun `displayNameOf and readablePathOf format SAF and filesystem paths`() {
        assertEquals("2024", SearchFolderFilter.displayNameOf("primary:Music/Recordings/2024"))
        assertEquals("Music/Recordings/2024", SearchFolderFilter.readablePathOf("primary:Music/Recordings/2024"))
        assertEquals("Internal Storage", SearchFolderFilter.displayNameOf("primary:"))
        assertEquals("Internal Storage", SearchFolderFilter.readablePathOf("primary:"))
        assertEquals("2024", SearchFolderFilter.displayNameOf("/storage/emulated/0/Music/Recordings/2024/"))
        assertEquals("/storage/emulated/0/Music/Recordings/2024", SearchFolderFilter.readablePathOf("/storage/emulated/0/Music/Recordings/2024/"))
    }
}
