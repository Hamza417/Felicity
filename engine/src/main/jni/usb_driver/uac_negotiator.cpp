#include "uac_negotiator.h"
#include "felicity_usb_dac.h"

#include <cstring>
#include <algorithm>
#include <cstdlib>
#include <climits>
#include <sys/system_properties.h>
#include <unistd.h>

// ------------------------------------------------------------------ //
//  UAC Control Transfer helpers
//  All UAC control requests are USB Control Transfers sent on endpoint 0.
//  The direction, type, and recipient bits are packed into bmRequestType.
// ------------------------------------------------------------------ //

/**
 * Sends a UAC SET_CUR control transfer to a unit/terminal/clock entity on the
 * Audio Control interface. This is how we program the DAC's sample rate, mute
 * state, and volume — think of it as writing a register on the hardware.
 *
 * @param handle          Open libusb device handle.
 * @param entityId        ID of the target AC entity (Feature Unit, Clock Source, …).
 * @param acInterfaceNum  The Audio Control interface number (usually 0).
 * @param controlSelector Which property to set (FU_CS_MUTE, UAC2_CS_SAM_FREQ_CONTROL, …).
 * @param channel         Channel number; 0 = master.
 * @param data            Payload bytes.
 * @param dataLen         Length of [data] in bytes.
 * @return true on success.
 */
static bool send_set_cur(libusb_device_handle *handle,
                         uint8_t entityId, uint8_t acInterfaceNum,
                         uint8_t controlSelector, uint8_t channel,
                         uint8_t *data, uint16_t dataLen) {
    // bmRequestType = 0x21: host-to-device | class | interface
    // wValue = (controlSelector << 8) | channel
    // wIndex = (entityId << 8) | interfaceNumber
    const int transferred = libusb_control_transfer(
            handle,
            /*bmRequestType=*/0x21,
            /*bRequest=*/UAC_SET_CUR,
            /*wValue=*/static_cast<uint16_t>((controlSelector << 8) | channel),
            /*wIndex=*/static_cast<uint16_t>((entityId << 8) | acInterfaceNum),
            data, dataLen,
            /*timeout_ms=*/1000);

    if (transferred < 0) {
        LOGE("SET_CUR failed (entity=%d cs=0x%02X): %s",
             entityId, controlSelector, libusb_strerror((libusb_error) transferred));
        return false;
    }
    return true;
}

/**
 * Sends a UAC GET_CUR control transfer and reads back the current value of a
 * property from an AC entity. Used to verify that SET_CUR was accepted.
 *
 * @return Number of bytes received, or a negative libusb error code.
 */
static int send_get_cur(libusb_device_handle *handle,
                        uint8_t entityId, uint8_t acInterfaceNum,
                        uint8_t controlSelector, uint8_t channel,
                        uint8_t *data, uint16_t dataLen) {
    // bmRequestType = 0xA1: device-to-host | class | interface
    return libusb_control_transfer(
            handle,
            /*bmRequestType=*/0xA1,
            /*bRequest=*/UAC_GET_CUR,
            /*wValue=*/static_cast<uint16_t>((controlSelector << 8) | channel),
            /*wIndex=*/static_cast<uint16_t>((entityId << 8) | acInterfaceNum),
            data, dataLen,
            /*timeout_ms=*/1000);
}

/**
 * UAC1-specific: sends SET_CUR for the sampling frequency directly to the
 * isochronous OUT endpoint rather than to an AC entity.
 *
 * UAC1 §5.2.3.2.3.1 says the SAMPLING_FREQ_CONTROL lives on the endpoint,
 * not on any AC unit.
 *
 * @param endpointAddr The isochronous OUT endpoint address (e.g. 0x01).
 * @param sampleRate   Target sample rate in Hz.
 * @return true on success.
 */
static bool uac1_set_endpoint_sample_rate(libusb_device_handle *handle,
                                          uint8_t endpointAddr,
                                          uint32_t sampleRate) {
    uint8_t buf[3];
    buf[0] = static_cast<uint8_t>(sampleRate & 0xFF);
    buf[1] = static_cast<uint8_t>((sampleRate >> 8) & 0xFF);
    buf[2] = static_cast<uint8_t>((sampleRate >> 16) & 0xFF);

    // bmRequestType = 0x22: host-to-device | class | endpoint
    const int ret = libusb_control_transfer(
            handle,
            /*bmRequestType=*/0x22,
            /*bRequest=*/UAC_SET_CUR,
            /*wValue=*/static_cast<uint16_t>(UAC1_ENDPOINT_CS_SAMPLING_FREQ << 8),
            /*wIndex=*/static_cast<uint16_t>(endpointAddr),
            buf, 3,
            /*timeout_ms=*/1000);

    if (ret < 0) {
        LOGE("UAC1 endpoint sample rate SET_CUR failed: %s",
             libusb_strerror((libusb_error) ret));
        return false;
    }

    // Read it back to confirm the device accepted our request.
    uint8_t verify[3] = {};
    const int vret = libusb_control_transfer(
            handle,
            /*bmRequestType=*/0xA2, // device-to-host | class | endpoint
            /*bRequest=*/UAC_GET_CUR,
            /*wValue=*/static_cast<uint16_t>(UAC1_ENDPOINT_CS_SAMPLING_FREQ << 8),
            /*wIndex=*/static_cast<uint16_t>(endpointAddr),
            verify, 3,
            /*timeout_ms=*/1000);

    if (vret == 3) {
        const uint32_t confirmed =
                static_cast<uint32_t>(verify[0]) | (static_cast<uint32_t>(verify[1]) << 8) |
                (static_cast<uint32_t>(verify[2]) << 16);
        if (confirmed == sampleRate) {
            LOGI("UAC1 sample rate confirmed: %u Hz", confirmed);
        } else {
            LOGW("UAC1 sample rate mismatch: requested %u Hz, device reports %u Hz",
                 sampleRate, confirmed);
            return false;
        }
    }
    return true;
}

