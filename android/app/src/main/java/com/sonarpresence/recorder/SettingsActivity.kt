package com.sonarpresence.recorder

import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import com.sonarpresence.dsp.SignalGen
import com.sonarpresence.web.PinAuth

/** Settings in plain words; the signal details sit under "Advanced". */
class SettingsActivity : BaseActivity() {
    private lateinit var swServer: Switch
    private lateinit var tvServerInfo: TextView
    private lateinit var btnPort: Button
    private lateinit var tvCheck: TextView
    private lateinit var tvCheckDetail: TextView
    private lateinit var btnCheck: Button
    private lateinit var btnUseBand: Button
    private lateinit var sbLoud: SeekBar
    private lateinit var tvLoud: TextView
    private lateinit var etCountdown: EditText
    private lateinit var etF0: EditText
    private lateinit var etF1: EditText
    private lateinit var etChirpMs: EditText
    private lateinit var spPeriod: Spinner
    private lateinit var spPreset: Spinner

    private val periods = intArrayOf(1024, 2048, 4096)
    private val presets = intArrayOf(
        NativeEngine.PRESET_UNPROCESSED, NativeEngine.PRESET_VOICE_RECOGNITION,
        NativeEngine.PRESET_CAMCORDER, NativeEngine.PRESET_GENERIC,
    )
    private var suggestedBand: Pair<Double, Double>? = null
    private var binding = false
    private val ui = Handler(Looper.getMainLooper())
    private val poll = object : Runnable {
        override fun run() {
            showServer()
            ui.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setScreen(R.layout.activity_settings)
        swServer = view(R.id.swServer)
        tvServerInfo = view(R.id.tvServerInfo)
        btnPort = view(R.id.btnPort)
        tvCheck = view(R.id.tvCheck)
        tvCheckDetail = view(R.id.tvCheckDetail)
        btnCheck = view(R.id.btnCheck)
        btnUseBand = view(R.id.btnUseBand)
        sbLoud = view(R.id.sbLoud)
        tvLoud = view(R.id.tvLoud)
        etCountdown = view(R.id.etCountdown)
        etF0 = view(R.id.etF0)
        etF1 = view(R.id.etF1)
        etChirpMs = view(R.id.etChirpMs)
        spPeriod = view(R.id.spPeriod)
        spPreset = view(R.id.spPreset)

        spPeriod.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            periods.map { p -> getString(R.string.period_item, p, SignalGen.maxRangeMeters(48000, p)) })
        spPreset.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            resources.getStringArray(R.array.mic_modes).toList())

        // Browser access
        swServer.setOnCheckedChangeListener { _, on ->
            if (binding) return@setOnCheckedChangeListener
            if (on) {
                withPermissions {
                    ServerSettings.load(this).copy(enabled = true).save(this)
                    SonarService.serverOn(this)
                }
            } else {
                ServerSettings.load(this).copy(enabled = false).save(this)
                SonarService.serverOff(this)
            }
            ui.postDelayed({ showServer() }, 600)
        }
        view<Button>(R.id.btnNewPin).setOnClickListener {
            ServerSettings.load(this).copy(pin = PinAuth.newPin()).save(this)
            SonarService.instance?.revokeSessions()
            showServer()
            toast(getString(R.string.server_pin_changed))
        }
        btnPort.setOnClickListener { askPort() }

        // Sound check
        btnCheck.setOnClickListener { withPermissions { deviceCheck() } }
        btnUseBand.setOnClickListener {
            suggestedBand?.let {
                etF0.setText(it.first.toInt().toString())
                etF1.setText(it.second.toInt().toString())
                saveSignal()
                toast(getString(R.string.check_used))
            }
        }

