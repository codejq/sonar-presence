package com.sonarpresence.recorder

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.sonarpresence.dsp.CnnModel
import com.sonarpresence.dsp.DeviceCheck
import com.sonarpresence.dsp.EchoProcessor
import com.sonarpresence.dsp.MotionWaterfall
import com.sonarpresence.dsp.PresenceDetector
import com.sonarpresence.dsp.SignalGen
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Owns the audio engine and the processing thread. One run at a time:
 * live detection, a labelled recording (which also shows live detection) or a device check.
 */
object SonarController {
    private const val TAG = "SonarController"

    enum class Mode { IDLE, COUNTDOWN, LIVE, RECORDING, DEVICE_CHECK }

    data class RunRequest(val settings: SonarSettings, val label: SessionLabel?, val record: Boolean)

    data class CheckResult(val bands: List<DeviceCheck.Band>, val recommended: Pair<Double, Double>?, val sampleRate: Int)

    interface Listener {
        /** Called on the processing thread. [column] is reused; copy it if you keep it. */
        fun onColumn(column: FloatArray)
        fun onDetection(result: PresenceDetector.Result)
    }

    @Volatile var mode = Mode.IDLE
        private set
    @Volatile var countdownLeft = 0
    @Volatile var runStartMs = 0L
        private set
    @Volatile var lastError: String? = null
    @Volatile var lastSessionDir: File? = null
        private set
    @Volatile var pending: RunRequest? = null
    @Volatile var modelInfo = "not loaded"
        private set
    @Volatile var detectionNote: String? = null
        private set
    @Volatile var frames = 0
        private set
    @Volatile var lag = -1
        private set
    @Volatile var sampleRate = 0
        private set
    @Volatile var lastDetection: PresenceDetector.Result? = null
        private set
    @Volatile var listener: Listener? = null
    @Volatile var classNames: List<String> = listOf("empty", "still", "moving")
        private set
    /** The run that is counting down or running, for the screens and the web page. */
    @Volatile var request: RunRequest? = null
        private set
    /** True while a run has no usable model (the reason is in [detectionNote]). */
    @Volatile var detectionOff = false
        private set
    /** Folder of the recording being written, so it cannot be deleted mid-run. */
    val activeSessionDir: File? get() = session?.dir

