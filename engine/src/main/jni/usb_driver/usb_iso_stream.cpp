#include "usb_iso_stream.h"
#include "felicity_usb_dac.h"

#include <cstring>
#include <algorithm>
#include <cstdlib>
#include <climits>
#include <cerrno>
#include <sched.h> // SCHED_FIFO, sched_param
#include <time.h>  // nanosleep
#include <linux/resource.h>
#include <sys/resource.h>

// ------------------------------------------------------------------ //
//  libusb transfer callback — called by libusb on the event thread
// ------------------------------------------------------------------ //

static void LIBUSB_CALL iso_transfer_callback(struct libusb_transfer *transfer) {
    UsbIsoStream *stream = static_cast<UsbIsoStream *>(transfer->user_data);
    stream->onTransferComplete(transfer);
}

static void LIBUSB_CALL feedback_transfer_callback(struct libusb_transfer *transfer) {
    UsbIsoStream *stream = static_cast<UsbIsoStream *>(transfer->user_data);
    stream->onFeedbackComplete(transfer);
}

// ------------------------------------------------------------------ //
//  Construction / destruction
// ------------------------------------------------------------------ //

UsbIsoStream::UsbIsoStream() {
    memset(transfers_, 0, sizeof(transfers_));
}

UsbIsoStream::~UsbIsoStream() {
    stop();
}

// ------------------------------------------------------------------ //
//  PCM float → packed integer conversion
// ------------------------------------------------------------------ //

/**
 * Converts [frames] interleaved float samples from [src] into the DAC's native
 * packed integer format and writes them to [dst].
 *
 * All formats are written as little-endian (the USB Audio spec mandates this).
 * The float values are expected to be in the [-1.0, 1.0] range; anything outside
 * is clamped to avoid wrapping artifacts.
 */
void UsbIsoStream::convertAndPack(const float *src, uint8_t *dst, int frames) const {
    const int samples = frames * channels_;

    for (int i = 0; i < samples; i++) {
        const float f = (src[i] < -1.f) ? -1.f : (src[i] > 1.f) ? 1.f
                                                                : src[i];

        if (subslotSize_ == 2) {
            // 16-bit PCM: scale to [-32768, 32767]
            const int16_t s16 = static_cast<int16_t>(f * 32767.f);
            dst[0] = static_cast<uint8_t>(s16 & 0xFF);
            dst[1] = static_cast<uint8_t>((s16 >> 8) & 0xFF);
            dst += 2;
        } else if (subslotSize_ == 3) {
            // 24-bit PCM packed into 3 bytes (the most common high-res DAC format)
            const int32_t s24 = static_cast<int32_t>(f * 8388607.f); // 2^23 - 1
            dst[0] = static_cast<uint8_t>(s24 & 0xFF);
            dst[1] = static_cast<uint8_t>((s24 >> 8) & 0xFF);
            dst[2] = static_cast<uint8_t>((s24 >> 16) & 0xFF);
            dst += 3;
        } else {
            // 32-bit PCM (subslotSize == 4). We use double-precision here on purpose:
            // 2147483647 is not exactly representable as a 32-bit float — it rounds up
            // to 2^31 = 2147483648.0f. Multiplying a near-peak float by that and then
            // casting to int32_t overflows, which is undefined behavior and produces
            // garbage (often INT32_MIN) on some platforms — heard as sharp crackle/clipping
            // at loud volumes. Using double keeps the full integer range without UB.
            const int32_t s32 = static_cast<int32_t>((double) f * 2147483647.0);
            dst[0] = static_cast<uint8_t>(s32 & 0xFF);
            dst[1] = static_cast<uint8_t>((s32 >> 8) & 0xFF);
            dst[2] = static_cast<uint8_t>((s32 >> 16) & 0xFF);
            dst[3] = static_cast<uint8_t>((s32 >> 24) & 0xFF);
            dst += 4;
        }
    }
}

// ------------------------------------------------------------------ //
//  Transfer buffer fill
// ------------------------------------------------------------------ //