/**
 * UAC2-specific: programs the Clock Source entity with the desired sample rate,
 * then reads back the clock validity flag to confirm the PLL has locked.
 *
 * UAC2 §5.2.5.1.1 — the sample frequency control lives on the Clock Source
 * entity (a 4-byte little-endian integer), not on the endpoint.
 *
 * @param clockId        bClockID of the target Clock Source.
 * @param acInterfaceNum The AC interface number.
 * @param sampleRate     Target sample rate in Hz.
 * @return true when the clock was programmed and reports as valid.
 */
static bool uac2_set_clock_frequency(libusb_device_handle *handle,
                                     uint8_t clockId, uint8_t acInterfaceNum,
                                     uint32_t sampleRate, bool *outValid = nullptr) {
    uint8_t buf[4];
    buf[0] = static_cast<uint8_t>(sampleRate & 0xFF);
    buf[1] = static_cast<uint8_t>((sampleRate >> 8) & 0xFF);
    buf[2] = static_cast<uint8_t>((sampleRate >> 16) & 0xFF);
    buf[3] = static_cast<uint8_t>((sampleRate >> 24) & 0xFF);

    bool valid = true;
    if (outValid != nullptr)
        *outValid = false;

    if (!send_set_cur(handle, clockId, acInterfaceNum,
                      UAC2_CS_SAM_FREQ_CONTROL, 0, buf, 4)) {
        return false;
    }
    LOGI("UAC2 clock %d: SET_CUR sample rate → %u Hz", clockId, sampleRate);

    // Read back to confirm.
    uint8_t readback[4] = {};
    const int got = send_get_cur(handle, clockId, acInterfaceNum,
                                 UAC2_CS_SAM_FREQ_CONTROL, 0, readback, 4);
    if (got == 4) {
        const uint32_t confirmed =
                static_cast<uint32_t>(readback[0]) | (static_cast<uint32_t>(readback[1]) << 8) |
                (static_cast<uint32_t>(readback[2]) << 16) |
                (static_cast<uint32_t>(readback[3]) << 24);
        if (confirmed != sampleRate) {
            LOGW("UAC2 clock %d rate mismatch: requested %u Hz, confirmed %u Hz",
                 clockId, sampleRate, confirmed);
            valid = false;
        } else {
            LOGI("UAC2 clock %d rate confirmed: %u Hz", clockId, confirmed);
        }
    }

    // Check the clock validity flag (bit 0 of the 1-byte CS_CLOCK_VALID_CONTROL).
    // A value of 1 means the internal PLL has locked and the device is ready to stream.
    uint8_t validByte = 0;
    const int vret = send_get_cur(handle, clockId, acInterfaceNum,
                                  UAC2_CS_CLOCK_VALID_CONTROL, 0, &validByte, 1);
    if (vret == 1) {
        if (validByte & 0x01) {
            LOGI("UAC2 clock %d: PLL locked and valid", clockId);
        } else {
            LOGW("UAC2 clock %d: PLL NOT locked after programming", clockId);
            valid = false;
        }
    } else {
        LOGD("UAC2 clock validity check not supported on this device (ret=%d)", vret);
    }

    if (outValid != nullptr)
        *outValid = valid;
    return true;
}

static const UacClockSelector *find_clock_selector(const UacDeviceInfo *info, uint8_t id) {
    for (int i = 0; i < info->clockSelectorCount; i++) {
        if (info->clockSelectors[i].bClockID == id)
            return &info->clockSelectors[i];
    }
    return nullptr;
}

static bool is_clock_source(const UacDeviceInfo *info, uint8_t id) {
    for (int i = 0; i < info->clockSourceCount; i++) {
        if (info->clockSources[i].bClockID == id)
            return true;
    }
    return false;
}

/**
 * Programs the sample rate for [clockId], which may be either a Clock Source or a Clock
 * Selector. For a selector the currently active input pin is queried first; if its clock
 * cannot be programmed or reports invalid, every other pin is tried in turn.
 *
 * @param outAccepted set to true only when a clock took [sampleRate] and reports valid.
 * @return the Clock Source ID that ended up programmed, or 0 if nothing could be programmed.
 */
