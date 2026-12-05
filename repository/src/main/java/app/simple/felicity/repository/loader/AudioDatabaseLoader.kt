package app.simple.felicity.repository.loader

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.annotation.WorkerThread
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import app.simple.felicity.repository.database.dao.AudioDao
import app.simple.felicity.repository.database.instances.AudioDatabase
import app.simple.felicity.repository.loader.MediaStorePaths.buildMediaStorePathMap
import app.simple.felicity.repository.loader.MediaStorePaths.buildMediaStorePathsByFileName
import app.simple.felicity.repository.loader.MediaStorePaths.resolvePathByName
import app.simple.felicity.repository.metadata.MetaDataHelper.extractMetadata
import app.simple.felicity.repository.models.Audio
import app.simple.felicity.repository.notifications.LoaderNotification
import app.simple.felicity.repository.scanners.AudioScanner
import app.simple.felicity.repository.scanners.SAFFile
import app.simple.felicity.shared.utils.ProcessUtils.checkNotMainThread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.max

/**
 * Drives the full audio library scanning pipeline — finding audio files on
 * device storage, extracting their metadata, and keeping the local Room
 * database in sync with what is actually on disk.
 *
 * All notification concerns live in [app.simple.felicity.repository.notifications.LoaderNotification] so this class can
 * stay focused on the actual scanning work without getting distracted.
 *
 * @author Hamza417
 */
@Singleton
@WorkerThread
class AudioDatabaseLoader @Inject constructor(private val context: Context) {

    companion object {
        private const val TAG = "AudioDatabaseLoader"
        private const val MIN_SEMAPHORE_PERMITS = 4

        /** How many audio items we accumulate before flushing them to the database in one go. */
        private const val BATCH_SIZE = 50

        /**
         * A lightweight snapshot of a file's identity in the database index.
         * We use size and last-modified time as a quick "has this file changed?" check —
         * no need to re-read the full metadata if these two numbers still match.
         */
        data class IndexedFile(
                val lastModified: Long,
                val size: Long,
                val id: Long = 0L,
                val isFavorite: Boolean = false,
                val alwaysSkip: Boolean = false
        )
    }

    /**
     * Carries a parsed audio object from a producer coroutine to the single
     * database-writer consumer. Using a sealed class makes the insert/update
     * distinction explicit without needing a separate boolean flag.
     */
    private sealed class PendingWrite {
        abstract val audio: Audio
        abstract val path: String
        abstract val indexedFile: IndexedFile

        data class Insert(
                override val audio: Audio,
                override val path: String,
                override val indexedFile: IndexedFile
        ) : PendingWrite()

        data class Update(
                override val audio: Audio,
                override val path: String,
                override val indexedFile: IndexedFile
        ) : PendingWrite()
    }

    /** Per-instance index of paths we have already seen in the database. */
    private val indexedMap: ConcurrentHashMap<String, IndexedFile> = ConcurrentHashMap()

    /**
     * Each scan gets its own scope. When a scan is canceled, we swap in a fresh
     * scope so the next scan can start clean without inheriting a dead Job.
     */
    private var scanScope: CoroutineScope = newScanScope()

    /**
     * Guards against two scans running at the same time. We use an AtomicBoolean
     * instead of a coroutine Mutex because a Mutex can only be unlocked by the
     * coroutine that locked it — trying to unlock from a different coroutine
     * (e.g. during a forced cancel) throws silently and leaves the lock stuck
     * forever, which is exactly the bug that caused the first-launch scan to stop.
     * An AtomicBoolean has no such restriction and can be reset from anywhere.
     */
    private val isScanRunning = AtomicBoolean(false)

    /** Limits how many files we process in parallel so we don't overwhelm the CPU. */
    private val semaphore = Semaphore(max(MIN_SEMAPHORE_PERMITS, Runtime.getRuntime().availableProcessors()))

    /** Handles all the "Scanning Library" notification UI so we don't have to. */
    private val notification = LoaderNotification(context)

