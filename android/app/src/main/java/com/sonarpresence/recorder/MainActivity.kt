package com.sonarpresence.recorder

import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.sonarpresence.dsp.FeatureConfig
import com.sonarpresence.dsp.PresenceDetector
import com.sonarpresence.dsp.SignalGen
import kotlin.concurrent.thread

/** Home: one big answer (empty / still / moving) and one Start / Stop button. */
class MainActivity : BaseActivity(), SonarController.Listener {
    private lateinit var statusCard: LinearLayout
    private lateinit var tvStatusTitle: TextView
    private lateinit var tvStatusSub: TextView
    private lateinit var rowConfidence: View
    private lateinit var tvConfidence: TextView
    private lateinit var pbConfidence: ProgressBar
    private lateinit var btnStart: Button
    private lateinit var cbSave: CheckBox
    private lateinit var tvError: TextView
    private lateinit var cardGuide: View
    private lateinit var cardVolume: View
    private lateinit var tvVolume: TextView
    private lateinit var cardServer: View
    private lateinit var tvServer: TextView
    private lateinit var btnRadar: TextView
    private lateinit var cardRadar: View
    private lateinit var rangeView: RangeTimeView
    private lateinit var tvTech: TextView
    private lateinit var navRecordings: TextView

    private val ui = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("app_prefs", Context.MODE_PRIVATE) }
    private var shownState: RoomState? = null
    private var shownBusy: Boolean? = null

    private val poll = object : Runnable {
        override fun run() {
            refresh()
            ui.postDelayed(this, 300)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setScreen(R.layout.activity_main)
        statusCard = view(R.id.statusCard)
        tvStatusTitle = view(R.id.tvStatusTitle)
        tvStatusSub = view(R.id.tvStatusSub)
        rowConfidence = view(R.id.rowConfidence)
        tvConfidence = view(R.id.tvConfidence)
        pbConfidence = view(R.id.pbConfidence)
        btnStart = view(R.id.btnStart)
        cbSave = view(R.id.cbSave)
        tvError = view(R.id.tvError)
        cardGuide = view(R.id.cardGuide)
        cardVolume = view(R.id.cardVolume)
        tvVolume = view(R.id.tvVolume)
        cardServer = view(R.id.cardServer)
        tvServer = view(R.id.tvServer)
        btnRadar = view(R.id.btnRadar)
        cardRadar = view(R.id.cardRadar)
        rangeView = view(R.id.rangeView)
        tvTech = view(R.id.tvTech)
        navRecordings = view(R.id.navRecordings)

        val cfg = FeatureConfig()
        val mpl = SignalGen.metersPerLag(48000)
        rangeView.setRange(cfg.k0 * mpl, (cfg.k0 + cfg.lags) * mpl, cfg.bins)

        cardGuide.visibility = if (prefs.getBoolean("guide_done", false)) View.GONE else View.VISIBLE
        view<Button>(R.id.btnGuideOk).setOnClickListener {
            prefs.edit().putBoolean("guide_done", true).apply()
            cardGuide.visibility = View.GONE
        }
        view<Button>(R.id.btnVolume).setOnClickListener {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.setStreamVolume(AudioManager.STREAM_MUSIC, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC), AudioManager.FLAG_SHOW_UI)
            refresh()
        }
        cbSave.isChecked = prefs.getBoolean("save_live", false)
        cbSave.setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean("save_live", on).apply() }

        btnStart.setOnClickListener {
            if (SonarController.isBusy) SonarService.stop(this) else withPermissions { startLive() }
        }
        btnRadar.setOnClickListener {
            val show = cardRadar.visibility != View.VISIBLE
            cardRadar.visibility = if (show) View.VISIBLE else View.GONE
            btnRadar.setText(if (show) R.string.radar_hide else R.string.radar_show)
            prefs.edit().putBoolean("radar", show).apply()
        }
        if (prefs.getBoolean("radar", false)) btnRadar.performClick()

        view<View>(R.id.navRecord).setOnClickListener { startActivity(Intent(this, RecordActivity::class.java)) }
        navRecordings.setOnClickListener { startActivity(Intent(this, RecordingsActivity::class.java)) }
        view<View>(R.id.navSettings).setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }

        thread { SonarController.loadModel(applicationContext) }
    }

    override fun onResume() {
        super.onResume()
        SonarController.listener = this
        // Browser access was left on: bring the server back (the app was closed or the phone restarted).
        if (ServerSettings.load(this).enabled && !SonarService.serverRunning && hasMicPermission()) {
            SonarService.serverOn(this)
        }
        shownState = null
        shownBusy = null
        ui.post(poll)
    }

    override fun onPause() {
        super.onPause()
        SonarController.listener = null
        ui.removeCallbacks(poll)
    }

    private fun hasMicPermission() =
        checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun startLive() {
        val s = SonarSettings.load(this)
        rangeView.clear()
        val req = if (cbSave.isChecked) {
            SonarController.RunRequest(s.copy(countdownS = 0, durationS = 0), SessionLabel("unlabeled"), record = true)
        } else {
            SonarController.RunRequest(s, null, record = false)
        }
        SonarService.start(this, req)
    }

    // ---- live updates (processing thread) ----

    override fun onColumn(column: FloatArray) {
        if (cardRadar.visibility == View.VISIBLE) rangeView.addColumn(column)
    }

    override fun onDetection(result: PresenceDetector.Result) {
        ui.post { refresh() }
    }

    private fun refresh() {
        val c = SonarController
        val state = RoomState.now()
        if (state != shownState) {
            shownState = state
            tvStatusTitle.setText(state.title)
            val fg = getColor(state.fg)
            tvStatusTitle.setTextColor(fg)
            tvStatusSub.setTextColor(fg)
            tvConfidence.setTextColor(fg)
            (statusCard.background.mutate() as GradientDrawable).setColor(getColor(state.bg))
            pbConfidence.progressTintList = android.content.res.ColorStateList.valueOf(fg)
        }

        // second line: what is going on, in words
        val elapsed = (SystemClock.elapsedRealtime() - c.runStartMs) / 1000
        tvStatusSub.setTextIfChanged(when (state) {
            RoomState.COUNTDOWN -> getString(R.string.st_countdown_sub_n, c.countdownLeft)
            RoomState.EMPTY, RoomState.STILL, RoomState.MOVING, RoomState.STARTING -> {
                val base = getString(state.sub)
                val time = RecordingStore.formatDuration(elapsed.toDouble())
                if (c.mode == SonarController.Mode.RECORDING) getString(R.string.st_sub_saving, base, time)
                else getString(R.string.st_sub_time, base, time)
            }
            RoomState.NO_MODEL -> c.detectionNote ?: getString(state.sub)
            else -> getString(state.sub)
        })

        val d = c.lastDetection
        if (d != null && c.isBusy && state != RoomState.COUNTDOWN) {
            val pct = (RoomState.confidence(d) * 100).toInt()
            rowConfidence.visibility = View.VISIBLE
            tvConfidence.setTextIfChanged(getString(R.string.confidence, pct))
            pbConfidence.progress = pct
        } else {
            rowConfidence.visibility = View.GONE
        }

        val busy = c.isBusy
        if (busy != shownBusy) {
            shownBusy = busy
            btnStart.setText(if (busy) R.string.stop else R.string.start)
            btnStart.setBackgroundResource(if (busy) R.drawable.bg_round_stop else R.drawable.bg_round_start)
        }
        btnStart.isEnabled = c.mode != SonarController.Mode.DEVICE_CHECK
        cbSave.isEnabled = !busy

        val err = c.lastError
        tvError.visibility = if (err != null && !busy) View.VISIBLE else View.GONE
        tvError.setTextIfChanged(err ?: "")

        val (vol, max) = c.mediaVolume(this)
        if (vol < max) {
            cardVolume.visibility = View.VISIBLE
            tvVolume.setTextIfChanged(getString(R.string.volume_low, vol, max))
        } else {
            cardVolume.visibility = View.GONE
        }

        if (SonarService.serverRunning) {
            cardServer.visibility = View.VISIBLE
            val url = NetUtil.urls(SonarService.serverPort).firstOrNull()
            tvServer.setTextIfChanged(if (url != null) getString(R.string.server_banner, url, ServerSettings.load(this).pin)
                else getString(R.string.server_banner_no_net))
        } else {
            cardServer.visibility = View.GONE
        }

        navRecordings.setTextIfChanged(getString(R.string.nav_recordings_n, RecordingStore.count(this)))

        if (cardRadar.visibility == View.VISIBLE) {
            tvTech.setTextIfChanged(buildString {
                if (busy) append("${c.sampleRate} Hz · frame ${c.frames} · ")
                append(if (c.lag >= 0) "direct path locked" else "direct path: waiting")
                d?.let { r ->
                    append("\n")
                    append(c.classNames.indices.joinToString("  ") { "%s %.2f".format(c.classNames[it], r.smoothed[it]) })
                }
                append("\n").append(c.modelInfo)
            })
        }
    }
}