        // Loudness
        sbLoud.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                showLoud(p)
                if (fromUser) SonarSettings.load(this@SettingsActivity).copy(amplitude = (p + 1) / 10f).save(this@SettingsActivity)
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })

        // Language
        val rgLang = view<RadioGroup>(R.id.rgLang)
        rgLang.check(when (AppLocale.get(this)) { "en" -> R.id.rbLangEn; "ar" -> R.id.rbLangAr; else -> R.id.rbLangSystem })
        rgLang.setOnCheckedChangeListener { _, id ->
            val lang = when (id) { R.id.rbLangEn -> "en"; R.id.rbLangAr -> "ar"; else -> "" }
            if (lang != AppLocale.get(this)) {
                saveSignal()
                AppLocale.set(this, lang)
                recreate()
            }
        }

        // Advanced
        val adv = view<View>(R.id.groupAdvanced)
        val btnAdv = view<TextView>(R.id.btnAdvanced)
        btnAdv.setOnClickListener {
            val show = adv.visibility != View.VISIBLE
            adv.visibility = if (show) View.VISIBLE else View.GONE
            btnAdv.setText(if (show) R.string.adv_hide else R.string.adv_show)
        }
        view<Button>(R.id.btnDefaults).setOnClickListener {
            val d = SonarSettings()
            d.save(this)
            showSettings(d)
            toast(getString(R.string.adv_reset_done))
        }

        showSettings(SonarSettings.load(this))
        view<TextView>(R.id.tvAbout).text = getString(R.string.about_body, BuildConfig.VERSION_NAME, SonarController.modelInfo)
        view<TextView>(R.id.tvStorage).text = getString(R.string.storage_where)
    }

    override fun onResume() {
        super.onResume()
        ui.post(poll)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(poll)
        saveSignal()
    }

    private fun showSettings(s: SonarSettings) {
        etF0.setText(s.f0Hz.toInt().toString())
        etF1.setText(s.f1Hz.toInt().toString())
        etChirpMs.setText(s.chirpMs.toString())
        etCountdown.setText(s.countdownS.toString())
        spPeriod.setSelection(periods.indexOf(s.periodSamples).coerceAtLeast(0))
        spPreset.setSelection(presets.indexOf(s.inputPreset).coerceAtLeast(0))
        sbLoud.progress = ((s.amplitude * 10).toInt() - 1).coerceIn(0, 9)
        showLoud(sbLoud.progress)
    }

    private fun showLoud(p: Int) {
        val amp = (p + 1) / 10f
        val word = getString(when {
            amp <= 0.3f -> R.string.loud_quiet
            amp <= 0.6f -> R.string.loud_normal
            else -> R.string.loud_loud
        })
        tvLoud.text = getString(R.string.loud_value, word, (amp * 100).toInt())
    }

    /** Saves the advanced fields if they make sense; otherwise keeps the old values and says why. */
    private fun saveSignal() {
        val old = SonarSettings.load(this)
        val s = try {
            old.copy(
                f0Hz = etF0.text.toString().toDouble(),
                f1Hz = etF1.text.toString().toDouble(),
                chirpMs = etChirpMs.text.toString().toDouble(),
                periodSamples = periods[spPeriod.selectedItemPosition.coerceAtLeast(0)],
                inputPreset = presets[spPreset.selectedItemPosition.coerceAtLeast(0)],
                countdownS = (etCountdown.text.toString().toIntOrNull() ?: old.countdownS).coerceIn(0, 120),
            )
        } catch (e: NumberFormatException) {
            toast(getString(R.string.adv_bad_number))
            return
        }
        val err = s.validate(48000)
        if (err != null) {
            toast(err)
            return
        }
        if (s != old) s.save(this)
    }

    private fun showServer() {
        val ss = ServerSettings.load(this)
        val running = SonarService.serverRunning
        binding = true
        if (swServer.isChecked != ss.enabled) swServer.isChecked = ss.enabled
        binding = false
        btnPort.setTextIfChanged(getString(R.string.server_port, ss.port))
        val err = SonarService.serverError
        tvServerInfo.setTextIfChanged(when {
            running -> {
                val urls = NetUtil.urls(SonarService.serverPort)
                if (urls.isEmpty()) getString(R.string.server_on_no_net, ss.pin)
                else getString(R.string.server_on, urls.joinToString("\n"), ss.pin)
            }
            ss.enabled && err != null -> err
            ss.enabled -> getString(R.string.server_starting)
            else -> getString(R.string.server_off, ss.pin)
        })
    }

    private fun askPort() {
        val ss = ServerSettings.load(this)
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(ss.port.toString())
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = FrameLayout(this).apply { setPadding(pad, pad / 2, pad, 0); addView(input) }
        AlertDialog.Builder(this)
            .setTitle(R.string.server_port_title)
            .setMessage(R.string.server_port_body)
            .setView(box)
            .setPositiveButton(R.string.save) { _, _ ->
                val p = input.text.toString().toIntOrNull()
                if (p == null || p !in 1024..65535) {
                    toast(getString(R.string.server_port_bad))
                } else if (p != ss.port) {
                    ss.copy(port = p).save(this)
                    if (SonarService.serverRunning || ss.enabled) SonarService.serverRestart(this)
                    ui.postDelayed({ showServer() }, 600)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun deviceCheck() {
        if (SonarController.isBusy) {
            toast(getString(R.string.err_busy))
            return
        }
        saveSignal()
        val s = SonarSettings.load(this)
        btnCheck.isEnabled = false
        btnUseBand.visibility = View.GONE
        tvCheck.visibility = View.VISIBLE
        tvCheck.setText(R.string.check_running)
        tvCheckDetail.visibility = View.GONE
        SonarController.runDeviceCheck(this, s) { res, err ->
            btnCheck.isEnabled = true
            if (res == null) {
                tvCheck.text = getString(R.string.check_failed, err ?: "?")
                return@runDeviceCheck
            }
            val good = res.bands.filter { it.snrDb >= 15 }.maxOfOrNull { it.freqHz }
            suggestedBand = res.recommended
            tvCheck.text = when {
                res.recommended != null -> getString(R.string.check_good,
                    res.recommended.first / 1000, res.recommended.second / 1000)
                good != null -> getString(R.string.check_weak, good / 1000)
                else -> getString(R.string.check_bad)
            }
            btnUseBand.visibility = if (res.recommended != null &&
                (res.recommended.first != s.f0Hz || res.recommended.second != s.f1Hz)) View.VISIBLE else View.GONE
            val sb = StringBuilder(" kHz   SNR dB\n")
            for (b in res.bands) {
                val bars = "#".repeat((b.snrDb / 3).toInt().coerceIn(0, 20))
                sb.append(String.format(java.util.Locale.US, "%5.1f  %5.1f  %s\n", b.freqHz / 1000, b.snrDb, bars))
            }
            tvCheckDetail.text = sb.toString().trimEnd()
            tvCheckDetail.visibility = View.VISIBLE
        }
    }
}
