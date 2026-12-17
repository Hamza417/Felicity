package app.simple.felicity.viewmodels.panels

import android.app.Application
import android.content.SharedPreferences
import android.util.Log
import androidx.lifecycle.viewModelScope
import app.simple.felicity.R
import app.simple.felicity.extensions.viewmodels.WrappedViewModel
import app.simple.felicity.preferences.LibraryPreferences
import app.simple.felicity.repository.engines.OfflineRecommendationEngine
import app.simple.felicity.repository.models.Audio
import app.simple.felicity.repository.repositories.SongStatRepository
import app.simple.felicity.repository.utils.MixesSourceFilter
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

/**
 * Holds the auto-generated mixes (Discover, Random Picks and Queue Mix). It is requested with an
 * activity scope so the dashboard cards and the mix panels always show the same songs.
 *
 * Mixes are generated once the library has songs and stay stable until [refresh] is called,
 * so a mix never reshuffles while the user is browsing it.
 *
 * @author Hamza417
 */
@HiltViewModel
class MixesViewModel @Inject constructor(
        application: Application,
        songStatRepository: SongStatRepository
) : WrappedViewModel(application) {

    /** The kinds of auto-generated mixes. */
    /** The kinds of auto-generated mixes. */
    enum class MixType { RECOMMENDED, DISCOVER, RANDOM_PICKS, QUEUE }

    /**
     * An auto-generated playlist.
     *
     * @param type Which kind of mix this is.
     * @param titleRes String resource used as the mix title.
     * @param songs The non-empty list of songs in the mix, already shuffled.
     */
    data class Mix(val type: MixType, val titleRes: Int, val songs: List<Audio>)

    private val refreshTrigger = MutableStateFlow(0)
    private var appliedTrigger = -1
    private var cachedMixes = emptyList<Mix>()

    private val recommendationEngine = OfflineRecommendationEngine()

    /** The current mixes. Mixes with no songs are omitted. */
    val mixes: StateFlow<List<Mix>> = combine(
            songStatRepository.getAllAudioWithStat(),
            refreshTrigger
    ) { library, trigger ->
        // Only a new trigger regenerates the mixes. Library/stat updates alone must not
        // reshuffle them while the user is browsing.
        if (trigger == appliedTrigger) {
            return@combine cachedMixes
        }

        // Drop songs that live in a folder the user blacklisted for the mixes. The
        // filter runs before the engine so all three mixes share the same candidate
        // pool and the Discover affinity profile ignores excluded songs too.
        val filter = MixesSourceFilter.fromPreferences()
        val candidates = if (filter.isEmpty()) library else library.filterNot { filter.isExcluded(it.audio) }

        val newMixes = listOf(
                Mix(MixType.RECOMMENDED, R.string.recommended, recommendationEngine.recommendOverallMix(candidates).map { it.audio }),
                Mix(MixType.DISCOVER, R.string.discover, recommendationEngine.recommendDiscover(candidates).map { it.audio }),
                Mix(MixType.RANDOM_PICKS, R.string.random_picks, recommendationEngine.recommendRandomPicks(candidates).map { it.audio })
        ).filter { it.songs.isNotEmpty() }

        appliedTrigger = trigger
        cachedMixes = newMixes
        newMixes
    }
        .catch { e -> Log.e(TAG, "Error loading mixes", e); emit(emptyList()) }
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Generates a fresh shuffle of every mix. */
    fun refresh() {
        refreshTrigger.value++
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        super.onSharedPreferenceChanged(sharedPreferences, key)

        // Bumping the trigger invalidates the cached mixes and forces a fresh
        // generation that reads the updated blacklist. No need to touch cachedMixes
        // from this (main) thread — the next combine run owns it.
        if (key == LibraryPreferences.MIXES_FOLDER_BLACKLIST) {
            refresh()
        }
    }

    companion object {
        private const val TAG = "MixesViewModel"
    }
}
