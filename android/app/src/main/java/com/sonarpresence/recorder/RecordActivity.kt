package com.sonarpresence.recorder

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.RadioGroup
import android.widget.TextView

/** Guided recording of labelled training data: pick what is in the room, pick a length, record. */
class RecordActivity : BaseActivity() {
    private lateinit var groupSetup: View
    private lateinit var groupProgress: View
    private lateinit var groupDone: View
    private lateinit var rgLabel: RadioGroup
    private lateinit var rgDuration: RadioGroup
    private lateinit var cbCountdown: CheckBox
    private lateinit var tvCounts: TextView
    private lateinit var tvProgressTitle: TextView
    private lateinit var tvBig: TextView
    private lateinit var pbRecord: ProgressBar
    private lateinit var tvProgressHint: TextView
    private lateinit var tvDone: TextView
    private lateinit var etTitle: EditText
    private lateinit var etRoom: EditText
    private lateinit var etPosition: EditText
    private lateinit var etNotes: EditText

    private val ui = Handler(Looper.getMainLooper())
    private val durations = mapOf(R.id.rb30 to 30, R.id.rb60 to 60, R.id.rb120 to 120, R.id.rb300 to 300)
    /** True after this screen started a recording, until we have shown the result. */
    private var started = false

    private val poll = object : Runnable {
        override fun run() {
            refresh()
            ui.postDelayed(this, 250)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setScreen(R.layout.activity_record)
        groupSetup = view(R.id.groupSetup)
        groupProgress = view(R.id.groupProgress)
        groupDone = view(R.id.groupDone)
        rgLabel = view(R.id.rgLabel)
        rgDuration = view(R.id.rgDuration)
        cbCountdown = view(R.id.cbCountdown)
        tvCounts = view(R.id.tvCounts)
        tvProgressTitle = view(R.id.tvProgressTitle)
        tvBig = view(R.id.tvBig)
        pbRecord = view(R.id.pbRecord)
        tvProgressHint = view(R.id.tvProgressHint)
        tvDone = view(R.id.tvDone)
        etTitle = view(R.id.etTitle)
        etRoom = view(R.id.etRoom)
        etPosition = view(R.id.etPosition)
        etNotes = view(R.id.etNotes)

        val s = SonarSettings.load(this)
        val prefs = getSharedPreferences("record_prefs", MODE_PRIVATE)
        cbCountdown.text = getString(R.string.record_countdown, maxOf(s.countdownS, 3))
        cbCountdown.isChecked = prefs.getBoolean("countdown", true)
        rgDuration.check(durations.entries.firstOrNull { it.value == s.durationS }?.key ?: R.id.rb60)
        etRoom.setText(prefs.getString("room", ""))
        etPosition.setText(prefs.getString("position", ""))

        view<TextView>(R.id.btnMore).setOnClickListener {
            val g = view<View>(R.id.groupMore)
            g.visibility = if (g.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        view<Button>(R.id.btnRecord).setOnClickListener { withPermissions { startRecording() } }
        view<Button>(R.id.btnStop).setOnClickListener { SonarService.stop(this) }
        view<Button>(R.id.btnAnother).setOnClickListener {
            started = false
            etTitle.setText("")
            updateCounts()
            refresh()
        }
        view<Button>(R.id.btnSeeAll).setOnClickListener {
            startActivity(Intent(this, RecordingsActivity::class.java))
            finish()
        }
        // A recording already running (for example started from the browser) shows its progress.
        started = SonarController.isBusy && SonarController.request?.record == true
    }

    override fun onResume() {
        super.onResume()
        updateCounts()
        ui.post(poll)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(poll)
    }

    private fun startRecording() {
        if (SonarController.isBusy) {
            toast(getString(R.string.err_busy))
            return
        }
        val label = when (rgLabel.checkedRadioButtonId) {
            R.id.rbEmpty -> "empty"
            R.id.rbStill -> "still"
            R.id.rbMoving -> "moving"
            else -> {
                toast(getString(R.string.record_pick_label))
                return
            }
        }
        val base = SonarSettings.load(this)
        val duration = durations[rgDuration.checkedRadioButtonId] ?: 60
        val countdown = if (cbCountdown.isChecked) maxOf(base.countdownS, 3) else 0
        getSharedPreferences("record_prefs", MODE_PRIVATE).edit()
            .putBoolean("countdown", cbCountdown.isChecked)
            .putString("room", etRoom.text.toString().trim())
            .putString("position", etPosition.text.toString().trim())
            .apply()
        base.copy(durationS = duration).save(this)
        val s = base.copy(durationS = duration, countdownS = countdown)
        val l = SessionLabel(label, etRoom.text.toString().trim(), etPosition.text.toString().trim(),
            notes = etNotes.text.toString().trim(), title = etTitle.text.toString().trim())
        started = true
        SonarService.start(this, SonarController.RunRequest(s, l, record = true))
        refresh()
    }

    private fun refresh() {
        val c = SonarController
        val recording = c.isBusy && c.request?.record == true
        val showProgress = recording || (started && SonarController.pending != null)
        groupProgress.visibility = if (showProgress) View.VISIBLE else View.GONE
        groupDone.visibility = if (!showProgress && started) View.VISIBLE else View.GONE
        groupSetup.visibility = if (!showProgress && !started) View.VISIBLE else View.GONE

        if (recording) {
            val req = c.request!!
            val labelName = RecordingStore.labelName(this, req.label?.label ?: "unlabeled")
            if (c.mode == SonarController.Mode.COUNTDOWN) {
                tvProgressTitle.setTextIfChanged(getString(R.string.record_get_ready, labelName))
                tvBig.setTextIfChanged(c.countdownLeft.toString())
                pbRecord.progress = 0
                tvProgressHint.setTextIfChanged(getString(if (req.label?.label == "empty") R.string.record_leave else R.string.record_take_place))
            } else {
                val elapsed = (SystemClock.elapsedRealtime() - c.runStartMs) / 1000.0
                val total = req.settings.durationS
                tvProgressTitle.setTextIfChanged(getString(R.string.record_now, labelName))
                tvBig.setTextIfChanged(if (total > 0) RecordingStore.formatDuration(total - elapsed) else RecordingStore.formatDuration(elapsed))
                pbRecord.progress = if (total > 0) (elapsed / total * 1000).toInt().coerceIn(0, 1000) else 0
                tvProgressHint.setTextIfChanged(getString(R.string.record_keep_still))
            }
        } else if (started && groupDone.visibility == View.VISIBLE) {
            val err = c.lastError
            val last = c.lastSessionDir?.let { RecordingStore.get(this, it.name) }
            tvDone.setTextIfChanged(when {
                err != null -> getString(R.string.record_failed, err)
                last != null -> getString(R.string.record_saved, RecordingStore.displayTitle(this, last),
                    RecordingStore.formatDuration(last.durationS))
                else -> getString(R.string.record_saved_short)
            })
        }
    }

    private fun updateCounts() {
        val n = RecordingStore.counts(this)
        tvCounts.text = getString(R.string.record_counts, n["empty"] ?: 0, n["still"] ?: 0, n["moving"] ?: 0)
    }
}