static uint8_t uac2_program_clock(libusb_device_handle *handle, const UacDeviceInfo *info,
                                  uint8_t clockId, uint32_t sampleRate, bool *outAccepted) {
    *outAccepted = false;
    const UacClockSelector *sel = find_clock_selector(info, clockId);
    if (sel == nullptr) {
        bool valid = false;
        if (!uac2_set_clock_frequency(handle, clockId, info->acInterfaceNumber, sampleRate,
                                      &valid))
            return 0;
        *outAccepted = valid;
        return clockId;
    }

    const uint8_t ac = static_cast<uint8_t>(info->acInterfaceNumber);
    uint8_t activePin = 0;
    const int got = send_get_cur(handle, sel->bClockID, ac,
                                 UAC2_CX_CLOCK_SELECTOR_CONTROL, 0, &activePin, 1);
    if (got != 1 || activePin < 1 || activePin > sel->bNrInPins) {
        LOGW("Clock Selector %d: GET_CUR failed or out of range (ret=%d pin=%d)",
             sel->bClockID, got, activePin);
        activePin = 0;
    } else {
        LOGI("Clock Selector %d: active pin %d → entity %d",
             sel->bClockID, activePin, sel->baCSourceID[activePin - 1]);
    }

    // Try the active pin first, then every other pin in descriptor order.
    // UAC2 Table 4-7: 00 = control not present, 01 = read-only, 11 = host-programmable.
    const bool canSelect = (sel->bmControls & 0x03) == 0x03;
    uint8_t fallbackSource = 0;
    uint8_t fallbackPin = 0;
    for (int attempt = 0; attempt <= sel->bNrInPins; attempt++) {
        uint8_t pin;
        if (attempt == 0) {
            if (activePin == 0)
                continue;
            pin = activePin;
        } else {
            pin = static_cast<uint8_t>(attempt);
            if (pin == activePin)
                continue;
        }
        const uint8_t source = sel->baCSourceID[pin - 1];
        if (!is_clock_source(info, source))
            continue;

        if (pin != activePin) {
            if (!canSelect)
                continue;
            if (!send_set_cur(handle, sel->bClockID, ac,
                              UAC2_CX_CLOCK_SELECTOR_CONTROL, 0, &pin, 1)) {
                LOGW("Clock Selector %d: SET_CUR pin %d failed", sel->bClockID, pin);
                continue;
            }
        }

        bool valid = false;
        if (uac2_set_clock_frequency(handle, source, ac, sampleRate, &valid) && valid) {
            LOGI("Clock Selector %d: using pin %d → Clock Source %d at %u Hz",
                 sel->bClockID, pin, source, sampleRate);
            *outAccepted = true;
            return source;
        }
        LOGW("Clock Selector %d: pin %d (Clock Source %d) did not accept %u Hz",
             sel->bClockID, pin, source, sampleRate);
        if (fallbackSource == 0) {
            fallbackSource = source;
            fallbackPin = pin;
        }
    }

    if (fallbackSource != 0) {
        // Every candidate reported invalid; leave the first one selected rather than a
        // random last-tried pin.
        if (fallbackPin != 0 && canSelect) {
            send_set_cur(handle, sel->bClockID, ac,
                         UAC2_CX_CLOCK_SELECTOR_CONTROL, 0, &fallbackPin, 1);
        }
        LOGW("Clock Selector %d: no pin reported a valid clock — leaving pin %d → Clock Source %d",
             sel->bClockID, fallbackPin, fallbackSource);
        return fallbackSource;
    }

    LOGW("Clock Selector %d: no programmable Clock Source behind any pin", sel->bClockID);
    return 0;
}

// ------------------------------------------------------------------ //
//  Alt-setting selection logic
// ------------------------------------------------------------------ //

/**
 * Scores a candidate alt-setting against the desired format. Higher = better.
 * We prefer an exact match on sample rate and bit depth, with channel count
 * as a tiebreaker. If neither matches we still return a non-zero score for
 * the fallback path so we always end up with something workable.
 */
