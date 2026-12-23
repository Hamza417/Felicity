package app.simple.felicity.repository.repositories

import android.content.Context
import android.util.Log
import androidx.room.withTransaction
import app.simple.felicity.preferences.LibraryPreferences
import app.simple.felicity.repository.database.instances.AudioDatabase
import app.simple.felicity.repository.models.Audio
import app.simple.felicity.repository.models.AudioStat
import app.simple.felicity.repository.models.AudioWithStat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Repository for managing per-song playback statistics.
 *
 * <p>All stat mutations are safe to call from any coroutine dispatcher since the underlying
 * Room calls use suspend functions or blocking DAO operations on IO threads. Stats are stored
 * in the {@code song_stats} table inside {@code AudioDatabase} so the foreign-key relationship
 * with the {@code audio} table is enforced at the database level.</p>
 *
 * @author Hamza417
 */
@Singleton
class SongStatRepository @Inject constructor(
        @param:ApplicationContext private val context: Context
) {

    private val TAG = "SongStatRepository"

    private val database: AudioDatabase by lazy {
        AudioDatabase.getInstance(context)
    }

    /**
     * Returns the stat row for the song with the given hash, or null if none exists yet.
     *
     * @param audioHash The XXHash64 fingerprint of the audio file.
     */
    suspend fun getStatByHash(audioHash: Long): AudioStat? {
        return database.songStatDao().getStatByHash(audioHash)
    }

    /**
     * Wipes all stored stats (play count, skip count, last played) for the given song.
     * Think of it as giving the song a clean slate — like it was never played before.
     *
     * @param audioHash The XXHash64 fingerprint of the audio file.
     */
    suspend fun clearStats(audioHash: Long) {
        database.songStatDao().deleteStatByHash(audioHash)
        database.songStatDao().deletePlayHistoryByHash(audioHash)
    }

    /**
     * Adds the given [duration] to the total play duration of the song identified by [audioHash].
     *
     * @param audioHash The XXHash64 fingerprint of the audio file.
     * @param duration The duration to add in milliseconds.
     */
    suspend fun addPlayDuration(audioHash: Long, duration: Long) {
        if (LibraryPreferences.isActivityPaused()) {
            Log.d(TAG, "Skipping play duration update for hash $audioHash because activity is paused")
            return
        }
        val dao = database.songStatDao()
        val existing = dao.getStatByHash(audioHash)
        if (existing != null && duration > 0) {
            dao.updateStat(existing.copy(totalPlayDuration = existing.totalPlayDuration + duration))
        }
    }

    /**
     * Records a play event for the song identified by [audioHash].
     *
     * <p>If no stat row exists for this hash a new one is inserted with a play count of 1.
     * Otherwise, the existing row's play count is incremented by 1 and its last-played
     * timestamp is updated to the current wall-clock time.</p>
     *
     * @param audioHash The XXHash64 fingerprint of the audio file (matches {@code audio.hash}).
     */
    suspend fun recordPlay(audioHash: Long) {
        if (LibraryPreferences.isActivityPaused()) {
            Log.d(TAG, "Skipping play stat update for hash $audioHash because activity is paused")
            return
        }

        val now = System.currentTimeMillis()
        database.withTransaction {
            val dao = database.songStatDao()
            val existing = dao.getStatByHash(audioHash)
            if (existing == null) {
                dao.insertStat(
                        AudioStat(
                                audioHash = audioHash,
                                playCount = 1,
                                lastPlayed = now,
                                firstPlayed = now
                        )
                )
            } else {
                dao.updateStat(
                        existing.copy(
                                playCount = existing.playCount + 1,
                                lastPlayed = now,
                                firstPlayed = if (existing.firstPlayed == 0L) now else existing.firstPlayed
                        )
                )
            }
            dao.insertPlayHistory(
                app.simple.felicity.repository.models.PlayHistory(
                    audioHash = audioHash,
                    timestamp = now,
                    durationMs = 0,
                    completed = false
                )
            )
        }
    }

    /**
     * Records a skip event for the song identified by [audioHash].
     *
     * <p>A skip is counted whenever the user navigates <em>forward</em> away from a song before
     * it has played past the early-skip threshold (typically 30% of its duration). If no stat
     * row exists, a new one is inserted with a skip count of 1.</p>
     *
     * @param audioHash The XXHash64 fingerprint of the audio file.
     */
    suspend fun recordSkip(audioHash: Long) {
        if (LibraryPreferences.isActivityPaused()) {
            Log.d(TAG, "Skipping skip stat update for hash $audioHash because activity is paused")
            return
        }

        val dao = database.songStatDao()
        val existing = dao.getStatByHash(audioHash)
        val now = System.currentTimeMillis()
        if (existing == null) {
            dao.insertStat(AudioStat(audioHash = audioHash, skipCount = 1, lastSkipped = now))
        } else {
            dao.updateStat(existing.copy(skipCount = existing.skipCount + 1, lastSkipped = now))
        }
    }

    /**
     * Records a replay event for the song identified by [audioHash].
     *
     * <p>A replay happens when the user navigates <em>backward</em> to a song they had already
     * moved past — basically their way of saying "wait, that one was good, go back!" If no stat
     * row exists yet, a new one is created with a replay count of 1.</p>
     *
     * @param audioHash The XXHash64 fingerprint of the audio file.
     */
    suspend fun recordReplay(audioHash: Long) {
        if (LibraryPreferences.isActivityPaused()) {
            Log.d(TAG, "Skipping replay stat update for hash $audioHash because activity is paused")
            return
        }

        val dao = database.songStatDao()
        val existing = dao.getStatByHash(audioHash)
        if (existing == null) {
            dao.insertStat(AudioStat(audioHash = audioHash, replayCount = 1))
        } else {
            dao.updateStat(existing.copy(replayCount = existing.replayCount + 1))
        }
    }

    /**
     * Records a completion event for the song identified by [audioHash].
     *
     * @param audioHash The XXHash64 fingerprint of the audio file.
     */
    suspend fun recordComplete(audioHash: Long) {
        if (LibraryPreferences.isActivityPaused()) {
            Log.d(TAG, "Skipping complete stat update for hash $audioHash because activity is paused")
            return
        }

        val dao = database.songStatDao()
        val existing = dao.getStatByHash(audioHash)
        if (existing == null) {
            dao.insertStat(AudioStat(audioHash = audioHash, completeCount = 1))
        } else {
            dao.updateStat(existing.copy(completeCount = existing.completeCount + 1))
        }
    }

    suspend fun insertPlayHistory(audioHash: Long, timestamp: Long, durationMs: Long, completed: Boolean) {
        if (LibraryPreferences.isActivityPaused()) {
            return
        }
        database.songStatDao().insertPlayHistory(
            app.simple.felicity.repository.models.PlayHistory(
                audioHash = audioHash,
                timestamp = timestamp,
                durationMs = durationMs,
                completed = completed
            )
        )
    }

    suspend fun updatePlayHistory(audioHash: Long, timestamp: Long, durationMs: Long, completed: Boolean) {
        if (LibraryPreferences.isActivityPaused()) {
            return
        }
        database.songStatDao().updatePlayHistory(audioHash, timestamp, durationMs, completed)
    }

    suspend fun getPlayHistoryByHash(audioHash: Long) = database.songStatDao().getPlayHistoryByHash(audioHash)
    suspend fun getPlayHistoryBetween(startMs: Long, endMs: Long) = database.songStatDao().getPlayHistoryBetween(startMs, endMs)

    suspend fun getPlayDates(audioHash: Long) = database.songStatDao().getPlayDates(audioHash)

    /**
     * Returns a reactive [Flow] of available songs ordered by their last-played timestamp,
     * most recently played first. Only songs present in the audio table are included.
     *
     * @return Flow emitting up to 50 [Audio] objects re-emitted whenever stats change.
     */
    fun getRecentlyPlayed(): Flow<List<Audio>> {
        return database.songStatDao().getRecentlyPlayedAudio()
    }

    /**
     * Returns a reactive [Flow] of available songs with stat data ordered by last-played
     * timestamp, most recently played first.
     *
     * @return Flow emitting up to 50 [AudioWithStat] objects re-emitted whenever stats change.
     */
    fun getRecentlyPlayedWithStat(): Flow<List<AudioWithStat>> {
        return database.songStatDao().getRecentlyPlayedWithStat()
    }

    /**
     * Returns a reactive [Flow] of available songs ordered by total play count, highest first.
     * Only songs present in the audio table are included.
     *
     * @return Flow emitting up to 50 [Audio] objects re-emitted whenever stats change.
     */
    fun getMostPlayed(): Flow<List<Audio>> {
        return database.songStatDao().getMostPlayedAudio()
    }

    /**
     * Returns a reactive [Flow] of available songs that have never been played.
     *
     * @return Flow emitting every unplayed [Audio], re-emitted whenever stats or the library change.
     */
    fun getNeverPlayed(): Flow<List<Audio>> {
        return database.songStatDao().getNeverPlayedAudio()
    }

    /**
     * Returns a reactive [Flow] of available songs with stat data ordered by total play count,
     * highest first.
     *
     * @return Flow emitting up to 50 [AudioWithStat] objects re-emitted whenever stats change.
     */
    fun getMostPlayedWithStat(): Flow<List<AudioWithStat>> {
        return database.songStatDao().getMostPlayedWithStat()
    }

    /**
     * Returns a reactive [Flow] of available songs with stat data ordered by skip count,
     * highest first. Songs that have never been skipped are excluded.
     *
     * @return Flow emitting up to 50 [AudioWithStat] objects re-emitted whenever stats change.
     */
    fun getMostSkippedWithStat(): Flow<List<AudioWithStat>> {
        return database.songStatDao().getMostSkippedWithStat()
    }

    /**
     * Returns a reactive flow of the entire available library paired with each song's playback stats.
     */
    fun getAllAudioWithStat(): Flow<List<AudioWithStat>> {
        return database.songStatDao().getAllAudioWithStat()
    }

    suspend fun wipeStats() {
        database.songStatDao().deleteAllStatsInternal()
        database.songStatDao().deleteAllPlayHistoryInternal()
    }
}