/**
 * Computes how many audio frames the current microframe should carry so the
 * long-term data rate matches the negotiated sample rate exactly.
 *
 * USB high-speed runs at 8000 microframes per second.  For sample rates that are
 * integer multiples of 8000 (e.g. 48000, 96000) every microframe gets the same
 * number of frames.  For rates like 44100 Hz the ratio is fractional (5.5125);
 * we use a Bresenham-style accumulator so that the average over many microframes
 * is exactly 44100/8000, preventing the ring buffer from draining faster than the
 * DAC actually consumes audio.
 *
 * @return Number of frames to pack into this microframe's packet.
 */
int UsbIsoStream::framesForCurrentUframe() {
    const int baseFrames = sampleRate_ / 8000;
    const uint32_t remainder = static_cast<uint32_t>(sampleRate_ % 8000);

    if (remainder == 0) {
        // Exact integer ratio (e.g. 48000/8000 = 6) — no fractional tracking needed.
        return baseFrames;
    }

    uframeFraction_ += remainder;
    if (uframeFraction_ >= 8000u) {
        uframeFraction_ -= 8000u;
        return baseFrames + 1; // emit an extra frame this microframe
    }
    return baseFrames;
}

/**
 * Fills [transfer]'s buffer by reading from the ring buffer and converting each
 * packet worth of frames to packed PCM.  The number of frames packed into each
 * microframe is determined by [framesForCurrentUframe] so it matches the DAC's
 * audio clock rather than the endpoint's maximum bandwidth — this is what
 * prevents the chronic underruns that would otherwise happen when maxPacketSize
 * is dozens of times larger than the sample-rate-dictated packet size.
 *
 * Any packet that cannot be satisfied from live ring-buffer data is zero-filled
 * (silence) — this is the underrun guard.
 */
void UsbIsoStream::fillTransferBuffer(libusb_transfer *transfer) {
    const int bytesPerFrame = subslotSize_ * channels_;
    uint8_t *bufferPtr = transfer->buffer;

    for (int p = 0; p < transfer->num_iso_packets; p++) {
        libusb_iso_packet_descriptor &pkt = transfer->iso_packet_desc[p];

        // Determine how many audio frames belong in this packet based on the
        // negotiated sample rate and the physical bus speed (Full vs High).
        const int framesInPkt = std::min(framesForCurrentPacket(),
                                         static_cast<int>(maxPacketSize_) / bytesPerFrame);
        const int packetBytes = framesInPkt * bytesPerFrame;

        pkt.length = static_cast<unsigned int>(packetBytes);

        if (framesInPkt > 0 && packetBytes > 0) {
            // Increased stack buffer. At Full Speed (1ms), 96kHz stereo requires 192 samples.
            // 2048 provides massive headroom for 8-channel or exotic sample rates.
            const int MAX_SAMPLES = 2048;
            float scratch[MAX_SAMPLES]{};

            int samplesNeeded = framesInPkt * channels_;

            // Hardware clamp to prevent stack corruption
            if (samplesNeeded > MAX_SAMPLES) {
                LOGE("CRITICAL: samplesNeeded (%d) exceeds scratch buffer (%d). Truncating.",
                     samplesNeeded, MAX_SAMPLES);
                samplesNeeded = MAX_SAMPLES;
            }

            const uint32_t got = ringBuffer_.read(scratch, static_cast<uint32_t>(samplesNeeded));
            (void) got; // silence is already padded by UsbRingBuffer::read when got < samplesNeeded

            // Convert float → packed PCM
            convertAndPack(scratch, bufferPtr, samplesNeeded / channels_);
        }

        bufferPtr += pkt.length;
    }
}

