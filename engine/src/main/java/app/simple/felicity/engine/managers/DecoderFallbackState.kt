package app.simple.felicity.engine.managers

/**
 * Bookkeeping for the engine's "sticky" FFmpeg fallback (#213).
 *
 * Some tracks (ALAC, a few hi-res streams) cannot be decoded by the platform decoder, so the
 * service silently rebuilds the engine once with the FFmpeg extension renderer preferred. The
 * old design undid that rebuild on the very next media item transition, so every such track
 * cost **two** full engine rebuilds — two ExoPlayers, two native sinks, a mixer, a load control
 * and a HandlerThread each. Sustained sequential playback of such a library then allocated
 * faster than the garbage collector could reclaim, and the process died with an
 * OutOfMemoryError after roughly 60 tracks.
 *
 * This class owns exactly one decision: *may the engine be rebuilt back to the decoder the user
 * selected, and when?* It contains no Android types so the decision table can be unit-tested on
 * the JVM (see `DecoderFallbackStateTest`).
 *
 * The rules:
 *  - a failed native decode starts a sticky segment and an in-flight FFmpeg retry;
 *  - a natural (AUTO / SEEK / REPEAT) transition inside the same queue only ends the retry —
 *    the engine keeps FFmpeg preferred, so the next track does not need a rebuild at all;
 *  - a replaced queue (the user started a different album / playlist) ends the segment and asks
 *    for one rebuild back to the user's decoder;
 *  - an explicit decoder change by the user discards the segment entirely.
 */
internal class DecoderFallbackState {

    /**
     * True while the engine renderer mode is forced to the FFmpeg extension renderer, i.e. while
     * the user's configured decoder is *not* what is actually decoding. Cleared only when the
     * engine is rebuilt back to the user's choice.
     */
    var isSticky: Boolean = false
        private set

    /**
     * Media id of the item whose FFmpeg retry is in flight. The service treats a second decoding
     * error for this item as a real failure instead of retrying again.
     */
    var retryItemId: String? = null
        private set

    /** True between the FFmpeg rebuild and the first transition away from [retryItemId]. */
    var isRetryInFlight: Boolean = false
        private set

    /**
     * The decoder the user had selected when the segment started, or [NO_DECODER] when no
     * segment is (or was) active. Every restore rebuilds the engine to this mode.
     */
    var previousDecoder: Int = NO_DECODER
        private set

    /**
     * Records that the engine is about to be rebuilt in order to retry [mediaId] through FFmpeg.
     *
     * [userDecoder] is captured only once per segment: a second failing track inside the same
     * segment must not overwrite the decoder the user actually picked.
     */
    fun startRetry(mediaId: String?, userDecoder: Int) {
        if (!isSticky) previousDecoder = userDecoder
        isSticky = true
        isRetryInFlight = true
        retryItemId = mediaId
    }

    /**
     * Called when the retry is over without a rebuild: FFmpeg failed too and the track is being
     * skipped. The segment stays sticky — the next track would fail natively as well, and
     * retrying it would just rebuild the engine again.
     */
    fun finishRetry() {
        isRetryInFlight = false
        retryItemId = null
    }

    /**
     * Feeds a media item transition into the state machine.
     *
     * @param mediaId id of the item that just became current, if any.
     * @param isQueueReplaced true when the transition was caused by a new playlist rather than by
     * natural playback, so a rebuild is affordable here (and only here).
     * @return the decoder the engine must be rebuilt with right now, or [NO_DECODER] when nothing
     * should happen. Returning a decoder also ends the segment, so a transition can never ask for
     * the same rebuild twice.
     */
    fun onMediaItemTransition(mediaId: String?, isQueueReplaced: Boolean): Int {
        // The retry itself re-sets the queue on the freshly built player; that transition is an
        // artefact of the rebuild, not the end of the retry.
        if (isRetryInFlight && mediaId == retryItemId) return NO_DECODER

        if (isRetryInFlight) {
            // Left the failing item: the retry either worked or the item was skipped.
            finishRetry()
        }

        if (isQueueReplaced && isSticky) {
            val decoder = previousDecoder
            isSticky = false
            previousDecoder = NO_DECODER
            return decoder
        }

        return NO_DECODER
    }

    /**
     * Drops the segment because the user explicitly changed the decoder: there is nothing left to
     * restore, and the next engine build must follow the preference again.
     */
    fun clear() {
        isSticky = false
        isRetryInFlight = false
        retryItemId = null
        previousDecoder = NO_DECODER
    }

    companion object {
        /** Sentinel for "no segment was ever started", so no restore is requested. */
        const val NO_DECODER = Int.MIN_VALUE
    }
}
