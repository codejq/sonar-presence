package com.sonarpresence.recorder

import android.content.Context
import android.os.SystemClock
import com.sonarpresence.web.WebBackend
import java.io.File
import java.io.OutputStream

/** Connects the browser page to the app's controller and saved recordings. */
class AppWebBackend(private val ctx: Context, private val service: SonarService) : WebBackend {
    private val html: ByteArray by lazy { ctx.assets.open("web/index.html").use { it.readBytes() } }

    override fun indexHtml() = html

    override fun status(): Map<String, Any?> {
        val c = SonarController
        val busy = c.mode == SonarController.Mode.LIVE || c.mode == SonarController.Mode.RECORDING
        val d = if (busy) c.lastDetection else null
        val state = RoomState.now()
        val (vol, max) = c.mediaVolume(ctx)
        val req = c.request
        return linkedMapOf(
            "mode" to c.mode.name.lowercase(),
            "state" to state.key,
            "personPresent" to d?.personPresent,
            "confidence" to d?.let { RoomState.confidence(it) },
            "presence" to d?.presenceProbability,
            "probs" to d?.let { r -> c.classNames.indices.associate { c.classNames[it] to r.smoothed[it] } },
            "countdown" to if (c.mode == SonarController.Mode.COUNTDOWN) c.countdownLeft else null,
            "elapsed" to if (busy) (SystemClock.elapsedRealtime() - c.runStartMs) / 1000 else null,
            "duration" to if (req != null && req.record && c.mode != SonarController.Mode.LIVE) req.settings.durationS else null,
            "label" to req?.label?.label,
            "saving" to (req?.record == true),
            "volume" to vol,
            "volumeMax" to max,
            "note" to c.detectionNote,
            "error" to c.lastError,
            "model" to c.modelInfo,
            "recordings" to RecordingStore.count(ctx),
            "lang" to AppLocale.get(ctx),
        )
    }

    override fun start(mode: String, label: String?, durationS: Int?, save: Boolean): String? {
        val base = SonarSettings.load(ctx)
        val req = if (mode == "record") {
            SonarController.RunRequest(base.copy(durationS = durationS ?: base.durationS), SessionLabel(label ?: "unlabeled"), record = true)
        } else if (save) {
            SonarController.RunRequest(base.copy(countdownS = 0, durationS = 0), SessionLabel("unlabeled"), record = true)
        } else {
            SonarController.RunRequest(base, null, record = false)
        }
        return service.startFromWeb(req)
    }

    override fun stop() = service.stopFromWeb()

    override fun recordings(): List<Map<String, Any?>> = RecordingStore.list(ctx).map { r ->
        linkedMapOf(
            "id" to r.id,
            "title" to r.title,
            "label" to r.label,
            "start" to r.startMs,
            "duration" to r.durationS,
            "complete" to r.complete,
            "size" to r.sizeBytes,
            "hasAudio" to r.hasAudio,
            "active" to (r.dir == SonarController.activeSessionDir),
        )
    }

    override fun recordingExists(id: String) = RecordingStore.get(ctx, id) != null

    override fun writeRecordingZip(id: String, out: OutputStream) = RecordingStore.writeZip(ctx, id, out)

    override fun rxFile(id: String): File? = RecordingStore.get(ctx, id)?.takeIf { it.hasAudio }?.rx

    override fun deleteRecording(id: String) = RecordingStore.delete(ctx, id)

    override fun hasRecordings() = RecordingStore.count(ctx) > 0

    override fun writeAllZip(out: OutputStream) = RecordingStore.writeAllZip(ctx, out)
}
