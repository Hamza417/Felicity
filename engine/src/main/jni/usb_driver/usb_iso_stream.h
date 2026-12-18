#pragma once

#include "usb_ring_buffer.h"
#include "uac_descriptors.h"

#include <libusb.h>
#include <pthread.h>
#include <atomic>
#include <cstdint>

/**
 * Manages the full isochronous USB audio output pipeline.
 *
 * Responsibilities:
 *   - Holds a pool of pre-allocated [libusb_transfer] URBs.
 *   - Runs a dedicated high-priority pthread that calls libusb_handle_events()
 *     in a tight loop, which in turn fires the URB completion callbacks.
 *   - In each callback, drains fresh PCM from [ringBuffer], converts it from
 *     float to the DAC's native PCM format, refills the URB, and resubmits it.
 *   - On underrun (ring buffer momentarily empty) silently pads with zeros so
 *     the USB stream never collapses.
 *
 * Thread model:
 *   - DSP thread   → calls [pushPcm]  (ring buffer writer, only producer)
 *   - USB thread   → fires callbacks  (ring buffer reader, only consumer)
 *   - Kotlin thread → calls [start] / [stop]
 *
 * @author Hamza417
 */
class UsbIsoStream {
public:
    /**
     * Upper bound of URBs kept in flight. The actual count is chosen per stream in
     * [start] so the pipeline covers [PIPELINE_TARGET_MS] regardless of bus speed.
     */
    static constexpr int MAX_TRANSFERS = 32;

    /** Isochronous packets bundled inside each URB. */
    static constexpr int PACKETS_PER_URB = 32;

    /**
     * How much audio the in-flight URB pipeline should cover. A fixed 16 URBs of 32 packets
     * only covered 64 ms at high speed, so a short scheduler stall on the USB event thread
     * starved the DAC. Sizing by time keeps the safety margin the same on full- and
     * high-speed buses.
     */
    static constexpr int PIPELINE_TARGET_MS = 96;

    UsbIsoStream();

    ~UsbIsoStream();

    /**
     * Allocates URBs sized for the given alt-setting, submits them, and spawns
     * the USB event thread. Must be called after format negotiation has completed.
     *
     * @param ctx            The libusb context (owned by the driver, not this class).
     * @param handle         The open libusb device handle.
     * @param alt            The chosen alt-setting (provides endpoint addr + maxPktSize).
     * @param subslotSize    Bytes per sample slot as negotiated (e.g. 3 for 24-bit).
     * @param bitResolution  Significant bits per sample (e.g. 24).
     * @param sampleRate     The negotiated sample rate in Hz (e.g. 44100, 96000).
     *                       Used to compute the exact frames-per-microframe so packets
     *                       are sized to match the audio clock rather than the maximum
     *                       endpoint bandwidth.
     * @return true if all URBs were submitted and the event thread started.
     */
    bool start(libusb_context *ctx, libusb_device_handle *handle, const UacAltSetting &alt,
               int subslotSize,
               int bitResolution, int sampleRate, int deviceSpeed, int uacVersion,
               uint16_t bcdUSB);

    /**
     * Cancels all pending transfers and joins the event thread.
     * Blocks until teardown is complete — safe to call from any thread.
     */
    void stop();

    /**
     * Clears all pending audio from the ring buffer without stopping the
     * isochronous USB pipeline. The stream keeps running and plays silence
     * until the DSP refills the buffer with fresh audio after a seek.
     *
     * Much cheaper than a full stop/start cycle and avoids the audible gap
     * that would otherwise happen on every ExoPlayer flush.
     */
    void flushRingBuffer();

    /**
     * Delivers interleaved float PCM samples from the DSP thread into the ring
     * buffer. Thread-safe (SPSC — only one producer, only one consumer).
     *
     * @param samples Pointer to interleaved float samples in [-1.0, 1.0].
     * @param count   Total number of floats (frames × channels).
     * @return Number of samples actually accepted (may be less if buffer is full).
     */
    int pushPcm(const float *samples, int count);

    /** True while streaming and the DAC is still attached. */
    bool isRunning() const {
        return running_.load(std::memory_order_acquire) &&
               !deviceLost_.load(std::memory_order_acquire);
    }

    /** True once any URB reported that the DAC is gone; stays set until the next start(). */
    bool isDeviceLost() const { return deviceLost_.load(std::memory_order_acquire); }

    /**
     * Estimates the playback position in microseconds based on how many samples
     * have been pushed into the ring buffer versus how many are still waiting
     * to be sent over USB.
     *
     * The position represents audio that has already left the ring buffer and
     * is either in-flight in a URB or already at the DAC's speaker output.
     * It intentionally does not attempt to account for the small USB pipeline
     * depth (a few ms) because that constant offset is negligible for seek/
     * progress display purposes and would require per-packet accounting.
     *
     * @param channelCount Number of interleaved channels (matches how samples were pushed).
     * @param sampleRate   Fallback rate; the stream's own negotiated rate is used when known,
     *                     because the ring buffer holds audio at that rate even when the host
     *                     resampled from a different track rate.
     * @return Estimated playback position in microseconds, or -1 if the stream
     *         has not yet produced any frames.
     */
    int64_t getPlaybackPositionUs(int channelCount, int sampleRate) const;

