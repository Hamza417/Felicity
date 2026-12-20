package app.simple.felicity.repository.utils

import android.os.Environment
import android.provider.DocumentsContract
import androidx.core.net.toUri
import app.simple.felicity.preferences.LibraryPreferences
import app.simple.felicity.repository.models.Audio

/**
 * Decides whether a song comes from a folder the user has blacklisted for the
 * auto-generated mixes (Recommended, Discover and Random Picks).
 *
 * The blacklist stores tree-scoped SAF document URIs, one per excluded folder.
 * From such a URI we only need two things: the provider authority and the document
 * ID. A song is excluded when its own document ID equals the excluded one or lives
 * underneath it — a plain string prefix check with a `/` boundary, so
 * `primary:Music/A` never swallows `primary:Music/AB`.
 *
 * Songs that are not backed by a SAF document URI (legacy rows that only carry an
 * absolute path) fall back to a filesystem prefix match. The fallback also catches
 * files that were indexed twice because both a parent and a child folder were
 * granted: the two rows have different URIs but resolve to the same path.
 *
 * Instances are immutable and cheap to build; create one per mix generation.
 *
 * @author Hamza417
 */
class MixesSourceFilter private constructor(
        private val excluded: List<ExcludedFolder>
) {

    /**
     * Identity of a folder inside a document provider. Document IDs are only unique
     * per authority, so the authority is part of the key.
     */
    data class FolderKey(
            val authority: String,
            val documentId: String
    ) {

        /** True when [other] is this folder or lives inside it. */
        fun covers(other: FolderKey): Boolean {
            if (!authority.equals(other.authority, ignoreCase = true)) return false
            return other.documentId == documentId ||
                    other.documentId.startsWith("$documentId/")
        }
    }

    private data class ExcludedFolder(
            val key: FolderKey,
            val filesystemPath: String?
    ) {

        fun matches(audioKey: FolderKey): Boolean {
            return key.covers(audioKey)
        }

        fun matchesPath(path: String): Boolean {
            val prefix = filesystemPath ?: return false
            return path == prefix || path.startsWith("$prefix/")
        }
    }

    fun isEmpty(): Boolean = excluded.isEmpty()

    /**
     * Returns true when [audio] must be kept out of the mix candidate pool.
     */
    fun isExcluded(audio: Audio): Boolean {
        if (excluded.isEmpty()) return false

        val uri = audio.uri
        if (uri.startsWith("content://", ignoreCase = true)) {
            val key = parseKey(uri)
            if (key != null && excluded.any { it.matches(key) }) return true
        }

        // Fallback for rows without a usable SAF document ID. A null path means we
        // cannot attribute the song to any folder, so it stays in the pool.
        val path = audio.path ?: return false
        return excluded.any { it.matchesPath(path) }
    }

    companion object {

        private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"

        val EMPTY = MixesSourceFilter(emptyList())

        /**
         * Builds a filter from the currently stored blacklist. Malformed or unparsable
         * entries are skipped rather than failing the whole mix generation.
         */
        fun fromPreferences(): MixesSourceFilter {
            val entries = LibraryPreferences.getMixesFolderBlacklist()
            if (entries.isEmpty()) return EMPTY

            val parsed = entries.mapNotNull { entry ->
                val key = parseKey(entry) ?: return@mapNotNull null
                ExcludedFolder(key, filesystemPathOf(key))
            }

            return if (parsed.isEmpty()) EMPTY else MixesSourceFilter(parsed)
        }

        /**
         * Extracts the authority and document ID from a tree-scoped document URI.
         * Returns null for anything that is not a document URI, including plain
         * filesystem paths.
         */
        fun parseKey(uriString: String): FolderKey? {
            val uri = runCatching { uriString.toUri() }.getOrNull() ?: return null
            val authority = uri.authority ?: return null
            val documentId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
                    ?: return null
            return FolderKey(authority, documentId)
        }

        /**
         * Best-effort mapping of an external-storage document ID to its real path.
         * `primary:Music/Audiobooks` becomes `<external storage>/Music/Audiobooks`,
         * and a volume ID such as `1234-5678:Music` becomes `/storage/1234-5678/Music`.
         *
         * Other providers have no reliable mapping, so they simply skip the path
         * fallback and rely on the document ID match.
         */
        private fun filesystemPathOf(key: FolderKey): String? {
            if (!key.authority.equals(EXTERNAL_STORAGE_AUTHORITY, ignoreCase = true)) {
                return null
            }

            val volume = key.documentId.substringBefore(':', "")
            if (volume.isEmpty()) return null

            val relative = key.documentId.substringAfter(':', "")
            val root = if (volume.equals("primary", ignoreCase = true)) {
                Environment.getExternalStorageDirectory().absolutePath
            } else {
                "/storage/$volume"
            }

            return if (relative.isEmpty()) root else "$root/$relative"
        }
    }
}
