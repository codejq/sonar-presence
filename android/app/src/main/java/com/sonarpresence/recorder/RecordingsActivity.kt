package com.sonarpresence.recorder

import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ListView
import android.widget.TextView
import kotlin.concurrent.thread

/** List of saved recordings. Tap one to play, look at, rename, relabel, share or delete it. */
class RecordingsActivity : BaseActivity() {
    private lateinit var list: ListView
    private lateinit var empty: View
    private lateinit var tvSummary: TextView
    private var items: List<Recording> = emptyList()
    private var sharing = false

    private val adapter = object : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = convertView ?: layoutInflater.inflate(R.layout.item_recording, parent, false)
            val r = items[position]
            val ctx = this@RecordingsActivity
            v.findViewById<TextView>(R.id.tvTitle).text = RecordingStore.displayTitle(ctx, r)
            val date = DateUtils.formatDateTime(ctx, r.startMs,
                DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH)
            val parts = mutableListOf(date, RecordingStore.formatDuration(r.durationS))
            if (r.room.isNotEmpty()) parts += r.room
            if (r.dir == SonarController.activeSessionDir) parts += getString(R.string.rec_in_progress)
            else if (!r.complete) parts += getString(R.string.rec_incomplete)
            v.findViewById<TextView>(R.id.tvSub).text = parts.joinToString(" · ")
            v.findViewById<TextView>(R.id.tvLabel).text = RecordingStore.labelName(ctx, r.label)
            v.findViewById<View>(R.id.dot).backgroundTintList = ColorStateList.valueOf(getColor(RecordingStore.labelColor(r.label)))
            return v
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setScreen(R.layout.activity_recordings)
        list = view(R.id.list)
        empty = view(R.id.empty)
        tvSummary = view(R.id.tvSummary)
        list.adapter = adapter
        list.setOnItemClickListener { _, _, pos, _ ->
            startActivity(Intent(this, RecordingDetailActivity::class.java).putExtra("id", items[pos].id))
        }
        view<View>(R.id.btnShareAll).setOnClickListener { shareAll() }
        view<View>(R.id.btnGoRecord).setOnClickListener {
            startActivity(Intent(this, RecordActivity::class.java))
            finish()
        }
    }

    override fun onResume() {
        super.onResume()
        load()
    }

    private fun load() {
        thread {
            val l = RecordingStore.list(applicationContext)
            runOnUiThread {
                items = l
                adapter.notifyDataSetChanged()
                val none = l.isEmpty()
                empty.visibility = if (none) View.VISIBLE else View.GONE
                list.visibility = if (none) View.GONE else View.VISIBLE
                view<View>(R.id.btnShareAll).visibility = if (none) View.GONE else View.VISIBLE
                val n = l.groupingBy { it.label }.eachCount()
                val size = Formatter.formatShortFileSize(this, l.sumOf { it.sizeBytes })
                tvSummary.text = if (none) "" else getString(R.string.recordings_summary, l.size,
                    n["empty"] ?: 0, n["still"] ?: 0, n["moving"] ?: 0, size)
            }
        }
    }

    private fun shareAll() {
        if (sharing) return
        sharing = true
        toast(getString(R.string.zipping))
        thread {
            val f = runCatching { RecordingStore.zipToCache(applicationContext, null) }
            runOnUiThread {
                sharing = false
                val file = f.getOrNull()
                when {
                    f.isFailure -> toast(getString(R.string.zip_failed, f.exceptionOrNull()?.message ?: ""))
                    file == null -> toast(getString(R.string.recordings_empty))
                    else -> RecordingStore.share(this, file, "application/zip")
                }
            }
        }
    }
}
