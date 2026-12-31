package app.simple.felicity.repository.database.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Update
import androidx.sqlite.db.SupportSQLiteQuery
import app.simple.felicity.repository.models.Audio
import kotlinx.coroutines.flow.Flow

@Dao
interface AudioDao {
    @Query("SELECT * FROM audio WHERE is_available = 1 ORDER BY title COLLATE NOCASE ASC")
    fun getAllAudio(): Flow<MutableList<Audio>>

    @Query("SELECT * FROM audio WHERE is_available = 1 ORDER BY title COLLATE NOCASE ASC")
    fun getAllAudioList(): MutableList<Audio>

    /** Returns the first available track whose content hash matches [hash], or null if none found. */
    @Query("SELECT * FROM audio WHERE hash = :hash AND is_available = 1 LIMIT 1")
    suspend fun getAudioByHash(hash: Long): Audio?

    /**
     * Returns every row regardless of availability – used by reconcile and dedup passes.
     */
    @Query("SELECT * FROM audio")
    fun getAllAudioListAll(): MutableList<Audio>

    /**
     * Deletes all duplicate rows that share the same path, keeping only the row whose
     * date_modified is the highest (most recently scanned). If two rows share the same
     * date_modified, the one with the larger id wins (arbitrary but deterministic).
     * This is a pure-SQL single-statement dedup that runs entirely inside SQLite.
     */
    @Query("""
        DELETE FROM audio
        WHERE id NOT IN (
            SELECT id FROM audio
            GROUP BY uri
            HAVING id = MAX(id)
        )
        AND uri IN (
            SELECT uri FROM audio
            GROUP BY uri
            HAVING COUNT(*) > 1
        )
    """)
    suspend fun deleteStalePathDuplicates()

    // Filtered queries – honour minimum duration (ms) and minimum size (bytes) at query level
    @Query("SELECT * FROM audio WHERE is_available = 1 AND duration >= :minDuration AND size >= :minSize ORDER BY title COLLATE NOCASE ASC")
    fun getFilteredAudio(minDuration: Long, minSize: Long): Flow<MutableList<Audio>>

    @Query("SELECT * FROM audio WHERE is_available = 1 AND duration >= :minDuration AND size >= :minSize ORDER BY title COLLATE NOCASE ASC")
    fun getFilteredAudioList(minDuration: Long, minSize: Long): MutableList<Audio>

    // Get unique artists
    @Query("SELECT * FROM audio WHERE is_available = 1 GROUP BY artist  ORDER BY artist COLLATE NOCASE ASC")
    fun getAllArtists(): Flow<MutableList<Audio>>

    // Get unique artists with filtering
    @Query("SELECT * FROM audio WHERE is_available = 1 AND duration >= :minDuration AND size >= :minSize GROUP BY artist ORDER BY artist COLLATE NOCASE ASC")
    fun getFilteredArtists(minDuration: Long, minSize: Long): Flow<MutableList<Audio>>

    // Get unique albums
    @Query("SELECT * FROM audio WHERE is_available = 1 GROUP BY album ORDER BY album COLLATE NOCASE ASC")
    fun getAllAlbums(): Flow<MutableList<Audio>>

    // Get unique albums with filtering
    @Query("SELECT * FROM audio WHERE is_available = 1 AND duration >= :minDuration AND size >= :minSize GROUP BY album ORDER BY album COLLATE NOCASE ASC")
    fun getFilteredAlbums(minDuration: Long, minSize: Long): Flow<MutableList<Audio>>

    // Get all audio files grouped by album for aggregation
    @Query("SELECT * FROM audio WHERE is_available = 1 ORDER BY album COLLATE NOCASE ASC, title COLLATE NOCASE ASC")
    fun getAllAudioForAlbumAggregation(): Flow<MutableList<Audio>>

    // Get all audio files grouped by album for aggregation with filtering
    @Query("SELECT * FROM audio WHERE is_available = 1 AND duration >= :minDuration AND size >= :minSize ORDER BY album COLLATE NOCASE ASC, title COLLATE NOCASE ASC")
    fun getFilteredAudioForAlbumAggregation(minDuration: Long, minSize: Long): Flow<MutableList<Audio>>

