#include "felicity_usb_dac.h"
#include "uac_parser.h"
#include "uac_negotiator.h"
#include "usb_iso_stream.h"

#include <atomic>
#include <algorithm>
#include <mutex>
#include <vector>

static const int audio_interfaces[] = {USB_AUDIO_CONTROL_INTERFACE, USB_AUDIO_STREAMING_INTERFACE};

// These globals live for the duration of a single DAC session.
// They are cleared by nativeReleaseUsb so stale state is always detectable.
static libusb_context *g_usb_ctx = nullptr;
static libusb_device_handle *g_usb_handle = nullptr;

// Replaced single int with a bitmask so we can selectively claim and release interfaces.
static uint32_t g_claimed_interfaces_mask = 0;

// Descriptor snapshot populated by nativeNegotiateFormat after the parser runs.
// Kept alive so re-negotiation (e.g. sample rate change) skips the parse step.
static UacDeviceInfo g_device_info{};
static bool g_device_info_valid = false;

// The active ISO stream — created by nativeStartStream, destroyed by nativeStopStream.
// Using a pointer so its constructor does not run at static-init time.
static UsbIsoStream *g_iso_stream = nullptr;

// Serialises every access to g_iso_stream. The main thread (device attach/detach) and the
// playback thread (push/start/stop) both reach it, and a stop() deletes the object.
static std::mutex g_stream_mutex;

/**
 * Atomic flag that gates PCM pushes so the DSP thread never feeds audio into
 * a stream that hasn't finished spinning up its URBs.  It is set to true only
 * after nativeStartStream() has successfully submitted all isochronous transfers
 * and the USB event thread is running.  Without this guard the DSP can flood the
 * log with "ISO stream not running" errors during the brief window between
 * negotiation and the actual stream start — a window that widens significantly
 * on slower DACs like the HiBy FC3 and Fiio K3.
 */
static std::atomic<bool> g_iso_stream_ready{false};

// The sample rate last negotiated with the DAC.  nativeStartStream() reads this to
// tell the isochronous stream how many audio frames belong in each 125 µs USB
// microframe.  Stored separately from the alt-setting because UacAltSetting only
// carries *supported* rates, not the one we actually programmed.
static int g_negotiated_sample_rate = 0;

/**
 * Sticky flag: the DAC was unplugged (a URB reported NO_DEVICE). It survives the stream
 * object being torn down so the Kotlin side can still observe it, and is cleared only when a
 * new device session is opened or released.
 */
static std::atomic<bool> g_device_lost{false};

/**
 * Index into g_device_info.altSettings[] of the alt-setting that was last activated by
 * uac_negotiate_format(). nativeStartStream() uses this to open the isochronous stream
 * with the exact endpoint address and packet parameters that match the negotiated format.
 *
 * Storing -1 here means "no format has been negotiated yet" — nativeStartStream() will
 * refuse to run in that state rather than silently picking the wrong alt-setting.
 */
static int g_active_alt_idx = -1;

/**
 * Snapshot of the most recent successful format negotiation.  When the audio engine
 * pauses and resumes (or transitions between tracks that share the same sample rate),
 * we reuse the cached alt-setting instead of hitting the DAC with another
 * libusb_set_interface_alt_setting() handshake.  This avoids transient "Entity not
 * found" errors some DACs return when asked to re-activate an already-active
 * alt-setting, and it makes pause/resume effectively instant.
 */
static int g_cached_sample_rate = 0;
static int g_cached_bit_depth = 0;
static int g_cached_channels = 0;

/**
 * True while the AS interface sits on a streaming alt-setting. It is false after the interface
 * has been parked on Alt 0 (stream stopped / released), which forces the next start to run a
 * full Alt 0 → clock → alt-setting negotiation instead of reusing the cache.
 */
static bool g_as_interface_active = false;

/**
 * Parks the playback AS interface on Alt 0 (zero bandwidth) so the DAC resets its streaming
 * FIFO and the next activation starts from a clean state.
 *
 * Must only be called once the ISO stream has been stopped (all URBs cancelled and the event
 * thread joined) — never while isochronous URBs are in flight.
 */
