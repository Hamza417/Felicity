package app.simple.felicity.engine.enums

/**
 * User-selectable routing policy when a USB DAC is attached.
 *
 * - [AUTO]: Uses Custom USB Driver if [UsbDacManager] claimed the DAC, otherwise tries
 *   Android 14+ [AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT], then falls back to
 *   the configured sink (AAudio / Oboe / Default).
 * - [ANDROID_BIT_PERFECT]: Uses Android 14+ native bit-perfect USB output (requires
 *   [UsbDacManager] NOT to claim the USB interface so `snd-usb-audio` stays bound).
 * - [CUSTOM_DRIVER]: Uses Felicity's userspace [UsbDacDriver] when active.
 * - [STANDARD]: Bypasses both USB bit-perfect routes and sends audio through the
 *   user's regular sink (AAudio / Oboe / DefaultAudioSink) with full DSP/EQ support.
 */
enum class USBOutputMode {
    AUTO,
    ANDROID_BIT_PERFECT,
    CUSTOM_DRIVER,
    STANDARD
}