#pragma once

#include <jni.h>
#include <libusb.h>
#include <android/log.h>
#include "uac_descriptors.h"

#define FELICITY_USB_TAG "felicity_usb_dac"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  FELICITY_USB_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  FELICITY_USB_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, FELICITY_USB_TAG, __VA_ARGS__)
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, FELICITY_USB_TAG, __VA_ARGS__)

/**
 * USB audio class constants from the USB Device Class Definition for Audio Devices spec.
 * Interface 0 is always the Audio Control interface (configuration/routing metadata).
 * Interface 1 (and sometimes 2) carry the actual AudioStreaming data.
 */
static constexpr int USB_AUDIO_CONTROL_INTERFACE = 0;
static constexpr int USB_AUDIO_STREAMING_INTERFACE = 1;

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Called from UsbDacDriver.nativeInitUsb. Receives the raw Android file descriptor
 * and device identifiers, wraps the FD into a libusb handle, and claims the audio
 * interface so user-space has exclusive control.
 */
JNIEXPORT jboolean JNICALL
Java_app_simple_felicity_engine_usb_UsbDacDriver_nativeInitUsb(
        JNIEnv *env, jobject thiz,
        jint fileDescriptor, jint vendorId, jint productId);

/**
 * Called from UsbDacDriver.nativeNegotiateFormat. Runs the UAC descriptor parser
 * and then the format negotiator so the DAC is locked into the requested sample
 * rate, bit depth, and channel count.
 */
JNIEXPORT jboolean JNICALL
Java_app_simple_felicity_engine_usb_UsbDacDriver_nativeNegotiateFormat(
        JNIEnv *env, jobject thiz,
        jint sampleRate, jint bitDepth, jint channels);

/**
 * Called from UsbDacDriver.nativeReleaseUsb. Releases the interface, closes the
 * libusb handle, and deinitializes the libusb context cleanly.
 */
JNIEXPORT void JNICALL
Java_app_simple_felicity_engine_usb_UsbDacDriver_nativeReleaseUsb(
        JNIEnv *env, jobject thiz);

/**
 * Allocates the isochronous URB pool and spawns the SCHED_FIFO USB event thread.
 * Must be called after a successful nativeNegotiateFormat.
 */
JNIEXPORT jboolean JNICALL
Java_app_simple_felicity_engine_usb_UsbDacDriver_nativeStartStream(
        JNIEnv *env, jobject thiz);

/**
 * Cancels all pending isochronous transfers, joins the event thread, and frees
 * the URB pool. Safe to call even if the stream was never started.
 */
JNIEXPORT void JNICALL
Java_app_simple_felicity_engine_usb_UsbDacDriver_nativeStopStream(
        JNIEnv *env, jobject thiz);

/**
 * Pushes interleaved float PCM samples from the DSP thread into the ring buffer
 * that feeds the isochronous USB pipeline. Thread-safe (SPSC).
 *
 * @param samples FloatArray of interleaved samples in [-1.0, 1.0].
 * @param offset  Starting index within the array.
 * @param count   Number of floats to write (frames × channels).
 * @return Number of samples actually accepted (may be less if buffer is full).
 */
JNIEXPORT jint JNICALL
Java_app_simple_felicity_engine_usb_UsbDacDriver_nativePushPcm(
        JNIEnv *env, jobject thiz,
        jfloatArray samples, jint offset, jint count);

/**
 * Sets the hardware volume on the DAC's Feature Unit in 1/256 dB steps (Q8.8).
 * 0x0000 = 0 dB (unity gain), negative values = attenuation.
 * Best-effort — many DACs with physical knobs ignore software volume.
 *
 * @param volumeDb256 Signed 16-bit value in 1/256 dB steps.
 */
JNIEXPORT jboolean JNICALL
Java_app_simple_felicity_engine_usb_UsbDacDriver_nativeSetVolume(
        JNIEnv *env, jobject thiz,
        jshort volumeDb256);

/**
 * Discards stale audio from the ring buffer without stopping the isochronous
 * pipeline. Used on seeks and format discontinuities for gap-free transitions.
 */
JNIEXPORT void JNICALL
Java_app_simple_felicity_engine_usb_UsbDacDriver_nativeFlushStream(
        JNIEnv *env, jobject thiz);

/**
 * Mutes or unmutes the isochronous output in place, without cancelling URBs or
 * touching the AS interface's alt-setting. Mirrors nativeFlushStream's no-op guard
 * when no stream is running.
 *
 * Used for an ordinary playback pause/resume instead of nativeStopStream() /
 * nativeStartStream(): re-activating the alt-setting on every pause is what causes
 * an audible click/pop on many DAC chips, and this sidesteps it entirely.
 *
 * @param muted true to silence the output in place, false to resume normal playback.
 */
JNIEXPORT void JNICALL
Java_app_simple_felicity_engine_usb_UsbDacDriver_nativeSetMuted(
        JNIEnv *env, jobject thiz,
        jboolean muted);

/**
 * Returns the estimated playback position in microseconds by computing how many
 * samples have left the ring buffer relative to the total written so far.
 *
 * @param channelCount Number of interleaved output channels.
 * @param sampleRate   Fallback rate; the stream's negotiated rate takes precedence.
 * @return Position in microseconds, or -1 if the stream is not active.
 */
JNIEXPORT jlong JNICALL
Java_app_simple_felicity_engine_usb_UsbDacDriver_nativeGetPlaybackPositionUs(
        JNIEnv *env, jobject thiz,
        jint channelCount, jint sampleRate);

/** Free ring-buffer space in samples, or -1 when the stream is not running or the DAC is gone. */
JNIEXPORT jint JNICALL
Java_app_simple_felicity_engine_usb_UsbDacDriver_nativeGetFreeSamples(
        JNIEnv *env, jobject thiz);

/** True once the stream reported that the DAC was unplugged (sticky until release/init). */
JNIEXPORT jboolean JNICALL
Java_app_simple_felicity_engine_usb_UsbDacDriver_nativeIsDeviceLost(
        JNIEnv *env, jobject thiz);

/** The rate the DAC was actually programmed to; differs from the track rate when promoted. */
JNIEXPORT jint JNICALL
Java_app_simple_felicity_engine_usb_UsbDacDriver_nativeGetNegotiatedSampleRate(
        JNIEnv *env, jobject thiz);

JNIEXPORT jint JNICALL
Java_app_simple_felicity_engine_usb_UsbDacDriver_nativeGetBufferedSamples(
        JNIEnv *env, jobject thiz);

#ifdef __cplusplus
}
#endif