static void park_as_interface_alt0() {
    if (g_usb_handle == nullptr || !g_device_info_valid || g_active_alt_idx < 0 ||
        g_active_alt_idx >= g_device_info.altSettingCount || !g_as_interface_active) {
        return;
    }
    g_as_interface_active = false;

    const int iface = g_device_info.altSettings[g_active_alt_idx].asInterfaceNumber;
    const int ret = libusb_set_interface_alt_setting(g_usb_handle, iface, 0);
    if (ret == LIBUSB_SUCCESS) {
        LOGI("AS interface %d parked on Alt 0", iface);
    } else if (ret == LIBUSB_ERROR_NO_DEVICE) {
        LOGD("AS interface %d not parked — DAC is gone", iface);
    } else {
        LOGW("Could not park AS interface %d on Alt 0: %s", iface,
             libusb_strerror((libusb_error) ret));
    }
}

/**
 * Attempts to detach a kernel driver from the given interface, if one is attached.
 * On Android, the kernel sometimes binds a dummy driver to USB audio endpoints; we
 * must evict it before libusb can claim the interface for user-space use.
 *
 * Returns true when user-space has free access to the interface.
 */
static bool detach_kernel_driver_if_needed(libusb_device_handle *handle, int iface) {
    int active = libusb_kernel_driver_active(handle, iface);

    if (active == 0) {
        LOGD("No kernel driver on interface %d", iface);
        return true;
    }
    if (active == LIBUSB_ERROR_NOT_SUPPORTED) {
        // Android reports NOT_SUPPORTED for interfaces already in user-space.
        LOGD("libusb_kernel_driver_active NOT_SUPPORTED on interface %d — treating as no driver",
             iface);
        return true;
    }
    if (active < 0) {
        LOGE("Could not query kernel driver on interface %d: %s",
             iface, libusb_strerror((libusb_error) active));
        return false;
    }

    LOGI("Detaching kernel driver from interface %d…", iface);
    int ret = libusb_detach_kernel_driver(handle, iface);
    if (ret == 0 || ret == LIBUSB_ERROR_NOT_FOUND) {
        LOGI("Kernel driver detached from interface %d", iface);
        return true;
    }
    LOGE("Failed to detach kernel driver from interface %d: %s",
         iface, libusb_strerror((libusb_error) ret));
    return false;
}