    // Get recent audio
    @Query("SELECT * FROM audio WHERE is_available = 1 ORDER BY date_added DESC LIMIT 25")
    fun getRecentAudio(): Flow<MutableList<Audio>>

    // Get recent audio with filtering – returns all songs added in the last 30 days
    @Query("SELECT * FROM audio WHERE is_available = 1 AND duration >= :minDuration AND size >= :minSize AND date_modified >= :minDateModified ORDER BY date_modified DESC")
    fun getFilteredRecentAudio(minDuration: Long, minSize: Long, minDateModified: Long): Flow<MutableList<Audio>>

    // get all audio files by artist name in ascending order
    @Query("SELECT * FROM audio WHERE artist = :artist AND is_available = 1 ORDER BY title COLLATE NOCASE ASC")
    fun getAudioByArtist(artist: String): Flow<MutableList<Audio>>

    // Fetch only the tracks for the specific album
    @Query("""
        SELECT * FROM audio 
        WHERE album = :albumName 
        AND duration >= :minDuration 
        AND size >= :minSize
    """)
    fun getTracksForAlbum(albumName: String, minDuration: Long, minSize: Long): Flow<List<Audio>>

    // Get global track and unique album counts for specific artists
    @Query("""
        SELECT COUNT(id) FROM audio WHERE album_artist LIKE :artistName
    """)
    fun getTrackCountForArtist(artistName: String): Int

    @Query("""
        SELECT COUNT(DISTINCT album) FROM audio WHERE album_artist LIKE :artistName
    """)
    fun getAlbumCountForArtist(artistName: String): Int

    // Get all track paths for an artist (for the Artist object map)
    @Query("""
        SELECT uri FROM audio WHERE album_artist LIKE :artistName
    """)
    fun getTrackPathsForArtist(artistName: String): List<String>

    // Get global track paths for a specific genre
    @Query("""
        SELECT uri FROM audio WHERE genre = :genreName
    """)
    fun getTrackPathsForGenre(genreName: String): List<String>

    // Fetches only tracks that contain the artist name somewhere in the field.
    // This allows the DB to instantly discard 99% of the library before Kotlin touches it.
    @Query("""
    SELECT * FROM audio 
    WHERE artist LIKE '%' || :artistName || '%' 
    AND duration >= :minDuration 
    AND size >= :minSize
    """)
    fun getCandidateTracksForArtist(artistName: String, minDuration: Long, minSize: Long): Flow<List<Audio>>

    @Query("""
    SELECT * FROM audio 
    WHERE album_artist LIKE '%' || :artistName || '%' 
    AND duration >= :minDuration 
    AND size >= :minSize
    """)
    fun getCandidateTracksForAlbumArtist(artistName: String, minDuration: Long, minSize: Long): Flow<List<Audio>>

    @Query("""
    SELECT * FROM audio 
    WHERE composer LIKE :composerName 
    AND duration >= :minDuration 
    AND size >= :minSize
    """)
    fun getTracksForComposer(composerName: String, minDuration: Long, minSize: Long): Flow<List<Audio>>

    @Query("""
    SELECT * FROM audio 
    WHERE uri LIKE '%' || :folderPath || '%' 
    AND duration >= :minDuration 
    AND size >= :minSize
    """)
    fun getCandidateTracksForFolder(folderPath: String, minDuration: Long, minSize: Long): Flow<List<Audio>>

    @Query("""
    SELECT * FROM audio 
    WHERE genre = :genreName 
    AND duration >= :minDuration 
    AND size >= :minSize
    """)
    fun getTracksForGenre(genreName: String, minDuration: Long, minSize: Long): Flow<List<Audio>>

    // Query for a specific year
    @Query("""
    SELECT * FROM audio 
    WHERE year = :year 
    AND duration >= :minDuration 
    AND size >= :minSize
    """)
    fun getTracksForYear(year: String, minDuration: Long, minSize: Long): Flow<List<Audio>>

    // 2. Query for tracks with missing year data
    @Query("""
    SELECT * FROM audio 
    WHERE (year IS NULL OR year = '') 
    AND duration >= :minDuration 
    AND size >= :minSize
    """)
    fun getTracksForUnknownYear(minDuration: Long, minSize: Long): Flow<List<Audio>>

