package com.sonarpresence.recorder

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.sonarpresence.dsp.FeatureConfig
import com.sonarpresence.dsp.PresenceDetector
import com.sonarpresence.dsp.SignalGen
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.concurrent.thread

class MainActivity : Activity(), SonarController.Listener {
    private lateinit var tvPresence: TextView
    private lateinit var tvProbs: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvCheck: TextView
    private lateinit var tvSessions: TextView
    private lateinit var tvModel: TextView
    private lateinit var rangeView: RangeTimeView
    private lateinit var btnLive: Button
    private lateinit var btnRecord: Button
    private lateinit var btnCheck: Button
    private lateinit var btnUseBand: Button
    private lateinit var btnExport: Button
    private lateinit var rgLabel: RadioGroup
    private lateinit var etRoom: EditText
    private lateinit var etPosition: EditText
    private lateinit var etPeople: EditText
    private lateinit var etNotes: EditText
    private lateinit var etCountdown: EditText
    private lateinit var etDuration: EditText
    private lateinit var etF0: EditText
    private lateinit var etF1: EditText
    private lateinit var etChirpMs: EditText
    private lateinit var etAmplitude: EditText
    private lateinit var spPeriod: Spinner
    private lateinit var spPreset: Spinner

    private val periods = intArrayOf(1024, 2048, 4096)
    private val presets = intArrayOf(
        NativeEngine.PRESET_UNPROCESSED, NativeEngine.PRESET_VOICE_RECOGNITION,
        NativeEngine.PRESET_CAMCORDER, NativeEngine.PRESET_GENERIC,
    )
    private val ui = Handler(Looper.getMainLooper())
    private var pendingAction: (() -> Unit)? = null
    private var suggestedBand: Pair<Double, Double>? = null
    private var exporting = false

    private val poll = object : Runnable {
        override fun run() {
            refresh()
            ui.postDelayed(this, 250)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        // Android 15+ draws apps edge to edge: keep the controls clear of the
        // navigation bar, the display cutout and the keyboard.
        val content = findViewById<View>(android.R.id.content)
        ViewCompat.setOnApplyWindowInsetsListener(content) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, 0, bars.right, bars.bottom)
            insets
        }
        tvPresence = view<TextView>(R.id.tvPresence)
        tvProbs = view<TextView>(R.id.tvProbs)
        tvStatus = view<TextView>(R.id.tvStatus)
        tvCheck = view<TextView>(R.id.tvCheck)
        tvSessions = view<TextView>(R.id.tvSessions)
        tvModel = view<TextView>(R.id.tvModel)
        rangeView = view<RangeTimeView>(R.id.rangeView)
        btnLive = view<Button>(R.id.btnLive)
        btnRecord = view<Button>(R.id.btnRecord)
        btnCheck = view<Button>(R.id.btnCheck)
        btnUseBand = view<Button>(R.id.btnUseBand)
        btnExport = view<Button>(R.id.btnExport)
        rgLabel = view<RadioGroup>(R.id.rgLabel)
        etRoom = view<EditText>(R.id.etRoom)
        etPosition = view<EditText>(R.id.etPosition)
        etPeople = view<EditText>(R.id.etPeople)
        etNotes = view<EditText>(R.id.etNotes)
        etCountdown = view<EditText>(R.id.etCountdown)
        etDuration = view<EditText>(R.id.etDuration)
        etF0 = view<EditText>(R.id.etF0)
        etF1 = view<EditText>(R.id.etF1)
        etChirpMs = view<EditText>(R.id.etChirpMs)
        etAmplitude = view<EditText>(R.id.etAmplitude)
        spPeriod = view<Spinner>(R.id.spPeriod)
        spPreset = view<Spinner>(R.id.spPreset)

