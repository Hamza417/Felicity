package app.simple.felicity.glide.util

import android.util.Log
import app.simple.felicity.BuildConfig
import java.util.concurrent.atomic.AtomicInteger

/**
 * Debug-only instrumentation for issue #224 (R1).
 *
 * Counts how many album-art requests actually reach Glide between two track transitions
 * and prints one line per transition:
 *
 * ```
 * DIAG-224: transition=<mediaId> artRequests=<n>
 * ```
 *
 * The whole point of the debounce work is to bring `artRequests` down from "one per page
 * bind, i.e. roughly one per skip" to "one per page the user actually stops on", so this
 * counter is the cheapest way to tell whether a change helped before looking at VmHWM.
 *
 * Everything here is compiled out of the behaviour of release builds — the guards are on
 * [BuildConfig.DEBUG] and the counters then stay at zero.
 */
object ArtCoverDiag {
    private const val TAG = "DIAG-224"

    private val issuedRequests = AtomicInteger(0)

    /** Called whenever a request is about to be handed to Glide. */
    fun onRequestIssued() {
        if (BuildConfig.DEBUG) {
            issuedRequests.incrementAndGet()
        }
    }

    /**
     * Prints and resets the per-track request counter.
     *
     * @param mediaId the track the player just moved to
     * @param source short label describing what triggered the transition
     */
    fun onTrackTransition(mediaId: Long, source: String = "player") {
        if (!BuildConfig.DEBUG) return
        val requests = issuedRequests.getAndSet(0)
        Log.d(TAG, "transition=$mediaId artRequests=$requests source=$source")
    }
}
