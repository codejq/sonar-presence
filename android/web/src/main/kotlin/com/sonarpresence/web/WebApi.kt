package com.sonarpresence.web

import java.io.File
import java.io.OutputStream

/** What the app offers to the browser page. Implemented by the Android app. */
interface WebBackend {
    fun indexHtml(): ByteArray
    fun status(): Map<String, Any?>
    /** [mode] is "live" or "record". Returns an error message, or null when it started. */
    fun start(mode: String, label: String?, durationS: Int?, save: Boolean): String?
    fun stop()
    fun recordings(): List<Map<String, Any?>>
    fun recordingExists(id: String): Boolean
    fun writeRecordingZip(id: String, out: OutputStream)
    fun rxFile(id: String): File?
    fun deleteRecording(id: String): Boolean
    fun hasRecordings(): Boolean
    fun writeAllZip(out: OutputStream)
}

/**
 * Routes for the browser page:
 *   GET  /                          the page
 *   GET  /api/session               {loggedIn}
 *   POST /api/login   pin=...       sets the session cookie
 *   POST /api/logout
 *   GET  /api/status                live state
 *   POST /api/start   mode=live|record, label, duration, save
 *   POST /api/stop
 *   GET  /api/recordings
 *   GET  /api/recordings/{id}.zip   one recording
 *   GET  /api/recordings/{id}/rx.wav
 *   POST /api/recordings/{id}/delete
 *   GET  /api/export.zip            all recordings
 * Every /api route except session and login needs the cookie. POSTs also need the
 * X-Sonar header, which a page on another site cannot send without the browser asking first.
 */
class WebApi(private val backend: WebBackend, val auth: PinAuth) {
    fun handle(req: HttpRequest): HttpResponse {
        val p = req.path
        val get = req.method == "GET" || req.method == "HEAD"
        val post = req.method == "POST"
        if (post && req.header("x-sonar") != "1") return HttpResponse.error(403, "missing X-Sonar header")
        when {
            get && (p == "/" || p == "/index.html") -> return HttpResponse.html(backend.indexHtml()).also {
                it.headers["Content-Security-Policy"] =
                    "default-src 'self'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; frame-ancestors 'none'"
            }
            get && p == "/favicon.ico" -> return HttpResponse(204, "text/plain", ByteArray(0))
            get && p == "/api/session" -> return HttpResponse.json(mapOf("loggedIn" to auth.isValid(req.cookie(COOKIE))))
            post && p == "/api/login" -> return login(req)
            post && p == "/api/logout" -> {
                auth.logout(req.cookie(COOKIE))
                return HttpResponse.json(mapOf("ok" to true)).also {
                    it.headers["Set-Cookie"] = "$COOKIE=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict"
                }
            }
        }
        if (!p.startsWith("/api/")) return HttpResponse.error(404, "not found")
        if (!auth.isValid(req.cookie(COOKIE))) return HttpResponse.error(401, "log in first")

        return when {
            get && p == "/api/status" -> HttpResponse.json(backend.status())
            post && p == "/api/start" -> start(req)
            post && p == "/api/stop" -> {
                backend.stop(); HttpResponse.json(mapOf("ok" to true))
            }
            get && p == "/api/recordings" -> HttpResponse.json(mapOf("recordings" to backend.recordings()))
            get && p == "/api/export.zip" -> {
                if (!backend.hasRecordings()) HttpResponse.error(404, "no recordings yet")
                else HttpResponse.download("sonar_recordings.zip", "application/zip") { backend.writeAllZip(it) }
            }
            p.startsWith("/api/recordings/") -> recording(req, p.removePrefix("/api/recordings/"), get, post)
            else -> HttpResponse.error(if (get || post) 404 else 405, "not found")
        }
    }

    private fun login(req: HttpRequest): HttpResponse =
        when (val r = auth.login(req.form()["pin"] ?: "")) {
            is PinAuth.Result.Ok -> HttpResponse.json(mapOf("ok" to true)).also {
                it.headers["Set-Cookie"] = "$COOKIE=${r.token}; Path=/; HttpOnly; SameSite=Strict"
            }
            is PinAuth.Result.Wrong -> HttpResponse.error(401, "wrong PIN")
            is PinAuth.Result.Locked -> HttpResponse.json(
                mapOf("error" to "too many wrong PINs", "retryAfter" to r.secondsLeft), 429)
        }

    private fun start(req: HttpRequest): HttpResponse {
        val f = req.form()
        val mode = f["mode"] ?: "live"
        if (mode != "live" && mode != "record") return HttpResponse.error(400, "mode must be live or record")
        val label = f["label"]?.takeIf { it.isNotBlank() }
        if (mode == "record" && label !in LABELS) return HttpResponse.error(400, "label must be one of $LABELS")
        val duration = f["duration"]?.toIntOrNull()?.coerceIn(5, 3600)
        val err = backend.start(mode, label, duration, save = mode == "record" || f["save"] == "1")
        return if (err == null) HttpResponse.json(mapOf("ok" to true)) else HttpResponse.error(409, err)
    }

    private fun recording(req: HttpRequest, rest: String, get: Boolean, post: Boolean): HttpResponse {
        val (id, action) = when {
            rest.endsWith(".zip") -> rest.removeSuffix(".zip") to "zip"
            rest.endsWith("/rx.wav") -> rest.removeSuffix("/rx.wav") to "wav"
            rest.endsWith("/delete") -> rest.removeSuffix("/delete") to "delete"
            else -> return HttpResponse.error(404, "not found")
        }
        if (!ID.matches(id) || !backend.recordingExists(id)) return HttpResponse.error(404, "no such recording")
        return when {
            get && action == "zip" -> HttpResponse.download("$id.zip", "application/zip") { backend.writeRecordingZip(id, it) }
            get && action == "wav" -> {
                val f = backend.rxFile(id) ?: return HttpResponse.error(404, "no audio in this recording")
                HttpResponse.download("${id}_rx.wav", "audio/wav") { out -> f.inputStream().use { it.copyTo(out) } }
            }
            post && action == "delete" -> if (backend.deleteRecording(id)) HttpResponse.json(mapOf("ok" to true))
                else HttpResponse.error(409, "could not delete (is it still recording?)")
            else -> HttpResponse.error(405, "method not allowed")
        }
    }

    companion object {
        const val COOKIE = "sonar_session"
        val LABELS = listOf("empty", "still", "moving")
        /** Recording folder names: letters, digits, _ and - only, so a path can never leave the folder. */
        val ID = Regex("[A-Za-z0-9_-]{1,80}")
    }
}