int UsbIsoStream::framesForCurrentPacket() {
    // The DAC's own clock is the reference: when it reports a rate over the feedback
    // endpoint, size packets from that so we neither starve nor overrun its buffer.
    if (useFeedback_) {
        const uint32_t fb = feedbackQ16_.load(std::memory_order_relaxed);
        if (fb != 0) {
            const uint64_t acc = static_cast<uint64_t>(feedbackPhase_ & 0xFFFFu) +
                                 (static_cast<uint64_t>(fb) << packetShift_);
            feedbackPhase_ = static_cast<uint32_t>(acc & 0xFFFFu);
            return static_cast<int>(acc >> 16);
        }
    }

    // packetsPerSecond_ must be cached in start()
    // 1000 for LIBUSB_SPEED_FULL, 8000 (shifted by bInterval) for LIBUSB_SPEED_HIGH

    const int baseFrames = sampleRate_ / packetsPerSecond_;
    const int remainder = sampleRate_ % packetsPerSecond_;

    if (remainder == 0) {
        return baseFrames; // Clean integer division (e.g. 96000 / 1000 = 96)
    }

    // Bresenham fractional accumulator for odd rates (e.g. 44100)
    packetFraction_ += remainder;
    if (packetFraction_ >= packetsPerSecond_) {
        packetFraction_ -= packetsPerSecond_;
        return baseFrames + 1;
    }

    return baseFrames;
}

// ------------------------------------------------------------------ //
//  Transfer lifecycle
// ------------------------------------------------------------------ //

bool UsbIsoStream::allocateTransfers(libusb_device_handle *handle,
                                     uint8_t endpointAddr,
                                     uint16_t maxPacketSize) {
    const int bufferSize = PACKETS_PER_URB * maxPacketSize;

    for (int i = 0; i < NUM_TRANSFERS; i++) {
        libusb_transfer *t = libusb_alloc_transfer(PACKETS_PER_URB);
        if (!t) {
            LOGE("libusb_alloc_transfer failed for URB %d", i);
            return false;
        }

        // Each URB gets its own heap-allocated PCM buffer.
        auto *buf = static_cast<uint8_t *>(calloc(1, bufferSize));
        if (!buf) {
            libusb_free_transfer(t);
            LOGE("Failed to allocate PCM buffer for URB %d", i);
            return false;
        }

        libusb_fill_iso_transfer(
                t,
                handle,
                endpointAddr,
                buf,
                bufferSize,
                PACKETS_PER_URB,
                iso_transfer_callback,
                this, // user_data → routed to onTransferComplete
                0     // no timeout — isochronous transfers don't use one
        );

        libusb_set_iso_packet_lengths(t, maxPacketSize);
        transfers_[i] = t;
    }
    return true;
}

void UsbIsoStream::freeTransfers() {
    for (int i = 0; i < NUM_TRANSFERS; i++) {
        if (transfers_[i]) {
            free(transfers_[i]->buffer);
            libusb_free_transfer(transfers_[i]);
            transfers_[i] = nullptr;
        }
    }
    freeFeedbackTransfers();
}

bool UsbIsoStream::allocateFeedbackTransfers(libusb_device_handle *handle,
                                             uint8_t endpointAddr,
                                             uint16_t maxPacketSize) {
    const int bufferSize = PACKETS_PER_FEEDBACK_URB * maxPacketSize;

    for (int i = 0; i < NUM_FEEDBACK_TRANSFERS; i++) {
        libusb_transfer *t = libusb_alloc_transfer(PACKETS_PER_FEEDBACK_URB);
        if (!t) {
            LOGE("libusb_alloc_transfer failed for feedback URB %d", i);
            return false;
        }

        auto *buf = static_cast<uint8_t *>(calloc(1, bufferSize));
        if (!buf) {
            libusb_free_transfer(t);
            LOGE("Failed to allocate buffer for feedback URB %d", i);
            return false;
        }

        libusb_fill_iso_transfer(t, handle, endpointAddr, buf, bufferSize,
                                 PACKETS_PER_FEEDBACK_URB, feedback_transfer_callback, this, 0);
        libusb_set_iso_packet_lengths(t, maxPacketSize);
        feedbackTransfers_[i] = t;
    }
    return true;
}