    /** Interleaved float samples the ring buffer can still accept right now. */
    int freeSamples() const;

    /** Interleaved float samples queued in the ring buffer, not yet sent over USB. */
    int bufferedSamples() const;

    /**
     * Called from the libusb transfer callback — not for external use.
     * Refills and resubmits the transfer, or decrements the pending count if
     * we are shutting down.
     */
    void onTransferComplete(libusb_transfer *transfer);

private:
    bool allocateTransfers(libusb_device_handle *handle,
                           uint8_t endpointAddr,
                           uint16_t maxPacketSize);

    void freeTransfers();

    void fillTransferBuffer(libusb_transfer *transfer);

    /**
     * Decides Full vs High Speed packet timing, inferring it from the descriptors when
     * libusb reports LIBUSB_SPEED_UNKNOWN. Requires subslotSize_, channels_ and sampleRate_.
     *
     * @return true for Full Speed (1000 packets/s), false for High Speed (8000 microframes/s).
     */
    bool resolveFullSpeed(const UacAltSetting &alt, int deviceSpeed, int uacVersion,
                          uint16_t bcdUSB);

    /** Logs once and flags the DAC as gone so no URB is resubmitted. */
    void markDeviceLost();

    void convertAndPack(const float *src, uint8_t *dst, int frames) const;

    static void *eventThreadEntry(void *arg);

    void eventThreadLoop();

    libusb_context *ctx_ = nullptr;
    libusb_transfer *transfers_[MAX_TRANSFERS]{};
    int numTransfers_ = 0;
    std::atomic<uint32_t> underrunPackets_{0};

    // Debug bisect: `adb shell setprop debug.felicity.usbtone 1` replaces the audio with a
    // 1 kHz sine generated here, to tell USB-layer problems from upstream ones.
    bool testTone_ = false;
    double tonePhase_ = 0.0;

    // Debug: `debug.felicity.usbpkts` overrides the packets-per-URB count (1..32).
    int packetsPerUrb_ = PACKETS_PER_URB;

    // Debug stats, logged every ~2 s from the event thread.
    int64_t statWindowStartNs_ = 0;
    int64_t statLastCompletionNs_ = 0;
    int64_t statMaxGapNs_ = 0;
    uint32_t statCompletions_ = 0;
    uint32_t statPacketErrors_ = 0;
    int statFirstPacketError_ = 0;
    UsbRingBuffer ringBuffer_;

    std::atomic<bool> running_{false};
    std::atomic<bool> eventThreadExit_{false};
    std::atomic<int> pendingCount_{0};

    /** Set when a URB reports LIBUSB_TRANSFER_NO_DEVICE; stops all resubmission. */
    std::atomic<bool> deviceLost_{false};

    pthread_t eventThread_{};
    bool threadStarted_ = false;

    int subslotSize_ = 2;
    int bitResolution_ = 16;
    uint16_t maxPacketSize_ = 0;
    int channels_ = 2;

    // Cache the physical bus speed divisor for the accumulator
    int packetsPerSecond_ = 8000; // Default to High Speed (UAC 2.0)
    int packetFraction_ = 0;

    /**
     * The sample rate negotiated with the DAC, used to calculate the exact number
     * of audio frames packed into each USB packet. Fractional rates (e.g. 44100 Hz)
     * are handled by the [packetFraction_] Bresenham accumulator.
     */
    int sampleRate_ = 0;

    // Debug: `debug.felicity.usbrjust=1` packs subslot=4 / bits=24 right-justified.
    bool rightJustify_ = false;

    int framesForCurrentPacket();

    // ---- Explicit feedback (asynchronous DACs) ----

    /** Feedback URBs kept in flight. The DAC's rate drifts slowly, so a small pool is plenty. */
    static constexpr int NUM_FEEDBACK_TRANSFERS = 4;
    static constexpr int PACKETS_PER_FEEDBACK_URB = 4;

    bool allocateFeedbackTransfers(libusb_device_handle *handle,
                                   uint8_t endpointAddr,
                                   uint16_t maxPacketSize);

    void freeFeedbackTransfers();

public:
    /**
     * Reads the newest valid rate report out of a completed feedback URB and resubmits it.
     * Called from the libusb transfer callback on the USB event thread, the same thread
     * that sizes the audio packets — not for external use.
     */
    void onFeedbackComplete(libusb_transfer *transfer);

private:
    libusb_transfer *feedbackTransfers_[NUM_FEEDBACK_TRANSFERS]{};
    std::atomic<int> feedbackPending_{0};

    bool useFeedback_ = false;

    /** Latest DAC-reported rate in samples per base unit (microframe / frame), Q16.16. 0 = none yet. */
    std::atomic<uint32_t> feedbackQ16_{0};

    /** Nominal samples per base unit in Q16.16, used to sanity-check feedback values. */
    uint32_t nominalQ16_ = 0;

    /** Fractional sample carry (low 16 bits) of the feedback-driven packet sizing. */
    uint32_t feedbackPhase_ = 0;

    /** log2 of the number of base units one packet spans (bInterval - 1 on high speed). */
    int packetShift_ = 0;
};
