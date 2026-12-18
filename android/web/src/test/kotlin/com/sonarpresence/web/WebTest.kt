package com.sonarpresence.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

class WebTest {
    private class FakeBackend : WebBackend {
        val recs = mutableSetOf("20261218_101500_empty")
        var started: String? = null
        override fun indexHtml() = "<html>sonar</html>".toByteArray()
        override fun status() = mapOf("mode" to (started ?: "idle"))
        override fun start(mode: String, label: String?, durationS: Int?, save: Boolean): String? {
            if (started != null) return "already running"
            started = "$mode:$label:$durationS:$save"; return null
        }
        override fun stop() { started = null }
        override fun recordings() = recs.map { mapOf("id" to it) }
        override fun recordingExists(id: String) = id in recs
        override fun writeRecordingZip(id: String, out: OutputStream) = out.write("zip:$id".toByteArray())
        override fun rxFile(id: String): File? = null
        override fun deleteRecording(id: String) = recs.remove(id)
        override fun hasRecordings() = recs.isNotEmpty()
        override fun writeAllZip(out: OutputStream) = out.write("all".toByteArray())
    }

    private fun req(method: String, path: String, body: String = "", cookie: String? = null, xs: Boolean = true): HttpRequest {
        val h = HashMap<String, String>()
        if (cookie != null) h["cookie"] = "other=1; ${WebApi.COOKIE}=$cookie"
        if (xs && method == "POST") h["x-sonar"] = "1"
        return HttpRequest(method, path, emptyMap(), h, body.toByteArray())
    }

    private fun tokenFrom(r: HttpResponse) =
        r.headers["Set-Cookie"]!!.substringAfter("${WebApi.COOKIE}=").substringBefore(';')

    @Test fun jsonEscapes() {
        assertEquals("{\"a\":\"x\\\"y\\n\\u003c/script\\u003e\",\"b\":[1,true,null]}",
            Json.write(mapOf("a" to "x\"y\n</script>", "b" to listOf(1, true, null))))
        assertEquals("null", Json.write(Double.NaN))
    }

    @Test fun parsesRequest() {
        val raw = "POST /api/start?x=1 HTTP/1.1\r\nHost: a\r\nContent-Length: 11\r\nCookie: k=v\r\n\r\nmode=record"
        val r = HttpCodec.read(ByteArrayInputStream(raw.toByteArray()))!!
        assertEquals("POST", r.method)
        assertEquals("/api/start", r.path)
        assertEquals("1", r.query["x"])
        assertEquals("record", r.form()["mode"])
        assertEquals("v", r.cookie("k"))
        assertNull(HttpCodec.read(ByteArrayInputStream(ByteArray(0))))
    }

    @Test(expected = BadRequest::class) fun rejectsHugeBody() {
        HttpCodec.read(ByteArrayInputStream("POST / HTTP/1.1\r\nContent-Length: 999999\r\n\r\n".toByteArray()))
    }

    @Test fun writesResponse() {
        val out = ByteArrayOutputStream()
        HttpCodec.write(out, HttpResponse.json(mapOf("ok" to true)))
        val s = out.toString()
        assertTrue(s.startsWith("HTTP/1.1 200 OK\r\n"))
        assertTrue(s.contains("Content-Length: 11\r\n"))
        assertTrue(s.endsWith("\r\n\r\n{\"ok\":true}"))
    }

    @Test fun pinLocksAfterWrongTries() {
        var now = 0L
        val auth = PinAuth({ "123456" }, { now })
        repeat(4) { assertTrue(auth.login("000000") is PinAuth.Result.Wrong) }
        val locked = auth.login("000000")
        assertTrue(locked is PinAuth.Result.Locked)
        assertTrue(auth.login("123456") is PinAuth.Result.Locked)
        now += 61_000
        // a second lockout in a row lasts twice as long
        repeat(5) { auth.login("1") }
        now += 61_000
        assertTrue(auth.login("123456") is PinAuth.Result.Locked)
        now += 61_000
        val ok = auth.login("123456")
        assertTrue(ok is PinAuth.Result.Ok)
        val token = (ok as PinAuth.Result.Ok).token
        assertTrue(auth.isValid(token))
        assertFalse(auth.isValid("nope"))
        now += 13 * 3600_000L
        assertFalse(auth.isValid(token))
    }

