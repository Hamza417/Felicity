package app.simple.felicity.viewmodels.panels

import android.app.Application
import android.content.SharedPreferences
import android.util.Log
import androidx.lifecycle.viewModelScope
import app.simple.felicity.core.utils.StringUtils.normalizeForSearch
import app.simple.felicity.extensions.viewmodels.WrappedViewModel
import app.simple.felicity.models.SearchCategoryFilter
import app.simple.felicity.models.SearchResults
import app.simple.felicity.preferences.SearchPreferences
import app.simple.felicity.repository.models.Album
import app.simple.felicity.repository.models.Audio
import app.simple.felicity.repository.models.Genre
import app.simple.felicity.repository.repositories.AudioRepository
import app.simple.felicity.repository.sort.SearchSort
import app.simple.felicity.repository.utils.AudioUtils.getProperTitle
import app.simple.felicity.repository.utils.SearchFolderFilter
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * ViewModel for the Search panel. Searches all audio fields (title, file name, path,
 * artist, album, genre, composer, year) and groups results into [SearchResults] by
 * category (songs, albums, artists, genres, composers, years).
 * A 300 ms debounce prevents excessive queries while the user is typing.
 * Category visibility is driven by [SearchCategoryFilter] and location scoping is
 * driven by [SearchFolderFilter], both persisted through [SearchPreferences].
 * Song results are additionally ranked by title-match relevance so the most relevant
 * track always appears first (see [titleRelevanceRank]).
 *
 * @author Hamza417
 */