static int score_alt_setting(const UacAltSetting &alt, const UacFormatRequest &req,
                             int uacVersion) {
    if (alt.endpointAddress == 0)
        return 0; // Zero-bandwidth, skip.
    if (alt.bFormatType != FORMAT_TYPE_I)
        return 0; // We only handle PCM Type I.

    // Type I also covers Native DSD and IEEE Float, which would otherwise outscore PCM
    // and be fed integer PCM they cannot decode.
    const bool isPcm = (uacVersion == 1)
                       ? (alt.formatTag == UAC1_FORMAT_PCM)
                       : ((alt.formatTag & UAC2_FORMAT_PCM) != 0);
    if (!isPcm) {
        LOGW("Alt %d skipped: non-PCM formatTag=0x%08X (UAC%d)",
             alt.bAlternateSetting, alt.formatTag, uacVersion);
        return 0;
    }
    if (alt.bSubslotSize < 2) {
        LOGW("Alt %d skipped: unsupported bSubslotSize=%d (need 2, 3 or 4)",
             alt.bAlternateSetting, alt.bSubslotSize);
        return 0;
    }

    int score = 0;

    // Bit depth match is critical: playing 24-bit audio through a 16-bit alt-setting
    // truncates the bottom 8 bits and is audibly wrong.
    const int requestedBytes = (req.bitDepth + 7) / 8;
    if (alt.bSubslotSize == requestedBytes) {
        score += 100;
        if (alt.bBitResolution == req.bitDepth)
            score += 50;
    } else {
        // Bit depth mismatch: any alt-setting at least as wide keeps every bit. Otherwise the
        // deeper one loses less, so a 24-bit alt must outrank a 16-bit one for a 32-bit source.
        if (alt.bSubslotSize >= requestedBytes)
            score += 10;
        else
            score += alt.bBitResolution / 2;
    }

    // Sample rate match. For UAC1 we check the discrete/continuous list;
    // for UAC2 the rate is programmed on the Clock Source so any alt-setting works.
    // Weighted above any bit-depth match: an alt-setting that cannot carry the requested
    // rate plays at the wrong speed or glitches, while a depth mismatch is only converted.
    constexpr int kRateMatchScore = 300;
    if (alt.bSamFreqType == 0 && alt.sampleRateCount >= 2) {
        // Continuous range: check that req.sampleRate falls within [min, max].
        if (req.sampleRate >= alt.sampleRates[0] && req.sampleRate <= alt.sampleRates[1]) {
            score += kRateMatchScore;
        }
    } else {
        for (int i = 0; i < alt.sampleRateCount; i++) {
            if (alt.sampleRates[i] == req.sampleRate) {
                score += kRateMatchScore;
                break;
            }
        }
        // UAC2: sampleRateCount == 0 means rate is clock-driven — always eligible.
        if (alt.sampleRateCount == 0)
            score += kRateMatchScore;
    }

    // Channel count: prefer an exact match; mono is acceptable for stereo requests.
    if (alt.bNrChannels == req.channels) {
        score += 20;
    } else if (alt.bNrChannels > 0 && alt.bNrChannels >= req.channels) {
        score += 5;
    }

    return score;
}

/**
 * Walks the parsed alt-setting list and returns the index of the entry with the
 * highest score for [req]. Returns -1 if no usable alt-setting exists at all.
 */
static int select_best_alt_setting(const UacDeviceInfo *info, const UacFormatRequest &req) {
    int bestIdx = -1;
    int bestScore = 0;

    for (int i = 0; i < info->altSettingCount; i++) {
        const int s = score_alt_setting(info->altSettings[i], req, info->uacVersion);
        LOGD("Alt %d score=%d (subslot=%d bits=%d ch=%d)",
             info->altSettings[i].bAlternateSetting, s,
             info->altSettings[i].bSubslotSize,
             info->altSettings[i].bBitResolution,
             info->altSettings[i].bNrChannels);
        if (s > bestScore) {
            bestScore = s;
            bestIdx = i;
        }
    }
    return bestIdx;
}

/**
 * Resolves the Clock entity ID to program for a given alt-setting. The returned ID may be
 * a Clock Source or a Clock Selector; [uac2_program_clock] handles both.
 * For UAC2 we look up the Input Terminal that feeds the streaming interface,
 * then return its bClockSourceId. For UAC1 there is no clock entity (returns 0).
 */
// 1. Update the signature to accept the chosen alt-setting
static uint8_t resolve_clock_source(const UacDeviceInfo *info, const UacAltSetting &chosenAlt) {
    if (info->uacVersion != 2)
        return 0;

    // Option A: The Alt-Setting's Terminal Link directly points to a Clock Source.
    // (We check if a clock source exists with an ID matching the terminal link).
    for (int i = 0; i < info->clockSourceCount; i++) {
        if (info->clockSources[i].bClockID == chosenAlt.bTerminalLink) {
            LOGI("Found clock directly linked to Alt-Setting via TerminalLink: %d",
                 chosenAlt.bTerminalLink);
            return info->clockSources[i].bClockID;
        }
    }

    // Option B: The Terminal Link points to an Input Terminal.
    for (int i = 0; i < info->inputTerminalCount; i++) {
        if (info->inputTerminals[i].bTerminalID == chosenAlt.bTerminalLink) {

            // Check if the Input Terminal knows its clock.
            if (info->inputTerminals[i].bClockSourceId != 0) {
                LOGI("Found clock via Input Terminal %d: %d", chosenAlt.bTerminalLink,
                     info->inputTerminals[i].bClockSourceId);
                return info->inputTerminals[i].bClockSourceId;
            }

            // If the Input Terminal doesn't know its clock (like your device),
            // check if the clock is tied to the OUTPUT terminal that this Input Terminal feeds.
            // (This is a common topology for complex DACs).
            for (int o = 0; o < info->outputTerminalCount; o++) {
                // If this Output Terminal gets its data from our Input Terminal...
                if (info->outputTerminals[o].bSourceId == chosenAlt.bTerminalLink ||
                    info->outputTerminals[o].bSourceId ==
                    info->inputTerminals[i].bTerminalID) { // Note: these might be the same

                    if (info->outputTerminals[o].bClockSourceId != 0) {
                        LOGI("Found clock via Output Terminal %d: %d",
                             info->outputTerminals[o].bTerminalID,
                             info->outputTerminals[o].bClockSourceId);
                        return info->outputTerminals[o].bClockSourceId;
                    }
                }
            }
        }
    }

    // Option C: The Terminal Link points to an Output Terminal (less common for IN endpoints, but happens)
    for (int i = 0; i < info->outputTerminalCount; i++) {
        if (info->outputTerminals[i].bTerminalID == chosenAlt.bTerminalLink) {
            if (info->outputTerminals[i].bClockSourceId != 0) {
                LOGI("Found clock directly via Output Terminal %d: %d", chosenAlt.bTerminalLink,
                     info->outputTerminals[i].bClockSourceId);
                return info->outputTerminals[i].bClockSourceId;
            }
        }
    }

    // Fallbacks (if the breadcrumb trail is broken)
    LOGW("Could not trace bTerminalLink (%d) to a Clock Source.", chosenAlt.bTerminalLink);

    for (int i = 0; i < info->clockSourceCount; i++) {
        if ((info->clockSources[i].bmAttributes & 0x03) == 0x03) {
            LOGI("Fallback: Using first programmable clock found: %d",
                 info->clockSources[i].bClockID);
            return info->clockSources[i].bClockID;
        }
    }

    return (info->clockSourceCount > 0) ? info->clockSources[0].bClockID : 0;
}