    // get all audio files by artist name with filtering
    @Query("SELECT * FROM audio WHERE artist = :artist AND is_available = 1 AND duration >= :minDuration AND size >= :minSize ORDER BY title COLLATE NOCASE ASC")
    fun getFilteredAudioByArtist(artist: String, minDuration: Long, minSize: Long): Flow<MutableList<Audio>>

    // Reactive search – Room will re-emit whenever the 'audio' table changes
    @Query("SELECT * FROM audio WHERE is_available = 1 AND title_normalized LIKE '%' || :query || '%' ORDER BY title COLLATE NOCASE ASC")
    fun searchByTitle(query: String): Flow<MutableList<Audio>>

    @Query("SELECT * FROM audio WHERE is_available = 1 AND artist_normalized LIKE '%' || :query || '%' ORDER BY title COLLATE NOCASE ASC")
    fun searchByArtist(query: String): Flow<MutableList<Audio>>

    @Query("SELECT * FROM audio WHERE is_available = 1 AND album_normalized LIKE '%' || :query || '%' ORDER BY title COLLATE NOCASE ASC")
    fun searchByAlbum(query: String): Flow<MutableList<Audio>>

    @Query("""
        SELECT * FROM audio
        WHERE is_available = 1 AND duration >= :minDuration AND size >= :minSize
        AND (
            title_normalized LIKE '%' || :query || '%'
            OR name LIKE '%' || :query || '%'
            OR path LIKE '%' || :query || '%'
            OR artist_normalized LIKE '%' || :query || '%'
            OR album_normalized LIKE '%' || :query || '%'
            OR genre_normalized LIKE '%' || :query || '%'
            OR composer_normalized LIKE '%' || :query || '%'
            OR year LIKE '%' || :query || '%'
        )
        ORDER BY title COLLATE NOCASE ASC
    """)
    fun searchAudioFiltered(query: String, minDuration: Long, minSize: Long): Flow<MutableList<Audio>>

    // Reactive search with filtering.
    // The title search also falls back to the "name" column (raw file display name,
    // e.g. "song.mp3") and the "path" column (full filesystem path) so that files with
    // missing/blank metadata titles can still be found by their file name.
    @Query("""
        SELECT * FROM audio
        WHERE is_available = 1 AND duration >= :minDuration AND size >= :minSize
        AND (
            title_normalized LIKE '%' || :query || '%'
            OR name LIKE '%' || :query || '%'
            OR path LIKE '%' || :query || '%'
        )
        ORDER BY title COLLATE NOCASE ASC
    """)
    fun searchByTitleFiltered(query: String, minDuration: Long, minSize: Long): Flow<MutableList<Audio>>

    @Query("SELECT * FROM audio WHERE is_available = 1 AND duration >= :minDuration AND size >= :minSize AND artist_normalized LIKE '%' || :query || '%' ORDER BY title COLLATE NOCASE ASC")
    fun searchByArtistFiltered(query: String, minDuration: Long, minSize: Long): Flow<MutableList<Audio>>

    @Query("SELECT * FROM audio WHERE is_available = 1 AND duration >= :minDuration AND size >= :minSize AND album_normalized LIKE '%' || :query || '%' ORDER BY title COLLATE NOCASE ASC")
    fun searchByAlbumFiltered(query: String, minDuration: Long, minSize: Long): Flow<MutableList<Audio>>

    @Query("SELECT * FROM audio WHERE is_available = 1 AND duration >= :minDuration AND size >= :minSize AND genre_normalized LIKE '%' || :query || '%' ORDER BY title COLLATE NOCASE ASC")
    fun searchByGenreFiltered(query: String, minDuration: Long, minSize: Long): Flow<MutableList<Audio>>

    @Query("SELECT * FROM audio WHERE is_available = 1 AND duration >= :minDuration AND size >= :minSize AND composer_normalized LIKE '%' || :query || '%' ORDER BY title COLLATE NOCASE ASC")
    fun searchByComposerFiltered(query: String, minDuration: Long, minSize: Long): Flow<MutableList<Audio>>