void UsbIsoStream::freeFeedbackTransfers() {
    for (int i = 0; i < NUM_FEEDBACK_TRANSFERS; i++) {
        if (feedbackTransfers_[i]) {
            free(feedbackTransfers_[i]->buffer);
            libusb_free_transfer(feedbackTransfers_[i]);
            feedbackTransfers_[i] = nullptr;
        }
    }
}

// ------------------------------------------------------------------ //
//  Callback — called by libusb on the event thread
// ------------------------------------------------------------------ //

void UsbIsoStream::onTransferComplete(libusb_transfer *transfer) {
    // Cancellation means we are shutting down. Just count it down.
    if (transfer->status == LIBUSB_TRANSFER_CANCELLED) {
        LOGD("URB cancelled (shutdown in progress), pending=%d",
             pendingCount_.load(std::memory_order_relaxed) - 1);
        pendingCount_.fetch_sub(1, std::memory_order_release);
        return;
    }

    // If the stream is no longer running, release this slot and exit.
    //
    // The previous approach called libusb_cancel_transfer() here, but that is
    // wrong: by the time the callback fires the transfer has already completed
    // and is no longer in-flight. libusb returns LIBUSB_ERROR_NOT_FOUND,
    // no second callback fires, and pendingCount_ stays stuck above zero —
    // causing the 2-second timeout in stop() and the audible restart gap.
    // Decrementing the count directly here is the correct fix.
    if (!running_.load(std::memory_order_acquire)) {
        pendingCount_.fetch_sub(1, std::memory_order_release);
        return;
    }

    // Log non-success statuses but keep going — a one-off error is far less
    // harmful than stopping the entire USB stream over it.
    if (transfer->status != LIBUSB_TRANSFER_COMPLETED) {
        LOGW("ISO transfer status %d — continuing", transfer->status);
    }

    // Refill the transfer buffer with fresh PCM (or silence on underrun).
    fillTransferBuffer(transfer);

    // Resubmit immediately so the pipeline is always full.
    const int ret = libusb_submit_transfer(transfer);
    if (ret != LIBUSB_SUCCESS) {
        LOGE("libusb_submit_transfer failed after callback: %s — stream may stall",
             libusb_strerror((libusb_error) ret));
        pendingCount_.fetch_sub(1, std::memory_order_release);
    }
}

// ------------------------------------------------------------------ //
//  Feedback callback — called by libusb on the event thread
// ------------------------------------------------------------------ //

void UsbIsoStream::onFeedbackComplete(libusb_transfer *transfer) {
    if (transfer->status == LIBUSB_TRANSFER_CANCELLED ||
        !running_.load(std::memory_order_acquire)) {
        feedbackPending_.fetch_sub(1, std::memory_order_release);
        return;
    }

    for (int p = 0; p < transfer->num_iso_packets; p++) {
        const libusb_iso_packet_descriptor &pkt = transfer->iso_packet_desc[p];
        if (pkt.status != LIBUSB_TRANSFER_COMPLETED)
            continue;

        const uint8_t *d = libusb_get_iso_packet_buffer_simple(transfer, p);
        uint32_t q16;
        if (pkt.actual_length == 3) {
            // Full-speed report: 10.14 fixed point samples per frame → widen to 16.16.
            q16 = (static_cast<uint32_t>(d[0]) | (static_cast<uint32_t>(d[1]) << 8) |
                   (static_cast<uint32_t>(d[2]) << 16)) << 2;
        } else if (pkt.actual_length == 4) {
            // High-speed report: 16.16 fixed point samples per microframe.
            q16 = static_cast<uint32_t>(d[0]) | (static_cast<uint32_t>(d[1]) << 8) |
                  (static_cast<uint32_t>(d[2]) << 16) | (static_cast<uint32_t>(d[3]) << 24);
        } else {
            continue;
        }

        // Ignore garbage: a real DAC clock is within a percent or two of nominal.
        const uint32_t tolerance = nominalQ16_ / 50u;
        if (q16 < nominalQ16_ - tolerance || q16 > nominalQ16_ + tolerance)
            continue;

        if (feedbackQ16_.exchange(q16, std::memory_order_relaxed) == 0) {
            LOGI("Feedback locked: %.4f samples/unit (nominal %.4f)",
                 q16 / 65536.0, nominalQ16_ / 65536.0);
        }
    }

    const int ret = libusb_submit_transfer(transfer);
    if (ret != LIBUSB_SUCCESS) {
        LOGE("Feedback resubmit failed: %s", libusb_strerror((libusb_error) ret));
        feedbackPending_.fetch_sub(1, std::memory_order_release);
    }
}