// ------------------------------------------------------------------ //
//  Bus timing and the adaptive-endpoint fractional-rate quirk
// ------------------------------------------------------------------ //

bool uac_resolve_full_speed(const UacAltSetting &alt, int deviceSpeed, int uacVersion,
                            uint16_t bcdUSB, int subslotSize, int channels, int sampleRate) {
    if (deviceSpeed != LIBUSB_SPEED_UNKNOWN)
        return deviceSpeed == LIBUSB_SPEED_FULL || deviceSpeed == LIBUSB_SPEED_LOW;

    // Full Speed isochronous endpoints are limited to 1023 bytes; anything larger can only
    // be a High Speed endpoint.
    const bool bigPacket = alt.wMaxPacketSize > 1023;
    const bool fullByVersion = uacVersion == 1 || bcdUSB < 0x0200;
    const int bytesPerFrame = std::max(1, subslotSize * channels);
    const int fullPktBytes = ((sampleRate + 999) / 1000) * bytesPerFrame;

    bool full = fullByVersion && !bigPacket;
    const char *reason = full ? "uacVersion/bcdUSB indicate Full Speed"
                              : "uacVersion/bcdUSB indicate High Speed";
    if (full && fullPktBytes > alt.wMaxPacketSize) {
        // A 1 ms packet would not fit, so this endpoint cannot be running at 1000 packets/s.
        full = false;
        reason = "wMaxPacketSize too small for Full Speed packets";
    } else if (bigPacket) {
        reason = "wMaxPacketSize exceeds the Full Speed limit";
    }

    LOGW("libusb reported LIBUSB_SPEED_UNKNOWN — inferring %s (%s: uac=%d bcdUSB=0x%04X "
         "wMaxPacketSize=%d bInterval=%d)",
         full ? "Full Speed (1000 packets/s)" : "High Speed (8000 microframes/s)", reason,
         uacVersion, bcdUSB, alt.wMaxPacketSize, alt.bInterval);
    return full;
}

int uac_packets_per_second(const UacAltSetting &alt, bool fullSpeed) {
    const int unitsPerSecond = fullSpeed ? 1000 : 8000;
    // On high speed a packet covers 2^(bInterval-1) microframes; full speed is always 1 frame.
    const int shift = (fullSpeed || alt.bInterval < 1) ? 0 : std::min<int>(alt.bInterval - 1, 7);
    return unitsPerSecond >> shift;
}

static bool alt_supports_rate(const UacAltSetting &alt, uint32_t rate) {
    if (alt.bSamFreqType == 0 && alt.sampleRateCount >= 2)
        return rate >= alt.sampleRates[0] && rate <= alt.sampleRates[1];
    if (alt.sampleRateCount == 0)
        return true; // UAC2: clock-driven, validated when the clock is programmed.
    for (int i = 0; i < alt.sampleRateCount; i++) {
        if (alt.sampleRates[i] == rate)
            return true;
    }
    return false;
}

/**
 * UAC1 only: the sample rate from [alt]'s own advertised list or continuous range that is
 * closest to [rate]. Used as a last-resort correction when the alt-setting chosen by
 * select_best_alt_setting() does not actually advertise the requested rate — that function
 * can still pick such an alt-setting as the least-bad fallback when nothing better exists
 * (see its own comment), so without this check uac1_set_endpoint_sample_rate() could blindly
 * SET_CUR a rate the endpoint never declared support for.
 *
 * @return 0 only if [alt] has no sample rate entries at all, which should not happen for a
 *         validly parsed Type I alt-setting.
 */
static uint32_t nearest_supported_uac1_rate(const UacAltSetting &alt, uint32_t rate) {
    if (alt.bSamFreqType == 0 && alt.sampleRateCount >= 2) {
        // Continuous range: rates[0] = min, rates[1] = max — clamp into range.
        if (rate < alt.sampleRates[0])
            return alt.sampleRates[0];
        if (rate > alt.sampleRates[1])
            return alt.sampleRates[1];
        return rate; // alt_supports_rate() would already have accepted this.
    }

    uint32_t best = 0;
    uint32_t bestDiff = 0xFFFFFFFFu;
    for (int i = 0; i < alt.sampleRateCount; i++) {
        const uint32_t candidate = alt.sampleRates[i];
        const uint32_t diff = (candidate > rate) ? (candidate - rate) : (rate - candidate);
        if (diff < bestDiff) {
            bestDiff = diff;
            best = candidate;
        }
    }
    return best;
}