        spPeriod.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            periods.map { p -> "$p samples (max range %.1f m at 48 kHz)".format(SignalGen.maxRangeMeters(48000, p)) })
        spPreset.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            listOf("Unprocessed (recommended)", "Voice recognition", "Camcorder", "Generic"))
        showSettings(SonarSettings.load(this))

        val cfg = FeatureConfig()
        val mpl = SignalGen.metersPerLag(48000)
        rangeView.setRange(cfg.k0 * mpl, (cfg.k0 + cfg.lags) * mpl, cfg.bins)

        btnLive.setOnClickListener {
            if (running()) SonarService.stop(this) else withPermissions { startLive() }
        }
        btnRecord.setOnClickListener {
            if (running()) SonarService.stop(this) else withPermissions { startRecording() }
        }
        btnCheck.setOnClickListener { withPermissions { deviceCheck() } }
        btnUseBand.setOnClickListener {
            suggestedBand?.let {
                etF0.setText(it.first.toInt().toString())
                etF1.setText(it.second.toInt().toString())
                Toast.makeText(this, "Band set. Retrain the model if you change it from 18000 to 22000 Hz.", Toast.LENGTH_LONG).show()
            }
        }
        btnExport.setOnClickListener { export() }
        thread { SonarController.loadModel(applicationContext) }
    }

    override fun onResume() {
        super.onResume()
        SonarController.listener = this
        ui.post(poll)
    }

    override fun onPause() {
        super.onPause()
        SonarController.listener = null
        ui.removeCallbacks(poll)
        if (!running()) readSettings()?.save(this)
    }

    private fun running() = SonarController.mode == SonarController.Mode.LIVE ||
        SonarController.mode == SonarController.Mode.RECORDING ||
        SonarController.mode == SonarController.Mode.COUNTDOWN

    // ---- settings ----

    private fun showSettings(s: SonarSettings) {
        etF0.setText(s.f0Hz.toInt().toString())
        etF1.setText(s.f1Hz.toInt().toString())
        etChirpMs.setText(s.chirpMs.toString())
        etAmplitude.setText(s.amplitude.toString())
        etCountdown.setText(s.countdownS.toString())
        etDuration.setText(s.durationS.toString())
        spPeriod.setSelection(periods.indexOf(s.periodSamples).coerceAtLeast(0))
        spPreset.setSelection(presets.indexOf(s.inputPreset).coerceAtLeast(0))
    }

    private fun readSettings(): SonarSettings? = try {
        SonarSettings(
            f0Hz = etF0.text.toString().toDouble(),
            f1Hz = etF1.text.toString().toDouble(),
            chirpMs = etChirpMs.text.toString().toDouble(),
            periodSamples = periods[spPeriod.selectedItemPosition.coerceAtLeast(0)],
            amplitude = etAmplitude.text.toString().toFloat(),
            inputPreset = presets[spPreset.selectedItemPosition.coerceAtLeast(0)],
            countdownS = etCountdown.text.toString().toIntOrNull() ?: 0,
            durationS = etDuration.text.toString().toIntOrNull() ?: 0,
        )
    } catch (e: NumberFormatException) {
        null
    }

    private fun validSettings(): SonarSettings? {
        val s = readSettings()
        if (s == null) {
            toast("Check the signal fields: they must be numbers.")
            return null
        }
        s.validate(48000)?.let { toast(it); return null }
        s.save(this)
        return s
    }

    // ---- actions ----

    private fun startLive() {
        val s = validSettings() ?: return
        rangeView.clear()
        SonarService.start(this, SonarController.RunRequest(s, null, record = false))
    }

    private fun startRecording() {
        val s = validSettings() ?: return
        val label = when (rgLabel.checkedRadioButtonId) {
            R.id.rbEmpty -> "empty"
            R.id.rbStill -> "still"
            R.id.rbMoving -> "moving"
            R.id.rbOther -> "other"
            else -> {
                toast("Pick a label first: empty, still person, moving or other.")
                return
            }
        }
        val people = etPeople.text.toString().toIntOrNull() ?: if (label == "empty") 0 else 1
        if (label == "empty" && people > 0) {
            toast("Label is Empty but people is $people. Fix one of them.")
            return
        }
        val l = SessionLabel(label, etRoom.text.toString().trim(), etPosition.text.toString().trim(),
            people, etNotes.text.toString().trim())
        rangeView.clear()
        SonarService.start(this, SonarController.RunRequest(s, l, record = true))
    }

    private fun deviceCheck() {
        val s = validSettings() ?: return
        btnCheck.isEnabled = false
        tvCheck.text = "Playing test tones from 16 kHz upward. Keep the room quiet…"
        SonarController.runDeviceCheck(this, s) { res, err ->
            btnCheck.isEnabled = true
            if (res == null) {
                tvCheck.text = "Device check failed: ${err ?: "unknown error"}"
                return@runDeviceCheck
            }
            val sb = StringBuilder("Sample rate ${res.sampleRate} Hz\n kHz   SNR dB\n")
            for (b in res.bands) {
                val bars = "#".repeat((b.snrDb / 3).toInt().coerceIn(0, 20))
                sb.append(String.format("%5.1f  %5.1f  %s\n", b.freqHz / 1000, b.snrDb, bars))
            }
            suggestedBand = res.recommended
            if (res.recommended != null) {
                sb.append("\nSuggested band: ${res.recommended.first.toInt()} to ${res.recommended.second.toInt()} Hz")
            } else {
                sb.append("\nNo clean 2 kHz band above 17.5 kHz. Turn media volume up, remove the case, and try again.")
            }
            btnUseBand.isEnabled = res.recommended != null
            tvCheck.text = sb.toString()
        }
    }

    private fun export() {
        if (exporting) return
        if (running()) {
            toast("Stop the current run before exporting.")
            return
        }
        exporting = true
        btnExport.isEnabled = false
        toast("Zipping recordings…")
        thread {
            val zip = runCatching { Exporter.zipAll(applicationContext) }
            ui.post {
                exporting = false
                btnExport.isEnabled = true
                val f = zip.getOrNull()
                when {
                    zip.isFailure -> toast("Export failed: ${zip.exceptionOrNull()?.message}")
                    f == null -> toast("No recordings yet.")
                    else -> Exporter.share(this, f)
                }
            }
        }
    }

    // ---- permissions ----

    private fun withPermissions(action: () -> Unit) {
        val needed = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed += Manifest.permission.RECORD_AUDIO
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }
        if (needed.isEmpty()) action() else {
            pendingAction = action
            requestPermissions(needed.toTypedArray(), 1)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val action = pendingAction
        pendingAction = null
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            action?.invoke()
        } else {
            AlertDialog.Builder(this)
                .setMessage("The app needs the microphone to hear the echoes. Allow it in Settings > Apps > Sonar Presence > Permissions.")
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }

    // ---- live updates ----

    override fun onColumn(column: FloatArray) = rangeView.addColumn(column)

    override fun onDetection(result: PresenceDetector.Result) {
        ui.post { showDetection(result) }
    }

    private fun showDetection(r: PresenceDetector.Result) {
        if (r.personPresent) {
            tvPresence.text = getString(R.string.person)
            tvPresence.setBackgroundColor(Color.rgb(0xC8, 0xE6, 0xC9))
        } else {
            tvPresence.text = getString(R.string.no_person)
            tvPresence.setBackgroundColor(Color.rgb(0xE3, 0xF2, 0xFD))
        }
        val names = SonarController.classNames
        val parts = r.smoothed.indices.joinToString("   ") { i ->
            "%s %.2f".format(names.getOrElse(i) { "c$i" }, r.smoothed[i])
        }
        tvProbs.text = "$parts   |   presence %.2f".format(r.presenceProbability)
    }

    private fun refresh() {
        val c = SonarController
        val (vol, max) = c.mediaVolume(this)
        val volText = if (vol < max) "Media volume $vol/$max: set it to maximum for best range." else "Media volume max."
        val status = StringBuilder()
        when (c.mode) {
            SonarController.Mode.IDLE -> {
                status.append("Idle. ").append(volText)
                if (tvPresence.text != getString(R.string.idle) && c.lastDetection == null) {
                    tvPresence.text = getString(R.string.idle)
                    tvPresence.setBackgroundColor(Color.rgb(0xE0, 0xE0, 0xE0))
                }
            }
            SonarController.Mode.COUNTDOWN -> {
                status.append("Recording starts in ${c.countdownLeft} s.")
                tvPresence.text = "Starting in ${c.countdownLeft} s"
                tvPresence.setBackgroundColor(Color.rgb(0xFF, 0xF3, 0xE0))
            }
            SonarController.Mode.LIVE, SonarController.Mode.RECORDING -> {
                val secs = (SystemClock.elapsedRealtime() - c.runStartMs) / 1000
                status.append(if (c.mode == SonarController.Mode.RECORDING) "Recording" else "Live")
                    .append(", ${secs}s, ${c.sampleRate} Hz, frame ${c.frames}")
                    .append(if (c.lag >= 0) ", direct path locked." else ", finding direct path…")
                if (c.lastDetection == null) tvPresence.text = getString(R.string.warming_up)
                status.append(' ').append(volText)
            }
            SonarController.Mode.DEVICE_CHECK -> status.append("Device check running…")
        }
        c.detectionNote?.let { status.append("\n").append(it) }
        c.lastError?.let { status.append("\nError: ").append(it) }
        c.lastSessionDir?.let { status.append("\nLast session: ").append(it.name) }
        tvStatus.text = status.toString()

        val busy = running()
        btnLive.text = if (busy) getString(R.string.stop) else getString(R.string.start_live)
        btnRecord.text = if (busy) getString(R.string.stop) else getString(R.string.record)
        btnCheck.isEnabled = c.mode == SonarController.Mode.IDLE
        tvSessions.text = "${Exporter.sessionCount(this)} sessions saved in the app's storage."
        tvModel.text = "Model: ${c.modelInfo}"
    }

    private fun <T : View> view(id: Int): T = requireNotNull(findViewById<T>(id)) { "missing view $id" }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