// ------------------------------------------------------------------ //
//  Event thread
// ------------------------------------------------------------------ //

void *UsbIsoStream::eventThreadEntry(void *arg) {
    static_cast<UsbIsoStream *>(arg)->eventThreadLoop();
    return nullptr;
}

void UsbIsoStream::eventThreadLoop() {
    // Elevate this thread to Android's URGENT_AUDIO priority (-19).
    // This replaces SCHED_FIFO, which Android blocks for unprivileged apps.
    // It dramatically reduces isochronous timing jitter on busy systems,
    // preventing underruns when the user interacts with the UI.
    if (setpriority(PRIO_PROCESS, 0, -19) != 0) {
        LOGW("Could not set URGENT_AUDIO priority (errno=%d) — using default scheduler", errno);
    } else {
        LOGI("USB event thread running at URGENT_AUDIO priority (-19)");
    }

    LOGI("USB event thread started");

    // 10 ms poll interval — short enough for low-latency audio, long enough
    // that a tear-down signal is noticed promptly without burning CPU in a spin.
    struct timeval tv{0, 10000};

    while (!eventThreadExit_.load(std::memory_order_acquire)) {
        int ret = libusb_handle_events_timeout(ctx_, &tv);
        if (ret != LIBUSB_SUCCESS && ret != LIBUSB_ERROR_INTERRUPTED) {
            LOGE("libusb_handle_events error: %s", libusb_strerror((libusb_error) ret));
        }
    }

    LOGI("USB event thread exiting");
}

// ------------------------------------------------------------------ //
//  Public API
// ------------------------------------------------------------------ //