/**
 * Smallest standard rate at or above [rate] that is a whole number of frames per packet,
 * e.g. 44100 → 48000, 88200 → 96000, 176400 → 192000 at 8000 packets/s. 0 if none.
 */
static uint32_t nearest_integer_packet_rate(uint32_t rate, int packetsPerSecond) {
    static const uint32_t kRates[] = {8000, 16000, 24000, 32000, 48000, 96000, 192000, 384000};
    for (uint32_t candidate: kRates) {
        if (candidate >= rate && candidate % packetsPerSecond == 0)
            return candidate;
    }
    return 0;
}

/**
 * Programs [rate] into the DAC (UAC1 endpoint / UAC2 clock).
 *
 * For UAC1, [rate] is validated against what the chosen alt-setting actually advertises
 * (its discrete rate list, or its continuous [min, max] range) before anything is sent to
 * the device. score_alt_setting() can select an alt-setting that does not support the
 * requested rate at all when it is the only usable one (its own comment: "we still return
 * a non-zero score for the fallback path so we always end up with something workable"), and
 * without this check we would otherwise SET_CUR a rate the endpoint never declared and rely
 * solely on the device's readback to notice a problem — which some DACs do not implement, so
 * the mismatch would go undetected. When the rate is unsupported, [rate] is snapped in place
 * to the nearest one the alt-setting does advertise, and the caller's outSampleRate ends up
 * reflecting the rate that was actually sent — exactly as it already does for the adaptive-
 * endpoint promotion case below.
 *
 * @param rate in/out: the rate to program; may be snapped to the nearest UAC1-supported rate.
 * @return true if the DAC accepted and confirmed the (possibly snapped) rate.
 */
static bool program_sample_rate(libusb_device_handle *handle, const UacDeviceInfo *info,
                                const UacAltSetting &chosen, uint32_t *rate) {
    if (info->uacVersion == 1) {
        if (chosen.endpointAddress == 0)
            return false;

        if (!alt_supports_rate(chosen, *rate)) {
            const uint32_t snapped = nearest_supported_uac1_rate(chosen, *rate);
            if (snapped == 0) {
                LOGE("UAC1 alt %d advertises no usable sample rates — refusing to guess",
                     chosen.bAlternateSetting);
                return false;
            }
            LOGW("UAC1 alt %d does not advertise %u Hz — snapping to nearest supported rate %u Hz",
                 chosen.bAlternateSetting, *rate, snapped);
            *rate = snapped;
        }

        return uac1_set_endpoint_sample_rate(handle, chosen.endpointAddress, *rate);
    }

    const uint8_t clockId = resolve_clock_source(info, chosen);
    if (clockId == 0) {
        LOGW("No Clock Source entity found — skipping sample rate programming");
        return false;
    }
    bool accepted = false;
    if (uac2_program_clock(handle, info, clockId, *rate, &accepted) == 0) {
        LOGW("UAC2 clock programming failed — device may auto-select a rate");
        return false;
    }
    return accepted;
}

/**
 * Programs [startRate] with the adaptive-quirk fallbacks: if a promoted rate is refused, revert
 * to [requestedRate]; if the requested rate is refused on an adaptive DAC, try the next
 * integer-packet rate up. For UAC1, program_sample_rate() may itself snap whatever rate it is
 * given to the nearest one the chosen alt-setting actually advertises, so [outRate] always
 * reflects what was actually sent to the DAC at the end of this call — not necessarily any of
 * [requestedRate], [startRate], or the promoted rate tried in between.
 *
 * @param outRate receives the rate that ended up programmed.
 * @return true if the DAC accepted and confirmed it.
 */
static bool apply_sample_rate(libusb_device_handle *handle, const UacDeviceInfo *info,
                              const UacAltSetting &chosen, uint32_t requestedRate,
                              uint32_t startRate, bool adaptive, int packetsPerSecond,
                              uint32_t *outRate) {
    uint32_t rate = startRate;
    bool accepted = program_sample_rate(handle, info, chosen, &rate);
    if (!accepted && rate != requestedRate) {
        LOGW("adaptive_fractional_quirk: DAC did not accept %u Hz — reverting to %u Hz",
             rate, requestedRate);
        rate = requestedRate;
        accepted = program_sample_rate(handle, info, chosen, &rate);
    } else if (!accepted && adaptive && packetsPerSecond > 0) {
        // The DAC refused the requested rate; try the next integer-packet rate up.
        const uint32_t next = nearest_integer_packet_rate(rate + 1, packetsPerSecond);
        if (next != 0 && alt_supports_rate(chosen, next)) {
            LOGW("adaptive_fractional_quirk: DAC did not accept %u Hz — trying %u Hz", rate, next);
            uint32_t tryRate = next;
            if (program_sample_rate(handle, info, chosen, &tryRate)) {
                rate = tryRate;
                accepted = true;
            } else {
                uint32_t restoreRate = rate;
                program_sample_rate(handle, info, chosen, &restoreRate);
            }
        }
    }
    *outRate = rate;
    return accepted;
}