extern "C"
{

JNIEXPORT jboolean JNICALL
Java_app_simple_felicity_engine_usb_UsbDacDriver_nativeInitUsb(
        JNIEnv * /*env*/, jobject /*thiz*/,
        jint fileDescriptor, jint vendorId, jint productId) {

    LOGI("nativeInitUsb — FD=%d VID=0x%04X PID=0x%04X", fileDescriptor, vendorId, productId);

    // Release any leftover session before starting fresh.
    if (g_usb_ctx != nullptr) {
        LOGW("Previous libusb context still open — releasing before re-init");
        if (g_usb_handle != nullptr) {
            if (g_claimed_interfaces_mask != 0) {
                for (int i = 31; i >= 0; i--) {
                    if (g_claimed_interfaces_mask & (1U << i)) {
                        libusb_release_interface(g_usb_handle, i);
                    }
                }
                g_claimed_interfaces_mask = 0;
            }
            libusb_close(g_usb_handle);
            g_usb_handle = nullptr;
        }

        libusb_exit(g_usb_ctx);
        g_usb_ctx = nullptr;
    }
    g_device_info_valid = false;
    g_active_alt_idx = -1;
    g_negotiated_sample_rate = 0;
    g_device_lost.store(false, std::memory_order_release);
    g_as_interface_active = false;
    g_iso_stream_ready.store(false, std::memory_order_release);
    g_cached_sample_rate = 0;
    g_cached_bit_depth = 0;
    g_cached_channels = 0;

    // --- CRITICAL FIX FOR ANDROID SELINUX ---
    // Prevent libusb from scanning the device tree, which is blocked by Android.
    libusb_set_option(nullptr, LIBUSB_OPTION_NO_DEVICE_DISCOVERY);

    // Initialize libusb context.
    int ret = libusb_init(&g_usb_ctx);
    if (ret != LIBUSB_SUCCESS) {
        LOGE("libusb_init failed: %s", libusb_strerror((libusb_error) ret));
        return JNI_FALSE;
    }
    LOGI("libusb context initialized");

    // Wrap the Android FD — avoids needing /dev/bus/usb enumeration.
    ret = libusb_wrap_sys_device(g_usb_ctx,
                                 static_cast<intptr_t>(fileDescriptor),
                                 &g_usb_handle);
    if (ret != LIBUSB_SUCCESS || g_usb_handle == nullptr) {
        LOGE("libusb_wrap_sys_device failed: %s", libusb_strerror((libusb_error) ret));
        libusb_exit(g_usb_ctx);
        g_usb_ctx = nullptr;
        return JNI_FALSE;
    }
    LOGI("libusb handle wrapped from FD=%d", fileDescriptor);

    // Extract the physical device pointer from our open handle
    libusb_device *device = libusb_get_device(g_usb_handle);

    // Get the active configuration to see how many interfaces this DAC actually has
    libusb_config_descriptor *config = nullptr;
    ret = libusb_get_active_config_descriptor(device, &config);

    if (ret != LIBUSB_SUCCESS || config == nullptr) {
        LOGE("Failed to get config descriptor: %s", libusb_strerror((libusb_error) ret));
        libusb_close(g_usb_handle);
        g_usb_handle = nullptr;
        libusb_exit(g_usb_ctx);
        g_usb_ctx = nullptr;
        return JNI_FALSE;
    }

    int num_interfaces = config->bNumInterfaces;
    LOGI("Device has %d interfaces. Selectively detaching and claiming audio paths...",
         num_interfaces);

    // --- FIX FOR COMPOSITE HEADSET DACS ---
    for (int i = 0; i < num_interfaces; i++) {
        const libusb_interface *iface = &config->interface[i];
        if (iface->num_altsetting == 0)
            continue;

        const libusb_interface_descriptor *desc = &iface->altsetting[0];

        // Skip non-audio interfaces (like HID / Media Control buttons)
        if (desc->bInterfaceClass != LIBUSB_CLASS_AUDIO) {
            LOGD("Skipping interface %d (Class %d) — Not USB Audio", i, desc->bInterfaceClass);
            continue;
        }

        // Safely skip Capture/Microphone interfaces
        bool is_capture_only = false;
        if (desc->bInterfaceSubClass == 2) { // 2 = AUDIOSTREAMING
            bool has_playback = false;
            bool has_capture = false;

            for (int j = 0; j < iface->num_altsetting; j++) {
                const libusb_interface_descriptor *alt = &iface->altsetting[j];
                for (int k = 0; k < alt->bNumEndpoints; k++) {
                    // Endpoint directions: 0x80 bit 0 = OUT (Playback), 1 = IN (Capture)
                    if ((alt->endpoint[k].bEndpointAddress & 0x80) == 0) {
                        LOGD("Interface %d alt %d has OUT endpoint 0x%02X — marking as Playback",
                             i, alt->bAlternateSetting, alt->endpoint[k].bEndpointAddress);
                        has_playback = true;
                    } else {
                        LOGD("Interface %d alt %d has IN endpoint 0x%02X — marking as Capture",
                             i, alt->bAlternateSetting, alt->endpoint[k].bEndpointAddress);
                        has_capture = true;
                    }
                }
            }
            if (has_capture && !has_playback) {
                is_capture_only = true;
            }
        }

        if (is_capture_only) {
            LOGI("Skipping interface %d — Capture/Microphone path", i);
            continue;
        }

        // If it's a playback or control interface, claim it safely.
        if (!detach_kernel_driver_if_needed(g_usb_handle, i)) {
            LOGW("Could not detach kernel driver from interface %d — claiming anyway", i);
        }

        ret = libusb_claim_interface(g_usb_handle, i);
        if (ret != LIBUSB_SUCCESS) {
            LOGE("Failed to claim interface %d: %s", i, libusb_strerror((libusb_error) ret));
        } else {
            LOGI("Interface %d claimed successfully", i);
            g_claimed_interfaces_mask |= (1U << i);

            // A DAC left streaming by a previous process (or a crash) must start from a known
            // idle state, so park every claimed AudioStreaming interface on Alt 0.
            if (desc->bInterfaceSubClass == 2) {
                const int parkRet = libusb_set_interface_alt_setting(g_usb_handle, i, 0);
                if (parkRet == LIBUSB_SUCCESS) {
                    LOGI("AS interface %d parked on Alt 0 at init", i);
                } else {
                    LOGW("Could not park AS interface %d on Alt 0 at init: %s", i,
                         libusb_strerror((libusb_error) parkRet));
                }
            }
        }
    }

    // Free the config descriptor since we are done with it
    libusb_free_config_descriptor(config);

    LOGI("USB DAC initialized — VID=0x%04X PID=0x%04X", vendorId, productId);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_app_simple_felicity_engine_usb_UsbDacDriver_nativeNegotiateFormat(
        JNIEnv * /*env*/, jobject /*thiz*/,
        jint sampleRate, jint bitDepth, jint channels) {

    if (g_usb_handle == nullptr) {
        LOGE("nativeNegotiateFormat called but no device is open");
        return JNI_FALSE;
    }

    LOGI("nativeNegotiateFormat — %d Hz / %d-bit / %d ch", sampleRate, bitDepth, channels);

    // Parse descriptors once per device session.
    if (!g_device_info_valid) {
        if (!uac_parse_device(g_usb_handle, &g_device_info)) {
            LOGE("Descriptor parse failed — cannot negotiate format");
            return JNI_FALSE;
        }

        // Keep the endpoint filter as a fail-safe in case uac_parse_device
        // aggressively grabs endpoints from unclaimed interfaces.
        int playbackSettingCount = 0;
        for (int i = 0; i < g_device_info.altSettingCount; i++) {
            uint8_t epAddr = g_device_info.altSettings[i].endpointAddress;

            if (epAddr != 0 && (epAddr & 0x80) == 0) {
                if (playbackSettingCount != i) {
                    g_device_info.altSettings[playbackSettingCount] = g_device_info.altSettings[i];
                }
                playbackSettingCount++;
            } else {
                LOGD("Filtering out capture/endpoint-less alt-setting index %d (endpoint=0x%02X)",
                     i, epAddr);
            }
        }

        g_device_info.altSettingCount = playbackSettingCount;

        if (g_device_info.altSettingCount == 0) {
            LOGE("Sanitization error: No valid OUT/Playback interfaces found.");
            return JNI_FALSE;
        }

        // Correct the device-level asInterfaceNumber to match the remaining
        // playback alt-settings.  The parser naively stores the *last* AS
        // interface it encounters, which is wrong for DACs that expose
        // separate playback and capture AudioStreaming interfaces (e.g.
        // HiBy FC3 where playback is on interface 1 but capture is on
        // interface 2).  Since we just filtered out all capture alt-settings,
        // every remaining entry points at the playback AS interface.
        if (g_device_info.altSettingCount > 0) {
            g_device_info.asInterfaceNumber =
                    g_device_info.altSettings[0].asInterfaceNumber;
            LOGD("Corrected asInterfaceNumber to %d based on filtered alt-settings",
                 g_device_info.asInterfaceNumber);
        }

        g_device_info_valid = true;
    }

    // Smart re-negotiation: if the requested format exactly matches the last
    // successful negotiation, skip the USB handshake entirely.  Some DACs
    // (notably the HiBy FC3) return "Entity not found" when asked to
    // re-activate an already-active alt-setting via libusb_set_interface_alt_setting.
    // Reusing the cached state avoids that error and makes pause/resume gapless.
    if (g_active_alt_idx >= 0 && g_as_interface_active && g_cached_sample_rate == sampleRate &&
        g_cached_bit_depth == bitDepth && g_cached_channels == channels) {
        LOGI("Format unchanged (%d Hz / %d-bit / %d ch) — reusing cached alt-setting %d",
             sampleRate, bitDepth, channels, g_active_alt_idx);
        return JNI_TRUE;
    }

    UacFormatRequest req{};
    req.sampleRate = static_cast<uint32_t>(sampleRate);
    req.bitDepth = static_cast<uint8_t>(bitDepth);
    req.channels = static_cast<uint8_t>(channels);

    uint32_t streamRate = req.sampleRate;
    const int chosenIdx = uac_negotiate_format(g_usb_handle, &g_device_info, req, &streamRate);
    if (chosenIdx >= 0) {
        g_active_alt_idx = chosenIdx;
        g_as_interface_active = true;
        // The cache is keyed on the requested (track) rate so a repeat request still hits it;
        // the stream rate may be a promoted one (see adaptive_fractional_quirk).
        g_negotiated_sample_rate = static_cast<int>(streamRate);
        g_cached_sample_rate = sampleRate;
        g_cached_bit_depth = bitDepth;
        g_cached_channels = channels;
        uac_set_volume(g_usb_handle, &g_device_info, /*0 dB in Q8.8 =*/0x0000);
    } else {
        LOGE("Format negotiation failed — DAC cannot stream at %d Hz / %d-bit / %d ch. "
             "Check that the requested format is supported and the DAC is still connected.",
             sampleRate, bitDepth, channels);
    }
    return chosenIdx >= 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_app_simple_felicity_engine_usb_UsbDacDriver_nativeReleaseUsb(
        JNIEnv * /*env*/, jobject /*thiz*/) {

    LOGI("nativeReleaseUsb — tearing down USB DAC session");

    // Clear the ready flag before touching the stream so any concurrent
    // PCM pushes bail out immediately.
    g_iso_stream_ready.store(false, std::memory_order_release);

    std::lock_guard<std::mutex> lock(g_stream_mutex);

    // Phase 5 teardown: stop the ISO stream and cancel all pending transfers
    if (g_iso_stream != nullptr) {
        g_iso_stream->stop();
        delete g_iso_stream;
        g_iso_stream = nullptr;
        LOGI("ISO stream torn down");
    }

    // The stream is gone, so it is now safe to idle the interface before releasing it.
    park_as_interface_alt0();
    if (g_usb_handle != nullptr) {
        if (g_claimed_interfaces_mask != 0) {
            // Loop backwards over all possible interface indices
            for (int i = 31; i >= 0; i--) {
                if (g_claimed_interfaces_mask & (1U << i)) {
                    libusb_release_interface(g_usb_handle, i);
                }
            }
            g_claimed_interfaces_mask = 0;
            LOGD("USB interfaces released");
        }
        libusb_close(g_usb_handle);
        g_usb_handle = nullptr;
        LOGI("libusb device handle closed");
    }

    if (g_usb_ctx != nullptr) {
        libusb_exit(g_usb_ctx);
        g_usb_ctx = nullptr;
        LOGI("libusb context destroyed");
    }

    g_device_info_valid = false;
    g_active_alt_idx = -1;
    g_negotiated_sample_rate = 0;
    g_device_lost.store(false, std::memory_order_release);
    g_as_interface_active = false;
    g_iso_stream_ready.store(false, std::memory_order_release);
    g_cached_sample_rate = 0;
    g_cached_bit_depth = 0;
    g_cached_channels = 0;
}

JNIEXPORT jboolean JNICALL
Java_app_simple_felicity_engine_usb_UsbDacDriver_nativeStartStream(
        JNIEnv * /*env*/, jobject /*thiz*/) {

    if (g_device_lost.load(std::memory_order_acquire)) {
        LOGW("nativeStartStream called but the USB DAC has been disconnected");
        return JNI_FALSE;
    }
    if (g_usb_handle == nullptr) {
        LOGE("nativeStartStream called but no USB device is open");
        return JNI_FALSE;
    }
    if (!g_device_info_valid || g_device_info.altSettingCount == 0) {
        LOGE("nativeStartStream called before format negotiation completed");
        return JNI_FALSE;
    }
    if (g_active_alt_idx < 0 || g_active_alt_idx >= g_device_info.altSettingCount) {
        LOGE("nativeStartStream called but no alt-setting has been negotiated yet");
        return JNI_FALSE;
    }

    std::lock_guard<std::mutex> lock(g_stream_mutex);

    if (g_iso_stream != nullptr) {
        g_iso_stream_ready.store(false, std::memory_order_release);
        g_iso_stream->stop();
        if (g_iso_stream->isDeviceLost())
            g_device_lost.store(true, std::memory_order_release);
        delete g_iso_stream;
        g_iso_stream = nullptr;
        if (g_device_lost.load(std::memory_order_acquire)) {
            LOGW("nativeStartStream aborted — the previous stream lost its device");
            return JNI_FALSE;
        }
        park_as_interface_alt0();
    }

    // Kotlin can stop and start the stream without renegotiating (pause/resume, seeks). The
    // stop parked the interface on Alt 0, so redo Alt 0 → clock → alt-setting before any URB
    // is submitted.
    if (!g_as_interface_active) {
        UacFormatRequest req{};
        req.sampleRate = static_cast<uint32_t>(g_cached_sample_rate);
        req.bitDepth = static_cast<uint8_t>(g_cached_bit_depth);
        req.channels = static_cast<uint8_t>(g_cached_channels);

        uint32_t streamRate = req.sampleRate;
        LOGI("nativeStartStream — AS interface idle, re-activating %u Hz / %d-bit / %d ch",
             req.sampleRate, req.bitDepth, req.channels);
        const int idx = uac_negotiate_format(g_usb_handle, &g_device_info, req, &streamRate);
        if (idx < 0) {
            LOGE("nativeStartStream — failed to re-activate the streaming alt-setting");
            return JNI_FALSE;
        }
        g_active_alt_idx = idx;
        g_as_interface_active = true;
        if (static_cast<int>(streamRate) != g_negotiated_sample_rate) {
            // The sink was built around the old rate, so playing at a different one would
            // be audibly wrong.
            LOGE("nativeStartStream — DAC now runs at %u Hz but the sink expects %d Hz",
                 streamRate, g_negotiated_sample_rate);
            park_as_interface_alt0();
            return JNI_FALSE;
        }
    }

    // Determine physical USB bus speed to calculate accurate frame intervals
    libusb_device *dev = libusb_get_device(g_usb_handle);
    int device_speed = libusb_get_device_speed(dev);

    const char *speed_desc = (device_speed == LIBUSB_SPEED_FULL) ? "Full Speed (1ms)" :
                             (device_speed >= LIBUSB_SPEED_HIGH) ? "High Speed (125µs)" :
                             "Unknown (will be inferred)";

    const UacAltSetting &chosen = g_device_info.altSettings[g_active_alt_idx];
    LOGI("Starting stream with negotiated alt-setting %d (endpoint=0x%02X, subslot=%d, bits=%d, rate=%d Hz) via %s",
         chosen.bAlternateSetting, chosen.endpointAddress,
         chosen.bSubslotSize, chosen.bBitResolution, g_negotiated_sample_rate, speed_desc);

    g_iso_stream = new UsbIsoStream();

    const bool ok = g_iso_stream->start(
            g_usb_ctx, g_usb_handle, chosen,
            chosen.bSubslotSize, chosen.bBitResolution, g_negotiated_sample_rate, device_speed,
            g_device_info.uacVersion, g_device_info.bcdUSB);

    if (!ok) {
        if (g_iso_stream->isDeviceLost())
            g_device_lost.store(true, std::memory_order_release);
        delete g_iso_stream;
        g_iso_stream = nullptr;
        LOGE("Failed to start isochronous stream");
        return JNI_FALSE;
    }

    // Mark the stream as fully ready only after URBs are in flight.
    g_iso_stream_ready.store(true, std::memory_order_release);

    LOGI("Isochronous USB audio stream started");
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_app_simple_felicity_engine_usb_UsbDacDriver_nativeStopStream(
        JNIEnv * /*env*/, jobject /*thiz*/) {

    // Clear the ready flag first so any in-flight PCM pushes bail out
    // immediately instead of racing with the teardown below.
    g_iso_stream_ready.store(false, std::memory_order_release);

    std::lock_guard<std::mutex> lock(g_stream_mutex);

    if (g_iso_stream != nullptr) {
        LOGI("nativeStopStream — halting isochronous pipeline");
        g_iso_stream->stop();
        delete g_iso_stream;
        g_iso_stream = nullptr;
        LOGI("Isochronous USB audio stream stopped");
    }

    // Idle the interface even when no stream was running (e.g. right after a negotiation
    // that was never followed by playback), so the next activation always goes via Alt 0.
    park_as_interface_alt0();
}

JNIEXPORT jint JNICALL
Java_app_simple_felicity_engine_usb_UsbDacDriver_nativePushPcm(
        JNIEnv *env, jobject /*thiz*/,
        jfloatArray samples, jint offset, jint count) {

    // Use the atomic ready flag as the primary gate.  This is more precise
    // than checking g_iso_stream->isRunning() because it guarantees the
    // stream object exists AND all URBs are in flight.  Dropping PCM frames
    // here is harmless — the ring buffer will fill once the DSP restarts
    // after the stream comes online, and logging every dropped frame at
    // ERROR level (as we used to) flooded logcat on slower DACs.
    if (!g_iso_stream_ready.load(std::memory_order_acquire)) {
        return 0;
    }

    if (count <= 0 || offset < 0) {
        return 0;
    }

    std::lock_guard<std::mutex> lock(g_stream_mutex);
    if (g_iso_stream == nullptr || !g_iso_stream_ready.load(std::memory_order_acquire)) {
        return 0;
    }

    // Copy only the slice being pushed. GetFloatArrayElements would copy the entire
    // (multi-hundred-KB) scratch array on every push.
    constexpr int kChunk = 4096;
    float chunk[kChunk];
    int total = 0;
    while (total < count) {
        const int n = std::min(kChunk, count - total);
        env->GetFloatArrayRegion(samples, offset + total, n, chunk);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            LOGE("Failed to read float array region");
            break;
        }
        const int written = g_iso_stream->pushPcm(chunk, n);
        total += written;
        if (written < n) break; // ring buffer full
    }
    return total;
}

JNIEXPORT void JNICALL
Java_app_simple_felicity_engine_usb_UsbDacDriver_nativeFlushStream(
        JNIEnv * /*env*/, jobject /*thiz*/) {

    std::lock_guard<std::mutex> lock(g_stream_mutex);
    if (!g_iso_stream_ready.load(std::memory_order_acquire) || g_iso_stream == nullptr) {
        LOGD("nativeFlushStream — stream not running, nothing to flush");
        return;
    }

    g_iso_stream->flushRingBuffer();
    LOGD("nativeFlushStream — ring buffer cleared after seek");
}

JNIEXPORT void JNICALL
Java_app_simple_felicity_engine_usb_UsbDacDriver_nativeSetMuted(
        JNIEnv * /*env*/, jobject /*thiz*/,
        jboolean muted) {

    std::lock_guard<std::mutex> lock(g_stream_mutex);
    if (!g_iso_stream_ready.load(std::memory_order_acquire) || g_iso_stream == nullptr) {
        LOGD("nativeSetMuted(%s) — stream not running, ignoring",
             muted == JNI_TRUE ? "true" : "false");
        return;
    }

    g_iso_stream->setMuted(muted == JNI_TRUE);
    LOGD("nativeSetMuted — stream %s", muted == JNI_TRUE ? "muted (pipeline kept alive)" : "unmuted");
}

JNIEXPORT jboolean JNICALL
Java_app_simple_felicity_engine_usb_UsbDacDriver_nativeSetVolume(
        JNIEnv * /*env*/, jobject /*thiz*/,
        jshort volumeDb256) {

    if (g_usb_handle == nullptr || !g_device_info_valid) {
        LOGD("nativeSetVolume — no active DAC to set volume on, ignoring");
        return JNI_FALSE;
    }

    LOGI("nativeSetVolume — pushing %d/256 dB (≈ %.1f dB) to DAC",
         volumeDb256, static_cast<float>(volumeDb256) / 256.0f);
    return uac_set_volume(g_usb_handle, &g_device_info, static_cast<int16_t>(volumeDb256))
           ? JNI_TRUE : JNI_FALSE;
}

/**
 * Returns the estimated playback position for the active USB DAC stream in
 * microseconds. Delegates to [UsbIsoStream::getPlaybackPositionUs] which
 * computes the position from the ring buffer's write counter and current fill.
 *
 * @param env          JNI environment pointer.
 * @param thiz         Calling object (unused).
 * @param channelCount Number of interleaved output channels.
 * @param sampleRate   Negotiated sample rate in Hz.
 * @return Position in microseconds, or -1 if the stream is not running.
 */
JNIEXPORT jlong JNICALL
Java_app_simple_felicity_engine_usb_UsbDacDriver_nativeGetPlaybackPositionUs(
        JNIEnv * /*env*/, jobject /*thiz*/,
        jint channelCount, jint sampleRate) {

    std::lock_guard<std::mutex> lock(g_stream_mutex);
    if (g_iso_stream == nullptr || !g_iso_stream->isRunning()) {
        return -1L;
    }
    return static_cast<jlong>(
            g_iso_stream->getPlaybackPositionUs(
                    static_cast<int>(channelCount),
                    static_cast<int>(sampleRate)));
}

/**
 * Returns how many interleaved float samples the ring buffer can accept right now,
 * or -1 when the stream is not running. The Kotlin sink uses this for backpressure.
 */
JNIEXPORT jint JNICALL
Java_app_simple_felicity_engine_usb_UsbDacDriver_nativeGetFreeSamples(
        JNIEnv * /*env*/, jobject /*thiz*/) {

    std::lock_guard<std::mutex> lock(g_stream_mutex);
    if (g_iso_stream != nullptr && g_iso_stream->isDeviceLost())
        g_device_lost.store(true, std::memory_order_release);
    if (g_device_lost.load(std::memory_order_acquire) ||
        !g_iso_stream_ready.load(std::memory_order_acquire) || g_iso_stream == nullptr) {
        return -1;
    }
    return g_iso_stream->freeSamples();
}

/**
 * Returns true once the isochronous stream has reported that the DAC was unplugged.
 * Sticky until the USB session is released or re-initialised.
 */
JNIEXPORT jboolean JNICALL
Java_app_simple_felicity_engine_usb_UsbDacDriver_nativeIsDeviceLost(
        JNIEnv * /*env*/, jobject /*thiz*/) {

    if (g_device_lost.load(std::memory_order_acquire))
        return JNI_TRUE;

    std::lock_guard<std::mutex> lock(g_stream_mutex);
    if (g_iso_stream != nullptr && g_iso_stream->isDeviceLost()) {
        g_device_lost.store(true, std::memory_order_release);
        return JNI_TRUE;
    }
    return JNI_FALSE;
}

/**
 * Returns the sample rate the DAC was actually programmed to by the last negotiation, or 0
 * when none. It differs from the track rate only when the adaptive-endpoint quirk promoted
 * it, in which case the caller must resample before pushing PCM.
 */
JNIEXPORT jint JNICALL
Java_app_simple_felicity_engine_usb_UsbDacDriver_nativeGetNegotiatedSampleRate(
        JNIEnv * /*env*/, jobject /*thiz*/) {

    return static_cast<jint>(g_negotiated_sample_rate);
}

/**
 * Returns every sample rate the connected DAC advertises for playback, sorted and
 * deduplicated. UAC1 alt-settings carry discrete lists or a min/max/step range; those are
 * expanded into concrete rates (bounded to keep the array small). UAC2 keeps its rate on a
 * Clock Source entity that is not enumerated in descriptors, so the list is empty unless a
 * rate was already negotiated, in which case that rate is returned as the only entry.
 */
JNIEXPORT jintArray JNICALL
Java_app_simple_felicity_engine_usb_UsbDacDriver_nativeGetSupportedSampleRates(
        JNIEnv *env, jobject /*thiz*/) {

    std::vector<int32_t> rates;
    {
        std::lock_guard<std::mutex> lock(g_stream_mutex);
        if (g_device_info_valid) {
            for (int i = 0; i < g_device_info.altSettingCount; ++i) {
                const UacAltSetting &alt = g_device_info.altSettings[i];
                if (alt.bSamFreqType == 0 && alt.sampleRateCount >= 3) {
                    const int32_t minRate = static_cast<int32_t>(alt.sampleRates[0]);
                    const int32_t maxRate = static_cast<int32_t>(alt.sampleRates[1]);
                    const int32_t step = static_cast<int32_t>(alt.sampleRates[2]);
                    if (minRate <= 0 || maxRate < minRate || step <= 0) continue;
                    for (int64_t r = minRate; r <= maxRate && rates.size() < 64; r += step) {
                        rates.push_back(static_cast<int32_t>(r));
                    }
                } else {
                    for (int j = 0; j < alt.sampleRateCount; ++j) {
                        const uint32_t rate = alt.sampleRates[j];
                        if (rate > 0) rates.push_back(static_cast<int32_t>(rate));
                    }
                }
            }
        }
        if (rates.empty() && g_negotiated_sample_rate > 0) {
            rates.push_back(g_negotiated_sample_rate);
        }
    }

    std::sort(rates.begin(), rates.end());
    rates.erase(std::unique(rates.begin(), rates.end()), rates.end());

    jintArray result = env->NewIntArray(static_cast<jsize>(rates.size()));
    if (result != nullptr && !rates.empty()) {
        env->SetIntArrayRegion(result, 0, static_cast<jsize>(rates.size()), rates.data());
    }
    return result;
}

/**
 * Returns how many interleaved float samples are queued in the ring buffer waiting
 * to be sent over USB, or 0 when the stream is not running.
 */
JNIEXPORT jint JNICALL
Java_app_simple_felicity_engine_usb_UsbDacDriver_nativeGetBufferedSamples(
        JNIEnv * /*env*/, jobject /*thiz*/) {

    std::lock_guard<std::mutex> lock(g_stream_mutex);
    if (!g_iso_stream_ready.load(std::memory_order_acquire) || g_iso_stream == nullptr) {
        return 0;
    }
    return g_iso_stream->bufferedSamples();
}

} // extern "C"