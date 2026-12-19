package app.simple.felicity.engine.model

/**
 * Capability probe result for Android 14+ native USB bit-perfect playback.
 */
sealed class NativeBitPerfectStatus {
    data class Available(val maxSampleRate: Int, val deviceName: String) : NativeBitPerfectStatus()
    data object RequiresAndroid14 : NativeBitPerfectStatus()
    data object HeldByCustomDriver : NativeBitPerfectStatus()
    data object NoUsbDacVisible : NativeBitPerfectStatus()
    data object UnsupportedByOemOrDac : NativeBitPerfectStatus()
}