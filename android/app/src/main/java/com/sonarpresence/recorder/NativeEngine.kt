package com.sonarpresence.recorder

/** Kotlin side of the C++ Oboe engine (app/src/main/cpp). One engine per process. */
object NativeEngine {
    init {
        System.loadLibrary("sonar_engine")
    }

    // indexes into stats()
    const val OUT_FRAMES = 0
    const val IN_FRAMES = 1
    const val OUT_XRUNS = 2
    const val IN_XRUNS = 3
    const val CAPTURE_OVERFLOW = 4
    const val TAP_OVERFLOW = 5
    const val DISCONNECTED = 6
    const val TX_DONE = 7
    const val WAV_FRAMES = 8

    // Oboe input presets
    const val PRESET_GENERIC = 1
    const val PRESET_CAMCORDER = 5
    const val PRESET_VOICE_RECOGNITION = 6
    const val PRESET_UNPROCESSED = 9

    /** Opens output then input at the same rate. Returns the sample rate, or a negative error. */
    external fun nativeOpen(requestedRate: Int, inputPreset: Int): Int

    external fun nativeStart(
        tx: FloatArray, loop: Boolean, amplitude: Float, fadeFrames: Int,
        rxPath: String?, timingPath: String?,
    ): Int

    external fun nativeStop()
    external fun nativeClose()
    external fun nativeReadTap(dst: FloatArray): Int
    external fun nativeStats(): LongArray
    external fun nativeInfo(): String
}
