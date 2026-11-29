package app.simple.felicity.shared.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Host-side (JVM) fallback coverage for [AlphabetIndex].
 *
 * The repository has no Robolectric, so `android.icu.text.AlphabeticIndex` is not available here
 * and every platform call throws. These tests therefore only pin the fallbacks the callers rely on:
 * empty input collapses into the underflow bucket, nothing throws, and availability reports false
 * so the panel falls back to the old percentage slider. Real bucket mapping is covered by
 * `AlphabetIndexInstrumentedTest` on a device.
 */
class AlphabetIndexTest {

    @Test
    fun bucketOf_null_fallsBackToUnderflow() {
        assertEquals(0, AlphabetIndex.bucketOf(null))
    }

    @Test
    fun bucketOf_empty_fallsBackToUnderflow() {
        assertEquals(0, AlphabetIndex.bucketOf(""))
    }

    @Test
    fun bucketOf_blank_fallsBackToUnderflow() {
        assertEquals(0, AlphabetIndex.bucketOf("   "))
    }

    @Test
    fun bucketOf_neverThrowsWhenPlatformIsMissing() {
        // The concrete bucket is irrelevant on the JVM; only "does not throw" is contractual.
        assertEquals(0, AlphabetIndex.bucketOf("anything"))
    }

    @Test
    fun isAvailable_isFalseWhenPlatformIsMissing() {
        assertFalse(AlphabetIndex.isAvailable())
    }
}
