package com.sonarpresence.recorder

import android.content.Context

/** Transmit and session settings, saved in SharedPreferences. */
data class SonarSettings(
    val f0Hz: Double = 18000.0,
    val f1Hz: Double = 22000.0,
    val chirpMs: Double = 10.0,
    val periodSamples: Int = 2048,
    val amplitude: Float = 0.5f,
    val inputPreset: Int = NativeEngine.PRESET_UNPROCESSED,
    val countdownS: Int = 10,
    val durationS: Int = 60,
    val fadeMs: Int = 200,
) {
    fun chirpSamples(fs: Int) = minOf((chirpMs / 1000.0 * fs).toInt(), periodSamples)

    /** Returns an error message, or null when the settings can be used at this rate. */
    fun validate(fs: Int): String? = when {
        f0Hz < 1000 || f1Hz <= f0Hz -> "Band must go upward, for example 18000 to 22000 Hz."
        f1Hz + 500 >= fs / 2.0 -> "Upper frequency must stay below ${(fs / 2 - 500)} Hz at $fs Hz."
        periodSamples and (periodSamples - 1) != 0 -> "Period must be a power of two."
        chirpSamples(fs) < 64 -> "Chirp is too short."
        amplitude <= 0f || amplitude > 1f -> "Amplitude must be between 0 and 1."
        else -> null
    }

    fun save(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putFloat("f0", f0Hz.toFloat()).putFloat("f1", f1Hz.toFloat())
            .putFloat("chirpMs", chirpMs.toFloat()).putInt("period", periodSamples)
            .putFloat("amp", amplitude).putInt("preset", inputPreset)
            .putInt("countdown", countdownS).putInt("duration", durationS)
            .apply()
    }

    companion object {
        private const val PREFS = "sonar_settings"

        fun load(ctx: Context): SonarSettings {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val d = SonarSettings()
            return SonarSettings(
                f0Hz = p.getFloat("f0", d.f0Hz.toFloat()).toDouble(),
                f1Hz = p.getFloat("f1", d.f1Hz.toFloat()).toDouble(),
                chirpMs = p.getFloat("chirpMs", d.chirpMs.toFloat()).toDouble(),
                periodSamples = p.getInt("period", d.periodSamples),
                amplitude = p.getFloat("amp", d.amplitude),
                inputPreset = p.getInt("preset", d.inputPreset),
                countdownS = p.getInt("countdown", d.countdownS),
                durationS = p.getInt("duration", d.durationS),
            )
        }
    }
}

/** What the user says is in the room during a recording. */
data class SessionLabel(
    val label: String,          // empty | still | moving | unlabeled
    val room: String = "",
    val phonePosition: String = "",
    val people: Int = if (label == "empty") 0 else 1,
    val notes: String = "",
    val title: String = "",
)

/** Browser access (built-in web server) settings. */
data class ServerSettings(val enabled: Boolean, val pin: String, val port: Int) {
    fun save(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", enabled).putString("pin", pin).putInt("port", port).apply()
    }

    companion object {
        private const val PREFS = "server_settings"
        const val DEFAULT_PORT = 8080

        fun load(ctx: Context): ServerSettings {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            var pin = p.getString("pin", null)
            if (pin.isNullOrEmpty()) {
                pin = com.sonarpresence.web.PinAuth.newPin()
                p.edit().putString("pin", pin).apply()
            }
            return ServerSettings(p.getBoolean("enabled", false), pin, p.getInt("port", DEFAULT_PORT))
        }
    }
}
