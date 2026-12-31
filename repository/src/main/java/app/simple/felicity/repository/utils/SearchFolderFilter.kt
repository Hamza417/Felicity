package app.simple.felicity.repository.utils

import android.os.Environment
import android.provider.DocumentsContract
import androidx.core.net.toUri
import app.simple.felicity.preferences.SearchPreferences
import app.simple.felicity.repository.models.Audio

/**
 * Matches tracks against one or more user-selected folders in the Search panel.
 *
 * Selected entries can be SAF document IDs (e.g. `"primary:Music/Recordings"`),
 * SAF tree/document URIs (`"content://..."`), or real POSIX filesystem paths
 * (e.g. `"/storage/emulated/0/Music/Recordings"`). Every entry is resolved to both
 * a document-ID target and a filesystem-path target when possible so tracks match
 * consistently via either [Audio.path] or [Audio.uri].
 *
 * When [recursive] is `true`, files in the selected folders and all nested subfolders
 * match (respecting a `/` boundary so `Music/Pop` never swallows `Music/Pop Rock`).
 * When [recursive] is `false`, only files sitting directly inside the selected
 * folders match.
 */
data class SearchFolderFilter(
        val folderPaths: Set<String> = emptySet(),
        val recursive: Boolean = true
) {

    private data class FolderTarget(
            val docId: String?,
            val fsPath: String?
    ) {
        fun matches(
                audioPath: String?,
                audioUri: String?,
                docIdExtractor: (String) -> String?,
                recursive: Boolean
        ): Boolean {
            if (!audioPath.isNullOrBlank() && fsPath != null) {
                val normalizedAudioPath = normalizeFsPath(audioPath)
                val audioParent = parentFsPathOf(normalizedAudioPath)
                val fsMatched = if (recursive) {
                    if (fsPath == "/") {
                        normalizedAudioPath.startsWith("/")
                    } else {
                        audioParent == fsPath || normalizedAudioPath.startsWith("$fsPath/")
                    }
                } else {
                    audioParent == fsPath
                }
                if (fsMatched) return true
            }

            if (!audioUri.isNullOrBlank() &&
                    audioUri.startsWith("content://", ignoreCase = true) &&
                    docId != null
            ) {
                val rawDocId = docIdExtractor(audioUri)
                if (!rawDocId.isNullOrBlank()) {
                    val audioDocId = normalizeDocId(rawDocId)
                    val audioParentDocId = parentDocIdOf(audioDocId)
                    val docMatched = if (recursive) {
                        if (docId.endsWith(':')) {
                            audioDocId.startsWith(docId) && audioDocId != docId
                        } else {
                            audioParentDocId == docId || audioDocId.startsWith("$docId/")
                        }
                    } else {
                        audioParentDocId == docId
                    }
                    if (docMatched) return true
                }
            }

            return false
        }
    }

    private val defaultTargets: List<FolderTarget> by lazy {
        buildTargets(defaultExternalStorageRoot(), ::defaultDocIdExtractor)
    }

    /** Returns `true` when at least one folder filter is configured. */
    fun isActive(): Boolean = folderPaths.any { it.isNotBlank() }

    /**
     * Returns `true` when [audio] falls within any selected folder according to [recursive],
     * or when no folders are selected.
     */
    fun matches(audio: Audio): Boolean {
        if (!isActive()) return true
        return defaultTargets.any { target ->
            target.matches(
                    audioPath = audio.path,
                    audioUri = audio.uri,
                    docIdExtractor = ::defaultDocIdExtractor,
                    recursive = recursive
            )
        }
    }

    /**
     * Testable overload allowing JVM tests to supply storage root and URI docId extraction
     * without requiring Android framework runtime classes.
     */
    internal fun matches(
            audio: Audio,
            externalStorageRoot: String?,
            docIdExtractor: (String) -> String?
    ): Boolean {
        if (!isActive()) return true
        val targets = buildTargets(externalStorageRoot, docIdExtractor)
        return targets.any { target ->
            target.matches(
                    audioPath = audio.path,
                    audioUri = audio.uri,
                    docIdExtractor = docIdExtractor,
                    recursive = recursive
            )
        }
    }

    private fun buildTargets(
            externalStorageRoot: String?,
            docIdExtractor: (String) -> String?
    ): List<FolderTarget> {
        return folderPaths.mapNotNull { entry ->
            if (entry.isBlank()) return@mapNotNull null
            parseTarget(entry, externalStorageRoot, docIdExtractor)
        }
    }

    companion object {

        val EMPTY = SearchFolderFilter()

        /** Builds a [SearchFolderFilter] from persisted [SearchPreferences]. */
        fun fromPreferences(): SearchFolderFilter {
            return SearchFolderFilter(
                    folderPaths = SearchPreferences.getFolderFilters(),
                    recursive = SearchPreferences.isFolderFilterRecursive()
            )
        }

        /** Returns the short leaf folder name for display in chips and headers. */
        fun displayNameOf(folderPath: String): String {
            if (folderPath.isBlank()) return ""
            if (folderPath.startsWith('/')) {
                return folderPath.trimEnd('/').substringAfterLast('/').ifEmpty { "/" }
            }
            val normalized = normalizeDocId(folderPath)
            if (normalized.endsWith(':')) {
                val volume = normalized.removeSuffix(":")
                return if (volume.equals("primary", ignoreCase = true)) "Internal Storage" else volume
            }
            val segment = normalized.substringAfterLast('/')
            return if (segment.contains(':')) segment.substringAfter(':') else segment
        }

        /** Returns a user-friendly path string (e.g. `"Music/Recordings/2024"`). */
        fun readablePathOf(folderPath: String): String {
            if (folderPath.isBlank()) return ""
            if (folderPath.startsWith('/')) {
                return normalizeFsPath(folderPath)
            }
            val normalized = normalizeDocId(folderPath)
            val colon = normalized.indexOf(':')
            if (colon < 0) return normalized
            val volume = normalized.substring(0, colon)
            val relative = normalized.substring(colon + 1)
            return if (volume.equals("primary", ignoreCase = true)) {
                relative.ifEmpty { "Internal Storage" }
            } else {
                if (relative.isEmpty()) volume else "$volume/$relative"
            }
        }

        private fun parseTarget(
                rawEntry: String,
                externalStorageRoot: String?,
                docIdExtractor: (String) -> String?
        ): FolderTarget? {
            return when {
                rawEntry.startsWith("content://", ignoreCase = true) -> {
                    val docId = docIdExtractor(rawEntry)?.let(::normalizeDocId) ?: return null
                    FolderTarget(docId = docId, fsPath = filesystemPathOfDocId(docId, externalStorageRoot))
                }
                rawEntry.startsWith("/") -> {
                    val fsPath = normalizeFsPath(rawEntry)
                    FolderTarget(docId = docIdOfFsPath(fsPath, externalStorageRoot), fsPath = fsPath)
                }
                else -> {
                    val docId = normalizeDocId(rawEntry)
                    FolderTarget(docId = docId, fsPath = filesystemPathOfDocId(docId, externalStorageRoot))
                }
            }
        }

        private fun normalizeFsPath(path: String): String {
            val trimmed = path.trimEnd('/')
            return trimmed.ifEmpty { if (path.startsWith('/')) "/" else "" }
        }

        private fun normalizeDocId(docId: String): String {
            if (docId.endsWith(':')) return docId
            return docId.trimEnd('/')
        }

        private fun parentFsPathOf(normalizedAudioPath: String): String {
            val lastSlash = normalizedAudioPath.lastIndexOf('/')
            return when {
                lastSlash > 0 -> normalizedAudioPath.substring(0, lastSlash)
                lastSlash == 0 -> "/"
                else -> ""
            }
        }

        private fun parentDocIdOf(normalizedAudioDocId: String): String {
            val lastSlash = normalizedAudioDocId.lastIndexOf('/')
            if (lastSlash >= 0) {
                return normalizedAudioDocId.substring(0, lastSlash)
            }
            val colon = normalizedAudioDocId.indexOf(':')
            return if (colon >= 0 && colon + 1 < normalizedAudioDocId.length) {
                normalizedAudioDocId.substring(0, colon + 1)
            } else {
                ""
            }
        }

        private fun filesystemPathOfDocId(docId: String, externalStorageRoot: String?): String? {
            val colon = docId.indexOf(':')
            if (colon <= 0) return null
            val volume = docId.substring(0, colon)
            val relative = docId.substring(colon + 1)
            val root = if (volume.equals("primary", ignoreCase = true)) {
                externalStorageRoot?.let(::normalizeFsPath) ?: return null
            } else {
                "/storage/$volume"
            }
            return if (relative.isEmpty()) root else "$root/$relative"
        }

        private fun docIdOfFsPath(fsPath: String, externalStorageRoot: String?): String? {
            if (externalStorageRoot != null) {
                val normRoot = normalizeFsPath(externalStorageRoot)
                if (fsPath == normRoot) return "primary:"
                if (fsPath.startsWith("$normRoot/")) {
                    return "primary:${fsPath.removePrefix("$normRoot/")}"
                }
            }
            if (fsPath.startsWith("/storage/")) {
                val afterStorage = fsPath.removePrefix("/storage/")
                val volume = afterStorage.substringBefore('/')
                if (volume.isNotEmpty() && !volume.equals("emulated", ignoreCase = true)) {
                    val relative = if (afterStorage.contains('/')) afterStorage.substringAfter('/') else ""
                    return "$volume:$relative"
                }
            }
            return null
        }

        private fun defaultExternalStorageRoot(): String? {
            return runCatching { Environment.getExternalStorageDirectory().absolutePath }.getOrNull()
        }

        private fun defaultDocIdExtractor(uriString: String): String? {
            return runCatching { DocumentsContract.getDocumentId(uriString.toUri()) }.getOrNull()
        }
    }
}