    @Test fun revokeAllLogsEveryoneOut() {
        val auth = PinAuth({ "1" })
        val t = (auth.login("1") as PinAuth.Result.Ok).token
        auth.revokeAll()
        assertFalse(auth.isValid(t))
    }

    @Test fun apiNeedsLoginAndHeader() {
        val b = FakeBackend()
        val api = WebApi(b, PinAuth({ "4242" }))
        assertEquals(200, api.handle(req("GET", "/")).status)
        assertEquals(401, api.handle(req("GET", "/api/status")).status)
        assertEquals(401, api.handle(req("POST", "/api/login", "pin=1111")).status)
        assertEquals(403, api.handle(req("POST", "/api/login", "pin=4242", xs = false)).status)
        val login = api.handle(req("POST", "/api/login", "pin=4242"))
        assertEquals(200, login.status)
        val t = tokenFrom(login)
        assertTrue(login.headers["Set-Cookie"]!!.contains("HttpOnly"))
        assertEquals("{\"loggedIn\":true}", String(api.handle(req("GET", "/api/session", cookie = t)).bytes!!))
        assertEquals(200, api.handle(req("GET", "/api/status", cookie = t)).status)
        assertEquals(403, api.handle(req("POST", "/api/stop", cookie = t, xs = false)).status)
    }

    @Test fun startValidatesInput() {
        val b = FakeBackend()
        val api = WebApi(b, PinAuth({ "1" }))
        val t = tokenFrom(api.handle(req("POST", "/api/login", "pin=1")))
        assertEquals(400, api.handle(req("POST", "/api/start", "mode=fly", cookie = t)).status)
        assertEquals(400, api.handle(req("POST", "/api/start", "mode=record&label=dog", cookie = t)).status)
        assertEquals(200, api.handle(req("POST", "/api/start", "mode=record&label=still&duration=30", cookie = t)).status)
        assertEquals("record:still:30:true", b.started)
        assertEquals(409, api.handle(req("POST", "/api/start", "mode=live", cookie = t)).status)
        assertEquals(200, api.handle(req("POST", "/api/stop", cookie = t)).status)
        assertNull(b.started)
    }

    @Test fun recordingRoutesRejectBadIds() {
        val b = FakeBackend()
        val api = WebApi(b, PinAuth({ "1" }))
        val t = tokenFrom(api.handle(req("POST", "/api/login", "pin=1")))
        assertEquals(404, api.handle(req("GET", "/api/recordings/../../etc.zip", cookie = t)).status)
        assertEquals(404, api.handle(req("GET", "/api/recordings/nope.zip", cookie = t)).status)
        val zip = api.handle(req("GET", "/api/recordings/20261218_101500_empty.zip", cookie = t))
        assertEquals(200, zip.status)
        assertNotNull(zip.stream)
        assertEquals(200, api.handle(req("POST", "/api/recordings/20261218_101500_empty/delete", cookie = t)).status)
        assertEquals(404, api.handle(req("GET", "/api/export.zip", cookie = t)).status)
    }

    @Test fun serverAnswersOverTheNetwork() {
        val server = WebServer(WebApi(FakeBackend(), PinAuth({ "77" })))
        server.start(0)
        try {
            val base = "http://127.0.0.1:${server.port}"
            val page = URL("$base/").openConnection() as HttpURLConnection
            assertEquals(200, page.responseCode)
            assertEquals("<html>sonar</html>", page.inputStream.readBytes().decodeToString())

            val login = URL("$base/api/login").openConnection() as HttpURLConnection
            login.requestMethod = "POST"
            login.doOutput = true
            login.setRequestProperty("X-Sonar", "1")
            login.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            login.outputStream.use { it.write("pin=77".toByteArray()) }
            assertEquals(200, login.responseCode)
            val cookie = login.getHeaderField("Set-Cookie").substringBefore(';')

            val zip = URL("$base/api/recordings/20261218_101500_empty.zip").openConnection() as HttpURLConnection
            zip.setRequestProperty("Cookie", cookie)
            assertEquals(200, zip.responseCode)
            assertEquals("zip:20261218_101500_empty", zip.inputStream.readBytes().decodeToString())
        } finally {
            server.stop()
        }
        assertFalse(server.isRunning)
    }
}