bool
UsbIsoStream::start(libusb_context *ctx, libusb_device_handle *handle, const UacAltSetting &alt,
                    int subslotSize, int bitResolution, int sampleRate, int deviceSpeed) {
    if (alt.endpointAddress == 0 || alt.wMaxPacketSize == 0) {
        LOGE("Cannot start ISO stream — alt-setting has no valid endpoint");
        return false;
    }
    if (sampleRate <= 0) {
        LOGE("Cannot start ISO stream — invalid sample rate %d", sampleRate);
        return false;
    }

    ctx_ = ctx;
    subslotSize_ = subslotSize;
    bitResolution_ = bitResolution;
    maxPacketSize_ = alt.wMaxPacketSize;
    channels_ = (alt.bNrChannels > 0) ? alt.bNrChannels : 2;
    sampleRate_ = sampleRate;

    // Reset the accumulators
    packetFraction_ = 0;
    feedbackPhase_ = 0;
    feedbackQ16_.store(0, std::memory_order_relaxed);

    // Cache the packet rate based on physical bus speed
    // Full Speed = 1000 frames/sec | High Speed = 8000 microframes/sec
    const int unitsPerSecond = (deviceSpeed == LIBUSB_SPEED_FULL) ? 1000 : 8000;

    // On high speed a packet covers 2^(bInterval-1) microframes; full speed is always 1 frame.
    packetShift_ = (deviceSpeed == LIBUSB_SPEED_FULL || alt.bInterval < 1)
                   ? 0 : std::min<int>(alt.bInterval - 1, 7);
    packetsPerSecond_ = unitsPerSecond >> packetShift_;

    nominalQ16_ = static_cast<uint32_t>(
            ((static_cast<uint64_t>(sampleRate_) << 16) + unitsPerSecond / 2) / unitsPerSecond);
    useFeedback_ = alt.feedbackEndpointAddress != 0 && alt.feedbackMaxPacketSize >= 3;

    const int baseFramesPerPacket = sampleRate_ / packetsPerSecond_;

    LOGI("Starting ISO stream: ep=0x%02X maxPkt=%d subslot=%d bits=%d ch=%d rate=%dHz "
         "baseFramesPerPacket=%d (via %d pkts/sec) feedback=%s",
         alt.endpointAddress, maxPacketSize_, subslotSize_, bitResolution_, channels_,
         sampleRate_, baseFramesPerPacket, packetsPerSecond_,
         useFeedback_ ? "explicit" : "none");

    if (!allocateTransfers(handle, alt.endpointAddress, maxPacketSize_)) {
        freeTransfers();
        return false;
    }

    if (useFeedback_ &&
        !allocateFeedbackTransfers(handle, alt.feedbackEndpointAddress, alt.feedbackMaxPacketSize)) {
        LOGW("Could not allocate feedback URBs — falling back to the nominal rate");
        freeFeedbackTransfers();
        useFeedback_ = false;
    }

    // Pre-fill the ring buffer with enough silence to cover the entire USB
    // pipeline depth before the DSP thread pushes its first audio chunk.
    // Without this cushion the first few dozen URB completions would hit an
    // empty ring buffer and pad every packet with zeros — producing an
    // audible gap at the start of playback and making the pipeline vulnerable
    // to underrun-then-burst cycles that sound like a skipping CD.
    //
    // We pre-fill with roughly half the ring buffer's capacity so the USB
    // consumer has immediate data to drain while the DSP producer is still
    // ramping up. At 96 kHz stereo this is ~170 ms of silence, well under
    // the perceptual threshold for an initial gap.
    ringBuffer_.flush();
    ringBuffer_.prefillSilence(UsbRingBuffer::CAPACITY / 2u);

    running_.store(true, std::memory_order_release);
    eventThreadExit_.store(false, std::memory_order_release);

    // Submit all URBs before starting the event thread to ensure the DAC has a
    // full pipeline immediately on open, avoiding an initial starvation burst.
    pendingCount_.store(0, std::memory_order_relaxed);
    for (int i = 0; i < NUM_TRANSFERS; i++) {
        fillTransferBuffer(transfers_[i]);
        int ret = libusb_submit_transfer(transfers_[i]);
        if (ret != LIBUSB_SUCCESS) {
            LOGE("Failed to submit initial URB %d: %s", i, libusb_strerror((libusb_error) ret));
            // Don't abort — the event thread will retry on the next cycle.
        } else {
            pendingCount_.fetch_add(1, std::memory_order_relaxed);
        }
    }

    // Start listening for the DAC's rate reports. A failed submit just leaves the stream on
    // the nominal rate, so it is not fatal.
    feedbackPending_.store(0, std::memory_order_relaxed);
    if (useFeedback_) {
        for (int i = 0; i < NUM_FEEDBACK_TRANSFERS; i++) {
            const int ret = libusb_submit_transfer(feedbackTransfers_[i]);
            if (ret != LIBUSB_SUCCESS) {
                LOGW("Failed to submit feedback URB %d: %s", i, libusb_strerror((libusb_error) ret));
            } else {
                feedbackPending_.fetch_add(1, std::memory_order_relaxed);
            }
        }
    }

    // Spawn the dedicated USB event thread.
    if (pthread_create(&eventThread_, nullptr, eventThreadEntry, this) != 0) {
        LOGE("Failed to create USB event thread (errno=%d)", errno);
        running_.store(false, std::memory_order_release);
        freeTransfers();
        return false;
    }
    threadStarted_ = true;

    LOGI("ISO stream started — %d URBs in flight", pendingCount_.load());
    return true;
}