@HiltViewModel
class SearchViewModel @Inject constructor(
        application: Application,
        private val audioRepository: AudioRepository) : WrappedViewModel(application) {

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _categoryFilter = MutableStateFlow(loadCategoryFilter())
    val categoryFilter: StateFlow<SearchCategoryFilter> = _categoryFilter.asStateFlow()

    private val _folderFilter = MutableStateFlow(loadFolderFilter())
    val folderFilter: StateFlow<SearchFolderFilter> = _folderFilter.asStateFlow()

    private val _sortConfig = MutableStateFlow(loadSortConfig())

    private val _searchResults = MutableStateFlow(SearchResults.empty())
    val searchResults: StateFlow<SearchResults> = _searchResults.asStateFlow()

    init {
        observeSearchQuery()
    }

    @OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
    private fun observeSearchQuery() {
        val rawMatchesFlow = _searchQuery
            .debounce(300L)
            .map { it.trim() }
            .distinctUntilChanged()
            .flatMapLatest { query ->
                if (query.isEmpty()) {
                    flowOf(QuerySnapshot(query = "", matches = emptyList()))
                } else {
                    audioRepository.searchAudioFlow(query)
                        .map { matches -> QuerySnapshot(query = query, matches = matches) }
                        .catch { e ->
                            Log.e(TAG, "Error searching", e)
                            emit(QuerySnapshot(query = "", matches = emptyList()))
                        }
                }
            }
            .flowOn(Dispatchers.IO)

        val filteredResultsFlow = combine(
                rawMatchesFlow,
                _categoryFilter,
                _folderFilter
        ) { snapshot, filter, folderFilter ->
            buildSearchResults(snapshot, filter, folderFilter)
        }

        viewModelScope.launch {
            combine(
                    filteredResultsFlow,
                    _sortConfig
            ) { results, sortConfig ->
                if (results.songs.size <= 1) {
                    results
                } else {
                    results.copy(songs = sortSongs(results.songs, results.executedQuery, sortConfig))
                }
            }.catch { e ->
                Log.e(TAG, "Error building search results", e)
                emit(SearchResults.empty())
            }.flowOn(Dispatchers.Default)
                .collect { results ->
                    _searchResults.value = results
                    Log.d(TAG, "observeSearchQuery: songs=${results.songs.size}, albums=${results.albums.size}, " +
                            "artists=${results.artists.size}, genres=${results.genres.size}, " +
                            "composers=${results.composers.size}, years=${results.years.size}")
                }
        }
    }

    /**
     * Raw query results cached per debounced search string so toggling category chips,
     * folder filters, or sort preferences recomputes results in memory without re-querying SQLite.
     */
    private data class QuerySnapshot(
            val query: String,
            val matches: List<Audio>
    )

    private data class SearchSortConfig(
            val songSort: Int,
            val sortingStyle: Int
    )

    private class RankedAudio(
            val audio: Audio,
            val rank: Int
    )

    /**
     * Filters [snapshot] by [folderFilter] once and partitions matches in a single pass for
     * enabled categories only. Song sorting is applied downstream with [SearchSortConfig].
     */
    private fun buildSearchResults(
            snapshot: QuerySnapshot,
            filter: SearchCategoryFilter,
            folderFilter: SearchFolderFilter): SearchResults {
        val query = snapshot.query
        if (query.isEmpty()) return SearchResults.empty()

        val normalizedQuery = query.normalizeForSearch()
        val scopedMatches = if (folderFilter.isActive()) {
            snapshot.matches.filter { folderFilter.matches(it) }
        } else {
            snapshot.matches
        }

        val needSongs = filter.songsEnabled
        val needAlbums = filter.albumsEnabled
        val needArtists = filter.artistsEnabled
        val needGenres = filter.genresEnabled
        val needComposers = filter.composersEnabled
        val needYears = filter.yearsEnabled

        val matchedSongs = if (needSongs) ArrayList<Audio>() else null
        val seenSongIds = if (needSongs) HashSet<Long>() else null
        val albumMap = if (needAlbums) LinkedHashMap<String, MutableList<Audio>>() else null
        val artistMatches = if (needArtists) ArrayList<Audio>() else null
        val genreMap = if (needGenres) LinkedHashMap<String, MutableList<Audio>>() else null
        val composerMatches = if (needComposers) ArrayList<Audio>() else null
        val yearMatches = if (needYears) ArrayList<Audio>() else null

        scopedMatches.forEach { audio ->
            val matchesAlbum = (needSongs || needAlbums) &&
                    (audio.albumNormalized?.contains(normalizedQuery, ignoreCase = true) == true)
            val matchesGenre = (needSongs || needGenres) &&
                    (audio.genreNormalized?.contains(normalizedQuery, ignoreCase = true) == true)
            val matchesComposer = (needSongs || needComposers) &&
                    (audio.composerNormalized?.contains(normalizedQuery, ignoreCase = true) == true)

            if (needSongs) {
                val matchesSong = matchesAlbum || matchesGenre || matchesComposer ||
                        audio.titleNormalized?.contains(normalizedQuery, ignoreCase = true) == true ||
                        audio.name?.contains(normalizedQuery, ignoreCase = true) == true ||
                        audio.path?.contains(normalizedQuery, ignoreCase = true) == true
                if (matchesSong && seenSongIds!!.add(audio.id)) {
                    matchedSongs!!.add(audio)
                }
            }

            if (needAlbums && matchesAlbum) {
                val albumName = audio.album
                if (!albumName.isNullOrEmpty()) {
                    albumMap!!.getOrPut(albumName) { mutableListOf() }.add(audio)
                }
            }

            if (needArtists && audio.artistNormalized?.contains(normalizedQuery, ignoreCase = true) == true) {
                artistMatches!!.add(audio)
            }

            if (needGenres && matchesGenre) {
                val genreName = audio.genre
                if (!genreName.isNullOrEmpty()) {
                    genreMap!!.getOrPut(genreName) { mutableListOf() }.add(audio)
                }
            }

            if (needComposers && matchesComposer) {
                composerMatches!!.add(audio)
            }

            if (needYears && audio.year?.contains(normalizedQuery, ignoreCase = true) == true) {
                yearMatches!!.add(audio)
            }
        }

        val albums = if (albumMap.isNullOrEmpty()) {
            emptyList()
        } else {
            ArrayList<Album>(albumMap.size).apply {
                albumMap.forEach { (albumName, albumSongs) ->
                    val firstSong = albumSongs.first()
                    add(
                            Album(
                                    id = "${albumName}_${firstSong.artist}".hashCode().toLong(),
                                    name = albumName,
                                    artist = firstSong.artist,
                                    artistId = firstSong.artist?.hashCode()?.toLong() ?: 0L,
                                    songCount = albumSongs.size,
                                    songPaths = albumSongs.map { it.uri }
                            )
                    )
                }
                sortWith(CASE_INSENSITIVE_ALBUM_ORDER)
            }
        }

        val filteredArtists = if (artistMatches.isNullOrEmpty()) {
            emptyList()
        } else {
            audioRepository.deriveMatchingArtists(artistMatches, query)
        }

        val genres = if (genreMap.isNullOrEmpty()) {
            emptyList()
        } else {
            ArrayList<Genre>(genreMap.size).apply {
                genreMap.forEach { (genreName, genreSongs) ->
                    add(
                            Genre(
                                    id = genreName.hashCode().toLong(),
                                    name = genreName,
                                    songPaths = genreSongs.map { it.uri },
                                    songCount = genreSongs.size
                            )
                    )
                }
                sortWith(CASE_INSENSITIVE_GENRE_ORDER)
            }
        }

        val filteredComposers = if (composerMatches.isNullOrEmpty()) {
            emptyList()
        } else {
            audioRepository.deriveMatchingComposers(composerMatches, query)
        }

        val filteredYears = if (yearMatches.isNullOrEmpty()) {
            emptyList()
        } else {
            audioRepository.deriveYearGroups(yearMatches)
        }

        return SearchResults(
                songs = matchedSongs ?: emptyList(),
                albums = albums,
                artists = filteredArtists,
                genres = genres,
                composers = filteredComposers,
                years = filteredYears,
                executedQuery = query
        )
    }

    private fun sortSongs(
            songs: List<Audio>,
            query: String,
            sortConfig: SearchSortConfig
    ): List<Audio> {
        if (songs.size <= 1) return songs
        val secondary = SearchSort.songComparator(sortConfig.songSort, sortConfig.sortingStyle)
        val ranked = ArrayList<RankedAudio>(songs.size)
        songs.forEach { ranked.add(RankedAudio(it, it.titleRelevanceRank(query))) }
        ranked.sortWith { a, b ->
            val rankCmp = a.rank.compareTo(b.rank)
            if (rankCmp != 0) rankCmp else secondary?.compare(a.audio, b.audio) ?: 0
        }
        return ArrayList<Audio>(ranked.size).apply {
            ranked.forEach { add(it.audio) }
        }
    }

    /**
     * Ranks how closely this track's title matches [query], for sorting purposes.
     * Lower is a better match: 0 = exact match, 1 = starts with, 2 = contains, 3 = no title match
     * (i.e. the track only matched through another field like album, genre, or composer).
     */
    private fun Audio.titleRelevanceRank(query: String): Int {
        val title = getProperTitle()
        return when {
            title.equals(query, ignoreCase = true) -> 0
            title.startsWith(query, ignoreCase = true) -> 1
            title.contains(query, ignoreCase = true) -> 2
            else -> 3
        }
    }

    /**
     * Updates the active search query. The 300 ms debounce is applied internally
     * before any database queries are issued.
     */
    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    /**
     * Clears any active folder scope filter while keeping the recursive preference intact.
     */
    fun clearFolderFilters() {
        SearchPreferences.clearFolderFilters()
        _folderFilter.value = _folderFilter.value.copy(folderPaths = emptySet())
    }

    private fun loadCategoryFilter() = SearchCategoryFilter(
            songsEnabled = SearchPreferences.isSongsEnabled(),
            albumsEnabled = SearchPreferences.isAlbumsEnabled(),
            artistsEnabled = SearchPreferences.isArtistsEnabled(),
            genresEnabled = SearchPreferences.isGenresEnabled(),
            composersEnabled = SearchPreferences.isComposersEnabled(),
            yearsEnabled = SearchPreferences.isYearsEnabled()
    )

    private fun loadFolderFilter() = SearchFolderFilter.fromPreferences()

    private fun loadSortConfig() = SearchSortConfig(
            songSort = SearchPreferences.getSongSort(),
            sortingStyle = SearchPreferences.getSortingStyle()
    )

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, s: String?) {
        super.onSharedPreferenceChanged(sharedPreferences, s)
        when (s) {
            SearchPreferences.SONG_SORT, SearchPreferences.SORTING_STYLE -> {
                _sortConfig.value = loadSortConfig()
            }
            SearchPreferences.FILTER_SONGS,
            SearchPreferences.FILTER_ALBUMS,
            SearchPreferences.FILTER_ARTISTS,
            SearchPreferences.FILTER_GENRES,
            SearchPreferences.FILTER_COMPOSERS,
            SearchPreferences.FILTER_YEARS -> {
                _categoryFilter.value = loadCategoryFilter()
            }
            SearchPreferences.FILTER_FOLDERS,
            SearchPreferences.FILTER_FOLDERS_RECURSIVE -> {
                _folderFilter.value = loadFolderFilter()
            }
        }
    }

    companion object {
        private const val TAG = "SearchViewModel"

        private val CASE_INSENSITIVE_ALBUM_ORDER: Comparator<Album> =
            compareBy(nullsFirst(String.CASE_INSENSITIVE_ORDER)) { it.name }

        private val CASE_INSENSITIVE_GENRE_ORDER: Comparator<Genre> =
            compareBy(nullsFirst(String.CASE_INSENSITIVE_ORDER)) { it.name }
    }
}
