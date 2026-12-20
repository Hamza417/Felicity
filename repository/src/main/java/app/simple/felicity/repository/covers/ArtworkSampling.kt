package app.simple.felicity.repository.covers

/**
 * Longest side, in pixels, that decoded cover art is allowed to keep.
 *
 * <p>Sources are routinely far larger than anything the UI draws: a 24-bit rip ships 3000×3000
 * `cover.jpg` files, which is 34 MB once decoded to ARGB_8888 for a view that is at most ~1.3 k px
 * wide. That pixel memory is only returned by a GC, and the Java-side [android.graphics.Bitmap]
 * shell is 63 bytes, so the Java heap never grows enough to trigger one — sequential playback used
 * to accumulate gigabytes of native heap (#213, heapprofd: 277 MB in 11 `BitmapFactory.decodeStream`
 * allocations).</p>
 */
internal const val MAX_ARTWORK_DIMENSION = 1280

/**
 * Picks the power-of-two `inSampleSize` used when decoding cover art.
 *
 * <p>The result guarantees that the decoded longest side stays below `2 * maxDimension`, so
 * [BaseCoverLoader] only has to trim at most one extra downscale instead of decoding a full
 * resolution bitmap first. Pure Kotlin on purpose: the table is unit-tested on the JVM
 * (`ArtworkSamplingTest`), away from `BitmapFactory`.</p>
 *
 * @param longest Longest side of the source image, in pixels.
 * @param maxDimension Target ceiling for the decoded longest side.
 * @return A power of two ≥ 1.
 */
internal fun artworkSampleSize(longest: Int, maxDimension: Int = MAX_ARTWORK_DIMENSION): Int {
    if (longest <= 0 || maxDimension <= 0) return 1

    var sampleSize = 1
    while (longest / (sampleSize * 2) >= maxDimension) {
        sampleSize *= 2
    }
    return sampleSize
}