    private val audioDatabase: AudioDatabase by lazy {
        AudioDatabase.getInstance(context)
    }

    private fun newScanScope() = CoroutineScope(Dispatchers.IO + SupervisorJob())

    /**
     * Returns the set of SAF tree URIs the user has actively granted access to,
     * reading directly from the system's persisted permission list rather than
     * a separate preferences store — this way the list always reflects reality.
     */
    private fun getGrantedTreeUriStrings(): Set<String> {
        return context.contentResolver.persistedUriPermissions
            .filter { it.isReadPermission }
            .map { it.uri.toString() }
            .toSet()
    }

    suspend fun processAudioFiles() {
        checkNotMainThread()

        if (!isScanRunning.compareAndSet(false, true)) {
            Log.w(TAG, "Scan already in progress, skipping...")
            return
        }

        if (!scanScope.coroutineContext[Job]!!.isActive) {
            Log.d(TAG, "Recreating dead scanScope before new scan")
            scanScope = newScanScope()
        }

        /**
         * We snapshot the scope we were given at the moment this scan started.
         * If cancelCurrentScan() swaps in a new scanScope mid-flight, all the
         * ensureActive() checks below still reference THIS scope — so the
         * cancellation actually reaches us instead of silently bouncing off
         * a fresh, always-active replacement.
         */
        val myScope = scanScope

        var notificationGeneration = -1

        try {
            val startTime = System.currentTimeMillis()
            Log.d(TAG, "Starting audio file processing...")

            notificationGeneration = notification.begin(context)

            val dao = audioDatabase.audioDao()

            val treeUriStrings = getGrantedTreeUriStrings()
            if (treeUriStrings.isEmpty()) {
                Log.w(TAG, "No SAF tree URIs granted. Nothing to scan — ask the user to pick a folder first.")
                return
            }

            // Phase 1 — collect every audio file from all SAF tree URIs.
            notification.setPhase(notificationGeneration, LoaderNotification.Phase.DISCOVERING)
            val allSAFFiles = mutableListOf<SAFFile>()
            val scanner = AudioScanner()
            var foundCount = 0
            for (uriStr in treeUriStrings) {
                myScope.coroutineContext.ensureActive()
                val treeUri = uriStr.toUri()
                val collectStart = System.currentTimeMillis()
                val files = scanner.getAudioFiles(context, treeUri) {
                    notification.updateFound(notificationGeneration, ++foundCount)
                }
                Log.d(TAG, "Found ${files.size} audio files in $uriStr (collected in ${System.currentTimeMillis() - collectStart}ms)")
                allSAFFiles.addAll(files)
            }

            Log.d(TAG, "Reconciling database with current SAF grants...")
            notification.setPhase(notificationGeneration, LoaderNotification.Phase.CLEANING)
            val discoveredUris = allSAFFiles.map { it.uri.toString() }.toSet()

            val allAudio = dao?.getAllAudioListAll() ?: emptyList()

            reconcileDatabase(treeUriStrings, discoveredUris, allAudio)

            Log.d(TAG, "Indexing existing audio files in the database...")
            notification.setPhase(notificationGeneration, LoaderNotification.Phase.CHECKING)

            val pathToStoredId = HashMap<String, Long>()
            allAudio.forEach { audio ->
                indexedMap[audio.uri] = IndexedFile(audio.dateModified, audio.size, audio.id, audio.isFavorite, audio.isAlwaysSkip)
                pathToStoredId[audio.uri] = audio.id
            }

            Log.d(TAG, "Indexing complete. Found ${indexedMap.size} existing entries in the database.")

            val filesToProcess = allSAFFiles.filter { shouldProcess(it) }
            notification.setTotal(notificationGeneration, filesToProcess.size)
            if (filesToProcess.isNotEmpty()) {
                notification.setPhase(notificationGeneration, LoaderNotification.Phase.READING)
            }
            Log.d(TAG, "Total audio files found: ${allSAFFiles.size}, to process: ${filesToProcess.size}")

            val processedCount = AtomicInteger(0)

            val dbChannel = Channel<PendingWrite>(capacity = Channel.BUFFERED)

            val consumerJob = myScope.launch {
                try {
                    val insertBatch = mutableListOf<Audio>()
                    val updateBatch = mutableListOf<Audio>()

                    for (write in dbChannel) {
                        indexedMap[write.path] = write.indexedFile

                        when (write) {
                            is PendingWrite.Insert -> {
                                insertBatch.add(write.audio)
                                if (insertBatch.size >= BATCH_SIZE) {
                                    val batch = insertBatch.toList()
                                    insertBatch.clear()
                                    Log.d(TAG, "Inserting batch of ${batch.size} audio items")
                                    dao?.insertBatch(batch)
                                }
                            }
                            is PendingWrite.Update -> {
                                updateBatch.add(write.audio)
                                if (updateBatch.size >= BATCH_SIZE) {
                                    val batch = updateBatch.toList()
                                    updateBatch.clear()
                                    Log.d(TAG, "Updating batch of ${batch.size} audio items")
                                    dao?.update(batch)
                                }
                            }
                        }
                    }

                    if (insertBatch.isNotEmpty()) {
                        Log.d(TAG, "Inserting final batch of ${insertBatch.size} audio items")
                        dao?.insertBatch(insertBatch)
                    }
                    if (updateBatch.isNotEmpty()) {
                        Log.d(TAG, "Updating final batch of ${updateBatch.size} audio items")
                        dao?.update(updateBatch)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Consumer job failed, cancelling dbChannel to prevent producer deadlocks", e)
                    dbChannel.cancel(CancellationException("Consumer job died", e))
                    throw e
                }
            }

            // Phase 2 — process each SAFFile in parallel coroutines.
            val pendingJobs = mutableListOf<Job>()

            filesToProcess.forEach { safFile ->
                myScope.coroutineContext.ensureActive()

                val uriKey = safFile.uri.toString()

                run {
                    val producerJob = myScope.launch {
                        semaphore.acquire()
                        try {
                            ensureActive()

                            Log.d(TAG, "Processing: $uriKey")
                            val audio = safFile.extractMetadata(context)

                            ensureActive()

                            if (audio == null) {
                                Log.w(TAG, "Failed to extract metadata for: ${safFile.name}")
                                return@launch
                            }

                            val storedId = pathToStoredId[uriKey]
                            val stored = indexedMap[uriKey]
                            val newIndexEntry = IndexedFile(audio.dateModified, audio.size)

                            val write = if (storedId != null && storedId != 0L) {
                                audio.id = storedId
                                audio.isFavorite = stored?.isFavorite ?: false
                                audio.isAlwaysSkip = stored?.alwaysSkip ?: false
                                Log.d(TAG, "Updating existing entry (id=$storedId) for: ${safFile.name}")
                                PendingWrite.Update(audio, uriKey, newIndexEntry)
                            } else {
                                PendingWrite.Insert(audio, uriKey, newIndexEntry)
                            }

                            dbChannel.send(write)
                        } catch (e: CancellationException) {
                            Log.d(TAG, "Processing canceled for: ${safFile.name}")
                            throw e
                        } catch (e: Exception) {
                            Log.e(TAG, "Error processing $uriKey", e)
                        } finally {
                            semaphore.release()
                            notification.updateProgress(notificationGeneration, processedCount.incrementAndGet())
                        }
                    }

                    pendingJobs.add(producerJob)
                }
            }

            pendingJobs.joinAll()

            if (pendingJobs.isNotEmpty()) {
                notification.updateProgress(notificationGeneration, filesToProcess.size, force = true)
                notification.setPhase(notificationGeneration, LoaderNotification.Phase.SAVING)
            }
            dbChannel.close()
            consumerJob.join()

            // Post-processing: fill in real filesystem paths for any audio rows that are missing one.
            // We query each content URI directly for the DATA column — same way MediaStoreCover
            // fetches album IDs — and batch-update the rows in one final write.
            Log.d(TAG, "Resolving filesystem paths from MediaStore...")
            notification.setPhase(notificationGeneration, LoaderNotification.Phase.FINISHING)
            resolveAndUpdatePaths(dao)

            Log.d(TAG, "Audio file processing complete in ${(System.currentTimeMillis() - startTime) / 1000} seconds.")
        } catch (e: CancellationException) {
            Log.d(TAG, "Audio file processing canceled")
            // Only bubble the cancellation up if the *caller's* coroutine was canceled.
            // If our internal myScope was torn down by cancelCurrentScan() while the caller
            // is still alive (e.g. starting a new scan), swallowing the exception here lets
            // the caller continue normally instead of dying with us.
            if (!currentCoroutineContext().isActive) throw e
        } catch (e: Exception) {
            Log.e(TAG, "Error during audio file processing", e)
        } finally {
            // Generation-aware dismissal: if a newer scan already bumped the
            // generation, dismiss() quietly does nothing and returns false, so the
            // newer scan's notification stays untouched. Force-dismissing here was
            // exactly what made the notification flicker whenever a refresh
            // overlapped a running scan.
            //
            // Crucially, `owned` also gates the isScanRunning reset below. A scan
            // that was superseded (canceled) by a newer one must NEVER flip
            // isScanRunning back to false — doing so unconditionally let a stale,
            // already-canceled coroutine's cleanup race with the genuinely active
            // scan, letting a stray third scan sneak in, bump the notification
            // generation again, and then itself get canceled with nothing left to
            // ever call dismiss() on the now-current generation. That left the
            // "Scanning Library" notification stuck forever — most noticeable on
            // fast scans (e.g. no new songs found) where this race window is most
            // likely to be hit.
            val owned = if (notificationGeneration != -1) {
                notification.dismiss(notificationGeneration)
            } else {
                // begin() itself failed (e.g. POST_NOTIFICATIONS was revoked) —
                // make sure nothing stale is left showing.
                notification.dismissForce()
                true
            }
            if (owned) {
                isScanRunning.set(false)
            }
        }
    }

    /**
     * Removes entries from the database that no longer exist on disk or have been excluded
     * by the current filter preferences. Works with SAF content URIs stored as paths.
     *
     * For each audio row in the database:
     * - If its path is a content URI, we check whether the document still exists.
     * - If the SAF tree that granted us access has been revoked entirely, we remove
     *   everything that lived inside that tree so the library doesn't ghost.
     */
    private suspend fun reconcileDatabase(grantedTreeUriStrings: Set<String>, discoveredUris: Set<String>, allAudio: List<Audio>) {
        val dao = audioDatabase.audioDao() ?: return

        dao.deleteStalePathDuplicates()
        Log.d(TAG, "Stale path-duplicate purge complete.")

        val toDelete = mutableListOf<Audio>()
        val toUpdate = mutableListOf<Audio>()

        allAudio.forEach { audio ->
            val path = audio.uri

            if (path.startsWith("content://")) {
                // FAST PATH: If the URI was discovered in the bulk SAF scan, it definitely exists.
                // This bypasses the extremely slow DocumentFile.exists() IPC call for 99.9% of the library.
                if (discoveredUris.contains(path)) {
                    if (!audio.isAvailable) {
                        Log.d(TAG, "Restoring available SAF file: $path")
                        audio.isAvailable = true
                        toUpdate.add(audio)
                    }
                    return@forEach
                }

                // SLOW PATH / REMOVAL PATH: The file was not found in the current SAF trees.
                // Check if the tree that was covering this file is still in our granted list.
                // We compare the tree document IDs directly using DocumentsContract so that
                // encoding differences (e.g. %3A vs :) can never cause a false mismatch.
                val isTreeStillGranted = grantedTreeUriStrings.any { treeUriStr ->
                    try {
                        val docTreeId = DocumentsContract.getTreeDocumentId(path.toUri())
                        val grantedTreeId = DocumentsContract.getTreeDocumentId(treeUriStr.toUri())
                        docTreeId == grantedTreeId
                    } catch (_: Exception) {
                        false
                    }
                }

                when {
                    !isTreeStillGranted -> {
                        Log.d(TAG, "SAF tree revoked, removing: $path")
                        toDelete.add(audio)
                        indexedMap.remove(path)
                    }
                    else -> {
                        // The tree is still granted, but the file wasn't discovered.
                        // We do one final fallback exists() check just to be safe (e.g. for files that were renamed/hidden).
                        val docFile = DocumentFile.fromSingleUri(context, path.toUri())
                        if (docFile == null || !docFile.exists()) {
                            if (audio.isAvailable) {
                                Log.d(TAG, "SAF document gone, deleting: $path")
                                toDelete.add(audio)
                                indexedMap.remove(path)
                            }
                        }
                    }
                }
            }
        }

        if (toDelete.isNotEmpty()) dao.delete(toDelete)
        if (toUpdate.isNotEmpty()) dao.update(toUpdate)

        Log.d(TAG, "Reconcile complete: Deleted ${toDelete.size}, Updated status for ${toUpdate.size}")
    }

    /**
     * Goes through every audio row that has no filesystem path yet and fills it in from
     * a single bulk MediaStore query.
     *
     * Rows are matched on the file name they were scanned from, not on their tags:
     * two files can carry identical (title, artist, album) — a chart folder and the
     * same songs in another folder, for example — and a tag based lookup then gives
     * both of them the same path, so both rows end up displaying one file's name.
     * Rows that were scanned from a file on disk already carry the real path in
     * [Audio.getUri] and only need the column filled in.
     */
    private suspend fun resolveAndUpdatePaths(dao: AudioDao?) {
        if (dao == null) return

        val allAudio = dao.getAllAudioListAll()

        // FAST PATH: Check if any tracks actually need path resolution first.
        // If everything has a path, we can skip querying the MediaStore entirely!
        val needsResolution = allAudio.filter { it.needsPathResolution() }
        if (needsResolution.isEmpty()) {
            Log.d(TAG, "All paths already resolved, nothing to update")
            return
        }

        // SLOW PATH: We have tracks missing real paths. Query the entire MediaStore.
        // One MediaStore query covers the whole library — no per-file ContentResolver calls.
        val pathsByFileName = context.buildMediaStorePathsByFileName()
        if (pathsByFileName.isEmpty()) {
            Log.w(TAG, "MediaStore file name map is empty — READ_MEDIA_AUDIO may not be granted yet.")
            return
        }

        // Only needed for the rare row that was scanned without a usable file name,
        // so it is built lazily.
        var pathMap: Map<Triple<String, String, String>, String>? = null

        val toUpdate = mutableListOf<Audio>()

        needsResolution.forEach { audio ->
            val resolved = if (audio.isScannedFromFileSystem()) {
                audio.uri
            } else {
                // Prefer the descriptor captured while scanning: it carries the folder,
                // which is what tells two identically named files apart. The stored name
                // can already be wrong on rows indexed by the old tag based lookup.
                resolvePathByName(audio.scannedNameDescriptor(), pathsByFileName)
                        ?: resolvePathByName(audio.name, pathsByFileName)
                        ?: run {
                            if (pathMap == null) {
                                pathMap = context.buildMediaStorePathMap()
                            }
                            audio.resolvePathFromTags(pathMap!!)
                        }
            }

            if (resolved != null && (audio.path != resolved || audio.name != resolved.substringAfterLast('/'))) {
                audio.path = resolved
                audio.name = resolved.substringAfterLast('/')
                toUpdate.add(audio)
            }
        }

        if (toUpdate.isNotEmpty()) {
            Log.d(TAG, "Resolved paths for ${toUpdate.size} audio entries")
            dao.update(toUpdate)
        }
    }

    /**
     * True when this row was scanned from a real file on disk, in which case
     * [Audio.getUri] already holds the absolute path and no MediaStore lookup is needed.
     */
    private fun Audio.isScannedFromFileSystem(): Boolean {
        val scannedUri = uri ?: return false
        return !scannedUri.startsWith("content://")
    }

    /**
     * The name the file was scanned under: the SAF document descriptor for content
     * URIs (e.g. `primary:Music/Album/02 - Song.flac`), otherwise the file's own name.
     * Falls back to the stored name when the row has no URI at all.
     */
    private fun Audio.scannedNameDescriptor(): String? {
        val scannedUri = uri ?: return name
        if (!scannedUri.startsWith("content://")) {
            return scannedUri.substringAfterLast('/')
        }
        val decoded = Uri.decode(scannedUri)
        return if (decoded.contains("/document/")) {
            decoded.substringAfterLast("/document/")
        } else {
            decoded.substringAfterLast('/')
        }
    }

    /**
     * True when this row has no resolved path yet, or when the file name it stores
     * disagrees with the file it was scanned from — the signature of rows indexed by
     * the old tag based lookup, which have to be repaired once.
     */
    private fun Audio.needsPathResolution(): Boolean {
        if (path == null) return true
        val scannedFileName = uri?.let { Uri.decode(it).substringAfterLast('/') } ?: return false
        val storedFileName = name?.substringAfterLast('/') ?: return false
        return !scannedFileName.equals(storedFileName, ignoreCase = true)
    }

    /**
     * Resolves a path through (title, artist, album). Only used for rows that carry no
     * usable file name, and only trusted when the resolved file name matches the stored
     * one, because the tag key is shared by every file that has the same tags.
     */
    private fun Audio.resolvePathFromTags(pathMap: Map<Triple<String, String, String>, String>): String? {
        // Lower-case all three tags to match the case-insensitive map keys.
        val key = Triple(
                title?.lowercase() ?: "",
                artist?.lowercase() ?: "",
                album?.lowercase() ?: ""
        )
        val resolved = pathMap[key] ?: return null
        val storedFileName = name?.substringAfterLast('/') ?: return null
        if (!resolved.substringAfterLast('/').equals(storedFileName, ignoreCase = true)) {
            return null
        }
        return resolved
    }

    /**
     * Returns true when a [SAFFile] needs fresh metadata extraction — either because
     * it's brand new to the library, or because its size or last-modified timestamp
     * changed since we last indexed it. Because [SAFFile] already carries size and
     * lastModified from the bulk scan query, this check costs zero extra IPC calls.
     */
    private fun shouldProcess(safFile: SAFFile): Boolean {
        val key = safFile.uri.toString()
        val existing = indexedMap[key] ?: run {
            Log.d(TAG, "New SAF file (not in index): ${safFile.name}")
            return true
        }

        if (existing.size != safFile.size) {
            Log.d(TAG, "Size changed for ${safFile.name}: DB=${existing.size}, File=${safFile.size}")
            return true
        }

        if (existing.lastModified != safFile.lastModified) {
            Log.d(TAG, "Modified time changed for ${safFile.name}: DB=${existing.lastModified}, File=${safFile.lastModified}")
            return true
        }

        return false
    }

    /**
     * Wipes every row in the audio table and then runs a complete scan from scratch,
     * but without losing anything the user actually cares about. Before the table is
     * cleared we snapshot every URI and content hash that had a favorite or always-skip
     * flag set. Once the fresh scan finishes we walk the new rows and restore those flags
     * to any track whose URI or hash matches the snapshot.
     */
    suspend fun wipeAndScan() {
        checkNotMainThread()

        if (!isScanRunning.compareAndSet(false, true)) {
            Log.w(TAG, "Scan already in progress, skipping wipeAndScan...")
            return
        }

        isScanRunning.set(false) // Release the lock so processAudioFiles can re-acquire it cleanly

        val dao = audioDatabase.audioDao()

        // Snapshot user-set flags before we blow the table away. We keep two lookup tables:
        // one keyed by URI (same file at same location — exact match) and one keyed by the
        // XXHash64 content fingerprint (same audio content, even if the file was renamed).
        data class UserFlags(val isFavorite: Boolean, val alwaysSkip: Boolean)

        val flagsByUri = HashMap<String, UserFlags>()
        val flagsByHash = HashMap<Long, UserFlags>()

        dao?.getAllAudioListAll()?.forEach { audio ->
            if (audio.isFavorite || audio.isAlwaysSkip) {
                val flags = UserFlags(audio.isFavorite, audio.isAlwaysSkip)
                flagsByUri[audio.uri] = flags
                if (audio.hash != 0L) flagsByHash[audio.hash] = flags
            }
        }

        Log.d(TAG, "wipeAndScan: snapshotted ${flagsByUri.size} entries with user flags")

        Log.d(TAG, "wipeAndScan: nuking audio table and clearing index")
        dao?.nukeTable()
        indexedMap.clear()

        processAudioFiles()

        // Re-attach the flags after the fresh scan has finished writing its rows.
        if (flagsByUri.isEmpty() && flagsByHash.isEmpty()) {
            Log.d(TAG, "wipeAndScan: no user flags to restore, skipping restore pass")
            return
        }

        Log.d(TAG, "wipeAndScan: restoring user flags to re-indexed entries…")
        val allNew = dao?.getAllAudioListAll() ?: return
        val toUpdate = mutableListOf<Audio>()

        allNew.forEach { audio ->
            // URI match is preferred; fall back to content hash for renamed/moved files.
            val flags = flagsByUri[audio.uri] ?: flagsByHash[audio.hash]
            if (flags != null && (flags.isFavorite || flags.alwaysSkip)) {
                audio.isFavorite = flags.isFavorite
                audio.isAlwaysSkip = flags.alwaysSkip
                toUpdate.add(audio)
            }
        }

        if (toUpdate.isNotEmpty()) {
            dao.update(toUpdate)
            Log.d(TAG, "wipeAndScan: restored flags for ${toUpdate.size} entries")
        } else {
            Log.d(TAG, "wipeAndScan: no matching entries found for flag restore")
        }
    }

    /** Returns true when a scan is currently running. */
    fun isScanInProgress(): Boolean = isScanRunning.get()

    /**
     * Cancels whatever scan is in progress and immediately kicks off a fresh one.
     * This is the safe path for "refresh on resume" — it never silently drops the request.
     */
    suspend fun cancelAndRestartScan() {
        Log.d(TAG, "cancelAndRestartScan: tearing down current scan")
        cancelCurrentScan(dismissNotification = false)
        Log.d(TAG, "cancelAndRestartScan: starting fresh scan")
        processAudioFiles()
    }

    /**
     * Cancels the currently running scan and resets all state so a new one can
     * start cleanly. Unlike [cleanup], this leaves the loader fully operational.
     *
     * @param dismissNotification Whether to clear the scan notification right away.
     *                            Pass false when a fresh scan is about to post its own
     *                            notification immediately — invalidating instead of
     *                            dismissing means the old scan can no longer cancel the
     *                            new one, and the new scan's begin() simply replaces the
     *                            old notification in place with no visible blink.
     */
    private fun cancelCurrentScan(dismissNotification: Boolean = true) {
        Log.d(TAG, "Canceling scanScope (all child coroutines will be cancelled automatically)")
        scanScope.coroutineContext[Job]?.cancel()
        scanScope = newScanScope()

        indexedMap.clear()

        isScanRunning.set(false)

        if (dismissNotification) {
            notification.dismissForce()
        } else {
            notification.invalidate()
        }
    }

    /**
     * Cancels all ongoing operations, clears the notification immediately, and
     * resets the loader. After this call the loader is still usable — a new
     * scan can be started whenever you are ready.
     */
    fun cleanup() {
        Log.d(TAG, "Cleanup called - canceling all operations")
        notification.dismissForce()
        cancelCurrentScan()
        Log.d(TAG, "Cleanup complete - all operations canceled")
    }
}