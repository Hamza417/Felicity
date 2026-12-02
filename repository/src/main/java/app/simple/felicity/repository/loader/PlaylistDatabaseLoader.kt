package app.simple.felicity.repository.loader

import android.content.Context
import android.provider.DocumentsContract
import android.util.Log
import androidx.annotation.WorkerThread
import androidx.core.net.toUri
import app.simple.felicity.core.m3u.M3uParser
import app.simple.felicity.repository.database.instances.AudioDatabase
import app.simple.felicity.repository.models.Audio
import app.simple.felicity.repository.models.Playlist
import app.simple.felicity.repository.models.PlaylistSongCrossRef
import app.simple.felicity.repository.scanners.AudioScanner
import app.simple.felicity.repository.scanners.SAFFile
import app.simple.felicity.shared.utils.ProcessUtils.checkNotMainThread
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.text.Normalizer
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Folds a document ID path fragment into the form used for M3U matching: NFC first so
 * canonically equivalent spellings compare equal, then lowercased. Declared at file
 * scope so the behaviour can be unit tested without a device.
 */
internal fun String.matchKey(): String =
    Normalizer.normalize(this, Normalizer.Form.NFC).lowercase()

/**
 * Scans every SAF tree the user has granted for M3U playlist files, then keeps
 * the local Room database in sync with whatever it finds.
 *
 * <p>The matching strategy mirrors how [AudioRepository.getFolderContents] works —
 * everything is done through SAF document IDs extracted from the content URIs already
 * stored in the database. No extra MediaStore queries, no POSIX path gymnastics.</p>
 *
 * <p>On every run the loader does three things:</p>
 * <ol>
 *   <li>Creates a new playlist row for every M3U file that has no row yet.</li>
 *   <li>Refreshes the song links of any M3U playlist whose source file has changed
 *       since the last scan (detected via last-modified timestamp).</li>
 *   <li>Deletes playlist rows whose M3U source file has disappeared from storage.</li>
 * </ol>
 *
 * @author Hamza417
 */
@Singleton
@WorkerThread
class PlaylistDatabaseLoader @Inject constructor(private val context: Context) {

    companion object {
        private const val TAG = "PlaylistDatabaseLoader"
    }

    /**
     * An indexed row plus the lowercase spelling of its raw filename. When two files
     * only differ by Unicode form (or case), [matchKey] folds them onto one bucket;
     * keeping the raw spelling lets an identically spelled entry pick the right one.
     */
    private data class IndexedAudio(val audio: Audio, val rawFilename: String)

    private val audioDatabase: AudioDatabase by lazy {
        AudioDatabase.getInstance(context)
    }

