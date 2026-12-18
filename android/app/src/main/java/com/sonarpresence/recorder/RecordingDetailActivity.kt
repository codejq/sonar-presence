package com.sonarpresence.recorder

import android.app.AlertDialog
import android.os.Bundle
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import kotlin.concurrent.thread

/** One recording: picture of the echoes, playback, rename, relabel, share and delete. */
class RecordingDetailActivity : BaseActivity() {
    private lateinit var id: String
    private var rec: Recording? = null
    private lateinit var btnPlay: Button
    private val player = WavPlayer { runOnUiThread { btnPlay.setText(R.string.play) } }
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setScreen(R.layout.activity_recording_detail)
        id = intent.getStringExtra("id") ?: run { finish(); return }
        btnPlay = view(R.id.btnPlay)
        if (!reload()) return

        btnPlay.setOnClickListener {
            val r = rec ?: return@setOnClickListener
            if (player.isPlaying) {
                player.stop()
                btnPlay.setText(R.string.play)
            } else if (SonarController.isBusy) {
                toast(getString(R.string.err_busy))
            } else {
                player.play(r.rx)
                btnPlay.setText(R.string.stop_playing)
            }
        }
        view<Button>(R.id.btnRename).setOnClickListener { rename() }
        view<Button>(R.id.btnRelabel).setOnClickListener { relabel() }
        view<View>(R.id.btnShare).setOnClickListener { share(zip = true) }
        view<Button>(R.id.btnShareZip).setOnClickListener { share(zip = true) }
        view<Button>(R.id.btnShareWav).setOnClickListener { share(zip = false) }
        view<Button>(R.id.btnDelete).setOnClickListener { delete() }
        renderMap()
    }

    override fun onPause() {
        super.onPause()
        if (player.isPlaying) {
            player.stop()
            btnPlay.setText(R.string.play)
        }
    }

    /** Shows the recording's details. Returns false (and closes) if it is gone. */
    private fun reload(): Boolean {
        val r = RecordingStore.get(this, id)
        if (r == null) {
            toast(getString(R.string.rec_gone))
            finish()
            return false
        }
        rec = r
        view<TextView>(R.id.tvHeader).text = RecordingStore.displayTitle(this, r)
        val date = DateUtils.formatDateTime(this, r.startMs,
            DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_YEAR)
        val lines = mutableListOf(
            getString(R.string.info_label, RecordingStore.labelName(this, r.label)),
            getString(R.string.info_when, date),
            getString(R.string.info_length, RecordingStore.formatDuration(r.durationS)),
            getString(R.string.info_size, Formatter.formatShortFileSize(this, r.sizeBytes)),
        )
        if (r.room.isNotEmpty()) lines += getString(R.string.info_room, r.room)
        if (r.notes.isNotEmpty()) lines += getString(R.string.info_notes, r.notes)
        if (r.device.isNotEmpty()) lines += getString(R.string.info_device, r.device)
        if (!r.complete) lines += getString(R.string.rec_incomplete_long)
        view<TextView>(R.id.tvInfo).text = lines.joinToString("\n")
        val active = r.dir == SonarController.activeSessionDir
        for (b in listOf(R.id.btnRename, R.id.btnRelabel, R.id.btnDelete)) view<Button>(b).isEnabled = !active
        btnPlay.isEnabled = r.hasAudio && !active
        view<Button>(R.id.btnShareWav).isEnabled = r.hasAudio && !active
        return true
    }

    private fun renderMap() {
        val r = rec ?: return
        val pb = view<ProgressBar>(R.id.pbMap)
        pb.visibility = View.VISIBLE
        thread {
            val res = EchoMap.render(r)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                pb.visibility = View.GONE
                res.map?.let { view<ImageView>(R.id.ivMap).setImageBitmap(it) }
                if (res.map == null) {
                    view<ImageView>(R.id.ivMap).layoutParams =
                        (view<ImageView>(R.id.ivMap).layoutParams as FrameLayout.LayoutParams).apply { height = 0 }
                }
                val strip = view<ImageView>(R.id.ivStrip)
                if (res.strip != null) strip.setImageBitmap(res.strip) else strip.visibility = View.GONE
                val det = view<TextView>(R.id.tvDetected)
                det.text = when {
                    res.personShare != null -> getString(R.string.detected_share, (res.personShare * 100).toInt())
                    else -> getString(R.string.detected_none)
                }
                if (res.map == null && res.error != null) {
                    view<TextView>(R.id.tvMapNote).text = getString(R.string.map_failed, res.error)
                }
            }
        }
    }

    private fun rename() {
        val r = rec ?: return
        val input = EditText(this).apply {
            setText(r.title)
            hint = RecordingStore.labelName(this@RecordingDetailActivity, r.label)
            setSingleLine()
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = FrameLayout(this).apply { setPadding(pad, pad / 2, pad, 0); addView(input) }
        AlertDialog.Builder(this)
            .setTitle(R.string.rename)
            .setView(box)
            .setPositiveButton(R.string.save) { _, _ ->
                if (!RecordingStore.rename(this, r.id, input.text.toString())) toast(getString(R.string.err_change))
                reload()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun relabel() {
        val r = rec ?: return
        val labels = RecordingStore.LABELS
        val names = labels.map { RecordingStore.labelName(this, it) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.change_label)
            .setSingleChoiceItems(names, labels.indexOf(r.label)) { d, which ->
                if (!RecordingStore.relabel(this, r.id, labels[which])) toast(getString(R.string.err_change))
                d.dismiss()
                reload()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun share(zip: Boolean) {
        val r = rec ?: return
        if (busy) return
        busy = true
        if (zip) toast(getString(R.string.zipping))
        thread {
            val f = runCatching {
                if (zip) RecordingStore.zipToCache(applicationContext, r.id) else RecordingStore.audioToCache(applicationContext, r.id)
            }
            runOnUiThread {
                busy = false
                val file = f.getOrNull()
                if (file == null) toast(getString(R.string.zip_failed, f.exceptionOrNull()?.message ?: ""))
                else RecordingStore.share(this, file, if (zip) "application/zip" else "audio/wav")
            }
        }
    }

    private fun delete() {
        val r = rec ?: return
        AlertDialog.Builder(this)
            .setTitle(R.string.delete_q)
            .setMessage(getString(R.string.delete_body, RecordingStore.displayTitle(this, r)))
            .setPositiveButton(R.string.delete) { _, _ ->
                player.stop()
                if (RecordingStore.delete(this, r.id)) finish() else toast(getString(R.string.err_change))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