void UsbIsoStream::stop() {
    if (!running_.load(std::memory_order_acquire) && !threadStarted_)
        return;

    LOGI("Stopping ISO stream…");

    // 1. Signal the pipeline to stop accepting new submissions.
    running_.store(false, std::memory_order_release);

    // 2. Cancel all pending transfers. The cancellations are processed by
    //    libusb_handle_events() on the event thread; each fires the callback
    //    with LIBUSB_TRANSFER_CANCELLED, which decrements pendingCount_.
    for (int i = 0; i < NUM_TRANSFERS; i++) {
        if (transfers_[i]) {
            libusb_cancel_transfer(transfers_[i]);
        }
    }
    for (int i = 0; i < NUM_FEEDBACK_TRANSFERS; i++) {
        if (feedbackTransfers_[i]) {
            libusb_cancel_transfer(feedbackTransfers_[i]);
        }
    }

    // 3. Wait for all callbacks to confirm cancellation (max 500 ms).
    //    With the fixed onTransferComplete this should complete in one or two
    //    event-thread poll cycles (≤ 20 ms). The 500 ms cap is a last-resort
    //    safety net in case a kernel driver holds a transfer unexpectedly long.
    const int maxWaitMs = 500;
    int waitedMs = 0;
    while ((pendingCount_.load(std::memory_order_acquire) > 0 ||
            feedbackPending_.load(std::memory_order_acquire) > 0) && waitedMs < maxWaitMs) {
        struct timespec ts{0, 5'000'000L}; // 5 ms
        nanosleep(&ts, nullptr);
        waitedMs += 5;
    }

    if (pendingCount_.load(std::memory_order_acquire) > 0 ||
        feedbackPending_.load(std::memory_order_acquire) > 0) {
        LOGW("Timed out waiting for %d URBs to cancel — forcing thread exit",
             pendingCount_.load() + feedbackPending_.load());
    } else {
        LOGI("All URBs cancelled cleanly");
    }

    // 4. Tell the event thread to exit and wait for it to finish.
    eventThreadExit_.store(true, std::memory_order_release);
    if (threadStarted_) {
        pthread_join(eventThread_, nullptr);
        threadStarted_ = false;
        LOGI("USB event thread joined");
    }

    // 5. Flush the ring buffer so stale samples do not bleed into the next session.
    ringBuffer_.flush();

    // 6. Release all URB memory.
    freeTransfers();

    LOGI("ISO stream stopped");
}

int UsbIsoStream::pushPcm(const float *samples, int count) {
    return static_cast<int>(ringBuffer_.write(samples, static_cast<uint32_t>(count)));
}

void UsbIsoStream::flushRingBuffer() {
    // Throw away whatever audio was sitting in the ring buffer.
    // The isochronous pipeline keeps running and will naturally read zeros
    // (silence) until the DSP starts delivering fresh audio after the seek.
    // This is much cheaper than a full stop/start cycle and avoids the
    // audible gap that a teardown would create.
    ringBuffer_.flush();
    ringBuffer_.resetWriteCounter();
}

int64_t UsbIsoStream::getPlaybackPositionUs(int channelCount, int sampleRate) const {
    if (channelCount <= 0 || sampleRate <= 0) return -1LL;

    if (ringBuffer_.totalWritten() == 0) return -1LL;

    // Only real audio the USB pipeline has pulled out of the ring buffer counts.
    // Prefilled silence, underrun padding and samples discarded by a flush are excluded,
    // so the estimate can never run ahead of what was actually sent to the DAC.
    const int64_t consumedFrames = static_cast<int64_t>(ringBuffer_.totalRead()) / channelCount;
    return consumedFrames * 1000000LL / sampleRate;
}

int UsbIsoStream::freeSamples() const {
    return static_cast<int>(ringBuffer_.freeSpace());
}

int UsbIsoStream::bufferedSamples() const {
    return static_cast<int>(ringBuffer_.available());
}
