#pragma once

#include <atomic>
#include <cstdint>
#include <cstring>

/**
 * A single-producer / single-consumer lock-free ring buffer for interleaved
 * float PCM samples.
 *
 * The DSP output thread is the sole writer; the USB streaming callback is the
 * sole reader. Because only one thread writes and one thread reads at a time,
 * the two atomic indices never contend with each other — no mutex needed.
 *
 * Capacity is a power of two so the modulo operation becomes a cheap bitmask,
 * which matters when this is called thousands of times per second from a
 * real-time callback.
 *
 * @author Hamza417
 */
class UsbRingBuffer {
public:
    /**
     * ~341 ms of float samples at 96 kHz stereo. Large enough to absorb DSP
     * scheduling jitter and the entire USB pipeline depth (32 URBs × 64 packets
     * ≈ 256 ms) without underrunning even under heavy system load.
     */
    static constexpr uint32_t CAPACITY = 65536u;
    static constexpr uint32_t MASK = CAPACITY - 1u;

    UsbRingBuffer() : writeIdx_(0), readIdx_(0), totalWritten_(0) {
        memset(data_, 0, sizeof(data_));
    }

    /**
     * Writes up to [count] floats from [src] into the buffer.
     * Drops samples that would overflow rather than blocking, so the DSP thread
     * never stalls waiting for the USB thread to catch up.
     *
     * @return Number of samples actually written (may be less than [count] when full).
     */
    uint32_t write(const float *src, uint32_t count) {
        const uint32_t w = writeIdx_.load(std::memory_order_relaxed);
        const uint32_t r = readIdx_.load(std::memory_order_acquire);
        const uint32_t free = CAPACITY - (w - r); // wraps correctly for uint32
        const uint32_t n = (count < free) ? count : free;

        for (uint32_t i = 0; i < n; i++) {
            data_[(w + i) & MASK] = src[i];
        }
        writeIdx_.store(w + n, std::memory_order_release);
        totalWritten_.fetch_add(n, std::memory_order_relaxed);
        return n;
    }

    /**
     * Reads exactly [count] floats into [dst]. Any samples that cannot be filled
     * from real data are padded with zeros (digital silence), so the USB stream
     * never collapses during a momentary DSP underrun.
     *
     * @return Number of samples read from live ring-buffer data (zeros not counted).
     */
    uint32_t read(float *dst, uint32_t count) {
        uint32_t r = readIdx_.load(std::memory_order_acquire);
        const uint32_t w = writeIdx_.load(std::memory_order_acquire);
        const uint32_t avail = w - r; // wraps correctly for uint32
        const uint32_t n = (count < avail) ? count : avail;

        for (uint32_t i = 0; i < n; i++) {
            dst[i] = data_[(r + i) & MASK];
        }

        // flush() runs on another thread and also moves readIdx_. If it did so while we were
        // copying, the data we just read is stale — discard it instead of overwriting the flush.
        if (n > 0 && !readIdx_.compare_exchange_strong(r, r + n, std::memory_order_acq_rel)) {
            memset(dst, 0, count * sizeof(float));
            return 0;
        }

        // Pad the remainder with silence so the caller always gets [count] samples.
        if (n < count) {
            memset(dst + n, 0, (count - n) * sizeof(float));
        }

        totalRead_.fetch_add(n, std::memory_order_relaxed);
        return n;
    }

    /** Samples currently waiting to be consumed. */
    uint32_t available() const {
        return writeIdx_.load(std::memory_order_acquire) - readIdx_.load(std::memory_order_acquire);
    }

    /** Free slots that can still accept new samples. */
    uint32_t freeSpace() const {
        return CAPACITY - available();
    }

    /** Discards all pending samples. Called during stream teardown. */
    void flush() {
        readIdx_.store(writeIdx_.load(std::memory_order_acquire),
                       std::memory_order_release);
    }

    /**
     * How many interleaved float samples have ever been written to this buffer
     * since construction (or since the last [resetWriteCounter]).
     */
    uint64_t totalWritten() const {
        return totalWritten_.load(std::memory_order_relaxed);
    }

    /**
     * How many real (non-padding) samples the consumer has taken out since
     * construction or the last [resetWriteCounter]. Unlike [totalWritten], this is
     * unaffected by [flush] discarding queued audio or by prefilled silence, so it is
     * the correct basis for a playback position estimate.
     */
    uint64_t totalRead() const {
        return totalRead_.load(std::memory_order_relaxed);
    }

    /**
     * Resets the lifetime counters. Call this alongside [flush] when
     * starting a new track so the position estimate starts from zero.
     */
    void resetWriteCounter() {
        totalWritten_.store(0, std::memory_order_relaxed);
        totalRead_.store(0, std::memory_order_relaxed);
    }

    /**
     * Pre-fills the ring buffer with [sampleCount] zeros (digital silence).
     * This is called right before the first URBs are submitted so the USB
     * pipeline has immediate data to drain — avoiding an initial waterfall of
     * underruns that would otherwise happen while the DSP thread is still
     * waking up and pushing its first real audio chunk.
     *
     * The write index is advanced by [sampleCount] positions; the read index
     * is left unchanged so the consumer sees the pre-filled data immediately.
     */
    void prefillSilence(uint32_t sampleCount) {
        if (sampleCount > CAPACITY)
            sampleCount = CAPACITY;
        const uint32_t w = writeIdx_.load(std::memory_order_relaxed);
        for (uint32_t i = 0; i < sampleCount; i++) {
            data_[(w + i) & MASK] = 0.f;
        }
        writeIdx_.store(w + sampleCount, std::memory_order_release);
    }

private:
    // Each index on its own cache line to eliminate false-sharing between the
    // producer (DSP thread) and consumer (USB callback thread).
    alignas(64) std::atomic<uint32_t> writeIdx_;
    alignas(64) std::atomic<uint32_t> readIdx_;

    /** Lifetime sample write counter, used by the position estimator. */
    alignas(64) std::atomic<uint64_t> totalWritten_;
    alignas(64) std::atomic<uint64_t> totalRead_{0};

    alignas(64) float data_[CAPACITY];
};
