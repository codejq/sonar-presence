package com.sonarpresence.recorder

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Zips every recorded session (and device checks) and hands the zip to the share sheet. */
object Exporter {
    fun sessionCount(ctx: Context): Int =
        SessionWriter.sessionsRoot(ctx).listFiles { f -> f.isDirectory }?.size ?: 0

    fun zipAll(ctx: Context): File? {
        val roots = listOfNotNull(SessionWriter.sessionsRoot(ctx), ctx.getExternalFilesDir("device_checks"))
            .filter { it.isDirectory }
        val outDir = File(ctx.cacheDir, "exports").apply { mkdirs() }
        outDir.listFiles()?.forEach { it.delete() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val zip = File(outDir, "sonar_sessions_$stamp.zip")
        var count = 0
        ZipOutputStream(zip.outputStream().buffered()).use { z ->
            z.setLevel(Deflater.BEST_SPEED)
            for (root in roots) {
                root.walkTopDown().filter { it.isFile }.forEach { f ->
                    z.putNextEntry(ZipEntry(root.name + "/" + f.relativeTo(root).path))
                    f.inputStream().use { it.copyTo(z) }
                    z.closeEntry()
                    count++
                }
            }
        }
        return if (count > 0) zip else null.also { zip.delete() }
    }

    fun share(activity: Activity, file: File) {
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.files", file)
        val send = Intent(Intent.ACTION_SEND)
            .setType("application/zip")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        activity.startActivity(Intent.createChooser(send, "Export sonar sessions"))
    }
}
