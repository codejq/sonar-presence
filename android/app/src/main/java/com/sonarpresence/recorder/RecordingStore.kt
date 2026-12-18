package com.sonarpresence.recorder

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** One saved recording folder (see SessionWriter for its files). */
data class Recording(
    val id: String,
    val dir: File,
    val label: String,
    val title: String,
    val startMs: Long,
    val durationS: Double,
    val complete: Boolean,
    val room: String,
    val notes: String,
    val sizeBytes: Long,
    val device: String,
) {
    val rx get() = File(dir, "rx.wav")
    val hasAudio get() = rx.length() > 44
}

/** Lists, renames, relabels, deletes and zips saved recordings. */
object RecordingStore {
    val LABELS = listOf("empty", "still", "moving", "unlabeled")

    fun root(ctx: Context): File = SessionWriter.sessionsRoot(ctx)

    fun list(ctx: Context): List<Recording> =
        (root(ctx).listFiles { f -> f.isDirectory } ?: emptyArray())
            .mapNotNull { read(it) }
            .sortedByDescending { it.startMs }

    fun get(ctx: Context, id: String): Recording? {
        if (!com.sonarpresence.web.WebApi.ID.matches(id)) return null
        val d = File(root(ctx), id)
        return if (d.isDirectory) read(d) else null
    }

    fun counts(ctx: Context): Map<String, Int> = list(ctx).groupingBy { it.label }.eachCount()

    fun count(ctx: Context): Int = root(ctx).listFiles { f -> f.isDirectory }?.size ?: 0

    private fun read(dir: File): Recording? {
        val metaFile = File(dir, "metadata.json")
        val m = runCatching { JSONObject(metaFile.readText()) }.getOrNull() ?: JSONObject()
        val start = m.optLong("start_wall_ms", dir.lastModified())
        var dur = m.optDouble("duration_s", Double.NaN)
        if (dur.isNaN()) {
            // stopped without finishing (app killed): estimate from the audio size
            val fs = m.optJSONObject("signal")?.optInt("sample_rate", 48000) ?: 48000
            dur = maxOf(0L, File(dir, "rx.wav").length() - 44) / 4.0 / fs
        }
        val dev = m.optJSONObject("device")
        return Recording(
            id = dir.name,
            dir = dir,
            label = m.optString("label", "unlabeled").ifEmpty { "unlabeled" },
            title = m.optString("title", ""),
            startMs = start,
            durationS = dur,
            complete = m.optBoolean("complete", false),
            room = m.optString("room", ""),
            notes = m.optString("notes", ""),
            sizeBytes = dir.listFiles()?.sumOf { it.length() } ?: 0L,
            device = if (dev != null) "${dev.optString("manufacturer")} ${dev.optString("model")}".trim() else "",
        )
    }

    private fun updateMeta(ctx: Context, id: String, change: (JSONObject) -> Unit): Boolean {
        val r = get(ctx, id) ?: return false
        if (r.dir == SonarController.activeSessionDir) return false
        val f = File(r.dir, "metadata.json")
        val m = runCatching { JSONObject(f.readText()) }.getOrElse { JSONObject() }
        change(m)
        f.writeText(m.toString(2))
        return true
    }

    fun rename(ctx: Context, id: String, title: String) = updateMeta(ctx, id) { it.put("title", title.trim()) }

    fun relabel(ctx: Context, id: String, label: String): Boolean {
        require(label in LABELS)
        return updateMeta(ctx, id) {
            it.put("label", label)
            if (label == "empty") it.put("people_count", 0)
            else if (it.optInt("people_count", 0) == 0 && label != "unlabeled") it.put("people_count", 1)
        }
    }

    fun delete(ctx: Context, id: String): Boolean {
        val r = get(ctx, id) ?: return false
        if (r.dir == SonarController.activeSessionDir) return false
        return r.dir.deleteRecursively()
    }

    fun writeZip(ctx: Context, id: String, out: OutputStream) {
        val r = get(ctx, id) ?: return
        zip(out, listOf(r.dir to "sessions/${r.id}"))
    }

    fun writeAllZip(ctx: Context, out: OutputStream) {
        val parts = mutableListOf<Pair<File, String>>()
        for (r in list(ctx)) if (r.dir != SonarController.activeSessionDir) parts += r.dir to "sessions/${r.id}"
        ctx.getExternalFilesDir("device_checks")?.takeIf { it.isDirectory }?.let { parts += it to "device_checks" }
        zip(out, parts)
    }

    private fun zip(out: OutputStream, parts: List<Pair<File, String>>) {
        val z = ZipOutputStream(out.buffered(64 * 1024))
        z.setLevel(Deflater.BEST_SPEED)
        for ((dir, prefix) in parts) {
            dir.walkTopDown().filter { it.isFile }.forEach { f ->
                z.putNextEntry(ZipEntry(prefix + "/" + f.relativeTo(dir).path))
                f.inputStream().use { it.copyTo(z) }
                z.closeEntry()
            }
        }
        z.finish()
        z.flush()
    }

    /** Zips one recording (or all when [id] is null) into the cache folder for sharing. */
    fun zipToCache(ctx: Context, id: String?): File? {
        val outDir = File(ctx.cacheDir, "exports").apply { mkdirs() }
        outDir.listFiles()?.forEach { it.delete() }
        if (id == null && count(ctx) == 0) return null
        val name = if (id != null) "$id.zip"
            else "sonar_recordings_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.zip"
        val f = File(outDir, name)
        f.outputStream().use { if (id != null) writeZip(ctx, id, it) else writeAllZip(ctx, it) }
        return f
    }

    /** Copies one recording's audio into the cache folder for sharing. */
    fun audioToCache(ctx: Context, id: String): File? {
        val r = get(ctx, id) ?: return null
        if (!r.hasAudio) return null
        val outDir = File(ctx.cacheDir, "exports").apply { mkdirs() }
        outDir.listFiles()?.forEach { it.delete() }
        return File(outDir, "${id}_rx.wav").also { r.rx.copyTo(it, overwrite = true) }
    }

    fun share(activity: Activity, file: File, mime: String) {
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.files", file)
        val send = Intent(Intent.ACTION_SEND)
            .setType(mime)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        activity.startActivity(Intent.createChooser(send, activity.getString(R.string.share)))
    }

    fun labelName(ctx: Context, label: String): String = ctx.getString(when (label) {
        "empty" -> R.string.label_empty
        "still" -> R.string.label_still
        "moving" -> R.string.label_moving
        else -> R.string.label_unlabeled
    })

    fun labelColor(label: String): Int = when (label) {
        "empty" -> R.color.st_empty_fg
        "still" -> R.color.st_still_fg
        "moving" -> R.color.st_moving_fg
        else -> R.color.muted
    }

    fun displayTitle(ctx: Context, r: Recording): String = r.title.ifEmpty { labelName(ctx, r.label) }

    fun formatDuration(s: Double): String {
        val t = s.toInt().coerceAtLeast(0)
        return "%d:%02d".format(t / 60, t % 60)
    }
}
