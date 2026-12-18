package com.sonarpresence.web

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

class HttpRequest(
    val method: String,
    val path: String,
    val query: Map<String, String>,
    /** Header names are lower case. */
    val headers: Map<String, String>,
    val body: ByteArray,
) {
    fun header(name: String): String? = headers[name.lowercase()]

    fun cookie(name: String): String? {
        val raw = header("cookie") ?: return null
        for (part in raw.split(';')) {
            val eq = part.indexOf('=')
            if (eq > 0 && part.substring(0, eq).trim() == name) return part.substring(eq + 1).trim()
        }
        return null
    }

    /** Body parsed as application/x-www-form-urlencoded. */
    fun form(): Map<String, String> = parseUrlEncoded(String(body, StandardCharsets.UTF_8))

    companion object {
        fun parseUrlEncoded(s: String): Map<String, String> {
            if (s.isEmpty()) return emptyMap()
            val out = LinkedHashMap<String, String>()
            for (pair in s.split('&')) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                val k = if (eq < 0) pair else pair.substring(0, eq)
                val v = if (eq < 0) "" else pair.substring(eq + 1)
                runCatching {
                    out[URLDecoder.decode(k, "UTF-8")] = URLDecoder.decode(v, "UTF-8")
                }
            }
            return out
        }
    }
}

class HttpResponse(
    val status: Int,
    val contentType: String,
    val bytes: ByteArray? = null,
    /** Streams the body when [bytes] is null; the connection closes after it. */
    val stream: ((OutputStream) -> Unit)? = null,
    val headers: MutableMap<String, String> = LinkedHashMap(),
) {
    companion object {
        fun json(value: Any?, status: Int = 200) =
            HttpResponse(status, "application/json; charset=utf-8", Json.write(value).toByteArray(StandardCharsets.UTF_8))

        fun error(status: Int, message: String) = json(mapOf("error" to message), status)

        fun html(bytes: ByteArray) = HttpResponse(200, "text/html; charset=utf-8", bytes)

        fun download(fileName: String, contentType: String, write: (OutputStream) -> Unit) =
            HttpResponse(200, contentType, stream = write).also {
                it.headers["Content-Disposition"] = "attachment; filename=\"${fileName.replace(Regex("[^A-Za-z0-9._-]"), "_")}\""
            }
    }
}

class BadRequest(message: String) : Exception(message)

object HttpCodec {
    const val MAX_HEADER_BYTES = 16 * 1024
    const val MAX_BODY_BYTES = 64 * 1024

    /** Reads one request. Returns null when the client closed the connection before sending anything. */
    fun read(input: InputStream): HttpRequest? {
        val head = readHead(input) ?: return null
        val lines = head.split("\r\n")
        val parts = lines[0].split(' ')
        if (parts.size != 3 || !parts[2].startsWith("HTTP/")) throw BadRequest("bad request line")
        val method = parts[0].uppercase()
        val target = parts[1]
        if (!target.startsWith("/")) throw BadRequest("bad target")
        val headers = LinkedHashMap<String, String>()
        for (line in lines.drop(1)) {
            if (line.isEmpty()) continue
            val c = line.indexOf(':')
            if (c <= 0) throw BadRequest("bad header")
            headers[line.substring(0, c).trim().lowercase()] = line.substring(c + 1).trim()
        }
        if (headers["transfer-encoding"] != null) throw BadRequest("chunked bodies are not supported")
        val len = headers["content-length"]?.let { it.toIntOrNull() ?: throw BadRequest("bad length") } ?: 0
        if (len < 0 || len > MAX_BODY_BYTES) throw BadRequest("body too large")
        val body = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = input.read(body, off, len - off)
            if (n < 0) throw BadRequest("body cut short")
            off += n
        }
        val q = target.indexOf('?')
        val rawPath = if (q < 0) target else target.substring(0, q)
        val path = runCatching { URLDecoder.decode(rawPath.replace("+", "%2B"), "UTF-8") }
            .getOrElse { throw BadRequest("bad path") }
        val query = if (q < 0) emptyMap() else HttpRequest.parseUrlEncoded(target.substring(q + 1))
        return HttpRequest(method, path, query, headers, body)
    }

    private fun readHead(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var state = 0 // counts the \r\n\r\n sequence
        while (true) {
            val b = input.read()
            if (b < 0) {
                if (buf.size() == 0) return null
                throw BadRequest("headers cut short")
            }
            buf.write(b)
            if (buf.size() > MAX_HEADER_BYTES) throw BadRequest("headers too large")
            state = when {
                b == '\r'.code && (state == 0 || state == 2) -> state + 1
                b == '\n'.code && (state == 1 || state == 3) -> state + 1
                b == '\r'.code -> 1
                else -> 0
            }
            if (state == 4) {
                val s = buf.toString(StandardCharsets.ISO_8859_1.name())
                return s.substring(0, s.length - 4)
            }
        }
    }

    fun write(out: OutputStream, r: HttpResponse, headOnly: Boolean = false) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(r.status).append(' ').append(reason(r.status)).append("\r\n")
        sb.append("Content-Type: ").append(r.contentType).append("\r\n")
        if (r.bytes != null) sb.append("Content-Length: ").append(r.bytes.size).append("\r\n")
        sb.append("Connection: close\r\n")
        sb.append("Cache-Control: no-store\r\n")
        sb.append("X-Content-Type-Options: nosniff\r\n")
        sb.append("X-Frame-Options: DENY\r\n")
        sb.append("Referrer-Policy: no-referrer\r\n")
        for ((k, v) in r.headers) sb.append(k).append(": ").append(v).append("\r\n")
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(StandardCharsets.ISO_8859_1))
        if (!headOnly) {
            if (r.bytes != null) out.write(r.bytes) else r.stream?.invoke(out)
        }
        out.flush()
    }

    private fun reason(code: Int) = when (code) {
        200 -> "OK"
        204 -> "No Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        409 -> "Conflict"
        429 -> "Too Many Requests"
        else -> if (code >= 500) "Server Error" else "Status"
    }
}