    /**
     * Entry point — called by [AudioDatabaseService] right after the audio scan finishes
     * so every track referenced by M3U files is guaranteed to be in the database already.
     */
    suspend fun processM3uFiles() {
        checkNotMainThread()

        val startTime = System.currentTimeMillis()
        Log.d(TAG, "Starting M3U playlist processing...")

        val treeUriStrings = context.contentResolver.persistedUriPermissions
            .filter { it.isReadPermission }
            .map { it.uri.toString() }

        val playlistDao = audioDatabase.playlistDao()
        val audioDao = audioDatabase.audioDao() ?: run {
            Log.e(TAG, "AudioDao is unavailable — skipping M3U processing.")
            return
        }

        // Collect every M3U file from all granted SAF trees.
        val m3uFiles = mutableListOf<SAFFile>()
        val scanner = AudioScanner()
        for (uriStr in treeUriStrings) {
            val found = scanner.getM3uFiles(context, uriStr.toUri())
            Log.d(TAG, "Found ${found.size} M3U file(s) in $uriStr")
            m3uFiles.addAll(found)
        }

        val existingPlaylists = playlistDao.getAllM3uPlaylists()
        val existingByKey = existingPlaylists.associateBy { it.m3uFilePath ?: "" }

        // Find which M3U files actually need to be parsed (new or modified)
        val filesToProcess = m3uFiles.filter { m3uFile ->
            val uriKey = m3uFile.uri.toString()
            val existing = existingByKey[uriKey]
            existing == null || existing.dateModified < m3uFile.lastModified
        }

        val visitedKeys = m3uFiles.map { it.uri.toString() }.toSet()
        val stalePlaylists = existingPlaylists.filter {
            it.m3uFilePath != null && it.m3uFilePath !in visitedKeys
        }

        if (filesToProcess.isEmpty() && stalePlaylists.isEmpty()) {
            Log.d(TAG, "M3U processing done in ${(System.currentTimeMillis() - startTime) / 1000}s — " +
                    "No playlists to update or delete.")
            return
        }

        // Pull every audio row once and build two lookup tables from their SAF document IDs.
        // This is only done if we actually have M3U files to process, saving a massive DB query
        // and map allocation step when the library hasn't changed.
        val audioByDirAndName = HashMap<String, HashMap<String, MutableList<IndexedAudio>>>()
        val audioByFilename = HashMap<String, MutableList<IndexedAudio>>()

        if (filesToProcess.isNotEmpty()) {
            val allAudio = audioDao.getAllAudioListAll()

            for (audio in allAudio) {
                val docId = docIdOf(audio.uri) ?: continue
                val rawFilename = docId.substringAfterLast('/')
                if (rawFilename.isEmpty()) continue

                val parentKey = docId.substringBeforeLast('/', missingDelimiterValue = "").matchKey()
                val filenameKey = rawFilename.matchKey()
                val indexed = IndexedAudio(audio, rawFilename.lowercase())

                val inDir = audioByDirAndName.getOrPut(parentKey) { HashMap() }
                val bucket = inDir.getOrPut(filenameKey) { mutableListOf() }
                if (bucket.isNotEmpty()) {
                    Log.w(TAG, "Filename collision in '$parentKey': '$filenameKey' matches " +
                            "another row — exact spelling will be preferred.")
                }
                bucket.add(indexed)
                audioByFilename.getOrPut(filenameKey) { mutableListOf() }.add(indexed)
            }
            Log.d(TAG, "Built lookup index: ${allAudio.size} rows, " +
                    "${audioByDirAndName.size} unique parent directories.")
        }

        for ((uri, name, _, lastModified) in filesToProcess) {
            val uriKey = uri.toString()
            val existing = existingByKey[uriKey]

            // Open the M3U text through the ContentResolver — SAF-safe, no file descriptor
            // tricks needed, just a plain input stream from the content URI.
            val content = runCatching {
                context.contentResolver.openInputStream(uri)
                    ?.bufferedReader(Charsets.UTF_8)
                    ?.readText()
            }.getOrNull() ?: run {
                Log.e(TAG, "Could not read M3U file: $uriKey")
                continue
            }

            val parsed = M3uParser.parse(content)
            val playlistName = parsed.name?.takeIf { it.isNotBlank() }
                ?: name.substringBeforeLast('.').ifBlank { "Unnamed Playlist" }

            // Extract the SAF document ID of the M3U file and strip its filename to get the
            // parent directory document ID. Track entries that are bare filenames or relative
            // paths will be resolved against this parent directory first.
            // E.g. "primary:Music/Playlists/mix.m3u" → parent is "primary:Music/Playlists"
            val m3uDocId = docIdOf(uriKey)
            val m3uParentDocId = m3uDocId?.substringBeforeLast('/', missingDelimiterValue = "")
            // Computed once per playlist instead of once per entry — every entry probes
            // the same parent, and normalization is not free on large playlists.
            val m3uParentKey = m3uParentDocId?.matchKey()
            Log.d(TAG, "Processing '$name' (parent doc: '$m3uParentDocId')")

            val playlistId: Long = if (existing == null) {
                playlistDao.insertPlaylist(
                        Playlist(
                                name = playlistName,
                                isM3UPlaylist = true,
                                m3uFilePath = uriKey,
                                dateCreated = System.currentTimeMillis(),
                                dateModified = lastModified
                        )
                ).also { Log.d(TAG, "Created playlist '$playlistName' id=$it") }
            } else {
                playlistDao.removeAllSongsFromPlaylist(existing.id)
                playlistDao.updatePlaylist(existing.copy(
                        name = playlistName,
                        dateModified = lastModified
                ))
                Log.d(TAG, "Refreshing playlist '$playlistName' id=${existing.id}")
                existing.id
            }

            val crossRefs = mutableListOf<PlaylistSongCrossRef>()

            for ((index, entry) in parsed.entries.withIndex()) {
                // Normalize Windows-style backslashes — common when M3U files are made on a PC.
                val entryPath = entry.path.replace('\\', '/')
                val entryFilename = entryPath.substringAfterLast('/').matchKey()

                val resolved = resolveEntry(
                        entryFilename = entryFilename,
                        entryPath = entryPath,
                        parentKey = m3uParentKey,
                        audioByDirAndName = audioByDirAndName,
                        audioByFilename = audioByFilename
                )

                val hash = if (resolved != null) {
                    Log.d(TAG, "  ✓ '${entry.path}' → '${docIdOf(resolved.uri)}'")
                    resolved.hash
                } else {
                    Log.w(TAG, "  ✗ No match for '${entry.path}' — skipping.")
                    continue
                }

                crossRefs.add(PlaylistSongCrossRef(playlistId, hash, index))
            }

            if (crossRefs.isEmpty()) {
                Log.d(TAG, "Skipping empty playlist '$playlistName' (no songs found)")
                // If it was already inserted/updated, we should probably remove it
                if (existing != null) {
                    playlistDao.deletePlaylist(existing)
                } else {
                    // For new playlist that was just inserted
                    playlistDao.deletePlaylist(Playlist(
                        id = playlistId,
                        name = playlistName,
                        isM3UPlaylist = true,
                        m3uFilePath = uriKey,
                        dateCreated = System.currentTimeMillis(),
                        dateModified = lastModified
                    ))
                }
            } else {
                playlistDao.addSongsToPlaylist(crossRefs)
                Log.d(TAG, "Linked ${crossRefs.size} track(s) to '$playlistName'")
            }
        }

        // Remove playlist rows whose M3U source file no longer exists anywhere on storage.
        stalePlaylists.forEach {
            Log.d(TAG, "Removing stale playlist '${it.name}' (gone: ${it.m3uFilePath})")
            playlistDao.deletePlaylist(it)
        }

        Log.d(TAG, "M3U processing done in ${(System.currentTimeMillis() - startTime) / 1000}s — " +
                "${filesToProcess.size} file(s) processed, ${stalePlaylists.size} stale playlist(s) removed.")
    }