// ------------------------------------------------------------------ //
//  Public API
// ------------------------------------------------------------------ //

int uac_negotiate_format(libusb_device_handle *handle,
                         const UacDeviceInfo *info,
                         const UacFormatRequest &request,
                         uint32_t *outSampleRate) {
    if (outSampleRate != nullptr)
        *outSampleRate = request.sampleRate;

    LOGI("Format negotiation start — target: %u Hz / %d-bit / %d ch",
         request.sampleRate, request.bitDepth, request.channels);

    // Step 1 — Find the alt-setting that best matches what the DSP engine wants.
    const int bestIdx = select_best_alt_setting(info, request);
    if (bestIdx < 0) {
        LOGE("No usable audio streaming alt-setting found on this device");
        return -1;
    }

    const UacAltSetting &chosen = info->altSettings[bestIdx];
    LOGI("Selected alt-setting %d — subslot=%d bits=%d ch=%d endpoint=0x%02X",
         chosen.bAlternateSetting, chosen.bSubslotSize,
         chosen.bBitResolution, chosen.bNrChannels, chosen.endpointAddress);

    // Park the AS interface on Alt 0 (zero bandwidth) first. Re-selecting an alt-setting that is
    // already active does not reset some DACs' streaming FIFO (Realtek UAC2 adaptive dongles
    // come up buzzing every other boot), whereas passing through Alt 0 does. For UAC2 the clock
    // is also programmed here, while the interface is idle, before the streaming alt goes live.
    const int parkRet = libusb_set_interface_alt_setting(handle, chosen.asInterfaceNumber, 0);
    if (parkRet == LIBUSB_ERROR_NO_DEVICE) {
        LOGE("USB DAC disconnected while parking AS interface %d on Alt 0",
             chosen.asInterfaceNumber);
        return -1;
    }
    if (parkRet != LIBUSB_SUCCESS) {
        LOGW("Could not park AS interface %d on Alt 0: %s — continuing",
             chosen.asInterfaceNumber, libusb_strerror((libusb_error) parkRet));
    } else {
        LOGI("AS interface %d parked on Alt 0", chosen.asInterfaceNumber);
        usleep(15000); // let the DAC reset its USB/I2S FIFO
    }

    // Decide the rate to program. Pure computation — no USB traffic yet.
    uint32_t rate = request.sampleRate;

    // Adaptive-endpoint quirk: an adaptive DAC derives its clock from the packet cadence, so
    // when the rate is not a whole number of frames per packet (44.1 kHz at 8000 packets/s is
    // 5.5125) the packet size jitters and the DAC's clock recovery buzzes. Such DACs are driven
    // at the nearest integer-packet rate instead and the host resamples. Async DACs, which run
    // on their own clock, are left bit-perfect.
    const bool adaptive = ((chosen.endpointAttributes >> 2) & 0x03) == 2;
    int packetsPerSecond = 0;
    if (adaptive) {
        const int channels = chosen.bNrChannels > 0 ? chosen.bNrChannels : 2;
        const bool fullSpeed = uac_resolve_full_speed(
                chosen, libusb_get_device_speed(libusb_get_device(handle)), info->uacVersion,
                info->bcdUSB, chosen.bSubslotSize, channels, static_cast<int>(rate));
        packetsPerSecond = uac_packets_per_second(chosen, fullSpeed);
        if (packetsPerSecond > 0 && rate % packetsPerSecond != 0) {
            const uint32_t promoted = nearest_integer_packet_rate(rate, packetsPerSecond);
            if (promoted != 0 && alt_supports_rate(chosen, promoted)) {
                LOGW("adaptive_fractional_quirk: adaptive endpoint at %d packets/s cannot carry "
                     "%u Hz in whole frames — negotiating %u Hz (host resamples)",
                     packetsPerSecond, rate, promoted);
                rate = promoted;
            }
        }
    }
    const uint32_t plannedRate = rate;

    // Step 2 (UAC2) — program the clock while still on Alt 0.
    bool accepted = false;
    if (info->uacVersion != 1) {
        accepted = apply_sample_rate(handle, info, chosen, request.sampleRate, plannedRate,
                                     adaptive, packetsPerSecond, &rate);
    }

    // Activate the streaming alt-setting ("switch to this format now").
    const int ret = libusb_set_interface_alt_setting(
            handle,
            chosen.asInterfaceNumber,
            chosen.bAlternateSetting);

    if (ret != LIBUSB_SUCCESS) {
        LOGE("libusb_set_interface_alt_setting(%d, %d) failed: %s",
             chosen.asInterfaceNumber, chosen.bAlternateSetting,
             libusb_strerror((libusb_error) ret));
        return -1;
    }
    LOGI("Alt-setting %d activated on AS interface %d",
         chosen.bAlternateSetting, chosen.asInterfaceNumber);

    if (info->uacVersion == 1) {
        // UAC1: the rate lives on the ISO OUT endpoint, which only exists once the streaming
        // alt-setting is active.
        accepted = apply_sample_rate(handle, info, chosen, request.sampleRate, plannedRate,
                                     adaptive, packetsPerSecond, &rate);
    } else if (!accepted) {
        // Quirky UAC2 firmware that refuses clock writes while idle.
        LOGW("UAC2 clock was not accepted on Alt 0 — retrying after activating Alt %d",
             chosen.bAlternateSetting);
        accepted = apply_sample_rate(handle, info, chosen, request.sampleRate, plannedRate,
                                     adaptive, packetsPerSecond, &rate);
        LOGW("UAC2 clock retry after alt activation %s", accepted ? "succeeded" : "failed");
    }
    if (!accepted) {
        LOGW("Sample rate %u Hz was not confirmed by the DAC — it may auto-select a rate", rate);
    }
    if (outSampleRate != nullptr)
        *outSampleRate = rate;

    // Step 3 — Unmute the output.
    // Walk the feature unit list and send SET_CUR MUTE_CONTROL = 0x00 (unmuted)
    // to every FU that supports mute control.
    bool unmuted = false;
    for (int i = 0; i < info->featureUnitCount; i++) {
        const UacFeatureUnit &fu = info->featureUnits[i];
        if (!fu.hasMute)
            continue;

        uint8_t muteByte = 0x00; // 0x00 = not muted
        const bool ok = send_set_cur(handle, fu.bUnitID, info->acInterfaceNumber,
                                     FU_CS_MUTE, /*channel=*/0,
                                     &muteByte, 1);
        if (ok) {
            LOGI("Feature Unit %d: output unmuted", fu.bUnitID);
            unmuted = true;

            // Verify the mute state was accepted.
            uint8_t readback = 0xFF;
            const int got = send_get_cur(handle, fu.bUnitID, info->acInterfaceNumber,
                                         FU_CS_MUTE, 0, &readback, 1);
            if (got == 1 && readback == 0x00) {
                LOGI("Feature Unit %d: mute state confirmed as unmuted", fu.bUnitID);
            } else if (got >= 0) {
                LOGW("Feature Unit %d: mute readback = 0x%02X (expected 0x00)", fu.bUnitID,
                     readback);
            }
        } else {
            LOGW("Feature Unit %d: failed to unmute (device may not support software mute control)",
                 fu.bUnitID);
        }
    }

    if (!unmuted && info->featureUnitCount > 0) {
        LOGD("No Feature Units supported mute control — assuming output is already active");
    }

    LOGI("Format negotiation complete — DAC ready to stream %u Hz (track %u Hz) / %d-bit / %d ch",
         rate, request.sampleRate, request.bitDepth, request.channels);

    // Return the index of the activated alt-setting so the caller can hand it directly
    // to the isochronous stream. This is the key piece that lets the stream use the
    // correct endpoint address and packet size for the negotiated format.
    return bestIdx;
}