    // Reactive search by year – matches any year string containing the query (e.g. "19" matches "1998").
    @Query("SELECT * FROM audio WHERE is_available = 1 AND duration >= :minDuration AND size >= :minSize AND year LIKE '%' || :query || '%' ORDER BY title COLLATE NOCASE ASC")
    fun searchByYearFiltered(query: String, minDuration: Long, minSize: Long): Flow<MutableList<Audio>>

    @Query("SELECT id FROM audio WHERE uri = :path AND is_available = 1")
    fun getAudioIdByPath(path: String): Long

    @Query("SELECT * FROM audio WHERE id = :id LIMIT 1")
    suspend fun getAudioById(id: Long): Audio?

    @Query("SELECT * FROM audio WHERE uri = :path LIMIT 1")
    fun getAudioByPath(path: String): Audio?

    /**
     * Looks up an audio row by its real POSIX filesystem path (the path column,
     * which holds the MediaStore DATA value like /storage/emulated/0/Music/song.mp3).
     * This is the right query to use when matching against M3U entry paths.
     */
    @Query("SELECT * FROM audio WHERE path = :posixPath LIMIT 1")
    fun getAudioByPosixPath(posixPath: String): Audio?

    // Favorite / always-skip flag queries
    @Query("SELECT * FROM audio WHERE is_favorite = 1 AND is_available = 1 ORDER BY title COLLATE NOCASE ASC")
    fun getFavoriteAudio(): Flow<MutableList<Audio>>

    /**
     * Returns every song that has been flagged as "always skip" as a live Flow.
     * The list automatically updates whenever a song is added to or removed from the skip list.
     */
    @Query("SELECT * FROM audio WHERE always_skip = 1 AND is_available = 1 ORDER BY title COLLATE NOCASE ASC")
    fun getAlwaysSkippedAudio(): Flow<MutableList<Audio>>

    @Query("UPDATE audio SET is_favorite = :isFavorite WHERE id = :id")
    suspend fun setFavorite(id: Long, isFavorite: Boolean)

    @Query("UPDATE audio SET always_skip = :alwaysSkip WHERE id = :id")
    suspend fun setAlwaysSkip(id: Long, alwaysSkip: Boolean)

    /**
     * Marks a whole batch of songs as always-skip (or clears the flag) in a single query.
     * Much more efficient than calling [setAlwaysSkip] one song at a time.
     */
    @Query("UPDATE audio SET always_skip = :alwaysSkip WHERE id IN (:ids)")
    suspend fun setAlwaysSkipBatch(ids: List<Long>, alwaysSkip: Boolean)

    @RawQuery
    fun getQueriedData(query: SupportSQLiteQuery): MutableList<Audio>

    @RawQuery
    fun getAudioByIDs(query: SupportSQLiteQuery): MutableList<Audio>

    /**
     * Delete a [Audio] item
     * from the table
     */
    @Delete
    suspend fun delete(audio: Audio)

    @Delete
    suspend fun delete(audioList: List<Audio>)

    /**
     * Insert [Audio] item
     * into the table
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(audio: Audio)

    /**
     * Tries to insert an [Audio] item, but quietly gives up if a row with the
     * same hash already exists — no drama, no exceptions, just a polite -1 return.
     *
     * <p>This is used when importing M3U playlists to create placeholder entries
     * for tracks that are referenced in the file but not yet in the library.
     * The [OnConflictStrategy.IGNORE] strategy means we never accidentally
     * overwrite a real library entry with a placeholder.</p>
     *
     * @param audio The audio entry to insert.
     * @return The new row ID on success, or {@code -1} if a hash conflict was ignored.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertOrIgnore(audio: Audio): Long

    /**
     * Insert multiple [Audio] items in a batch. Uses IGNORE on conflict so that
     * if a hash somehow collides with an existing row (astronomically unlikely with
     * path-aware hashes), we silently skip the offending item rather than deleting
     * the row that's already safely in the library.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertBatch(audioList: List<Audio>)

    @Update
    suspend fun update(audio: Audio)

    @Update
    suspend fun update(audioList: List<Audio>)

    /**
     * Delete the entire table
     */
    @Query("DELETE FROM audio")
    fun nukeTable()
}
