package com.sonarpresence.recorder

import android.content.Context
import android.os.Build
import com.sonarpresence.dsp.PresenceDetector
import com.sonarpresence.dsp.WavIO
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * One recording session folder:
 *   metadata.json, rx.wav (written by the C++ engine), tx_reference.wav, timing.csv,
 *   detections.csv (live model output during the recording).
 * Format documented in README.md and read by python/sonar/session_io.py.
 */
class SessionWriter private constructor(val dir: File, private val meta: JSONObject, classes: List<String>) {
    val rxFile = File(dir, "rx.wav")
    val timingFile = File(dir, "timing.csv")
    private val detections: BufferedWriter = File(dir, "detections.csv").bufferedWriter().also { w ->
        w.write("frame,time_s," + classes.joinToString(",") { "p_$it" } + ",presence_probability,person_present\n")
    }

    @Synchronized
    fun writeDetection(r: PresenceDetector.Result, secondsPerFrame: Double) {
        val sb = StringBuilder()
        sb.append(r.frame).append(',').append(String.format(Locale.US, "%.3f", r.frame * secondsPerFrame))
        for (p in r.raw) sb.append(',').append(String.format(Locale.US, "%.4f", p))
        sb.append(',').append(String.format(Locale.US, "%.4f", r.presenceProbability))
        sb.append(',').append(if (r.personPresent) 1 else 0).append('\n')
        detections.write(sb.toString())
    }

    @Synchronized
    fun finish(stats: LongArray, engineInfo: String, stoppedBy: String, error: String?) {
        runCatching { detections.close() }
        val end = System.currentTimeMillis()
        meta.put("end_wall_ms", end)
        meta.put("duration_s", (end - meta.getLong("start_wall_ms")) / 1000.0)
        meta.put("stopped_by", stoppedBy)
        if (error != null) meta.put("error", error)
        meta.put("complete", error == null)
        val st = JSONObject()
        st.put("output_frames", stats[NativeEngine.OUT_FRAMES])
        st.put("input_frames", stats[NativeEngine.IN_FRAMES])
        st.put("rx_wav_frames", stats[NativeEngine.WAV_FRAMES])
        st.put("output_xruns", stats[NativeEngine.OUT_XRUNS])
        st.put("input_xruns", stats[NativeEngine.IN_XRUNS])
        st.put("capture_overflow_frames", stats[NativeEngine.CAPTURE_OVERFLOW])
        st.put("disconnected", stats[NativeEngine.DISCONNECTED] != 0L)
        meta.put("stats", st)
        runCatching { meta.put("audio", JSONObject(engineInfo)) }
        write()
    }

    private fun write() = File(dir, "metadata.json").writeText(meta.toString(2))

    companion object {
        fun sessionsRoot(ctx: Context): File =
            (ctx.getExternalFilesDir("sessions") ?: File(ctx.filesDir, "sessions")).also { it.mkdirs() }

        fun create(
            ctx: Context, settings: SonarSettings, label: SessionLabel, fs: Int, tx: FloatArray,
            modelClasses: List<String>, volume: Pair<Int, Int>,
        ): SessionWriter {
            val now = Date()
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(now)
            val safe = label.label.replace(Regex("[^A-Za-z0-9_-]"), "_")
            val dir = File(sessionsRoot(ctx), "${stamp}_$safe").also { it.mkdirs() }
            WavIO.writeFloat32(File(dir, "tx_reference.wav"), tx, fs)
            val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).apply {
                timeZone = TimeZone.getDefault()
            }.format(now)
            val meta = JSONObject().apply {
                put("schema_version", 1)
                put("app_version", BuildConfig.VERSION_NAME)
                put("session_id", dir.name)
                put("label", label.label)
                put("room", label.room)
                put("phone_position", label.phonePosition)
                put("people_count", label.people)
                put("notes", label.notes)
                put("title", label.title)
                put("start_wall_time", iso)
                put("start_wall_ms", now.time)
                put("countdown_s", settings.countdownS)
                put("planned_duration_s", settings.durationS)
                put("complete", false)
                put("device", JSONObject().apply {
                    put("manufacturer", Build.MANUFACTURER)
                    put("model", Build.MODEL)
                    put("android_sdk", Build.VERSION.SDK_INT)
                    put("android_release", Build.VERSION.RELEASE)
                })
                put("media_volume", JSONObject().apply {
                    put("current", volume.first); put("max", volume.second)
                })
                put("signal", JSONObject().apply {
                    put("type", "fmcw_linear_chirp")
                    put("f0_hz", settings.f0Hz)
                    put("f1_hz", settings.f1Hz)
                    put("chirp_samples", settings.chirpSamples(fs))
                    put("period_samples", settings.periodSamples)
                    put("sample_rate", fs)
                    put("amplitude", settings.amplitude.toDouble())
                    put("taper_fraction", 0.2)
                    put("fade_in_ms", settings.fadeMs)
                    put("input_preset", settings.inputPreset)
                })
                put("files", JSONObject().apply {
                    put("rx", "rx.wav")
                    put("tx_reference", "tx_reference.wav")
                    put("timing", "timing.csv")
                    put("detections", "detections.csv")
                })
            }
            return SessionWriter(dir, meta, modelClasses).also { it.write() }
        }
    }
}