bool uac_set_volume(libusb_device_handle *handle,
                    const UacDeviceInfo *info,
                    int16_t volumeDb256) {

    if (info->featureUnitCount == 0) {
        LOGD("uac_set_volume: DAC has no Feature Units — hardware volume control is not available on this device");
        return false;
    }

    for (int i = 0; i < info->featureUnitCount; i++) {
        const UacFeatureUnit &fu = info->featureUnits[i];
        if (!fu.hasVolume)
            continue;

        // Skip Feature Units that sit on the capture path (fed by a microphone-type terminal).
        bool captureFu = false;
        for (int t = 0; t < info->inputTerminalCount; t++) {
            if (info->inputTerminals[t].bTerminalID == fu.bSourceId &&
                info->inputTerminals[t].wTerminalType != 0x0101) {
                captureFu = true;
                break;
            }
        }
        if (captureFu)
            continue;

        // Volume is a signed 16-bit value in 1/256 dB steps (Q8.8 fixed-point).
        // 0x0000 = 0 dB, 0x0100 = +1 dB, 0xFF00 = -1 dB.
        uint8_t buf[2];
        buf[0] = static_cast<uint8_t>(volumeDb256 & 0xFF);
        buf[1] = static_cast<uint8_t>((volumeDb256 >> 8) & 0xFF);

        const bool ok = send_set_cur(handle, fu.bUnitID, info->acInterfaceNumber,
                                     FU_CS_VOLUME, /*channel=*/0,
                                     buf, 2);
        if (ok) {
            // Show both the raw Q8.8 value and the approximate dB for readability.
            const float db = static_cast<float>(volumeDb256) / 256.0f;
            LOGI("Feature Unit %d: volume set to %d/256 dB (≈ %.1f dB)", fu.bUnitID, volumeDb256,
                 db);
        } else {
            LOGW("Feature Unit %d: volume SET_CUR failed — DAC may ignore software volume",
                 fu.bUnitID);
        }
        // Only set volume on the first playback unit that supports it.
        return ok;
    }

    // If we reach here, we iterated all Feature Units and none had volume control.
    LOGD("uac_set_volume: DAC has %d Feature Unit(s) but none report playback volume control — "
         "this DAC likely uses a hardware knob and ignores software volume requests",
         info->featureUnitCount);
    return false;
}