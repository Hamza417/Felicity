#pragma once

#include "uac_descriptors.h"
#include <libusb.h>

/**
 * Decides whether the bus runs at Full Speed (1000 packets/s) or High Speed (8000).
 * Android's libusb often reports LIBUSB_SPEED_UNKNOWN for FD-wrapped devices, in which case
 * the speed is inferred from the descriptors.
 *
 * @return true for Full Speed, false for High Speed.
 */
bool uac_resolve_full_speed(const UacAltSetting &alt, int deviceSpeed, int uacVersion,
                            uint16_t bcdUSB, int subslotSize, int channels, int sampleRate);

/** Isochronous packets per second for [alt] on the given bus speed (honours bInterval). */
int uac_packets_per_second(const UacAltSetting &alt, bool fullSpeed);

/**
 * Given a fully-parsed [UacDeviceInfo] and a desired output format, this module
 * performs the three-step hardware handshake that locks the DAC into a known state:
 *
 *   1. Pick the best matching alt-setting, park its AS interface on Alt 0 (so the DAC resets
 *      its streaming FIFO even if the alt-setting was already active), and — for UAC2 —
 *      program the clock while idle, then activate the streaming alt-setting. UAC1 programs
 *      the endpoint rate after activation because the endpoint only exists then.
 *   2. Program the DAC's internal clock to run at the requested sample rate. For an
 *      adaptive endpoint that cannot carry the rate in whole frames per packet
 *      (e.g. 44100 Hz at 8000 packets/s) the nearest integer-packet rate is used instead
 *      (44100 → 48000, 88200 → 96000, 176400 → 192000); async DACs are never promoted.
 *      For UAC1, the rate actually sent to the endpoint is additionally validated against
 *      the chosen alt-setting's own advertised discrete rate list / continuous range, and
 *      snapped to the nearest value the alt-setting supports if the requested (or promoted)
 *      rate is not actually advertised.
 *   3. Confirm the clock has locked and turn off the mute on the output path.
 *
 * Returns the index (into [UacDeviceInfo::altSettings]) of the alt-setting that was
 * activated, or -1 on failure. The caller should store this index and pass the
 * corresponding [UacAltSetting] to the isochronous stream so it uses the exact
 * endpoint address and packet parameters for the negotiated format.
 *
 * @param outSampleRate Receives the rate the DAC was actually programmed to. It can differ
 *                      from [UacFormatRequest::sampleRate] when promoted for the adaptive-
 *                      endpoint quirk, or snapped to a rate a UAC1 alt-setting actually
 *                      supports; in either case the caller must resample before pushing PCM.
 *
 * @author Hamza417
 */
int uac_negotiate_format(libusb_device_handle *handle,
                         const UacDeviceInfo *info,
                         const UacFormatRequest &request,
                         uint32_t *outSampleRate = nullptr);

/**
 * Attempts to set the volume on the first Feature Unit that reports volume control
 * to the given linear gain in 1/256 dB steps (UAC1: signed Q8.8; UAC2: signed Q7.8).
 * Pass 0x0000 for 0 dB (unity gain).
 *
 * This is a best-effort call — many DACs ignore software volume requests when
 * hardware volume knobs are present. Failure is logged but does not abort playback.
 */
bool uac_set_volume(libusb_device_handle *handle,
                    const UacDeviceInfo *info,
                    int16_t volumeDb256);