    /** Set by the service so an engine failure also ends the foreground service. */
    @Volatile var onRunEnded: (() -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private var drain: Thread? = null
    @Volatile private var draining = false
    private var session: SessionWriter? = null

    fun setCountdown(req: RunRequest, seconds: Int) {
        request = req
        mode = Mode.COUNTDOWN
        countdownLeft = seconds
    }

    fun cancelCountdown() {
        if (mode == Mode.COUNTDOWN) {
            mode = Mode.IDLE
            request = null
        }
    }

    val isBusy get() = mode == Mode.LIVE || mode == Mode.RECORDING || mode == Mode.COUNTDOWN

    fun mediaVolume(ctx: Context): Pair<Int, Int> {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return am.getStreamVolume(AudioManager.STREAM_MUSIC) to am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
    }

    /** Loads the custom model if present (files/models/presence_model.spnn), else the built-in one. */
    fun loadModel(ctx: Context): CnnModel? {
        val custom = File(ctx.getExternalFilesDir("models"), "presence_model.spnn")
        return try {
            val m = if (custom.isFile) custom.inputStream().use { CnnModel.load(it) }
            else ctx.assets.open("presence_model.spnn").use { CnnModel.load(it) }
            val src = if (custom.isFile) "custom model file" else "built-in model"
            modelInfo = "$src, trained on: ${m.meta["trained_on"] ?: "unknown"}"
            m
        } catch (e: Exception) {
            Log.e(TAG, "model load failed", e)
            modelInfo = "model failed to load: ${e.message}"
            null
        }
    }

    private fun buildDetector(ctx: Context, fs: Int, s: SonarSettings): PresenceDetector? {
        detectionOff = true
        val m = loadModel(ctx) ?: run { detectionNote = "Detection off: no model."; return null }
        val needFs = m.meta["sample_rate"]?.toDoubleOrNull()?.toInt()
        val needP = m.meta["period_samples"]?.toDoubleOrNull()?.toInt()
        val cfg = m.featureConfig
        if (needFs != null && needFs != fs) {
            detectionNote = "Detection off: model expects $needFs Hz, this phone runs at $fs Hz. Record sessions and retrain."
            return null
        }
        if (needP != null && needP != s.periodSamples) {
            detectionNote = "Detection off: model expects a period of $needP samples."
            return null
        }
        if (cfg.k0 + cfg.lags > s.periodSamples) {
            detectionNote = "Detection off: period too short for the model's range."
            return null
        }
        val mf0 = m.meta["f0_hz"]?.toDoubleOrNull()
        val mf1 = m.meta["f1_hz"]?.toDoubleOrNull()
        detectionNote = if (mf0 != null && mf1 != null && (mf0 != s.f0Hz || mf1 != s.f1Hz))
            "Model was trained on ${mf0.toInt()} to ${mf1.toInt()} Hz; your band differs, so accuracy may drop."
        else null
        classNames = m.classes
        detectionOff = false
        return PresenceDetector(m)
    }

    @Synchronized
    fun startRun(ctx: Context, req: RunRequest): Boolean {
        if (mode == Mode.LIVE || mode == Mode.RECORDING || mode == Mode.DEVICE_CHECK) return false
        lastError = null
        lastDetection = null
        request = req
        val app = ctx.applicationContext
        val s = req.settings
        val fs = NativeEngine.nativeOpen(0, s.inputPreset)
        if (fs <= 0) return fail("Could not open the speaker and microphone (code $fs).")
        s.validate(fs)?.let { NativeEngine.nativeClose(); return fail(it) }
        sampleRate = fs
        val tx = SignalGen.chirpPeriod(fs, s.f0Hz, s.f1Hz, s.chirpSamples(fs), s.periodSamples)
        val proc = EchoProcessor(tx, fs, s.f0Hz, s.f1Hz)
        val detector = buildDetector(app, fs, s)
        val waterfall = MotionWaterfall()
        if (req.record) {
            val label = req.label ?: SessionLabel("other", "", "", 0, "")
            session = try {
                SessionWriter.create(app, s, label, fs, tx,
                    detector?.model?.classes ?: listOf("empty", "still", "moving"), mediaVolume(app))
            } catch (e: Exception) {
                NativeEngine.nativeClose()
                return fail("Could not create the session folder: ${e.message}")
            }
        }
        val fade = s.fadeMs * fs / 1000
        val r = NativeEngine.nativeStart(tx, true, s.amplitude, fade,
            session?.rxFile?.absolutePath, session?.timingFile?.absolutePath)
        if (r != 0) {
            NativeEngine.nativeClose()
            session?.finish(LongArray(9), "{}", "error", "audio start failed ($r)")
            session = null
            return fail("Could not start audio (code $r).")
        }
        frames = 0
        runStartMs = SystemClock.elapsedRealtime()
        mode = if (req.record) Mode.RECORDING else Mode.LIVE
        val secondsPerFrame = s.periodSamples.toDouble() / fs
        draining = true
        drain = thread(name = "sonar-processing") {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            val buf = FloatArray(4096)
            while (draining) {
                val n = NativeEngine.nativeReadTap(buf)
                if (n > 0) {
                    proc.push(buf, 0, n) { f ->
                        frames = f
                        lag = proc.lag
                        listener?.onColumn(waterfall.add(proc.re, proc.im))
                        detector?.onProfile(f, proc.re, proc.im)?.let { res ->
                            lastDetection = res
                            session?.writeDetection(res, secondsPerFrame)
                            listener?.onDetection(res)
                        }
                    }
                } else {
                    if (NativeEngine.nativeStats()[NativeEngine.DISCONNECTED] != 0L) {
                        main.post { stop("error", "Audio stream was disconnected (headset or another app?).") }
                        break
                    }
                    Thread.sleep(10)
                }
            }
        }
        return true
    }

    @Synchronized
    fun stop(stoppedBy: String = "user", error: String? = null) {
        if (mode == Mode.COUNTDOWN) {
            mode = Mode.IDLE
            request = null
            onRunEnded?.invoke()
            return
        }
        if (mode != Mode.LIVE && mode != Mode.RECORDING) return
        draining = false
        NativeEngine.nativeStop()
        drain?.join(2000)
        drain = null
        val stats = NativeEngine.nativeStats()
        val info = NativeEngine.nativeInfo()
        NativeEngine.nativeClose()
        session?.let {
            it.finish(stats, info, stoppedBy, error)
            lastSessionDir = it.dir
        }
        session = null
        if (error != null) lastError = error
        request = null
        mode = Mode.IDLE
        onRunEnded?.invoke()
    }

    private fun fail(msg: String): Boolean {
        lastError = msg
        request = null
        mode = Mode.IDLE
        return false
    }

    /** Plays the tone sweep, records it and reports which frequencies come back. */
    fun runDeviceCheck(ctx: Context, s: SonarSettings, done: (CheckResult?, String?) -> Unit) {
        synchronized(this) {
            if (mode != Mode.IDLE) {
                done(null, "Stop the current run first.")
                return
            }
            mode = Mode.DEVICE_CHECK
        }
        val app = ctx.applicationContext
        thread(name = "device-check") {
            var result: CheckResult? = null
            var err: String? = null
            try {
                val fs = NativeEngine.nativeOpen(0, s.inputPreset)
                if (fs <= 0) {
                    err = "Could not open audio (code $fs)."
                } else {
                    val freqs = DeviceCheck.frequencies(fs)
                    val sig = DeviceCheck.buildSignal(fs, freqs, s.amplitude.toDouble())
                    val rec = FloatArray(sig.size + 3 * fs)
                    var n = 0
                    val r = NativeEngine.nativeStart(sig, false, 1f, 0, null, null)
                    if (r != 0) {
                        err = "Could not start audio (code $r)."
                    } else {
                        val buf = FloatArray(4096)
                        val deadline = SystemClock.elapsedRealtime() + sig.size * 1000L / fs + 4000
                        var doneAt = -1L
                        fun readSome(): Int {
                            val got = NativeEngine.nativeReadTap(buf)
                            val keep = minOf(got, rec.size - n)
                            if (keep > 0) System.arraycopy(buf, 0, rec, n, keep)
                            n += keep
                            return got
                        }
                        while (SystemClock.elapsedRealtime() < deadline) {
                            val got = readSome()
                            val now = SystemClock.elapsedRealtime()
                            if (doneAt < 0 && NativeEngine.nativeStats()[NativeEngine.TX_DONE] != 0L) doneAt = now
                            if (doneAt > 0 && now - doneAt > 700) break
                            if (got == 0) Thread.sleep(10)
                        }
                        NativeEngine.nativeStop()
                        while (readSome() > 0) { /* drain what the stop flushed */ }
                    }
                    NativeEngine.nativeClose()
                    if (err == null) {
                        val bands = DeviceCheck.analyze(rec.copyOf(n), fs, freqs)
                        result = CheckResult(bands, DeviceCheck.recommend(bands, fs), fs)
                        saveCheck(app, result)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "device check failed", e)
                err = e.message ?: e.toString()
                runCatching { NativeEngine.nativeClose() }
            } finally {
                mode = Mode.IDLE
            }
            main.post { done(result, err) }
        }
    }

    private fun saveCheck(ctx: Context, r: CheckResult) {
        val dir = (ctx.getExternalFilesDir("device_checks") ?: File(ctx.filesDir, "device_checks")).also { it.mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val arr = JSONArray()
        for (b in r.bands) arr.put(JSONObject().put("freq_hz", b.freqHz).put("peak_dbfs", b.peakDbfs)
            .put("noise_dbfs", b.noiseDbfs).put("snr_db", b.snrDb))
        val o = JSONObject().put("sample_rate", r.sampleRate).put("bands", arr)
            .put("device", android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL)
        r.recommended?.let { o.put("recommended_f0_hz", it.first).put("recommended_f1_hz", it.second) }
        File(dir, "device_check_$stamp.json").writeText(o.toString(2))
    }
}