    /**
     * Tries to match an M3U entry to an [Audio] row in the database using SAF document IDs.
     *
     * The lookup runs through three strategies in order of reliability:
     *
     * 1. **Same-directory match** — the filename is looked up in the exact SAF parent folder
     *    that contains the M3U file. This covers the vast majority of real playlists where
     *    every track sits right next to the playlist file.
     *
     * 2. **Relative sub-path match** — if the entry looks like "SubFolder/song.mp3", the
     *    sub-folder is appended to the M3U's parent doc ID and we check that folder.
     *
     * 3. **Filename-anywhere match** — the filename is looked up across the entire library
     *    regardless of which folder the file lives in. This is the widest net and catches
     *    absolute paths from other devices or tracks that moved folders.
     *
     * When a normalized key has more than one row, [pickAudio] prefers the file whose
     * original spelling matches the entry, so folding NFC never picks the wrong file
     * out of a library that contains both spellings.
     *
     * @param entryFilename   NFC-normalized, lowercased filename from the M3U entry path.
     * @param entryPath       Full normalized path from the M3U entry (for sub-path detection).
     * @param parentKey       NFC-normalized SAF document ID of the folder holding the M3U file.
     * @param audioByDirAndName normalized parent → (normalized filename → candidates) lookup.
     * @param audioByFilename   normalized filename → candidates lookup (any folder).
     * @return The matched [Audio], or null if nothing was found.
     */
    private fun resolveEntry(
            entryFilename: String,
            entryPath: String,
            parentKey: String?,
            audioByDirAndName: Map<String, Map<String, List<IndexedAudio>>>,
            audioByFilename: Map<String, List<IndexedAudio>>
    ): Audio? {
        if (entryFilename.isEmpty()) return null

        val rawEntryFilename = entryPath.substringAfterLast('/').lowercase()

        // Strategy 1 — same directory as the M3U file itself.
        if (parentKey != null) {
            pickAudio(audioByDirAndName[parentKey]?.get(entryFilename), rawEntryFilename)
                ?.let { return it }
        }

        // Strategy 2 — relative path with a sub-folder segment, e.g. "Rock/song.mp3".
        // The parent is already normalized, so only the sub-folder needs folding.
        if (parentKey != null && !entryPath.startsWith('/') && entryPath.contains('/')) {
            val relativeDir = entryPath.substringBeforeLast('/')
            val resolvedParent = "$parentKey/${relativeDir.matchKey()}"
            pickAudio(audioByDirAndName[resolvedParent]?.get(entryFilename), rawEntryFilename)
                ?.let { return it }
        }

        // Strategy 3 — filename match anywhere in the library, ignoring directory.
        return pickAudio(audioByFilename[entryFilename], rawEntryFilename)
    }

    /**
     * Resolves a normalized-key bucket, preferring the row whose original spelling
     * matches the entry. A single candidate is taken as-is; the first indexed row is
     * the fallback when several rows are equivalent and none matches exactly.
     */
    private fun pickAudio(candidates: List<IndexedAudio>?, rawEntryFilename: String): Audio? {
        if (candidates.isNullOrEmpty()) return null
        if (candidates.size == 1) return candidates.first().audio
        return candidates.firstOrNull { it.rawFilename == rawEntryFilename }?.audio
            ?: candidates.first().audio
    }

    /**
     * Safely extracts the SAF document ID from a content URI string, returning null
     * for anything that is not a proper SAF document URI so the caller never crashes.
     *
     * @param uri The URI string stored in [Audio.uri] or used as a playlist file key.
     * @return The document ID (e.g. "primary:Music/song.mp3"), or null.
     */
    private fun docIdOf(uri: String?): String? {
        if (uri.isNullOrBlank()) return null
        return runCatching { DocumentsContract.getDocumentId(uri.toUri()) }.getOrNull()
    }
}
